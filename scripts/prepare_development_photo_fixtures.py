#!/usr/bin/env python3
"""Prepare pre-locked development crops; never use these as held-out evidence."""
import argparse
import hashlib
import json
from io import BytesIO
from pathlib import Path
from urllib.request import Request, urlopen

from PIL import Image, ImageOps

MAX_BYTES = 24_000_000
FIXTURES = (
    (
        "dev-cans.png", "3/31/SPAM_on_a_shelf.jpg",
        "55ed235974b726fcd9fe7fda70412a9012cf45545eccd1a71baf6d7184ad6bb0",
        (1966, 1546), (1318, 369, 1848, 666),
        "e0e7fbf468cf394934ae40fc5de62a1e599133f0bb40c14fa2dceb52eee8e860", 6,
        "SPAM on a shelf, AustinNeil, CC BY 4.0",
    ),
    (
        "dev-salt.png", "c/c1/Salzregal.jpg",
        "939fa34f683b16c759b60677d9bff70837c4c1c2f4694038394c43a27f7bd21f",
        (3024, 4032), (517, 2007, 1794, 2287),
        "79aa742daf4d794e59ca5aedc5c5b44985fe283d70c34dc86fb5459618db9789", 13,
        "Salzregal, Michael Weinold, CC BY 4.0",
    ),
    (
        "dev-empty.png", "d/d2/Empty_Shelves_Moscow_2022.jpg",
        "74ec5c19d5ac6eb56f39aab1428090676b0866636db7b74f7c751f5cd7c31785",
        (6065, 4549), (1343, 606, 2760, 2748),
        "038dc6f05b3172acd86d7056895c45181e98e4cde3ba20f3fdf9dea9cb08f16e", 0,
        "Empty Shelves Moscow 2022, Adzhanoev, CC0 1.0",
    ),
)

ADJACENT_CONTROLS = (
    (
        "dev-fruit-stack.png", "2/28/Cut_fruit_in_packages_on_a_shelf.jpg",
        "92cc0360edd6cf076ba149b501b8e1913e588e89f2bc978c41ea55a8d59cac39",
        (3264, 2448), (1160, 595, 2180, 1790),
        "00912842a7dd4676c86b9f7fb872e88f8431fdfdfd1c5046b1c1e79de0e6f322", 2,
        "Cut fruit in packages on a shelf, Ser Amantio di Nicolao, CC0 1.0",
    ),
    (
        "dev-juice-pair.png", "2/27/Bottles_and_cans_on_a_shelf.jpg",
        "fa039eb68dd5b03a7d34e0b817e87267405cd52e56ac43e52d181545c42b00e6",
        (1560, 2336), (193, 292, 596, 1210),
        "0432eebd08a18f005773a532602f5da750437c81fbf9bc98ce53a6891fd8b207", 2,
        "Bottles and cans on a shelf, www.Pixel.la Free Stock Photos, CC0 1.0",
    ),
)


def prepare(out, fixtures=FIXTURES):
    out.mkdir(parents=True, exist_ok=True)
    credits = []
    for name, wiki_path, sha, dimensions, roi, rgb_sha, count, credit in fixtures:
        src = "https://upload.wikimedia.org/wikipedia/commons/" + wiki_path
        request = Request(src, headers={
            "User-Agent": "ShelfPulseAI-QA/1.0 (https://github.com/tahadeab-ai/shelf-pulse-ai)"
        })
        with urlopen(request, timeout=40) as response:
            if not response.geturl().startswith("https://upload.wikimedia.org/"):
                raise ValueError(f"{name}: unexpected source origin")
            data = response.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES or hashlib.sha256(data).hexdigest() != sha:
            raise ValueError(f"{name}: unexpected original bytes")
        with Image.open(BytesIO(data)) as original:
            image = ImageOps.exif_transpose(original).convert("RGB")
            if image.size != dimensions:
                raise ValueError(f"{name}: unexpected source dimensions {image.size}")
            crop = image.crop(roi)
        if hashlib.sha256(crop.tobytes()).hexdigest() != rgb_sha:
            raise ValueError(f"{name}: wrong locked RGB bytes")
        crop.info.clear()
        with (out / name).open("xb") as target:
            crop.save(target, format="PNG")
        page = "https://commons.wikimedia.org/wiki/File:" + wiki_path.rsplit("/", 1)[1]
        license_url = ("https://creativecommons.org/licenses/by/4.0/" if "CC BY" in credit
                       else "https://creativecommons.org/publicdomain/zero/1.0/")
        change = ('converted to metadata-free RGB PNG' if count is None
                  else 'cropped and converted to PNG')
        credits.append(f"{name}: {credit} ({license_url}), {page}; {change}.")
        scope = 'localization only; no full count' if count is None else f'expected={count}'
        print(f"{name} {crop.width}x{crop.height} {scope}")
    with (out / "dev-photo-attribution.txt").open("x", encoding="utf-8") as target:
        target.write("\n".join(credits) + "\n")


def tagged_empty_fixture():
    manifest = Path(__file__).with_name("development_empty_price_tag_reference.json")
    data = json.loads(manifest.read_text(encoding="utf-8"))
    origin = "https://upload.wikimedia.org/wikipedia/commons/"
    assert data["download"].startswith(origin)
    assert data["usage"] == "development_only" and data["license"] == "CC0-1.0"
    assert data["manual_visible_facings"] == 0
    return ((
        "dev-empty-price-tag.png", data["download"][len(origin):],
        data["original_sha256"], tuple(data["oriented_size"]),
        tuple(data["crop_oriented_xyxy"]), data["rgb_sha256"], 0,
        f'Empty peanut butter shelves, {data["source_credit"]}, CC0 1.0',
    ),)

def small_cartons_fixture():
    manifest = Path(__file__).with_name("development_small_cartons_reference.json")
    data = json.loads(manifest.read_text(encoding="utf-8"))
    origin = "https://upload.wikimedia.org/wikipedia/commons/"
    w, h = data["oriented_size"]
    if (not data["download"].startswith(origin)
            or data["usage"] != "development_positive_localization_only"
            or data["license"] != "CC-BY-4.0"
            or len(data["target_boxes_xyxy"]) != 2
            or not all(0 <= x1 < x2 <= w and 0 <= y1 < y2 <= h
                       for x1, y1, x2, y2 in data["target_boxes_xyxy"])):
        raise ValueError("Invalid locked carton reference")
    return manifest, ((
        "dev-small-cartons.png", data["download"][len(origin):], data["original_sha256"],
        (w, h), (0, 0, w, h), data["rgb_sha256"], None,
        f'Store shelves, {data["author"]}, CC BY 4.0',
    ),)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--adjacent-controls", action="store_true")
    group.add_argument("--tagged-empty-only", action="store_true")
    group.add_argument("--small-cartons-only", action="store_true")
    args = parser.parse_args()
    if args.small_cartons_only:
        manifest, fixtures = small_cartons_fixture()
        prepare(args.out, fixtures)
        (args.out / manifest.name).write_bytes(manifest.read_bytes())
        raise SystemExit(0)
    fixtures = tagged_empty_fixture() if args.tagged_empty_only else (
        ADJACENT_CONTROLS if args.adjacent_controls else FIXTURES
    )
    prepare(args.out, fixtures)
    if args.tagged_empty_only:
        manifest = Path(__file__).with_name("development_empty_price_tag_reference.json")
        data = json.loads(manifest.read_text(encoding="utf-8"))
        x1, y1, x2, y2 = data["tag_roi_in_crop_xyxy"]
        w, h = data["size"]
        assert 0 <= x1 < x2 <= w and 0 <= y1 < y2 <= h
        (args.out / "dev-empty-price-tag-reference.json").write_text(
            manifest.read_text(encoding="utf-8"), encoding="utf-8"
        )
