"""Summarize visible detections on the one locked development salt crop."""
import math
import re
import sys
from pathlib import Path

W, H = 1277, 280
# Salzregal.jpg, Michael Weinold, CC BY 4.0; ROI (517,2007,1794,2287).
# https://commons.wikimedia.org/wiki/File:Salzregal.jpg
REF = [(2,5,94,261),(94,13,174,264),(176,12,273,264),(276,10,370,266),
       (374,11,475,266),(483,10,576,268),(577,11,673,267),(677,16,775,269),
       (776,14,872,270),(877,14,972,268),(974,12,1067,268),
       (1077,10,1175,270),(1177,11,1275,271)]
MODES = ("SINGLE_640", "SAHI_2X2")


def scale(box):
    if len(box) != 4 or not all(map(math.isfinite, box)):
        raise ValueError("Invalid normalized coordinate count or numeric value")
    x0, y0, x1, y1 = box
    if not (0 <= x0 < x1 <= 1 and 0 <= y0 < y1 <= 1):
        raise ValueError("Detection is outside the normalized full bitmap frame")
    return (x0 * W, y0 * H, x1 * W, y1 * H)


def intersection(a, b):
    width = max(0, min(a[2], b[2]) - max(a[0], b[0]))
    height = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    return width * height


def area(box):
    return (box[2] - box[0]) * (box[3] - box[1])


def iou(a, b):
    shared = intersection(a, b)
    return shared / (area(a) + area(b) - shared)


def partial_shape(box, reference):
    """Fixed exploratory buckets, not a detector/NMS threshold."""
    areas = [intersection(box, target) for target in reference]
    if sum(shared >= .20 * area(target) for shared, target in zip(areas, reference)) >= 2:
        return "multi_facing"
    index = max(range(len(reference)), key=lambda i: (iou(box, reference[i]), -i))
    box_area, ref_area = area(box), area(reference[index])
    shared = areas[index]
    if shared >= .80 * box_area and box_area < .65 * ref_area:
        return "small_inside"
    if shared >= .80 * ref_area and box_area > 1.50 * ref_area:
        return "covers_facing"
    return "other_partial"


def analyze(boxes, reference=REF):
    predicted = [scale(box) for box in boxes]
    overlaps = [[iou(box, r) for r in reference] for box in predicted]
    ranked = [sorted((j for j, v in enumerate(row) if v >= .50),
                     key=lambda j: (-row[j], j)) for row in overlaps]
    owners = [-1] * len(reference)

    def augment(i, seen):
        for j in ranked[i]:
            if j in seen:
                continue
            seen.add(j)
            if owners[j] == -1 or augment(owners[j], seen):
                owners[j] = i
                return True
        return False

    maxima = [max(row, default=0) for row in overlaps]
    for i in sorted(range(len(boxes)), key=lambda i: (-maxima[i], i)):
        augment(i, set())
    matches = set(owners) - {-1}
    unmatched = [m for i, m in enumerate(maxima) if i not in matches]
    result = (len(matches), len(reference) - len(matches),
              sum(m >= .5 for m in unmatched), sum(0 < m < .5 for m in unmatched),
              sum(m == 0 for m in unmatched))
    if result[0] + sum(result[2:]) != len(boxes):
        raise ValueError("Geometry counts do not reconcile")
    buckets = dict.fromkeys(("multi_facing", "small_inside", "covers_facing", "other_partial"), 0)
    for i, maximum in enumerate(maxima):
        if i not in matches and 0 < maximum < .50:
            buckets[partial_shape(predicted[i], reference)] += 1
    if sum(buckets.values()) != result[3]:
        raise ValueError("Partial geometry counts do not reconcile")
    return result, buckets


def summarize(boxes, reference=REF):
    return analyze(boxes, reference)[0]


def read_rows(path):
    rows = {}
    for line in Path(path).read_text().splitlines():
        if "SHELFPULSE_DEV_GEOM " not in line:
            continue
        match = re.fullmatch(r"mode=(SINGLE_640|SAHI_2X2) count=(\d+) boxes=(\S+)",
                             line.split("SHELFPULSE_DEV_GEOM ", 1)[1])
        if not match or match[1] in rows or int(match[2]) > 4096:
            raise ValueError("Invalid or duplicate geometry row")
        try:
            boxes = [] if match[3] == "-" else [
                tuple(map(float, values.split(","))) for values in match[3].split(";")
            ]
        except ValueError:
            raise ValueError("Invalid geometry values") from None
        if len(boxes) != int(match[2]):
            raise ValueError("Geometry count differs from visible count")
        rows[match[1]] = boxes
    if set(rows) != set(MODES):
        raise ValueError("Expected geometry from both modes")
    return rows


if __name__ == "__main__":
    rows = read_rows(sys.argv[1])
    for mode in MODES:
        counts, buckets = analyze(rows[mode])
        matched, missed, duplicate, partial, disjoint = counts
        print(f"SHELFPULSE_DEV_SALT_SUMMARY mode={mode} visible={len(rows[mode])} "
              f"matched={matched} missed={missed} duplicate_candidates={duplicate} "
              f"partial_overlap={partial} no_overlap={disjoint}")
        shape = " ".join(f"{name}={count}" for name, count in buckets.items())
        print(f"SHELFPULSE_DEV_SALT_SHAPE mode={mode} {shape}")
