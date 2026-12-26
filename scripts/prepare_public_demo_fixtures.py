#!/usr/bin/env python3
"""Materialize only the two exact approved public demo crops, in CI scratch."""
import hashlib
import io
import json
import pathlib
import sys
import struct
import urllib.parse
import urllib.request
from PIL import Image, ImageCms, ImageOps, __version__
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
for item in lock["cases"]:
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
    if item["id"] == "maple-frontages":
        # The previous crop retained an iCCP Display P3 profile; Android getPixels
        # reports sRGB, not raw profiled samples. Verify the exact old variant,
        # then rebuild the same RGB bytes without profile or ancillary metadata.
        icc = crop.info["icc_profile"]
        assert len(icc) == item["originalIccProfile"]["bytes"]
        assert hashlib.sha256(icc).hexdigest() == item["originalIccProfile"]["sha256"]
        assert ImageCms.getProfileName(ImageCms.ImageCmsProfile(io.BytesIO(icc))).strip() == item["originalIccProfile"]["name"]
        legacy = io.BytesIO()
        crop.save(legacy, format="PNG", optimize=False)
        assert hashlib.sha256(legacy.getvalue()).hexdigest() == item["legacyProfiledPngSha256"]
        canonical = Image.frombytes("RGB", crop.size, crop.tobytes())
        assert not canonical.info and hashlib.sha256(canonical.tobytes()).hexdigest() == item["rgbSha256"]
        buf = io.BytesIO()
        canonical.save(buf, format="PNG", optimize=False)
        png = buf.getvalue()
        # Strict metadata-free check: only IHDR, IDAT(s), IEND; no ICC, gamma, EXIF, etc.
        assert png.startswith(b"\x89PNG\r\n\x1a\n")
        offset = 8
        chunks = []
        while offset < len(png):
            length = struct.unpack_from(">I", png, offset)[0]
            chunks.append(png[offset + 4:offset + 8])
            offset += length + 12
        assert offset == len(png) and len(chunks) >= 3
        assert chunks[0] == b"IHDR" and chunks[-1] == b"IEND" and set(chunks[1:-1]) == {b"IDAT"}
        assert len(png) == item["pngBytes"]
        with Image.open(io.BytesIO(png)) as decoded:
            assert decoded.mode == "RGB" and decoded.size == crop.size and not decoded.info
            assert hashlib.sha256(decoded.tobytes()).hexdigest() == item["rgbSha256"]
        canonical.close()
        print("PUBLIC_DEMO_CANONICAL_RGB_VARIANT", item["id"], item["legacyProfiledPngSha256"], item["pngSha256"], item["originalIccProfile"]["name"], item["originalIccProfile"]["sha256"])
    else:
        # Preserve the already verified detergent PNG and exact decoded samples.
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
print("Two pinned public demo inputs regenerated; no inference or upload")
