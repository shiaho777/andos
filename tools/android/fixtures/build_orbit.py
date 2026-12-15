import argparse
import os
from pathlib import Path
import plistlib
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile


def main():
    here = Path(__file__).resolve().parent
    theos = Path(os.environ.get("THEOS", here.parents[2] / "xnu-deps/theos-mac"))
    parser = argparse.ArgumentParser(description="Build the Orbit IPA for the HakiOS installation test on macOS.")
    parser.add_argument("output", type=Path)
    parser.add_argument("--sdk", type=Path, default=theos / "sdks/iPhoneOS16.5.sdk")
    args = parser.parse_args()
    with TemporaryDirectory() as work:
        bundle = Path(work) / "Payload/Orbit.app"
        bundle.mkdir(parents=True)
        info = dict(CFBundleDisplayName="轨道 · Orbit", CFBundleExecutable="Orbit",
                    CFBundleIdentifier="org.hakios.orbit", CFBundleName="Orbit",
                    CFBundlePackageType="APPL", CFBundleShortVersionString="2.0",
                    CFBundleSupportedPlatforms=["iPhoneOS"], CFBundleVersion="2",
                    LSRequiresIPhoneOS=True, MinimumOSVersion="16.0", UIDeviceFamily=[1], UILaunchScreen={})
        (bundle / "Info.plist").write_bytes(plistlib.dumps(info))
        subprocess.run(["xcrun", "clang", "-target", "arm64-apple-ios16.0", "-isysroot", args.sdk,
                        "-fobjc-arc", "-framework", "Foundation", "-framework", "UIKit",
                        "-o", bundle / "Orbit", here / "Orbit.m"], check=True)
        subprocess.run(["/usr/bin/codesign", "--force", "--sign", "-", bundle], check=True)
        subprocess.run(["/usr/bin/codesign", "--verify", "--strict", bundle], check=True)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with ZipFile(args.output, "x", compression=ZIP_DEFLATED) as ipa:
            for file in sorted(bundle.rglob("*")):
                if file.is_file():
                    ipa.write(file, file.relative_to(work))


if __name__ == "__main__":
    main()
