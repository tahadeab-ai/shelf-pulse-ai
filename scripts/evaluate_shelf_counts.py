"""Summarize paired, labeled CPU and Vulkan shelf-count samples."""

import argparse
import csv
import json
import math
import statistics
from pathlib import Path

FIELDS = ("clip_id", "expected", "cpu_count", "vulkan_count", "cpu_ms", "vulkan_ms")


def summarize(rows):
    clips = set()
    expected = []
    observations = {mode: [] for mode in ("cpu", "vulkan")}
    for row in rows:
        clip = str(row["clip_id"] or "").strip()
        if not clip or clip in clips:
            raise ValueError("Each non-empty clip_id must be unique")
        clips.add(clip)
        target = int(row["expected"])
        if target < 0:
            raise ValueError("Expected counts must be nonnegative")
        expected.append(target)
        for mode, entries in observations.items():
            count = int(row[f"{mode}_count"])
            ms = float(row[f"{mode}_ms"])
            if count < 0 or not math.isfinite(ms) or ms <= 0:
                raise ValueError("Counts must be nonnegative and latency finite and positive")
            entries.append((count, ms))
    if not expected:
        raise ValueError("At least one paired clip is required")

    result = {"clips": len(expected), "modes": {}}
    for mode, entries in observations.items():
        errors = [count - target for target, (count, _) in zip(expected, entries)]
        result["modes"][mode] = {
            "mae_items": statistics.mean(abs(error) for error in errors),
            "mean_signed_error_items": statistics.mean(errors),
            "exact_match_rate": sum(error == 0 for error in errors) / len(errors),
            "median_latency_ms": statistics.median(ms for _, ms in entries),
        }
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv_path", type=Path)
    args = parser.parse_args()
    try:
        with args.csv_path.open(encoding="utf-8", newline="") as source:
            reader = csv.DictReader(source)
            if tuple(reader.fieldnames or ()) != FIELDS:
                raise ValueError("Expected columns: " + ",".join(FIELDS))
            result = summarize(reader)
    except (OSError, ValueError, TypeError, KeyError) as exc:
        parser.error(str(exc))
    print(json.dumps(result, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
