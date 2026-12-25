#!/usr/bin/env python3
"""Materialize only the exact approved maple demo crop, in CI scratch."""
import hashlib
import io
import json
import pathlib
import sys
import urllib.parse
import urllib.request
from PIL import Image, ImageOps, __version__
if not __debug__:
    raise RuntimeError("Never disable the provenance assertions")
assert __version__ == "13.0.0"
Image.MAX_IMAGE_PIXELS = 25_000_000

lock_path = pathlib.Path(__file__).with_name("public_demo_lock.json")
lock = json.loads(lock_path.read_text(encoding="utf-8"))
assert lock["schemaVersion"] == 1
assert [x["id"] for x in lock["cases"]] == ["detergent-sparse", "maple-frontages"]
assert sum(x["originalBytes"] for x in lock["cases"]) == 6352517
out = pathlib.Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=False)
selected = [x for x in lock["cases"] if x["id"] == "maple-frontages"]
assert len(selected) == 1
for item in selected:
    url = item["originalUrl"]
    parsed = urllib.parse.urlparse(url)
    assert parsed.scheme == "https" and parsed.hostname == "upload.wikimedia.org"
    assert parsed.netloc == "upload.wikimedia.org" and not parsed.query and not parsed.fragment
    assert parsed.path.startswith("/wikipedia/commons/") and item["license"] == "CC BY-SA 4.0"
    size = item["originalBytes"]
    assert 0 < size <= 4_000_000
    req = urllib.request.Request(url, headers={"User-Agent": "ShelfPulse public demonstration provenance audit (read-only)"})
    with urllib.request.urlopen(req, timeout=30) as response:
        assert response.status == 200 and response.geturl() == url, "Unexpected original response or redirect"
        raw = response.read(size + 1)
    assert len(raw) == size and hashlib.sha1(raw).hexdigest() == item["originalSha1"]
    assert hashlib.sha256(raw).hexdigest() == item["originalSha256"]
    with Image.open(io.BytesIO(raw)) as opened:
        assert opened.format == "JPEG"
        image = ImageOps.exif_transpose(opened).convert("RGB")
    assert image.size == (item["sourceWidth"], item["sourceHeight"])
    assert hashlib.sha256(image.tobytes()).hexdigest() == item["sourceRgbSha256"]
    x1, y1, x2, y2 = item["cropXYXY"]
    assert 0 <= x1 < x2 <= image.width and 0 <= y1 < y2 <= image.height
    crop = image.crop((x1, y1, x2, y2))
    assert crop.size == (item["width"], item["height"]) and max(crop.size) <= 2048
    assert hashlib.sha256(crop.tobytes()).hexdigest() == item["rgbSha256"]
    assert len(item["approxBoxesXYXY"]) == item["referenceCompleteFrontageCount"]
    for a, b, c, d in item["approxBoxesXYXY"]:
        assert 0 <= a < c <= crop.width and 0 <= b < d <= crop.height
    buf = io.BytesIO()
    crop.save(buf, format="PNG", optimize=False)
    png = buf.getvalue()
    assert 0 < len(png) <= 4 * 1024 * 1024
    assert hashlib.sha256(png).hexdigest() == item["pngSha256"]
    path = out / (item["id"] + ".png")
    with path.open("xb") as dest:
        dest.write(png)
    print("PUBLIC_DEMO_INPUT_VERIFIED", item["id"], crop.size, item["rgbSha256"])
    image.close()
    crop.close()
print("One pinned maple demo input regenerated; no inference or upload")
