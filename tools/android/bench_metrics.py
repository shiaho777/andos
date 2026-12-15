import math
import re
import runpy
from pathlib import Path


latency = runpy.run_path(str(Path(__file__).resolve().parents[1] / "apk-latency.py"))
distribution = latency["distribution"]
WORKLOADS = set("""move static full-gpu full-cpu sparse-cpu static-cpu dense-cpu covered-cpu
covered-bands-cpu covered-strip-cpu window-sparse window-dense move-pattern move-vertical
move-diagonal move-glyph move-glyph-vertical move-detailed""".split())
PENDING = (1 << 63) - 1


def require(condition, message):
    if not condition:
        raise ValueError(message)


def milliseconds(samples):
    return distribution([v / 1e6 for v in samples], "ms")


def measurements(text):
    require(text.strip().endswith("INSTRUMENTATION_CODE: -1") and
            "INSTRUMENTATION_STATUS_CODE: 0" in text and "INSTRUMENTATION_FAILED" not in text,
            "Instrumentation failed or interrupted. See raw instrumentation output.")
    result = {}
    for line in text.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: measurement="):
            name, _, data = line.partition("=")[2].partition(" ")
            result.setdefault(name, []).append(data)
    require(result, "No measurements. Install the matching benchmark test APK.")
    return result


def composition(text, cycle):
    records = measurements(text)
    require(len(records.get("renderer", [])) == 1, "Missing or duplicate renderer")
    timings = {}
    for row in records.get("composition", []):
        name, *pairs = row.split()
        require(name not in timings and name in WORKLOADS, f"Unexpected workload {name}")
        samples = [tuple(map(int, pair.split(","))) for pair in pairs]
        require(len(samples) == 80 and all(0 < submit <= finish for submit, finish in samples),
                f"Missing or invalid timing in {name}")
        timings[name] = {"submit": milliseconds(s[0] for s in samples),
                         "through_gl_finish": milliseconds(s[1] for s in samples)}
    require(set(timings) == WORKLOADS, f"Missing workloads: {sorted(WORKLOADS - timings.keys())}")
    transitions = []
    for row in records.get("refresh", []):
        target, display, shared, delay = map(int, row.split())
        require(target == display == shared and delay > 0, "Refresh request was not applied")
        transitions.append({"hz": target, "request_to_shared_ms": round(delay / 1e6, 3)})
    require([r["hz"] for r in transitions] == cycle, "Incomplete refresh sequence")
    return {"renderer": records["renderer"][0], "composition": timings, "refresh_cycle": transitions}


def frame_times(rows):
    first = {}
    for desired, shown, ready in rows:
        if not (0 < desired <= shown < PENDING and 0 < ready <= shown):
            continue
        first[ready] = min(first.get(ready, shown), shown)
    return sorted(set(first.values()))


def cadence(windows, period):
    require(1_000_000 <= period <= 100_000_000, "Invalid display period")
    gaps = []
    for times in windows:
        require(len(times) >= 2, "Insufficient distinct presented frames")
        gaps.extend(b - a for a, b in zip(times, times[1:]))
    require(gaps and min(gaps) > 0, "Non-monotonic presentation timestamps")
    slots = sum(max(1, math.floor(d / period + .5)) for d in gaps)
    return {"refresh_hz": round(1e9 / period, 3), "intervals": len(gaps),
            "presented_fps": round(len(gaps) * 1e9 / sum(gaps), 3),
            "interval": milliseconds(gaps), "estimated_missed_slots": slots - len(gaps),
            "estimated_missed_pct": round(100 * (slots - len(gaps)) / slots, 3)}


def presentation(text):
    records = measurements(text)
    require(all(len(records.get(k, [])) == 1 for k in ("period", "surface_period")), "Missing display period")
    period = int(records["surface_period"][0])
    require(abs(period - int(records["period"][0])) <= period * .005, "Display period changed")
    sources = [tuple(map(int, row.split())) for row in records.get("publish", [])]
    require([s[0] for s in sources] == list(range(8001, 8093)), "Incomplete presentation sequence")
    require(all(0 < start <= ack for _, start, ack in sources) and
            all(a[2] <= b[1] for a, b in zip(sources, sources[1:])), "Invalid acknowledgement timestamps")
    frames = [tuple(map(int, row.split())) for row in records.get("present", [])]
    require(any(0 < d < sources[12][1] for d, _, _ in frames),
            "Surface history does not cover the beginning of the measurement")
    measured = sources[12:]
    selected = [(d, s, r) for d, s, r in frames if measured[0][1] <= d <= measured[-1][2] + 3 * period]
    require(any(d >= measured[-1][1] and 0 < r <= s < PENDING for d, s, r in selected),
            "Missing final presentation")
    times = frame_times(selected)
    return dict(cadence([times], period), published=len(measured), unique_presentations=len(times),
                publish_to_ack=milliseconds(ack - start for _, start, ack in measured))


def snapshot(text):
    lines = text.strip().splitlines()
    require(lines and lines[0].strip().isdigit(), "Missing SurfaceFlinger period")
    period = int(lines[0])
    rows = [tuple(map(int, line.split())) for line in lines[1:] if line.strip()]
    require(all(len(row) == 3 for row in rows), "Malformed SurfaceFlinger row")
    return period, rows


def gesture_frames(before, after):
    period, old = snapshot(before)
    new_period, new = snapshot(after)
    require(0 < period == new_period, "Display period changed during input")
    previous = frame_times(old)
    require(previous and not set(previous).isdisjoint(frame_times(new)),
            "Surface history missing or overwritten during input")
    seen = {r for _, s, r in old if 0 < r <= s < PENDING}
    fresh = frame_times((d, s, r) for d, s, r in new if r not in seen and s > previous[-1])
    require(len(fresh) >= 2, "No measurable gesture on the selected layer")
    return period, fresh


def cold_start(text):
    require("Status: ok" in text and "LaunchState: COLD" in text, "A cold Android launch was not observed")
    value = re.search(r"^TotalTime:\s*(\d+)", text, re.M)
    require(value and int(value[1]) > 0, "Missing first display timing")
    return {"android_initial_display_ms": int(value[1])}


def resources(samples):
    require(len(samples) >= 2, "Missing resource samples")
    result = {}
    for key in ("battery_c", "thermal_status", "app_pss_kib", "qemu_pss_kib", "max_cpu_khz", "max_cpu_limit_khz"):
        values = [row[key] for row in samples if row.get(key) is not None]
        result[key] = ({"samples": len(values), "first": values[0], "last": values[-1],
                        "min": min(values), "max": max(values)} if values else None)
    duration = samples[-1]["elapsed_s"] - samples[0]["elapsed_s"]
    require(duration > 0, "Invalid resource sample duration")
    result["duration_s"] = round(duration, 3)
    result["battery_discharge_estimate_mw"] = None
    if duration >= 60 and all(s.get("discharging") and s.get("charge_uah") is not None and
                              s.get("voltage_mv", 0) > 0 for s in samples):
        delta = samples[0]["charge_uah"] - samples[-1]["charge_uah"]
        if delta > 0:
            voltage = sum(s["voltage_mv"] for s in samples) / len(samples)
            result["battery_discharge_estimate_mw"] = round(delta * voltage * .0036 / duration, 2)
    return result
