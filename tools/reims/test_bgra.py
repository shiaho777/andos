import unittest

from probe import verify_bgra


class BgraPipelineTest(unittest.TestCase):
    two = "PBGRAXm_A2Xghfc"
    three = "PBGRAXmw_A3Xghfc"
    fallback = "reims: QuartzCore specialized fallback: "
    created = "reims: QuartzCore generic pipeline created: "
    failed = "Metal failed to load render pipeline: pipeline="
    required = "gpu-host: render pipeline requires compilation: client 1 relay\n"

    def decision(self, slots, mode):
        return f"reims: QuartzCore BGRA attachments={slots} mode={mode}\n"

    def test_both_created(self):
        guest = self.created + self.two + "\n" + self.created + self.three
        for mode in ("cached", "on-demand"):
            host = self.decision(3, mode) + self.decision(2, mode)
            self.assertEqual(verify_bgra(guest, host, True), 0)

    def test_independent_variants(self):
        guest = self.fallback + self.three + "\n" + self.created + self.two
        host = self.decision(2, "cached") + self.decision(3, "miss") + self.required
        self.assertEqual(verify_bgra(guest, host, True), 1)
        wrong = self.decision(3, "cached") + self.decision(2, "miss") + self.required
        with self.assertRaises(RuntimeError):
            verify_bgra(guest, wrong, True)

    def test_board_requires_matching_miss(self):
        guest = self.failed + self.two + " sdk=20F53"
        miss = self.decision(2, "miss")
        self.assertEqual(verify_bgra(guest, miss + self.required, False), 1)
        for host in ("", self.required, miss, miss + self.required * 2,
                     self.decision(2, "on-demand"), self.decision(2, "error")):
            with self.subTest(host=host), self.assertRaises(RuntimeError):
                verify_bgra(guest, host, False)

    def test_missing_or_repeated_variant(self):
        entry = self.created + self.two + "\n"
        mode = self.decision(2, "on-demand")
        for count in range(3):
            with self.assertRaises(RuntimeError):
                verify_bgra(entry * count, mode * count, True)


if __name__ == "__main__":
    unittest.main()
