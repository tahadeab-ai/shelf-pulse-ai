"""Stage only licensed public originals for the isolated ShelfPulse bottle diagnostic."""
import argparse
import hashlib
import io
import json
import re
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath

from PIL import Image, ImageOps

ARCHIVE = ("https://huggingface.co/datasets/shelfwise-by-form/SKUs_on_shelves_PL/resolve/"
           "38c0bf53dcc6cd7c0ea18559596eec0daea38fc5/SKUs_on_shelves_PL.zip")
ARCHIVE_SIZE = 11_422_094_803
LOCK = "2662223f7626b93d5f4e7118d2656d51696a5b2279eea5a279c83dc6bb3c521a"
WENATCHEE = "https://upload.wikimedia.org/wikipedia/commons/f/f3/Wenatchee_Walmart-_Empty_shelves_because_of_COVID.jpg"
LOGAN = "https://upload.wikimedia.org/wikipedia/commons/e/e5/Walmart_%2832936438182%29.jpg"
WEN_SHA = "0af08e48c18c33681a06a1ec33a0672e8e7c1f37b2cdc98d57884fedeeae45d0"
LOG_SHA = "dd4689479eb5bec4f374b4ca2a5b2a6d530417ed3ef08e46098aaa5e0918c23a"
SKU_SHA = "c9192e3857a066ab28ce0a129d2a3c98a9f0f1dea88a2d9b4d3a0884b38881c8"
AGENT = "ShelfPulse-Model-Diagnostics/1.0 (github.com/tahadeab-ai/shelf-pulse-ai)"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


class ZipRanges(io.RawIOBase):
    def __init__(self):
        self.pos = 0
        self.used = 0

    def seekable(self):
        return True

    def readable(self):
        return True

    def tell(self):
        return self.pos

    def seek(self, offset, whence=0):
        base = (0, self.pos, ARCHIVE_SIZE)[whence]
        self.pos = base + offset
        require(0 <= self.pos <= ARCHIVE_SIZE, "Archive offset out of bounds")
        return self.pos

    def read(self, n=-1):
        n = ARCHIVE_SIZE - self.pos if n < 0 else min(n, ARCHIVE_SIZE - self.pos)
        if not n:
            return b""
        require(0 < n <= 4_000_000 and self.used + n <= 8_000_000, "Archive range exceeds byte budget")
        first, last = self.pos, self.pos + n - 1
        request = urllib.request.Request(ARCHIVE, headers={
            "Range": f"bytes={first}-{last}", "User-Agent": AGENT, "Accept-Encoding": "identity"
        })
        with urllib.request.urlopen(request, timeout=35) as resp:
            expected = f"bytes {first}-{last}/{ARCHIVE_SIZE}"
            require(resp.status == 206 and resp.headers.get("Content-Range") == expected, "Archive range not honored")
            result = resp.read(n + 1)
        require(len(result) == n, "Incomplete remote archive range")
        self.pos += n
        self.used += n
        return result


def shelfwise_image():
    with ZipRanges() as remote, zipfile.ZipFile(remote, "r") as archive:
        members = [x for x in archive.infolist()
                   if PurePosixPath(x.filename).suffix.lower() in {".jpg", ".jpeg", ".png"}
                   and re.fullmatch(r"0*8811", PurePosixPath(x.filename).stem)]
        require(len(members) == 1 and 0 < members[0].file_size <= 2_000_000, "Missing or oversized exact ShelfWise member")
        pixels = archive.read(members[0])
        require(sha(pixels) == SKU_SHA, "ShelfWise original SHA-256 mismatch")
        print(f"Verified ShelfWise 8811; downloaded {remote.used} bytes of archive", flush=True)
        return pixels


def fetch_original(url, size, expected):
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": AGENT}), timeout=40) as resp:
        require(resp.status == 200 and resp.url.startswith("https://upload.wikimedia.org/"), "Unexpected photo origin")
        data = resp.read(size + 1)
    require(len(data) == size and sha(data) == expected, "Public original photo SHA-256/size mismatch")
    return data


def make_files(root, lock_bytes):
    sources = {
        "shelfwise-8811.png": ("shelf", (579, 927, 783, 1210)),
        "wenatchee-empty-shelf.png": ("wen", (2220, 1540, 2418, 1882)),
        "wenatchee-price-sign.png": ("wen", (2470, 655, 3320, 1090)),
        "logan-empty-floral-shelf.png": ("log", (710, 1380, 2500, 2140)),
        "logan-price-sign.png": ("log", (1102, 134, 2136, 625)),
    }
    cases = json.loads(lock_bytes)["cases"]
    require({row["file"] for row in cases} == set(sources) and len(cases) == 5, "Unexpected fixture set")
    originals = {
        "shelf": shelfwise_image(),
        "wen": fetch_original(WENATCHEE, 4_151_979, WEN_SHA),
        "log": fetch_original(LOGAN, 9_305_655, LOG_SHA),
    }
    root.mkdir(parents=True, exist_ok=False)
    for row in cases:
        filename = row["file"]
        origin, crop = sources[filename]
        with Image.open(io.BytesIO(originals[origin])) as source:
            im = ImageOps.exif_transpose(source).convert("RGB").crop(crop)
        require(list(im.size) == row["dimensions"] and sha(im.tobytes()) == row["rgb_sha"],
                f"Decoded RGB or dimensions mismatch: {filename}")
        # Re-encode from RGB only, dropping file metadata and colour profiles.
        Image.frombytes("RGB", im.size, im.tobytes()).save(root / filename, format="PNG")
        print(f"Verified decoded fixture {filename}", flush=True)
    (root / "bottle-diagnostic-rgb-lock.json").write_bytes(lock_bytes)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("lock", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--probe-archive", action="store_true")
    args = parser.parse_args()
    lock = args.lock.read_bytes()
    require(sha(lock) == LOCK, "Unexpected fixture lock SHA-256")
    if args.probe_archive:
        shelfwise_image()
        return
    make_files(args.destination, lock)


if __name__ == "__main__":
    main()
