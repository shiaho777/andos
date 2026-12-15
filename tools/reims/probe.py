import argparse
import concurrent.futures
from contextlib import contextmanager
import hashlib
import json
import re
import secrets
import select
import socket
import os
from pathlib import Path
import plistlib
import runpy
import struct
import subprocess
import sys
import tempfile
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
HVF = ROOT / "tools/hvf-boot"
APFS = ROOT / "tools/apfs"
sys.path.insert(0, str(APFS))
import apfs

SOURCES = {
    "tiann/iDroid": ("b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5",
                     "1374e709b61018763d7516c275b6d107b459a673e8a72c69994f21010006df5a"),
    "steelbrain/reims-vgpu": ("abc5591f05303feed659d4236edfdef15c03aec7",
                              "81e8d69daa936369f26b4efc193229b6b9c085201441b92d4408cc2b6a148d1f"),
    "steelbrain/metal2vulkan": ("88dec0fc4b5921f9caf891d4cd4775571c7bed53",
                               "6879283fb417ab20ac687f0239c214aa7bf937a1de890638ee6d7a3bfcea2263"),
}
TARGET = ["-target", "arm64-apple-ios16.5"]
GRAPHICS = "crates/reims-vgpu-graphics/include"
BUNDLE = "reims-graphics.bundle"


def run(*args, **kwargs):
    subprocess.run(args, check=True, **kwargs)


def prepare(work, archives, vulkan=False):
    for repo, (rev, digest) in SOURCES.items():
        name = repo.split("/")[1]
        if name == "metal2vulkan" and not vulkan:
            continue
        archive = (archives or work) / (name + ".tar.gz")
        if not archives:
            run("curl", "-fsSL", "--retry", "2", f"https://codeload.github.com/{repo}/tar.gz/{rev}", "-o", archive)
        if hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
            raise ValueError(f"Unexpected source archive: {archive} ({rev})")
        (work / name).mkdir()
        run("tar", "-xzf", archive, "--strip-components", "1", "-C", work / name)
    idroid, reims = work / "iDroid", work / "reims-vgpu"
    for source in ([reims, work / "metal2vulkan"] if vulkan else [reims]):
        series = idroid / "gpu/patches" / source.name
        if source == reims:
            run("bash", series / "prepare.sh", cwd=source, stdout=subprocess.DEVNULL)
        run("git", "init", "-q", cwd=source)
        for patch in sorted(series.glob("*.patch")):
            run("git", "apply", "--whitespace=nowarn", patch, cwd=source)
    return idroid, reims


def compile_host(idroid, reims, compiler, obj):
    run(compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror", "-Wno-unused-parameter",
        "-I", reims / "crates/reims-vgpu-c/include", "-I", reims / GRAPHICS,
        "-I", reims / "guest/kext/src", "-I", idroid / "kernel",
        "-c", idroid / "gpu/host/gpu-host.cpp", "-o", obj)


def build_host(idroid, reims, ndk, out):
    compiler = ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android33-clang++"
    compile_host(idroid, reims, compiler, out / "gpu-host.o")
    run("file", out / "gpu-host.o")
    record = (idroid / "gpu/record/adreno840.igdv").read_bytes()
    magic, wire, region, info, video = struct.unpack_from("<4sIQ20xII", record)
    if magic != b"IGDV" or wire != 3 or len(record) != 48 + info + video:
        raise ValueError("Unexpected iDroid device record")
    print(f"iDroid Adreno 840 recording: wire {wire}, region {region} bytes, info {info}, video {video}")


def build_guest(idroid, reims, sdk16, bootstrap, work):
    userland = ROOT / "userland"
    mini = userland / "libmini"
    run("xcrun", "clang", *TARGET, "-isysroot", sdk16, "-static", "-Os", "-nostdlib",
        "-ffreestanding", "-fno-builtin", "-fno-stack-protector", "-I", mini, "-Wl,-e,_start",
        "-Wl,-pagezero_size,0x100000000", "-o", bootstrap / "sbin/launchd",
        userland / "src/disk_stage0.c", mini / "mini.c", mini / "start.S")
    sdk = subprocess.check_output(["xcrun", "--sdk", "iphoneos", "--show-sdk-path"], text=True).strip()
    run("git", "apply", "--unidiff-zero", HERE / "ios-events.patch", HERE / "ios-surface.patch", cwd=reims)
    source = reims / "guest/bundle/src"
    flags = ["xcrun", "clang++", *TARGET, "-isysroot", sdk, "-std=c++17", "-Os",
             "-I", idroid / "gpu/bundle/compat", "-I", HERE, "-I", source, "-I", reims / GRAPHICS]
    objc = ["-fobjc-arc", "-Wno-unguarded-availability-new", "-Wno-deprecated-declarations",
            "-Wno-objc-protocol-method-implementation", "-Wno-protocol", "-Wno-incomplete-implementation",
            "-Wno-objc-protocol-property-synthesis", "-include", HERE / "domains.h"]

    def compile_source(path):
        obj = work / (path.name + ".o")
        run(*flags, *(objc if path.suffix == ".mm" else []), "-c", path, "-o", obj)
        return obj

    files = sorted(source.glob("*.cpp")) + sorted(source.glob("*.mm"))
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        objects = list(pool.map(compile_source, files))
    bundle = bootstrap / "redwood/lib/Extensions" / BUNDLE
    bundle.mkdir(parents=True)
    binary = bundle / "reims-graphics"
    frameworks = ["-framework", "Foundation", "-framework", "Metal", "-framework", "IOKit", "-framework", "IOSurface"]
    run("xcrun", "clang++", *TARGET, "-isysroot", sdk16, "-bundle", *frameworks,
        "-F", sdk16 / "System/Library/PrivateFrameworks",
        "-framework", "IOGPU", *objects, "-o", binary)
    info = plistlib.loads((source.parent / "Info.plist").read_bytes())
    info.pop("LSMinimumSystemVersion", None)
    info.update(MinimumOSVersion="16.5", CFBundleSupportedPlatforms=["iPhoneOS"])
    (bundle / "Info.plist").write_bytes(plistlib.dumps(info))
    run("codesign", "--force", "--sign", "-", bundle)
    run("codesign", "--verify", bundle)
    run("file", binary)
    print(f"Compiled and linked {len(objects)} translation units")
    probe = bootstrap / "redwood/bin/reims-probe"
    run("xcrun", "clang", *TARGET, "-isysroot", sdk16, "-fobjc-arc", "-Os", "-Wall", "-Werror",
        "-I", reims / "guest/kext/src", *frameworks, "-framework", "CoreFoundation",
        HERE / "probe.m", "-o", probe)
    run("codesign", "--force", "--sign", "-", probe)


def unpack_bootstrap(apk, bootstrap, work):
    read_payload = runpy.run_path(str(HVF / "apk-smoke.py"))["read_payload"]
    with ZipFile(apk) as package:
        kernel, ramdisk = read_payload(package, "assets/qemu/ios.bin", b"kernel", b"ramdisk")
    print("XNU SHA-256", hashlib.sha256(kernel).hexdigest())
    (work / "kernel").write_bytes(kernel)
    (work / "boot.apfs").write_bytes(ramdisk)
    for name in ("dev", "private", "system", "sbin"):
        (bootstrap / name).mkdir(parents=True)
    container = apfs.Container(work / "boot.apfs")
    try:
        volume = container.volumes()[0]
        for name in ("redwood/sbin/init", "redwood/etc/var.skel",
                     "redwood/bin/hello_dyn", "redwood/bin/child"):
            entry = volume.lookup(name)
            if not entry:
                raise ValueError(f"Missing {name} in APK bootstrap")
            inode = volume.inode(entry[0])
            dest = bootstrap / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(inode.contents())
            dest.chmod(inode.mode & 0o777)
    finally:
        container.close()
    (bootstrap / "redwood/etc/rc").write_text("/redwood/bin/reims-probe\n")


@contextmanager
def android_link(args, work, idroid, reims):
    if not args.android:
        yield None
        return
    bootstrap = work / "bootstrap"
    test = bootstrap / "redwood/bin/session-test"
    run("xcrun", "clang", *TARGET, "-isysroot", args.sdk16, "-Os", "-Wall", "-Werror",
        "-I", reims / "guest/kext/src", "-framework", "IOKit", "-framework", "CoreFoundation",
        HERE / "session_test.m", "-o", test)
    run("codesign", "--force", "--sign", "-", test)
    with (bootstrap / "redwood/etc/rc").open("a") as script:
        script.write("/redwood/bin/session-test\n")
    staging = work / "android"
    staging.mkdir()
    with ZipFile(args.apk) as package:
        manifest = json.loads(package.read("assets/reims/build.json"))
        for repo, (commit, _) in SOURCES.items():
            if manifest["sources"][repo] != commit:
                raise ValueError(f"Unexpected Metal runtime version for {repo}")
        shader = package.read("assets/reims/check.metallib")
        if hashlib.sha256(shader).hexdigest() != manifest["sha256"]["check.metallib"]:
            raise ValueError("Unexpected Metal shader digest")
        (work / "bootstrap/redwood/lib/check.metallib").write_bytes(shader)
        for name in ("libhakios_metal_host.so", "libreims_vgpu.so", "libreims_vgpu_compile.so"):
            data = package.read("lib/arm64-v8a/" + name)
            if hashlib.sha256(data).hexdigest() != manifest["sha256"][name]:
                raise ValueError(f"Unexpected Metal runtime digest for {name}")
            (staging / name).write_bytes(data)
            (staging / name).chmod(0o755)
    compiler = args.ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android31-clang++"
    run(compiler, "-O2", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-I", idroid / "kernel",
        "-I", reims / "guest/kext/src", "-I", reims / GRAPHICS, HERE / "host_check.cpp",
        "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-o", staging / "relay")
    adb = ["adb", "-s", args.android]
    name = "hakios-" + secrets.token_hex(10)
    remote = "/data/local/tmp/" + name
    log = args.out / "android.log"
    script = f"""cd {remote} || exit 1
export HOME=$PWD TMPDIR=$PWD LD_LIBRARY_PATH=$PWD
./libhakios_metal_host.so -v @{name} >host.log 2>&1 </dev/null &
host=$!
trap 'kill "$host" 2>/dev/null; wait "$host" 2>/dev/null; cat host.log >&2' EXIT
i=0
until grep -q 'listening on @{name}' host.log; do
    kill -0 "$host" 2>/dev/null && [ "$i" -lt 250 ] || exit 1
    i=$((i+1))
    sleep 0.1
done
./relay @{name} --relay
"""
    run(*adb, "shell", "mkdir", "-m", "700", remote)
    try:
        run(*adb, "push", str(staging) + "/.", remote)
        local, peer = socket.socketpair()
        with local, peer, log.open("wb") as errors:
            relay = subprocess.Popen([*adb, "shell", "-T", script], stdin=peer, stdout=peer, stderr=errors)
            peer.close()
            try:
                if not select.select([local], [], [], 30)[0] or not local.recv(1, socket.MSG_PEEK):
                    raise RuntimeError(f"Android Metal host did not start, see {log}")
                yield local
            finally:
                local.close()
                try:
                    relay.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    relay.kill()
                    relay.wait()
            if relay.returncode:
                raise RuntimeError(f"Android relay exited with {relay.returncode}, see {log}")
    finally:
        run(*adb, "shell", "rm", "-rf", remote)
    verify_android(args.out)


def verify_panels(out, results):
    swaps = [line for line in results if line.startswith("reims: panel ")]
    if swaps != [f"reims: panel swap {i} layers={i} display=1125x2436 completed" for i in (1, 2)]:
        raise RuntimeError(f"Unexpected display swaps {swaps}, see {out}")
    green, red = b"\x00\xff\x00", b"\xff\x00\x00"
    base = green * 563 + red * 562
    overlay = green * 281 + red * 282 + green * 281 + red * 281
    for index in (1, 2):
        path = out / f"panel-{index}.ppm"
        with path.open("rb") as image:
            if [image.readline() for _ in range(3)] != [b"P6\n", b"1125 2436\n", b"255\n"]:
                raise RuntimeError(f"Unexpected display format in {path}")
            for y in range(2436):
                expected = overlay if index == 2 and 609 <= y < 1827 else base
                if image.read(len(expected)) != expected:
                    raise RuntimeError(f"Display row {y} did not match in {path}")
            if image.read(1):
                raise RuntimeError(f"Extra display data in {path}")
    print("Verified RGBA scanout and BGRA overlay across both 1125x2436 frames")


def verify_android(out):
    log = out / "android.log"
    host = log.read_text(errors="replace")
    results = (out / "guest.log").read_text(errors="replace").splitlines()
    verify_panels(out, results)
    layouts = re.findall(r"reims host (size=\d+ alignment=\d+)", host)
    if (len(layouts) != 3 or [f"reims: texture {layout}" for layout in layouts] !=
            [line for line in results if line.startswith("reims: texture size=")] or
            host.count("reims host texture lifecycle verified") != 2):
        raise RuntimeError(f"Missing guest or host texture confirmation, see {out}")
    limit = re.search(r"reims: session limit (\d+) verified", "\n".join(results))
    if not limit or "reims: session reopen and zero fill verified" not in results:
        raise RuntimeError(f"Session capacity or page reuse check failed, see {out}")
    capacity = int(limit[1])
    sessions = re.findall(r"reims relay (opened|closed) slot=(\d+) client=(\d+)", host)
    opened = [(int(slot), client) for op, slot, client in sessions if op == "opened"]
    released = [(int(slot), client) for op, slot, client in sessions if op == "closed"]
    slots = list(range(capacity))
    if (capacity < 2 or [slot for slot, _ in opened] != [0, 1, 1] + slots + slots[::-1] or
            len({client for _, client in opened}) != len(opened) or sorted(opened) != sorted(released)):
        raise RuntimeError(f"Unexpected session cleanup, see {log}")
    parent, abrupt, normal = [client for _, client in opened[:3]]
    if sessions[:6] != [("opened", "0", parent), ("opened", "1", abrupt), ("closed", "1", abrupt),
                        ("opened", "1", normal), ("closed", "1", normal), ("closed", "0", parent)]:
        raise RuntimeError(f"Unexpected session reuse, see {log}")
    contexts = dict(re.findall(r"gpu-host: client (\d+): context (\d+) at unit", host))
    closed = dict(re.findall(r"gpu-host: context (\d+) closed \((\d+) queues,", host))
    remaining_queues = {parent: "1", abrupt: "2", normal: "1"}
    for _, client in opened:
        if closed.get(contexts.get(client)) != remaining_queues.get(client, "0"):
            raise RuntimeError(f"Missing context cleanup for client {client}, see {log}")
    event = re.search(r"reims event export name=([1-9]\d*) ", host)
    if not event:
        raise RuntimeError(f"Missing event export, see {log}")
    name = event[1]
    events = [line for line in host.splitlines() if line.startswith("reims event ")]
    if events != [f"reims event export name={name} client={abrupt} value=0",
                  f"reims event import name={name} client={parent} value=7",
                  f"reims event import name={name} client={normal} value=7",
                  f"reims event released name={name}"]:
        raise RuntimeError(f"Unexpected event lifetime {events}, see {log}")
    if not (host.index(events[0]) < host.index(f"reims relay closed slot=1 client={abrupt}\n") <
            host.index(events[1]) < host.index(events[2]) <
            host.index(f"reims relay closed slot=1 client={normal}\n") < host.index(events[3])):
        raise RuntimeError(f"Event lifetime did not span both child exits, see {log}")
    if not all(line in results for line in ["reims: event survived exporter exit at 7",
                                            "reims: peer imported event at 7",
                                            "reims: cross-process GPU event notification at 19 verified",
                                            "reims: invalid event requests rejected"]):
        raise RuntimeError(f"Missing guest event verification, see {out}")
    if "its close was answered" in host:
        raise RuntimeError(f"Host failed to close context, see {log}")
    frames = [line for line in results if line.startswith(("reims: IOSurface ", "reims: child "))]
    if frames != ["reims: IOSurface GPU frame 0 verified"] * 2 + [
            "reims: child abrupt exited", "reims: IOSurface CPU frame 1 and padding verified",
            "reims: IOSurface GPU frame 1 verified", "reims: child normal exited",
            "reims: IOSurface CPU frame 2 and padding verified", "reims: IOSurface GPU frame 2 verified"]:
        raise RuntimeError(f"Unexpected IOSurface readback {frames}, see {out}")
    completions = re.findall(r"reims host completed id=(\d+) seq=(\d+) status=(\d+) error=(\d+)", host)
    if len({c[0] for c in completions}) != 9 or [c[1:] for c in completions] != [
            (str(i), "0", "0") for i in (1, 1, 2, 3, 1, 2, 3, 2, 3)]:
        raise RuntimeError(f"Unexpected command completions {completions}, see {log}")
    expected = ["reims: default=RgfxMetalDevice registry verified", "reims: private texture 64x16 RGBA8",
                "reims: queue created", "reims: blit verified",
                "reims: 1024 compute results verified", "reims: 1024 pixels and 2048 guard words verified"]
    if not all(results.count(line) == 3 for line in expected) or "reims: parent buffer preserved" not in results:
        raise RuntimeError(f"Missing iOS default device or GPU readback, see {out}")
    print(f"Verified IOSurface sharing, GPU events, three Metal clients, nine Vulkan completions and the {capacity}-session limit")


def run_guest(work, bootstrap, disk, out, link, kernel):
    run(sys.executable, "-B", APFS / "mkapfs.py", "-z", "-o", work / "test.apfs", f"Bootstrap={bootstrap}")
    run("bash", HVF / "build.sh", env={**os.environ, "OUT": str(work), "HVF_VULKAN": "0"})
    extra = {}
    if link:
        fd = link.fileno()
        extra = {"pass_fds": (fd,), "env": {**os.environ, "HAKIOS_REIMS_FD": str(fd),
                                           "HAKIOS_REIMS_PANEL": str(out.resolve())}}
    command = [work / "xnu_boot", "--disk-boot", kernel or work / "kernel", work / "test.apfs", disk]
    log = out / "guest.log"
    finished = False
    with log.open("wb") as output, subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **extra) as vm:
        try:
            for line in vm.stdout:
                output.write(line)
                if line.startswith(b"reims: "):
                    print(line.decode(errors="replace").strip(), flush=True)
                if line.strip() == b"reims: probe finished":
                    finished = True
                if line.strip() == b"=== init: done ===":
                    break
        finally:
            if vm.poll() is None:
                vm.terminate()
    if not finished:
        raise RuntimeError(f"Guest driver probe did not complete, see {log}")
    print(f"Guest probe completed. Log: {log}")


def main():
    parser = argparse.ArgumentParser(description="Test loading the reims Metal bundle in HakiOS on Apple Silicon")
    parser.add_argument("--android", metavar="SERIAL", help="Run Metal commands and verify Vulkan readback via adb")
    parser.add_argument("--kernel", type=Path, help="Boot a local XNU kernel in place of the APK kernel")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--system-disk", type=Path, default=ROOT / "userland/system.apfs")
    parser.add_argument("--sdk16", type=Path, default=ROOT / "xnu-deps/theos-mac/sdks/iPhoneOS16.5.sdk")
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--archives", type=Path, help="Directory of pinned iDroid.tar.gz and reims-vgpu.tar.gz")
    args = parser.parse_args()
    for path in (args.apk, args.system_disk, args.sdk16, args.ndk, args.kernel):
        if path is not None and not path.exists():
            parser.error(f"Missing input: {path}")
    args.out.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="hakios-reims-") as tmp:
        work = Path(tmp)
        bootstrap = work / "bootstrap"
        unpack_bootstrap(args.apk, bootstrap, work)
        idroid, reims = prepare(work, args.archives)
        build_host(idroid, reims, args.ndk, args.out)
        build_guest(idroid, reims, args.sdk16, bootstrap, work)
        if args.kernel:
            print("Override XNU SHA-256", hashlib.sha256(args.kernel.read_bytes()).hexdigest())
        with android_link(args, work, idroid, reims) as link:
            run_guest(work, bootstrap, args.system_disk, args.out, link, args.kernel)


if __name__ == "__main__":
    main()
