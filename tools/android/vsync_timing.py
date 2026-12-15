import json
import math
import mmap
import os
import plistlib
import re
import runpy
import stat
import struct
import subprocess
import sys
import time
from contextlib import closing
from hashlib import sha256
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
ENTRY = struct.Struct("<16sII")
SAMPLE = re.compile(rb"vsync-probe sample " + rb" ".join([rb"(\d+)"] * 11) + rb"!")
DONE = re.compile(rb"vsync-probe done (\d+) (\d+)!")


def payload_entries(data):
    magic, size = struct.unpack_from("<4sI", data)
    if magic != b"XNUP" or len(data) != 8 + size:
        raise ValueError("Invalid XNUP payload")
    entries = {}
    offset = 8
    while offset + ENTRY.size <= len(data):
        name, size, flags = ENTRY.unpack_from(data, offset)
        name = name.rstrip(b"\0")
        start = offset + ENTRY.size
        end = start + size + (-size % 16)
        if not name:
            if start == len(data) and not size and not flags:
                return entries
            break
        if end > len(data) or name in entries:
            break
        entries[name] = (offset, start, start + size, end)
        offset = end
    raise ValueError("Invalid XNUP entry table")


def prepare_probe(work, initial_hz, rates):
    payload = work / "ios.bin"
    data = payload.read_bytes()
    entries = payload_entries(data)

    def contents(name):
        _, start, end, _ = entries[name]
        return data[start:end]

    if not {b"apk_latency=1", b"apk_gpu_events=1", b"apk_scanout=1"}.issubset(contents(b"cmdline").rstrip(b"\0").split()):
        raise ValueError("VSync timing requires an APK built with hakiosApkLatency=true and GPU events enabled")
    disk = work / "bootstrap.apfs"
    disk.write_bytes(contents(b"ramdisk"))
    tree = work / "bootstrap"
    tree.mkdir()
    apfs = runpy.run_path(str(ROOT / "tools/apfs/apfs.py"))
    with closing(apfs["Container"](disk)) as container:
        volume = apfs["pick_volume"](container, "Bootstrap")
        for path, name, fid, _ in apfs["walk"](volume, apfs["ROOT_DIR_INO_NUM"]):
            if name in (".", "..") or "/" in name:
                raise ValueError(f"Invalid bootstrap entry {path!r}")
            target = tree / path[1:]
            if target.parent.resolve() != target.parent or target.exists() or target.is_symlink():
                raise ValueError(f"Overlapping bootstrap entry {path!r}")
            inode = volume.inode(fid)
            if inode.owner or inode.group:
                raise ValueError(f"Unsupported bootstrap ownership at {path!r}")
            if inode.is_link:
                target.symlink_to(os.fsdecode(inode.symlink_target_bytes()))
                continue
            if inode.is_dir:
                target.mkdir()
            elif inode.is_reg:
                target.write_bytes(inode.contents())
            else:
                raise ValueError(f"Unsupported bootstrap inode {path!r}")
            target.chmod(stat.S_IMODE(inode.mode))
    binary = tree / "redwood/bin/vsync_probe"
    job = tree / "redwood/LaunchDaemons/com.hakios.vsyncprobe.plist"
    for path in (binary, job):
        if path.parent.resolve() != path.parent or path.exists() or path.is_symlink():
            raise ValueError(f"Probe destination unavailable: {path}")
    subprocess.run(["bash", "-ec",
                    'source "$1/xnu-env.sh"; xnu-clang -arch arm64 -isysroot "$THEOS/sdks/iPhoneOS16.5.sdk" '
                    '-Wl,-adhoc_codesign -framework IOKit -O2 -I"$1/xnu/files/bsd/sys" '
                    '"$1/tools/android/vsync_probe.c" -o "$2"', "build-vsync-probe", ROOT, binary], check=True)
    job.write_bytes(plistlib.dumps(dict(Label="com.hakios.vsyncprobe", RunAtLoad=True, ProcessType="Interactive",
        ProgramArguments=["/redwood/bin/vsync_probe", *map(str, (initial_hz, *rates))],
        StandardOutPath="/dev/console", StandardErrorPath="/dev/console")))
    subprocess.run([sys.executable, ROOT / "tools/apfs/mkapfs.py", "-z", "-o", disk, f"Bootstrap={tree}"], check=True)
    replacement = disk.read_bytes()
    header, start, _, end = entries[b"ramdisk"]
    body = (data[8:header + 16] + struct.pack("<I", len(replacement)) + data[header + 20:start]
            + replacement + bytes(-len(replacement) % 16) + data[end:])
    payload.write_bytes(struct.pack("<4sI", b"XNUP", len(body)) + body)
    return {"packaged_payload_sha256": sha256(data).hexdigest(), "kernel_sha256": sha256(contents(b"kernel")).hexdigest()}


def wait_serial(path, marker, vm, timeout):
    end = time.monotonic() + timeout
    while True:
        data = path.read_bytes()
        error = re.search(rb"vsync-probe error [^\r\n]*|Debugger message: panic|UEFI EXCEPTION", data)
        if error:
            raise RuntimeError(error[0].decode(errors="replace"))
        if marker.search(data):
            return data
        if vm.poll() is not None or time.monotonic() >= end:
            raise RuntimeError(f"Missing {marker.pattern!r}; guest tail {data[-800:]!r}")
        time.sleep(.025)


def summarize(rows):
    usable = [r for r in rows if not r["lost_before"]]
    metrics = {"usable_count": len(usable)}
    if usable:
        for name in ("request_to_deadline", "timer_late", "driver_to_send", "send_to_receive",
                     "request_to_receive", "previous_to_new_stamp", "clock_error"):
            values = sorted(r[name + "_ns"] / 1e6 for r in usable)
            metrics[name] = {f"p{p}_ms": round(values[math.ceil(len(values) * p / 100) - 1], 4)
                             for p in (50, 95, 100)}
    return metrics


def analyze(data, clocks, requests):
    align = runpy.run_path(str(ROOT / "tools/apk-latency.py"))["align_clock"]
    rows = []
    seen = set()
    last = {}
    for fields in SAMPLE.findall(data):
        client, step, count, deadline, stamp, fired, send, received, lost, missed, previous_stamp = map(int, fields)
        key = client, step
        if client not in (0, 1) or not 1 <= step <= len(requests) or key in seen:
            raise ValueError(f"Invalid VSync record {key}")
        prev_step, prev_count, prev_rx = last.get(client, (0, 0, 0))
        if (step != prev_step + 1 or count <= prev_count or received <= prev_rx or previous_stamp >= stamp
                or not deadline <= stamp <= fired <= send <= received):
            raise ValueError(f"Out-of-order VSync record {key}")
        last[client] = step, count, received
        seen.add(key)
        mapped = align(clocks, received // 1000)
        if mapped is None:
            raise ValueError(f"No nearby clock calibration for {key}")
        host_rx = mapped[0] + received % 1000
        req = requests[step - 1]
        wait_ns = host_rx - req["requested_ns"] - (received - deadline)
        if wait_ns < -mapped[1]:
            raise ValueError(f"Deadline predates refresh request outside calibration uncertainty at {key}")
        rows.append(dict(client=client, step=step, from_hz=req["from_hz"], hz=req["hz"], sequence=count, deadline_ns=deadline,
                         stamp_ns=stamp, fired_ns=fired, send_ns=send, received_ns=received,
                         lost_before=lost, skipped_periods=missed, clock_error_ns=mapped[1],
                         request_to_deadline_ns=wait_ns, timer_late_ns=fired - deadline,
                         driver_to_send_ns=send - fired, send_to_receive_ns=received - send,
                         previous_to_new_stamp_ns=stamp - previous_stamp,
                         request_to_receive_ns=host_rx - req["requested_ns"]))
    if len(seen) != 2 * len(requests):
        raise ValueError(f"Expected {2 * len(requests)} VSync records, found {len(seen)}")
    summary = summarize(rows)
    if not summary["usable_count"]:
        raise ValueError("No first notifications without a preceding sequence gap")
    pairs = sorted({(r["from_hz"], r["hz"]) for r in rows})
    groups = {f"{a}_to_{b}": summarize([r for r in rows if r["from_hz"] == a and r["hz"] == b]) for a, b in pairs}
    return dict(samples=rows, summary=summary, by_transition=groups,
                client_total_drops=list(map(int, DONE.search(data).groups())))


def measure(work, ring_address, initial_hz, rates, vm, channel, output, metadata):
    serial = work / "guest.log"
    wait_serial(serial, re.compile(rb"vsync-probe ready!"), vm, 30)
    offset = ring_address - 0x40000000
    clocks, requests = [], []
    with (work / "scanout.ram").open("r+b") as source, mmap.mmap(source.fileno(), 0) as ram:
        if offset < 0 or offset % 16384 or offset + 0x1d24 > len(ram):
            raise ValueError(f"Invalid scanout address {ring_address:#x}")
        def read32(rel):
            return struct.unpack_from("<I", ram, offset + rel)[0]
        def request(rel, value, wake):
            started = time.monotonic_ns()
            struct.pack_into("<I", ram, offset + rel, value)
            channel.sendall(wake)
            return started
        def wait(rel, value):
            end = time.monotonic() + 5
            while read32(rel) != value:
                if vm.poll() is not None or time.monotonic() >= end:
                    raise RuntimeError(f"Missing guest acknowledgement at {rel:#x} for {value}")
                time.sleep(.0001)
            return time.monotonic_ns()
        def calibrate():
            seq = (read32(0x1d18) + 1) & 0xffffffff
            start = request(0x1d18, seq, b"\x1f")
            end = wait(0x1d1c, seq)
            guest_us, = struct.unpack_from("<Q", ram, offset + 0x1d10)
            clocks.append((start, guest_us, end))
        if read32(0x1000) != 0x484b5432 or read32(0x1d20) & 3 != 3:
            raise RuntimeError("Guest clock and refresh notifications are unavailable")
        wait(0x414, initial_hz)
        calibrate()
        previous = initial_hz
        for hz in rates:
            calibrate()
            time.sleep(.016)
            started = request(0x410, hz, b"\x1c")
            ack = wait(0x414, hz)
            requests.append(dict(from_hz=previous, hz=hz, requested_ns=started, acknowledged_ns=ack))
            time.sleep(max(.1, 2 / previous + 3 / hz))
            previous = hz
        calibrate()
    data = wait_serial(serial, DONE, vm, 30)
    report = dict(metadata, initial_hz=initial_hz, clock_samples_host_ns_guest_us_host_ns=clocks, requests=requests)
    report.update(analyze(data, clocks, requests))
    output.write_text(json.dumps(report, indent=2) + "\n")
    print(f"{report['summary']['usable_count']} first notifications measured. Timing report written to {output}")
