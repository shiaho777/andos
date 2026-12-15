import argparse
import json
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path

from bench_metrics import cadence, cold_start, composition, gesture_frames, latency, presentation, require, resources


PACKAGE = "com.hakios.vm"
RUNNER = PACKAGE + ".test/com.hakios.vm.LayerReplayTest"
GESTURES = {
    "home": (.78, .56, .22, .56),
    "settings": (.52, .72, .52, .32),
    "switcher": (.72, .48, .28, .48),
    "touch": (.76, .51, .24, .51),
    "soak": (.78, .56, .22, .56)
}


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n")


def load(path):
    return json.loads(path.read_text())


class Device:
    def __init__(self, serial):
        self.adb = ["adb", "-s", serial]

    def shell(self, command, timeout=12):
        return subprocess.check_output(self.adb + ["shell", command], text=True, timeout=timeout).strip()

    def metadata(self):
        size = self.shell("wm size")
        dimensions = re.findall(r"(\d+)x(\d+)", size)
        require(dimensions, f"Could not read display dimensions: {size}")
        package = self.shell(f"dumpsys package {PACKAGE} | grep -m1 versionCode")
        apk = self.shell(f"pm path {PACKAGE}").splitlines()[0].partition("package:")[2]
        require(apk.endswith("/base.apk"), "HakiOS APK is not installed")
        digest = self.shell(f"sha256sum {shlex.quote(apk)}").split()[0]
        require(re.fullmatch("[0-9a-f]{64}", digest), "Invalid APK digest")
        return {"model": self.shell("getprop ro.product.model"), "build": self.shell("getprop ro.build.fingerprint"),
                "resolution": list(map(int, dimensions[-1])), "apk": package, "apk_sha256": digest,
                "emulator": self.shell("getprop ro.kernel.qemu") == "1"}

    def sample(self, start):
        raw = self.shell("""dumpsys battery
dumpsys thermalservice | grep 'Thermal Status:'
for field in scaling_cur_freq scaling_max_freq; do
    echo "$field $(cat /sys/devices/system/cpu/cpufreq/policy*/$field 2>/dev/null | sort -nr | head -1)"
done
for proc in com.hakios.vm libhakios_qemu.so; do
    for pid in $(pidof "$proc"); do
        echo "$proc $(dumpsys meminfo "$pid" | grep -m1 'TOTAL PSS:')"
    done
done""")

        def value(pattern):
            found = re.search(pattern, raw, re.M)
            return int(found[1]) if found else None

        temp = value(r"^\s*temperature: (-?\d+)")
        result = {"elapsed_s": round(time.monotonic() - start, 3),
                  "battery_c": temp / 10 if temp is not None else None,
                  "charge_uah": value(r"Charge counter: (\d+)"), "voltage_mv": value(r"^\s*voltage: (\d+)"),
                  "discharging": value(r"^\s*status: (\d+)") == 3, "thermal_status": value(r"Thermal Status: (\d+)"),
                  "app_pss_kib": value(r"com\.hakios\.vm\s+TOTAL PSS:\s+(\d+)"),
                  "qemu_pss_kib": value(r"libhakios_qemu\.so\s+TOTAL PSS:\s+(\d+)")}
        for field, key in [("cur", "max_cpu_khz"), ("max", "max_cpu_limit_khz")]:
            freq = value(rf"^scaling_{field}_freq +(\d+)")
            result[key] = freq if freq and freq >= 1000 else None
        return result

    def instrument(self, options):
        flags = " ".join(f"-e {key} {shlex.quote(str(val))}" for key, val in options.items())
        return self.shell(f"am instrument -w -r -e collectSamples true {flags} {RUNNER}", timeout=240)

    def idle(self):
        require(not self.shell(f"pidof {PACKAGE} || true"),
                "HakiOS is running. Save and close the session before starting an isolated benchmark.")

    def layer(self):
        focus = self.shell("dumpsys window | grep -m1 mCurrentFocus || true")
        require(f" {PACKAGE}/" in focus, "HakiOS is not in the foreground")
        layers = self.shell("dumpsys SurfaceFlinger --list")
        direct = set(re.findall(r"HakiOS GPU#\d+", layers))
        egl = set(re.findall(r"SurfaceView\[[^\n]*?com\.hakios\.vm/[^\n]*?\](?:\(BLAST\))?#\d+", layers))
        candidates = direct or egl
        require(len(candidates) == 1, "Expected one active HakiOS GPU or SurfaceView layer")
        return candidates.pop()


def replay(device, destination, cycle):
    device.idle()
    commands = {"composition": {"benchmark": "true"},
                "mixed": {"presentation": "true", "surfaceLatency": "true"},
                "dense": {"presentation": "dense-cpu", "surfaceLatency": "true"}}
    if cycle:
        commands["composition"]["refreshCycle"] = ",".join(map(str, cycle))
    for name, args in commands.items():
        print(f"Running {name}", file=sys.stderr, flush=True)
        result = device.instrument(args)
        (destination / f"{name}.txt").write_text(result)
        if name == "composition":
            composition(result, cycle)
        else:
            presentation(result)


def swipe(viewport, scenario, index):
    x, y, right, bottom = viewport
    ax, ay, bx, by = GESTURES[scenario]
    if index % 2:
        ax, ay, bx, by = bx, by, ax, ay
    return [round(x + ax * (right - x)), round(y + ay * (bottom - y)),
            round(x + bx * (right - x)), round(y + by * (bottom - y)), 450]


def live(device, destination, config, start, samples):
    scenario = config["scenario"]
    view = config["viewport"]
    width, height = config["device"]["resolution"]
    require(view and 0 <= view[0] < view[2] <= width and 0 <= view[1] < view[3] <= height
            and min(view[2] - view[0], view[3] - view[1]) >= 100,
            "Provide --viewport LEFT TOP RIGHT BOTTOM inside the display")
    layer = device.layer()
    boots = device.shell(f"run-as {PACKAGE} grep -c systemShellDidFinishLaunching: cache/qemu/guest.log || true")
    pid = device.shell("pidof libhakios_qemu.so || true")
    require(boots.isdigit() and int(boots) > 0 and pid.isdigit(), "No running debug guest found")
    query = f"dumpsys SurfaceFlinger --latency {shlex.quote(layer)}"
    since = device.shell("date +%s.%N")
    if scenario == "guest-launch":
        icon = config["icon"]
        require(icon and view[0] <= icon[0] < view[2] and view[1] <= icon[1] < view[3],
                "Provide --icon X Y on the Home Screen inside the guest viewport")
        device.shell(f"input tap {icon[0]} {icon[1]}")
        time.sleep(5)
    else:
        collect_gestures(device, destination, config, start, samples, layer, pid, query)
    require(device.layer() == layer, "Output layer changed during measurement")
    if scenario in ("touch", "guest-launch"):
        log = device.shell(f"logcat -d -T {shlex.quote(since)} -v brief -s HakiOSLatency:I")
        (destination / "android.log").write_text(log)
        guest = device.shell(f"run-as {PACKAGE} grep 'tl: ' cache/qemu/guest.log || true", timeout=60)
        (destination / "xnu.log").write_text(guest)


def collect_gestures(device, destination, config, start, samples, layer, pid, query):
    scenario = config["scenario"]
    begin = time.monotonic()
    count = 0
    with (destination / "gestures.jsonl").open("w") as stream:
        while (time.monotonic() - begin < config["seconds"] if scenario == "soak" else count < config["gestures"]):
            require(device.layer() == layer and device.shell("pidof libhakios_qemu.so || true") == pid,
                    "Output layer or guest changed during measurement")
            before = device.shell(query)
            args = swipe(config["viewport"], scenario, count)
            device.shell("input swipe " + " ".join(map(str, args)))
            time.sleep(.1)
            after = device.shell(query)
            stream.write(json.dumps(dict(before=before, after=after, swipe=args)) + "\n")
            stream.flush()
            gesture_frames(before, after)
            count += 1
            if time.monotonic() - start - samples[-1]["elapsed_s"] >= 15:
                samples.append(device.sample(start))
                save(destination / "resources.json", samples)
            time.sleep(.35)
    (destination / "capture-seconds.txt").write_text(str(time.monotonic() - begin))


def guest_launch(directory):
    host = latency["read_records"](directory / "android.log", "lat: ", latency["HOST_FIELDS"], reset="session")
    guest = latency["read_records"](directory / "xnu.log", "tl: ", latency["GUEST_FIELDS"])
    lifts = [(ticket, event, queued) for ticket, action, event, _, queued in host.get("touch", []) if action == 1]
    require(len(lifts) == 1, "Expected one icon tap in the latency capture")
    ticket, event, queued = lifts[0]
    received = dict(guest.get("apk_input", [])).get(ticket)
    require(ticket and received is not None, "Guest did not receive the icon tap")
    submissions = dict(guest.get("apk_frame", []))
    displayed = dict((number, shown) for number, _, shown in host.get("present", []))
    frames = [(seq, start, displayed.get(number, 0)) for number, seq, start, _ in host.get("frame", [])]
    frames.extend((seq, start, shown) for seq, start, _, shown in host.get("direct_present", []))
    candidates = [shown for seq, start, shown in frames if submissions.get(seq, -1) >= received
                  and event <= queued <= start <= shown < event + 5_000_000_000]
    require(candidates, "No matched guest presentation after tap. Enable host and guest latency logging.")
    return round((min(candidates) - event) / 1e6, 3)


def live_report(destination, config):
    periods, windows = set(), []
    with (destination / "gestures.jsonl").open() as stream:
        for index, line in enumerate(stream):
            item = json.loads(line)
            require(item["swipe"] == swipe(config["viewport"], config["scenario"], index), "Unexpected swipe")
            period, times = gesture_frames(item["before"], item["after"])
            require(not windows or windows[-1][-1] < times[0], "Repeated or out-of-order gesture")
            periods.add(period)
            windows.append(times)
    require(len(periods) == 1, "Missing or changing display period")
    if config["scenario"] != "soak":
        require(len(windows) == config["gestures"], "Incomplete gesture sequence")
    period = periods.pop()
    result = cadence(windows, period)
    result["gestures"] = len(windows)
    if config["scenario"] == "soak":
        require(float((destination / "capture-seconds.txt").read_text()) >= config["seconds"], "Incomplete endurance run")
        portion = max(1, len(windows) // 10)
        result["first_decile"] = cadence(windows[:portion], period)
        result["last_decile"] = cadence(windows[-portion:], period)
    if config["scenario"] == "touch":
        timing = latency["analyze"](destination / "android.log", destination / "xnu.log", result["refresh_hz"])
        summary = timing["summary"]
        require(summary["coverage"]["touches_with_candidate_present"] > 0,
                "No matched touch frames. Enable Android and XNU latency logging and run on Home.")
        result["touch"] = summary
    return result


def report(directory):
    config = load(directory / "config.json")
    scenario = config["scenario"]
    result = {"config": config, "resources": resources(load(directory / "resources.json"))}
    if scenario == "replay":
        result.update(composition((directory / "composition.txt").read_text(), config["cycle"]))
        for name in ("mixed", "dense"):
            result[name] = presentation((directory / f"{name}.txt").read_text())
        require(result["mixed"]["refresh_hz"] == result["dense"]["refresh_hz"], "Replay refresh rates differ")
    elif scenario == "cold":
        result.update(cold_start((directory / "launch.txt").read_text()))
    elif scenario == "guest-launch":
        result["icon_release_to_first_candidate_ms"] = guest_launch(directory)
    else:
        result["live"] = live_report(directory, config)
    return result


def compare(base, current):
    def conditions(run):
        config = run["config"]
        device = {k: v for k, v in config["device"].items() if k not in ("apk", "apk_sha256")}
        return dict(config, device=device)

    require(conditions(base) == conditions(current) and base.get("renderer") == current.get("renderer"),
            "Device, scenario or renderer differs from baseline")
    rows = {}

    def add(label, old, new):
        rows[label] = {"before": old, "after": new, "delta": round(new - old, 3),
                       "delta_pct": round((new - old) * 100 / old, 2) if old else None}

    for name in ("mixed", "dense", "live"):
        if name in current:
            a, b = base[name], current[name]
            require(a["refresh_hz"] == b["refresh_hz"], "Cannot compare different refresh rates")
            for key in ("presented_fps", "estimated_missed_pct"):
                add(f"{name}.{key}", a[key], b[key])
            for key in ("p50_ms", "p95_ms", "p99_ms"):
                add(f"{name}.interval.{key}", a["interval"][key], b["interval"][key])
                if "touch" in b:
                    measure = "event_to_candidate_present"
                    add(f"touch.{key}", a["touch"]["metrics"][measure][key], b["touch"]["metrics"][measure][key])
    for name, timing in current.get("composition", {}).items():
        key = "through_gl_finish"
        add(f"{name}.finish_p95_ms", base["composition"][name][key]["p95_ms"], timing[key]["p95_ms"])
    for key in ("android_initial_display_ms", "icon_release_to_first_candidate_ms"):
        if key in current:
            add(key, base[key], current[key])
    for key in ("battery_c", "thermal_status", "app_pss_kib", "qemu_pss_kib", "max_cpu_limit_khz"):
        a, b = base["resources"].get(key), current["resources"].get(key)
        if a and b:
            add(f"{key}.max", a["max"], b["max"])
    for i, transition in enumerate(current.get("refresh_cycle", [])):
        add(f"refresh.{i}.{transition['hz']}hz_ms", base["refresh_cycle"][i]["request_to_shared_ms"],
            transition["request_to_shared_ms"])
    return rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", choices=["replay", "cold", "guest-launch", "analyze", *GESTURES])
    parser.add_argument("directory", type=Path)
    parser.add_argument("--serial")
    parser.add_argument("--viewport", type=int, nargs=4)
    parser.add_argument("--icon", type=int, nargs=2)
    parser.add_argument("--gestures", type=int, default=10)
    parser.add_argument("--seconds", type=int, default=1800)
    parser.add_argument("--refresh-cycle", type=int, nargs="+", default=[])
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    folder = args.directory
    if args.scenario != "analyze":
        require(args.serial, "--serial is required for device capture")
        require(args.seconds > 0 and args.gestures > 0, "Duration and gesture count must be positive")
        require(not args.refresh_cycle or args.scenario == "replay" and all(1 <= n <= 240 for n in args.refresh_cycle),
                "--refresh-cycle is for replay at 1–240 Hz")
        device = Device(args.serial)
        config = dict(scenario=args.scenario, device=device.metadata(), cycle=args.refresh_cycle,
                      viewport=args.viewport, gestures=args.gestures, seconds=args.seconds)
        if args.scenario == "guest-launch":
            config["icon"] = args.icon
        folder.mkdir(parents=True)
        save(folder / "config.json", config)
        start = time.monotonic()
        samples = [device.sample(start)]
        if args.scenario == "replay":
            replay(device, folder, args.refresh_cycle)
        elif args.scenario == "cold":
            device.idle()
            (folder / "launch.txt").write_text(device.shell(f"am start -W -n {PACKAGE}/.MainActivity", 60))
        else:
            live(device, folder, config, start, samples)
        samples.append(device.sample(start))
        save(folder / "resources.json", samples)
    result = report(folder)
    save(folder / "report.json", result)
    if args.baseline:
        save(folder / "comparison.json", compare(load(args.baseline / "report.json"), result))
    print(folder / "report.json")
    for name in ("mixed", "dense", "live"):
        if name in result:
            row = result[name]
            print(f"{name}: {row['presented_fps']} FPS, p95 {row['interval']['p95_ms']} ms, "
                  f"p99 {row['interval']['p99_ms']} ms, missed {row['estimated_missed_pct']}%")
    if "android_initial_display_ms" in result:
        print(f"Android cold launch: {result['android_initial_display_ms']} ms")
    if "icon_release_to_first_candidate_ms" in result:
        print(f"Icon release to first candidate: {result['icon_release_to_first_candidate_ms']} ms")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, IndexError, subprocess.SubprocessError) as error:
        sys.exit(f"Benchmark failed: {error}")
