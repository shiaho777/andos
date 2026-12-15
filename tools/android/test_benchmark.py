import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

from bench_metrics import (WORKLOADS, cadence, cold_start, composition, frame_times,
                           gesture_frames, presentation, resources)
from benchmark import compare, guest_launch, live, live_report, swipe


def instrument(lines):
    return "".join("INSTRUMENTATION_STATUS: measurement=" + line + "\n" for line in lines) + (
        "INSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_CODE: -1")


def frames():
    lines = ["period 10000000", "surface_period 10000000"]
    for i in range(1, 93):
        t = i * 10000000
        lines.append(f"publish {8000+i} {t} {t+1000}")
        lines.append(f"present {t+1500} {t+3000} {t+2000}")
    return lines


def sample(times, period=10000000):
    return str(period) + "\n" + "".join(f"{t-2000} {t} {t-1000}\n" for t in times)


class BenchmarkTests(unittest.TestCase):
    def test_first_present_only_and_invalid_fences(self):
        self.assertEqual(frame_times([(1, 11, 9), (1, 10, 9), (3, 10, 8), (5, 18, 15),
                                      (0, 0, 0), (7, 20, 21), (8, 2**63 - 1, 16)]), [10, 18])

    def test_missed_slots_exclude_idle_gaps(self):
        out = cadence([[0, 10000000, 30000000], [500000000, 510000000]], 10000000)
        self.assertEqual(out["presented_fps"], 75)
        self.assertEqual(out["estimated_missed_pct"], 25)
        self.assertEqual(out["interval"]["p95_ms"], 20)
        self.assertEqual(out["interval"]["p50_ms"], 10)

    def test_reject_period_changes_lost_windows_and_empty_samples(self):
        a = sample([10000, 20000])
        self.assertEqual(gesture_frames(a, sample([20000, 30000, 40000]))[1], [30000, 40000])
        for b in [sample([20000, 30000, 40000], 15000000), sample([30000, 40000]), a, "bad"]:
            with self.subTest(b=b), self.assertRaises(ValueError):
                gesture_frames(a, b)

    def test_presentation_warmup_and_missing_frames(self):
        rows = frames()
        out = presentation(instrument(rows))
        self.assertEqual((out["unique_presentations"], out["presented_fps"]), (80, 100))
        self.assertEqual(out["publish_to_ack"]["samples"], 80)
        dropped = presentation(instrument(rows[:61] + rows[62:]))
        self.assertEqual(dropped["estimated_missed_slots"], 1)
        for bad in [rows[:-1], rows[1:], rows + [rows[4]], ["period 5000000"] + rows[1:],
                    [s for s in rows if not s.startswith("present ") or int(s.split()[1]) > 130000000]]:
            with self.assertRaises(ValueError):
                presentation(instrument(bad))

    def test_composition_requires_all_workloads_and_valid_refresh(self):
        data = ["renderer Test", "refresh 90 90 90 10500000"] + [
            f"composition {name}" + " 500,100000" * 80 for name in sorted(WORKLOADS)]
        output = composition(instrument(data), [90])
        self.assertEqual(len(output["composition"]), 18)
        self.assertEqual(output["refresh_cycle"][0]["request_to_shared_ms"], 10.5)
        for bad in [data[:-1], data + [data[-1]], [data[0], "refresh 90 60 90 1"] + data[2:],
                    data[:-1] + [data[-1].replace("500,100000", "200000,100000")]]:
            with self.assertRaises(ValueError):
                composition(instrument(bad), [90])
        with self.assertRaises(ValueError):
            composition(instrument(data).replace("CODE: -1", "CODE: 0"), [90])

    def test_power_estimate_only_when_discharging(self):
        a = dict(elapsed_s=0, charge_uah=500000, voltage_mv=4000, discharging=True)
        b = dict(a, elapsed_s=360, charge_uah=400000)
        self.assertEqual(resources([a, b])["battery_discharge_estimate_mw"], 4000)
        self.assertIsNone(resources([a, dict(b, discharging=False)])["battery_discharge_estimate_mw"])
        self.assertIsNone(resources([a, dict(b, elapsed_s=10)])["battery_discharge_estimate_mw"])
        self.assertIsNone(resources([a, b])["qemu_pss_kib"])

    def test_cold_and_comparable_builds(self):
        launch = "Status: ok\nLaunchState: COLD\nTotalTime: 120\n"
        data = dict(cold_start(launch), config={"device": {"apk": "a"}}, resources={})
        new = dict(data, android_initial_display_ms=90, config={"device": {"apk": "b"}})
        self.assertEqual(compare(data, new)["android_initial_display_ms"]["delta_pct"], -25)
        with self.assertRaises(ValueError):
            compare(data, dict(new, config={"device": {"resolution": [100, 100]}}))
        with self.assertRaises(ValueError):
            cold_start(launch.replace("COLD", "WARM"))

    def test_no_swipe_when_guest_has_not_booted(self):
        device = Mock()
        device.shell.side_effect = ["0", "123"]
        config = dict(scenario="home", viewport=[0, 100, 500, 1000], device={"resolution": [500, 1000]})
        with self.assertRaisesRegex(ValueError, "debug guest"):
            live(device, None, config, 0, [])
        self.assertFalse(any("input swipe" in args[0][0] for args in device.shell.call_args_list))

    def test_live_reanalysis_is_scoped_to_one_gesture_at_a_time(self):
        view = [0, 0, 500, 900]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "capture-seconds.txt").write_text("1800.12")
            for scenario in ("home", "switcher", "settings", "soak"):
                config = dict(scenario=scenario, viewport=view, gestures=2, seconds=1800)
                rows = []
                for index in range(2):
                    t = 10000000 + 500000000 * index
                    rows.append(json.dumps(dict(before=sample([t]), after=sample([t, t+10000000, t+20000000]),
                                                swipe=swipe(view, scenario, index))))
                (root / "gestures.jsonl").write_text("\n".join(rows))
                self.assertEqual(live_report(root, config)["presented_fps"], 100)
            (root / "capture-seconds.txt").write_text("12")
            with self.assertRaisesRegex(ValueError, "Incomplete endurance"):
                live_report(root, config)

    def test_guest_launch_rejects_old_and_unmatched_frames(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "android.log").write_text(
                "lat: touch 7 1 10000000 11000000 12000000\n"
                "lat: direct_present 1 13000000 14000000 15000000\n"
                "lat: frame 11 2 19000000 20000000\nlat: present 11 21000000 22000000\n"
                "lat: direct_present 3 23000000 24000000 25000000\n")
            data = "tl: apk_input 7 4000\ntl: apk_frame 1 3000\n"
            guest = root / "xnu.log"
            guest.write_text(data)
            with self.assertRaisesRegex(ValueError, "No matched"):
                guest_launch(root)
            guest.write_text(data + "tl: apk_frame 2 4100\ntl: apk_frame 3 4200\n")
            self.assertEqual(guest_launch(root), 12)
