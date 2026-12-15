import argparse
import os
from pathlib import Path
import plistlib
import subprocess
import struct
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile
import zlib


def icon(size):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    pixels = bytearray()
    for row in range(size):
        pixels.append(0)
        for column in range(size):
            x, y = (column + .5) / size - .5, (row + .5) / size - .5
            if (x - .22)**2 + (y + .22)**2 < .09**2:
                pixels.extend((111, 250, 217))
            elif .28**2 < x*x + y*y < .34**2 or x*x + y*y < .11**2:
                pixels.extend((255, 255, 255))
            else:
                pixels.extend((88, 86, 214))
    header = struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")


def build_fixture(output, sdk, name):
    here = Path(__file__).resolve().parent
    with TemporaryDirectory() as work:
        bundle = Path(work) / f"Payload/{name}.app"
        bundle.mkdir(parents=True)
        info = dict(CFBundleDisplayName=name, CFBundleExecutable=name,
                    CFBundleIdentifier=f"org.hakios.{name.lower()}", CFBundleName=name,
                    CFBundlePackageType="APPL", CFBundleShortVersionString="2.1",
                    CFBundleSupportedPlatforms=["iPhoneOS"], CFBundleVersion="3",
                    LSRequiresIPhoneOS=True, MinimumOSVersion="16.0", UIDeviceFamily=[1], UILaunchScreen={})
        if name == "Orbit":
            for scale in (2, 3):
                (bundle / f"Orbit60@{scale}x.png").write_bytes(icon(60 * scale))
            info["CFBundleIcons"] = dict(CFBundlePrimaryIcon=dict(CFBundleIconFiles=["Orbit60"]))
        (bundle / "Info.plist").write_bytes(plistlib.dumps(info))
        subprocess.run(["xcrun", "clang", "-target", "arm64-apple-ios16.0", "-isysroot", sdk,
                        "-fobjc-arc", "-framework", "Foundation", "-framework", "UIKit", "-framework", "CoreGraphics",
                        "-o", bundle / name, here / f"{name}.m"], check=True)
        subprocess.run(["/usr/bin/codesign", "--force", "--sign", "-", bundle], check=True)
        subprocess.run(["/usr/bin/codesign", "--verify", "--strict", bundle], check=True)
        output.parent.mkdir(parents=True, exist_ok=True)
        with ZipFile(output, "x", compression=ZIP_DEFLATED) as ipa:
            for file in sorted(bundle.rglob("*")):
                if file.is_file():
                    ipa.write(file, file.relative_to(work))


def build_orbit(output, sdk):
    build_fixture(output, sdk, "Orbit")


def main():
    here = Path(__file__).resolve().parent
    theos = Path(os.environ.get("THEOS", here.parents[2] / "xnu-deps/theos-mac"))
    parser = argparse.ArgumentParser(description="Build a HakiOS test IPA on macOS.")
    parser.add_argument("output", type=Path)
    parser.add_argument("--sdk", type=Path, default=theos / "sdks/iPhoneOS16.5.sdk")
    parser.add_argument("--app", choices=("Orbit", "Pulse", "Swatch", "Postcard"), default="Orbit")
    args = parser.parse_args()
    build_fixture(args.output, args.sdk, args.app)


if __name__ == "__main__":
    main()
