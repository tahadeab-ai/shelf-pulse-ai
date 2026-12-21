import unittest
from check_live_replay import FRAME, UI, validate


def frame(color, backend="CPU"):
    return FRAME + f"{color} backend={backend}"


def mark(phase):
    return UI + phase


class LiveReplayOracleTest(unittest.TestCase):
    def setUp(self):
        self.lines = [
            frame("cool"), frame("warm"), mark("quiet_start"), mark("quiet_end"),
            mark("resume_tap"), frame("cool"), frame("warm"), mark("finished saved=false"),
        ]

    def test_nominal(self):
        self.assertEqual(2, validate(self.lines))

    def test_other_frame_detected_during_or_just_after_quiet_window(self):
        for cut in (3, 4):
            with self.subTest(cut=cut), self.assertRaisesRegex(ValueError, "while paused"):
                validate(self.lines[:cut] + [frame("other")] + self.lines[cut:])

    def test_other_frames_do_not_replace_fixture_evidence(self):
        for index in (0, 1, 5, 6):
            value = self.lines.copy()
            value[index] = frame("other")
            with self.subTest(index=index), self.assertRaisesRegex(ValueError, "Incomplete"):
                validate(value)

    def test_other_frames_outside_pause_are_tolerated(self):
        self.assertEqual(2, validate([frame("other")] + self.lines[:5] + [frame("other")] + self.lines[5:]))

    def test_wrong_backend(self):
        with self.assertRaisesRegex(ValueError, "Unexpected frame signature"):
            validate([frame("warm", "Vulkan")] + self.lines)

    def test_missing_checkpoint(self):
        with self.assertRaisesRegex(ValueError, "Unexpected UI checkpoint"):
            validate([line for line in self.lines if line != mark("quiet_end")])

    def test_duplicate_checkpoint(self):
        with self.assertRaisesRegex(ValueError, "Unexpected UI checkpoint"):
            validate(self.lines[:4] + [mark("quiet_end")] + self.lines[4:])
