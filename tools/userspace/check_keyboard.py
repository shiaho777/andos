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


def state(expected, keyboard):
    data = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    root = ElementTree.fromstring(data.split(b"</hierarchy>")[0] + b"</hierarchy>")
    nodes = [node for node in root.iter("node") if node.get("package") == "com.hakios.vm"]
    images = [node for node in nodes if node.get("content-desc") == "Postcard 应用窗口"]
    fields = [node.get("text") for node in nodes if node.get("class") == "android.widget.EditText"]
    check(len(images) == 1, "Open a fresh Postcard window first")
    check(fields == ([] if expected is None else [expected]), "Unexpected Android editor value or visibility")
    shown = b"mInputShown=true" in adb("shell", "dumpsys", "input_method")
    check(shown == keyboard, "Unexpected keyboard visibility")
    left, top, right, bottom = map(int, re.findall(r"-?\d+", images[0].get("bounds")))
    scale = min((right - left) / 360, (bottom - top) / 580)
    x = (left + right) / 2 - scale * 180
    y = (top + bottom) / 2 - scale * 290
    return x, y, scale


def tap(view, x, y):
    left, top, scale = view
    adb("shell", "input", "tap", str(round(left + x * scale)), str(round(top + y * scale)))
    time.sleep(.7)


def screenshot(view):
    left, top, scale = view
    box = (round(left), round(top), round(left + 360 * scale), round(top + 580 * scale))
    return Image.open(BytesIO(adb("exec-out", "screencap", "-p"))).convert("RGB").crop(box).resize((360, 580))


def color(image, x, y, hex_value):
    actual = image.getpixel((x, y))
    check(max(abs(a - b) for a, b in zip(actual, bytes.fromhex(hex_value))) <= 4, "Unexpected UIKit state")


def key(code):
    adb("shell", "input", "keyevent", "KEYCODE_" + code)
    time.sleep(.3)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--restored", action="store_true", help="Check the saved postcard after a relaunch")
    args = parser.parse_args()
    initial = state(None, False)
    original = screenshot(initial)
    color(original, 295, 188, "ffffff")
    if args.restored:
        color(original, 270, 50, "87d5b1")
        tap(initial, 142, 189)
        place = state("杭Wet", True)
        tap(place, 130, 300)
        state("Lake day", True)
        key("ENTER")
        state(None, False)
        print("Postcard passed restored status, Unicode place and note")
        return
    color(original, 270, 50, "e4e7df")
    tap(initial, 142, 189)
    place = state("杭州", True)
    color(screenshot(place), 295, 188, "d0eee0")
    key("DEL")
    state("杭", True)
    adb("shell", "input", "text", "West")
    key("DPAD_LEFT")
    key("DEL")
    place = state("杭Wet", True)
    tap(place, 130, 300)
    note = state("", True)
    color(screenshot(note), 295, 300, "d0eee0")
    key("ENTER")
    state("", True)
    adb("shell", "input", "text", "Lake%sday")
    key("POUND")
    note = state("Lake day", True)
    tap(note, 141, 189)
    place = state("杭Wet", True)
    tap(place, 133, 300)
    state("Lake day", True)
    key("BACK")
    hidden = state("Lake day", False)
    tap(hidden, 140, 300)
    state("Lake day", True)
    key("ENTER")
    closed = state(None, False)
    check(closed == initial, "Viewport did not return to its original size")
    result = screenshot(closed)
    color(result, 295, 300, "ffffff")
    box = (24, 382, 326, 442)
    check(ImageChops.difference(original.crop(box), result.crop(box)).getbbox(), "Preview did not update")
    tap(closed, 173, 502)
    color(screenshot(closed), 270, 50, "87d5b1")
    print("Postcard passed keyboard visibility, Unicode, deletion, field switch, validation, preview and save")


if __name__ == "__main__":
    main()
