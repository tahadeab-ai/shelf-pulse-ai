import unittest

from scripts.evaluate_shelf_counts import summarize


def row(clip, expected, cpu, vulkan, cpu_ms="10", vulkan_ms="5"):
    return dict(
        clip_id=clip, expected=str(expected),
        cpu_count=str(cpu), vulkan_count=str(vulkan),
        cpu_ms=cpu_ms, vulkan_ms=vulkan_ms,
    )


class ShelfCountTest(unittest.TestCase):
    def test_paired_counts_and_latency(self):
        result = summarize([row("dense", 20, 18, 20), row("empty", 0, 0, 1, "30", "7")])
        self.assertEqual(result["clips"], 2)
        self.assertEqual(result["modes"]["cpu"], {
            "mae_items": 1, "mean_signed_error_items": -1,
            "exact_match_rate": 0.5, "median_latency_ms": 20,
        })
        self.assertEqual(result["modes"]["vulkan"], {
            "mae_items": 0.5, "mean_signed_error_items": 0.5,
            "exact_match_rate": 0.5, "median_latency_ms": 6,
        })

    def test_reject_duplicate_missing_and_invalid_rows(self):
        for rows in (
            [],
            [row("duplicate", 2, 2, 2), row("duplicate", 2, 2, 2)],
            [row("bad-count", 5, -1, 3)],
            [row("bad-time", 5, 5, 5, "nan")],
            [row("negative-target", -1, 0, 0)],
        ):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                summarize(rows)


if __name__ == "__main__":
    unittest.main()
