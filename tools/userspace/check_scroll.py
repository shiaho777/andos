from io import BytesIO
import re
import subprocess
import time
from xml.etree import ElementTree

from PIL import Image, ImageChops


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=15)


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def swatch_bounds():
    data = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    root = ElementTree.fromstring(data.split(b"</hierarchy>")[0] + b"</hierarchy>")
    views = [node for node in root.iter("node") if node.get("package") == "com.hakios.vm"
             and node.get("content-desc") == "Swatch 应用窗口"]
    check(len(views) == 1, "Open a fresh Swatch window in HakiOS first")
    bounds = tuple(map(int, re.findall(r"-?\d+", views[0].get("bounds"))))
    x, y, right, bottom = bounds
    check(abs((right - x) / (bottom - y) - 360 / 580) < .005, "Expected a 360x580 Swatch viewport")
    return bounds


def main():
    bounds = swatch_bounds()
    left, top, right, bottom = bounds
    width, height = right - left, bottom - top

    def point(x, y):
        return str(left + round(width * x / 360)), str(top + round(height * y / 580))

    def frame():
        image = Image.open(BytesIO(adb("exec-out", "screencap", "-p"))).convert("RGB")
        return image.crop(bounds).resize((360, 580))

    def focus():
        state = adb("shell", "dumpsys", "window", "windows")
        if b"mCurrentFocus=" not in state:
            state = adb("shell", "dumpsys", "window")
        check(re.search(rb"mCurrentFocus=[^\n]*com\.hakios\.vm/", state), "HakiOS lost focus")

    def swipe(start, end, capture=False):
        focus()
        command = ["adb", "shell", "input", "swipe", *point(*start), *point(*end), "1200" if capture else "350"]
        with subprocess.Popen(command) as process:
            if capture:
                time.sleep(.45)
                middle = frame()
                check(process.poll() is None, "Could not capture an intermediate frame")
            check(process.wait(timeout=5) == 0, "Swipe failed")
        time.sleep(.3)
        return (middle, frame()) if capture else frame()

    def tap(x, y):
        focus()
        adb("shell", "input", "tap", *point(x, y))
        time.sleep(.3)
        return frame()

    def color(image, x, y, rgb):
        actual = image.getpixel((x, y))
        check(max(abs(a - b) for a, b in zip(actual, bytes.fromhex(rgb))) <= 4,
              f"Expected #{rgb} at {(x, y)}, got {actual}")

    def same(a, b, box=(4, 4, 356, 576)):
        return ImageChops.difference(a.crop(box), b.crop(box)).getbbox() is None

    start = frame()
    color(start, 324, 58, "e1dfd9")
    color(start, 58, 138, "e45f45")
    color(start, 51, 263, "e45f45")
    horizontal = swipe((300, 138), (48, 138))
    color(horizontal, 58, 138, "a1c379")
    check(same(start, horizontal, (8, 190, 352, 572)), "Horizontal swipe moved the list")
    vertical = swipe((136, 170), (136, 18))
    color(vertical, 51, 187, "ffac55")
    middle, end = swipe((180, 510), (180, 60), capture=True)
    check(not same(vertical, middle) and not same(middle, end), "List did not move during drag")
    color(end, 51, 525, "34455a")
    check(same(end, swipe((180, 450), (180, 130))), "Scrolled past the bottom inset")
    check(all(same(start, image, (8, 8, 352, 89)) for image in (horizontal, vertical, middle, end)),
          "Drag changed the fixed header or selected a button")
    color(tap(145, 525), 324, 58, "34455a")
    swipe((160, 120), (160, 550))
    restored = swipe((160, 120), (160, 550))
    check(same(horizontal, restored, (8, 94, 352, 574)), "Top edge or nested position changed")
    color(tap(142, 138), 324, 58, "379880")
    print("Swatch passed horizontal and vertical drags, intermediate frame, limits and post-scroll taps")


if __name__ == "__main__":
    main()
