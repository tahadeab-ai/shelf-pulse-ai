"""Exercise the one-class RF-DETR data/training path on synthetic fixtures only."""
import argparse
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import re
import tempfile

MODEL_REV = "9f201577d9415f0378084748d27e68586e6b3600"
DIGESTS = {
    "config.json": "bee6f42c3ab26f9c11064a72080d87c6298d7b7fa0b49c0403ddb4db22020071",
    "preprocessor_config.json": "d7a4562ce4ebbbba4904e82edcb415f3f7637c0b9e98752d2cbc6a06bdf25740",
    "model.safetensors": "497b1dbcc8f9d115b806fb82d140d7e22e5b5c3fba45abefef39dd4f99c1f737",
}
CLASS_HEAD = re.compile(r"(?:class_embed|model\.enc_out_class_embed\.\d+)\.(?:weight|bias)")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def fixtures():
    from PIL import Image, ImageDraw

    dense = Image.new("RGB", (384, 384), (18, 28, 38))
    draw = ImageDraw.Draw(dense)
    boxes = []
    for row in range(10):
        for col in range(13):
            x, y, w, h = 6 + 28 * col, 5 + 36 * row, 21, 26
            boxes.append({"bbox": [x, y, w, h], "category_id": 0, "area": w * h, "iscrowd": 0})
            draw.rectangle((x, y, x + w - 1, y + h - 1), fill=(90 + row * 8, 140, 80 + col * 8))
    empty = Image.new("RGB", (384, 384), (48, 52, 60))
    return (dense, {"image_id": 1, "annotations": boxes}), (empty, {"image_id": 2, "annotations": []})


def verified_sources(directory):
    for name, expected in DIGESTS.items():
        with (directory / name).open("rb") as f:
            require(hashlib.file_digest(f, "sha256").hexdigest() == expected, f"Unexpected digest: {name}")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("model_directory", type=Path)
    opt = ap.parse_args()
    verified_sources(opt.model_directory)
    import torch
    from transformers import RfDetrForObjectDetection, RfDetrImageProcessor

    torch.set_num_threads(2)
    torch.manual_seed(13)
    source = RfDetrForObjectDetection.from_pretrained(
        opt.model_directory, local_files_only=True, use_safetensors=True
    )
    processor = RfDetrImageProcessor.from_pretrained(opt.model_directory, local_files_only=True)
    cfg = deepcopy(source.config)
    cfg.id2label = {0: "package_facing"}
    cfg.label2id = {"package_facing": 0}
    model = RfDetrForObjectDetection(cfg)
    src = source.state_dict()
    dst = model.state_dict()
    require(src.keys() == dst.keys(), "Unexpected pretrained-to-one-class key difference")
    changed = {name for name in src if src[name].shape != dst[name].shape}
    heads = {name for name in dst if CLASS_HEAD.fullmatch(name)}
    expected_heads = {"class_embed.weight", "class_embed.bias"}
    expected_heads.update(
        f"model.enc_out_class_embed.{i}.{kind}"
        for i in range(len(model.model.enc_out_class_embed)) for kind in ("weight", "bias")
    )
    require(changed == heads == expected_heads, f"Unexpected class-head shape differences: {sorted(changed)}")
    missing, unexpected = model.load_state_dict({k: v for k, v in src.items() if k not in changed}, strict=False)
    require(set(missing) == heads and not unexpected, "Non-head weight mismatch")
    del source, src, dst
    # The pinned RF-DETR encoder exposes DINOv2 as .backbone and a separate
    # scale projector; its upstream freeze_backbone() targets a missing .model.
    encoder = model.model.backbone
    backbone = encoder.backbone
    projector = tuple(encoder.projector.parameters())
    backbone_parameters = tuple(backbone.parameters())
    backbone.requires_grad_(False)
    require(backbone_parameters and all(not p.requires_grad for p in backbone_parameters),
            "DINOv2 backbone not frozen")
    require(projector and all(p.requires_grad for p in projector), "Projector not trainable")
    require(model.class_embed.weight.requires_grad, "Class head not trainable")
    dense, empty = fixtures()

    def batch(*items):
        inputs = processor(
            images=[image for image, _ in items],
            annotations=[labels for _, labels in items],
            return_tensors="pt",
        )
        require(tuple(inputs["pixel_values"].shape) == (len(items), 3, 384, 384), "Unexpected input shape")
        require(tuple(inputs["pixel_mask"].shape) == (len(items), 384, 384), "Unexpected mask shape")
        for (_, annotation), processed in zip(items, inputs["labels"], strict=True):
            boxes = processed["boxes"]
            count = len(annotation["annotations"])
            require(tuple(boxes.shape) == (count, 4), f"Labels dropped or reshaped: {count}")
            require(processed["class_labels"].numel() == count, "Label count mismatch")
            require(bool((processed["class_labels"] == 0).all()), "Wrong class mapping")
            require(bool(((boxes >= 0) & (boxes <= 1)).all()), "Invalid normalized box")
        return inputs

    before = model.class_embed.weight.detach().clone()
    optimizer = torch.optim.AdamW((p for p in model.parameters() if p.requires_grad), lr=1e-4)
    model.train()
    backbone.eval()
    mixed = model(**batch(dense, empty))
    require(bool(mixed.loss.isfinite()), "Mixed batch returned nonfinite loss")
    mixed.loss.backward()
    grad = model.class_embed.weight.grad
    require(grad is not None and bool(grad.isfinite().all()) and bool(grad.ne(0).any()), "Invalid class gradient")
    optimizer.step()
    require(not torch.equal(before, model.class_embed.weight.detach()), "Class head did not update")
    mixed_loss = float(mixed.loss.detach())
    del mixed
    optimizer.zero_grad(set_to_none=True)

    with torch.no_grad():
        negative = model(**batch(empty))
        require(bool(negative.loss.isfinite()), "All-negative batch returned nonfinite loss")
        negative_loss = float(negative.loss)
        model.eval()
        probe = {k: v for k, v in batch(dense).items() if k != "labels"}
        original = model(**probe)
        require(original.logits.shape[-1] == 1, "Expected one score per query")
        with tempfile.TemporaryDirectory(prefix="shelf-rf-preflight-") as dest:
            model.save_pretrained(dest, safe_serialization=True)
            reloaded, info = RfDetrForObjectDetection.from_pretrained(
                dest, local_files_only=True, use_safetensors=True, output_loading_info=True
            )
            require(not any(info.get(k) for k in ("missing_keys", "unexpected_keys", "mismatched_keys", "error_msgs")),
                    "Saved model did not reload cleanly")
            require(reloaded.config.id2label == {0: "package_facing"}, "Unexpected reloaded class map")
            result = reloaded.eval()(**probe)
            torch.testing.assert_close(original.logits, result.logits)
            torch.testing.assert_close(original.pred_boxes, result.pred_boxes)

    print("SHELFPULSE_RF_TRAINING_PREFLIGHT " + json.dumps({
        "synthetic_only": True,
        "revision": MODEL_REV,
        "dense_labels_preserved": 130,
        "negative_labels": 0,
        "one_class_optimizer_steps": 1,
        "mixed_loss": mixed_loss,
        "all_negative_loss": negative_loss,
        "save_reload_parity": True,
        "device": "cpu",
    }, sort_keys=True))


if __name__ == "__main__":
    main()
