import argparse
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
    parser = argparse.ArgumentParser()
    parser.add_argument("--restored", action="store_true", help="Verify the previous selection after relaunch")
    args = parser.parse_args()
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

    def drag(start, end, capture=False, bounce=False):
        focus()
        adb("shell", "input", "motionevent", "DOWN", *point(*start))
        try:
            if capture:
                halfway = tuple((a + b) / 2 for a, b in zip(start, end))
                adb("shell", "input", "motionevent", "MOVE", *point(*halfway))
                time.sleep(.15)
                middle = frame()
            adb("shell", "input", "motionevent", "MOVE", *point(*end))
            time.sleep(.2)
            if bounce:
                stretched = frame()
        finally:
            adb("shell", "input", "motionevent", "UP", *point(*end))
        if bounce:
            time.sleep(.1)
            returning = frame()
        time.sleep(.85)
        settled = frame()
        if bounce:
            return stretched, returning, settled
        return (middle, settled) if capture else settled

    def flick(start, end):
        focus()
        adb("shell", "input", "swipe", *point(*start), *point(*end), "200")
        released = frame()
        time.sleep(.25)
        return released, frame()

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

    def center(image, horizontal=False):
        samples = range(360) if horizontal else range(94, 580)
        reference = (161, 195, 121) if horizontal else (236, 204, 84)
        pixels = []
        for i in samples:
            actual = image.getpixel((i, 138) if horizontal else (51, i))
            if max(abs(a - b) for a, b in zip(actual, reference)) <= 4:
                pixels.append(i)
        check(len(pixels) >= 12, "Reference chip is missing")
        return (pixels[0] + pixels[-1]) / 2

    start = frame()
    color(start, 58, 138, "e45f45")
    color(start, 51, 263, "e45f45")
    if args.restored:
        color(start, 324, 58, "379880")
        print("Swatch passed restored selection with initial scroll positions")
        return
    color(start, 324, 58, "e1dfd9")
    stretched, returning, at_top = drag((145, 260), (145, 420), bounce=True)
    pull = center(stretched) - center(start)
    check(20 < pull < 160, "Top edge did not resist dragging")
    check(center(start) < center(returning) < center(stretched), "Top spring was not visible after release")
    check(same(at_top, start), "List did not settle at the top")
    released, moving = flick((155, 430), (155, 350))
    distance = center(released) - center(moving)
    check(distance > 15 and center(start) - center(moving) > 100, "List stopped at finger release")
    stopped = tap(150, 330)
    time.sleep(.55)
    check(same(stopped, frame()), "Touch did not stop the list")
    check(same(start, stopped, (8, 8, 352, 89)), "Stopping the list selected a button")
    check(same(start, drag((160, 120), (160, 560))), "List did not return after interruption")
    print(f"Vertical travel after release {distance:g} pt, top stretch {pull:g} pt")
    horizontal = drag((300, 138), (48, 138))
    color(horizontal, 58, 138, "a1c379")
    check(same(start, horizontal, (8, 190, 352, 572)), "Horizontal swipe moved the list")
    vertical = drag((136, 170), (136, 18))
    color(vertical, 51, 187, "ffac55")
    middle, end = drag((180, 510), (180, 60), capture=True)
    check(not same(vertical, middle) and not same(middle, end), "List did not move during drag")
    color(end, 51, 525, "34455a")
    stretched, returning, at_bottom = drag((180, 450), (180, 230), bounce=True)
    check(not same(end, stretched) and not same(end, returning) and not same(stretched, returning),
          "Bottom spring was not visible")
    check(same(end, at_bottom), "List did not settle at the bottom inset")
    check(all(same(start, image, (8, 8, 352, 89)) for image in (horizontal, vertical, middle, end)),
          "Drag changed the fixed header or selected a button")
    color(tap(145, 525), 324, 58, "34455a")
    drag((160, 120), (160, 550))
    restored = drag((160, 120), (160, 550))
    check(same(horizontal, restored, (8, 94, 352, 574)), "Top edge or nested position changed")
    color(tap(142, 138), 324, 58, "379880")
    drag((44, 138), (330, 138))
    released, moving = flick((250, 138), (190, 138))
    distance = center(released, True) - center(moving, True)
    check(distance > 12, "Color strip stopped at finger release")
    time.sleep(2.6)
    settled = frame()
    time.sleep(.35)
    check(same(settled, frame()), "Strip did not finish decelerating")
    check(same(restored, settled, (8, 190, 352, 572)), "Horizontal fling moved the outer list")
    color(settled, 324, 58, "379880")
    print(f"Horizontal travel after release {distance:g} pt")
    print("Swatch passed drag, deceleration, interruption, elastic edges and post-scroll taps")


if __name__ == "__main__":
    main()
