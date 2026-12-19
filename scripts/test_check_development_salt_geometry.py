import tempfile
import unittest
from pathlib import Path

from check_development_salt_geometry import H, W, analyze, partial_shape, read_rows, scale, summarize


class TestGeometry(unittest.TestCase):
    # Even coordinates preserve exact IoU=.50 in both axes.
    ref = [(0,0,W/2,H), (W/2,0,W,H)]

    def test_normalized_non_square(self):
        self.assertEqual((W/4, H/2, W, H), scale((.25,.5,1,1)))

    def test_boundary_and_reassignment(self):
        self.assertEqual((2,0,0,0,0), summarize([(0,0,1,1),(0,0,.25,1)], self.ref))

    def test_all_categories(self):
        box = (0,0,.25,1)
        ref = [(0,0,W/2,H/2),(W/2,0,W,H/2)]
        self.assertEqual((1,1,1,1,1),
                         summarize([(0,0,.5,.5),(0,0,.5,.5),
                                    (.4,.1,.6,.2),(.7,.6,1,1)], ref))

    def test_bad_coordinates(self):
        for box in [(2,0,3,1), (0,0,float("nan"),1), (.7,0,.4,1)]:
            with self.assertRaises(ValueError):
                scale(box)

    def test_shape_buckets(self):
        ref = [(10, 10, 20, 20), (25, 10, 35, 20)]
        for box, expected in [
            ((12, 12, 15, 15), "small_inside"),
            ((5, 5, 23, 25), "covers_facing"),
            ((10, 10, 32, 20), "multi_facing"),
            ((16, 18, 23, 25), "other_partial"),
        ]:
            with self.subTest(expected=expected):
                self.assertEqual(expected, partial_shape(box, ref))

    def test_partial_buckets_partition_only_partial_detections(self):
        ref = [(0, 0, W / 2, H)]
        counts, geometry = analyze([(0,0,.5,1), (0,0,.5,1), (.1,.2,.2,.4), (0.8,0,1,1)], ref)
        self.assertEqual((1,0,1,1,1), counts)
        self.assertEqual({"multi_facing":0, "small_inside":1, "covers_facing":0, "other_partial":0}, geometry)

    def test_reject_incomplete_geometry(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "test.log"
            path.write_text("SHELFPULSE_DEV_GEOM mode=SINGLE_640 count=0 boxes=-\n"
                            "SHELFPULSE_DEV_GEOM mode=SAHI_2X2 count=1 boxes=0,0,.5,1\n")
            self.assertEqual(1, len(read_rows(path)["SAHI_2X2"]))
            path.write_text(path.read_text().replace("count=1", "count=2"))
            with self.assertRaisesRegex(ValueError, "visible count"):
                read_rows(path)
