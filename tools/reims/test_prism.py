from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from probe import prism_rgb, verify_prism, verify_prism_panel


class PrismTest(unittest.TestCase):
    def setUp(self):
        self.guest = [
            "reims: prism installed org.hakios.prism",
            "reims: prism open requested",
            "UIKitApplication:org.hakios.prism[abc] Successfully spawned Prism[73]",
            "<sceneID:org.hakios.prism-default> unspecified -> foreground",
            "hakios: mediaserverd: MediaCodec AVC registration status=0",
            "hakios: mediaserverd: AVC pid=74 MediaCodec=1",
            *[f"[ok] Prism frame {i} at scanout {i * 2 + 12}" for i in range(6)],
            "reims: prism playback ended",
        ]
        self.host = ["reims AVC decoder=c2.test.decoder size=176x96"]
        self.host.extend(f"reims AVC frame pts={i} bytes=25344" for i in range(1, 7))

    def verify(self):
        with patch("probe.verify_prism_panel") as check:
            verify_prism(Path("out"), "\n".join(self.guest), "\n".join(self.host))
            self.assertEqual([call.args[1] for call in check.call_args_list], [0, 1, 2, 3, 4, 5, 5])

    def test_installed_foreground_player(self):
        self.verify()
        self.host.append("reims AVC closed")
        self.verify()
        for lines in (self.guest, self.host):
            for index, marker in enumerate(lines):
                if marker == "reims AVC closed":
                    continue
                lines[index] = ""
                with self.subTest(missing=marker), self.assertRaises(RuntimeError):
                    self.verify()
                lines[index] = marker

    def test_frames_remain_distinguishable(self):
        for frame in range(1, 6):
            changes = []
            for block in range(66):
                previous = prism_rgb(frame - 1, block)
                current = prism_rgb(frame, block)
                if previous != current:
                    changes.append(max(abs(a - b) for a, b in zip(previous, current)))
            with self.subTest(frame=frame):
                self.assertEqual(len(changes), 1)
                self.assertGreaterEqual(changes[0], 100)

    def test_scanout_and_decoder_identity(self):
        for index, old, new in [(3, "foreground", "background"), (5, "pid=74", "pid=73"),
                                (5, "Codec=1", "Codec=0"), (7, "14", "12"), (7, "14", "15"),
                                (7, "14", "18"), (7, "frame 1", "frame 2")]:
            original = self.guest[index]
            self.guest[index] = original.replace(old, new)
            with self.subTest(new=new), self.assertRaises(RuntimeError):
                self.verify()
            self.guest[index] = original

    def test_prism_pixel_checks(self):
        self.assertEqual(prism_rgb(0, 0), (49, 6, 0))
        self.assertEqual(prism_rgb(5, 10), (67, 250, 195))
        header = b"P6\n1125 2436\n255\n"
        panel = bytearray(header) + bytearray(1125 * 2436 * 3)
        for block in range(66):
            row = bytes(prism_rgb(3, block)) * 90
            for y in range(756 + 90 * (block // 11), 846 + 90 * (block // 11)):
                address = len(header) + (y * 1125 + 67 + 90 * (block % 11)) * 3
                panel[address:address + len(row)] = row
        with tempfile.TemporaryDirectory() as folder:
            screen = Path(folder) / "frame.ppm"
            screen.write_bytes(panel)
            verify_prism_panel(screen, 3)
            for index in (0, 1, 2, 4, 5):
                with self.subTest(index=index), self.assertRaises(RuntimeError):
                    verify_prism_panel(screen, index)
            panel[len(header) + (825 * 1125 + 136) * 3] ^= 255
            screen.write_bytes(panel)
            with self.assertRaises(RuntimeError):
                verify_prism_panel(screen, 3)
            screen.write_bytes(header)
            with self.assertRaises(RuntimeError):
                verify_prism_panel(screen, 3)
