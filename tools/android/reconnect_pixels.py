import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import select
import subprocess
import sys
import tempfile
import time
from uuid import uuid4


OLD = bytes.fromhex("0000ff" * 8 + "ffff00" * 8)
NEW = bytes.fromhex("00ff00" * 8 + "ff0000" * 8)
RUNNER = "com.hakios.vm.test/com.hakios.vm.LayerReplayTest"


def matches(pixels, reference):
    return len(pixels) == len(reference) and all(
        abs(actual - target) <= 8 for actual, target in zip(pixels, reference)
    )


def measure(samples, events):
    records = re.findall(r"(\d+)\s+(\d+) I HakiOSReplay\s*:\s*(.+)", events)
    swaps = [(index, pid, tid, match) for index, (pid, tid, message) in enumerate(records)
             if (match := re.fullmatch(r"silent_recovery first_on_connection (\d+) (\d+) (\d+)", message))]
    if len(swaps) != 1:
        raise ValueError("Expected one first_on_connection publication")
    index, pid, tid, swap = swaps[0]
    sequence, published, acknowledged = map(int, swap.groups())
    following = [message for owner, thread, message in records[index + 1:] if (owner, thread) == (pid, tid)]
    if len(following) < 2 or following[0] != f"isolated_frame {sequence}":
        raise ValueError("Missing isolated frame for the publication")
    query = re.fullmatch(r"surface_query list (\d+) (\d+)", following[1])
    if not query or not 0 < published <= acknowledged <= int(query[1]) <= int(query[2]):
        raise ValueError("Missing or inconsistent history query boundary")
    deadline = int(query[1])
    previous_end = 0
    saw_reference = False
    last_old_start = published
    for sample in samples:
        start, end = sample["start"], sample["end"]
        if not previous_end <= start <= end:
            raise ValueError("Unordered guest clock samples")
        previous_end = end
        pixels = bytes.fromhex(sample["rgb"])
        if matches(pixels, OLD):
            saw_reference |= end < published
            last_old_start = max(last_old_start, start)
        elif matches(pixels, NEW):
            if not saw_reference:
                raise ValueError("No complete reference capture before publication")
            if not published <= end < deadline:
                raise ValueError("Target capture outside the publication and query interval")
            return dict(sequence=sequence, published_ns=published, acknowledged_ns=acknowledged,
                        query_ns=deadline, lower_ns=last_old_start - published, upper_ns=end - published)
    raise ValueError("Missing target pixels before the history query")


def display_size(adb):
    result = subprocess.check_output([*adb, "shell", "wm", "size"], text=True, timeout=5)
    physical = re.search(r"Physical size: (\d+)x(\d+)", result)
    override = re.search(r"Override size: (\d+)x(\d+)", result)
    if not physical or (override and override.groups() != physical.groups()):
        raise ValueError("Pixel replay requires a display at its native resolution")
    return tuple(map(int, physical.groups()))


def read_pixels(image, size, square):
    width, height = image.format.width, image.format.height
    screen_w, screen_h = size
    left, top, side = square
    if (not width or not height or image.format.rotation.rotation != 0 or
            abs(width * screen_h - height * screen_w) > max(size) or
            len(image.image) != width * height * 3):
        raise ValueError("Unexpected geometry for the unrotated RGB888 capture")
    if left < 0 or top < 0 or side <= 0 or left + side > screen_w or top + side > screen_h:
        raise ValueError("Reference square outside the display")
    if side * width < 4 * screen_w or side * height < 4 * screen_h:
        raise ValueError("Capture too small for sixteen independent pixel samples")
    pixels = bytearray()
    for row in range(4):
        y = (top + (2 * row + 1) * side // 8) * height // screen_h
        for column in range(4):
            x = (left + (2 * column + 1) * side // 8) * width // screen_w
            offset = 3 * (y * width + x)
            pixels.extend(image.image[offset:offset + 3])
    return bytes(pixels)


def clock_ns(clock):
    clock.stdin.write(b"\n")
    clock.stdin.flush()
    if not select.select([clock.stdout], [], [], 3)[0]:
        raise TimeoutError("Guest monotonic clock timed out")
    return int(clock.stdout.readline())


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def capture(adb, stub, request, metadata, remote_clock, output):
    size = display_size(adb)

    def screenshot():
        image = stub.getScreenshot(request, metadata=metadata, timeout=3)
        if image.format.format != request.format:
            raise ValueError("Emulator returned a different pixel format")
        return image

    warm = screenshot()
    resolution = (warm.format.width, warm.format.height)
    log_start = subprocess.check_output([*adb, "shell", "date", "+%s.%N"], text=True, timeout=5).strip()
    args = [*adb, "shell", "am", "instrument", "-w", "-r", "-e", "surfaceLatency", "true",
            "-e", "recoverySampleDelayMs", "110", RUNNER]
    samples = []
    with ExitStack() as stack:
        clock = stack.enter_context(subprocess.Popen([*adb, "shell", "-T", remote_clock],
                                    stdin=subprocess.PIPE, stdout=subprocess.PIPE))
        stack.callback(stop, clock)
        clock_ns(clock)
        result = stack.enter_context((output / "instrumentation.txt").open("w"))
        run = stack.enter_context(subprocess.Popen(args, stdout=result))
        stack.callback(stop, run)
        marker = subprocess.check_output([*adb, "logcat", "-T", log_start, "-m", "1", "-e",
                                          "recovery_reference", "-s", "HakiOSReplay:I"],
                                         text=True, timeout=20)
        reference = re.search(r"recovery_reference (\d+) (\d+) (\d+)", marker)
        if not reference:
            raise ValueError("Missing reference square")
        square = tuple(map(int, reference.groups()))
        deadline = time.monotonic() + 1.5
        while time.monotonic() < deadline:
            start = clock_ns(clock)
            image = screenshot()
            end = clock_ns(clock)
            if (image.format.width, image.format.height) != resolution:
                raise ValueError("Capture resolution changed during replay")
            pixels = read_pixels(image, size, square)
            samples.append(dict(start=start, end=end, rgb=pixels.hex()))
            if matches(pixels, NEW):
                break
            time.sleep(0.001)
        (output / "samples.json").write_text(json.dumps(dict(display=size, capture=resolution, square=square,
                                                            samples=samples)))
        if run.wait(timeout=25):
            raise RuntimeError("Instrumentation command failed")
    events = subprocess.check_output([*adb, "logcat", "-v", "threadtime", "-t", log_start,
                                      "-s", "HakiOSReplay:I"], text=True, timeout=5)
    (output / "android.events").write_text(events)

def read_measurement(directory):
    if "INSTRUMENTATION_CODE: -1" not in (directory / "instrumentation.txt").read_text().splitlines():
        raise ValueError("Replay failed, see instrumentation.txt")
    samples = json.loads((directory / "samples.json").read_text())["samples"]
    return measure(samples, (directory / "android.events").read_text())


def main():
    parser = argparse.ArgumentParser(description="Measure the first visible pixels after GPU notification reconnect.")
    commands = parser.add_subparsers(dest="command", required=True)
    analyze = commands.add_parser("analyze", help="Check saved samples using only Python's standard library")
    analyze.add_argument("directory", type=Path)
    live = commands.add_parser("capture", help="Run LayerReplayTest and observe the unrotated emulator's display",
                               description="Install both debug and androidTest APKs, and grpcio-tools for this Python.")
    live.add_argument("--serial", required=True)
    live.add_argument("--discovery-file", required=True, type=Path,
                      help="SDK discovery INI of the local emulator started with -grpc-use-token")
    live.add_argument("--clock-binary", required=True, type=Path,
                      help="Compile tools/android/monotonic-clock.c with the Android NDK for this AVD")
    live.add_argument("--sdk", type=Path, default=os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT"))
    live.add_argument("--output", required=True, type=Path, help="New evidence directory")
    args = parser.parse_args()
    if args.command == "analyze":
        print(json.dumps(read_measurement(args.directory), indent=2))
        return
    if not args.sdk:
        parser.error("--sdk or ANDROID_HOME is required")
    ini = dict(line.split("=", 1) for line in args.discovery_file.read_text().splitlines() if "=" in line)
    if (args.serial != "emulator-" + ini.get("port.serial", "") or not ini.get("grpc.token") or
            not ini.get("grpc.port", "").isdigit()):
        parser.error("A matching emulator with token-authenticated gRPC is required")
    adb = [str(args.sdk / "platform-tools/adb"), "-s", args.serial]
    remote = "/data/local/tmp/hakios-clock-" + uuid4().hex
    os.environ.setdefault("GRPC_ENABLE_FORK_SUPPORT", "0")
    import grpc
    with tempfile.TemporaryDirectory() as generated, ExitStack() as stack:
        proto = args.sdk / "emulator/lib/emulator_controller.proto"
        subprocess.run([sys.executable, "-m", "grpc_tools.protoc", "-I" + str(proto.parent),
                        "--python_out=" + generated, "--grpc_python_out=" + generated, str(proto)], check=True)
        sys.path.insert(0, generated)
        from emulator_controller_pb2 import ImageFormat
        from emulator_controller_pb2_grpc import EmulatorControllerStub
        args.output.mkdir(parents=True, exist_ok=False)
        stack.callback(subprocess.run, [*adb, "shell", "rm", "-f", remote], timeout=5, check=True)
        subprocess.run([*adb, "push", str(args.clock_binary), remote], check=True, timeout=10)
        subprocess.run([*adb, "shell", "chmod", "700", remote], check=True, timeout=5)
        channel = stack.enter_context(grpc.insecure_channel("127.0.0.1:" + ini["grpc.port"]))
        metadata = (("authorization", "Bearer " + ini["grpc.token"]),)
        request = ImageFormat(format=ImageFormat.RGB888, width=90, height=200)
        capture(adb, EmulatorControllerStub(channel), request, metadata, remote, args.output)
        result = read_measurement(args.output)
        (args.output / "measurement.json").write_text(json.dumps(result, indent=2) + "\n")
        print(f"Sequence {result['sequence']}: {result['lower_ns']/1e6:.2f} to {result['upper_ns']/1e6:.2f} ms")


if __name__ == "__main__":
    main()
