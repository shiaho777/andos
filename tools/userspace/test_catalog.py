import hashlib
from io import BytesIO
from pathlib import Path
import plistlib
import struct
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from catalog import check_binary, describe


def binary(platform=2, minimum=0x100000, encrypted=0, subtype=0):
    commands = struct.pack("<6I", 0x32, 24, platform, minimum, 0x100500, 0)
    commands += struct.pack("<6I", 0x2c, 24, 0, 0, encrypted, 0)
    return struct.pack("<8I", 0xfeedfacf, 0x0100000c, subtype, 2, 2, len(commands), 0, 0) + commands


class CatalogTest(unittest.TestCase):
    def bundle(self, path, identifier):
        with ZipFile(path, "w") as archive:
            fields = dict(CFBundlePackageType="APPL", CFBundleIdentifier=identifier,
                          CFBundleExecutable="Runner", CFBundleDisplayName="练习")
            archive.writestr("Payload/Practice.app/Info.plist", plistlib.dumps(fields, fmt=plistlib.FMT_BINARY))
            archive.writestr("Payload/Practice.app/Runner", binary())

    def test_reads_original_archive_and_distinct_executable(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "arbitrary.ipa"
            self.bundle(path, "dev.example.practice")
            before = path.read_bytes()
            self.assertEqual(describe(path, 390, 844), dict(
                bundle="dev.example.practice", title="练习", width=390, height=844,
                sha256=hashlib.sha256(before).hexdigest()))
            self.assertEqual(before, path.read_bytes())

    def test_rejects_reserved_bundle_identifiers(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "test.ipa"
            for name in ("com.apple.test", "ORG.hakios.atlas", "org.hakios.orbit", "a..b", "a/b"):
                self.bundle(path, name)
                with self.subTest(name=name), self.assertRaises(ValueError):
                    describe(path, 390, 844)

    def test_checks_architecture_target_and_unencrypted_code(self):
        for data in (binary(platform=7), binary(minimum=0x110000), binary(encrypted=1),
                     binary(subtype=2), binary()[:-1], bytes(32)):
            with self.subTest(data=data), self.assertRaises(ValueError):
                check_binary(BytesIO(data), len(data))


if __name__ == "__main__":
    unittest.main()
