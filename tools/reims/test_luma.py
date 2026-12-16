import tempfile
import unittest
from pathlib import Path

from probe import verify_luma


class LumaTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.out = Path(directory.name)
        self.panel = self.out / "springboard.ppm"
        self.guest = """reims: luma installed org.hakios.luma
reims: luma open requested
UIKitApplication:org.hakios.luma[0] Successfully spawned Luma[76]
<sceneID:org.hakios.luma-default> background -> foreground
MiniIOSurface: Luma[76] created surface 49: 670x730 'BGRA'
MiniIOMobileFramebuffer: swap #13: surfaces in layers 0x3 now visible: 49 50 0 0
reims: luma rendered
"""
        self.header = b"P6\n1125 2436\n255\n"
        data = bytearray((20, 19, 33)) * (1125 * 2436)
        for x, y, radius, color in [(301, 1152, 3, (194, 120, 105)), (221, 1250, 3, (137, 88, 96)),
                                    (412, 1261, 3, (85, 58, 87)), (512, 1327, 3, (37, 31, 79)),
                                    (562, 664, 480, (81, 60, 148)), (713, 998, 60, (255, 239, 175)),
                                    (562, 1705, 480, (21, 18, 46))]:
            for row in range(y - 3, y + 4):
                start = (1125 * row + x - radius) * 3
                stripe = bytes(color) * (2 * radius + 1)
                data[start:start + len(stripe)] = stripe
        self.panel.write_bytes(self.header + data)

    def test_foreground(self):
        verify_luma(self.out, self.guest)
        for marker in ("luma installed", "luma open requested", "luma rendered", "-> foreground",
                       "Luma[76] created", "670x730", "0x3", "49 50"):
            with self.subTest(marker=marker), self.assertRaises(RuntimeError):
                verify_luma(self.out, self.guest.replace(marker, "missing"))
        with self.assertRaises(RuntimeError):
            verify_luma(self.out, self.guest + "userabort: Luma[76]")
        with self.assertRaises(RuntimeError):
            verify_luma(self.out, self.guest + "<sceneID:org.hakios.luma-default> foreground -> background")
        with self.assertRaises(RuntimeError):
            verify_luma(self.out, self.guest.replace("49 50", "49 49"))
        lines = self.guest.splitlines()
        lines[4], lines[5] = lines[5], lines[4]
        with self.assertRaises(RuntimeError):
            verify_luma(self.out, "\n".join(lines))

    def test_corrupt_frame(self):
        with self.panel.open("r+b") as file:
            file.seek(len(self.header) + (995 * 1125 + 663) * 3)
            file.write(bytes(3))
        with self.assertRaisesRegex(RuntimeError, "663, 995"):
            verify_luma(self.out, self.guest)
        self.panel.write_bytes(self.header)
        with self.assertRaisesRegex(RuntimeError, "screenshot"):
            verify_luma(self.out, self.guest)
