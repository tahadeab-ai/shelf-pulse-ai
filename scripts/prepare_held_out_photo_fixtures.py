#!/usr/bin/env python3
"""Materialize two manually annotated CC0 fixtures for the Android photo smoke."""
import argparse
import hashlib
from io import BytesIO
from pathlib import Path
from urllib.request import Request, urlopen

from PIL import Image, ImageOps


MAX_BYTES = 14_000_000
# Crop bounds are half-open in EXIF-normalized source pixels. Expected facings
# are counted before inference, including only facing centers inside the crop.
FIXTURES = (
    (
        "public-beans-dense.png",
        "https://upload.wikimedia.org/wikipedia/commons/f/fb/Canned_Beans_on_Grocery_Shelf.jpg",
        "7eef28bcf94b5d75caeb00699c90725bbe2588f413642a48f2594c601898fd7d",
        (4032, 3024), (1329, 644, 2386, 1259),
        "1ea5948e4fa19215794b8af44da52721c0c477a7bdcf300ce6331e04c044f8db",
        10,  # Born to Barnacle, CC0: two rows of five.
    ),
    (
        "public-nofrills-empty.png",
        "https://upload.wikimedia.org/wikipedia/commons/1/19/EmptyShelvesNoFrillsCOVID19.jpg",
        "73baf686788719d1dd74fc2711dcfc3b06c005241266eee979b9a36ded6b4392",
        (4928, 3264), (2159, 845, 3215, 1450),
        "905b302e4c141e23650e75b5e04fd54937b3eb452699fccffde0602bc2bedcf4",
        0,  # Raysonho, CC0: this crop is empty; the full photograph is not.
    ),
)


def prepare(out: Path) -> None:
    out.mkdir(parents=True, exist_ok=True)
    for name, url, original_digest, size, roi, pixels_digest, expected in FIXTURES:
        request = Request(url, headers={"User-Agent": "ShelfPulse-AI/1.0 (public photo fixture QA)"})
        with urlopen(request, timeout=35) as response:
            source = response.read(MAX_BYTES + 1)
        if len(source) > MAX_BYTES or hashlib.sha256(source).hexdigest() != original_digest:
            raise ValueError(f"{name}: unexpected original bytes")
        with Image.open(BytesIO(source)) as decoded:
            image = ImageOps.exif_transpose(decoded).convert("RGB")
            if image.size != size:
                raise ValueError(f"{name}: unexpected frame dimensions")
            crop = image.crop(roi)
            if hashlib.sha256(crop.tobytes()).hexdigest() != pixels_digest:
                raise ValueError(f"{name}: crop pixels do not match the locked fixture")
            # Do not carry decoded metadata into the test APK asset.
            crop.info.clear()
            with (out / name).open("xb") as dest:
                crop.save(dest, format="PNG", compress_level=6)
        print(f"{name}: {crop.width}x{crop.height}, locked reference={expected}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    prepare(parser.parse_args().out)
