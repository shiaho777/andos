import argparse
import hashlib
import json
from pathlib import Path
import plistlib
import re
import struct
import tempfile
from zipfile import BadZipFile, ZipFile


def check_binary(source, length):
    header = source.read(32)
    if len(header) != 32:
        raise ValueError("Truncated Mach-O header")
    magic, cpu, subtype, kind, count, size = struct.unpack_from("<6I", header)
    if (magic, cpu, kind) != (0xfeedfacf, 0x0100000c, 2) or subtype & 0xffffff not in (0, 1):
        raise ValueError("Expected a single ARM64 iOS executable")
    if not 0 < count <= size // 8 or size > min(4 << 20, length - 32):
        raise ValueError("Invalid load command table")
    commands = source.read(size)
    offset = 0
    ios = False
    for _ in range(count):
        if offset + 8 > len(commands):
            raise ValueError("Truncated load command")
        cmd, span = struct.unpack_from("<II", commands, offset)
        if span < 8 or span % 8 or offset + span > len(commands):
            raise ValueError("Invalid load command")
        if cmd in (0x21, 0x2c):
            if span < 20 or struct.unpack_from("<I", commands, offset + 16)[0]:
                raise ValueError("Only unencrypted development builds are supported")
        if cmd in (0x25, 0x32):
            if span < (24 if cmd == 0x32 else 16):
                raise ValueError("Invalid deployment target")
            platform, version = struct.unpack_from("<II", commands, offset + 8)
            if cmd == 0x25:
                platform, version = 2, platform
            if platform != 2 or version > 0x100500:
                raise ValueError("Requires an iOS device build targeting iOS 16.5 or earlier")
            ios = True
        offset += span
    if offset != size or not ios:
        raise ValueError("Missing or inconsistent iOS deployment target")


def describe(path, width, height):
    with path.open("rb") as stream:
        digest = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
        with ZipFile(stream) as ipa:
            names = ipa.namelist()
            plists = [name for name in names if re.fullmatch(r"Payload/[^/]+\.app/Info\.plist", name)]
            if len(plists) != 1 or len(set(names)) != len(names) or ipa.getinfo(plists[0]).file_size > 1048576:
                raise ValueError("Expected one application bundle without duplicate entries")
            info = plistlib.loads(ipa.read(plists[0]))
            bundle = info.get("CFBundleIdentifier", "")
            if (info.get("CFBundlePackageType") != "APPL" or len(bundle) > 200 or
                    not re.fullmatch(r"[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)*", bundle) or
                    bundle.lower().startswith("com.apple.") or
                    bundle.lower() in ("org.hakios.atlas", "org.hakios.orbit")):
                raise ValueError("Invalid or reserved bundle identifier")
            executable = info.get("CFBundleExecutable", "")
            if not executable or "/" in executable or "\\" in executable:
                raise ValueError("Invalid executable name")
            entry = ipa.getinfo(plists[0].rsplit("/", 1)[0] + "/" + executable)
            with ipa.open(entry) as source:
                check_binary(source, entry.file_size)
            title = info.get("CFBundleDisplayName") or info.get("CFBundleName") or bundle
            if not isinstance(title, str) or not title.isprintable() or not title.strip() or len(title) > 128:
                title = bundle
            return dict(bundle=bundle, title=title, width=width, height=height, sha256=digest.hexdigest())


def main():
    parser = argparse.ArgumentParser(description="Register trusted local UIKit builds for an experimental HakiOS APK.")
    parser.add_argument("runtime", type=Path)
    parser.add_argument("ipa", type=Path, nargs="*")
    parser.add_argument("--viewport", default="375x812", help="Window size in points for this catalog")
    args = parser.parse_args()
    assets = args.runtime / "assets/userspace"
    if not (assets / "HakiOSWindow.dylib").is_file() or not (assets / "index.json").is_file():
        parser.error("Expected an existing userspace runtime")
    match = re.fullmatch(r"([1-9][0-9]{0,3})x([1-9][0-9]{0,3})", args.viewport)
    if not match or max(map(int, match.groups())) > 1024:
        parser.error("Expected WIDTHxHEIGHT in points, at most 1024 per side")
    apps = []
    for path in args.ipa:
        try:
            app = describe(path, *map(int, match.groups()))
        except (BadZipFile, OSError, ValueError, KeyError, TypeError, RuntimeError, plistlib.InvalidFileException) as error:
            parser.error(f"{path}: {error}")
        if any(item["bundle"].lower() == app["bundle"].lower() for item in apps):
            parser.error(f"Duplicate bundle identifier: {app['bundle']}")
        apps.append(app)
    with tempfile.NamedTemporaryFile(mode="w", dir=assets, delete=False) as temp:
        json.dump(apps, temp)
    Path(temp.name).replace(assets / "apps.json")
    print(f"Registered {len(apps)} developer builds in {assets / 'apps.json'}")
    for app in apps:
        print(app["bundle"], app["sha256"])


if __name__ == "__main__":
    main()
