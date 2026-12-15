import unittest

from probe import verify_deferred_close


class DeferredCloseTest(unittest.TestCase):
    old = "gpu-host: client 3: context 8 at unit 1 (2 units)"
    held = "gpu-host: context 8: deferring close client=3 queues=2 blocks=6"
    new = "gpu-host: client 4: context 9 at unit 3 (1 units)"
    done = "gpu-host: context 8: deferred close completed client=3"
    closed = "gpu-host: context 8 closed (2 queues, 6 blocks)"

    def verify(self, *lines):
        verify_deferred_close("\n".join(lines), "3", "4")

    def test_wait_spans_next_context_open(self):
        self.verify(self.old, self.held, self.new, self.done, self.closed)
        for lines in [
            (self.old, self.held, self.done, self.new, self.closed),
            (self.old, self.held, self.new, self.closed, self.done),
            (self.old, self.held, self.new, self.closed),
            (self.old, self.held, self.new, self.done, self.done, self.closed),
        ]:
            with self.subTest(lines=lines), self.assertRaises(RuntimeError):
                self.verify(*lines)

    def test_held_resources_cannot_be_reused(self):
        for new in [self.new.replace("unit 3", "unit 2"), self.new.replace("context 9", "context 8")]:
            with self.subTest(new=new), self.assertRaises(RuntimeError):
                self.verify(self.old, self.held, new, self.done, self.closed)

    def test_completion_must_match_deferred_client_and_resources(self):
        for done, closed in [
            (self.done.replace("client=3", "client=4"), self.closed),
            (self.done.replace("context 8", "context 9"), self.closed),
            (self.done, self.closed.replace("6 blocks", "5 blocks")),
            (self.done, self.closed + "\ngpu-host: context 8: its close was answered 1"),
        ]:
            with self.subTest(done=done, closed=closed), self.assertRaises(RuntimeError):
                self.verify(self.old, self.held, self.new, done, closed)
