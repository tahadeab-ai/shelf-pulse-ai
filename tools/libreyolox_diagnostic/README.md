# LibreYOLOX host-only diagnostic adapter

**Experimental source-only tool, not deployed in Android.** It does not load or download a model, read training/evaluation images, produce an APK, change app inference, or demonstrate retail-counting accuracy. The test fixture is generated from arithmetic RGB patterns. Run with Python 3 standard library and a little-endian C++17 host (g++):
```sh
python3 tools/libreyolox_diagnostic/test_host.py
```

## Contract (explicit, never shape guessing)

- Reference architecture: LibreYOLOX Nano (Apache-2.0 upstream weights), exact ONNX revision [cb2fa4e7](https://huggingface.co/LibreYOLO/LibreYOLOXn/tree/cb2fa4e7bc48d46d2433cd9cdf5de6bcef181637), ONNX SHA-256 `fce5d133a5518fe0af8fcbd7daf5936361d174def01304da03bfba303ef4fa5e`. This base is a COCO80 diagnostic only, not a general retail product-facing detector.
- Input: RGB/RGBA source with validated row stride; alpha ignored; fixed 416×416 float32 BGR CHW, raw 0–255, triangular antialiased resize, top-left placement, bottom/right padding 114. Reference floor dimensions with minimum one pixel. Eight saved expected tensor hashes independently derived with Pillow 13.0.0 BILINEAR; no inference dependency in this tool.
- Output: already-decoded xywh in input pixels, objectness and class probabilities. The source graph performs grid/stride and exponential width/height decoding; do not apply this twice. Exact 3549 rows, 85 columns for COCO80, 6 columns only for a future explicitly declared one-class detector. Neither is a YOLO11 DFL tensor. This prototype takes FP32 vector data by construction; any production NCNN bridge must verify element packing/type, blob names and shape before copying.
- Score = objectness × highest class probability; all values finite, probability range [0,1], positive width/height. Reject malformed outputs explicitly rather than return an empty inventory. Invert scale, clip tile-local, normalize full-frame xyxy, class-agnostic NMS and stable tie order. Test thresholds are fixture constants, not calibration or proposed release thresholds. No cross-tile global NMS integration.
- No production switch, manifest parser, model loader, device/ARM/Vulkan support or performance claims. Native implementation must be audited for memory/resource bounds, validate the exact artifact manifest, preserve scan failure status, and pass Android/physical-device tests before adoption.

The separable resize implementation is based on the mathematical RGB bilinear reference and the Pillow 13.0.0 pass-order/rounding contract ([Resample.c](https://github.com/python-pillow/Pillow/blob/13.0.0/src/libImaging/Resample.c)); retain the accompanying unmodified MIT-CMU notice. No Pillow executable dependency is required. LibreYOLO preprocessing reference: [preprocess/yolox.py](https://github.com/LibreYOLO/libreyolo/blob/release/libreyolo/preprocess/yolox.py), inspected blob `8a6b81517249bed901194a5bffd539fbab8e7af6`.

## Independently observed diagnostic result

A separate isolated host experiment on the exact ONNX noted above with ORT 1.23.2, NCNN 1.0.20250916 and pnnx 20250930 found direct conversion fails because Focus uses unsupported step-two slices. Algebraically fusing Focus and its first convolution into a 6×6 stride-two convolution preserved the original learned values and passed three same-input FP32 tensor checks. Worst error against original ONNX: 0.0197 input pixels in coordinates and 0.00000199 in objectness×class score; no model artifacts or conversion script are included here. These neutral-input parity checks do not establish shelf accuracy, mobile speed, model rights for other weights, or eligibility for a release. This tool separately tests the native input and decoded output contracts.

Before a future detector can be adopted, obtain independently licensed full-facing training data and source-family-disjoint real qualification images, demonstrate accuracy and latency, validate a one-class artifact and corresponding exact export, and complete source/weight licensing and release approval.
