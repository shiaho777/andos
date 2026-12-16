import tempfile
import unittest
from pathlib import Path

from probe import compare_luma_scene, verify_captures, verify_luma, verify_luma_panel, verify_luma_xpc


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

    def test_xpc_star(self):
        with self.assertRaisesRegex(RuntimeError, "Missing or stale"):
            verify_luma_panel(self.panel, 1, 144)
        with self.panel.open("r+b") as file:
            for y in range(735, 771):
                radius = 18 if 747 <= y < 759 else 6
                file.seek(len(self.header) + (1125 * y + 144 - radius) * 3)
                file.write(bytes((255, 239, 175)) * (2 * radius))
        verify_luma_panel(self.panel, 1, 144)
        with self.assertRaisesRegex(RuntimeError, "Missing or stale"):
            verify_luma_panel(self.panel, 1, 204)
        for wrong_scene in (0, 2):
            with self.assertRaises(RuntimeError):
                verify_luma_panel(self.panel, wrong_scene, 144)
        with self.panel.open("r+b") as file:
            file.seek(len(self.header) + (1125 * 753 + 204) * 3)
            file.write(bytes((255, 239, 175)))
        with self.assertRaisesRegex(RuntimeError, "Missing or stale"):
            verify_luma_panel(self.panel, 1, 144)

    def test_repeated_scene(self):
        first = bytearray(1005 * 1095 * 3)
        second = first.copy()
        for x in (444, 264):
            second[((753 - 648) * 1005 + x - 60) * 3] = 255
        compare_luma_scene(first, second, 444, 264)
        second[((753 - 648) * 1005 + 264 - 60 + 18) * 3] = 255
        with self.assertRaisesRegex(RuntimeError, "outside"):
            compare_luma_scene(first, second, 444, 264)

    def test_xpc_scanouts(self):
        captures = "".join(f"[ok] Luma frame {i} at scanout {10 + i * 2}\n" for i in range(6))
        verify_captures(captures, "Luma", 6)
        for old, new in (("frame 2", "frame 3"), ("scanout 12", "scanout 10"), ("scanout 16", "scanout 17"),
                         ("scanout 10", "scanout 22"), ("frame 0", "lost")):
            with self.subTest(old=old), self.assertRaises(RuntimeError):
                verify_captures(captures.replace(old, new), "Luma", 6)

    def test_xpc(self):
        frames = "".join(f"reims: renderer completed pid=77 scene={scene} signal={2*i+1} readback={576 if i else 0}\n"
                         for i, scene in enumerate((0, 2, 1, 0, 2, 1)))
        guest = self.guest.replace("reims: luma rendered", f"""reims: renderer pid=77 client=76
Successfully spawned luma-service[77] because ipc (mach)
{frames}(user/501/com.hakios.luma-renderer [77]) <Notice>: exited due to exit(0)
reims: luma rendered""")
        commands = []
        for seq in range(1, 7):
            for context in (5, 4):
                if seq == 6 and context == 4:
                    commands.append("reims relay closed slot=4 client=6")
                queue = (context << 40) + 1
                commands.append(f"reims host completed id={queue+seq} seq={seq} status=0 error=0 queue={queue}")
        host = """reims event export name=3 client=6 value=0
reims event import name=3 client=5 value=0
""" + "\n".join(commands) + """
reims event released name=3
gpu-host: client 5: context 4 at unit 3
gpu-host: client 6: context 5 at unit 4
gpu-host: shared texture export name=1 client=6 status=0
gpu-host: shared texture import name=1 client=5 status=0
gpu-host: shared texture release name=1
"""
        verify_luma_xpc(guest, host, "76")
        for old, new in (("client=76", "client=75"), ("77", "76"), ("ipc (mach)", "timer"),
                         ("readback=576", "readback=0"), ("scene=2", "scene=1"), ("signal=7", "signal=5"),
                         ("signal=1", "signal=0"), ("exit(0)", "exit(1)"), ("[77])", "[78])"),
                         ("renderer pid", "renderer pid=77 client=76\nreims: renderer pid")):
            with self.subTest(old=old), self.assertRaises(RuntimeError):
                verify_luma_xpc(guest.replace(old, new), host, "76")
        for old, new in (("client=6", "client=5"), ("import name=3", "import name=2"),
                         ("client=5 status=0", "client=7 status=0"), ("status=0", "status=1"),
                         ("value=0", "value=1"), ("event released", "lost"), ("texture release", "lost"),
                         ("context 5", "context 4"), ("seq=4", "seq=5"),
                         ("closed slot=4", "lost"), ("queue=4398046511105", "queue=5497558138896")):
            with self.subTest(old=old), self.assertRaises(RuntimeError):
                verify_luma_xpc(guest, host.replace(old, new), "76")
        lines = host.splitlines()
        index = lines.index("reims relay closed slot=4 client=6")
        lines[index], lines[index + 1] = lines[index + 1], lines[index]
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
