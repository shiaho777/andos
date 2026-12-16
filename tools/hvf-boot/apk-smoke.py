#!/usr/bin/env python3
import argparse
import hashlib
import os
from pathlib import Path
import platform
import struct
import subprocess
import tempfile
from zipfile import BadZipFile, ZipFile


HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
DEFAULT_APK = REPO / "apk/com.hakios.vm/app/build/outputs/apk/debug/app-debug.apk"
HEADER = struct.Struct("<4sI")
ENTRY = struct.Struct("<16sII")


def read_payload(apk, asset, *wanted):
    return parse_payload(apk.read(asset), asset, *wanted)


def parse_payload(source, asset, *wanted):
    data = memoryview(source)
    if len(data) < HEADER.size:
        raise ValueError(f"{asset}: missing XNUP header")
    magic, body_size = HEADER.unpack_from(data)
    if magic != b"XNUP" or body_size != len(data) - HEADER.size:
        raise ValueError(f"{asset}: invalid XNUP header")

    items = {}
    pos = HEADER.size
    while pos + ENTRY.size <= len(data):
        raw_name, size, _ = ENTRY.unpack_from(data, pos)
        pos += ENTRY.size
        name = raw_name.split(b"\0", 1)[0]
        if not name:
            if size != 0 or pos != len(data):
                raise ValueError(f"{asset}: invalid XNUP terminator")
            missing = set(wanted) - items.keys()
            if missing:
                fields = ", ".join(name.decode("ascii") for name in sorted(missing))
                raise ValueError(f"{asset}: missing {fields}")
            return tuple(items[name] for name in wanted)

        end = pos + ((size + 15) & ~15)
        if end > len(data):
            raise ValueError(f"{asset}: truncated XNUP entry")
        if name in wanted:
            if name in items or size == 0:
                raise ValueError(f"{asset}: invalid {name.decode('ascii')} entry")
            items[name] = data[pos:pos + size]
        pos = end

    raise ValueError(f"{asset}: missing XNUP terminator")


def main():
    parser = argparse.ArgumentParser(description="Boot the Android APK's ARM64 XNU under Apple Hypervisor.framework.")
    parser.add_argument("--apk", type=Path, default=DEFAULT_APK, help="APK containing assets/qemu/ios.bin")
    parser.add_argument("--system-disk", type=Path, help="read-only iOS APFS image; without it, boot the APK's Darwin hello")
    parser.add_argument("--gpu-host-delay-ms", type=int, metavar="MS",
                        help="test the guest GPU handshake with a simulated host and capture draw submission")
    args = parser.parse_args()

    if platform.system() != "Darwin" or platform.machine() != "arm64":
        parser.error("run this with an arm64 Python on Apple Silicon macOS")
    if args.system_disk is not None and not args.system_disk.is_file():
        parser.error(f"system disk does not exist: {args.system_disk}")
    if args.gpu_host_delay_ms is not None and (args.system_disk is None or not 0 <= args.gpu_host_delay_ms <= 30000):
        parser.error("--gpu-host-delay-ms requires --system-disk and a delay in 0..30000")

    try:
        with ZipFile(args.apk) as apk:
            ios_asset = "assets/qemu/ios.bin"
            if args.system_disk is None:
                kernel, = read_payload(apk, ios_asset, b"kernel")
                ramdisk_asset = "assets/qemu/hello.bin"
                ramdisk, = read_payload(apk, ramdisk_asset, b"ramdisk")
            else:
                ramdisk_asset = ios_asset
                kernel, ramdisk = read_payload(apk, ios_asset, b"kernel", b"ramdisk")
                if args.gpu_host_delay_ms is not None:
                    cmdline, = read_payload(apk, ios_asset, b"cmdline")
                    if not {b"gl=1", b"apk_scanout=1"}.issubset(bytes(cmdline).rstrip(b"\0").split()):
                        raise ValueError("the APK does not enable guest GPU translation")

        print(f"APK {args.apk.resolve()}", flush=True)
        print(f"{ios_asset} kernel SHA-256 {hashlib.sha256(kernel).hexdigest()}", flush=True)
        print(f"{ramdisk_asset} ramdisk SHA-256 {hashlib.sha256(ramdisk).hexdigest()}", flush=True)
        with tempfile.TemporaryDirectory(prefix="hakios-hvf-apk-") as work:
            out = Path(work)
            subprocess.run(["/bin/bash", HERE / "build.sh"], check=True,
                           env={**os.environ, "OUT": work, "HVF_VULKAN": "0"})
            kernel_path = out / "kernel.macho"
            ramdisk_path = out / "ramdisk.img"
            kernel_path.write_bytes(kernel)
            ramdisk_path.write_bytes(ramdisk)
            command = [out / "xnu_boot", kernel_path, ramdisk_path]
            if args.system_disk is not None:
                command.insert(1, "--disk-boot")
                command.append(args.system_disk.resolve())
                if args.gpu_host_delay_ms is not None:
                    command.extend(["--gpu-host-delay-ms", str(args.gpu_host_delay_ms)])
                else:
                    print("Testing disk boot with guest GPU translation disabled.", flush=True)
            return subprocess.run(command).returncode
    except (BadZipFile, KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{parser.prog}: {error}\n")


if __name__ == "__main__":
    raise SystemExit(main())
