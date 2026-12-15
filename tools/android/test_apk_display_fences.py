from pathlib import Path
import runpy
import tempfile
import unittest


analyzer = runpy.run_path(str(Path(__file__).resolve().parents[1] / "apk-latency.py"))
logcat = """I/HakiOSReplay(7): surface_layer HakiOS GPU#9
I/HakiOSReplay(7): surface_query latency 1011000000 1013000000
I/HakiOSReplay(7): first_presented 1 1000000000 1001000000 1002000000 1003000000 1012000000
"""


def display_trace():
    acquire = "driver=gpu timeline=app context=1 seqno=1"
    present = "driver=hwc timeline=display context=2 seqno=5"
    sf, binder = "surfaceflinger-2 (2)", "binder:3_1-8 (3)"
    events = [
        (2000, "GLThread-12 (7)", "dma_fence_init: " + acquire),
        (2900, sf, "tracing_mark_write: B|2|commit 15"),
        (3000, sf, "dma_fence_signaled: " + acquire),
        (3100, sf, "tracing_mark_write: I|2|latchBuffer HakiOS GPU#9 - 1"),
        (3200, sf, "tracing_mark_write: E|2"),
        (3300, sf, "tracing_mark_write: B|2|composite 15"),
        (3400, sf, "tracing_mark_write: B|2|HwcPresentDisplay 0"),
        (3500, sf, "binder_transaction: transaction=12 dest_node=1 dest_proc=3 dest_thread=0 reply=0"),
        (3600, binder, "binder_transaction_received: transaction=12"),
        (3700, binder, "tracing_mark_write: B|3|present"),
        (3800, binder, "dma_fence_init: " + present),
        (3900, binder, "tracing_mark_write: E|3"),
        (4000, binder, "binder_transaction: transaction=13 dest_node=0 dest_proc=2 dest_thread=2 reply=1"),
        (4100, sf, "tracing_mark_write: E|2"),
        (4200, sf, "tracing_mark_write: E|2"),
        (12000, sf, "dma_fence_signaled: " + present),
    ]
    return "".join(f"{task} [000] ..... 1.{us:06d}: {data}\n" for us, task, data in events)


class DisplayFencesTest(unittest.TestCase):
    def analyze(self, data, log=logcat):
        with tempfile.TemporaryDirectory() as folder:
            events = Path(folder) / "android.log"
            trace = Path(folder) / "system.atrace"
            events.write_text(log)
            trace.write_text(data)
            report = analyzer["analyze_first_frames"]([events])
            analyzer["correlate_dma_fences"](report, events, trace)
            analyzer["correlate_display_fences"](report, events, trace)
            return report["frames"][0]

    def test_submission_and_query(self):
        frame = self.analyze(display_trace())
        self.assertEqual(frame["display_fence"]["hwc_return_ns"], 1004100000)
        self.assertEqual(frame["display_fence"]["binder_transaction"], 12)
        self.assertEqual(frame["display_fence"]["present_delta_ns"], 0)
        self.assertEqual(frame["present_during_query"]["command"], "latency")

    def test_incomplete_or_ambiguous_trace(self):
        data = display_trace()
        fence = next(line for line in data.splitlines(True) if "dma_fence_init: driver=hwc" in line)
        for old, new in [
            ("GLThread-12 (7)", "GLThread-12 (4)"), ("composite 15", "composite 16"),
            ("HakiOS GPU#9", "HakiOS GPU#8"), ("dest_proc=3", "dest_proc=4"),
            ("received: transaction=12", "received: transaction=14"), ("dest_thread=2 reply", "dest_thread=5 reply"),
            ("1.012000:", "1.012030:"), (fence, fence + fence.replace("seqno=5", "seqno=6")),
            ("1.003900: tracing_mark_write: E|3", "1.003900: tracing_mark_write: I|3|other"),
        ]:
            with self.subTest(change=old):
                self.assertNotIn("display_fence", self.analyze(data.replace(old, new)))

    def test_query_provenance(self):
        for log in [logcat.replace("(7): surface_query", "(8): surface_query"),
                    logcat.replace("1013000000", "1011500000"),
                    logcat + "I/HakiOSReplay(7): surface_query list 1011000000 1013000000\n"]:
            with self.subTest(log=log):
                self.assertNotIn("present_during_query", self.analyze(display_trace(), log))


if __name__ == "__main__":
    unittest.main()
