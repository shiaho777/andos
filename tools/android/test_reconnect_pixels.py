from types import SimpleNamespace
import unittest

from reconnect_pixels import measure, NEW, OLD, read_pixels


def sample(start, end, pixels):
    return dict(start=start, end=end, rgb=pixels.hex())


def replay(*messages):
    return "\n".join("12-02 12:00:00.000  12  15 I HakiOSReplay: " + message for message in messages)


class ReconnectPixelsTest(unittest.TestCase):
    events = replay("silent_recovery first_on_connection 9002 100 110", "isolated_frame 9002",
                    "surface_query list 150 160")

    def test_captures_bracket_transition(self):
        samples = [sample(80, 90, OLD), sample(105, 113, OLD), sample(115, 124, NEW)]
        result = measure(samples, self.events)
        self.assertEqual((result["lower_ns"], result["upper_ns"]), (5, 24))
        result = measure(samples[::2], self.events)
        self.assertEqual(result["lower_ns"], 0)

    def test_stale_late_incomplete_or_reordered(self):
        reference = sample(80, 90, OLD)
        target = sample(115, 124, NEW)
        for samples in ([target], [sample(80, 103, OLD), target], [reference, sample(91, 98, NEW)],
                        [reference, sample(142, 150, NEW)], [reference, sample(89, 125, NEW)],
                        [reference, sample(115, 124, NEW[:-3] + bytes(3))]):
            with self.subTest(samples=samples), self.assertRaises(ValueError):
                measure(samples, self.events)

    def test_query_belongs_to_frame(self):
        for events in (self.events.replace("isolated_frame 9002", "isolated_frame 9004"),
                       self.events.replace("15 I HakiOSReplay: surface_query", "17 I HakiOSReplay: surface_query"),
                       self.events + "\n" + self.events, self.events.replace("150 160", "150 120")):
            with self.subTest(events=events), self.assertRaises(ValueError):
                measure([sample(80, 90, OLD), sample(115, 124, NEW)], events)

    def test_pixels_use_display_coordinates(self):
        image = SimpleNamespace(format=SimpleNamespace(width=8, height=10, rotation=SimpleNamespace(rotation=0)),
                                image=b"".join(bytes([v, v, v]) for v in range(80)))
        pixels = read_pixels(image, (16, 20), (4, 6, 8))
        self.assertEqual(list(pixels[::3]), [26, 27, 28, 29, 34, 35, 36, 37, 42, 43, 44, 45, 50, 51, 52, 53])
        image.format.rotation.rotation = 1
        with self.assertRaises(ValueError):
            read_pixels(image, (16, 20), (4, 6, 8))


if __name__ == "__main__":
    unittest.main()
