import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile

from probe import (APFS, GRAPHICS, HERE, HVF, ROOT, SOURCES, add_media_client, build_guest,
                   compile_host, prepare, run, unpack_bootstrap)

TARGET = "aarch64-linux-android"
RUST = "1.99.0"


def build_luma_test(work, board, sdk, output):
    parse = runpy.run_path(str(HVF / "apk-smoke.py"))["parse_payload"]
    source = board.read_bytes()
    kernel, ramdisk, cmdline = parse(source, board.name, b"kernel", b"ramdisk", b"cmdline")
    if not bytes(cmdline).endswith(b"\0"):
        raise ValueError("Invalid SpringBoard command line")
    work.mkdir()
    (work / "kernel").write_bytes(kernel)
    (work / "test.apfs").write_bytes(ramdisk)
    add_media_client(work, sdk, "luma-xpc", work, step_luma=True)
    output.mkdir(exist_ok=True)
    run("python3", ROOT / "xnuloader/mkpayload.py", "-o", output / "luma.bin",
        f"kernel={work / 'kernel'}", f"ramdisk={work / 'test.apfs'}", "--cmdline", bytes(cmdline[:-1]).decode())
    (output / "luma-source.sha256").write_text(hashlib.sha256(source).hexdigest())


def build_backend(work, reims, llvm, libs):
    cc = llvm / f"{TARGET}31-clang"
    cxx = llvm / f"{TARGET}31-clang++"
    env = {
        **os.environ,
        "RUSTUP_TOOLCHAIN": RUST,
        "CARGO_TARGET_DIR": str(work / "target"),
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER": str(cc),
        "CC_aarch64_linux_android": str(cc),
        "CXX_aarch64_linux_android": str(cxx),
        "AR_aarch64_linux_android": str(llvm / "llvm-ar"),
        "CARGO_PROFILE_RELEASE_DEBUG": "0",
        "CARGO_PROFILE_RELEASE_LTO": "off",
        "CARGO_BUILD_JOBS": os.environ.get("CARGO_BUILD_JOBS", "8"),
    }
    flags = ["--locked", "--manifest-path", reims / "Cargo.toml", "--release", "--target", TARGET,
             "--no-default-features", "-p", "reims-vgpu-c"]
    run("cargo", "rustc", *flags, "--lib", "--crate-type", "cdylib", "--features", "vulkan", "--",
        "-C", "link-arg=-Wl,-soname,libreims_vgpu.so", cwd=work, env=env)
    run("cargo", "build", *flags, "-p", "reims-vgpu-vulkan", "--features", "reims-vgpu-c/vulkan",
        "--bin", "reims-vgpu-compile", cwd=work, env=env)
    release = work / "target" / TARGET / "release"
    run(llvm / "llvm-strip", "-o", libs / "libreims_vgpu.so", release / "libreims_vgpu_c.so")
    run(llvm / "llvm-strip", "-o", libs / "libreims_vgpu_compile.so", release / "reims-vgpu-compile")
    return cxx


def build(work, args):
    idroid, reims = prepare(work, args.archives, vulkan=True)
    llvm = args.ndk.resolve() / "toolchains/llvm/prebuilt/darwin-x86_64/bin"
    libs = work / "runtime/jniLibs/arm64-v8a"
    assets = work / "runtime/assets/reims"
    libs.mkdir(parents=True)
    assets.mkdir(parents=True)
    shaders = []
    for name in ("check", "video", "xr_fetch", "xr_write"):
        air = work / f"{name}.air"
        shader = assets / f"{name}.metallib"
        run("xcrun", "-sdk", "iphoneos", "metal", "-target", "air64-apple-ios16.5",
            "-c", HERE / f"{name}.metal", "-o", air)
        run("xcrun", "-sdk", "iphoneos", "metallib", air, "-o", shader)
        shaders.append(shader)
    run("git", "apply", HERE / "android-region.patch", HERE / "quartz-on-demand.patch", cwd=reims)
    run("git", "apply", HERE / "quartz-cache.patch", cwd=reims)
    run("git", "apply", HERE / "draw-error.patch", cwd=reims)
    run("git", "apply", "--unidiff-zero", HERE / "android-shader-cache.patch", cwd=reims)
    run("git", "apply", "--unidiff-zero", HERE / "android-pipeline-cache.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "rgb444-fetch.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "input-attachments.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "xr-srgb-fetch.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "pipeline-cache.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "xr-srgb-sampling.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "xr-srgb-mip.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "xr-srgb-write.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "xr-srgb-transfer.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "video-plane-conversion.patch", cwd=reims)
    run("git", "apply", "--unidiff-zero", HERE / "video-plane-formats.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "video-plane-linear.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "video-plane-srgb.patch", cwd=work)
    run("git", "apply", HERE / "video-plane-cubic.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "argument-bicubic.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "srgb-bicubic.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "texture-select.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "texture-merge.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "mirror-gather.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "kernel-expressions.patch", cwd=work / "metal2vulkan")
    run("git", "apply", HERE / "android-queue-progress.patch", cwd=work)
    if args.queue_stall_test:
        run("git", "apply", HERE / "test-queue-stall.patch", cwd=work)
    cxx = build_backend(work, reims, llvm, libs)
    compile_host(idroid, reims, cxx, work / "host.o")
    run(llvm / f"{TARGET}31-clang", "-O2", "-Wall", "-Werror", "-c", HERE / "parent_guard.c", "-o", work / "guard.o")
    link = [work / "guard.o", "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384", "-s"]
    run(cxx, work / "host.o", "-L", libs, "-lreims_vgpu", "-lmediandk", "-lnativewindow", "-landroid",
        "-Wl,-rpath,$ORIGIN", *link, "-o", libs / "libhakios_metal_host.so")
    run(cxx, "-O2", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-I", idroid / "kernel",
        "-I", reims / "guest/kext/src", "-I", reims / GRAPHICS, HERE / "host_check.cpp", "-lmediandk", *link,
        "-o", libs / "libhakios_metal_check.so")
    for binary in libs.glob("*.so"):
        headers = subprocess.check_output([llvm / "llvm-readelf", "-lW", binary], text=True)
        segments = [line.split() for line in headers.splitlines() if line.strip().startswith("LOAD ")]
        if not segments or any(int(seg[-1], 16) < 16384 for seg in segments):
            raise ValueError(f"{binary.name} does not support 16 KiB pages")
    artifacts = [*sorted(libs.glob("*.so")), *shaders]
    if args.guest_kernel:
        bootstrap = work / "bootstrap"
        unpack_bootstrap(args.guest_apk, bootstrap, work)
        build_guest(idroid, reims, args.sdk16, bootstrap, work)
        for name in ("check.metallib", "video.metallib"):
            shutil.copyfile(assets / name, bootstrap / "redwood/lib" / name)
        disk = work / "guest.apfs"
        run("python3", "-B", APFS / "mkapfs.py", "-z", "-o", disk, f"Bootstrap={bootstrap}")
        payload = assets / "guest.bin"
        command = "serial=3 -v cpus=1 apk_boot=1 virtio_blk=1 apk_scanout=1 fb_filter=0"
        run("python3", ROOT / "xnuloader/mkpayload.py", "-o", payload, f"kernel={args.guest_kernel}",
            f"ramdisk={disk}", "--cmdline", command)
        artifacts.append(payload)
        if args.long_wait_test or args.video_panel_test:
            tests = work / "runtime/androidTestAssets"
            tests.mkdir()
            digest = hashlib.sha256(payload.read_bytes()).hexdigest()
            if args.long_wait_test:
                run("python3", ROOT / "xnuloader/mkpayload.py", "-o", tests / "long-wait.bin",
                    f"kernel={args.guest_kernel}", f"ramdisk={disk}", "--cmdline", command + " hk_queue_test=1 hk_reims_stats=1")
                (tests / "long-wait-source.sha256").write_text(digest)
            if args.video_panel_test:
                for filtering in (0, 1):
                    options = command.replace("fb_filter=0", f"fb_filter={filtering}") + " hk_video_panel=1"
                    run("python3", ROOT / "xnuloader/mkpayload.py", "-o", tests / f"video-panel-{filtering}.bin",
                        f"kernel={args.guest_kernel}", f"ramdisk={disk}", "--cmdline", options)
                    run("python3", ROOT / "xnuloader/mkpayload.py", "-o", tests / f"video-dual-{filtering}.bin",
                        f"kernel={args.guest_kernel}", f"ramdisk={disk}", "--cmdline", options.replace("hk_video_panel", "hk_video_dual"))
                run("python3", ROOT / "xnuloader/mkpayload.py", "-o", tests / "video-play.bin",
                    f"kernel={args.guest_kernel}", f"ramdisk={disk}", "--cmdline", command + " hk_video_play=1")
                (tests / "video-panel-source.sha256").write_text(digest)
        if args.springboard_root:
            board = assets / "springboard.bin"
            run("bash", ROOT / "userland/build-disk-boot.sh", board, args.springboard_root, args.guest_kernel,
                "", "", "4", bootstrap / "redwood/lib/Extensions/reims-graphics.bundle")
            artifacts.append(board)
            if args.luma_test:
                build_luma_test(work / "luma", board, args.sdk16, work / "runtime/androidTestAssets")
    metadata = {
        "sources": {repo: rev for repo, (rev, _) in SOURCES.items()},
        "rust": RUST,
        "ndk": (args.ndk / "source.properties").read_text().strip(),
        "sha256": {file.name: hashlib.sha256(file.read_bytes()).hexdigest()
                   for file in artifacts},
    }
    (assets / "build.json").write_text(json.dumps(metadata, indent=2) + "\n")
    notices = assets / "licenses"
    notices.mkdir()
    for component in (idroid, reims, work / "metal2vulkan"):
        shutil.copyfile(component / "LICENSE", notices / (component.name + ".txt"))
    for license_file in (reims / "LICENSES").glob("*.txt"):
        shutil.copyfile(license_file, notices / license_file.name)
    shutil.copytree(work / "runtime", args.out)
    print(f"Android ARM64 runtime built in {args.out.resolve()}")


def main():
    parser = argparse.ArgumentParser(description="Build the Android reims Metal host and its offscreen check")
    parser.add_argument("--ndk", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--archives", type=Path, help="Directory of the three pinned .tar.gz files")
    parser.add_argument("--guest-kernel", type=Path, help="XNU kernel with the native Reims client")
    parser.add_argument("--guest-apk", type=Path, help="Source of the HakiOS bootstrap for the guest check")
    parser.add_argument("--springboard-root", type=Path, help="Include a Metal boot image built from a SHARE=1 userland")
    parser.add_argument("--luma-test", action="store_true", help="Build a six-frame NSXPC payload for the Android test APK")
    parser.add_argument("--queue-stall-test", action="store_true", help="Build a test-only Vulkan host with a submission gate")
    parser.add_argument("--long-wait-test", action="store_true", help="Package a prolonged cross-queue wait in the test APK")
    parser.add_argument("--video-panel-test", action="store_true", help="Package video layer and playback checks in the test APK")
    parser.add_argument("--sdk16", type=Path, default=ROOT / "xnu-deps/theos-mac/sdks/iPhoneOS16.5.sdk")
    args = parser.parse_args()
    if args.queue_stall_test and args.guest_kernel:
        parser.error("--queue-stall-test requires a standalone test host without a guest image")
    if args.long_wait_test and not args.guest_kernel:
        parser.error("--long-wait-test requires --guest-kernel and --guest-apk")
    if args.video_panel_test and not args.guest_kernel:
        parser.error("--video-panel-test requires --guest-kernel and --guest-apk")
    if args.luma_test and not args.springboard_root:
        parser.error("--luma-test requires --springboard-root")
    if args.springboard_root and (not args.guest_kernel or not (args.springboard_root / "LaunchDaemons/com.apple.backboardd.plist").is_file()):
        parser.error("--springboard-root requires an iOS userland and --guest-kernel")
    if bool(args.guest_kernel) != bool(args.guest_apk):
        parser.error("--guest-kernel and --guest-apk must be supplied together")
    if args.guest_kernel and not (args.guest_kernel.is_file() and args.guest_apk.is_file() and args.sdk16.is_dir()):
        parser.error("Missing guest kernel, APK or iOS SDK")
    if args.out.exists():
        parser.error("--out must be a new directory")
    if not (args.ndk / "source.properties").is_file():
        parser.error("--ndk must point to the NDK root")
    with tempfile.TemporaryDirectory(prefix="hakios-metal-") as tmp:
        build(Path(tmp), args)


if __name__ == "__main__":
    main()
