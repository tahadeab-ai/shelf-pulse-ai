"""Reconstruct public CC0 shelf crops and verify the pinned RF-DETR processor.

No model weights, optimizer, private data, metric evaluation or deployment.
Source: Humans in the Loop, supermarket-shelves-dataset v2, CC0.
"""
import argparse
import hashlib
import io
import json
import math
from pathlib import Path
from zipfile import ZipFile

ARCHIVE_SHA = "988c30cc94c38660098114d7b8691e5a3f34123b8923e3772b64d6f5c7b67dd1"
PROCESSOR_SHA = "d7a4562ce4ebbbba4904e82edcb415f3f7637c0b9e98752d2cbc6a06bdf25740"
REVISION = "9f201577d9415f0378084748d27e68586e6b3600"
# Exact public photo, JSON, crop bounds, expected front-facing count and decoded
# RGB hash. Narrow edge slivers, rear stock and Price labels are not facings.
CASES = [
    ("010", "rice", (1516, 440, 2933, 1050), 3, 640,
     "3bc1bc0b7ebf66c4814cbf928a76041f1bc815c7cfebfa98faf2e4091b97acee",
     "48806d2f5f1c9c19e0d01aa0d8cef0ec3be1158c02e5a392d7f17f6e9c436803",
     "2d5f66733ae1d0b6680e76702ef1e55fc0deaf9adc0ce428b3848dc90d2528dd"),
    ("011", "coffee", (1030, 1110, 2055, 2730), 14, 640,
     "f2952080c7af1c7ba07c05d9c58b739b098a10b0f2412cd20d352eb7f050bb61",
     "159f9d04fa28a0a349ef7e9e4642df18c95bcc782764d912ff85168b3e1855d4",
     "800091fb0910df9c4717488dba423feeb082a825f6dddcf58882d87bd1df9b50"),
    ("012", "jars", (1178, 728, 1730, 1554), 12, 640,
     "12e235ac05848b441d168512990f184e8708adf7f5d186e5035b84e0d747fc40",
     "3bad27c6c830ffb71116bc4f224a77b0dd3034239242b3cda34dd7b769553a02",
     "fc96f10d05629fa6a16899c6af73d5a446e39bbf20c6696593346cdb537448aa"),
    ("042", "price", (2250, 2550, 2600, 2720), 0, 640,
     "a8654b3a7c2be143fb788f91aeef0c09b23feaee0984151eefed95f6c7a96f63",
     "5ff910b8b63f510f6e8a8ca807502c52fb0c2487eaf12799c9c8e65439d86c81",
     "cf723f63cb345b498f81543460597665b5227422356a415cb09471d1ad61d04d"),
    ("042", "notice", (2044, 2137, 2640, 2539), 0, 640,
     "a8654b3a7c2be143fb788f91aeef0c09b23feaee0984151eefed95f6c7a96f63",
     "5ff910b8b63f510f6e8a8ca807502c52fb0c2487eaf12799c9c8e65439d86c81",
     "07670896400a9e0e7c5efbcced0e221430ec8496c5dcf62366074c9e3f05c1c0"),
]


def need(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def prepare(archive, output):
    from PIL import Image

    need(digest(archive) == ARCHIVE_SHA, "Unexpected public archive")
    output.mkdir(parents=True, exist_ok=False)
    records = []
    prefix = "Supermarket shelves/Supermarket shelves/"
    # Read only expected members; never extract an untrusted archive.
    with ZipFile(archive) as source:
        for image_id, name, bounds, count, max_side, image_sha, anno_sha, rgb_sha in CASES:
            raw = source.read(prefix + f"images/{image_id}.jpg")
            anno = source.read(prefix + f"annotations/{image_id}.jpg.json")
            need(sha(raw) == image_sha and sha(anno) == anno_sha, f"{name}: source SHA")
            im = Image.open(io.BytesIO(raw))
            need(im.getexif().get(274, 1) == 1, f"{name}: EXIF orientation")
            im = im.convert("RGB")
            data = json.loads(anno)
            need(im.size == (data["size"]["width"], data["size"]["height"]), "Source dimensions")
            x, y, r, b = bounds
            need(0 <= x < r <= im.width and 0 <= y < b <= im.height, "Crop bounds")
            im = im.crop(bounds)
            cw, ch = im.size
            im.thumbnail((max_side, max_side), Image.Resampling.LANCZOS)
            w, h = im.size
            need(sha(im.tobytes()) == rgb_sha, f"{name}: decoded crop SHA differs")
            boxes = []
            for obj in data["objects"]:
                if obj["classTitle"] != "Product":
                    continue
                (a, f), (t, g) = obj["points"]["exterior"]
                if not (x <= a < t <= r and y <= f < g <= b):
                    continue
                left, top = math.floor((a-x)*w/cw), math.floor((f-y)*h/ch)
                right, bottom = math.ceil((t-x)*w/cw), math.ceil((g-y)*h/ch)
                need(0 <= left < right <= w and 0 <= top < bottom <= h, f"{name}: box bounds")
                bw, bh = right-left, bottom-top
                boxes.append({"bbox": [left, top, bw, bh], "category_id": 0, "area": bw*bh, "iscrowd": 0})
            need(len(boxes) == count and len({tuple(o["bbox"]) for o in boxes}) == count, f"{name}: count")
            # PNG is lossless and only used for transport between CI test stages.
            im.save(output / f"{name}.png")
            records.append({"name": name, "width": w, "height": h, "rgb_sha": rgb_sha,
                            "annotations": boxes, "count": count})
    (output / "cases.json").write_text(json.dumps(records, indent=2))
    print("HITL_CROP_PREPARED " + json.dumps({"counts": [r["count"] for r in records], "source_verified": True}))


def check(output, processor_folder):
    import torch
    from PIL import Image
    from transformers import RfDetrImageProcessor

    need(digest(processor_folder / "preprocessor_config.json") == PROCESSOR_SHA, "Unexpected processor configuration")
    proc = RfDetrImageProcessor.from_pretrained(processor_folder, local_files_only=True)
    records = json.loads((output / "cases.json").read_text())
    need([r["name"] for r in records] == [c[1] for c in CASES], "Incorrect case set")
    images, annotations = [], []
    for i, (r, case) in enumerate(zip(records, CASES, strict=True)):
        im = Image.open(output / f"{r['name']}.png").convert("RGB")
        need(sha(im.tobytes()) == r["rgb_sha"] == case[-1] and im.size == (r["width"], r["height"]), "Crop changed")
        need(r["count"] == len(r["annotations"]) == case[3], "Reference count changed")
        images.append(im)
        annotations.append({"image_id": i, "annotations": r["annotations"]})
    torch.set_num_threads(2)
    # One actual mixed batch and one negative-only batch; no weights loaded.
    result = proc(images=images, annotations=annotations, return_tensors="pt")
    need(tuple(result["pixel_values"].shape) == (5, 3, 384, 384), "Unexpected resized input")
    need(tuple(result["pixel_mask"].shape) == (5, 384, 384), "Unexpected mask")
    need(bool(result["pixel_values"].isfinite().all()), "Nonfinite input")
    for r, processed in zip(records, result["labels"], strict=True):
        count = r["count"]
        b = processed["boxes"]
        need(tuple(b.shape) == (count,4), f"{r['name']}: labels dropped")
        need(processed["class_labels"].numel() == count and bool((processed["class_labels"] == 0).all()), "Wrong category mapping")
        need(bool(b.isfinite().all()) and bool(((b >= 0) & (b <= 1)).all()), "Invalid normalized geometry")
        if count:
            expected = torch.tensor([[(x+w/2)/r["width"],(y+h/2)/r["height"],w/r["width"],h/r["height"]]
                                     for x,y,w,h in [a["bbox"] for a in r["annotations"]]], dtype=b.dtype)
            torch.testing.assert_close(b, expected, atol=1e-5, rtol=1e-5)
    neg = proc(images=images[-2:], annotations=annotations[-2:], return_tensors="pt")
    need(all(tuple(l["boxes"].shape) == (0,4) for l in neg["labels"]), "Negative-only batch not empty")
    print("HITL_RF_PROCESSOR_SMOKE " + json.dumps({"revision": REVISION, "boxes_preserved": [r["count"] for r in records],
          "normalized_geometry_verified": True, "all_negative_batch": True, "weights_loaded": False, "training": False}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("stage", choices=("prepare", "check"))
    parser.add_argument("assets", type=Path)
    parser.add_argument("source", type=Path)
    args = parser.parse_args()
    if args.stage == "prepare":
        prepare(args.source, args.assets)
    else:
        check(args.assets, args.source)
