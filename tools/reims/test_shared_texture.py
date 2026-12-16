import unittest

from probe import verify_shared_texture


class SharedTextureTest(unittest.TestCase):
    private = "reims: private texture 64x16 RGBA8"
    invalid = "reims: invalid texture requests rejected"
    results = [private, private, "reims: private texture label snapshots and NSXPC handle verified",
               "reims: private texture render verified 1024 pixels", "reims: child abrupt exited",
               "reims: private texture opened after exporter exit and event port rejected", private,
               "reims: private texture peer read verified 1024 pixels", "reims: child normal exited",
               "reims: private texture peer update verified 1024 pixels", invalid, invalid]
    calls = ["gpu-host: shared texture export name=91 client=3 status=0",
             "gpu-host: shared texture import name=91 client=2 status=0",
             "gpu-host: shared texture import name=91 client=4 status=0",
             "gpu-host: shared texture release name=91"]

    def verify(self, results, calls):
        verify_shared_texture(results, "\n".join(calls), "2", "3", "4")

    def test_complete_transfer(self):
        self.verify(self.results, self.calls)

    def test_require_each_record_once_in_order(self):
        for lines in (self.results, self.calls):
            for i, line in enumerate(lines):
                for changed in (lines[:i] + lines[i + 1:], lines + [line]):
                    with self.subTest(record=line), self.assertRaises(RuntimeError):
                        if lines is self.results:
                            self.verify(changed, self.calls)
                        else:
                            self.verify(self.results, changed)
        with self.assertRaises(RuntimeError):
            self.verify(self.results, self.calls[:1] + self.calls[1:3][::-1] + self.calls[3:])

    def test_reject_wrong_object_owner_or_status(self):
        for old, new in (("name=91", "name=0"), ("client=3", "client=2"), ("status=0", "status=3"),
                         ("release name=91", "release name=92"), ("client=4", "client=3")):
            with self.subTest(value=new), self.assertRaises(RuntimeError):
                self.verify(self.results, [line.replace(old, new) for line in self.calls])
