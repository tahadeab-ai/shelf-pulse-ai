"""Execute the frozen bottle smoke on CPU using local, verified safetensors."""
import argparse
import hashlib
import json
import platform
import time
from pathlib import Path


MODEL_REV = "9f201577d9415f0378084748d27e68586e6b3600"
WEIGHTS_SHA = "497b1dbcc8f9d115b806fb82d140d7e22e5b5c3fba45abefef39dd4f99c1f737"
CONFIG_SHA = "bee6f42c3ab26f9c11064a72080d87c6298d7b7fa0b49c0403ddb4db22020071"
PROCESSOR_SHA = "d7a4562ce4ebbbba4904e82edcb415f3f7637c0b9e98752d2cbc6a06bdf25740"
LOCK_SHA = "2662223f7626b93d5f4e7118d2656d51696a5b2279eea5a279c83dc6bb3c521a"
BOTTLE = 44
THRESHOLD = 0.5


def file_sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def roi_xyxy(cxcywh, width, height):
    from math import isfinite
    if len(cxcywh) != 4 or not all(isfinite(x) for x in cxcywh):
        raise ValueError("Non-finite RF-DETR box")
    x, y, w, h = cxcywh
    if w <= 0 or h <= 0:
        raise ValueError("Degenerate RF-DETR output")
    return (
        min(width, max(0, (x - w / 2) * width)),
        min(height, max(0, (y - h / 2) * height)),
        min(width, max(0, (x + w / 2) * width)),
        min(height, max(0, (y + h / 2) * height)),
    )



def check_cases(data, root):
    from PIL import Image
    n = len(data["cases"])
    if n != 5 or len({row["id"] for row in data["cases"]}) != n:
        raise ValueError("Expected five distinct locked cases")
    ready = []
    for row in data["cases"]:
        path = root / row["file"]
        if path.parent != root or path.is_symlink():
            raise ValueError("Invalid fixture path")
        with Image.open(path, formats=["PNG"]) as im:
            rgb = im.convert("RGB")
        if list(rgb.size) != row["dimensions"] or hashlib.sha256(rgb.tobytes()).hexdigest() != row["rgb_sha"]:
            raise ValueError("Decoded fixture mismatch")
        ready.append((row, rgb))
    return ready


def select_queries(scores, boxes, category_ids, threshold, width, height):
    from math import isfinite
    (cls,) = category_ids
    out = []
    for query, (row, box) in enumerate(zip(scores, boxes, strict=True)):
        score = row[cls]
        if not isfinite(score) or not 0 <= score <= 1:
            raise ValueError("Invalid score")
        if score > threshold and 0 <= box[0] < box[2] <= width and 0 <= box[1] < box[3] <= height:
            out.append((query, cls, score, box))
    return out


def main():
    from PIL import Image
    import importlib.metadata

    ap = argparse.ArgumentParser()
    ap.add_argument("fixture_root", type=Path)
    ap.add_argument("model_directory", type=Path, nargs="?")
    opt = ap.parse_args()
    root = opt.fixture_root
    lock_path = Path(__file__).with_name("bottle-diagnostic-rgb-lock.json")
    if file_sha(lock_path) != LOCK_SHA:
        raise SystemExit("Unexpected bottle diagnostic lock")
    lock = json.loads(lock_path.read_text())
    cases = check_cases(lock, root)
    if opt.model_directory is None:
        print(f"Verified {len(cases)} locked diagnostic inputs, no inference")
        return
    import torch
    import transformers
    from transformers import AutoImageProcessor, AutoModelForObjectDetection
    m = opt.model_directory
    cfg_sha = file_sha(m / "config.json")
    proc_sha = file_sha(m / "preprocessor_config.json")
    if (cfg_sha, proc_sha) != (CONFIG_SHA, PROCESSOR_SHA):
        raise SystemExit("Unexpected RF-DETR config or preprocessor")
    if file_sha(m / "model.safetensors") != WEIGHTS_SHA:
        raise SystemExit("Unexpected RF-DETR safetensors")
    if torch.version.cuda is not None or transformers.__version__ != "5.9.0" or json.loads((m / "config.json").read_text())["id2label"][str(BOTTLE)] != "bottle":
        raise SystemExit("Unexpected library version or label mapping")
    torch.set_num_threads(1)
    torch.set_num_interop_threads(1)
    kwargs = {"trust_remote_code": False, "local_files_only": True}
    processor = AutoImageProcessor.from_pretrained(m, **kwargs)
    if processor.size != {"height": 384, "width": 384}:
        raise SystemExit("Unexpected RF-DETR processor dimensions")
    model, loading_info = AutoModelForObjectDetection.from_pretrained(
        m, use_safetensors=True, output_loading_info=True, **kwargs
    )
    for key in ("missing_keys", "mismatched_keys", "error_msgs"):
        if loading_info.get(key):
            raise ValueError(f"Frozen checkpoint is not fully loaded: {key}")
    model = model.to("cpu").eval()
    out = []
    def predict(rgb):
        inputs = processor(images=rgb, return_tensors="pt")
        return model(**inputs)

    with torch.inference_mode():
        predict(Image.new("RGB", (384, 384)))
        for case, rgb in cases:
            w, h = case["dimensions"]
            t = time.perf_counter()
            p = predict(rgb)
            ms = round((time.perf_counter() - t) * 1000, 3)
            if p.logits.ndim != 3 or tuple(p.logits.shape[:2]) != (1, 300) or tuple(p.pred_boxes.shape) != (1, 300, 4):
                raise ValueError("Unexpected RF-DETR output tensor layout")
            scores = p.logits.float().sigmoid().squeeze(0).tolist()
            boxes = [roi_xyxy(b, w, h) for b in p.pred_boxes.float().squeeze(0).tolist()]
            dets = select_queries(scores=scores, boxes=boxes, category_ids=[BOTTLE], threshold=THRESHOLD, width=w, height=h)
            out.append({"id": case["id"], "rgb_sha": case["rgb_sha"], "width": w, "height": h,
                        "prep_forward_ms": ms,
                        "detections": [{"query": q, "class_id": c, "score": s, "xyxy": box}
                                       for (q, c, s, box) in dets]})
    print("SHELFPULSE_RFDETR_BOTTLE_REPORT=" + json.dumps({"engine": "RF-DETR Nano", "model_revision_expected": MODEL_REV,
                      "weights_sha256": WEIGHTS_SHA, "config_sha256": cfg_sha,
                      "preprocessor_sha256": proc_sha, "lock_sha256": LOCK_SHA,
                      "selection": "one bottle probability per query; strict > 0.5",
                      "versions": {name: importlib.metadata.version(name) for name in
                                   ("torch", "torchvision", "transformers", "safetensors", "Pillow")},
                      "cpu_threads": 1, "host": platform.platform(), "cases": out},
                     separators=(",", ":"), sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
