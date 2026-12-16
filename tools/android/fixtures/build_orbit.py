import argparse
import os
from pathlib import Path
import plistlib
import subprocess
import struct
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile
import zlib


def icon(size, name="Orbit"):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    pixels = bytearray()
    for row in range(size):
        pixels.append(0)
        for column in range(size):
            x, y = (column + .5) / size - .5, (row + .5) / size - .5
            if name == "Luma":
                if y < .09:
                    color = (255, 239, 175) if x*x + (y + .06)**2 < .044 else (99, 72, 146)
                elif y < .16:
                    color = (255, 155, 115)
                else:
                    color = (37, 31, 79) if abs(x) > .11 or y > .25 else (255, 185, 133)
                pixels.extend(color)
            elif name == "Prism":
                u = x * .95 + y * .31
                v = y * .95 - x * .31
                color = (16, 17, 26)
                for i, tint in enumerate(((149, 119, 255), (100, 221, 255), (186, 250, 121))):
                    if (u - (i - 1) * .19)**2 + max(-.08 - .10 * i - v, 0, v - .18)**2 < .072**2:
                        color = tint
                pixels.extend(color)
            elif (x - .22)**2 + (y + .22)**2 < .09**2:
                pixels.extend((111, 250, 217))
            elif .28**2 < x*x + y*y < .34**2 or x*x + y*y < .11**2:
                pixels.extend((255, 255, 255))
            else:
                pixels.extend((88, 86, 214))
    header = struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")


def build_fixture(output, sdk, name, *, renderer_library=None, step_luma=False, previous_orbit=False):
    here = Path(__file__).resolve().parent
    with TemporaryDirectory() as work:
        bundle = Path(work) / f"Payload/{name}.app"
        bundle.mkdir(parents=True)
        info = dict(CFBundleDisplayName=name, CFBundleExecutable=name,
                    CFBundleIdentifier=f"org.hakios.{name.lower()}", CFBundleName=name,
                    CFBundlePackageType="APPL", CFBundleShortVersionString="2.1",
                    CFBundleSupportedPlatforms=["iPhoneOS"], CFBundleVersion="3",
                    LSRequiresIPhoneOS=True, MinimumOSVersion="16.0", UIDeviceFamily=[1], UILaunchScreen={})
        frameworks = []
        if previous_orbit:
            frameworks.append("-DHK_ORBIT_DOCUMENT")
            info.update(CFBundleShortVersionString="2.0", CFBundleVersion="2")
        if name == "Prism":
            source = here.parents[1] / "reims/avc_mp4.m"
            frameworks = ["-framework", "AVFoundation", "-framework", "CoreMedia", "-framework", "QuartzCore"]
            subprocess.run(["xcrun", "clang", "-fobjc-arc", "-Os", "-Wall", "-Werror", "-framework", "Foundation",
                            "-framework", "CoreVideo", *frameworks, source, "-o", Path(work) / "movie"], check=True)
            subprocess.run([Path(work) / "movie", bundle / "clip.mp4", "--prism"], check=True)
        elif name == "Luma":
            info["UIRequiredDeviceCapabilities"] = ["metal"]
            frameworks = ["-framework", "Metal", "-framework", "QuartzCore"]
            if renderer_library:
                frameworks.extend(["-DHK_LUMA_XPC", here.parents[1] / "reims/luma_client.m"])
                if step_luma:
                    frameworks.append("-DHK_LUMA_STEP")
            air = Path(work) / "Luma.air"
            subprocess.run(["xcrun", "-sdk", "iphoneos", "metal", "-target", "air64-apple-ios16.5",
                            "-c", here / "Luma.metal", "-o", air], check=True)
            subprocess.run(["xcrun", "-sdk", "iphoneos", "metallib", air, "-o", renderer_library or bundle / "default.metallib"],
                           check=True)
        if name in ("Prism", "Luma"):
            info["UISupportedInterfaceOrientations"] = ["UIInterfaceOrientationPortrait"]
        if name in ("Orbit", "Prism", "Luma"):
            for scale in (2, 3):
                (bundle / f"{name}60@{scale}x.png").write_bytes(icon(60 * scale, name))
            info["CFBundleIcons"] = dict(CFBundlePrimaryIcon=dict(CFBundleIconFiles=[f"{name}60"]))
        (bundle / "Info.plist").write_bytes(plistlib.dumps(info))
        subprocess.run(["xcrun", "clang", "-target", "arm64-apple-ios16.0", "-isysroot", sdk,
                        "-fobjc-arc", "-framework", "Foundation", "-framework", "UIKit", "-framework", "CoreGraphics",
                        *frameworks, "-o", bundle / name, here / f"{name}.m"], check=True)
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
    parser.add_argument("--app", choices=("Orbit", "Pulse", "Swatch", "Postcard", "Prism", "Luma"), default="Orbit")
    parser.add_argument("--previous-orbit", action="store_true", help="Build Orbit 2.0 for the IPA update test")
    args = parser.parse_args()
    if args.previous_orbit and args.app != "Orbit":
        parser.error("--previous-orbit requires Orbit")
    build_fixture(args.output, args.sdk, args.app, previous_orbit=args.previous_orbit)


if __name__ == "__main__":
    main()
