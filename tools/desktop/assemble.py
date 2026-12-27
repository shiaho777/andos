import argparse
import os
import plistlib
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(REPO / "tools/userspace"))
import build

GPU_HASHES = {
    "reims-vgpu": "d60a75fbc8e8dca98552b6a7ebb3b3bfe4fe19d685aaddbf58038e48c2967122",
    "metal2vulkan": "e78717ec816bacbb653333baee81697a397ce55466a22d1fa40fce534affb326",
}
LIBS = ("ikernel", "hakios16", "fwprep", "idroidpanel", "idroidrelay", "gpuhost", "reims_vgpu", "reims_vgpu_compile")
REQUIRED = {"assets/gpu16/reims-graphics.bundle/reims-graphics", "assets/LICENSE", "assets/NOTICES.txt", "assets/gpu/reims-graphics.bundle/reims-graphics",
            "assets/audio/iDroidAudio.driver/iDroidAudio", "assets/camera/ISP.mediacapture",
            "assets/gamepad/GamepadOutput.plugin/GamepadOutput", "assets/daemons/idroid-dns",
            "assets/daemons/idroid-installd", "assets/daemons/idroid-sensors.dylib",
            "assets/daemons/idroid-location", *(f"lib/arm64-v8a/lib{name}.so" for name in LIBS)}


def run(cwd, *args):
    subprocess.run(args, cwd=cwd, check=True)


def extract(archives, dest, repo, rev, digest):
    archive = archives / (repo.split("/")[-1] + ".tar.gz")
    if not archive.exists():
        with tempfile.NamedTemporaryFile(dir=archives) as tmp:
            run(archives, "curl", "-fsSL", "--retry", "2", f"https://codeload.github.com/{repo}/tar.gz/{rev}", "-o", tmp.name)
            if build.digest(Path(tmp.name)) != digest:
                raise ValueError(f"Download checksum mismatch for {repo}")
            shutil.copyfile(tmp.name, archive)
    if build.digest(archive) != digest:
        raise ValueError(f"Source checksum mismatch: {archive}")
    dest.mkdir(parents=True)
    run(dest, "tar", "-xzf", archive, "--strip-components", "1")
    run(dest, "git", "init", "-q")


def gpu_sources(src, archives):
    lock = {name: (url, rev) for line in (src / "gpu/sources.lock").read_text().splitlines()
            if line and not line.startswith("#") for name, url, rev in [line.split()]}
    for name, digest in GPU_HASHES.items():
        url, rev = lock[name]
        dest = src / "work/src" / name
        if (dest / ".hakios-patched").is_file() and (dest / ".hakios-patched").read_text() == rev:
            continue
        extract(archives, dest, url.removeprefix("https://github.com/"), rev, digest)
        patches = src / "gpu/patches" / name
        if (patches / "prepare.sh").exists():
            run(dest, "bash", patches / "prepare.sh")
        for patch in (patches / "series").read_text().splitlines():
            if patch and not patch.startswith("#"):
                run(dest, "git", "apply", "--whitespace=nowarn", patches / patch)
        (dest / ".hakios-patched").write_text(rev)


def gpu_signature(library):
    return " ".join(build.digest(p) for p in (HERE / "metal-copy.patch", HERE / "metal-submit.patch", library))


def gpu_library(src, work):
    source = src / "work/src"
    patch = HERE / "metal-copy.patch"
    with tempfile.TemporaryDirectory(dir=work) as path:
        root = Path(path)
        device = root / "reims-vgpu"
        shutil.copytree(source / device.name, device, ignore=shutil.ignore_patterns("target", ".git"))
        target = work / "gpu-target"
        target.mkdir(exist_ok=True)
        (device / "target").symlink_to(target)
        config = device / ".cargo/config.toml"
        config.write_text(config.read_text().replace("-Zthreads=0", "-Zthreads=1"))
        runtime = root / "metal2vulkan"
        shutil.copytree(source / runtime.name, runtime, ignore=shutil.ignore_patterns("target", ".git"))
        run(runtime, "git", "init", "-q")
        run(runtime, "git", "apply", HERE / "metal-submit.patch")
        run(device, "git", "init", "-q")
        run(device, "git", "apply", patch)
        env = dict(os.environ, IDROID_GPU_SRC=str(root), CARGO_BUILD_JOBS="1")
        subprocess.run(["bash", "scripts/build-gpu.sh", "lib"], cwd=src, env=env, check=True)
    dist = src / "build/gpu/dist"
    (dist / "metal-copy.sha256").write_text(gpu_signature(dist / "lib/libreims_vgpu.so"))


def native(src, work):
    for component in ("camera", "audio", "dns", "location", "gamepad"):
        run(src, "bash", f"scripts/build-{component}.sh")
    run(src, "bash", "scripts/build.sh")
    run(src, "bash", "scripts/build-fwprep.sh")
    gpu_library(src, work)
    run(src, "bash", "scripts/build-gpu.sh", "bundle")


def gpu_host(src, work):
    script = (src / "scripts/build-gpu.sh").read_text()
    recipe = script[script.index("build_host() {"):script.index("build_record() {")]
    with tempfile.TemporaryDirectory(dir=work) as path:
        tmp = Path(path)
        shutil.copytree(src / "gpu/host", tmp / "host")
        run(tmp, "git", "init", "-q")
        run(tmp, "git", "apply", "-p2", HERE / "metal-host.patch")
        shutil.copyfile(HERE / "DisplayTiming.h", tmp / "host/DisplayTiming.h")
        replace(tmp / "host/gpu-host.cpp", "!data || !q.posted_seen || producer - q.posted_seen > data",
                "!data || (!trace && !q.posted_seen) || producer - q.posted_seen > data")
        recipe = recipe.replace('"$REPO/gpu/host/gpu-host.cpp"', '"$HOST_SRC/gpu-host.cpp"')
        subprocess.run(["bash", "-ec", '. gpu/env.sh\nDIST=$GPU_OUT/dist\n' + recipe + "\nbuild_host"],
                       cwd=src, env=dict(os.environ, HOST_SRC=str(tmp / "host")), check=True)


PIPELINE_SOURCES = [HERE.parent / "reims" / name for name in (
    "ios-pipeline.patch", "pipeline_library.mm", "pipeline_record.h", "pipeline_archives.h")]


def bundle_signature():
    return " ".join(build.digest(path) for path in [*PIPELINE_SOURCES, HERE / "metal-bundle.patch"])


def metal_bundle(src, work):
    out = work / "metal16"
    bundle = out / "bundle/reims-graphics.bundle"
    sdk = REPO / "xnu-deps/theos-mac/sdks/iPhoneOS16.5.sdk"
    script = (src / "scripts/build-gpu.sh").read_text()
    recipe = script[script.index("build_bundle() {"):script.index("    # The watch's:")]
    recipe = recipe.replace("-arch arm64e", "-arch arm64")
    recipe = recipe.replace("$COMPAT/RgfxIOSPrefix.h", "$DOMAINS")
    recipe = recipe.replace('-F "$COMPAT" -framework IOGPU', '-F "$SDK16/System/Library/PrivateFrameworks" -framework IOGPU')
    recipe = recipe.replace('clang++ -arch arm64 -isysroot "$SDK"', 'clang++ -arch arm64 -isysroot "$SDK16"')
    with tempfile.TemporaryDirectory(dir=work) as temp:
        guest = Path(temp) / "guest/bundle"
        shutil.copytree(src / "work/src/reims-vgpu/guest/bundle", guest)
        (guest.parent / "kext").symlink_to(src / "work/src/reims-vgpu/guest/kext")
        run(temp, "git", "init", "-q")
        run(temp, "git", "apply", "--unidiff-zero", PIPELINE_SOURCES[0])
        run(temp, "git", "apply", HERE / "metal-bundle.patch")
        for path in PIPELINE_SOURCES[1:]:
            shutil.copyfile(path, guest / "src" / path.name)
        recipe = recipe.replace("SRC=$RVG/guest/bundle", 'SRC="$GUEST"')
        subprocess.run(["bash", "-ec", '. gpu/env.sh\nGPU_OUT="$DEST"\n' + recipe + "\n}\nbuild_bundle"],
                       cwd=src, check=True, env=dict(os.environ, DEST=str(out), SDK16=str(sdk), IOS_MIN="16.5",
                       GUEST=str(guest), DOMAINS=str(HERE.parent / "reims/domains.h"), JOBS="3"))
    info = bundle / "Info.plist"
    data = plistlib.loads(info.read_bytes())
    data.pop("LSMinimumSystemVersion", None)
    data.update(MinimumOSVersion="16.5", CFBundleSupportedPlatforms=["iPhoneOS"])
    info.write_bytes(plistlib.dumps(data))
    run(out, "codesign", "--force", "--sign", "-", bundle)
    (out / "pipeline.sha256").write_text(bundle_signature())


def legacy(src, work, ndk):
    folder = work / "legacy"
    folder.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=work) as temp:
        clean = Path(temp)
        shutil.copytree(src / "kernel", clean / "kernel")
        run(clean, "git", "init", "-q")
        for patch in (build.HERE / "ios16.patch", HERE / "ios16-desktop.patch", HERE / "scanout-kernel.patch",
                      HERE / "metal-kernel.patch"):
            run(clean, "git", "apply", patch)
        shutil.copyfile(HERE / "SharedFrames.h", clean / "kernel/SharedFrames.h")
        shutil.copyfile(HERE / "EdgeSwipe.h", clean / "kernel/EdgeSwipe.h")
        for f in (clean / "kernel").rglob("*"):
            out = folder / f.relative_to(clean)
            if f.is_file() and (not out.exists() or f.read_bytes() != out.read_bytes()):
                out.parent.mkdir(exist_ok=True, parents=True)
                shutil.copy2(f, out)
                out.touch()
    shutil.copy2(src / "CMakeLists.txt", folder)
    run(folder, "cmake", "-S", ".", "-B", "build", "-G", "Ninja", "-DCMAKE_BUILD_TYPE=Release",
        f"-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake", "-DANDROID_ABI=arm64-v8a",
        "-DANDROID_PLATFORM=android-33")
    run(folder, "cmake", "--build", "build")
    strip = next((ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-strip"))
    run(folder, strip, "-o", work / "ikernel16", "build/ikernel")


def replace(path, before, after):
    data = path.read_text()
    if data.count(before) != 1:
        raise ValueError(f"Unexpected source in {path.name}: {before}")
    path.write_text(data.replace(before, after))


def panel(tmp):
    run(tmp, "git", "init", "-q")
    run(tmp, "git", "apply", HERE / "panel.patch")
    run(tmp, "git", "apply", HERE / "scanout-panel.patch")
    run(tmp, "git", "apply", HERE / "metal-panel.patch")
    app = tmp / "app"
    java = app / "src/dev/idroid/panel"
    shutil.copyfile(HERE / "scanout.c", app / "jni/scanout.c")
    shutil.copyfile(HERE / "DisplayTiming.h", app / "jni/DisplayTiming.h")
    for name in ("BootAnimation.java", "WeatherBridge.java", "SharedScanout.java"):
        shutil.copyfile(HERE / name, java / name)
    for variant in ("foreground", "monochrome"):
        shutil.copyfile(HERE / "launcher.xml", app / f"res/drawable/ic_launcher_{variant}.xml")
    for path in app.rglob("*"):
        if path.suffix not in {".c", ".java", ".xml"}:
            continue
        data = path.read_text().replace("dev.idroid.panel", "com.hakios.desktop")
        data = data.replace("dev/idroid/panel", "com/hakios/desktop").replace("Java_dev_idroid_panel_", "Java_com_hakios_desktop_")
        if path.suffix == ".xml":
            data = "".join(line if 'name="about_trademark"' in line else line.replace("iDroid", "HakiOS Desktop")
                           for line in data.splitlines(keepends=True))
        if path.suffix == ".java":
            data = re.sub(r"(?m)^ +UpdateCheck\.onLaunch\(this\);.*\n", "", data)
            data = data.replace('"iDroid"', '"HakiOS Desktop"')
        if path.name == "SettingsActivity.java":
            start = data.index("        updateDetail = row(g,")
            end = data.index("        row(g, getString(R.string.settings_licenses)", start)
            data = data[:start] + ('        row(g, "Based on iDroid", "tiann/iDroid", '
                                   'v -> UpdateCheck.open(this, SOURCE + "/tree/' + build.REV + '"));\n') + data[end:]
        path.write_text(data)


def package(src, work, output, key):
    if not key.is_file():
        raise FileNotFoundError(f"Build the HakiOS debug app first or specify --keystore: {key}")
    with tempfile.TemporaryDirectory(dir=work) as path:
        tmp = Path(path)
        for name in ("app", "guest", "scripts"):
            shutil.copytree(src / name, tmp / name)
        for name in ("LICENSE", "tools", "kernel"):
            (tmp / name).symlink_to(src / name)
        (tmp / "build").mkdir()
        for name in ("android", "gpu", "camera", "guest-audio", "guest-audio-mac", "guest-dns", "guest-location", "guest-gamepad"):
            (tmp / "build" / name).symlink_to(src / "build" / name)
        (tmp / "site").mkdir()
        shutil.copyfile(HERE / "share.svg", tmp / "site/idroid-logo.svg")
        for plist in (tmp / "guest/share").glob("*.plist"):
            plist.write_text(plist.read_text().replace(">iDroid<", ">HakiOS Desktop<"))
        panel(tmp)
        run(tmp, "bash", "scripts/build-installer.sh")
        script = tmp / "scripts/build-apk.sh"
        replace(script, "app/jni/display.c app/jni/video.c", "app/jni/display.c app/jni/video.c app/jni/scanout.c")
        replace(script, "KS=build/debug.keystore", 'KS="$HAKIOS_KEYSTORE"')
        replace(script, "  scripts/build-fwprep.sh android", "  test -s build/android/fwprep")
        replace(script, '"$BT/zipalign" -f 4', '''cp ../ikernel16 "$O/lib/arm64-v8a/libhakios16.so"
mkdir -p "$O/assets/gpu16"
cp -R ../metal16/bundle/reims-graphics.bundle "$O/assets/gpu16/"
(cd "$O" && zip -qr base.apk lib/arm64-v8a/libhakios16.so assets/gpu16)
"$BT/zipalign" -f 4''')
        os.environ["HAKIOS_KEYSTORE"] = str(key)
        run(tmp, "bash", script)
        apk = tmp / "build/apk/idroid.apk"
        with ZipFile(apk) as package:
            missing = REQUIRED - {entry.filename for entry in package.infolist() if entry.file_size}
            if missing:
                raise ValueError(f"Incomplete desktop package: {sorted(missing)}")
        signer = sorted((Path(os.environ["ANDROID_HOME"]) / "build-tools").glob("*/apksigner"))[-1]
        run(tmp, signer, "verify", apk)
        output.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(apk, output)
        print(build.digest(output), output)


def bridges(src, work):
    folder = work / "bridges"
    folder.mkdir(exist_ok=True)
    location = src / "guest/location"
    run(folder, "xcrun", "-sdk", "iphoneos", "clang", "-arch", "arm64", "-miphoneos-version-min=16.5",
        "-Os", "-Wall", "-fobjc-arc", "-framework", "Foundation", "-framework", "CoreLocation",
        "-framework", "ExternalAccessory", location / "idroid-location.m", "-o", "idroid-location")
    run(folder, "codesign", "--force", "--sign", "-", "--timestamp=none", "--entitlements",
        location / "entitlements.plist", "idroid-location")
    run(folder, "xcrun", "-sdk", "iphoneos", "swiftc", "-swift-version", "5", "-target", "arm64-apple-ios16.5",
        "-O", "-parse-as-library", "-import-objc-header", HERE / "WeatherSocket.h",
        "-framework", "Security", HERE / "AppleWeather.swift", "-o", "hakios-weather")
    run(folder, "codesign", "--force", "--sign", "-", "--timestamp=none", "hakios-weather")


def main():
    base = REPO / "out/userspace"
    parser = argparse.ArgumentParser()
    parser.add_argument("--work", type=Path, default=base / "desktop")
    parser.add_argument("--archives", type=Path)
    parser.add_argument("--output", type=Path, default=base / "hakios-desktop-debug.apk")
    parser.add_argument("--keystore", type=Path, default=Path.home() / ".android/debug.keystore")
    parser.add_argument("--package-only", action="store_true")
    args = parser.parse_args()
    work = args.work.resolve()
    src = work / "idroid"
    archives = (args.archives or work).resolve()
    ndk = Path(os.environ.get("ANDROID_NDK", os.environ["ANDROID_HOME"] + "/ndk/28.2.13676358")).resolve()
    os.environ.update(ANDROID_NDK=str(ndk), CMAKE_BUILD_PARALLEL_LEVEL="4", CARGO_BUILD_JOBS="4",
                      CARGO_PROFILE_RELEASE_LTO="false", CARGO_PROFILE_RELEASE_CODEGEN_UNITS="16",
                      IOS_MIN="26.0", JOBS="4", VERSION_NAME="0.1-" + build.REV[:8], VERSION_CODE="1")
    os.environ.setdefault("RUSTUP_TOOLCHAIN", "1.99.0")
    os.environ.setdefault("RUSTC_BOOTSTRAP", "1")
    work.mkdir(parents=True, exist_ok=True)
    if not src.exists() and not args.package_only:
        archives.mkdir(parents=True, exist_ok=True)
        extract(archives, src, "tiann/iDroid", build.REV, build.DIGEST)
        (src / ".hakios-source").write_text(build.REV)
    if not (src / ".hakios-source").is_file() or (src / ".hakios-source").read_text() != build.REV:
        parser.error("Choose a clean --work directory for the current revision")
    gpu = src / "build/gpu"
    library = gpu / "dist/lib/libreims_vgpu.so"
    if not args.package_only:
        archives.mkdir(parents=True, exist_ok=True)
        gpu_sources(src, archives)
        native(src, work)
    else:
        stamp = gpu / "dist/metal-copy.sha256"
        if not library.is_file() or not stamp.is_file() or stamp.read_text() != gpu_signature(library):
            gpu_sources(src, archives)
            gpu_library(src, work)
    host = gpu / "host/bin/gpu-host"
    packaged = gpu / "host/lib/libreims_vgpu.so"
    if (not args.package_only or not host.is_file() or not packaged.is_file() or
            any(host.stat().st_mtime_ns < (HERE / name).stat().st_mtime_ns
                for name in ("metal-host.patch", "DisplayTiming.h")) or
            build.digest(library) != build.digest(packaged)):
        gpu_host(src, work)
    stamp = work / "metal16/pipeline.sha256"
    if (not args.package_only or not (work / "metal16/bundle/reims-graphics.bundle/reims-graphics").is_file()
            or not stamp.is_file() or stamp.read_text() != bundle_signature()):
        if args.package_only:
            gpu_sources(src, archives)
        metal_bundle(src, work)
    legacy(src, work, ndk)
    bridges(src, work)
    package(src, work, args.output.resolve(), args.keystore.resolve())


if __name__ == "__main__":
    main()
