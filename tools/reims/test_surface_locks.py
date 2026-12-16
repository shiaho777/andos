import unittest

from probe import verify_surface_locks


class SurfaceLocksTest(unittest.TestCase):
    def setUp(self):
        self.standard = ["reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait",
                         "reims: panel swap 1 layers=1 display=1125x2436 completed",
                         "reims: surface lock waited for both queues and peer read 1024 pixels",
                         "reims: surface lock released on disconnect and write seeds verified",
                         "reims: session reopen and zero fill verified"]
        self.extended = self.standard.copy()
        self.extended.insert(3, "reims: surface lock timed out without changing the seed")

    def test_timeout_requires_extended_run(self):
        verify_surface_locks(self.standard, False)
        verify_surface_locks(self.extended, True)
        with self.assertRaises(RuntimeError):
            verify_surface_locks(self.extended, False)
        with self.assertRaises(RuntimeError):
            verify_surface_locks(self.standard, True)

    def test_missing_duplicate_or_misordered_results(self):
        for i, record in enumerate(self.extended):
            with self.subTest(record=record):
                missing = self.extended[:i] + self.extended[i + 1:]
                with self.assertRaises(RuntimeError):
                    verify_surface_locks(missing, True)
                with self.assertRaises(RuntimeError):
                    verify_surface_locks(self.extended + [record], True)
                swapped = self.extended.copy()
                swapped[i - 1], swapped[i] = swapped[i], swapped[i - 1]
                with self.assertRaises(RuntimeError):
                    verify_surface_locks(swapped, True)

    def test_failed_writeback(self):
        for failure in ("MiniIOMobileFramebuffer: Metal write timeout on surface 3",
                        "RGFX: the kext refused the naming of 1 surface writes",
                        "reims: surface lock check failed"):
            with self.subTest(failure=failure), self.assertRaises(RuntimeError):
                verify_surface_locks(self.standard + [failure], False)
