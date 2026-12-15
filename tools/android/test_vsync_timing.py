import unittest

from vsync_timing import analyze


class VSyncTimingTests(unittest.TestCase):
    clocks = [(2_000_000, 1000, 2_002_000)]
    requests = [dict(from_hz=120, hz=60, requested_ns=2_000_000, acknowledged_ns=2_002_000)]
    first = b"vsync-probe sample 0 1 20 1010000 1010000 1012000 1012100 1013000 0 0 900000!"
    second = b"vsync-probe sample 1 1 16 1010000 1010000 1012000 1012100 1013000 1 0 900000!"
    done = b"vsync-probe done 0 1!"

    def test_split_after_clock_alignment_and_exclude_gap(self):
        report = analyze(b"\r\r\n".join([self.first, self.second, self.done]), self.clocks, self.requests)
        sample = report["samples"][0]
        self.assertEqual(sample["request_to_receive_ns"], 14000)
        self.assertEqual(sum(sample[key] for key in ("request_to_deadline_ns", "timer_late_ns",
                                                      "driver_to_send_ns", "send_to_receive_ns")), 14000)
        self.assertEqual(report["by_transition"]["120_to_60"]["usable_count"], 1)
        self.assertEqual(report["client_total_drops"], [0, 1])

    def test_reject_incomplete_or_duplicate_samples(self):
        for other in (b"", self.first, self.second[:-1]):
            with self.subTest(other=other), self.assertRaises(ValueError):
                analyze(self.first + other + self.done, self.clocks, self.requests)

    def test_reject_unrelated_clock_samples(self):
        with self.assertRaisesRegex(ValueError, "clock calibration"):
            analyze(self.first + self.second + self.done, [(0, 5_000_000, 1000)], self.requests)
