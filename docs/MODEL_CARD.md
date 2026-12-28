# Model Card: YOLO11-SKU110K Edge Retail Detector

## Model Overview
- **Model Name:** `yolo11n-sku110k`
- **Architecture:** Ultralytics YOLO11 Nano (backbone: modified CSPDarknet with C3k2 and SPPF blocks)
- **Task:** Class-agnostic dense retail product detection and counting
- **Target Hardware:** Android ARM64 (`arm64-v8a`) mobile edge devices (CPU NEON + Vulkan Compute GPU)
- **Inference Engine:** Tencent `ncnn` (v20241226) with zero-copy JNI direct byte buffer bindings
- **Exported Model License:** Not verified for the exact NCNN files distributed under `models-v1.1.0`. Do not assume that the repository's source-code license applies to those files.
- **Model repository:** [tahadhiab/shelf-pulse-ai](https://huggingface.co/tahadhiab/shelf-pulse-ai). Hosting or downloading files does not establish redistribution rights.

### Provenance & Redistribution
The documented training recipe references Ultralytics YOLO11 and SKU-110K. [Ultralytics states AGPL-3.0 as the default for its trained models](https://www.ultralytics.com/license); the [SKU-110K maintainers state that the dataset is for academic, non-commercial use](https://github.com/eg4000/SKU110K_CVPR19#dataset). These are upstream terms, not a determination of the license of the exact exported files. Hosting the files in a GitHub Release does not establish redistribution rights. Before distributing a new APK containing weights or publishing the files separately, record the exact base checkpoint, training data, export recipe, file checksums, and applicable licenses or grants.

---

## Technical Specifications

### Input & Preprocessing
| Parameter | Live Scan Mode | Snap & Verify (Single) | SAHI 2x2 Dense Tiling | SAHI 3x3 Ultra Tiling |
| :--- | :--- | :--- | :--- | :--- |
| **Input Shape** | `320 × 320 × 3` | `640 × 640 × 3` | $4 \times (640 \times 640 \times 3)$ | $9 \times (640 \times 640 \times 3)$ |
| **Color Space** | BGR (OpenCV format) | BGR (OpenCV format) | BGR (OpenCV format) | BGR (OpenCV format) |
| **Normalization** | Scale `1/255.0f`, mean `[0, 0, 0]` | Scale `1/255.0f`, mean `[0, 0, 0]` | Scale `1/255.0f`, mean `[0, 0, 0]` | Scale `1/255.0f`, mean `[0, 0, 0]` |
| **Padding** | Dynamic Letterbox (114 gray) | Dynamic Letterbox (114 gray) | 20% Crop Overlap | 20% Crop Overlap |

### Output Tensor Format
- **Raw Output:** `[1, 5, N]` (bounding box coordinates `cx, cy, w, h` + objectness confidence score)
- **C++ Post-Processing:**
  - Confidence threshold filtering (`conf >= 0.25f`, default UI slider `0.32f`)
  - Class-agnostic IoU Non-Maximum Suppression (NMS, `iou >= 0.45f`)
  - **Geometric False-Positive Filtering (v2.3.0):**
    - Max area filtering: $\text{box\_area} \le 0.45 \times \text{frame\_area}$ (suppresses giant non-product background regions)
    - Aspect ratio bounds: $0.125 \le \frac{w}{h} \le 8.0$ (suppresses elongated shelf rails and wall borders)
  - Letterbox offset inversion (`pad_w`, `pad_h`, `scale`)
  - Coordinate normalization strictly clamped to `[0.0f, 1.0f]` relative to the original unpadded input image:
    $$x_{norm} = \frac{x_{letterbox} - \text{pad}_w}{\text{scale} \cdot \text{width}_{orig}}$$
    $$y_{norm} = \frac{y_{letterbox} - \text{pad}_h}{\text{scale} \cdot \text{height}_{orig}}$$

---

## Weights Fetching & Packaging

The historical GitHub Release tagged `models-v1.1.0` lists these files; their availability does not establish permission to redistribute them:
- `model.ncnn.param`: Network topology and layer definitions (~24 KB)
- `model.ncnn.bin`: Quantized FP16 weights (~5.8 MB)

### Historical fetching scripts (not current CI or distribution instructions)
The legacy scripts `scripts/fetch_models.sh` and `scripts/fetch_models.ps1` were used to populate `app/src/main/assets/models/model.ncnn.{param,bin}` for weighted development. Their fallback is an Ultralytics default model, not the qualified identity of the historical retail detector. They are retained as historical research tooling, not a recommendation to download, bundle, or redistribute either model. Establish explicit authorization and applicable upstream rights before any separately reviewed local research use. Current Android CI and release preflight require absence of model assets, never invoke these fetchers or their fallback, and produce only a verified unsigned full-source compile with no bundled weights. The published manual-only prerelease neither fetches nor runs a detector.

---

## Inference Modes & Edge Trade-offs

```
                  ┌──────────────────────────────────────────────┐
                  │          Camera / Frame Source               │
                  └──────────────────────┬───────────────────────┘
                                         │
                 ┌───────────────────────┴──────────────────────┐
                 │                                              │
         [Live Scan]                                  [Snap & Verify]
                 │                                              │
         320px Direct Detect                           Select Inference Mode
                 │                                      /        |        \
          CPU / Vulkan Engine                     Single 640px SAHI 2x2  SAHI 3x3 Ultra
         (device dependent)                       (1 pass)     (5 passes) (10 passes)
                 │                                      │        |        /
                 │                                      │     Geometric Filter
                 │                                      │        |        /
                 │                                      │      Global NMS
                 │                                      │        |        /
                 └───────────────────────┬──────────────┴────────┴────────┘
                                         │
                             CoordinateMapper (Fit Scale)
                                         │
                             Interactive Bounding Box Canvas
```

1. **320px Live Scan:** Downsamples input frames to 320px for continuous viewfinder scanning using supported CPU or Vulkan backends. Throughput depends on device and backend; current physical-device performance has not been verified.
2. **640px Single Scan:** A full-frame pass for ordinary shelf displays; current latency and full-package localization accuracy are not established.
3. **SAHI 2x2 Tiled High-Resolution Scan:** Splits high-resolution captures into four overlapping 640x640 windows + 1 global overview, processes each tile through the NCNN engine, maps coordinates back to root image space, and merges duplicate cross-tile detections using Global NMS. Intended for dense retail displays; the extra passes may increase latency without improving correct detections.
4. **SAHI 3x3 Ultra Tiling (v2.3.0):** Deconstructs high-resolution images into 9 overlapping tiles (20% overlap) + 1 global overview pass (10 passes total) with geometric false-positive filtering. Intended for dense shelves with small items, but no guaranteed accuracy or capacity follows from the tiling configuration.

---

## Retraining Recipe: Google Colab YOLO11s/YOLO11m on SKU-110K

For upgrading weights or tailoring to custom retail SKUs, the repository includes a self-contained Google Colab notebook at `notebooks/train_yolo11_sku110k_colab.ipynb`:

1. **Base Architectures:** `yolo11s.pt` (recommended for edge accuracy/latency balance) or `yolo11m.pt` (maximum feature capacity).
2. **Retail Augmentations:**
   - `mosaic=1.0`: Multi-image mosaic blending to expose the network to diverse dense packings.
   - `copy_paste=0.3`: Synthetic product pasting to simulate occlusions.
   - `mixup=0.1`, `degrees=0.0`: Rotation disabled to preserve upright shelf orientation priors.
3. **PNNX NCNN Export with Nihui Dynamic Shape Patch:**
   - Directly converts PyTorch `.pt` to PNNX `.param` and `.bin`.
   - Patches the parameter definition so the model runs seamlessly across any dynamic input shape (`320x320`, `640x640`, `800x800`).
   - Quantized to FP16 with ARM NEON / Vulkan GPU kernel optimization.

---

## Performance Benchmarks (Samsung SM-N970U)

> [!NOTE]
> These are historical measurements reported for a Samsung Galaxy Note 10 (SM-N970U, Android 12) prior to v2.0.1+. They were not reverified for the current branch or by release preflight. They differ from the separately reported historical measurements in the README; the original logs/configuration are not established here, so these figures must not be merged or used to select a faster backend. No current device FPS claim is made.

| Engine Mode | Input Dimension | Inference Time | Total Frame Latency | Effective FPS |
| :--- | :--- | :--- | :--- | :--- |
| **Vulkan GPU (Live)** | `320 × 320` | **15.9 ms** | **30.9 ms** | **30.2 FPS** |
| **CPU NEON (Live)** | `320 × 320` | 78.7 ms | 98.2 ms | 10.2 FPS |
| **Snap & Verify (Single)** | `640 × 640` | 95.0 ms | 293.0 ms | Single Frame |
| **SAHI 2x2 HD (Tiled)** | $4 \times (640 \times 640)$ | 380.0 ms | 620.0 ms | Single Frame |

---

## Current-source verification scope

The [v2.5.0 appearance gallery manifest](assets/screenshots/v2.5.0/manifest.json) records exact debug x86_64 emulator model-asset hashes (`model.ncnn.param` SHA-256 `de23d8459a0e0b280b33a2ff4e68758f8daa3563960f355cdf6a362908ab53d1`, `model.ncnn.bin` SHA-256 `18e0f8d1fc7e4835796ad6c0c38da990adf109c6bd5f7b9f75a41012da9ad394`). Synthetic Snap and four-sample Video smoke tests verified functional inference, not positive detection accuracy or provenance. See the [README evaluation](../README.md#evaluation--benchmarks) for actual public-image picker results and limits. No replacement model has been qualified for this source.

## Known Limitations & Mitigation

1. **Class-Agnostic Output:** The core YOLO11-SKU110K weights detect generic consumer packaging boundaries without granular SKU classification. ShelfPulse AI mitigates this via integrated offline barcode scanning (`zxing-cpp`), Open Food Facts metadata enrichment, and manual SKU catalog binding.
2. **Extreme Low-Light Conditions:** Dense packaging in poorly lit grocery aisles can lead to missed detections. Mitigated by integrated CameraX torch assist and auto-flash capture.
3. **Severe Perspective Distortion:** Extreme oblique angle scanning can skew bounding box aspect ratios; roughly perpendicular alignment is recommended.
4. **Whole-package and count limitations:** The class-agnostic detector may miss products, detect parts of a package as independent products, or detect background signs and rails. More boxes after tiling do not imply improved recall or count accuracy. Human review of visible facings and separate operator-provided depth estimates are required; hidden products are not measured by the camera.

---

## Responsible AI & Data Privacy
- **Offline-first:** YOLO11 inference, ByteTrack tracking and barcode decoding execute locally. Optional Open Food Facts metadata lookup, configured ERP/webhook synchronization and GitHub OTA checks require connectivity.
- **Local inventory:** Sessions and coordinates use app-private Room/SQLite storage; photos use app-private files. Database-wide encryption is not claimed. Sync credentials are separately protected by Android Keystore-backed encrypted preferences, and the authenticated portable `.spia` archive is encrypted. Android backup/device transfer is disabled; optional configured ERP delivery transmits inventory data, and a cloud-backed document provider may upload an exported encrypted archive. Reports are not restorable backups.
