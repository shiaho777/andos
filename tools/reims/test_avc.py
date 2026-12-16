import unittest

from probe import verify_asset, verify_avc, verify_media, verify_player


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


class MediaServiceTest(unittest.TestCase):
    def setUp(self):
        self.guest = [
            "reims: media client pid=8",
            "hakios: mediaserverd: MediaCodec AVC registration status=0",
            "hakios: mediaserverd: AVC pid=30 MediaCodec=1",
            "hakios: mediaserverd: AVC pid=30 MediaCodec=1",
            "hakios: mediaserverd: AVC pid=30 MediaCodec=0",
            "reims: media fallback verified 6 frames with both sessions open",
            "reims: media session 2 verified 6 frames, 152064 NV12 bytes, timing and BT.709",
            "reims: media session 1 verified 6 frames, 152064 NV12 bytes, timing and BT.709",
            "hakios: mediaserverd: AVC pid=30 MediaCodec=1",
            "reims: media session 3 verified 6 frames, 152064 NV12 bytes, timing and BT.709",
            "reims: media default VideoToolbox sessions verified",
        ]
        main = ["reims AVC decoder=c2.test.decoder size=176x96"]
        main.extend(f"reims AVC frame pts={i} bytes=25344" for i in range(1, 7))
        main.append("reims AVC closed")
        peer = [line.replace("reims AVC ", "reims AVC peer ") for line in main]
        self.host = [main[0], peer[0]]
        for i in range(1, 6):
            self.host.extend([peer[i], main[i]])
        self.host.extend(peer[6:] + main[6:] + main)

    def verify(self):
        verify_media("\n".join(self.guest), "\n".join(self.host))

    def test_default_sessions(self):
        self.verify()
        for lines in (self.guest, self.host):
            for index in range(len(lines)):
                line = lines.pop(index)
                with self.subTest(missing=line, index=index), self.assertRaises(RuntimeError):
                    self.verify()
                lines.insert(index, line)

    def test_separate_stable_service(self):
        for index, old, new in [(0, "pid=8", "pid=30"), (1, "status=0", "status=1"),
                                (8, "pid=30", "pid=31"), (4, "MediaCodec=0", "MediaCodec=1"),
                                (3, "MediaCodec=1", "MediaCodec=0")]:
            original = self.guest[index]
            self.guest[index] = original.replace(old, new)
            with self.subTest(index=index), self.assertRaises(RuntimeError):
                self.verify()
            self.guest[index] = original
        for failure in [self.guest[1], "userabort: mediaserverd[30]", "userabort: media-test[8]",
                        "com.apple.mediaserverd [30] exited due to signal 5"]:
            self.guest.append(failure)
            with self.subTest(failure=failure), self.assertRaises(RuntimeError):
                self.verify()
            self.guest.pop()

    def test_fallback_before_first_session_close(self):
        self.guest[5], self.guest[6] = self.guest[6], self.guest[5]
        with self.assertRaises(RuntimeError):
            self.verify()

    def test_rejects_serial_frames_and_premature_completion(self):
        original = self.host
        main = [line for line in original if "peer" not in line]
        peer = [line for line in original if "peer" in line]
        for order in (main[:1] + peer + main[1:],
                      main[:1] + peer[:1] + main[1:6] + peer[1:] + main[6:],
                      original[:13] + [original[14], original[13]] + original[15:]):
            self.host = order
            with self.subTest(order=order), self.assertRaises(RuntimeError):
                self.verify()

    def test_each_session_has_six_distinct_complete_frames(self):
        for index in (2, 3, 10, 18):
            original = self.host[index]
            for line in [self.host[index - 1], original.replace("25344", "25343"), self.host[-1]]:
                self.host[index] = line
                with self.subTest(index=index, line=line), self.assertRaises(RuntimeError):
                    self.verify()
            self.host[index] = original


class AssetReaderTest(unittest.TestCase):
    def setUp(self):
        self.guest = [
            "reims: asset client pid=8",
            "hakios: mediaserverd: MediaCodec AVC registration status=0",
            "reims: asset verified 6 compressed H.264 samples at 1001/30000",
            "hakios: mediaserverd: AVC pid=29 MediaCodec=1",
            "reims: asset start=0 count=6 verified MP4 timing and 12 Metal planes",
            "hakios: mediaserverd: AVC pid=29 MediaCodec=1",
            "reims: asset start=2 count=3 verified MP4 timing and 6 Metal planes",
            "reims: asset AVAssetReader and CVMetalTextureCache verified",
        ]
        self.host = []
        seq = 0
        for skip, count in ((0, 6), (2, 5)):
            self.host.append("reims AVC decoder=c2.test.decoder size=176x96")
            for tag in range(1, count + 1):
                self.host.append(f"reims AVC frame pts={tag} bytes=25344")
                if tag > skip:
                    seq += 1
                    self.host.append(f"reims host completed id={seq + 10} seq={seq} status=0 error=0 queue=3")
            self.host.append("reims AVC closed")

    def verify(self):
        verify_asset("\n".join(self.guest), "\n".join(self.host))

    def test_full_then_range(self):
        self.verify()
        for lines in (self.guest, self.host):
            for index in range(len(lines)):
                line = lines.pop(index)
                with self.subTest(index=index, line=line), self.assertRaises(RuntimeError):
                    self.verify()
                lines.insert(index, line)

    def test_hevc_service_and_frames_must_match_the_track(self):
        guest = "\n".join(self.guest).replace("H.264", "H.265").replace("AVC", "HEVC")
        host = "\n".join(self.host).replace("AVC", "HEVC")
        verify_asset(guest, host, "HEVC")
        for bad in ("H.265", "HEVC registration", "HEVC pid", "12 Metal planes"):
            with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                verify_asset(guest.replace(bad, "AVC"), host, "HEVC")
        for bad in ("HEVC decoder", "HEVC frame pts=3", "HEVC closed"):
            with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                verify_asset(guest, host.replace(bad, "AVC", 1), "HEVC")

    def test_hevc_reordered_samples(self):
        guest = "\n".join(self.guest).replace("H.264", "H.265").replace("AVC", "HEVC")
        host = []
        seq = 0
        for start, tags in ((0, [1, 3, 4, 2, 6, 5]), (1, [1, 3, 2, 5, 4])):
            host.append("reims HEVC decoder=c2.test.decoder size=176x96")
            for i, tag in enumerate(tags):
                host.append(f"reims HEVC frame pts={tag} bytes=25344")
                if i >= start and seq < 9:
                    seq += 1
                    host.append(f"reims host completed id={seq + 10} seq={seq} status=0 error=0 queue=3")
            host.append("reims HEVC closed")
        def verify():
            verify_asset(guest, "\n".join(host), "HEVC", reordered=True)
        verify()
        with self.assertRaises(RuntimeError):
            verify_asset(guest, "\n".join(host), "HEVC")
        for i in range(len(host)):
            line = host.pop(i)
            with self.subTest(missing=line), self.assertRaises(RuntimeError):
                verify()
            host.insert(i, line)
        host[1], host[3] = host[3], host[1]
        with self.assertRaises(RuntimeError):
            verify()

    def test_second_reader_must_reopen_android_decoder(self):
        self.guest[5] = self.guest[5].replace("MediaCodec=1", "MediaCodec=0")
        with self.assertRaises(RuntimeError):
            self.verify()

    def test_only_present_requested_frames(self):
        index = next(i for i, line in enumerate(self.host) if " seq=7 " in line)
        self.host[index], self.host[index - 1] = self.host[index - 1], self.host[index]
        with self.assertRaises(RuntimeError):
            self.verify()

    def test_sequential_readbacks_share_one_queue(self):
        original = self.host[-2]
        for old, new in [("queue=3", "queue=4"), ("id=19", "id=11"), ("seq=9", "seq=8"),
                         ("error=0", "error=1"), ("status=0", "status=1")]:
            self.host[-2] = original.replace(old, new)
            with self.subTest(field=old), self.assertRaises(RuntimeError):
                self.verify()


class PlayerTest(unittest.TestCase):
    def setUp(self):
        frames = [f"reims: player frame {i} verified" for i in range(6)]
        self.opened = "hakios: mediaserverd: AVC pid=29 MediaCodec=1"
        self.guest = [
            "reims: player client pid=8",
            "hakios: mediaserverd: MediaCodec AVC registration status=0",
            self.opened,
            *frames[:2], "reims: player clock paused", *frames[2:],
            "reims: player end start=0 layer ready at 1s",
            "reims: player seek verified 2/6", *frames[2:],
            "reims: player end start=2 layer ready at 1s",
            "reims: player playback verified",
        ]
        self.host = ["reims AVC decoder=c2.test.decoder size=176x96"]
        self.host.extend(f"reims AVC frame pts={i} bytes=25344" for i in range(1, 7))
        self.host.append("reims AVC closed")

    def verify(self, extra=()):
        verify_player("\n".join(self.guest), "\n".join([*self.host, *extra]))

    def test_play_pause_and_seek(self):
        self.verify()
        for lines in (self.guest, self.host):
            for i in range(len(lines)):
                line = lines.pop(i)
                with self.subTest(index=i, missing=line), self.assertRaises(RuntimeError):
                    self.verify()
                lines.insert(i, line)

    def test_no_restart_before_first_end(self):
        self.guest.insert(self.guest.index("reims: player end start=0 layer ready at 1s"), self.opened)
        with self.assertRaises(RuntimeError):
            self.verify(self.host)

    def test_extra_decode_must_be_a_complete_session(self):
        self.guest.append(self.opened)
        for count in range(7):
            self.verify([*self.host[:count + 1], self.host[-1]])
        for extra in [[], self.host[:-1], self.host * 2, [self.host[0], self.host[2], self.host[-1]]]:
            with self.subTest(extra=extra), self.assertRaises(RuntimeError):
                self.verify(extra)

    def test_frames_must_follow_the_seek(self):
        index = self.guest.index("reims: player seek verified 2/6")
        self.guest[index:index + 2] = reversed(self.guest[index:index + 2])
        with self.assertRaises(RuntimeError):
            self.verify()
