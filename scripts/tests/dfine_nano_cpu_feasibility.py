"""Isolated CPU feasibility probe; never trains, evaluates private data, or publishes.

Checkpoint: official USTC D-FINE Nano COCO only (NOT Objects365-derived).
Checkpoint-specific Apache-2.0 clarification:
https://github.com/Peterande/D-FINE/issues/357
https://huggingface.co/ustc-community/dfine-nano-coco/tree/066438d3d8f0da137a37b38fdf3368fd4afceced

The fixed one-class head is newly initialized. All inputs are procedural,
not shelf data. Successful backward and export are independent necessary
feasibility checks, not model accuracy, mobile, NCNN or release evidence.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import urllib.request

REV = "066438d3d8f0da137a37b38fdf3368fd4afceced"
BASE = f"https://huggingface.co/ustc-community/dfine-nano-coco/resolve/{REV}/"
FILES = {
    "config.json": (6557, "7edf2d96d3deb10aa4ec920be0e8e444b617454545bb58093e32bd8e2b96fa2f"),
    "preprocessor_config.json": (444, "cd38cd59999e7a95d68e487fbe5132df3d4e5c32a0836add57e6126ba0c4eaf1"),
    "model.safetensors": (15278996, "19e06bdc873da819920a8d373b879721a5b9759d822f8213220bb09abbdab58b"),
}
CAP = 300
SIZE = 640
SEED = 13
PRIOR = 0.01
SCORE_THRESHOLD = 0.5
LOGIT_ATOL = 1e-3
SCORE_ATOL = 2e-4
BOX_ATOL = 2e-4  # normalized coordinates; 0.128 px at the fixed canvas
CORNER_ATOL_PX = 0.25
CLASS_KEY = re.compile(
    r"(?:model\.decoder\.)?class_embed\.[012]\.(?:weight|bias)"
    r"|model\.enc_score_head\.(?:weight|bias)"
    r"|model\.denoising_class_embed\.weight"
)


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify_files(directory):
    require(directory.is_dir() and not directory.is_symlink(), "Invalid model directory")
    require({p.name for p in directory.iterdir()} == set(FILES), "Unexpected model directory entries")
    for name, (size, sha) in FILES.items():
        path = directory / name
        require(path.is_file() and not path.is_symlink(), f"Missing pinned file: {name}")
        require(path.stat().st_size == size and digest(path) == sha, f"Pinned content changed: {name}")
    config = json.loads((directory / "config.json").read_text())
    processor = json.loads((directory / "preprocessor_config.json").read_text())
    require(config["model_type"] == "d_fine" and config["num_queries"] == CAP, "Wrong model/query cap")
    require(config["decoder_method"] == "default" and config["decoder_layers"] == 3, "Wrong decoder")
    require(config["feat_strides"] == [16, 32] and len(config["id2label"]) == 80, "Unexpected model architecture")
    require(processor["size"] == {"width": SIZE, "height": SIZE}, "Wrong input size")
    require(processor["do_resize"] and processor["do_rescale"] and not processor["do_normalize"]
            and not processor["do_pad"], "Unexpected preprocessing")
    require(abs(processor["rescale_factor"] - 1 / 255) < 1e-12, "Wrong rescale factor")


def fetch(directory):
    directory.mkdir(parents=True, exist_ok=False)
    for name, (size, expected_sha) in FILES.items():
        request = urllib.request.Request(BASE + name, headers={"User-Agent": "ShelfPulse-DFine-Feasibility/1"})
        h = hashlib.sha256()
        total = 0
        target = directory / name
        with urllib.request.urlopen(request, timeout=35) as response, target.open("xb") as output:
            require(response.geturl().startswith("https://"), "Non-HTTPS redirect")
            while chunk := response.read(1 << 20):
                total += len(chunk)
                require(total <= size, f"Oversized file: {name}")
                h.update(chunk)
                output.write(chunk)
        require(total == size and h.hexdigest() == expected_sha, f"Digest/size mismatch: {name}")
    verify_files(directory)
    print("DFINE_PINNED_PUBLIC_COCO_FILES_VERIFIED", REV, flush=True)


def setup(directory):
    import numpy as np
    import torch
    import torchvision
    import transformers
    import scipy
    import safetensors
    from PIL import __version__ as pillow_version

    versions = {
        "torch": torch.__version__,
        "torchvision": torchvision.__version__,
        "transformers": transformers.__version__,
        "numpy": np.__version__,
        "scipy": scipy.__version__,
        "safetensors": safetensors.__version__,
        "pillow": pillow_version,
    }
    require(versions == {
        "torch": "2.11.0+cpu", "torchvision": "0.26.0+cpu",
        "transformers": "5.9.0", "numpy": "2.2.6",
        "scipy": "1.17.0", "safetensors": "0.8.0", "pillow": "12.1.1",
    }, f"Runtime versions differ: {versions}")
    require(torch.version.cuda is None and not torch.cuda.is_available(), "Not CPU-only PyTorch")
    torch.set_num_threads(2)
    torch.set_num_interop_threads(1)
    torch.manual_seed(SEED)
    verify_files(directory)
    model, info = transformers.DFineForObjectDetection.from_pretrained(
        str(directory),
        local_files_only=True,
        use_safetensors=True,
        num_labels=1,
        id2label={0: "facing"},
        label2id={"facing": 0},
        ignore_mismatched_sizes=True,
        output_loading_info=True,
        initializer_bias_prior_prob=PRIOR,
        attn_implementation="eager",
    )
    require(not info["unexpected_keys"] and not info["error_msgs"], f"Unexpected weights: {info}")
    missing = set(info["missing_keys"])
    mismatched = {item[0] for item in info["mismatched_keys"]}
    changed = missing | mismatched
    require(bool(mismatched) and all(CLASS_KEY.fullmatch(k) for k in changed),
            f"Non-class checkpoint mismatch or no resizing evidence: {info}")
    require(any("class_embed." in k and k.endswith(".weight") for k in changed)
            and "model.enc_score_head.weight" in changed, "Required class head not reinitialized")
    require(model.config.num_labels == 1 and len(model.class_embed) == 3
            and all(layer.out_features == 1 for layer in model.class_embed), "Wrong decoder class heads")
    require(model.model.enc_score_head.out_features == 1
            and model.model.denoising_class_embed.num_embeddings == 2, "Wrong encoder/denoising classes")
    require(model.config.decoder_method == "default" and model.config.num_queries == CAP, "Wrong loaded decoder")
    require(all(p.device.type == "cpu" and p.dtype == torch.float32 and torch.isfinite(p).all()
                for p in model.parameters()), "Invalid or non-CPU model parameters")
    processor = transformers.RTDetrImageProcessor.from_pretrained(str(directory), local_files_only=True)
    print("DFINE_ONE_CLASS_HEAD_VERIFIED", sorted(changed), versions, flush=True)
    return model, processor


def synthetic_image(variant):
    import numpy as np

    yy, xx = np.indices((SIZE, SIZE), dtype=np.int32)
    # Distinct RGB spatial patterns, all procedural; no filesystem images.
    return np.stack(((xx + 17 * variant) % 256,
                     (yy * 3 + 29 * variant) % 256,
                     (((xx // 41) ^ (yy // 53) ^ variant) & 1) * 223 + 16), axis=-1).astype(np.uint8)


def pixels(processor, variants):
    import numpy as np
    import torch

    rgb = [synthetic_image(i) for i in variants]
    tensor = processor(images=rgb, return_tensors="pt")["pixel_values"]
    expected = torch.from_numpy(np.stack(rgb)).permute(0, 3, 1, 2).float() / 255.0
    require(tensor.shape == expected.shape and tensor.dtype == torch.float32, "Wrong preprocessing shape")
    require(float((tensor - expected).abs().max()) <= 1e-6, "Processor is not fixed RGB /255")
    return tensor


def target(boxes):
    import torch

    labels = torch.zeros(len(boxes), dtype=torch.long)
    return {"class_labels": labels, "boxes": torch.tensor(boxes, dtype=torch.float32).reshape(-1, 4)}


def validate_targets(targets):
    import torch

    for item in targets:
        boxes, labels = item["boxes"], item["class_labels"]
        require(boxes.ndim == 2 and boxes.shape[1] == 4 and labels.shape == (len(boxes),), "Bad target shape")
        require(len(boxes) <= CAP, "D-FINE cannot match more than 300 targets per image")
        require(labels.dtype == torch.long and bool((labels == 0).all()), "Only one class allowed")
        require(bool(torch.isfinite(boxes).all()) and bool((boxes[:, 2:] > 0).all()), "Invalid boxes")
        lo, hi = boxes[:, :2] - boxes[:, 2:] * 0.5, boxes[:, :2] + boxes[:, 2:] * 0.5
        require(bool((lo >= 0).all()) and bool((hi <= 1).all()), "Non-normalized cxcywh")


def cap_fixture():
    accepted = [target([[0.5, 0.5, 0.1, 0.1]] * CAP)]
    validate_targets(accepted)
    try:
        validate_targets([target([[0.5, 0.5, 0.1, 0.1]] * (CAP + 1))])
    except RuntimeError as error:
        require(str(error).startswith("D-FINE cannot match"), "Wrong admission error")
    else:
        raise RuntimeError("300-query admission did not reject target overflow")
    print("DFINE_QUERY_CAP_GUARD_300_ACCEPTED_301_REJECTED", flush=True)


def backward_smoke(directory):
    import torch

    model, processor = setup(directory)
    cap_fixture()
    model.train()
    batch = pixels(processor, (0, 1))
    cases = (
        ("all_empty", [target([]), target([])]),
        ("mixed", [target([[0.30, 0.35, 0.18, 0.20], [0.72, 0.61, 0.12, 0.24]]), target([])]),
    )
    for name, targets in cases:
        validate_targets(targets)
        model.zero_grad(set_to_none=True)
        output = model(pixel_values=batch, labels=targets)
        require(output.loss is not None and output.loss.ndim == 0 and torch.isfinite(output.loss)
                and output.loss.requires_grad, f"Invalid loss: {name}")
        require(bool(output.loss_dict), f"No component losses: {name}")
        require(all(torch.isfinite(torch.as_tensor(v)).all() for v in output.loss_dict.values()),
                f"Non-finite loss component: {name}")
        output.loss.backward()
        grads = [p.grad for p in model.parameters() if p.grad is not None]
        head_grads = [p.grad for p in model.class_embed.parameters() if p.grad is not None]
        require(bool(grads) and all(torch.isfinite(g).all() for g in grads), f"Invalid gradients: {name}")
        require(bool(head_grads) and any(bool(g.abs().max() > 0) for g in head_grads), f"No class gradient: {name}")
        print("DFINE_BACKWARD_FINITE", name, float(output.loss.detach()), sorted(output.loss_dict), flush=True)
        del output, grads, head_grads
    # Deliberately no optimizer, update, checkpoint or evaluation dataset.
    print("DFINE_SYNTHETIC_BACKWARD_ONLY_PASSED", flush=True)


def frozen_backbone_smoke(directory):
    """Prove upstream loader's native constants and exact V10-style gradient scope."""
    import torch

    model, processor = setup(directory)
    cap_fixture()
    names = dict(model.named_parameters())
    loaded_frozen = {n for n, p in names.items() if not p.requires_grad}
    constants = {"model.decoder.reg_scale": model.config.reg_scale,
                 "model.decoder.up": model.config.up}
    backbone_names = {n for n in names if n.startswith("model.backbone.")}
    require(backbone_names and set(constants).issubset(names), "Unexpected D-FINE parameter layout")
    expected_frozen = backbone_names | set(constants)
    print("DFINE_LOADED_FROZEN_PARAMETERS",
          [(n, tuple(names[n].shape), names[n].numel()) for n in sorted(loaded_frozen)], flush=True)
    print("DFINE_LOADED_NATIVE_CONSTANTS",
          {n: {"shape": tuple(names[n].shape), "dtype": str(names[n].dtype),
               "requires_grad": names[n].requires_grad, "loaded_value": names[n].detach().tolist(),
               "config_value": float(v)} for n, v in constants.items()}, flush=True)
    require(loaded_frozen <= expected_frozen, f"Unexpected previously frozen parameters: {loaded_frozen - expected_frozen}")
    # Transformers 5.9.0 core_model_loading.set_param_for_module wraps loaded
    # floating tensors with requires_grad=True, even when the architecture
    # declared them false. Verify the exact upstream scalar values, preserving
    # their loaded contents and restoring only the documented nontrainability.
    constant_values = {}
    for n, value in constants.items():
        p = names[n]
        require(p.shape == (1,) and p.dtype == torch.float32
                and torch.equal(p.detach(), torch.full_like(p, float(value))),
                f"Native constant differs from pinned config: {n}")
        constant_values[n] = p.detach().clone()
        p.requires_grad_(False)
    backbone = model.model.backbone
    backbone.requires_grad_(False)
    model.train()
    backbone.eval()
    frozen = {n: p for n, p in names.items() if not p.requires_grad}
    trainable = {n: p for n, p in names.items() if p.requires_grad}
    require(set(frozen) == expected_frozen, f"Wrong final frozen set: {set(frozen) ^ expected_frozen}")
    require(all(p.requires_grad for p in model.model.encoder_input_proj.parameters())
            and all(p.requires_grad or n in constants for n, p in names.items()
                    if n.startswith("model.decoder.")), "Learned decoder/projection frozen")
    heads = {n for n in trainable if CLASS_KEY.fullmatch(n)}
    require(bool(heads) and heads < set(trainable), "Missing trainable heads or non-heads")
    counts = {"all": sum(p.numel() for p in names.values()),
              "trainable": sum(p.numel() for p in trainable.values()),
              "frozen": sum(p.numel() for p in frozen.values()),
              "backbone": sum(names[n].numel() for n in backbone_names),
              "intrinsic_constants": sum(names[n].numel() for n in constants)}
    print("DFINE_EXACT_FROZEN_SCOPE_VERIFIED", counts, sorted(constants), flush=True)
    frozen_snapshot = {n: v.detach().clone() for n, v in backbone.state_dict().items()}
    batch = pixels(processor, (0, 1))
    cases = (("all_empty", [target([]), target([])]),
             ("mixed", [target([[0.30, 0.35, 0.18, 0.20],
                                [0.72, 0.61, 0.12, 0.24]]), target([])]))
    for label, pair in cases:
        model.zero_grad(set_to_none=True)
        losses = []
        for index, item in enumerate(pair):
            validate_targets([item])
            out = model(pixel_values=batch[index:index + 1], labels=[item])
            require(out.loss is not None and out.loss.ndim == 0 and out.loss.requires_grad
                    and torch.isfinite(out.loss) and bool(out.loss_dict)
                    and all(torch.isfinite(torch.as_tensor(v)).all() for v in out.loss_dict.values()),
                    f"Invalid singleton loss: {label}/{index}")
            losses.append(float(out.loss.detach()))
            (out.loss / len(pair)).backward()
            del out
        require(all(p.grad is None for p in frozen.values()), "Frozen gradient appeared")
        require(all(torch.isfinite(p.grad).all() for p in trainable.values() if p.grad is not None),
                "Nonfinite accumulated gradient")
        nonzero = {n for n, p in trainable.items() if p.grad is not None and bool(p.grad.ne(0).any())}
        require(nonzero & heads and nonzero - heads, "No class/non-head accumulated gradient")
        require(any(p.grad is not None and bool(p.grad.ne(0).any()) for p in model.class_embed.parameters()),
                "No decoder class gradient")
        require(all(torch.equal(v, backbone.state_dict()[n]) for n, v in frozen_snapshot.items()),
                "Frozen backbone contents changed")
        require(all(torch.equal(v, names[n]) for n, v in constant_values.items()), "Native constant changed")
        print("DFINE_FROZEN_SINGLETON_PAIR_FINITE", label, losses, len(nonzero), flush=True)
    print("DFINE_FROZEN_SCOPE_AND_ACCUMULATION_PASSED", flush=True)


def check_outputs(logits, boxes):
    import numpy as np

    require(logits.shape == (1, CAP, 1) and boxes.shape == (1, CAP, 4), "Wrong fixed raw output shape")
    require(logits.dtype == np.float32 and boxes.dtype == np.float32, "Wrong raw output dtype")
    require(np.isfinite(logits).all() and np.isfinite(boxes).all(), "Non-finite output")
    # The underlying decoder may produce slightly outside [0, 1]; compare raw values
    # and actual un-clipped processor coordinates, rather than masking discrepancies.


def parity(processor, reference, candidate, variant, stage="ORT_CPU"):
    import numpy as np
    import torch
    from types import SimpleNamespace

    rt_logits, rt_boxes = reference
    on_logits, on_boxes = candidate
    check_outputs(rt_logits, rt_boxes)
    check_outputs(on_logits, on_boxes)
    logit_error = float(np.max(np.abs(rt_logits - on_logits)))
    box_error = float(np.max(np.abs(rt_boxes - on_boxes)))
    rt_s, on_s = [torch.sigmoid(torch.from_numpy(a)).numpy() for a in (rt_logits, on_logits)]
    score_error = float(np.max(np.abs(rt_s - on_s)))
    require(logit_error <= LOGIT_ATOL and box_error <= BOX_ATOL and score_error <= SCORE_ATOL,
            f"Raw parity failed variant={variant}: logits={logit_error}, boxes={box_error}, scores={score_error}")
    rt_mask, on_mask = rt_s > SCORE_THRESHOLD, on_s > SCORE_THRESHOLD
    require(np.array_equal(rt_mask, on_mask), "One-class threshold admission differs")
    # Compare the official processor's all-query coordinates (threshold=-1).
    # It ranks by score, so compare coordinates per original query index by
    # scattering the known one-class query sort indices back to query order.
    official = []
    for logits, boxes in (reference, candidate):
        logits_t, boxes_t = torch.from_numpy(logits), torch.from_numpy(boxes)
        values, order = torch.topk(logits_t.sigmoid().flatten(1), CAP, dim=1)
        req = SimpleNamespace(logits=logits_t, pred_boxes=boxes_t)
        result = processor.post_process_object_detection(req, threshold=-1.0, target_sizes=[(SIZE, SIZE)])[0]
        require(len(result["scores"]) == CAP and bool((result["labels"] == 0).all()), "Lost query in processor")
        require(torch.equal(result["scores"], values[0]), "Official processor ranking differs")
        restored = torch.empty_like(result["boxes"])
        restored[order[0]] = result["boxes"]
        official.append(restored.numpy())
    corner_error = float(np.max(np.abs(official[0] - official[1])))
    require(corner_error <= CORNER_ATOL_PX, f"Postprocessed coordinate parity failed: {corner_error}")
    print(f"DFINE_{stage}_PARITY", variant, {
        "logit_max_abs": logit_error, "score_max_abs": score_error,
        "normalized_box_max_abs": box_error, "xyxy_pixel_max_abs": corner_error,
        "admitted_at_0.5": int(rt_mask.sum()), "all_queries_compared": CAP,
    }, flush=True)


def export_smoke(directory):
    import copy
    import numpy as np
    import torch
    import onnx
    import onnxruntime as ort
    from transformers.models.d_fine.modeling_d_fine import DFineSinePositionEmbedding

    require(onnx.__version__ == "1.20.1" and ort.__version__ == "1.24.3", "Wrong ONNX/ORT versions")
    model, processor = setup(directory)  # fresh, even if backward smoke failed
    model.eval()

    class Raw(torch.nn.Module):
        def __init__(self, core):
            super().__init__()
            self.core = core

        def forward(self, pixel_values):
            result = self.core(pixel_values=pixel_values)
            return result.logits, result.pred_boxes

    wrapper = Raw(model).eval()
    export_wrapper = copy.deepcopy(wrapper).eval()
    a, b = pixels(processor, (0,)), pixels(processor, (1,))
    # ORT 1.24.3 cannot run the upstream float64 Cos(7). AIFI's positional
    # embedding depends only on the fixed feature grid/device/dtype. Preserve
    # the exact upstream eager FP32 output, not a rewritten trig approximation.
    name = "core.model.encoder.aifi.0.position_embedding"
    modules = [(n, m) for n, m in wrapper.named_modules()
               if isinstance(m, DFineSinePositionEmbedding)]
    require(len(modules) == 1 and modules[0][0] == name, "Unexpected positional module layout")
    original = modules[0][1]
    observed = []

    def capture(module, args, kwargs, output):
        require(module is original and not args and set(kwargs) == {"width", "height", "device", "dtype"},
                "Unexpected positional invocation")
        width, height = int(kwargs["width"]), int(kwargs["height"])
        require(torch.device(kwargs["device"]).type == "cpu" and kwargs["dtype"] == torch.float32,
                "Unexpected positional device/dtype")
        require(output.shape == (1, height * width, module.embed_dim)
                and output.device.type == "cpu" and output.dtype == torch.float32
                and torch.isfinite(output).all(), "Invalid original positional tensor")
        observed.append((width, height, output.detach().clone()))

    hook = original.register_forward_hook(capture, with_kwargs=True)
    references = []
    try:
        with torch.no_grad():
            for index, tensor in enumerate((a, b)):
                references.append(tuple(v.detach().cpu().numpy().copy() for v in wrapper(tensor)))
                require(len(observed) == index + 1, "Expected exactly one positional call per input")
                check_outputs(*references[-1])
    finally:
        hook.remove()
    width, height, frozen = observed[0]
    width_b, height_b, output_b = observed[1]
    require((width, height) == (width_b, height_b) and frozen.shape == output_b.shape
            and frozen.dtype == output_b.dtype and torch.equal(frozen, output_b),
            "Positional output differs between fixed-size inputs")
    require(not torch.equal(a, b), "Synthetic input variants identical")
    tensor_sha = hashlib.sha256(frozen.contiguous().numpy().tobytes()).hexdigest()
    print("DFINE_ORIGINAL_POSITION_EXACT_FIXED_GRID", width, height, tuple(frozen.shape),
          str(frozen.dtype), tensor_sha, flush=True)

    class FrozenFixedPosition(torch.nn.Module):
        def __init__(self, value):
            super().__init__()
            self.register_buffer("position", value.detach().clone())

        def forward(self, width, height, device, dtype):
            require(int(width) == expected_width and int(height) == expected_height
                    and torch.device(device).type == "cpu" and dtype == torch.float32,
                    "Fixed positional export received a different grid/device/dtype")
            return self.position

    expected_width, expected_height = width, height
    to_replace = export_wrapper.get_submodule(name)
    require(type(to_replace) is type(original) and not list(to_replace.parameters())
            and not list(to_replace.buffers()), "Unexpected learned positional state")
    replacement = FrozenFixedPosition(frozen).eval()
    export_wrapper.set_submodule(name, replacement, strict=True)
    require(wrapper.get_submodule(name) is original
            and export_wrapper.get_submodule(name) is replacement, "Export replacement scope changed")
    require(torch.equal(replacement.position, frozen), "Frozen buffer differs from original")
    with torch.no_grad():
        for variant, tensor in enumerate((a, b)):
            candidate = tuple(v.detach().cpu().numpy() for v in export_wrapper(tensor))
            parity(processor, references[variant], candidate, variant, stage="FROZEN_EAGER")
            require(all(np.array_equal(rt, fr) for rt, fr in zip(references[variant], candidate)),
                    f"Frozen eager not bit-exact to original variant={variant}")
    print("DFINE_FROZEN_EAGER_EXACT_BOTH_INPUTS", flush=True)
    with tempfile.TemporaryDirectory(prefix="dfine-cpu-probe-") as temporary:
        path = Path(temporary) / "probe.onnx"
        with torch.no_grad():
            torch.onnx.export(export_wrapper, (a,), str(path), input_names=["pixel_values"],
                              output_names=["logits", "pred_boxes"], opset_version=16,
                              dynamo=False, dynamic_axes=None, external_data=False)
        require(path.is_file() and 0 < path.stat().st_size < 128 * 1024 * 1024, "Missing/oversized export")
        graph = onnx.load(str(path), load_external_data=False)
        require(all(not t.external_data for t in graph.graph.initializer), "Unexpected external tensor data")
        require(any(v.domain in ("", "ai.onnx") and v.version == 16 for v in graph.opset_import),
                "Wrong ONNX opset")
        require(all(v.domain in ("", "ai.onnx") for v in graph.opset_import), "Non-standard ONNX op domain")
        onnx.checker.check_model(graph)
        require(not any(node.op_type in ("Cos", "Sin") for node in graph.graph.node
                        if "position_embedding" in node.name), "Positional trig survived export")
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 2
        opts.inter_op_num_threads = 1
        session = ort.InferenceSession(str(path), sess_options=opts, providers=["CPUExecutionProvider"])
        require(session.get_providers() == ["CPUExecutionProvider"], "Unverified execution provider")
        require(len(session.get_inputs()) == 1 and session.get_inputs()[0].name == "pixel_values"
                and session.get_inputs()[0].shape == [1, 3, SIZE, SIZE], "Wrong fixed ONNX input")
        require([o.name for o in session.get_outputs()] == ["logits", "pred_boxes"], "Wrong raw ONNX outputs")
        for variant, tensor in enumerate((a, b)):
            candidate = tuple(session.run(["logits", "pred_boxes"], {"pixel_values": tensor.numpy()}))
            parity(processor, references[variant], candidate, variant)
        # Temporary ONNX deleted; no artifact upload.
        print("DFINE_FIXED_ONNX_OPSET16_ORT_CPU_PARITY_PASSED", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("fetch", "backward", "export", "freeze"))
    parser.add_argument("--model-dir", required=True, type=Path)
    args = parser.parse_args()
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
    if args.mode == "fetch":
        fetch(args.model_dir)
    elif args.mode == "backward":
        backward_smoke(args.model_dir)
    elif args.mode == "freeze":
        frozen_backbone_smoke(args.model_dir)
    else:
        export_smoke(args.model_dir)


if __name__ == "__main__":
    main()
