import tempfile
import unittest
from pathlib import Path

from probe import verify_luma, verify_luma_xpc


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

    def test_xpc(self):
        guest = self.guest.replace("reims: luma rendered", """reims: renderer pid=77 client=76
Successfully spawned luma-service[77] because ipc (mach)
reims: renderer completed pid=77 scene=1 signal=1
(user/501/com.hakios.luma-renderer [77]) <Notice>: exited due to exit(0)
reims: luma rendered""")
        host = """reims event export name=3 client=6 value=0
reims event import name=3 client=5 value=0
reims host completed id=5497558138905 seq=1 status=0 error=0 queue=5497558138896
reims relay closed slot=4 client=6
reims host completed id=4398046511116 seq=1 status=0 error=0 queue=4398046511105
reims event released name=3
gpu-host: client 5: context 4 at unit 3
gpu-host: client 6: context 5 at unit 4
gpu-host: shared texture export name=1 client=6 status=0
gpu-host: shared texture import name=1 client=5 status=0
gpu-host: shared texture release name=1
"""
        with self.assertRaisesRegex(RuntimeError, "141, 750"):
            verify_luma(self.out, guest, host)
        with self.panel.open("r+b") as file:
            for y in range(735, 771):
                radius = 18 if 747 <= y < 759 else 6
                file.seek(len(self.header) + (1125 * y + 144 - radius) * 3)
                file.write(bytes((255, 239, 175)) * (2 * radius))
        verify_luma(self.out, guest, host)
        for old, new in (("client=76", "client=75"), ("77", "76"), ("ipc (mach)", "timer"),
                         ("signal=1", "signal=0"), ("exit(0)", "exit(1)"), ("[77])", "[78])"),
                         ("renderer pid", "renderer pid=77 client=76\nreims: renderer pid")):
            with self.subTest(old=old), self.assertRaises(RuntimeError):
                verify_luma_xpc(guest.replace(old, new), host, "76")
        for old, new in (("client=6", "client=5"), ("import name=3", "import name=2"),
                         ("client=5 status=0", "client=7 status=0"), ("status=0", "status=1"),
                         ("value=0", "value=1"), ("event released", "lost"), ("texture release", "lost"),
                         ("context 5", "context 4"), ("closed slot=4", "lost"), ("queue=4398046511105", "queue=5497558138896")):
            with self.subTest(old=old), self.assertRaises(RuntimeError):
                verify_luma_xpc(guest, host.replace(old, new), "76")
        lines = host.splitlines()
        lines[3], lines[4] = lines[4], lines[3]
        with self.assertRaisesRegex(RuntimeError, "GPU work"):
            verify_luma_xpc(guest, "\n".join(lines), "76")

    def test_corrupt_frame(self):
        with self.panel.open("r+b") as file:
            file.seek(len(self.header) + (995 * 1125 + 663) * 3)
            file.write(bytes(3))
        with self.assertRaisesRegex(RuntimeError, "663, 995"):
            verify_luma(self.out, self.guest)
        self.panel.write_bytes(self.header)
        with self.assertRaisesRegex(RuntimeError, "screenshot"):
            verify_luma(self.out, self.guest)
