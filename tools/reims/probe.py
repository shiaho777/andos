import argparse
from bisect import bisect_left
import concurrent.futures
from contextlib import contextmanager
import hashlib
import json
import math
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
    run("git", "apply", HERE / "pipeline-label.patch", cwd=idroid)
    run("git", "apply", HERE / "host-shutdown.patch", cwd=idroid)
    run("git", "apply", HERE / "host-cache.patch", cwd=idroid)
    run("git", "apply", HERE / "host-context-close.patch", cwd=idroid)
    run("git", "apply", HERE / "host-event-shutdown.patch", cwd=idroid)
    run("git", "apply", HERE / "host-texture.patch", cwd=idroid)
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


def build_guest(idroid, reims, sdk16, bootstrap, work, pipelines=False, draw_error=False):
    userland = ROOT / "userland"
    mini = userland / "libmini"
    run("xcrun", "clang", *TARGET, "-isysroot", sdk16, "-static", "-Os", "-nostdlib",
        "-ffreestanding", "-fno-builtin", "-fno-stack-protector", "-I", mini, "-Wl,-e,_start",
        "-Wl,-pagezero_size,0x100000000", "-o", bootstrap / "sbin/launchd",
        userland / "src/disk_stage0.c", mini / "mini.c", mini / "start.S")
    sdk = subprocess.check_output(["xcrun", "--sdk", "iphoneos", "--show-sdk-path"], text=True).strip()
    run("git", "apply", "--unidiff-zero", HERE / "ios-events.patch", HERE / "ios-surface.patch",
        HERE / "ios-profile.patch", HERE / "ios-pipeline.patch", HERE / "ios-avc.patch",
        HERE / "ios-texture.patch", cwd=reims)
    run("git", "apply", "--unidiff-zero", HERE / "ios-argument-texture.patch", cwd=reims)
    run("git", "apply", "--unidiff-zero", HERE / "ios-pvrtc.patch", cwd=reims)
    air = work / "pvrtc.air"
    library = work / "pvrtc.metallib"
    run("xcrun", "-sdk", "iphoneos", "metal", "-target", "air64-apple-ios16.5",
        "-c", HERE / "pvrtc.metal", "-o", air)
    run("xcrun", "-sdk", "iphoneos", "metallib", air, "-o", library)
    data = library.read_bytes()
    rows = [",".join(map(str, data[i:i + 32])) for i in range(0, len(data), 32)]
    (work / "hk_pvrtc_data.h").write_text("static const unsigned char hkPVBytes[] = {\n" +
                                         ",\n".join(rows) + "\n};\n")
    source = reims / "guest/bundle/src"
    flags = ["xcrun", "clang++", *TARGET, "-isysroot", sdk, "-std=c++17", "-Os",
             "-I", idroid / "gpu/bundle/compat", "-I", HERE, "-I", work, "-I", source, "-I", reims / GRAPHICS]
    objc = ["-fobjc-arc", "-Wno-unguarded-availability-new", "-Wno-deprecated-declarations",
            "-Wno-objc-protocol-method-implementation", "-Wno-protocol", "-Wno-incomplete-implementation",
            "-Wno-objc-protocol-property-synthesis", "-include", HERE / "domains.h"]

    def compile_source(path):
        obj = work / (path.name + ".o")
        run(*flags, *(objc if path.suffix == ".mm" else []), "-c", path, "-o", obj)
        return obj

    files = sorted(source.glob("*.cpp")) + sorted(source.glob("*.mm")) + [
        HERE / "pvrtc.mm", HERE / "pipeline_library.mm", HERE / "avc_guest.mm", HERE / "avc_samples.mm", HERE / "avc_vt.mm"]
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        objects = list(pool.map(compile_source, files))
    bundle = bootstrap / "redwood/lib/Extensions" / BUNDLE
    bundle.mkdir(parents=True)
    binary = bundle / "reims-graphics"
    frameworks = ["-framework", "Foundation", "-framework", "Metal", "-framework", "IOKit", "-framework", "IOSurface",
                  "-framework", "CoreMedia", "-framework", "CoreVideo", "-framework", "VideoToolbox"]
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
    if pipelines:
        invalid = bootstrap / "redwood/lib/invalid.pipelinelib"
        invalid.mkdir()
        (invalid / "pipelines.desc").write_bytes(bytes(5348))
        (invalid / "functions").write_bytes(bytes(158384))
    run("xcrun", "clang", *TARGET, "-isysroot", sdk16, "-fobjc-arc", "-Os", "-Wall", "-Werror",
        *(["-DHK_TEST_PIPELINES"] if pipelines else []),
        *(["-DHK_TEST_DRAW_ERROR"] if draw_error else []),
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


def add_media_client(work, sdk, mode, out, *, step_luma=False):
    image = work / "test.apfs"
    root = work / "media"
    root.mkdir()
    links = []
    disk = apfs.Container(image)
    try:
        volume = disk.volumes()[0]
        for path, name, oid, kind in apfs.walk(volume, apfs.ROOT_DIR_INO_NUM):
            if not name or name in (".", "..") or "/" in name:
                raise ValueError(f"Invalid bootstrap entry {path}")
            item = root / path[1:]
            node = volume.inode(oid)
            if kind == 4:
                item.mkdir()
            elif kind == 8:
                with item.open("xb") as target:
                    target.write(node.contents())
            elif kind == 10:
                links.append((item, node.symlink_target_bytes()))
                continue
            else:
                raise ValueError(f"Unsupported bootstrap entry {path}")
            item.chmod(node.mode & 0o777)
    finally:
        disk.close()
    client = root / "redwood/bin/media-test"
    job = root / "redwood/LaunchDaemons/com.hakios.media-test.plist"
    if client.exists() or job.exists() or not (job.parent / "com.apple.mediaserverd.plist").is_file():
        raise ValueError("Expected a Metal image with mediaserverd and no preinstalled media test")
    frameworks = ["-framework", "Foundation", "-framework", "CoreMedia", "-framework", "CoreVideo"]
    flags = ["-fobjc-arc", "-Os", "-Wall", "-Werror"]
    app = {"prism": "Prism", "luma": "Luma", "luma-xpc": "Luma"}.get(mode)
    if app:
        archive = client.with_name(f"{app}.ipa")
        if archive.exists():
            raise ValueError(f"Unexpected preinstalled {app} archive")
        build_fixture = runpy.run_path(str(ROOT / "tools/android/fixtures/build_orbit.py"))["build_fixture"]
        library = None
        if mode == "luma-xpc":
            library = client.with_name("luma.metallib")
            service = client.with_name("luma-service")
            label = "com.hakios.luma-renderer"
            plist = job.with_name(label + ".plist")
            if any(path.exists() for path in (service, library, plist)):
                raise ValueError("Unexpected preinstalled Luma service")
            run("xcrun", "clang", *TARGET, "-isysroot", sdk, *flags, "-framework", "Foundation",
                "-framework", "Metal", HERE / "luma_service.m", "-o", service)
            run("codesign", "--force", "--sign", "-", service)
            plist.write_bytes(plistlib.dumps(dict(Label=label, ProgramArguments=["/redwood/bin/luma-service"],
                UserName="mobile", StandardErrorPath="/dev/console", StandardOutPath="/dev/console",
                POSIXSpawnType="Interactive", MachServices={label: True})))
        build_fixture(archive, sdk, app, renderer_library=library, step_luma=step_luma)
        if library:
            with ZipFile(archive) as package:
                if any(name.endswith((".metallib", ".air")) for name in package.namelist()):
                    raise ValueError("Unexpected local shaders in XPC client")
        (out / archive.name).write_bytes(archive.read_bytes())
    elif mode in ("asset", "player", "hevc", "hevc-b"):
        clip = client.with_name("clip.mp4")
        if clip.exists():
            raise ValueError("Unexpected preinstalled test movie")
        frameworks.extend(["-framework", "AVFoundation"])
        if mode in ("hevc", "hevc-b"):
            from hevc_mp4 import make_hevc
            make_hevc(clip, os.environ.get("FFMPEG", "ffmpeg"), mode == "hevc-b")
            if mode == "hevc-b":
                flags.append("-DHK_TEST_REORDER")
            flags.append("-DHK_TEST_HEVC")
            mode = "asset"
        else:
            run("xcrun", "clang", *flags, *frameworks, HERE / "avc_mp4.m", "-o", work / "movie")
            run(work / "movie", clip, *(["--player"] if mode == "player" else []))
        frameworks.extend(["-framework", "QuartzCore" if mode == "player" else "Metal"])
    else:
        frameworks.extend(["-framework", "VideoToolbox"])
    source = HERE / ("app_test.m" if app else f"{mode}_test.m")
    run("xcrun", "clang", *TARGET, "-isysroot", sdk, *flags, *frameworks, source, "-o", client)
    settings = dict(Label="com.hakios.media-test", ProgramArguments=["/redwood/bin/media-test"],
                    StandardErrorPath="/dev/console", StandardOutPath="/dev/console",
                    RunAtLoad=True, POSIXSpawnType="Interactive")
    signing = []
    if app:
        settings["ProgramArguments"].append(app)
        signing = ["--entitlements", ROOT / "userland/src/apk_install.entitlements"]
    else:
        settings["UserName"] = "mobile"
    run("codesign", "--force", "--sign", "-", *signing, client)
    job.write_bytes(plistlib.dumps(settings))
    for path, target in links:
        path.symlink_to(os.fsdecode(target))
    run(sys.executable, "-B", APFS / "mkapfs.py", "-z", "-o", image, f"Bootstrap={root}")


@contextmanager
def android_link(args, work, idroid, reims):
    if not args.android:
        yield None
        return
    if not args.springboard:
        bootstrap = work / "bootstrap"
        test = bootstrap / "redwood/bin/session-test"
        run("xcrun", "clang", *TARGET, "-isysroot", args.sdk16, "-Os", "-Wall", "-Werror",
            "-I", reims / "guest/kext/src", "-framework", "IOKit", "-framework", "CoreFoundation",
            "-fobjc-arc", "-framework", "Foundation", "-framework", "IOSurface",
            *(["-DHK_TEST_PIPELINES"] if args.pipelines else []),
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
        if args.springboard:
            image = "assets/reims/springboard.bin"
            if image not in package.namelist():
                raise ValueError("Rebuild the Metal runtime with --springboard-root")
            if hashlib.sha256(package.read(image)).hexdigest() != manifest["sha256"]["springboard.bin"]:
                raise ValueError("Unexpected SpringBoard boot image digest")
            read_payload = runpy.run_path(str(HVF / "apk-smoke.py"))["read_payload"]
            kernel, ramdisk = read_payload(package, image, b"kernel", b"ramdisk")
            (work / "kernel").write_bytes(kernel)
            (work / "test.apfs").write_bytes(ramdisk)
            if args.media:
                add_media_client(work, args.sdk16, args.media, args.out)
            print("SpringBoard XNU SHA-256", hashlib.sha256(kernel).hexdigest())
        else:
            shaders = ["check.metallib", "video.metallib"]
            if args.pipelines:
                shaders.extend(("xr_fetch.metallib", "xr_write.metallib"))
            for name in shaders:
                path = "assets/reims/" + name
                if path not in package.namelist():
                    raise ValueError(f"Rebuild the Metal runtime and APK with {name}")
                shader = package.read(path)
                if hashlib.sha256(shader).hexdigest() != manifest["sha256"].get(name):
                    raise ValueError(f"Unexpected Metal shader digest for {name}")
                (work / "bootstrap/redwood/lib" / name).write_bytes(shader)
        for name in ("libhakios_metal_host.so", "libreims_vgpu.so", "libreims_vgpu_compile.so"):
            data = package.read("lib/arm64-v8a/" + name)
            if hashlib.sha256(data).hexdigest() != manifest["sha256"][name]:
                raise ValueError(f"Unexpected Metal runtime digest for {name}")
            (staging / name).write_bytes(data)
            (staging / name).chmod(0o755)
    compiler = args.ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android31-clang++"
    run(compiler, "-O2", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-I", idroid / "kernel",
        "-I", reims / "guest/kext/src", "-I", reims / GRAPHICS, HERE / "host_check.cpp",
        "-lmediandk", "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-o", staging / "relay")
    adb = ["adb", "-s", args.android]
    name = "hakios-" + secrets.token_hex(10)
    remote = "/data/local/tmp/" + name
    log = args.out / "android.log"
    script = f"""cd {remote} || exit 1
export HOME=$PWD TMPDIR=$PWD LD_LIBRARY_PATH=$PWD
./libhakios_metal_host.so -v @{name} >host.log 2>&1 </dev/null &
host=$!
trap 'result=$?; kill "$host" 2>/dev/null || result=1; wait "$host" || result=1; cat host.log >&2; exit "$result"' EXIT
i=0
until grep -q 'listening on @{name}' host.log; do
    kill -0 "$host" 2>/dev/null && [ "$i" -lt 250 ] || exit 1
    i=$((i+1))
    sleep 0.1
done
./relay @{name} {"--relay-widgets" if args.widgets else "--relay"}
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
                    relay.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    relay.kill()
                    relay.wait()
            if relay.returncode:
                raise RuntimeError(f"Android relay exited with {relay.returncode}, see {log}")
            shutdown = [line for line in log.read_text(errors="replace").splitlines()
                        if line.startswith(("gpu-host: device released", "gpu-host: quiesced ("))]
            if shutdown != ["gpu-host: device released", "gpu-host: quiesced (clean)"]:
                raise RuntimeError(f"Vulkan host did not confirm device release and clean shutdown, see {log}")
            if args.widgets:
                run(*adb, "pull", remote + "/rings.bgra", args.out / "rings.bgra")
    finally:
        run(*adb, "shell", "rm", "-rf", remote)
    if args.springboard:
        verify_springboard(args.out, args.widgets)
        if args.media:
            guest = (args.out / "guest.log").read_text(errors="replace")
            host = log.read_text(errors="replace")
            if args.media in ("luma", "luma-xpc"):
                verify_luma(args.out, guest, host if args.media == "luma-xpc" else None)
                print("Verified foreground CAMetalLayer drawable and UIKit overlay")
            elif args.media == "prism":
                verify_prism(args.out, guest, host)
                print("Verified foreground AVPlayerLayer across six displayed frames and 396 BT.709 blocks")
            elif args.media == "player":
                verify_player(guest, host)
                print("Verified AVPlayer pause, exact seek, two end notifications and 10 NV12 frames")
            elif args.media in ("asset", "hevc", "hevc-b"):
                codec = "AVC" if args.media == "asset" else "HEVC"
                verify_asset(guest, host, codec, reordered=args.media == "hevc-b")
                label = "HEVC MP4" if codec == "HEVC" else "MP4"
                print(f"Verified {label}, full and ranged AVAssetReader output and 18 Metal plane readbacks")
            else:
                verify_media(guest, host)
                print("Verified two concurrent MediaCodec sessions, fallback and reopen across 24 VideoToolbox frames")
    else:
        verify_android(args.out, args.pipelines, args.draw_error)


def check_shader(volume, path, expected):
    entry = volume.lookup(path)
    if not entry:
        raise ValueError(f"Missing {path}. Rebuild the iOS 16.5 system disk with the updated file list")
    digest = hashlib.sha256(volume.inode(entry[0]).contents()).hexdigest()
    if digest != expected:
        raise ValueError(f"Unexpected iOS 16.5 {path} SHA-256 {digest}")


def check_board_shaders(disk, pipelines_only=False, widgets=False):
    shaders = {
        "Frameworks/QuartzCore.framework": "d7cdaaaf3e496bbed67ca83193075e2e0f040aee6567a278587cd81dbd5c4eb9",
        "Frameworks/MetalPerformanceShaders.framework/Frameworks/MPSImage.framework":
            "1d7052b40e8e1dcb4cd918039636626f233b7e5d516cb123dc5054ad84afe30d",
        "PrivateFrameworks/RenderBox.framework":
            "e8f7055c1603842bd8c63b5e2e2b1687db34b29008816977dd7409f71a29c2aa",
        "PrivateFrameworks/SiriUICore.framework":
            "8238c879231e88a6f538ff1c963a18879fa6039990e673046876ea1043d4bd17",
    }
    rings = "PrivateFrameworks/ActivityRingsUI.framework"
    if pipelines_only or widgets:
        shaders[rings] = "5004c343f2bd79f4683cca92e5ab84164249f3f124c2255140b9a21176056e1e"
    container = apfs.Container(disk)
    try:
        volume = container.volumes()[0]
        for framework, expected in shaders.items():
            if framework == rings:
                files = ("ARUIPrecompiledPipeline.pipelinelib/pipelines.desc",)
            elif framework in ("Frameworks/QuartzCore.framework", "PrivateFrameworks/RenderBox.framework"):
                files = ("default.pipelinelib/pipelines.desc", "default.pipelinelib/functions")
            elif pipelines_only:
                continue
            else:
                files = ()
            for name in files:
                path = f"System/Library/{framework}/{name}"
                if not volume.lookup(path):
                    raise ValueError(f"Missing {path}. Rebuild the iOS 16.5 system disk")
            check_shader(volume, f"System/Library/{framework}/default.metallib", expected)
        if pipelines_only:
            vector = "System/Library/PrivateFrameworks/VectorKit.framework"
            check_shader(volume, f"{vector}/default.metallib",
                         "01a596ec19fb6ee820d0171e56d2ff85056455826957610706ad6273379c564e")
            check_shader(volume, f"{vector}/metal_libraries/AlloyCommonLibrary.metallib",
                         "5c6b08fa021a04c6f497145964e58c58b2eee0dce22aba380d95135da73dc6eb")
    finally:
        container.close()


def verify_rings(out):
    side = 258
    radii = (26, 54.5, 63.5, 92, 101, 129.5)
    counts = {b"E": 0, b"F": 0}
    with (out / "rings.bgra").open("rb") as capture:
        while kind := capture.read(1):
            pixels = capture.read(side * side * 4)
            if kind not in counts or len(pixels) != side * side * 4:
                raise RuntimeError(f"Malformed ActivityRingsUI readback in {out}")
            name, opacity = ("empty", 38) if kind == b"E" else ("fill", 255)
            edges = [0] * len(radii)
            for i, (b, g, r, alpha) in enumerate(struct.iter_unpack("4B", pixels)):
                x, y = i % side, i // side
                radius = math.hypot(x + 0.5 - side / 2, y + 0.5 - side / 2)
                color = alpha if kind == b"E" else 0
                if abs(b - color) > 2 or abs(g - color) > 2 or abs(r - color) > 2 or alpha > opacity + 2:
                    raise RuntimeError(f"Unexpected {name} ring color at ({x}, {y}) in {out}")
                index = bisect_left(radii, radius - 1.5)
                if index < len(radii) and radii[index] <= radius + 1.5:
                    if 2 < alpha < opacity - 2:
                        edges[index] += 1
                else:
                    expected = opacity if index % 2 else 0
                    if abs(alpha - expected) > 2:
                        raise RuntimeError(f"Unexpected {name} ring opacity at ({x}, {y}) in {out}")
            if min(edges) < 20:
                raise RuntimeError(f"Missing {name} ring edge coverage {edges} in {out}")
            if not counts[kind]:
                header = f"P5\n{side} {side}\n255\n".encode()
                (out / f"rings-{name}-alpha.pgm").write_bytes(header + pixels[3::4])
            counts[kind] += 1
    if not all(counts.values()):
        raise RuntimeError(f"Missing empty or filled ActivityRingsUI readback in {out}")
    print(f"Verified ActivityRingsUI pixels across {counts[b'E']} empty and {counts[b'F']} filled textures")


def verify_bgra(guest, host, pipelines):
    modes = re.findall(r"reims: QuartzCore BGRA attachments=(\d+) mode=(\S+)", host)
    created = re.findall(r"reims: QuartzCore generic pipeline created: (PBGRA\S+)", guest)
    fallback = "reims: QuartzCore specialized fallback: " if pipelines else "Metal failed to load render pipeline: pipeline="
    failed = re.findall(re.escape(fallback) + r"(PBGRA\S+)", guest)
    names = {"2": "PBGRAXm_A2Xghfc", "3": "PBGRAXmw_A3Xghfc"}
    if any(n not in names or mode not in ("cached", "miss", "on-demand") for n, mode in modes):
        raise RuntimeError("Unexpected QuartzCore BGRA pipeline decision")
    if sorted(created) != sorted(names[n] for n, mode in modes if mode != "miss"):
        raise RuntimeError("QuartzCore BGRA pipeline creation disagrees with the Vulkan host")
    if (sorted(failed) != sorted(names[n] for n, mode in modes if mode == "miss") or
            len(failed) != host.count("gpu-host: render pipeline requires compilation:")):
        raise RuntimeError("QuartzCore BGRA fallback without a matching Vulkan cache miss")
    if (pipelines and sorted(created + failed) != sorted(names.values())) or names["2"] not in created + failed:
        raise RuntimeError("Missing QuartzCore BGRA pipeline request")
    return len(failed)


def media_service(guest, kind, codec="AVC"):
    clients = re.findall(rf"^reims: {kind} client pid=([1-9]\d*)$", guest, re.M)
    servers = set(re.findall(rf"^hakios: mediaserverd: {codec} pid=([1-9]\d*) MediaCodec=", guest, re.M))
    if len(clients) != 1 or len(servers) != 1 or clients[0] in servers:
        raise RuntimeError("Expected separate, stable VideoToolbox client and server")
    if (guest.count(f"hakios: mediaserverd: MediaCodec {codec} registration status=0") != 1 or
            "userabort: mediaserverd[" in guest or "userabort: media-test[" in guest or
            re.search(r"com\.apple\.mediaserverd \[\d+\].*exited due to", guest)):
        raise RuntimeError("Media service failed or restarted")
    markers = [line for line in guest.splitlines() if line.startswith((f"reims: {kind} ", f"hakios: mediaserverd: {codec} pid="))]
    return clients[0], f"hakios: mediaserverd: {codec} pid={servers.pop()} MediaCodec=", markers


def verify_decodes(host, sessions, allow_open=False, codec="AVC"):
    records = [line for line in host.splitlines() if line.startswith(f"reims {codec} ")]
    offset = 0
    for session in sessions:
        tags = range(1, session + 1) if isinstance(session, int) else session
        end = offset + len(tags) + 1
        if (end > len(records) or not re.fullmatch(rf"reims {codec} decoder=\S+ size=176x96", records[offset]) or
                records[offset + 1:end] != [f"reims {codec} frame pts={i} bytes=25344" for i in tags]):
            raise RuntimeError(f"Unexpected MediaCodec records {records}")
        if end < len(records) and records[end] == f"reims {codec} closed":
            offset = end + 1
        elif allow_open and end == len(records):
            offset = end
        else:
            raise RuntimeError("MediaCodec session did not close")
    if offset != len(records):
        raise RuntimeError(f"Unexpected extra MediaCodec records {records[offset:]}")


def verify_media(guest, host):
    client, selected, markers = media_service(guest, "media")

    def finished(number):
        return f"reims: media session {number} verified 6 frames, 152064 NV12 bytes, timing and BT.709"

    if markers != [f"reims: media client pid={client}", selected + "1", selected + "1", selected + "0",
                   "reims: media fallback verified 6 frames with both sessions open",
                   finished(2), finished(1), selected + "1", finished(3),
                   "reims: media default VideoToolbox sessions verified"]:
        raise RuntimeError(f"Unexpected default VideoToolbox results {markers}")
    lines = [line for line in host.splitlines() if line.startswith("reims AVC ")]
    peer = [line for line in lines if line.startswith("reims AVC peer ")]
    primary = [line for line in lines if not line.startswith("reims AVC peer ")]
    verify_decodes("\n".join(primary), (6, 6))
    verify_decodes("\n".join(peer).replace("reims AVC peer ", "reims AVC "), (6,))
    if (lines[:2] != [primary[0], peer[0]] or lines.index(primary[1]) >= lines.index(peer[6]) or
            lines.index(peer[1]) >= lines.index(primary[5]) or lines.index(peer[-1]) >= lines.index(primary[6])):
        raise RuntimeError("Expected interleaved MediaCodec frames and a final frame after the second decoder closes")


LUMA_SCENES = (0, 2, 1, 0, 2, 1)


def verify_luma_xpc(guest, host, app_pid):
    events = [line for line in guest.splitlines() if line.startswith("reims: renderer ")]
    service = re.fullmatch(rf"reims: renderer pid=([1-9]\d*) client={app_pid}", events[0]) if events else None
    if not service or service[1] == app_pid:
        raise RuntimeError(f"Unexpected Luma renderer connection {events}")
    pid = service[1]
    exits = list(re.finditer(r"com\.hakios\.luma-renderer \[(\d+)\].*?exited due to (.+)$", guest, re.M))
    expected = [f"reims: renderer completed pid={pid} scene={scene} signal={2*i+1} readback={576 if i else 0}"
                for i, scene in enumerate(LUMA_SCENES)]
    if (events[1:] != expected or
            guest.count(f"Successfully spawned luma-service[{pid}] because ipc (mach)") != 1 or
            len(exits) != 1 or exits[0].groups() != (pid, "exit(0)") or "userabort: luma-service[" in guest or
            not (guest.index(events[0]) < guest.index(events[-1]) < exits[0].start() < guest.index("reims: luma rendered"))):
        raise RuntimeError(f"Unexpected Luma renderer lifetime {events}")

    def transfer(prefix, status, release):
        lines = [line[len(prefix):] for line in host.splitlines() if line.startswith(prefix)]
        pattern = (rf"export name=([1-9]\d*) client=([1-9]\d*) {status}\n"
                   rf"import name=\1 client=([1-9]\d*) {status}\n{release} name=\1")
        match = re.fullmatch(pattern, "\n".join(lines))
        if not match or match[2] == match[3]:
            raise RuntimeError(f"Unexpected Luma {prefix}lifetime {lines}")
        return match[2], match[3]

    producer, consumer = transfer("reims event ", "value=0", "released")
    if transfer("gpu-host: shared texture ", "status=0", "release") != (producer, consumer):
        raise RuntimeError("Luma texture and event used different clients")
    contexts = {client: int(context) for client, context in
                re.findall(r"gpu-host: client (\d+): context (\d+) at unit", host)}
    closes = list(re.finditer(rf"^reims relay closed slot=\d+ client={producer}$", host, re.M))
    if len(closes) != 1 or producer not in contexts or consumer not in contexts or contexts[producer] == contexts[consumer]:
        raise RuntimeError("Missing distinct Luma contexts or renderer disconnect")
    completed = r"^reims host completed id=\d+ seq=(\d+) status=0 error=0 queue=(\d+)$"
    for client in (producer, consumer):
        commands = [m for m in re.finditer(completed, host, re.M) if int(m[2]) >> 40 == contexts[client]]
        if (len({m[2] for m in commands}) != 1 or
                [int(m[1]) for m in commands] != list(range(1, len(LUMA_SCENES) + 1)) or
                [m.start() > closes[0].start() for m in commands] != [False] * (len(LUMA_SCENES) - 1) + [client == consumer]):
            raise RuntimeError(f"Unexpected GPU work for Luma client {client}")


def verify_luma(out, guest, xpc_host=None):
    events = [line for line in guest.splitlines() if line.startswith("reims: luma ")]
    if events != ["reims: luma installed org.hakios.luma", "reims: luma open requested", "reims: luma rendered"]:
        raise RuntimeError(f"Unexpected Luma results {events}")
    clients = re.findall(r"UIKitApplication:org\.hakios\.luma\[.*?Successfully spawned Luma\[(\d+)\]", guest)
    states = re.findall(r"<sceneID:org\.hakios\.luma-default> .* -> (\w+)", guest)
    if (len(clients) != 1 or not states or states[-1] != "foreground" or
            re.search(r"userabort: (Luma|media-test)\[|UIKitApplication:org\.hakios\.luma.*exited due to", guest)):
        raise RuntimeError("Luma did not remain in the foreground")
    created = rf"MiniIOSurface: Luma\[{clients[0]}\] created surface ([1-9]\d*): 670x730 'BGRA'"
    surfaces = {match[1]: match.start() for match in re.finditer(created, guest)}
    swaps = re.finditer(r"MiniIOMobileFramebuffer: swap #\d+: surfaces in layers 0x3 now .*?: (\d+) ([1-9]\d*) 0 0", guest)
    if not any(s[1] != s[2] and s[1] in surfaces and surfaces[s[1]] < s.start() for s in swaps):
        raise RuntimeError("Luma drawable was not presented beneath a UIKit layer")
    if xpc_host is not None:
        verify_luma_xpc(guest, xpc_host, clients[0])
        verify_captures(guest, "Luma", len(LUMA_SCENES))
        previous = {}
        for frame, scene in enumerate(LUMA_SCENES):
            x = 444 - 60 * frame
            canvas = verify_luma_panel(out / f"luma-{frame}.ppm", scene, x)
            if scene in previous:
                old, old_x = previous[scene]
                compare_luma_scene(old, canvas, old_x, x)
            previous[scene] = canvas, x
        final_canvas, final_x = previous[1]
        if verify_luma_panel(out / "springboard.ppm", 1, final_x) != final_canvas:
            raise RuntimeError("Luma canvas changed after the last presentation")
        print("Verified six NSXPC frames, five star readbacks and the final handoff after renderer exit")
    else:
        verify_luma_panel(out / "springboard.ppm", 1, None)


def compare_luma_scene(first, second, old_x, new_x):
    first = bytearray(first)
    for y in range(735, 771):
        radius = 18 if 747 <= y < 759 else 6
        for x in (old_x, new_x):
            start = ((y - 648) * 1005 + x - 60 - radius) * 3
            first[start:start + radius * 6] = second[start:start + radius * 6]
    if first != second:
        raise RuntimeError("Repeated Luma scene changed outside the moving star")


def verify_luma_panel(path, scene, star_x):
    if not path.is_file():
        raise RuntimeError(f"Missing Luma screenshot {path}")
    panel = path.read_bytes()
    header = b"P6\n1125 2436\n255\n"
    if len(panel) != len(header) + 1125 * 2436 * 3 or not panel.startswith(header):
        raise RuntimeError("Invalid Luma screenshot")

    def check(x, y, expected):
        for dy in (-3, 0, 3):
            for dx in (-3, 0, 3):
                offset = len(header) + ((y + dy) * 1125 + x + dx) * 3
                pixel = tuple(panel[offset:offset + 3])
                if any(abs(a - b) > 3 for a, b in zip(pixel, expected)):
                    raise RuntimeError(f"Luma at ({x+dx}, {y+dy}): expected {expected}, got {pixel}")

    for x, y in ((45, 850), (1080, 850), (600, 630), (600, 1760)):
        check(x, y, (20, 19, 33))
    sky, light, glow, shade, sun_x, sun_y = (
        ((85, 157, 199), (255, 228, 170), (255, 254, 224), (20, 64, 84), 372, 1020),
        ((81, 60, 148), (255, 155, 115), (255, 239, 175), (37, 31, 79), 713, 998),
        ((14, 20, 60), (103, 151, 192), (213, 242, 247), (8, 15, 40), 563, 878),
    )[scene]
    for x, y, tint in ((0.24, 0.46, 0.28), (0.16, 0.55, 0.54), (0.35, 0.56, 0.78), (0.45, 0.62, 1.0)):
        expected = tuple(round(a + (b - a) * tint) for a, b in zip(light, shade))
        check(60 + round(x * 1005), 648 + round(y * 1095), expected)
    for x in (90, 174 if scene == 2 else 562, 1035):
        check(x, 664, sky)
    radius = 32 if scene == 2 else 53
    for x in (sun_x - radius, sun_x, sun_x + radius):
        check(x, sun_y, glow)
    for x in (105, 1000):
        check(x, 1705, tuple(round(c * 0.58) for c in shade))
    if star_x is not None:
        marker = bytes((255, 239, 175))
        for y in range(735, 771):
            radius = 18 if 747 <= y < 759 else 6
            start = len(header) + (y * 1125 + 126) * 3
            row = panel[start:start + 336 * 3]
            left = (star_x - radius - 126) * 3
            if row[left:left + radius * 6] != marker * (2 * radius) or row.count(marker) != 2 * radius:
                raise RuntimeError(f"Missing or stale Luma star in {path.name} on row {y}")
        canvas = bytearray()
        for y in range(648, 1743):
            offset = len(header) + (y * 1125 + 60) * 3
            canvas.extend(panel[offset:offset + 1005 * 3])
        return canvas


def prism_rgb(frame, block):
    while frame and (frame * 13 + 3) % 66 != block:
        frame -= 1
    y, cb, cr = [24 + (block * (17 + plane * 6) + plane * 63 + frame * 110) % 195 for plane in range(3)]
    y = (y - 16) / 219
    cb = (cb - 128) / 224
    cr = (cr - 128) / 224
    red = y + 2 * (1 - 0.2126) * cr
    blue = y + 2 * (1 - 0.0722) * cb
    green = (y - 0.2126 * red - 0.0722 * blue) / 0.7152
    return tuple(min(255, max(0, round(v * 255))) for v in (red, green, blue))


def verify_prism_panel(path, frame):
    header = b"P6\n1125 2436\n255\n"
    if not path.is_file() or path.stat().st_size != len(header) + 1125 * 2436 * 3:
        raise RuntimeError(f"Missing or incomplete Prism screenshot {path}")
    data = path.read_bytes()
    if not data.startswith(header):
        raise RuntimeError(f"Invalid Prism screenshot {path}")
    for block in range(66):
        expected = prism_rgb(frame, block)
        for dy in (-24, 0, 24):
            y = 801 + 90 * (block // 11) + dy
            for dx in (-24, 0, 24):
                x = 112 + 90 * (block % 11) + dx
                offset = len(header) + 3 * (y * 1125 + x)
                pixel = tuple(data[offset:offset + 3])
                if any(abs(a - b) > 3 for a, b in zip(pixel, expected)):
                    raise RuntimeError(f"Prism frame {frame} at ({x}, {y}): expected {expected}, got {pixel}")


def verify_captures(guest, app, count):
    captures = re.findall(rf"\[ok\] {app} frame (\d+) at scanout (\d+)", guest)
    if [int(i) for i, _ in captures] != list(range(count)):
        raise RuntimeError(f"Missing or reordered {app} frames {captures}")
    scans = [int(seq) for _, seq in captures]
    if not scans[0] or any(seq % 2 for seq in scans) or scans != sorted(set(scans)):
        raise RuntimeError(f"Unstable or reused display frames {scans}")


def verify_prism(out, guest, host):
    events = [line for line in guest.splitlines() if line.startswith("reims: prism ")]
    if events != ["reims: prism installed org.hakios.prism", "reims: prism open requested", "reims: prism playback ended"]:
        raise RuntimeError(f"Unexpected Prism installation or playback results {events}")
    clients = re.findall(r"UIKitApplication:org\.hakios\.prism\[.*?Successfully spawned Prism\[(\d+)\]", guest)
    servers = re.findall(r"^hakios: mediaserverd: AVC pid=(\d+) MediaCodec=(\d+)$", guest, re.M)
    if (len(clients) != 1 or len(servers) != 1 or servers[0][0] == clients[0] or servers[0][1] != "1" or
            guest.count("hakios: mediaserverd: MediaCodec AVC registration status=0") != 1 or
            not re.search(r"<sceneID:org\.hakios\.prism-default> .* -> foreground", guest) or
            re.search(r"userabort: (Prism|mediaserverd|media-test)\[|(?:UIKitApplication:org\.hakios\.prism|com\.apple\.mediaserverd).*exited due to", guest)):
        raise RuntimeError("Prism or its media service did not run in the foreground as expected")
    verify_captures(guest, "Prism", 6)
    verify_decodes(host, (6,), allow_open=True)
    for frame in range(6):
        verify_prism_panel(out / f"prism-{frame}.ppm", frame)
    verify_prism_panel(out / "springboard.ppm", 5)


def verify_player(guest, host):
    client, selected, markers = media_service(guest, "player")

    def frame(index):
        return f"reims: player frame {index} verified"

    expected = [f"reims: player client pid={client}", selected + "1", frame(0), frame(1),
                "reims: player clock paused", *map(frame, range(2, 6)),
                "reims: player end start=0 layer ready at 1s", "reims: player seek verified 2/6",
                *map(frame, range(2, 6)), "reims: player end start=2 layer ready at 1s",
                "reims: player playback verified"]
    counts = [6]
    starts = [i for i, marker in enumerate(markers) if marker == selected + "1"]
    if len(starts) == 2:
        extra = starts[1]
        if extra <= expected.index("reims: player end start=0 layer ready at 1s"):
            raise RuntimeError("Unexpected decoder restart during playback")
        expected.insert(extra, selected + "1")
        prefetch = sum(line.startswith("reims AVC frame ") for line in host.splitlines()) - 6
        if prefetch < 0 or prefetch > 6:
            raise RuntimeError("Unexpected AVPlayer decoder frame count")
        counts.append(prefetch)
    if markers != expected:
        raise RuntimeError(f"Unexpected playback results {markers}")
    verify_decodes(host, counts)


def verify_asset(guest, host, codec="AVC", *, reordered=False):
    client, selected, markers = media_service(guest, "asset", codec)
    label = "H.265" if codec == "HEVC" else "H.264"
    if markers != [f"reims: asset client pid={client}",
                   f"reims: asset verified 6 compressed {label} samples at 1001/30000", selected + "1",
                   "reims: asset start=0 count=6 verified MP4 timing and 12 Metal planes", selected + "1",
                   "reims: asset start=2 count=3 verified MP4 timing and 6 Metal planes",
                   "reims: asset AVAssetReader and CVMetalTextureCache verified"]:
        raise RuntimeError(f"Unexpected asset reader results {markers}")
    sessions = ((1, 3, 4, 2, 6, 5), (1, 3, 2, 5, 4)) if reordered else (6, 5)
    verify_decodes(host, sessions, codec=codec)
    queues = {}
    decoded = 0
    for line in host.splitlines():
        if line.startswith(f"reims {codec} frame "):
            decoded += 1
        match = re.fullmatch(r"reims host completed id=(\d+) seq=(\d+) status=(\d+) error=(\d+) queue=(\d+)", line)
        if match:
            identifier, seq, status, error, queue = map(int, match.groups())
            queues.setdefault(queue, []).append((identifier, seq, status, error, decoded))
    required = [1, 2, 3, 4, 5, 6] + ([8, 9, 10] if reordered else [9, 10, 11])
    for records in queues.values():
        if len(records) != len(required) or len({entry[0] for entry in records}) != len(required):
            continue
        if all(seq == i and not status and not error and need <= ready <= (6 if i <= 6 else 11)
               for i, ((_, seq, status, error, ready), need) in enumerate(zip(records, required), 1)):
            return
    raise RuntimeError("Missing ordered MP4 Metal readbacks after MediaCodec frame delivery")


def verify_draws(host, log):
    refusal = re.search(r"rt-refused-[\w-]+|rt-diag gaps: Draw-[\w-]+|a draw with no pipeline state set|"
                        r"Draw-FetchedAttachment|a draw with FetchedAttachment", host)
    if refusal:
        raise RuntimeError(f"Metal runtime refused a command ({refusal[0]}), see {log}")


def verify_draw_error(results, host):
    callbacks = [line for line in results if line.startswith("reims: refused ")]
    expected = [f"reims: refused {kind} draw reported MTLCommandBufferErrorInternal once"
                for kind in ("direct", "batched")]
    if (callbacks != expected or
            not re.search(r"^reims-vgpu: drawPrimitives:.*Draw-AttachmentFormats \(rt-refused-gap\)", host, re.M) or
            re.findall(r"^reims-vgpu: rt-diag gaps: (.*)$", host, re.M) != ["Draw-AttachmentFormats 2"] or
            set(re.findall(r"rt-refused-[\w-]+", host)) != {"rt-refused-gap"} or
            re.findall(r"rt-refused-gap \d+", host) != ["rt-refused-gap 2"]):
        raise RuntimeError("Expected direct and batched draw refusals with one Metal error callback each")


def verify_springboard(out, widgets=False):
    guest = (out / "guest.log").read_text(errors="replace")
    host = (out / "android.log").read_text(errors="replace")
    verify_bgra(guest, host, False)
    generic = set(re.findall(r"reims: QuartzCore generic pipeline created: (\S+)", guest))
    expected = {f"P{tag}Xm_A2Xghfc" for tag in ("0081", "0551", "L008", "L555", "LA88", "RGBA", "RGhA", "b3a8", "w30r")}
    failures = set(re.findall(r"Metal failed to load render pipeline: pipeline=(\S+)", guest))
    allowed = {"PBGRAXm_A2Xghfc", "PBGRAXmw_A3Xghfc"}
    unexpected = failures - allowed
    if expected - generic or unexpected:
        raise RuntimeError(f"Missing QuartzCore states {sorted(expected - generic)}, "
                           f"unexpected fallbacks {sorted(unexpected)}, see {out}")
    required = ["Darwin Bootstrapper Version", "MiniIOSurface: SpringBoard[", "MiniIOSurface: backboardd[",
                "reims: QuartzCore named pipeline created:",
                "hakios: the server has an accelerated renderer"]
    failed = ["Metal write timeout", "refused the naming",
              "Metal failed to build render pipeline", "OS_REASON_COREANIMATION", "panic(cpu ",
              "Metal failed to load pipeline library", "hakios: no accelerated renderer"]
    if widgets:
        required.extend(["MiniIOSurface: chronod[", "reims: RenderBox named pipeline created:",
                         "reims: RenderBox RGB8_444_2P pipeline created: 34121e00000000:1",
                         "[ok] Weather and Calendar content visible for three frames",
                         "[ok] ActivityRingsUI empty and filled readbacks complete"])
        if not re.search(r"com\.apple\.Fitness\.FitnessWidget\.[^\n]+extension checked in as alive", guest):
            raise RuntimeError(f"FitnessWidget did not check in, see {out}")
        failed.extend(["userabort: chronod[", "userabort: FitnessWidget[",
                       "userabort: WeatherWidget[", "userabort: CalendarWidget",
                       "userabort: sleepd[", "userabort: geod[", "userabort: navd[",
                       "RenderBox: unable to load pipeline library", "RenderBox: unable to find default.metallib"])
    frames = re.search(r"\[ok\] SpringBoard submitted (\d+) display frames", guest)
    if (not frames or int(frames[1]) < 3 or any(item not in guest for item in required) or
            any(item in guest for item in failed)):
        raise RuntimeError(f"SpringBoard could not present accelerated frames, see {out}")
    verify_draws(host, out / "android.log")
    if widgets:
        if not re.search(r"over-texture: format 542 .* rendered [1-9]\d*\b", host):
            raise RuntimeError(f"No rendering to RGB8_444_2P textures, see {out / 'android.log'}")
        verify_rings(out)
    completions = re.findall(r"reims host completed id=(\d+) seq=(\d+) status=(\d+) error=(\d+)", host)
    if (len(completions) < 3 or host.count("reims host completed ") != len(completions) or
            len({c[0] for c in completions}) != len(completions) or
            any(c[2:] != ("0", "0") for c in completions) or "pipeline refused:" in host or
            not re.search(r"gpu-host: the GPU: .* [1-9]\d* render passes, [1-9]\d* draws", host)):
        raise RuntimeError(f"Missing Vulkan draws or failed commands, see {out}")
    image = out / "springboard.ppm"
    with image.open("rb") as panel:
        if panel.readline() != b"P6\n" or panel.readline() != b"1125 2436\n" or panel.readline() != b"255\n":
            raise RuntimeError(f"Unexpected display format in {image}")
        rgb = panel.read()
    if len(rgb) != 1125 * 2436 * 3 or len(set(zip(rgb[::48], rgb[1::48], rgb[2::48]))) < 512:
        raise RuntimeError(f"Missing or insufficiently varied SpringBoard pixels in {image}")
    print(f"Verified {frames[1]} SpringBoard frames and {len(completions)} Vulkan completions. Capture in {image}")


def verify_panels(out, results):
    swaps = [line for line in results if line.startswith("reims: panel ")]
    if swaps != [f"reims: panel swap {i} layers={i} display=1125x2436 completed" for i in (1, 2)]:
        raise RuntimeError(f"Unexpected display swaps {swaps}, see {out}")
    green, red = b"\x00\xff\x00", b"\xff\x00\x00"
    base = green * 563 + red * 562
    overlay = green * 281 + red * 282 + green * 281 + red * 281
    blended = green * 281 + bytes((0, 127, 128)) * 282 + bytes((127, 0, 128)) * 281 + red * 281
    for index in (1, 2):
        path = out / f"panel-{index}.ppm"
        with path.open("rb") as image:
            if [image.readline() for _ in range(3)] != [b"P6\n", b"1125 2436\n", b"255\n"]:
                raise RuntimeError(f"Unexpected display format in {path}")
            for y in range(2436):
                expected = base
                if index == 2 and 609 <= y < 1827:
                    expected = (overlay, base, blended, overlay)[4 * (y - 609) // 1218]
                if image.read(len(expected)) != expected:
                    raise RuntimeError(f"Display row {y} did not match in {path}")
            if image.read(1):
                raise RuntimeError(f"Extra display data in {path}")
    print("Verified retained RGBA scanout and premultiplied BGRA overlay across both 1125x2436 frames")


def verify_deferred_close(host, abrupt, normal):
    def record(pattern):
        matches = list(re.finditer(pattern, host, re.MULTILINE))
        if len(matches) != 1:
            raise RuntimeError(f"Expected one host record for {pattern}, found {len(matches)}")
        return matches[0]

    def allocation(client):
        return record(rf"^gpu-host: client {client}: context (\d+) at unit (\d+) \(([1-9]\d*) units\)$")

    old = allocation(abrupt)
    new = allocation(normal)
    if (old[1] == new[1] or
            max(int(old[2]), int(new[2])) < min(int(old[2]) + int(old[3]), int(new[2]) + int(new[3]))):
        raise RuntimeError("Reused a GPU context or address range before its wait ended")
    context = old[1]
    held = record(rf"^gpu-host: context {context}: deferring close client={abrupt} queues=2 blocks=([1-9]\d*)$")
    done = record(rf"^gpu-host: context {context}: deferred close completed client={abrupt}$")
    closed = record(rf"^gpu-host: context {context} closed \(2 queues, {held[1]} blocks\)$")
    if not old.start() < held.start() < new.start() < done.start() < closed.start():
        raise RuntimeError("Exporter resources did not survive until the next client opened")
    if "close notification failed" in host or "its close was answered" in host:
        raise RuntimeError("Host failed to close a GPU context")


def verify_avc(host, log):
    records = [line for line in host.splitlines() if line.startswith(("reims AVC ", "reims host completed "))]
    pattern = []
    for tags, immediate in (([1234 + i * 40000 for i in range(6)], True), (range(1, 7), True),
                            (range(1, 7), False), (range(1, 3), False)):
        pattern.append(r"reims AVC decoder=\S+ size=176x96")
        for tag in tags:
            pattern.append(f"reims AVC frame pts={tag} bytes=25344")
            if immediate:
                pattern.append(r"reims host completed .+")
        pattern.append("reims AVC closed")
    pattern.extend([r"reims host completed .+"] * 6)
    if len(records) < len(pattern) or any(line.startswith("reims AVC ") for line in records[:-len(pattern)]):
        raise RuntimeError(f"Unexpected AVC session lifetime, see {log}")
    for expected, actual in zip(pattern, records[-len(pattern):]):
        if not re.fullmatch(expected, actual):
            raise RuntimeError(f"Expected {expected}, got {actual}, see {log}")


def verify_surface_locks(results, pipelines):
    if any("Metal write timeout" in line or "refused the naming" in line for line in results):
        raise RuntimeError("Metal surface write synchronization failed")
    locks = [line for line in results if line.startswith(("reims: IOSurface CPU lock ", "reims: panel swap 1 ",
                                                         "reims: surface lock ", "reims: session reopen "))]
    expected = ["reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait",
                "reims: panel swap 1 layers=1 display=1125x2436 completed",
                "reims: surface lock waited for both queues and peer read 1024 pixels"]
    if pipelines:
        expected.append("reims: surface lock timed out without changing the seed")
    expected.extend(["reims: surface lock released on disconnect and write seeds verified",
                     "reims: session reopen and zero fill verified"])
    if locks != expected:
        raise RuntimeError(f"Invalid IOSurface lock results {locks}")


def verify_shared_texture(results, host, parent, abrupt, normal):
    records = [line for line in results if line.startswith("reims: private texture ") or
               line in ("reims: child abrupt exited", "reims: child normal exited")]
    private = "reims: private texture 64x16 RGBA8"
    if records != [private, private, "reims: private texture label snapshots and NSXPC handle verified",
                   "reims: private texture render verified 1024 pixels", "reims: child abrupt exited",
                   "reims: private texture opened after exporter exit and event port rejected", private,
                   "reims: private texture peer read verified 1024 pixels", "reims: child normal exited",
                   "reims: private texture peer update verified 1024 pixels"]:
        raise RuntimeError("Missing shared texture handle or cross-process pixel checks")
    if results.count("reims: invalid texture requests rejected") != 2:
        raise RuntimeError("Missing shared texture request validation")
    prefix = "gpu-host: shared texture "
    calls = [line[len(prefix):] for line in host.splitlines() if line.startswith(prefix)]
    exported = re.fullmatch(r"export name=([1-9]\d*) client=(\d+) status=0", calls[0]) if calls else None
    if not exported or exported[2] != abrupt or calls[1:] != [
            f"import name={exported[1]} client={parent} status=0",
            f"import name={exported[1]} client={normal} status=0", f"release name={exported[1]}"]:
        raise RuntimeError(f"Unexpected shared texture lifetime {calls}")
    print("Verified NSXPC texture handle, 3072 private texture pixels across three processes and final release")


def verify_android(out, pipelines=False, draw_error=False):
    log = out / "android.log"
    host = log.read_text(errors="replace")
    results = (out / "guest.log").read_text(errors="replace").splitlines()
    verify_surface_locks(results, pipelines)
    if draw_error:
        verify_draw_error(results, host)
    else:
        verify_draws(host, log)
    if pipelines:
        misses = verify_bgra("\n".join(results), host, True)
        states = 24 - misses
        expected = ["reims: verified 1079 QuartzCore descriptors", "reims: verified 15 RenderBox descriptors",
                    "reims: QuartzCore generic pipeline created: Pb3a8Xmw_A3Xghfc",
                    f"reims: verified {states} QuartzCore generic states and {misses} specialized fallbacks",
                    "reims: RenderBox RGB8_444_2P pipeline verified",
                    "reims: RGB444 fetch and reload verified across 2048 pixels",
                    "reims: five input attachments verified across 1024 pixels",
                    "reims: verified 7 ActivityRingsUI descriptors",
                    "reims: verified 309 VectorKit functions in default.metallib",
                    "reims: verified 13 VectorKit functions in metal_libraries/AlloyCommonLibrary.metallib",
                    "reims: VectorKit clear verified across 1024 pixels", "reims: pipeline libraries verified"]
        for code in (551, 553, 555):
            expected.append(f"reims: XR sRGB {code} fetch verified across 1024 pixels")
            expected.append(f"reims: XR sRGB {code} linear sample and compute read verified across 1024 pixels")
            expected.append(f"reims: XR sRGB {code} mip count 7 verified 4096 compute and 2048 fragment samples")
            expected.append(f"reims: XR sRGB {code} compute write, in-place update and fragment write verified across 1024 pixels")
        for code in (553, 555):
            expected.append(f"reims: XR sRGB {code} mip upload, padded blits and GPU writeback verified across 1024 pixels")
        for code in (551, 553):
            for suffix in ("Xm_A2Xghfc", "Xmw_A3Xghfc"):
                expected.append(f"reims: QuartzCore generic pipeline created: P0{code}{suffix}")
        if any(results.count(line) != 1 for line in expected) or "pipeline refused:" in host:
            raise RuntimeError(f"Metal pipeline library verification failed, see {out}")
        print("Verified 322 VectorKit functions and 1024 scissored clear pixels")
        print("Verified 1101 descriptors, RGB444, five-input XR and XR sRGB fetch, trilinear sampling, writes and transfers, "
              f"{states} QuartzCore generic states and {misses} fallbacks")
    verify_panels(out, results)
    layouts = re.findall(r"reims host (size=\d+ alignment=\d+)", host)
    if (len(layouts) != 3 or [f"reims: texture {layout}" for layout in layouts] !=
            [line for line in results if line.startswith("reims: texture size=")] or
            host.count("reims host texture lifecycle verified") != 2):
        raise RuntimeError(f"Missing guest or host texture confirmation, see {out}")
    limit = re.search(r"reims: session limit (\d+) verified", "\n".join(results))
    if not limit:
        raise RuntimeError(f"Session capacity check failed, see {out}")
    capacity = int(limit[1])
    sessions = re.findall(r"reims relay (opened|closed) slot=(\d+) client=(\d+)", host)
    opened = [(int(slot), client) for op, slot, client in sessions if op == "opened"]
    released = [(int(slot), client) for op, slot, client in sessions if op == "closed"]
    slots = list(range(capacity))
    if (capacity < 2 or [slot for slot, _ in opened] != [0, 1, 1] + slots + slots[::-1] or
            len({client for _, client in opened}) != len(opened) or sorted(opened) != sorted(released)):
        raise RuntimeError(f"Unexpected session cleanup, see {log}")
    parent, abrupt, normal = [client for _, client in opened[:3]]
    verify_shared_texture(results, host, parent, abrupt, normal)
    if sessions[:6] != [("opened", "0", parent), ("opened", "1", abrupt), ("closed", "1", abrupt),
                        ("opened", "1", normal), ("closed", "1", normal), ("closed", "0", parent)]:
        raise RuntimeError(f"Unexpected session reuse, see {log}")
    contexts = dict(re.findall(r"gpu-host: client (\d+): context (\d+) at unit", host))
    closed = dict(re.findall(r"gpu-host: context (\d+) closed \((\d+) queues,", host))
    remaining_queues = {parent: "2" if pipelines else "1", abrupt: "2", normal: "1"}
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
                                            "reims: listener registration, isolation and port release verified",
                                            "reims: invalid event requests rejected",
                                            "reims: invalid surface write requests rejected"]):
        raise RuntimeError(f"Missing guest event verification, see {out}")
    verify_deferred_close(host, abrupt, normal)
    if "rt-unbuilt-iosurface-texture" in host:
        raise RuntimeError(f"Host refused an IOSurface texture, see {log}")
    frames = [line for line in results if "cross-queue" in line or "argument buffer bicubic" in line or
              "argument buffer texture branch" in line or "mirrored bicubic gathers" in line or
              "sRGB bicubic samples" in line or
              line.startswith(("reims: IOSurface ", "reims: child ", "reims: exporter exiting "))]
    if frames != ["reims: IOSurface GPU frame 0 verified"] * 2 + [
            "reims: exporter exiting while waiting for 19 at 7",
            "reims: child abrupt exited", "reims: IOSurface CPU frame 1 and padding verified",
            "reims: IOSurface GPU frame 1 verified", "reims: child normal exited",
            "reims: IOSurface CPU frame 2 and padding verified",
            "reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait",
            "reims: IOSurface GPU frame 2 verified",
            "reims: two commands waiting before cross-queue signal",
            "reims: child patch exited", "reims: IOSurface CPU frame 0 and padding verified",
            "reims: child video exited", "reims: child video-full exited",
            "reims: cross-queue wait at 31 and ordered blits verified across 4096 bytes",
            "reims: IOSurface partial blits, peer pixels and padding verified",
            "reims: IOSurface NV12 and P010 luma, chroma and peer data verified across 8 planes",
            "reims: 2048 RGBA8 and BGRA8 sRGB bicubic samples verified against linear-light reference",
            "reims: 38912 argument buffer bicubic samples matched 152 direct textures",
            "reims: 77824 argument buffer bicubic gathers matched 152 direct textures",
            "reims: 58368 argument buffer bicubic selections matched 152 direct textures",
            "reims: 77824 argument buffer texture branch results matched 152 direct textures",
            "reims: 116736 mirrored bicubic gathers verified across 152 direct and indirect textures",
            "reims: IOSurface 144 YCbCr, code and sRGB textures verified across 18432 reads, 18432 nearest, 36864 linear, 73728 mixed, 73728 anisotropic, 36864 bicubic samples and 73728 gathers",
            "reims: IOSurface AVC verified 6 timestamps, 152064 NV12 bytes and 101376 Metal pixels",
            "reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709",
            "reims: IOSurface VideoToolbox verified 6 retained frames, 2 synchronous handlers and suppressed output"]:
        raise RuntimeError(f"Unexpected IOSurface readback {frames}, see {out}")
    completions = re.findall(r"reims host completed id=(\d+) seq=(\d+) status=(\d+) error=(\d+) queue=([1-9]\d*)", host)
    sequences = [(0, 1), (1, 1), (1, 2), (1, 3), (2, 1), (2, 2), (2, 3), (0, 2), (0, 3)]
    if draw_error:
        sequences.extend([(0, 4), (0, 5)])
    if pipelines:
        sequences.extend((0, i) for i in range(4, 11))
        for start, transfer in ((11, 1), (16, 5)):
            sequences.extend((0, i) for i in range(start, start + 4))
            sequences.extend((3, i) for i in range(transfer, transfer + 3))
            sequences.extend([(0, start + 4), (3, transfer + 3)])
        sequences.append((0, 21))
    queues = {}
    actual = [(queues.setdefault(queue, len(queues)), int(seq)) for _, seq, _, _, queue in completions]
    main = 1 + max(seq for queue, seq in sequences if queue == 0)
    producer = 4 if pipelines else 3
    start_wait = len(sequences)
    video = [(0, main + i) for i in range(2, 22)]
    if len(actual) != start_wait + 3 + len(video) or actual[-len(video):] != video:
        raise RuntimeError(f"Missing ordered plane, color and AVC readbacks, see {log}")
    verify_avc(host, log)
    last = actual[start_wait:-len(video)]
    if (last.count((producer, 1)) != 1 or
            [pair for pair in last if pair[0] == 0] != [(0, main), (0, main + 1)]):
        raise RuntimeError(f"Unexpected cross-queue completions {last}, see {log}")
    failures = [(pair, c[2:4]) for pair, c in zip(actual, completions) if c[2:4] != ("0", "0")]
    expected_failures = [((0, seq), ("3", "1")) for seq in (3, 4)] if draw_error else []
    if (actual[:start_wait] != sequences or host.count("reims host completed ") != len(completions) or
            len({c[0] for c in completions}) != len(completions) or failures != expected_failures):
        raise RuntimeError(f"Unexpected command completions {completions}, see {log}")
    start = host.index(f"reims host completed id={completions[3][0]} ")
    end = host.index(f"reims relay closed slot=1 client={abrupt}\n")
    if f"reims host deferred queue={completions[3][4]} pending=1" not in host[start:end].splitlines():
        raise RuntimeError(f"Exporter did not leave a pending command, see {log}")
    queue = completions[0][4]
    wait = f"reims host deferred queue={queue} pending=2"
    start = host.index(f"reims host completed id={completions[start_wait - 1][0]} ")
    end = host.index(f"reims host completed id={completions[start_wait][0]} ")
    if wait not in host[start:end].splitlines():
        raise RuntimeError(f"Missing outstanding cross-queue commands, see {log}")
    expected = ["reims: default=RgfxMetalDevice registry verified", "reims: private texture 64x16 RGBA8",
                "reims: queue created", "reims: blit verified",
                "reims: 1024 compute results verified", "reims: 1024 pixels and 2048 guard words verified"]
    if not all(results.count(line) == 3 for line in expected) or "reims: parent buffer preserved" not in results:
        raise RuntimeError(f"Missing iOS default device or GPU readback, see {out}")
    if draw_error:
        print("Verified rejected direct and batched draws, Metal error callbacks and successful readback on the same queue")
    print(f"Verified IOSurface sharing, NV12 and P010 planes, YCbCr sampling, AVC, Core Media and VideoToolbox decode, deferred context close, cross-queue GPU events, three Metal clients, {len(completions)} Vulkan completions "
          f"and the {capacity}-session limit")


def run_guest(args, work, link):
    out = args.out
    if not args.springboard:
        bootstrap = work / "bootstrap"
        run(sys.executable, "-B", APFS / "mkapfs.py", "-z", "-o", work / "test.apfs", f"Bootstrap={bootstrap}")
    run("bash", HVF / "build.sh", env={**os.environ, "OUT": str(work), "HVF_VULKAN": "0"})
    extra = {}
    if link:
        fd = link.fileno()
        extra = {"pass_fds": (fd,), "env": {**os.environ, "HAKIOS_REIMS_FD": str(fd),
                                           "HAKIOS_REIMS_PANEL": str(out.resolve())}}
        if args.springboard:
            extra["env"]["HAKIOS_REIMS_SPRINGBOARD"] = "1"
        else:
            extra["env"].pop("HAKIOS_REIMS_SPRINGBOARD", None)
        for name in ("prism", "luma", "media"):
            key = f"HAKIOS_REIMS_{name.upper()}"
            if args.media == name or (name == "luma" and args.media == "luma-xpc"):
                extra["env"][key] = "1"
            else:
                extra["env"].pop(key, None)
        if args.media == "luma-xpc":
            extra["env"]["HAKIOS_REIMS_LUMA_XPC"] = "1"
        else:
            extra["env"].pop("HAKIOS_REIMS_LUMA_XPC", None)
        if args.media == "player":
            extra["env"]["HAKIOS_REIMS_PLAYER"] = "1"
        else:
            extra["env"].pop("HAKIOS_REIMS_PLAYER", None)
        if args.widgets:
            extra["env"]["HAKIOS_REIMS_WIDGETS"] = "1"
        else:
            extra["env"].pop("HAKIOS_REIMS_WIDGETS", None)
    command = [work / "xnu_boot", "--disk-boot", args.kernel or work / "kernel", work / "test.apfs", args.system_disk]
    log = out / "guest.log"
    finished = False
    widget_timeout = None
    with log.open("wb") as output, subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **extra) as vm:
        try:
            for line in vm.stdout:
                output.write(line)
                if args.springboard:
                    if args.widgets and line.startswith(b"[timeout] ActivityRingsUI readbacks "):
                        widget_timeout = line.decode(errors="replace").strip()
                    if b"OS_REASON_COREANIMATION" in line or b"Metal failed to build render pipeline" in line:
                        raise RuntimeError(f"CoreAnimation initialization failed, see {log}")
                    continue
                if line.startswith(b"reims: "):
                    print(line.decode(errors="replace").strip(), flush=True)
                if line.strip() == b"reims: probe finished":
                    finished = True
                if line.strip() == b"=== init: done ===":
                    break
            if args.springboard:
                if vm.wait() != 0:
                    pending = out / "widgets-pending.ppm"
                    if widget_timeout:
                        paths = f"{pending} and {log}" if pending.is_file() else log
                        raise RuntimeError(f"{widget_timeout}, see {paths}")
                    if args.widgets and pending.is_file():
                        raise RuntimeError(f"Widget check failed, inspect the last pending frame {pending} and {log}")
                    raise RuntimeError(f"SpringBoard boot failed, see {log}")
                return
        finally:
            if vm.poll() is None:
                vm.terminate()
    if not finished:
        raise RuntimeError(f"Guest driver probe did not complete, see {log}")
    print(f"Guest probe completed. Log: {log}")


def main():
    parser = argparse.ArgumentParser(description="Test loading the reims Metal bundle in HakiOS on Apple Silicon")
    parser.add_argument("--android", metavar="SERIAL", help="Run Metal commands and verify Vulkan readback via adb")
    parser.add_argument("--springboard", action="store_true", help="Boot the packaged Metal SpringBoard image via HVF")
    media = parser.add_mutually_exclusive_group()
    media.add_argument("--luma-xpc", action="store_const", dest="media", const="luma-xpc",
                       help="Present six frames using one Metal texture and event shared via NSXPC")
    media.add_argument("--luma", action="store_const", dest="media", const="luma",
                       help="Install a Metal IPA and check its CAMetalLayer under UIKit")
    media.add_argument("--prism", action="store_const", dest="media", const="prism",
                       help="Install a UIKit IPA and verify AVPlayerLayer in the iOS framebuffer")
    media.add_argument("--player", action="store_const", dest="media", const="player",
                       help="Play, pause and seek a local H.264 MP4 with AVPlayer")
    media.add_argument("--hevc-b", action="store_const", dest="media", const="hevc-b",
                       help="Verify HEVC decode and display order with B frames (needs FFmpeg with libx265)")
    media.add_argument("--hevc", action="store_const", dest="media", const="hevc",
                       help="Verify HEVC MP4 decoding and Metal readback via AVAssetReader (needs FFmpeg with libx265)")
    media.add_argument("--asset", action="store_const", dest="media", const="asset",
                       help="Read H.264 MP4 through AVAssetReader and Metal")
    media.add_argument("--media", action="store_const", dest="media", const="media",
                       help="Test default VideoToolbox sessions through mediaserverd")
    parser.add_argument("--widgets", action="store_true", help="Check Weather, Calendar and FitnessWidget ring pixels")
    parser.add_argument("--pipelines", action="store_true", help="Exercise the iOS 16.5 Metal pipeline libraries")
    parser.add_argument("--draw-error", action="store_true", help="Check a refused draw and recovery on the same queue")
    parser.add_argument("--kernel", type=Path, help="Boot a local XNU kernel in place of the APK kernel")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--system-disk", type=Path, default=ROOT / "userland/system.apfs")
    parser.add_argument("--sdk16", type=Path, default=ROOT / "xnu-deps/theos-mac/sdks/iPhoneOS16.5.sdk")
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--archives", type=Path, help="Directory of pinned iDroid.tar.gz and reims-vgpu.tar.gz")
    args = parser.parse_args()
    if args.widgets and args.media in ("prism", "luma", "luma-xpc"):
        parser.error(f"--{args.media} opens a foreground app and cannot capture --widgets")
    if args.widgets or args.media:
        args.springboard = True
    if args.pipelines and (not args.android or args.springboard):
        parser.error("--pipelines requires --android and runs separately from desktop tests")
    if args.draw_error and (not args.android or args.springboard or args.pipelines):
        parser.error("--draw-error requires --android and runs separately from desktop and pipeline tests")
    for path in (args.apk, args.system_disk, args.sdk16 if args.media or not args.springboard else None, args.ndk, args.kernel):
        if path is not None and not path.exists():
            parser.error(f"Missing input: {path}")
    if args.springboard and not args.android:
        parser.error("SpringBoard tests require --android SERIAL")
    if args.springboard or args.pipelines:
        check_board_shaders(args.system_disk, args.pipelines, args.widgets)
    args.out.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="hakios-reims-") as tmp:
        work = Path(tmp)
        idroid, reims = prepare(work, args.archives)
        if args.springboard:
            test = work / "relay-queue-test"
            run("xcrun", "clang++", "-std=c++17", "-O1", "-Wall", "-Wextra", "-Werror",
                "-fsanitize=undefined", "-fno-sanitize-recover=all", "-I", idroid / "kernel",
                "-I", reims / "guest/kext/src", "-I", reims / GRAPHICS, HERE / "relay_queue_test.cpp", "-o", test)
            run(test)
        else:
            bootstrap = work / "bootstrap"
            unpack_bootstrap(args.apk, bootstrap, work)
            build_host(idroid, reims, args.ndk, args.out)
            build_guest(idroid, reims, args.sdk16, bootstrap, work, args.pipelines, args.draw_error)
        if args.kernel:
            print("Override XNU SHA-256", hashlib.sha256(args.kernel.read_bytes()).hexdigest())
        with android_link(args, work, idroid, reims) as link:
            run_guest(args, work, link)


if __name__ == "__main__":
    main()
