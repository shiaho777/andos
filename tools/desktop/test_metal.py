from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch
from types import SimpleNamespace
import sqlite3
import subprocess
from tempfile import TemporaryDirectory
import unittest

from metal import check_tiles, check_trace
from install import available_mib, expanded_size
from presentation import input_gaps, input_second, preserve_interruption, save_log_ranges, scheduling_trace, trace_config
from presentation import (acceptance, board_draws, board_notifications, card_content, card_motion, collect_frames, compare_fences, copy_report, first_second, gap_query, hint_report, host_guard, measure_intervals,
                          display_progress, late_sources, load_delta, load_snapshot, pipeline_report, presentation_gaps, producer_cadence, producer_streams,
                          read_adb, refresh_delays, report, startup_copy, submission_report, surface_releases, surface_totals, swap_coverage,
                          switch_comparison, switch_control, switch_endpoints, switch_inputs, switch_modes, timestamps, wait_for_host)


class ForecastTraceTest(unittest.TestCase):
    def setUp(self):
        self.trace = """SpringBoard pid=23 hakios_icon_shadow 266x134 matched=35644
SpringBoard hakios_forecast 474x474 surface=11
Weather hakios_forecast 1125x2436 surface=17
gpu-host: cb 31 SpringBoard: seq 1 from 10 ms ran 1 ms: #2/f10pR512x256/-S {hakios_icon_shadow} s0,0+266x134 t0=#47:512x256/f10p:1d
gpu-host: cb 31 SpringBoard: seq 2 from 11 ms ran 1 ms: #3/f80iR474x474/-S {hakios_forecast}:1d
gpu-host: cb 34 Weather: seq 1 from 12 ms ran 2 ms: #4/f80iR1125x2436/-S {hakios_forecast}:1d
gpu-host: cb 32 backboardd: seq 5 from 13 ms ran 3 ms: #6/f80iR1125x2436/CS {fixed_frag_lph_cph}:2d
gpu-host: present writers: surface=4 count=2 wait=device
gpu-host: frame: op=present surface=4 swap_ns=123 state=drawn result=0 ns=10
"""

    def verify(self, trace):
        output = StringIO()
        with redirect_stdout(output):
            check_trace(trace, weather=True)
        return output.getvalue()

    def test_shared_forecast(self):
        result = self.verify(self.trace)
        self.assertIn("Weather 1 forecast draws", result)
        self.assertIn("SpringBoard 1 forecast draws", result)
        self.assertIn("device=1 host=0", result)

    def test_unrelated_draws_and_missing_presentation(self):
        for before, after in (
            ("1125x2436 surface=17", "474x474 surface=17"),
            ("Weather hakios_forecast", "Weather unavailable"),
            ("1125x2436/-S {hakios_forecast}:1d", "1125x2436/-S {hakios_forecast}:0d R1125x2436/-S {other}:1d"),
            ("state=drawn", "state=pending"),
            ("matched=35644", "matched=0"),
        ):
            with self.subTest(change=after), self.assertRaises(SystemExit):
                self.verify(self.trace.replace(before, after))

    def test_late_weather_draw(self):
        lines = self.trace.splitlines()
        lines.append(lines.pop(5))
        with self.assertRaises(SystemExit):
            self.verify("\n".join(lines))

    def test_page_marker_requires_attached_size(self):
        trace = self.trace + """SpringBoard hakios_page_indicator 24x24
Fitness pid=106 welcome root=UINavigationController
gpu-host: cb 31 SpringBoard: seq 3 from 15 ms ran 1 ms: #c/f80pR24x24/-S {hakios_page_indicator}:1d
"""
        result = self.verify(trace)
        self.assertIn("page_indicator=1", result)
        self.assertIn("root=UINavigationController (window only)", result)
        self.assertNotIn("Fitness pid=106 command buffers", result)
        self.assertNotIn("page_indicator=1", self.verify(trace.replace("R24x24", "R20x20")))

    def test_calibrated_legibility(self):
        label = "SpringBoard hakios_legibility 466x124 opacity=77 matched=57784"
        draw = "gpu-host: cb 31 SpringBoard: seq 3 from 15 ms ran 1 ms: #2/f10pR512x256/-S {hakios_legibility} s0,0+466x124:1d"
        trace = self.trace + label + "\n" + draw
        self.assertIn(label, self.verify(trace))
        with self.assertRaises(SystemExit):
            self.verify(trace.replace("matched=57784", "matched=57783"))

    def test_pre_post_wait_is_not_a_copy(self):
        trace = self.trace + """gpu-host: frame: op=present surface=4 swap_ns=124 seq=0 state=backpressure result=0 ns=12
gpu-host: frame: op=present surface=4 swap_ns=124 seq=0 state=backpressure result=0 ns=13
gpu-host: frame: op=present surface=4 swap_ns=124 seq=89 state=drawn result=0 ns=14
gpu-host: frame: op=present surface=4 swap_ns=126 seq=0 state=backpressure result=0 ns=15
gpu-host: copy stall: seq=89 swap=4
"""
        report = self.verify(trace)
        self.assertIn("3 waits on 2 swaps, 1 later posted, 1 not posted in trace, 1 stalls", report)
        self.assertIn("0 pending at deadline", report)
        self.assertIn("2 drawn presents", report)

    def test_independent_fitness_rings(self):
        history = """Fitness pid=106 history=MonthViewController rings=ARUIRingsView
gpu-host: cb 41 Fitness: seq 1 from 15 ms ran 1 ms: #c/f80iR1125x2436/CS {fragment_emptycolor}:231d
"""
        trace = self.trace.replace("gpu-host: cb 32", history + "gpu-host: cb 32")
        with redirect_stdout(StringIO()):
            check_trace(trace, False, verify_fitness=True)
            for bad in (trace.replace("41 Fitness:", "41 FitnessWidget:"),
                        trace.replace("history=MonthViewController", "welcome"),
                        trace.replace("2436/CS {fragment_emptycolor}", "60/CS {fragment_emptycolor}"),
                        trace.replace("231d", "0d"), self.trace + history):
                with self.assertRaises(SystemExit):
                    check_trace(bad, False, verify_fitness=True)

    def test_summary_requires_attached_tiles_sprite_and_later_fence(self):
        summary = """Fitness pid=106 summary=FitnessApp.ActivityTileViewController sections=6 visible=1 rings=ARUIRingsView
gpu-host: cb 41 Fitness: seq 2 from 12 ms ran 0.1 ms: #2/f80iR414x414/CS {fragment_emptycolor}*3 {fragment_sprite_shader} t0=#61:2752x1032/f10p:6d
"""
        fence = "gpu-host: on glass: image=22 ns=50000000\n"
        trace = self.trace.replace("gpu-host: cb 32", summary + "gpu-host: cb 32") + fence
        with redirect_stdout(StringIO()):
            check_trace(trace, False, verify_summary=True)
            check_trace(trace.replace(fence, fence.rstrip() + " sent=20000000 ready_age=12000000 lead=9000000\n"),
                        False, verify_summary=True)
            with self.assertRaisesRegex(SystemExit, "Missing Metal pipeline function"):
                check_trace(trace + "a render pipeline create was not carried out: NoFunction\n",
                            False, verify_summary=True)
            for before, after in (("Fitness:", "FitnessWidget:"), ("414x414", "765x765"),
                                  ("visible=1", "visible=0"), ("fragment_sprite_shader", "?"),
                                  (":6d", ":0d"), (fence, ""), ("ns=50000000", "ns=0")):
                with self.subTest(before=before), self.assertRaises(SystemExit):
                    check_trace(trace.replace(before, after), False, verify_summary=True)
            with self.assertRaises(SystemExit):
                check_trace(self.trace + fence + summary, False, verify_summary=True)
            with self.assertRaises(SystemExit):
                check_trace(trace + "gpu-host: copy wait: seq=300 swap=24 us=75000\n", False, verify_summary=True)

    def test_extended_wait_is_not_a_new_swap(self):
        trace = self.trace.replace("swap_ns=123", "swap_ns=123 seq=42") + """gpu-host: swap queue: swap_ns=123 merged=3
gpu-host: copy wait: seq=42 swap=12 us=66000
gpu-host: on glass: image=17 ns=66000000
gpu-host: on glass: image=18 ns=66000000
"""
        result = self.verify(trace)
        self.assertIn("before dequeue: 3, on-glass timestamps: 1", result)
        self.assertIn("Extended copy waits: 1, longest 66.00 ms, 1 confirmed", result)
        self.assertIn("0 not posted", result)

    def test_panel_intervals_exclude_idle_between_swipes(self):
        sample = timestamps("16666666\n0 0 0\n1 9223372036854775807 0\n1 100 2\n1 100 3\n2 20000100 4")
        self.assertEqual(sample, [100, 20000100])
        self.assertEqual(compare_fences([sample], "gpu-host: on glass: image=7 ns=100\n"),
                         {"presented": 2, "matched": 1})
        result = report([sample, [900000000, 960000000]], 16666666)
        self.assertEqual(result["over_1_5_periods"], 1)
        self.assertEqual(result["longest_gap"], dict(swipe=2, start_ns=900000000, end_ns=960000000))
        self.assertEqual(first_second([[10, 20, 20, 1000000010, 5000000000], [10, 1200000010]]),
                         dict(per_swipe=[2, 0], fps=1.0))
        self.assertEqual((result["fps"], result["p95_ms"], result["over_50ms"]), (25, 60, 1))
        with self.assertRaises(ValueError):
            report([[1, 1]])

    def test_present_gap_splits_only_unique_swaps_and_excludes_boundary_events(self):
        frame = "gpu-host: frame: op=present surface=3 swap_ns=97000000 seq=3 state=drawn result=0 ns=1 swap_id=5"
        glass = ("gpu-host: on glass: image=2 ns=110000000 sent=100000000 ready_age=5000000 lead=4000000 "
                 "stages=0,0,0 queued=99000000 swap_id=5")
        trace = "\n".join([frame, glass, "gpu-host: producer: 41 SpringBoard publish ns=20000000",
                           "gpu-host: producer: 43 backboardd bell ns=96000000"])
        samples = [[110000000, 10000000, 20000000, 20000000], [900000000, 950000000]]
        streams = producer_streams(trace)
        gaps = presentation_gaps(samples, trace, streams)
        self.assertEqual(gaps, [dict(swipe=1, start_ns=20000000, end_ns=110000000, gap_ms=90, offset_ms=10,
                                     events={"SpringBoard/41": 0, "backboardd/43": 1, "swaps": 1},
                                     swap_id=5, swap_ns=97000000, swap_to_glass_ms=13, before_swap_ms=77)])
        for extra in (glass, frame, glass.replace("110000000", "160000000"), glass.replace("swap_id=5", "swap_id=0")):
            self.assertNotIn("before_swap_ms", presentation_gaps(samples, trace + "\n" + extra, streams)[0])
        coverage = swap_coverage(dict(presentation_gaps=gaps + [dict(offset_ms=1000)], presented=3,
                                      stages={"swap_to_glass": {"count": 1}}))
        self.assertEqual(coverage, dict(presented=3, timed=1, gaps=2, identified=1,
                                        first_second_gaps=1, first_second_identified=1))
        timed = trace + "\nsummary at 180.005 trace 100000000\nsummary at 191.000 trace 11100000000"
        self.assertEqual(presentation_gaps(samples, timed, streams)[0]["estimated_wall_ms"], 180015)
        self.assertNotIn("estimated_wall_ms", presentation_gaps(samples, "summary at 180.001 trace 20000000000", {})[0])
        self.assertIsNone(gap_query([], 41, ""))
        with self.assertRaises(ValueError):
            gap_query(gaps + gaps, 41, "")
        sql = gap_query(gaps, 41, "gpu-host: frame thread: pid=43 tid=55 compositor=1\n"
                                  "gpu-host: frame thread: pid=51 tid=52 compositor=0")
        self.assertIn("VALUES (1, 20000000, 110000000, 97000000)", sql)
        self.assertIn("110000000, NULL)", gap_query([dict(gaps[0], swap_ns=0)], 41, ""))
        with self.assertRaises(ValueError):
            gap_query([dict(gaps[0], swap_ns=110000001)], 41, "")
        self.assertIn("t.tid IN (41, 55)", sql)

    def test_swap_wait_excludes_earlier_preemption_and_preserves_unknown(self):
        query = gap_query([dict(start_ns=1, end_ns=100000001, swipe=1)], 41, "")
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.row_factory = sqlite3.Row
        db.execute("""CREATE TABLE gap_states AS
            WITH slices(ts,dur,state) AS (VALUES (0,30,'R+'),(30,15,'Running'),(45,14,'R+'),
                (59,10,'Running'),(69,20,'R'),(89,11,'Running'))
            SELECT 1 swipe, 0 start_ns, 100000000 end_ns, 'SpringBoard' thread, 41 tid, 9 utid,
                26000000 queued_ts, ts*1000000 ts, dur*1000000 dur, state FROM slices""")
        summary = query.rstrip().rstrip(";").rsplit(";", 1)[-1]
        row = db.execute(summary).fetchone()
        self.assertEqual(row["max_ready_ms"], 30)
        self.assertEqual(row["after_swap_covered_ms"], 74)
        self.assertEqual(row["after_swap_runnable_ms"], 38)
        self.assertEqual(row["after_swap_max_preempted_ms"], 14)
        self.assertEqual(row["after_swap_max_runnable_ms"], 20)
        self.assertEqual(row["after_swap_running_ms"], 36)
        db.execute("UPDATE gap_states SET queued_ts=NULL")
        missing = db.execute(summary).fetchone()
        for key in missing.keys():
            if key.startswith("after_swap_"):
                self.assertIsNone(missing[key])

    def test_surface_counters_and_missing_extended_receipt(self):
        rows = ("ikernel: IOSurface totals queued=8 completed=6 bytes=2048 retained=64\n"
                "ikernel: IOSurface totals queued=9 completed=10 bytes=8192 retained=0")
        self.assertEqual(surface_totals(rows), dict(queued=9, completed=10, bytes=8192, retained=0))
        self.assertIsNone(surface_totals("ikernel: IOSurface 1 reclaimed 2048 bytes"))
        result = dict(springboard=dict(start_pid=1, end_pid=1, faults=0), load=dict(limit=None), matched=1,
                      presented=1, copies=dict(drawn=1, extended=2, extended_confirmed=1))
        self.assertEqual(acceptance(result), ["missing_extended_receipt"])
        result["copies"]["extended_confirmed"] = 2
        result["surface_releases"] = surface_releases(
            "IOSurface 7 deferred 512 bytes\nIOSurface 7 reclaimed 1024 bytes\n"
            "IOSurface 8 reclaimed 512 bytes\nIOSurface 9 deferred 256 bytes\nIOSurface 9 reclaimed 256 bytes")
        self.assertEqual(result["surface_releases"], dict(deferred=2, recovered=1, reclaimed_bytes=256,
                                                         outstanding_bytes=512, unresolved=[7]))
        self.assertEqual(acceptance(result), ["missing_surface_release"])

    def test_memory_and_cpu_interval_exclude_counter_resets(self):
        a = ([0] * 8, dict(pswpin=11, pgscan_kswapd=3, pgmajfault=6))
        b = ([1, 1, 0, 6, 0, 0, 0, 0], dict(pswpin=1, pgscan_kswapd=17))
        self.assertEqual(load_delta(a, b), dict(android_busy_pct=25, android_vmstat_delta=dict(pgscan_kswapd=14)))
        self.assertNotIn("android_busy_pct", load_delta(b, a))

    def test_pipeline_pairs_monotonic_stamps_and_actual_fences(self):
        frame = ("gpu-host: frame: op=present surface=3 swap_ns=1000000 seq=3 state=drawn result=0 "
                 "ns=2000000,3000000,4000000,5000000,11000000,12000000,13000000")
        glass = "gpu-host: on glass: image=2 ns=20000000 sent=8000000 ready_age=5000000 lead=4000000"
        trace = "\n".join((frame, frame + " copy_ns=6000000,7000000,9000000",
                           frame + " copy_ns=6000000,10000000,9000000", glass, glass,
                           glass.replace("ns=20000000", "ns=21000000")))
        result = pipeline_report([[20000000]], trace)
        self.assertEqual(result["post_to_wake"]["count"], 3)
        self.assertEqual(result["copy_to_host"], dict(count=1, p50_ms=2, p95_ms=2, p99_ms=2, max_ms=2))
        self.assertEqual(result["host_to_wake"]["max_ms"], 2)
        self.assertEqual(result["send_to_ready"]["p50_ms"], 7)
        self.assertEqual(result["ready_to_glass"]["count"], 1)
        self.assertEqual(compare_fences([[20000000]], trace), dict(presented=1, matched=1))

    def test_rolling_history_requires_overlap(self):
        with patch("presentation.time.sleep"), patch("presentation.time.monotonic", side_effect=[0, 0, 1.3, 1.3]):
            windows = iter(([10, 11, 12], [12, 13, 14]))
            self.assertEqual(collect_frames(lambda: next(windows), 10, 2, 16666666), [11, 12, 13, 14])
        with patch("presentation.time.sleep"), self.assertRaises(SystemExit):
            collect_frames(lambda: [11, 12], 10, 2, 16666666)

    def test_missing_presentations_keep_failures_without_inflating_fps(self):
        frames = [10, 20000010]
        summary = measure_intervals([frames, [], [7, 7]], {16666666}, 4)
        self.assertEqual(summary["insufficient_swipes"], [2, 3])
        self.assertIsNone(summary["fps"])
        self.assertNotIn("first_second", summary)
        self.assertEqual([s["fps"] for s in summary["per_swipe"]], [50, None, None])
        self.assertEqual(measure_intervals([frames], {16666666}, 4)["fps"], 50)

    def test_switch_rejects_both_transitions_touching_a_white_screen(self):
        from PIL import Image
        with TemporaryDirectory() as folder:
            root = Path(folder)
            for name, gray in (("start", 40), ("alternate", 90), ("end-1", 255), ("end-2", 40), ("end-3", 90)):
                Image.new("L", (1080, 2340), gray).save(root / f"{name}.png")
            data = switch_endpoints(root, root / "alternate.png", 3)
            self.assertEqual(data["white_screens"], [1])
            self.assertEqual(data["unverified_switches"], [1, 2])
            self.assertEqual(data["verified_switches"], 1)
            self.assertEqual(data["unknown"], [1, 2])
            self.assertEqual(data["observed_changes"], 1)
            with self.assertRaises(ValueError):
                switch_endpoints(root, root / "end-1.png", 3)

    def test_missed_swipe_does_not_rebase_the_reference_sequence(self):
        from PIL import Image
        with TemporaryDirectory() as folder:
            root = Path(folder)
            for name, gray in (("start", 40), ("alternate", 90), ("end-1", 40), ("end-2", 90), ("end-3", 40)):
                Image.new("L", (1080, 2340), gray).save(root / f"{name}.png")
            result = switch_endpoints(root, root / "alternate.png", 3)
            self.assertEqual(result["unchanged"], [1])
            self.assertEqual(result["observed_changes"], 2)
            self.assertEqual(result["unverified_switches"], [1, 2, 3])

    def test_switch_rejects_uncontrolled_load_restarts_and_incomplete_sync(self):
        load = dict(limit=12, host_1m=[10, 11, 9], workers_survived=True)
        board = dict(start_pid=7, end_pid=7, faults=0)
        result = dict(load=load, springboard=board, copies=dict(drawn=6), presented=5, matched=5)
        self.assertEqual(acceptance(result), [])
        load.update(host_1m=[9, 14, 10], workers_survived=False)
        board.update(end_pid=8)
        result.update(matched=4, endpoints=dict(unverified_switches=[2]))
        result["copies"].update(stalls=2, unresolved=[4])
        self.assertCountEqual(acceptance(result), ["unverified_switches", "workers_exited", "host_overload",
                                                 "springboard_unstable", "incomplete_trace", "unresolved", "stalls"])
        board.update(end_pid=7, faults=1)
        self.assertIn("springboard_unstable", acceptance(result))

    def test_submission_intervals_exclude_lifetime_maxima(self):
        line = ("reims_vgpu::summary: rt: pipelines made 0 in 0.0 ms; submits 4 in 7.0 ms (0 over 100 ms), "
                "the longest since the device was made 960.1 ms; queue-lock waits 2.4 ms, "
                "the longest since the device was made 98.6 ms; commit to scheduled 10 in 400.0 ms, "
                "past 32.8 ms [15:2,17:1], the longest since the device was made 998.0 ms; "
                "event holds 2, past 32.8 ms []; ")
        trace = "\n".join(["window writer hint: queue=5 seq=6 phase=commit",
                           "window writer hint: queue=5 seq=7 phase=present", line,
                           line + "scheduled to GPU 8 in 80.0 ms, behind 9.1 ms, past 32.8 ms [16:1], GPU run 4.0 ms;"])
        data = submission_report(trace)
        self.assertEqual((data["summary_windows"], data["gpu_windows"]), (2, 1))
        self.assertEqual((data["scheduled"], data["past_131ms"], data["slow_percent"]), (20, 2, 30))
        self.assertEqual((data["mean_queue_ms"], data["mean_run_ms"], data["queue_past_32ms"]), (10, .5, 1))
        self.assertEqual((data["hints_at_commit"], data["hints_at_present"]), (1, 1))
        self.assertNotIn("mean_schedule_ms", submission_report(""))

    def test_wake_and_batch_metrics_use_total_counts(self):
        header = ("reims_vgpu::summary: rt: pipelines made 0 in 0.0 ms; submits 4 in 7.0 ms (0 over 100 ms), the longest 1.2 ms; "
                  "queue-lock waits 2.4 ms, the longest 2.0 ms; commit to scheduled 10 in 4.0 ms, past 32.8 ms [], the longest 3.0 ms; "
                  "event holds 0, past 32.8 ms []; ")
        trace = "\n".join([header + "commit wakes 3 in 300000 ns, slow 0, quiet 6, groups 2, members 7, joins 4;",
                           header + "commit wakes 1 in 1100000 ns, slow 1, quiet 5, groups 3, members 3, joins 0;"])
        data = submission_report(trace)
        self.assertEqual((data["commit_wakes"], data["mean_wake_us"], data["wake_over_1ms"]), (4, 350, 1))
        self.assertEqual((data["members"], data["joined"], data["join_percent"]), (10, 4, 40))
        self.assertEqual(data["quiet_commits"], 11)
        self.assertNotIn("mean_wake_us", submission_report(header))
        self.assertNotIn("split_count", data)
        detail = ("room 3 hit 1 in 10000 ns, polls 4 hit 2 in 160000 ns, "
                  "split 3 pre 3000000 post 9000000 ns, wake4 1;")
        empty = "room 0 hit 0 in 0 ns, polls 0 hit 0 in 0 ns, split 0 pre 0 post 0 ns, wake4 0;"
        self.assertNotIn("mean_pre_issue_ms", submission_report(header + empty))
        combined = submission_report("\n".join(header + s for s in (empty, detail, detail)))
        self.assertEqual((combined["room_hits"], combined["probe_ms"], combined["poll_hits"]), (2, .02, 4))
        self.assertEqual((combined["split_count"], combined["wake_over_4ms"]), (6, 2))
        self.assertEqual((combined["mean_pre_issue_ms"], combined["mean_post_issue_ms"]), (1, 3))
        delays = ("returned 4 delay 12000000 busy 8000000 ns, past4 1 heads 2 in 2000000 ns, "
                  "held 2 clocks 0 paired 3;")
        idle = "returned 0 delay 0 busy 0 ns, past4 0 heads 0 in 0 ns, held 0 clocks 1 paired 0;"
        self.assertNotIn("mean_return_to_gpu_ms", submission_report(header + idle))
        sample = submission_report("\n".join(header + s for s in (delays, idle, delays, empty)))
        self.assertEqual((sample["return_count"], sample["return_over_4ms"], sample["pressure_holds"]), (8, 2, 4))
        self.assertEqual((sample["mean_return_to_gpu_ms"], sample["mean_return_covered_ms"],
                          sample["mean_return_uncovered_ms"], sample["mean_head_delay_ms"]), (3, 2, 1, 1))
        self.assertEqual((sample["calibrations"], sample["completion_pairings"]), (1, 6))

    def test_producer_intervals_do_not_bridge_swipes_or_processes(self):
        trace = """gpu-host: producer: 10 SpringBoard publish ns=50000100
gpu-host: producer: 10 SpringBoard bell ns=100
gpu-host: producer: 10 SpringBoard bell ns=50000100
gpu-host: producer: 11 SpringBoard bell ns=200
gpu-host: producer: 10 SpringBoard bell ns=1000000100
gpu-host: producer: 10 SpringBoard bell ns=3000000100
gpu-host: frame: op=present surface=2 swap_ns=3500 seq=8 state=drawn
gpu-host: frame: op=present surface=2 swap_ns=3500 seq=9 state=drawn
"""
        result = producer_cadence([[100], [], [3000000100]], trace)
        self.assertEqual(result["SpringBoard/10"], dict(per_swipe=[2, None, 1], intervals=1,
                         longest_silence_ms=[950, None, 1000], over_25ms=1, p95_ms=50))
        self.assertIsNone(result["SpringBoard/11"]["p95_ms"])
        self.assertEqual(result["swaps"]["per_swipe"], [1, None, 0])

    def test_card_needs_its_own_completed_draw_and_publication(self):
        line = "gpu-host: cb 11 SpringBoard: seq 1 from 4 ms ran 2 ms: #a/f80iR121x121/-S {hakios_card_shadow}:1d"
        published = "SpringBoard hakios_card_shadow 121x121 surface=7"
        result = dict(load=dict(limit=None), require_card=True)
        for bad in (line.replace("11 ", "12 "), line.replace("SpringBoard", "backboardd"),
                    line.replace(":1d", ":0d"), line.replace("121x121", "122x122"), ""):
            result["board_draws"] = board_draws(11, "", bad, published)
            self.assertEqual(acceptance(result), ["missing_card_draw"])
        for invalid in ("", published.replace("=7", "=0"), published.replace("121x121", "121x100")):
            self.assertNotIn("card", board_draws(11, "", line, invalid))
        result["board_draws"] = board_draws(11, line, "", published)
        self.assertEqual(acceptance(result), [])
        self.assertEqual(result["board_draws"]["card"], dict(side=121, surface=7, completed=1, new=0))
        self.assertEqual(board_draws(11, "", line, published)["card"]["new"], 1)

    def test_motion_needs_fresh_updates_and_stable_counters(self):
        draws = dict(captured={"hakios_card_shadow/499x499": 7, "hakios_card_motion/125x125": 5})
        start = "14 5 4 2"
        readings = [start, "14 8 7 3", "14 11 9 6"]
        data = card_motion(readings, draws)
        self.assertEqual(data["published"], 5)
        self.assertTrue(data["verified"])
        self.assertEqual(data["per_swipe"][1], dict(submitted=3, published=2, busy=3))
        for bad in ("", start, "15 9 7 3", "14 7 8 4", "14 7 7 4", "14 8 5 3", "14 8 7 1"):
            data = card_motion([start, bad], draws)
            self.assertEqual(data["insufficient"], [1])
            self.assertEqual(acceptance(dict(load=dict(limit=None), require_motion=True, card_motion=data)),
                             ["missing_card_motion"])
        self.assertFalse(card_motion(readings, dict(previous=draws["captured"]))["verified"])

    def test_content_only_counts_new_snapshot_draws(self):
        start = "15 4 3 1 0 2"
        end = "15 7 5 2 0 4"
        draws = dict(captured={"hakios_card_content/787x1705": 2, "hakios_card_motion/125x125": 7})
        self.assertTrue(card_content([start, end], draws)["verified"])
        for bad in ("", start, "16 7 5 2 0 4", "15 7 5 2 0 1", "15 8 5 2 1 4", "15 7 6 2 0 2"):
            self.assertFalse(card_content([start, bad], draws)["verified"])
        self.assertFalse(card_content([start, end], dict(captured={"hakios_card_motion/125x125": 10}))["verified"])

    def test_content_draw_requires_snapshot_input(self):
        line = ("gpu-host: cb 33 SpringBoard: seq 4 from 1 ms ran 1 ms: "
                "#103/f80iR787x1705/-S {hakios_card_content} t0=#fa:787x1705/f80p:1d")
        draws = board_draws(33, "", line, "")
        self.assertEqual(draws["captured"], {"hakios_card_content/787x1705": 1})
        pair = board_draws(33, "", line + "\n" + line.replace("seq 4", "seq 5").replace("#103/", "#106/"), "")
        self.assertEqual(pair["content_textures"], dict(records=2, commands=2, outputs=2, inputs=1))
        for wrong in ("t0=", "t0=#fa:125x125/f80p", "t0=#fa:787x1705/f10p"):
            self.assertFalse(board_draws(33, "", line.replace("t0=#fa:787x1705/f80p", wrong), "")["captured"])

    def test_snapshot_cancellations_never_count_as_gpu_draws(self):
        start = "22 0 0 0 0 0 0 0 0 0 0"
        end = "22 3 2 1 0 5 2 1 1 2 1"
        draws = dict(captured={"hakios_card_content/787x1705": 3})
        data = card_content([start, end], draws)
        self.assertTrue(data["verified"])
        self.assertEqual(data["totals"]["cancelled"], 2)
        self.assertEqual(data["totals"]["shared_hits"], 1)
        resumed = card_content([start + " 2", end + " 4"], draws)
        self.assertEqual(resumed["totals"]["resumed"], 2)
        self.assertTrue(resumed["verified"])
        self.assertFalse(card_content([start, end], dict(captured={"hakios_card_content/787x1705": 2}))["verified"])
        for bad in ("22 3 2 1 0 5 2 3 1 2 0", "22 3 2 0 0 5 1 1 1 0 0", "22 3 2 1 0 5 1 1 0 0 1",
                    "22 3 2 1 0 5 2 1 1 2 3"):
            self.assertFalse(card_content([start, bad], draws)["verified"])

    def test_display_source_separates_writer_callback_and_show(self):
        frame = ("gpu-host: frame: op=present surface=3 swap_ns=1 seq=13 state=drawn result=0 "
                 "ns=2,3,4,5,13000000,14000000,15000000 copy_ns=1000000,11000000,12000000 "
                 "window_ns=9000000,9000000,10000000,10000000 swap_id=12\n")
        source = "window source: seq=13 push=2000000 writer=6000000 observed=7000000 path=1 flags=1\n"
        measured = pipeline_report([], frame + source + source)
        for k, ms in (("device_to_push", 1), ("push_to_submit", 4), ("writer_to_observed", 1),
                      ("observed_to_show", 2), ("writer_to_show", 3), ("device_to_show", 8)):
            self.assertEqual(measured[k]["p95_ms"], ms)
        self.assertIn("push_to_completion", pipeline_report([], frame + source.replace("path=1", "path=2")))
        for bad in (source.replace("seq=13", "seq=1"), source.replace("6000000", "8000000"),
                    source + source.replace("path=1", "path=2"), source.replace("flags=1", "flags=0")):
            self.assertNotIn("writer_to_show", pipeline_report([], frame + bad))

    def test_window_commit_and_present_timings_require_consistent_order(self):
        frame = ("gpu-host: frame: op=present surface=3 swap_ns=1 seq=13 state=drawn result=0 "
                 "ns=2,3,4,5,13000000,14000000,15000000 copy_ns=1000000,11000000,12000000 "
                 "window_ns=9000000,9000000,10000000,10000000 swap_id=12\n")
        source = ("window source: seq=13 push=2000000 writer=6000000 observed=7000000 path=1 flags=1 "
                  "commit=10500000 call=15000000 returned=17500000\n")
        measured = pipeline_report([], frame + source + source)
        for key, value in (("encode_to_commit", 0.5), ("notice_to_present_call", 4),
                           ("commit_to_present_call", 4.5), ("show_to_present_call", 6), ("present_call", 2.5)):
            self.assertEqual(measured[key]["p95_ms"], value)
        for bad in (source.replace("seq=13", "seq=12"), source.replace("call=150", "call=100"),
                    source + source.replace("call=150", "call=160"), source.replace("returned=175", "returned=135"),
                    source.replace("commit=105", "commit=095"), source + source.replace("push=2", "push=3")):
            self.assertNotIn("present_call", pipeline_report([], frame + bad))

    def test_busy_refresh_count_and_replayed_ticks(self):
        start = "22 0 0 0 0 0 0 0 0 0 0 0 0 0"
        end = "22 3 2 1 0 5 2 1 1 2 1 2 8 3"
        draws = dict(captured={"hakios_card_content/787x1705": 3})
        data = card_content([start, end], draws)
        self.assertTrue(data["verified"])
        self.assertEqual(data["totals"]["busy_refreshes"], 3)
        timed = card_content([start + " 0 0 0", end + " 1 1 0"], draws)
        self.assertTrue(timed["verified"])
        self.assertEqual(timed["totals"]["before_target"], 1)
        for bad in ("1 0 0", "2 0 1", "1 1", "1 1 0 0"):
            self.assertFalse(card_content([start + " 0 0 0", end + " " + bad], draws)["verified"])
        for bad in ("2 8 9", "4 8 3", "2 8"):
            self.assertFalse(card_content([start, end.replace("2 8 3", bad)], draws)["verified"])

    def test_input_second_counts_only_unique_frames_including_idle_time(self):
        samples = [[99, 50_000_100, 50_000_100, 100_000_100, 1_000_000_100], [4_100_000_000]]
        events = dict(verified=True, per_swipe=[dict(start_ns=100), dict(start_ns=3_000_000_000)])
        result = input_second(samples, events, 4)
        self.assertEqual(result["per_swipe"], [2, 0])
        self.assertEqual(result["fps"], 1)
        self.assertEqual(result["max_gap_ms"], [900, 1000])
        self.assertEqual(result["at_least_60"], 0)
        self.assertEqual(input_gaps(samples, events), [dict(swipe=1, start_ns=100, end_ns=50_000_100),
                                                      dict(swipe=2, start_ns=3_000_000_000, end_ns=4_100_000_000)])
        self.assertEqual(input_gaps(samples, dict(events, verified=False)), [])
        self.assertIsNone(input_second(samples, dict(events, verified=False), 4))

    def test_switch_inputs_match_order_and_reject_missing_contacts(self):
        line = ("switch input: start=1000000 end=2000000 arrived=3000000 phase=2 single=1 down=1 "
                "moves=1 drops=0 lift=1 queued=1\n")
        next_line = line.replace("1000000", "4000000").replace("2000000", "5000000").replace("3000000", "6000000")
        samples = [[900000, 2200000], [4555000]]
        result = switch_inputs(line + next_line, samples)
        self.assertTrue(result["verified"])
        self.assertEqual(result["per_swipe"][0]["delivery_ms"], 1.0)
        self.assertEqual(result["per_swipe"][0]["first_present_ms"], 1.2)
        self.assertFalse(switch_inputs(next_line + line, samples)["verified"])
        self.assertFalse(switch_inputs(line, samples)["verified"])
        self.assertFalse(switch_inputs(line, [[]])["verified"])
        for before, after in (("phase=2", "phase=3"), ("moves=1", "moves=0"), ("moves=1", "moves=9"),
                              ("down=1", "down=0"), ("single=1", "single=0"), ("queued=1", "queued=0"),
                              ("drops=0", "drops=1"), ("arrived=3", "arrived=1")):
            self.assertFalse(switch_inputs(line.replace(before, after), samples[:1])["verified"])
        record = dict(load=dict(limit=None), require_input=True)
        self.assertIn("missing_switch_input", acceptance(record))
        record["switch_inputs"] = result
        self.assertEqual(acceptance(record), [])

    def test_ready_source_remaining_stage_at_one_refresh(self):
        trace = ("gpu-host: frame: op=present surface=5 seq=13 state=drawn result=0 ns=1 copy_ns=5,30,33 "
                 "window_ns=10,15,20,25 swap_id=2\n"
                 "window source: seq=13 push=8 writer=9 observed=9 path=1 flags=1\n"
                 "gpu-host: on glass: image=1 ns=100 sent=40 ready_age=50 lead=10 stages=0,1,51 queued=35 swap_id=2\n")
        row = dict(start_ns=1, end_ns=100, offset_ms=0, swap_ns=3, swap_id=2)
        for index, stage in enumerate(("window", "acquire", "encode", "notice", "image", "send", "fence", "glass")):
            phases = {}
            counts = display_progress([row], trace, 50 if index == 7 else 9 + index * 5, phases)
            self.assertEqual(counts["source_ready"], 1)
            self.assertEqual(phases, {stage: 1})
        phases = {}
        display_progress([row], trace.replace("sent=40", "sent=34"), 39, phases)
        self.assertEqual(phases, {"unknown": 1})

    def test_late_source_requires_matching_swap_and_receipt(self):
        trace = ("gpu-host: frame: op=present surface=5 seq=13 state=pending result=0 swap_id=2\n"
                 "gpu-host: copy stall: seq=13 swap=2\n"
                 "gpu-host: late copy: seq=13 swap=2\n"
                 "gpu-host: late timing: seq=13 swap=2 copy_ns=1,9000000,9100000 window_ns=8000000,0,0,0\n"
                 "window source: seq=13 push=1000000 writer=6000000 observed=7000000 path=1 flags=1")
        self.assertEqual(late_sources(trace), [dict(seq=13, swap_id=2, callback="submit",
                                                   push_to_writer_ms=5, writer_to_show_ms=2)])
        self.assertEqual(copy_report(trace)["stalls"], 1)
        for bad in ("swap=3", "swap=0"):
            self.assertFalse(late_sources(trace.replace("swap=2", bad, 2)))
        self.assertFalse(late_sources(trace.replace("swap_id=2", "swap_id=3")))

    def test_display_progress_uses_one_refresh_and_excludes_ambiguous_sources(self):
        trace = ("gpu-host: frame: op=present surface=5 seq=13 state=drawn result=0 ns=1 copy_ns=5,22,23 "
                 "window_ns=20,20,21,21 swap_id=2\n"
                 "window source: seq=13 push=8 writer=15 observed=17 path=1 flags=1\n")
        row = dict(start_ns=1, end_ns=100, offset_ms=0, swap_ns=3, swap_id=2)
        for period, stage in [(1, "before_swap"), (6, "before_push"), (7, "waiting_writer"),
                              (14, "after_writer"), (19, "source_ready")]:
            result = display_progress([row, dict(row, offset_ms=1000)], trace, period)
            self.assertEqual(result[stage], 1)
            self.assertEqual(sum(result.values()), 1)
        self.assertEqual(display_progress([row], trace + trace, 8)["unknown"], 1)

    def test_switch_control_restores_original_mode_on_failure(self):
        with patch("presentation.read_adb", return_value=b"6\n"), patch("presentation.subprocess.run") as run:
            with self.assertRaises(ValueError):
                with switch_control(["adb"], True) as change:
                    change(0)
                    raise ValueError()
            self.assertEqual(run.call_count, 2)
            self.assertIn("echo 6 >", run.call_args[0][0][-1])

    def test_balanced_comparison_rejects_inactive_phase_or_stale_shadow(self):
        with self.assertRaises(ValueError):
            switch_modes(18)
        modes = switch_modes(16)
        self.assertEqual(modes, modes[::-1])
        samples, lines, draws = [], [], []
        for i, mode in enumerate(modes):
            group = []
            for j in range(2):
                n = i * 2 + j + 1
                stamp = n * 100000000
                group.append(stamp)
                lines.append(f"gpu-host: frame: op=present surface=3 swap_ns=1 seq={n} state=drawn result=0 "
                             f"ns=2,3,4,5,9,10,11 copy_ns=6,7,8 window_ns=7,7,7,7 swap_id={n}")
                lines.append(f"gpu-host: on glass: image={n} ns={stamp} sent=15 ready_age=1 lead=1 "
                             f"stages=0,0,1 queued=13 swap_id={n}")
            samples.append(group)
            draws.append(dict(submitted=2*(mode & 1), published=2*(mode & 1)))
        kernel = "\n".join(f"switch phase: mode={mode} frames=32 timeline={mode & 2} adjusted=0 paced=0"
                           for mode in (0, 1, 3, 2, 2, 3, 1, 0))
        def compare(log):
            return switch_comparison(samples, "\n".join(lines), log,
                                     dict(completed=16, published=16, per_swipe=draws),
                                     dict(per_swipe=[dict(host_peak=3)] * 16), 16666666)
        result = compare(kernel)
        self.assertTrue(result["verified"], result["invalid"])
        for group in result["groups"].values():
            self.assertEqual(sum(s % 2 for s in group["swipes"]), 2)
        self.assertIn("phase_2", compare(kernel.replace("timeline=2", "timeline=0"))["invalid"])
        self.assertIn("mode_order", compare(kernel.rsplit("\n", 1)[0])["invalid"])
        draws[2]["published"] = 0
        self.assertIn("shadow_1", compare(kernel)["invalid"])

    def test_refresh_delays_keep_unknown_and_period_boundaries(self):
        frames = [[10, 40, 71, 102, 133, 164]]
        gaps = presentation_gaps(frames, "", {}, 30)
        self.assertEqual(len(gaps), 4)
        for gap, delta in zip(gaps, (0, 20, 21)):
            gap["swap_ns"] = gap["start_ns"] + delta
        extra = [dict(gaps[0], offset_ms=1000), dict(gaps[0], end_ns=70)]
        self.assertEqual(refresh_delays(gaps + extra, 20),
                         dict(already_queued=1, within_period=1, after_period=1, unknown=1))

    def test_require_swaps_checks_presentations_and_long_intervals(self):
        data = dict(load=dict(limit=None), presented=4, over_50ms=1, require_swaps=True)
        for coverage in ({}, dict(timed=3, identified=1), dict(timed=4, identified=0)):
            self.assertEqual(acceptance(dict(data, swap_coverage=coverage)), ["incomplete_swap_timing"])
        self.assertEqual(acceptance(dict(data, swap_coverage=dict(timed=4, identified=1))), [])
        self.assertEqual(acceptance(dict(data, require_swaps=False)), [])

    def test_silent_board_does_not_inherit_compositor_notifications(self):
        previous = producer_streams("gpu-host: producer: 17 SpringBoard publish ns=50")
        current = producer_streams("gpu-host: producer: 18 SpringBoard publish ns=110\n"
                                   "gpu-host: producer: 20 backboardd bell ns=120\n"
                                   "gpu-host: frame: op=present surface=3 swap_ns=140 seq=21 state=drawn")
        self.assertEqual(board_notifications(17, previous, current),
                         dict(pid=17, previous=1, last_prior_ns=50, captured=0, compositor=1, swaps=1))
        self.assertIsNone(board_notifications(18, previous, current)["last_prior_ns"])

    def test_cpu_snapshot_allows_restricted_vmstat(self):
        row = "cpu 1 2 3 4 5 6 7 8 0 0\n"
        self.assertEqual(load_snapshot(row), (list(range(1, 9)), {}))
        self.assertEqual(load_snapshot(row + "pswpin 41\npgmajfault 5\nnr_free_pages 10\npgscan_direct n/a\n")[1],
                         {"pswpin": 41, "pgmajfault": 5})

    def test_retry_offline_reads_without_partial_data(self):
        failure = subprocess.CalledProcessError(1, "adb", output=b"partial", stderr=b"adb: device offline\n")
        with patch("presentation.time.sleep") as sleep, patch("presentation.subprocess.check_output",
                                                             side_effect=[failure, b"complete"]) as run:
            self.assertEqual(read_adb(["adb"], "exec-out", "screencap", "-p"), b"complete")
            self.assertEqual(run.call_count, 2)
            sleep.assert_called_once()

    def test_adb_read_retry_limit(self):
        for error, attempts in ((b"permission denied", 1), (b"error: closed", 3)):
            failure = subprocess.CalledProcessError(1, "adb", stderr=error)
            with patch("presentation.time.sleep"), patch("presentation.subprocess.check_output", side_effect=failure) as run:
                with self.assertRaises(subprocess.CalledProcessError):
                    read_adb(["adb"], "shell", "cat log")
                self.assertEqual(run.call_count, attempts)

    def test_controlled_run_stops_on_low_disk_and_transient_overload(self):
        load = dict(limit=14, host_1m=[10, 15, 10])
        self.assertIsNone(host_guard(load, ".", 0, False))
        self.assertIn("load", host_guard(load, ".", 0, True))
        with patch("presentation.shutil.disk_usage") as disk:
            disk.return_value.free = 2**30
            self.assertIn("disk", host_guard(load, ".", 2, False))
            disk.return_value.free *= 2
            self.assertIsNone(host_guard(load, ".", 2, False))
            self.assertEqual(load["min_free_gib"], 1)

    def test_host_load_must_stay_below_limit_before_stress(self):
        with patch("presentation.os.getloadavg", side_effect=[(12,), (17,), (14,), (13,), (16,)]), \
             patch("presentation.time.sleep") as sleep, redirect_stdout(StringIO()):
            wait_for_host(14, 30)
            self.assertEqual(sleep.call_count, 3)
            with self.assertRaises(SystemExit):
                wait_for_host(14, 0)

    def test_space_preflight(self):
        volume = SimpleNamespace(dir_entries=lambda node: {2: [("a", 3, 4), ("l", 9, 10), ("b", 4, 8)],
                                                          3: [("c", 5, 8)]}[node],
                                 inode=lambda node: SimpleNamespace(size={4: 4096, 5: 4097}[node]))
        self.assertEqual(expanded_size(volume, 2), 12288)
        self.assertEqual(available_mib(b"Filesystem blocks Used Available Use% Mount\n/dm 6144 4096 2048 66% /data\n"), 2)
        with self.assertRaises(RuntimeError):
            available_mib("df: Permission denied")
        with patch("presentation.os.getloadavg", return_value=(4,)), patch("presentation.time.sleep") as sleep, \
             patch("presentation.shutil.disk_usage", side_effect=[SimpleNamespace(free=n * 2**30) for n in (4, 1, 3, 2)]), \
             redirect_stdout(StringIO()):
            wait_for_host(11, 60, ".", 2)
            self.assertEqual(sleep.call_count, 3)

    def test_trace_limit_and_partial_capture(self):
        config = trace_config(600, 64)
        self.assertIn("duration_ms: 600000\n", config)
        self.assertIn("max_file_size_bytes: 67108864\n", config)
        self.assertEqual(config.count("duration_ms:"), 1)
        state = dict(free_limit_gib=0, limit=None)
        with TemporaryDirectory() as folder, patch("presentation.subprocess.check_output", side_effect=["23", "stopped\n18\n"]), \
             patch("presentation.subprocess.run") as run:
            with self.assertRaisesRegex(RuntimeError, "aborted"):
                with scheduling_trace(["adb"], Path(folder), state, 600, 64):
                    raise RuntimeError("aborted")
            self.assertEqual(run.call_count, 1)
            self.assertEqual(run.call_args.args[0][1], "pull")
            self.assertTrue((Path(folder) / "perfetto.json").exists())
        self.assertEqual(acceptance(dict(load=state)), ["incomplete_perfetto"])

    def test_interruption_preserves_original_error_and_skips_low_space_copy(self):
        state = dict(free_limit_gib=2)
        with TemporaryDirectory() as folder, patch("presentation.subprocess.check_output", return_value=b"500"), \
             patch("presentation.shutil.disk_usage", return_value=SimpleNamespace(free=2**31)), \
             patch("presentation.subprocess.run") as run:
            with self.assertRaisesRegex(SystemExit, "overload"):
                with preserve_interruption(["adb"], Path(folder), state, lambda: state.update(saved=True),
                                           {"gpu-host.log": 40}):
                    raise SystemExit("overload")
            self.assertTrue(state["saved"])
            self.assertEqual(state["stopped"], "overload")
            self.assertIn("space", state["recovery_error"])
            run.assert_not_called()

    def test_log_checkpoint_appends_only_complete_ranges(self):
        with TemporaryDirectory() as folder, patch("presentation.subprocess.check_output",
               side_effect=[b"10", b"abc", b"13", b"def", b"18", b"xyz", b"5"]) as read:
            args = (["adb"], Path(folder), dict(free_limit_gib=0), {"gpu-host.log": 7})
            save_log_ranges(*args)
            save_log_ranges(*args)
            self.assertIn("tail -c +11", read.call_args.args[0][-1])
            with self.assertRaisesRegex(ValueError, "Short"):
                save_log_ranges(*args)
            with self.assertRaisesRegex(ValueError, "truncated"):
                save_log_ranges(*args)
            self.assertEqual((Path(folder) / "partial-gpu-host.log").read_bytes(), b"abcdef")

    def test_startup_copy_requires_matching_receipt_and_valid_timing(self):
        frame = ("gpu-host: frame: op=present surface=5 swap_ns=1000000 wait=0:0 seq=43 state=pending result=0 "
                 "ns=1000000,2000000,3000000,4000000,1004000000,1005000000,1005000000 "
                 "copy_ns=0,0,0 window_ns=0,0,0,0 swap_id=1\n")
        late = ("gpu-host: late copy: seq=43 swap=1\n"
                "gpu-host: late timing: seq=43 swap=1 copy_ns=5000000,1111000000,1112000000 "
                "window_ns=6000000,7000000,8000000,9000000\n")
        result = startup_copy(frame + late)
        self.assertEqual((result["state"], result["wait_ms"], result["queued_to_receipt_ms"]), ("late", 1000, 1111))
        self.assertEqual(result["acquire_ms"], 1)
        self.assertEqual(result["encode_ms"], 1)
        self.assertEqual(result["notice_to_receipt_ms"], 1)
        self.assertNotIn("receipt_to_return_ms", result)
        self.assertNotIn("acquire_ms", startup_copy(frame + late.replace("8000000", "")))
        self.assertEqual(startup_copy(frame + late.splitlines()[0]), dict(seq=43, state="late", wait_ms=1000))
        self.assertEqual(startup_copy(frame + late.replace("swap=1", "swap=0"))["state"], "pending")
        self.assertNotIn("acquire_ms", startup_copy(frame + late.replace("8000000", "1000000")))
        self.assertIsNone(startup_copy(frame.replace("swap_id=1", "swap_id=10")))
        self.assertEqual(startup_copy(frame.replace("pending", "drawn"))["state"], "drawn")

    def test_slow_performance_hint_may_finish_after_the_copy_has_returned(self):
        frame = ("gpu-host: frame: op=present surface=5 swap_ns=1000000 wait=0:0 seq=43 state=drawn result=0 "
                 "ns=1000000,2000000,3000000,4000000,9000000,9500000,9600000 "
                 "copy_ns=5000000,7800000,8000000 window_ns=5100000,5200000,5300000,5400000 swap_id=1\n")
        hint = "gpu-host: hint timing: first=1 async=1 tid=17 merged=0 at=9200000 delay=1000000 cost=200000000\n"
        result = startup_copy(frame + hint)
        self.assertEqual(result["receipt_to_return_ms"], 1.5)
        self.assertEqual(result["hint"], dict(asynchronous=True, reporter_tid=17, queue_ms=1., cost_ms=200.))
        self.assertNotIn("hint", startup_copy(frame + hint.replace("9200000", "9800000")))
        self.assertNotIn("hint", startup_copy(frame + hint.replace("first=1", "first=0")))
        other = hint.replace("first=1", "first=0").replace("merged=0", "merged=4").replace("200000000", "500")
        self.assertEqual(hint_report(hint + other), dict(merged=4, over_or_equal_2ms=1, longest_slow_ms=200.))

    def test_copy_after_reset_or_wrong_swap_is_not_a_confirmation(self):
        frame = "gpu-host: frame: op=present surface=4 seq=9 state=pending result=0 swap_id=45\n"
        for swap in (0, 46):
            data = copy_report(f"gpu-host: late copy: seq=9 swap={swap}\n" + frame)
            self.assertEqual(data["unmatched_swaps"], [9])
            self.assertEqual(data["unresolved"], [9])
            self.assertEqual(data["confirmed_late"], 0)
        self.assertEqual(copy_report("gpu-host: late copy: seq=9 swap=45\n" + frame)["confirmed_late"], 1)

    def test_copy_report_separates_retirement_from_receipt(self):
        trace = """gpu-host: frame: op=present surface=3 seq=4 state=pending result=0
gpu-host: frame: op=present surface=3 seq=5 state=pending result=0
gpu-host: frame: op=present surface=3 seq=6 state=pending result=0
gpu-host: retired copy: seq=5 swap=3
gpu-host: copy wait: seq=4 swap=2 us=67000
gpu-host: late copy: seq=4 swap=2
"""
        result = copy_report(trace)
        self.assertEqual(result["unresolved"], [6])
        self.assertEqual((result["confirmed_late"], result["extended_confirmed"], result["retired"]), (1, 1, 1))
        self.assertEqual(copy_report(trace + "gpu-host: late copy: seq=5 swap=3\n")["conflicting"], [5])

    def test_window_stages_require_the_same_ordered_copy(self):
        frame = ("gpu-host: frame: op=present surface=3 swap_ns=1000000 seq=3 state=drawn result=0 "
                 "ns=2000000,3000000,4000000,5000000,25000000,26000000,27000000 "
                 "copy_ns=6000000,21000000,23000000 window_ns=")
        trace = "\n".join(frame + line for line in (
            "7000000,9000000,12000000,16000000", "7000000,0,0,0",
            "7000000,6500000,12000000,16000000", "7000000,9000000,12000000,22000000",
            "0,0,0,0"))
        result = pipeline_report([], trace)
        self.assertEqual(result["device_to_copy"]["count"], 5)
        self.assertEqual(result["device_to_show"]["count"], 4)
        for ms, key in enumerate(("device_to_show", "show_to_window", "window_acquire",
                                  "window_encode", "encode_to_notice"), 1):
            self.assertEqual(result[key]["p95_ms"], ms)
        self.assertEqual(result["window_acquire"]["count"], 1)

    def test_swap_latency_accepts_only_unique_confirmed_frames(self):
        frame = ("gpu-host: frame: op=present surface=3 swap_ns=1000000 seq=3 state=drawn result=0 "
                 "ns=2000000,3000000,4000000,5000000,11000000,12000000,13000000 "
                 "copy_ns=6000000,7000000,9000000 window_ns=0,0,0,0 swap_id=7")
        glass = ("gpu-host: on glass: image=2 ns=20000000 sent=10000000 ready_age=5000000 lead=4000000 "
                 "stages=0,0,5000000 queued=8000000 swap_id=7\n")
        result = pipeline_report([[20000000]], glass + frame)
        extra = frame.replace("id=7", "id=8")
        selected = pipeline_report([[20000000]], glass + frame + "\n" + extra, presented_only=True)
        self.assertEqual(result, selected)
        self.assertEqual(pipeline_report([[20000000]], glass + frame + "\n" + frame, presented_only=True), {})
        self.assertEqual(result["swap_to_image"]["p95_ms"], 7)
        self.assertEqual(result["swap_to_glass"]["p95_ms"], 19)
        for trace in (glass + frame + "\n" + frame, glass.replace("id=7", "id=0") + frame,
                      glass.replace("8000000", "5000000") + frame, glass + frame.replace("drawn", "pending"),
                      glass + glass + frame, glass + glass.replace("id=7", "id=0") + frame,
                      glass + glass.replace("20000000", "21000000") + frame):
            self.assertNotIn("swap_to_glass", pipeline_report([[20000000, 21000000]], trace))
            self.assertNotIn("swap_to_glass", pipeline_report([[20000000]], trace))

    def test_display_feedback_matches_ready_time_and_submission(self):
        glass = "gpu-host: on glass: image=2 ns=20000000 sent=8000000 ready_age=5000000 lead=4000000 stages="
        samples = [[20000000]]
        valid = glass + "2000000,3000000,8000000 queued=7000000"
        result = pipeline_report(samples, valid)
        self.assertEqual(result["image_to_send"]["p99_ms"], 1)
        self.assertEqual(result["image_to_glass"]["p50_ms"], 13)
        self.assertNotIn("image_to_send", pipeline_report(samples, valid.replace("7000000", "9000000")))
        self.assertEqual(compare_fences(samples, valid)["matched"], 1)
        self.assertEqual(result["send_to_submit"]["p50_ms"], 4)
        self.assertEqual(result["commit_wait"]["p50_ms"], 2)
        self.assertEqual(result["acquire_wait"]["p50_ms"], 3)
        self.assertEqual(result["commit_and_acquire"]["p50_ms"], 5)
        self.assertEqual(result["ready_before_latch"]["p50_ms"], 1)
        self.assertNotIn("overlap_send_to_glass", result)
        late = valid.replace("lead=4000000", "lead=7000000") + " swap_id=5 overlap=1"
        result = pipeline_report(samples, late)
        self.assertEqual(result["acquire_after_latch"]["p95_ms"], 2)
        self.assertEqual(result["overlap_send_to_glass"]["p50_ms"], 12)
        self.assertEqual(compare_fences(samples, late)["matched"], 1)
        self.assertNotIn("overlap_send_to_glass", pipeline_report(samples, late[:-1] + "0"))
        deadline = late[:-1] + "0 deadline=1"
        self.assertEqual(pipeline_report(samples, deadline)["deadline_send_to_glass"]["p95_ms"], 12)
        self.assertEqual(compare_fences(samples, deadline)["matched"], 1)
        self.assertNotIn("deadline_send_to_glass", pipeline_report(samples, late + " deadline=1"))
        self.assertNotIn("deadline_send_to_glass", pipeline_report(samples, deadline.replace("3000000", "0")))
        self.assertEqual(pipeline_report(samples, glass + "0,0,5000000")["acquire_wait"]["p50_ms"], 0)
        for invalid in ("0,0,0", "0,3,5000000", "4000001,3000000,8000000"):
            result = pipeline_report(samples, glass + invalid)
            self.assertNotIn("acquire_wait", result)
            self.assertEqual(result["send_to_glass"]["p50_ms"], 12)

    def test_final_receipt_only_resolves_its_pending_copy(self):
        trace = self.trace + """gpu-host: frame: op=present surface=4 swap_ns=126 seq=92 state=pending result=0 ns=15
gpu-host: frame: op=present surface=4 swap_ns=128 seq=94 state=pending result=0 ns=17
"""
        output = StringIO()
        processes = "31 libhakios16.so\n32 libhakios16.so\n34 libhakios16.so\n"
        replies = "gpu-host: late copy: seq=92 swap=4\ngpu-host: late copy: seq=91 swap=3\n"
        with patch("metal.subprocess.check_output", side_effect=[processes, replies]), redirect_stdout(output):
            check_trace(trace, True, adb=["adb"])
        self.assertIn("2 pending at deadline, 1 confirmed later, 1 unconfirmed", output.getvalue())
        self.assertIn("Unconfirmed sequences: 94", output.getvalue())

    def test_final_receipt_with_reset_swap_stays_unconfirmed(self):
        trace = self.trace + "gpu-host: frame: op=present surface=4 seq=92 state=pending result=0 swap_id=4\n"
        processes = "31 libhakios16.so\n32 libhakios16.so\n34 libhakios16.so\n"
        with patch("metal.subprocess.check_output", side_effect=[processes, "gpu-host: late copy: seq=92 swap=0\n"]):
            output = StringIO()
            with redirect_stdout(output):
                check_trace(trace, True, adb=["adb"])
            self.assertIn("Unconfirmed sequences: 92", output.getvalue())

    def test_stopwatch_marker_and_switcher(self):
        trace = self.trace + """SpringBoard switcher shadowPath 375x812 radius=39.0
MobileTimer hakios_stopwatch 32x1030
gpu-host: cb 91 MobileTimer: seq 1 from 14 ms ran 0.1 ms: #d/f80pR32x1030/-S {hakios_stopwatch}:1d
"""
        report = self.verify(trace)
        self.assertIn("stopwatch=1", report)
        self.assertIn("shadowPath 375x812", report)
        self.assertNotIn("stopwatch=1", self.verify(trace.replace("R32x1030", "R24x24")))

    def test_copy_confirmation_matches_sequence(self):
        trace = self.trace + """gpu-host: frame: op=present surface=4 swap_ns=124 seq=99 state=pending result=0 ns=11
gpu-host: late copy: seq=99 swap=3
gpu-host: late copy: seq=99 swap=3
gpu-host: frame: op=present surface=4 swap_ns=125 seq=101 state=pending result=0 ns=12
gpu-host: late copy: seq=102 swap=5
"""
        self.assertIn("2 pending at deadline, 1 confirmed later, 1 unconfirmed", self.verify(trace))

    def test_writer_handoff_and_retried_swap(self):
        trace = self.trace + """gpu-host: present writers: surface=4 wait=handoff
gpu-host: frame: op=present surface=4 swap_ns=124 state=producer result=1 ns=11
gpu-host: frame: op=present surface=4 swap_ns=124 seq=90 state=pending result=0 ns=12
gpu-host: late copy: seq=90 swap=2
"""
        result = self.verify(trace)
        self.assertIn("handoff=1", result)
        self.assertIn("1 swaps, 1 subsequently drawn", result)
        self.assertIn("1 swaps, 0 subsequently drawn", self.verify(trace.replace("late copy", "retired copy")))
        self.assertIn("1 swaps, 0 subsequently drawn", self.verify(trace.replace("seq=90 swap", "seq=91 swap")))

    def test_retired_copy_is_not_drawn(self):
        trace = self.trace + """gpu-host: retired copy: seq=90 swap=2
gpu-host: frame: op=present surface=4 swap_ns=124 seq=90 state=pending result=0 ns=11
gpu-host: frame: op=present surface=4 swap_ns=125 seq=91 state=retired result=0 ns=12
gpu-host: frame: op=present surface=4 swap_ns=126 seq=92 state=pending result=0 ns=13
gpu-host: refused copy: seq=92 swap=4
"""
        result = self.verify(trace)
        self.assertIn("0 confirmed later, 0 unconfirmed", result)
        self.assertIn("Retired without copy: 2 (1 after deadline), refused: 1", result)
        self.assertIn("1 drawn presents", result)
        with self.assertRaises(SystemExit):
            self.verify(trace + "gpu-host: late copy: seq=90 swap=2\n")

    def test_interactive_requires_composed_native_draw(self):
        native = "gpu-host: cb 35 Maps: seq 3 from 2 ms ran 1 ms: #7/f80iR800x900/-S {map}:4d\n"
        trace = self.trace.replace("gpu-host: cb 32", native + "gpu-host: cb 32")
        with redirect_stdout(StringIO()):
            check_trace(trace, False, interactive=True)
            for bad in (trace.replace(":4d", ":0d"), trace.replace("Maps:", "WeatherWidget:"),
                        trace.replace(" {map}", ""), self.trace + native,
                        trace.replace("{map}", "{?}"),
                        trace.replace("{map}", "{Clear::clear_fragment}*3 {ImageCopy::imageCopy_fragment}"),
                        trace + "gpu-host: frame: op=present state=pending result=0 ns=15\n",
                        trace + "gpu-host: frame: op=present seq=89 state=refused result=1 ns=15\n",
                        trace + "gpu-host: frame: op=present seq=89 state=pending result=0 ns=15\n"):
                with self.assertRaises(SystemExit):
                    check_trace(bad, False, interactive=True)

    def test_multiple_passes_with_clear_and_native_shader(self):
        native = ("gpu-host: cb 35 Maps: seq 4 from 12 ms ran 1 ms: #c6/f81PR1125x2436/-r+ds "
                  "{Clear::clear_fragment}*1 {Grid::grid_fragment}*1 {Clear::clear_fragment}:3d\n")
        trace = self.trace.replace("gpu-host: cb 32", native + "gpu-host: cb 32")
        self.assertIn("shaders=Grid::grid_fragment", self.verify(trace))

    def test_native_requires_published_marker_tiles_and_bound_rings(self):
        app = """MobileCal hakios_calendar 105x105
Maps MKTileOverlay loaded=48 z=15
gpu-host: cb 41 FitnessWidget: seq 1 from 10 ms ran 1 ms: #1/f80pR386x386/CS {fragment_emptycolor}:3d
gpu-host: cb 41 FitnessWidget: seq 2 from 11 ms ran 1 ms: #2/f80pR386x386/CS {fragment_fillcolor}*3 {fragment_capshadow}:9d
gpu-host: cb 42 MobileCal: seq 1 from 12 ms ran 1 ms: #d/f80pR105x105/-S {hakios_calendar}:1d
gpu-host: cb 43 Maps: seq 2 from 13 ms ran 1 ms: #e/f81PR1125x2436/-r+ds {Grid::grid_fragment}*1 {Textured::texture_sRGB_blend_fragment} t0=#ab:512x512/f70p:2d
"""
        trace = self.trace.replace("gpu-host: cb 32", app + "gpu-host: cb 32")
        with redirect_stdout(StringIO()):
            check_trace(trace, False, verify_native=True)
            check_trace(trace.replace("z=15", "z=17 hits=18 parents=11 missing=4"), False, verify_native=True)
            for change in ("105x105/-S", "hakios_calendar", "fragment_emptycolor", "fragment_fillcolor",
                           "fragment_capshadow", "t0=#ab", "texture_sRGB_blend_fragment", "loaded=48"):
                with self.subTest(missing=change), self.assertRaises(SystemExit):
                    check_trace(trace.replace(change, "?"), False, verify_native=True)
            with self.assertRaises(SystemExit):
                check_trace(trace + "a draw with no pipeline state set\n", False, verify_native=True)
            with self.assertRaises(SystemExit):
                check_trace(self.trace + app, False, verify_native=True)


class StreetTileTest(unittest.TestCase):
    def test_tms_center_and_metadata(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "streets.mbtiles"
            db = sqlite3.connect(path)
            self.addCleanup(db.close)
            db.executescript("""
                CREATE TABLE metadata(name TEXT, value TEXT);
                INSERT INTO metadata VALUES ('center','-122.416,37.778,2'), ('name','SF'), ('format','png');
                CREATE TABLE tiles(zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
                INSERT INTO tiles VALUES (2,0,2,X'89504e470d0a1a0a01');
            """)
            check_tiles(path)
            for sql in ("UPDATE tiles SET tile_row=1", "UPDATE metadata SET value='pbf' WHERE name='format'",
                        "UPDATE metadata SET value='0,86,2' WHERE name='center'", "DELETE FROM tiles"):
                with self.subTest(sql=sql):
                    db.execute(sql)
                    db.commit()
                    with self.assertRaises(ValueError):
                        check_tiles(path)
                    if sql.startswith("UPDATE tiles"):
                        db.execute("UPDATE tiles SET tile_row=2")
                    db.execute("UPDATE metadata SET value='png' WHERE name='format'")
                    db.execute("UPDATE metadata SET value='-122.416,37.778,2' WHERE name='center'")
                    db.commit()
