import hashlib
import runpy
import unittest
from unittest.mock import Mock, patch

import probe


class BoardShaderTest(unittest.TestCase):
    framework = "System/Library/PrivateFrameworks/VectorKit.framework"
    libraries = ("default.metallib", "metal_libraries/AlloyCommonLibrary.metallib")

    def test_select_vector_kit_resources(self):
        wanted = runpy.run_path(str(probe.ROOT / "sysimage/select-system.py"))["wanted_file"]
        for name, size in zip(self.libraries, (2466580, 46569)):
            self.assertTrue(wanted(f"{self.framework}/{name}", size))
        self.assertTrue(wanted(f"{self.framework}/metal_libraries/.alloymeta", 17))
        self.assertFalse(wanted(f"{self.framework}/metal_libraries/other.metallib", 46569))
        self.assertFalse(wanted("System/Library/PrivateFrameworks/Other.framework/default.metallib", 2466580))

    def test_only_pipeline_probe_requires_vector_kit(self):
        with patch.object(probe.apfs, "Container") as container, patch.object(probe, "check_shader") as check:
            for pipelines, widgets in ((False, False), (False, True), (True, False)):
                check.reset_mock()
                probe.check_board_shaders("system.apfs", pipelines, widgets)
                paths = [call.args[1] for call in check.call_args_list if self.framework in call.args[1]]
                self.assertCountEqual(paths, [f"{self.framework}/{name}" for name in self.libraries] if pipelines else [])
            self.assertEqual(container.return_value.close.call_count, 3)

    def test_shader_preflight_requires_matching_content(self):
        volume = Mock()
        expected = hashlib.sha256(b"MTLB").hexdigest()
        for name in self.libraries:
            path = f"{self.framework}/{name}"
            volume.lookup.return_value = None
            with self.assertRaisesRegex(ValueError, "Missing " + path):
                probe.check_shader(volume, path, expected)
            volume.lookup.return_value = (42, 8)
            for data in (b"", b"MTLX"):
                volume.inode.return_value.contents.return_value = data
                with self.assertRaisesRegex(ValueError, path + " SHA-256"):
                    probe.check_shader(volume, path, expected)
            volume.inode.return_value.contents.return_value = b"MTLB"
            probe.check_shader(volume, path, expected)
