import unittest

from probe import verify_avc


class AVCSessionTest(unittest.TestCase):
    def setUp(self):
        opened = "reims AVC decoder=c2.test.decoder size=176x96"
        closed = "reims AVC closed"

        def frame(tag):
            return f"reims AVC frame pts={tag} bytes=25344"

        self.immediate = []
        for tags in ((1234, 41234, 81234, 121234, 161234, 201234), range(1, 7)):
            self.immediate.append(opened)
            for tag in tags:
                self.immediate.extend([frame(tag), "reims host completed id=1"])
            self.immediate.append(closed)
        self.callback = [opened, *map(frame, range(1, 7)), closed]
        self.handlers = [opened, frame(1), frame(2), closed]
        self.retained = [f"reims host completed id={i}" for i in range(2, 8)]

    def verify(self, *tail):
        verify_avc("\n".join(self.immediate + list(tail)), "test")

    def test_retained_frames_follow_both_session_closes(self):
        self.verify(*self.callback, *self.handlers, *self.retained)
        for index in range(len(self.callback + self.handlers)):
            tail = self.callback + self.handlers
            tail.insert(index, self.retained[0])
            with self.subTest(index=index), self.assertRaises(RuntimeError):
                self.verify(*tail, *self.retained[1:])

    def test_both_callback_modes_must_complete(self):
        for tail in [[], self.callback, self.handlers, self.handlers + self.callback,
                     self.callback * 2, self.callback + self.handlers * 2]:
            with self.subTest(tail=tail), self.assertRaises(RuntimeError):
                self.verify(*tail, *self.retained)

    def test_suppressed_frame_still_decoded(self):
        for replacement in ["", self.handlers[1], self.handlers[2].replace("25344", "25343")]:
            with self.subTest(frame=replacement), self.assertRaises(RuntimeError):
                self.verify(*self.callback, *self.handlers[:2], replacement, self.handlers[-1], *self.retained)
