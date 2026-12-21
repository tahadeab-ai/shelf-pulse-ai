"""Stage exact RGB fixtures from two independently captured Wikimedia photos."""
import argparse
import io
import json
from pathlib import Path

from PIL import Image, ImageOps

from stage_bottle_diagnostic import fetch_original, require, sha


def stage(lock, destination, offline_sources=None):
    raw_lock = lock.read_bytes()
    require(sha(raw_lock) == "ac579881a58a66f6d079c87cb9c36745cc5ed538446939aee93310c3b1abe206", "Unexpected independent lock")
    cases = json.loads(raw_lock)["cases"]
    require(len(cases) == 2 and len({row["id"] for row in cases}) == 2, "Unexpected case set")
    destination.mkdir(parents=True, exist_ok=False)
    for row in cases:
        filename = Path(row["file"])
        require(filename.name == row["file"] and filename.suffix == ".png", "Invalid fixture path")
        if offline_sources is None:
            raw = fetch_original(row["url"], row["size"], row["raw_sha"])
        else:
            name = "woolworths.jpg" if row["id"].startswith("woolworths") else "pellworm.jpg"
            raw = (offline_sources / name).read_bytes()
            require(len(raw) == row["size"] and sha(raw) == row["raw_sha"], "Offline original differs")
        with Image.open(io.BytesIO(raw), formats=["JPEG"]) as source:
            im = ImageOps.exif_transpose(source).convert("RGB").crop(tuple(row["crop"]))
        require(list(im.size) == row["dimensions"] and sha(im.tobytes()) == row["rgb_sha"], f"RGB mismatch: {filename}")
        Image.frombytes("RGB", im.size, im.tobytes()).save(destination / filename, format="PNG")
        print(f"Verified decoded fixture {filename}", flush=True)
    (destination / "bottle-diagnostic-rgb-lock.json").write_bytes(raw_lock)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("lock", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--offline-sources", type=Path)
    args = parser.parse_args()
    stage(args.lock, args.destination, args.offline_sources)
