import math
from pathlib import Path
import tempfile
import unittest

from probe import verify_rings


def texture(filled, bands=((26, 54.5), (63.5, 92), (101, 129.5)), smooth=True):
    data = bytearray(b"F" if filled else b"E")
    for y in range(258):
        for x in range(258):
            radius = math.hypot(x - 128.5, y - 128.5)
            inside = max(min(radius - start, end - radius) for start, end in bands)
            coverage = min(1, max(0, inside + 0.5)) if smooth else int(inside >= 0)
            alpha = round(coverage * (255 if filled else 38))
            data.extend((0, 0, 0, alpha) if filled else (alpha,) * 4)
    return data


class RingReadbackTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.empty = texture(False)
        cls.fill = texture(True)

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.out = Path(directory.name)

    def check(self, data):
        (self.out / "rings.bgra").write_bytes(data)
        verify_rings(self.out)

    def test_both_states_in_any_order(self):
        self.check(self.fill + self.empty + self.fill)
        for name, frame in (("empty", self.empty), ("fill", self.fill)):
            preview = (self.out / f"rings-{name}-alpha.pgm").read_bytes()
            self.assertEqual(preview, b"P5\n258 258\n255\n" + frame[4::4])

    def test_missing_and_incomplete_captures(self):
        for data in (b"", self.empty, self.fill, self.empty + self.fill[:-1], b"?" + self.empty[1:]):
            with self.assertRaises(RuntimeError):
                self.check(data)

    def test_every_texture_must_match(self):
        wrong_color = self.fill.copy()
        wrong_color[1] = 255
        for bad in (wrong_color, texture(True, ((26, 54.5), (101, 129.5))),
                    texture(False, ((26, 92), (101, 129.5))), texture(True, smooth=False)):
            with self.assertRaises(RuntimeError):
                self.check(self.empty + self.fill + bad)


if __name__ == "__main__":
    unittest.main()
