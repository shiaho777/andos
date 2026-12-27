import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import re
import runpy
import shutil
import struct
import subprocess
import sys
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(REPO / "tools/apfs"))
import apfs

CACHE = "System/Cryptexes/OS/System/Library/Caches/com.apple.dyld"
MAIN = "dyld_shared_cache_arm64"
FONTS = ("System/Library/Fonts/CoreUI/SFUI.ttf", "System/Library/Fonts/Core/Helvetica.ttc",
         "System/Library/Fonts/LanguageSupport/PingFang.ttc")
OPTIONAL_FONTS = ("System/Library/Fonts/Core/HelveticaNeue.ttc",
                  "System/Library/Fonts/CoreAddition/AppleColorEmoji-160px.ttc")
IKERNEL = json.loads((HERE / "ikernel.json").read_text())
REV, DIGEST = IKERNEL["revision"], IKERNEL["archive"]


def run(*args):
    subprocess.run(args, check=True)


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def build_window(sdk, output):
    run("xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", sdk,
        "-Wall", "-Wextra", "-Werror", "-O2", "-fobjc-arc", "-dynamiclib",
        "-framework", "Foundation", "-framework", "UIKit", "-framework", "CoreGraphics",
        "-framework", "CoreFoundation", "-framework", "QuartzCore",
        "-install_name", "/Library/HakiOS/HakiOSWindow.dylib", HERE / "UIKitMain.m",
        HERE / "UIKitLifecycle.m", HERE / "UIKitControls.m", HERE / "UIKitEditor.m",
        HERE / "UIKitScroll.m", HERE / "UIKitPointer.m", HERE / "UIKitDisplay.m",
        HERE / "UIKitDefaults.m", "-o", output)
    run("codesign", "--force", "--sign", "-", "--timestamp=none", output)
    run("codesign", "--verify", "--strict", output)


def build_atlas(sdk, work, output):
    app = work / "Atlas.app"
    app.mkdir()
    info = dict(CFBundleIdentifier="org.hakios.atlas", CFBundlePackageType="APPL",
                CFBundleName="Atlas", CFBundleExecutable="Atlas", CFBundleVersion="1",
                CFBundleShortVersionString="1.0", MinimumOSVersion="16.5",
                CFBundleSupportedPlatforms=["iPhoneOS"], LSRequiresIPhoneOS=True)
    (app / "Info.plist").write_bytes(plistlib.dumps(info, fmt=plistlib.FMT_BINARY))
    shutil.copyfile(HERE / "route.json", app / "route.json")
    run("xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", sdk,
        "-Wall", "-Wextra", "-Werror", "-O2", "-fobjc-arc", "-framework", "Foundation",
        "-framework", "UIKit", "-framework", "CoreGraphics", "-framework", "QuartzCore",
        HERE / "Atlas.m", HERE / "AtlasView.m", HERE / "AtlasDefaults.m", "-o", app / "Atlas")
    run("codesign", "--force", "--sign", "-", "--timestamp=none", app)
    run("codesign", "--verify", "--strict", app)
    with ZipFile(output, "x") as ipa:
        for path in sorted(app.rglob("*")):
            if path.is_file():
                entry = ZipInfo("Payload/Atlas.app/" + path.relative_to(app).as_posix())
                entry.external_attr = (0o100755 if path == app / "Atlas" else 0o100644) << 16
                ipa.writestr(entry, path.read_bytes(), compress_type=ZIP_DEFLATED)


def build_kernel(args, work, output):
    archive = args.archive or work / "iDroid.tar.gz"
    if args.archive is None:
        run("curl", "-fsSL", "--retry", "2", f"https://codeload.github.com/tiann/iDroid/tar.gz/{REV}", "-o", archive)
    if digest(archive) != DIGEST:
        raise ValueError("iDroid source checksum mismatch")
    source = work / "source"
    source.mkdir()
    run("tar", "-xzf", archive, "--strip-components", "1", "-C", source)
    run("git", "init", "-q", source)
    run("git", "-C", source, "apply", HERE / "ios16.patch")
    build = work / "build"
    cmake = args.cmake / "bin/cmake"
    run(cmake, "-G", "Ninja", "-S", source, "-B", build, "-DCMAKE_BUILD_TYPE=Release",
        f"-DCMAKE_MAKE_PROGRAM={args.cmake}/bin/ninja",
        f"-DCMAKE_TOOLCHAIN_FILE={args.ndk}/build/cmake/android.toolchain.cmake",
        "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-33")
    run(cmake, "--build", build, "--parallel", "4")
    llvm = args.ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin"
    run(llvm / "llvm-strip", "-o", output, build / "ikernel")
    shutil.copyfile(source / "LICENSE", work / "runtime/assets/userspace/LICENSE")
    shutil.copyfile(HERE / "ios16.patch", work / "runtime/assets/userspace/ios16.patch")


def resource(node):
    if not node.decmpfs or struct.unpack_from("<II", node.decmpfs) != (apfs.DECMPFS_MAGIC, 4):
        raise ValueError("Expected HakiOS zlib resource fork")
    flags, info = node.xattrs[apfs.RSRC_FORK_XATTR_NAME]
    oid, size = struct.unpack_from("<QQ", info)
    extents = node.vol.extents(oid)
    if not flags & apfs.XATTR_DATA_STREAM or len(extents) != 1:
        raise ValueError("Expected contiguous resource fork")
    logical, length, physical = extents[0]
    if logical or not physical or size > length:
        raise ValueError("Invalid resource fork extent")
    return physical * node.vol.c.block_size, size


def subcaches(main):
    offset, count = struct.unpack_from("<II", main, 0x188)
    if not 1 <= count <= 64 or offset + 56 * count > len(main):
        raise ValueError("Invalid subcache table")
    names = {}
    for i in range(count):
        entry = main[offset + 56 * i:offset + 56 * (i + 1)]
        suffix = entry[24:].split(b"\0", 1)[0].decode("ascii")
        if not re.fullmatch(r"\.[0-9]+(?:\.dyld(?:data|linkedit))?", suffix) or suffix in names:
            raise ValueError("Invalid subcache suffix")
        names[suffix] = entry[:16]
    return names


def cache_layout(data, uuid):
    if not data.startswith(b"dyld_v1   arm64\0") or (uuid and data[0x58:0x68] != uuid):
        raise ValueError("Mismatched ARM64 subcache")
    table, count = struct.unpack_from("<II", data, 0x138)
    if not 1 <= count <= 64 or table + count * 56 > len(data):
        raise ValueError("Invalid mapping table")
    thread_reads, slides = [], []
    for i in range(count):
        _, size, offset, info, length, _, _, prot = struct.unpack_from("<6Q2I", data, table + 56 * i)
        if offset + size > len(data) or info + length > len(data):
            raise ValueError("Mapping outside cache")
        if prot & 4:
            pos = offset
            while True:
                pos = data.find(b"\xd0\x3b\xd5", pos, offset + size)
                if pos == -1:
                    break
                if pos % 4 == 1 and data[pos - 1] & 224 == 96:
                    thread_reads.append(pos - 1)
                pos += 3
        if length:
            version, page, start, pages, _, extra, mask, add = struct.unpack_from("<6IQQ", data, info)
            if ((version, page, extra, mask, add) != (2, 4096, 0, 0xffff0000000000, 0)
                    or start + 2 * pages > length or pages * page > size):
                raise ValueError("Unsupported dyld slide info")
            slides.append([offset, info + start, pages])
    return thread_reads, slides


def prepare_cache(data, reads, slides):
    if not reads and not slides:
        return data
    output = bytearray(data)
    for offset in reads:
        insn, = struct.unpack_from("<I", output, offset)
        if insn >> 5 != 0xd53bd060 >> 5:
            raise ValueError("Unexpected thread register instruction")
        struct.pack_into("<I", output, offset, 0xaa1203e0 | (insn & 31))
    for offset, table, pages in slides:
        starts = struct.unpack_from(f"<{pages}H", output, table)
        for index, first in enumerate(starts):
            if first == 0x4000:
                continue
            page = offset + index * 4096
            pointer = first * 4
            while True:
                if pointer > 4096 - 8:
                    raise ValueError("Invalid slide chain")
                value, = struct.unpack_from("<Q", output, page + pointer)
                delta = value & 0xffff0000000000
                if not delta:
                    break
                struct.pack_into("<Q", output, page + pointer, value ^ delta)
                pointer += delta >> 38
    return output


def prepared_digest(data, reads, slides):
    return hashlib.sha256(prepare_cache(data, reads, slides)).hexdigest()


def index_image(path):
    disk = apfs.Container(path)
    try:
        volume = disk.volumes()[0]

        def inode(name):
            item = volume.lookup(name)
            if not item or item[1] != 8:
                raise ValueError(f"Missing regular file {name}")
            return volume.inode(item[0])

        version = plistlib.loads(inode("System/Library/CoreServices/SystemVersion.plist").contents())
        if version.get("ProductBuildVersion") != "20F66" or version.get("ProductVersion") != "16.5":
            raise ValueError("Expected iOS 16.5 (20F66)")
        main = inode(f"{CACHE}/{MAIN}").contents()
        names = {"usr/lib/dyld": None, f"{CACHE}/{MAIN}": None}
        names.update({f"{CACHE}/{MAIN}{suffix}": uuid for suffix, uuid in subcaches(main).items()})
        names.update(dict.fromkeys(FONTS))
        for name in OPTIONAL_FONTS:
            if volume.lookup(name):
                names[name] = None
        files = []
        for name, uuid in names.items():
            node = inode(name)
            offset, length = resource(node)
            data = node.contents()
            if len(data) != node.size or not 0 < len(data) < 1 << 31:
                raise ValueError(f"Invalid length for {name}")
            reads, slides = cache_layout(data, uuid) if name.startswith(CACHE + "/") else ([], [])
            files.append(dict(name=name, offset=offset, length=length, size=len(data),
                              sha256=hashlib.sha256(data).hexdigest(), reads=reads, slides=slides,
                              prepared=prepared_digest(data, reads, slides)))
            del data
        return dict(image=digest(path), files=files, systemVersion=version["ProductVersion"],
                    systemBuild=version["ProductBuildVersion"], **IKERNEL)
    finally:
        disk.close()


def main():
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
    theos = Path(os.environ.get("THEOS", REPO / "xnu-deps/theos-mac"))
    parser = argparse.ArgumentParser()
    parser.add_argument("image", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--ndk", type=Path, default=sdk / "ndk/28.2.13676358")
    parser.add_argument("--cmake", type=Path, default=sdk / "cmake/3.22.1")
    parser.add_argument("--sdk", type=Path, default=theos / "sdks/iPhoneOS16.5.sdk")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("output already exists")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as scratch:
        work = Path(scratch).resolve()
        assets = work / "runtime/assets/userspace"
        libs = work / "runtime/jniLibs/arm64-v8a"
        assets.mkdir(parents=True)
        libs.mkdir(parents=True)
        kernel = libs / "libhakios_userspace.so"
        build_kernel(args, work, kernel)
        run("xcrun", "clang", "-target", "arm64-apple-ios16.5", "-isysroot", args.sdk,
            "-Wall", "-Wextra", "-Werror", "-O2", HERE / "probe.c", "-o", assets / "probe")
        run("codesign", "-s", "-", "-f", assets / "probe")
        window = assets / "HakiOSWindow.dylib"
        build_window(args.sdk, window)
        build_atlas(args.sdk, work, assets / "Atlas.ipa")
        build_orbit = runpy.run_path(str(REPO / "tools/android/fixtures/build_orbit.py"))["build_orbit"]
        build_orbit(assets / "Orbit.ipa", args.sdk)
        index = index_image(args.image)
        index["kernel"] = digest(kernel)
        index["window"] = digest(window)
        index.update(json.loads((HERE / "protocol.json").read_text()))
        index["atlas"] = digest(assets / "Atlas.ipa")
        index["orbit"] = digest(assets / "Orbit.ipa")
        (assets / "index.json").write_text(json.dumps(index, separators=(",", ":")) + "\n")
        (work / "runtime").rename(args.output)


if __name__ == "__main__":
    main()
