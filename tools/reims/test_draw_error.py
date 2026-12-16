import unittest

from probe import verify_draw_error, verify_draws


class DrawErrorTest(unittest.TestCase):
    results = [f"reims: refused {kind} draw reported MTLCommandBufferErrorInternal once"
               for kind in ("direct", "batched")]
    host = "\n".join([
        "reims-vgpu: drawPrimitives:vertexStart:vertexCount:: the first of Draw-AttachmentFormats (rt-refused-gap)",
        "reims-vgpu: rt-diag gaps: Draw-AttachmentFormats 2",
        "reims-vgpu: degradation counts: rt-imports-refused 74, rt-refused-gap 2",
    ])

    def test_completion_does_not_excuse_refusal(self):
        clean = "reims-vgpu: rt-imports-refused 74\nreims host completed id=1 seq=1 status=0 error=0 queue=9\n"
        verify_draws(clean, "android.log")
        for reason in ("rt-refused-gap", "rt-refused-metal", "rt-refused-translation", "rt-refused-vulkan",
                       "rt-diag gaps: Draw-LineWidth 3", "a draw with no pipeline state set", "Draw-FetchedAttachment"):
            with self.subTest(reason=reason), self.assertRaises(RuntimeError):
                verify_draws(clean + reason, "android.log")

    def test_only_error_probe_accepts_expected_failures(self):
        verify_draw_error(self.results, self.host)
        with self.assertRaises(RuntimeError):
            verify_draws(self.host, "android.log")
        for results in (self.results[1:], self.results[::-1], self.results * 2):
            with self.subTest(results=results), self.assertRaises(RuntimeError):
                verify_draw_error(results, self.host)

    def test_reject_missing_or_unrelated_refusals(self):
        for host in (self.host.replace("AttachmentFormats", "LineWidth"), self.host.replace("gap 2", "gap 3"),
                     self.host.replace("Formats 2", "Formats 1"), self.host + "\nrefused (rt-refused-metal)",
                     self.host + ", rt-refused-translation 1", self.host.partition("\n")[2]):
            with self.subTest(host=host), self.assertRaises(RuntimeError):
                verify_draw_error(self.results, host)
