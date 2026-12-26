<div align="center">

<img src="docs/assets/logo.svg" alt="ShelfPulse AI Logo" width="120" height="120" />

# ShelfPulse AI — Offline-first Android Retail Inventory Audit

**On-device retail inventory counting with YOLO11, NCNN C++17, native SAHI tiling, ByteTrack, offline barcode decoding, Arabic/English interfaces, human review, local photo evidence and reports, and optional ERP synchronization. Current source: v2.5.0 (14); the latest published release may differ.**

[![Android Release Preflight](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-release.yml/badge.svg)](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-release.yml)
[![Android CI](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-ci.yml/badge.svg)](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-ci.yml)
[![GitHub Release](https://img.shields.io/github/v/release/tahadeab-ai/shelf-pulse-ai?color=22c55e&label=release)](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/latest)
[![Open In Colab](https://colab.research.google.com/assets/colab-badge.svg)](https://colab.research.google.com/github/tahadeab-ai/shelf-pulse-ai/blob/main/notebooks/train_yolo11_sku110k_colab.ipynb)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Hugging Face Model](https://img.shields.io/badge/%F0%9F%A4%97%20Hugging%20Face-Model-yellow)](https://huggingface.co/tahadhiab/shelf-pulse-ai)
[![Platform](https://img.shields.io/badge/Platform-Android_8.0+_(API_26+)-brightgreen.svg)](https://developer.android.com)
[![NDK](https://img.shields.io/badge/NDK-r27_C++17-orange.svg)](https://developer.android.com/ndk)
[![Vulkan](https://img.shields.io/badge/GPU-Vulkan_Enabled-red.svg)](https://www.vulkan.org/)

</div>

---

## ⚡ The Challenge & Solution

Traditional retail shelf audits require manual tallying or bulky handheld barcode scanners. Barcode scanners fail when items face inward or are tightly packed, while cloud-dependent computer vision apps suffer from high latency, privacy risks, and warehouse connectivity blackouts.

**ShelfPulse AI** combines dense object detection, multi-object tracking, barcode SKU binding, and optional ERP integration for workers reviewing retail inventory:

- **Offline-first Edge AI:** Detection, tracking, barcode decoding, local inventory and reports run on-device. Optional Open Food Facts lookup, configured ERP/webhook synchronization and GitHub update checks require network access. No cloud inference is required.
- **Hardware-Accelerated Detection:** YOLO11 NCNN FP16 with CPU (ARM NEON on ARM64) and Vulkan options plus 320px Live Scan and 640px Snap & Verify. Performance depends on device, backend and input; current physical-device FPS is unverified.
- **Bounding Box Mapping:** Native C++ box normalization undoes letterbox padding and maps to original image coordinates; Kotlin `CoordinateMapper.kt` applies display-fit mapping and clamping. Correct geometry does not guarantee correct product localization.
- **Pro CV Overlay & Pinch-to-Zoom:** 3-zone non-overlapping layout (Top HUD, Central Zoomable Viewport, Bottom Actions), crisp 1.5dp corner brackets, live confidence threshold filter slider, and Flash/Torch toggle.
- **Native SAHI 2x2 & 3x3 Ultra Tiling:** C++17 Slicing Aided Hyper Inference supports `2×2` (5 passes) and `3×3 Ultra` (10 passes: 9 overlapping tiles at 20% overlap plus one global overview). Geometric filters and NMS aim to reduce false positives and duplicate regions; tiling can be slower without improving count accuracy.
- **Shelf Depth Multiplier:** Operators set a depth multiplier ($1\times$ to $20\times$), computing an estimated total from the reviewed visible facings × depth. This is a user-provided stock estimate, not a detection of hidden products; the count and estimate remain distinct.
- **In-App Arabic / English Switcher:** Instant locale switching between **العربية** (RTL) and **English** (LTR) via top-bar globe toggle and Settings sheet, functioning independently without changing Android system language.
- **Three audit workflows:** Snap & Verify, Live Scan and Video Audit support SKU/barcode linking, depth estimates and explicit session saves. Photos are stored in private app storage, with related metadata in Room. Review and confirm a count before saving; low-confidence, missed, duplicate or partial-package detections can require correction.
- **Internal Session Photo Storage & Embedded PDF Reports:** Auto-compresses audit photos into private app internal storage (`session_photos/`), displays photo thumbnails in History cards, and embeds the high-resolution shelf photo proof directly inside the exported A4 bilingual PDF audit report.
- **Optional ERP & Webhook Connectors:** Generic Webhooks, InvenTree REST and ERPNext presets with WorkManager queuing. HTTPS is required for production sync, credentials use Keystore-backed encrypted preferences (fail closed), and protocol fixtures exercise request/error handling. Actual merchant ERP deployments and delivery reconciliation require independent verification.
- **Offline Barcode Scanner + Open Food Facts:** Embedded C++17 `zxing-cpp` (EAN-13, EAN-8, UPC-A, UPC-E, Code 128, QR Code) with zero Google Play Services dependency. Includes graceful online enrichment via Open Food Facts API when network is available.
- **Enterprise Multi-Format Export Suite:**
  - **Professional PDF Report:** Native Android `PdfDocument` with bilingual English and Arabic RTL typography and embedded shelf photo proof.
  - **Annotated Proof Photo:** High-res JPEG canvas render with drawn bounding boxes, timestamp, and audit metadata banner.
  - **Excel-Compatible CSV:** UTF-8 BOM encoding for seamless bilingual display in Microsoft Excel.
  - **Standardized JSON (Schema 2.2):** Full structured audit data including `depthMultiplier` and `totalCount`.
- **Custom Model Training via Google Colab:** Self-contained Jupyter notebook (`notebooks/train_yolo11_sku110k_colab.ipynb`) for training YOLO11s / YOLO11m on SKU-110K and exporting dynamic PNNX NCNN FP16 weights.
- **Human-in-the-Loop:** Interactive review canvas allows adding missing items and excluding false detections. The saved human-reviewed visible count can differ from raw detections.

---

## 💡 5 Engineering Challenges & Solutions

On-device computer vision requires careful preprocessing, geometry, tracking, and lifecycle engineering. The following describes implementation techniques, not current performance guarantees:

### 1. CameraX RGBA_8888 Native Preprocessing
- **Challenge:** CameraX YUV_420_888 planes have platform-specific row strides and rotations; repeated color conversion can be costly.
- **Solution:** `ImageAnalysis` uses `OUTPUT_IMAGE_FORMAT_RGBA_8888`; the native JNI bridge uses NCNN's `kanna_rotate_c4` and row-stride handling to avoid unnecessary conversion and allocation. Timing depends on the device and has not been remeasured on the current source.

### 2. Sub-Pixel Bounding Box Alignment & Dynamic Aspect Ratios
- **Challenge:** YOLO models require fixed square letterboxed inputs ($320\times 320$ or $640\times 640$). When rendering detections back onto arbitrary phone screens ($16:9$, $20:9$, $19.5:9$) with pinch-to-zoom, bounding boxes drifted and floated outside products.
- **Root-Cause Solution:** Integrated mathematical unpadding inside C++ `yolo11_ncnn.cpp`: bounding boxes are normalized to $[0.0, 1.0]$ relative to the original unpadded sensor coordinate system before crossing the JNI boundary. On the UI layer, `CoordinateMapper.kt` applies strict letterbox aspect math with clamping, to preserve coordinate mapping across orientations and zoom; physical-device behavior still requires validation.

### 3. Small Dense Product Recall via Native SAHI 3x3 Ultra Tiling
- **Challenge:** Large retail shelves and warehouse racks contain 100+ tiny products (occupying as little as $20\times 30$ pixels). Standard single-pass 640px inference downsizes products below the receptive field, missing occluded items in the distance.
- **Root-Cause Solution:** Implemented native C++ Slicing Aided Hyper Inference (SAHI). `SAHI 3x3 Ultra` slices the image into 9 overlapping sub-windows ($20\%$ overlap) plus 1 global overview (10 total inferences), shifting window coordinates back to global canvas and merging candidate clusters via high-speed IoU NMS. Geometric filtering is intended to suppress some shelf rails, wall signs and seam artifacts. More boxes are not necessarily more correct products: the historical 57/75/101 counts lacked matched ground-truth annotations.

### 4. ByteTrack Eigen Fixed-Vector Bug & Standalone C++ CI Test
- **Challenge:** In Live Scan and Video Audit, `SnapVerify` accurately detected 57–101 products, but multi-object tracking returned `0 Active Tracks` / `0 Unique Products Tracked`.
- **Root-Cause Solution:** In `STrack::tlwh()`, Kalman state `mean` is defined as `Eigen::Matrix<float, 1, 8, Eigen::RowMajor>`. Because it is a fixed-size Eigen vector, `mean.size()` is a compile-time constant of `8` and **never `0`**. The check `if (mean.size() == 0) return _tlwh;` evaluated to `false` for new, unactivated detections, returning $w = 10^{-4}, h = 10^{-4}$ ($area = 10^{-8} \le 10^{-7}$) which got silently discarded by `BYTETracker::update()`.
- **Fix & Guard:** Replaced the condition with `if (!is_activated) return _tlwh;` and added a standalone native C++ test (`app/src/main/cpp/tests/test_bytetrack.cpp`) running in GitHub Actions CI with `g++ -std=c++17` on Ubuntu, guarding this specific activation regression. Occlusion and detector/tracker errors can still cause missed or duplicate tracks.

### 5. Unified Workflows & CameraX Hardware Contention Guard
- **Challenge:** When scanning barcodes inside live camera modes, CameraX would fail or crash because physical Android devices allow only one active client per back camera sensor. Furthermore, SKU linking and Depth Multiplier were previously fragmented across modes.
- **Root-Cause Solution:** The three modes share SKU/depth and explicit-save concepts. Camera lifecycle and tracker ownership guards release resources before transitioning between camera, video and barcode use; a real phone must still be tested for hardware contention and recovery.

---

## 📱 App Screenshots

Actual screenshots of the v2.5.0 (14) source from a **debug API-35 x86_64 Android emulator**, 400 × 800, on [GitHub Actions run 51954627549](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51954627549), production source [d6583fe](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/d6583fe1779528f8583ca0db4d86f0246b13ec84). All images are unmodified captures of the app. The gray photo/clip is intentional synthetic input: native Snap reports zero detections, Video processes 4/4 samples, and History contains one explicitly saved disposable local test session. These are functionality/appearance examples, not retail accuracy evidence.

| Snap & Verify (EN Light) | Video Audit (AR Dark) | History (EN Dark) | Retired Live review (AR Light) |
| --- | --- | --- | --- |
| <img src="docs/assets/screenshots/v2.5.0/en-light-snap.png" alt="English light Snap result, zero products on synthetic frame" width="200"/> | <img src="docs/assets/screenshots/v2.5.0/ar-dark-video.png" alt="Arabic dark Video Audit, four synthetic samples processed" width="200"/> | <img src="docs/assets/screenshots/v2.5.0/en-dark-history.png" alt="English dark History, one explicitly saved synthetic local session" width="200"/> | <img src="docs/assets/screenshots/v2.5.0/ar-light-live-retired.png" alt="Arabic light retired Live review, no active camera or tracker" width="200"/> |
| **Snap & Verify (AR Dark)** | **Video Audit (EN Light)** | **History (AR Light)** | **OTA dialog (EN Light shell)** |
| <img src="docs/assets/screenshots/v2.5.0/ar-dark-snap.png" alt="Arabic dark Snap result, zero products" width="200"/> | <img src="docs/assets/screenshots/v2.5.0/en-light-video.png" alt="English light compact video controls" width="200"/> | <img src="docs/assets/screenshots/v2.5.0/ar-light-history.png" alt="Arabic light History, local synthetic record" width="200"/> | <img src="docs/assets/screenshots/v2.5.0/en-light-ota.png" alt="Fixed-dark OTA modal over English light History, automatic check disabled" width="200"/> |

[Full 18-image gallery](docs/assets/screenshots/v2.5.0/) · [Capture manifest (exact hashes and source provenance)](docs/assets/screenshots/v2.5.0/manifest.json) · [Appearance scope](docs/APPEARANCE.md)

The gallery covers Arabic RTL and English LTR, Dark/Light for migrated surfaces. The image viewport, active camera HUD and legacy dialogs (including OTA) remain fixed dark. The Live examples show a retired/frozen review rather than an active camera. The OTA dialog is idle: no release feed, download or installation was exercised by this capture. This is not a signed ARM64 production APK, physical Samsung test, or model-quality claim.

---

## 🔌 Pluggable ERP & Webhook Integrations

ShelfPulse AI provides configurable connector presets via `InventorySyncConnector`. Configure HTTPS endpoints, authorization tokens and presets in **History → Settings (⚙️)**. Automatic delivery is not a guarantee of successful remote reconciliation; unresolved deliveries must be reviewed.

```mermaid
flowchart LR
    App["ShelfPulse AI<br/>Audit Session"] --> WorkMgr["WorkManager<br/>SyncAuditWorker"]
    WorkMgr --> NetCheck{"Network Connected?"}
    NetCheck -- "No (Offline)" --> Queue[("Room DB v8<br/>status: QUEUED")]
    Queue -. "Reconnected" .-> WorkMgr
    NetCheck -- "Yes" --> Dispatcher{"Connector Preset"}
    Dispatcher --> Webhook["Generic Webhook<br/>(n8n / Zapier / POS)"]
    Dispatcher --> InvenTree["InvenTree REST API<br/>(/api/stock/count/)"]
    Dispatcher --> ERPNext["ERPNext API<br/>(Stock Reconciliation)"]
```

### Supported Presets & JSON Payloads

The following are illustrative request examples using the historical schema/version; they do not prove compatibility with a specific live ERP deployment.

#### 1. Generic Webhook (`GENERIC_WEBHOOK`)
Standardized JSON payload ideal for automation webhooks (n8n, Zapier, Make, Node-RED, or custom POS backends):

```json
{
  "event": "inventory.audit.completed",
  "version": "2.4.0",
  "timestamp": 1732262400000,
  "session": {
    "sessionId": 42,
    "timestamp": 1732262400000,
    "frontFacings": 24,
    "depthMultiplier": 3,
    "totalCount": 72,
    "operatorNotes": "Shelf A-12 Beverage Row",
    "mode": "SNAP_VERIFY_SAHI_3X3",
    "barcode": "5449000000996",
    "productName": "Coca-Cola Original 330ml",
    "expectedStock": 80,
    "unitPrice": 1.50,
    "discrepancy": -8
  },
  "detections": [
    {
      "index": 1,
      "confidence": 0.892,
      "box": { "x1": 0.125, "y1": 0.340, "x2": 0.220, "y2": 0.610 },
      "skuId": "5449000000996"
    }
  ]
}
```

#### 2. InvenTree REST API (`INVENTREE_REST`)
Direct integration with [InvenTree](https://inventree.org/) open-source inventory management:
- Endpoint: `POST https://inventree.yourdomain.com/api/stock/count/`
- Authorization: `Bearer <token>`

```json
{
  "barcode": "5449000000996",
  "quantity": 72,
  "notes": "ShelfPulse AI Audit #42 (Mode: SNAP_VERIFY_SAHI_3X3, Expected: 80, Diff: -8)"
}
```

#### 3. ERPNext Stock Reconciliation (`ERPNEXT_STOCK_RECONCILIATION`)
Direct integration with [ERPNext / Frappe](https://erpnext.com/) stock ledger:
- Endpoint: `POST https://erpnext.yourdomain.com/api/resource/Stock%20Reconciliation`
- Authorization: `token <api_key>:<api_secret>`

```json
{
  "doctype": "Stock Reconciliation",
  "purpose": "Stock Reconciliation",
  "items": [
    {
      "item_code": "5449000000996",
      "qty": 72,
      "valuation_rate": 1.50
    }
  ]
}
```

---

## 📊 Evaluation and historical measurements

### Actual Android photo-picker smoke test on two public-source crops

The current source [d6583fe](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/d6583fe1779528f8583ca0db4d86f0246b13ec84) was tested through the real Android photo picker, production ViewModel/native NCNN inference path and visible Compose count, on an API-35 x86_64 debug emulator. These two manually counted examples use CPU, Single 640px, native confidence threshold 0.25, display threshold 0.32 and NMS IoU 0.45; no thresholds or weights were changed. Neither case saved an inventory session.

| Crop | Complete visible facings (manual reference) | Raw candidates | Native merged predictions | Visible app count | Signed count error | Native engine total (ms, emulator) | Picker to ready (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Detergent (580 × 490) | 2 | 0 | 0 | 0 | −2 | 2170.75 | 3096 |
| Maple syrup (1780 × 422) | 8 | 95 | 10 | 10 | +2 | 2842.90 | 3635 |

A count difference is not a box-level precision/recall measurement, and neither result qualifies this model for deployment. The detergent case missed both complete products; the maple case overcounted by two. Verify the boxes and manually review visible facings before saving. Do not treat a user-entered shelf-depth estimate as measured hidden inventory. The frozen model remains unchanged; no failed experimental model was adopted or published.

**Functional acceptance:** Detergent passed its individual instrumentation test in [run 51955110300](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51955110300); that overall run failed when Maple's fixture cleanup threw a MediaStore `SecurityException` after the actual import/inference/UI assertions and count measurement. A targeted fixture-only retry for Maple in [run 51956497784](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51956497784) on the same production source completed `OK (1 test)` and verified removal of its exact fixture-owned row. Both accepted cases measured incorrect counts; Maple's first count of 10 was reproduced. The table uses the successful retry's emulator timings, not the failed-cleanup attempt's timings.

**Source credits and reproducibility:** Original photographs are linked rather than included in this repository. The disposable test inputs were crops with metadata removed and canonical RGB pixels; they are not included in the APK or gallery. Both original photographs are licensed [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/); use and reuse of the source/crop must respect those terms.

- Detergent: [BlueShirtz, Springfield TN Kroger during the 2019–20 coronavirus pandemic](https://commons.wikimedia.org/w/index.php?title=File:Springfield_TN_Kroger%27s_during_the_2019%E2%80%9320_coronavirus_pandemic.jpg&oldid=1211517296), modified 580 × 490 crop (left, top, right, bottom: 2480, 1820, 3060, 2310). Canonical imported RGB SHA-256: `be2ee610e84dab2696de33d940dfc7badbf4715406fe9b49dd48a9800813f755`.
- Maple syrup: [Andre Carrotflower, New York-made maple syrup for sale at Sauders Store](https://commons.wikimedia.org/w/index.php?title=File:New_York-made_maple_syrup_for_sale_at_Sauders_Store,_Seneca_Falls,_New_York_-_20230131.jpg&oldid=1093785100), modified 1780 × 422 crop (900, 1143, 2680, 1565). EXIF orientation applied; raw RGB sample values preserved in a metadata-free PNG (embedded Display P3 ICC profile removed without color-space conversion, so the canonical sRGB interpretation may differ visually from the color-managed original). The eight complete foreground jugs exclude clipped neighbors, rear/depth packaging and price labels. Canonical imported RGB SHA-256: `936ea433660d3a9256ae1a9ea52c2bb068439e59a98b80a53b6159d61dd43842`.

Timing is one smoke observation per case, not a phone FPS benchmark or repeated latency study.

### Historical reports (not current acceptance)

> [!NOTE]
> Earlier project documentation reported these values for Samsung Galaxy Note 10 (SM-N970U, Snapdragon 855 / Adreno 640 / Android 12). The original measurement logs and ground-truth annotations were not independently reverified for the current source. They are preserved as historical observations, not reproducible current device benchmarks, model accuracy, recall, or release guarantees. The model card includes older, different hardware figures that must not be compared as a common experiment.

### Media Studio: SAHI 3x3 Ultra vs 2x2 HD vs Single 640px Comparison

Earlier reported measurements on one 1920×1080 shelf panorama; counts are merged predictions, not matched ground truth:

| Evaluation Metric | Single-Pass 640px | SAHI 2x2 HD | SAHI 3x3 Ultra (v2.4.0) | Reported comparison (not accuracy) |
| :--- | :--- | :--- | :--- | :--- |
| **Number of Inferences** | 1 full-frame | 5 passes (4 tiles + 1 global) | **10 passes** (9 tiles + 1 global) | Exhaustive multi-scale receptive field |
| **Raw Candidate Boxes** | 57 candidates | 1,184 raw detections | **2,460 raw detections** | Dense coverage of occluded items |
| **Final Merged Detections** | **57 boxes** | **75 boxes** | **101 boxes** | More predicted boxes, no recall estimate |
| **Native Preprocessing Time** | ~2.5 ms | 41.2 ms | **68.4 ms** | Slice extraction + letterboxing |
| **Native Inference Time** | ~85 ms | 380 ms (~76 ms/tile) | **760 ms** (~76 ms/tile) | 4 Kryo 485 big CPU cores pinned |
| **Global NMS Time** | ~0.1 ms | 0.3 ms | **0.6 ms** | Microsecond-level IoU clustering |
| **Total End-to-End Latency** | **~149 ms** | **421 ms** | **835 ms** | Reported latency only |

### Live Scan Fast Mode (320×320 Dynamic YOLO11 NCNN Inference)

| Execution Pipeline Stage | CPU (4 Big Cores, ARM NEON FP16) | Vulkan GPU (Adreno 640 FP16) | Optimization Impact |
| :--- | :--- | :--- | :--- |
| **CameraX Color & Preprocessing** | **1.3 – 4.5 ms** (avg ~2.2 ms) | **1.5 – 3.9 ms** (avg ~2.5 ms) | Reported preprocessing |
| **YOLO11 NCNN Inference** | **14.0 – 26.5 ms** (avg ~21.0 ms) | **50.9 – 60.9 ms** (avg ~54.5 ms) | Reported CPU/GPU difference |
| **ByteTrack Tracking (8D Kalman)** | **0.00 – 0.01 ms** | **0.01 ms** | LAPJV & Kalman runs in microseconds |
| **Total Native Frame Latency** | **15.9 – 30.9 ms** (avg ~23.5 ms) | **52.4 – 63.5 ms** (avg ~58.0 ms) | Native latency, not UI FPS |
| **Reported FPS (EMA)** | **29.3 – 30.2 FPS** | **~18.0 FPS** | Historical report; no current device retest |

---

## 🏗️ System Architecture

```mermaid
flowchart TD
    subgraph Capture ["Android Client (Kotlin + Jetpack Compose)"]
        Cam["CameraX Preview & ImageAnalysis<br/>(RGBA_8888 640x480 Keep-Latest)"]
        Scanner["zxing-cpp Barcode Scanner<br/>(EAN-13, EAN-8, UPC, Code128, QR)"]
        HUD["Material 3 HUD Canvas<br/>(Live Bounding Boxes, Stage Breakdown & Toggles)"]
        Export["Multi-Format Export Suite<br/>(PDF RTL, JPEG Proof, CSV BOM, JSON 2.2)"]
    end

    subgraph NativeBridge ["JNI Native Bridge (C++17)"]
        DirectBuf["Reusable Pre-Allocated Buffers<br/>(kanna_rotate_c4 + Row Stride Handling)"]
    end

    subgraph VisionEngine ["Native Vision Engine (lib_shelfpulse_native.so)"]
        Yolo["YOLO11 NCNN FP16<br/>(NEON CPU 4-Thread / Vulkan GPU)"]
        Parser["Dynamic Tensor Parser<br/>([4+C, N] Dynamic Classes)"]
        Tracker["ByteTrack-cpp<br/>(Kalman 8D + LAPJV via Eigen 3.4)"]
        SAHI["Native SAHI 3x3 Ultra Tiling<br/>(Overlapping Slices + Global NMS)"]
    end

    subgraph DataSync ["Persistence & Enterprise Sync"]
        DB[("Room SQLite DB v8<br/>Sessions, SKUs, Sync Queue")]
        SyncMgr["WorkManager SyncAuditWorker<br/>(Network-Aware Backoff)"]
        ERP["ERP & Webhooks<br/>(Generic, InvenTree, ERPNext)"]
    end

    Cam --> DirectBuf
    Cam --> Scanner
    DirectBuf --> Yolo
    Yolo --> Parser
    Parser --> Tracker
    Parser --> SAHI
    Tracker --> HUD
    SAHI --> HUD
    HUD --> DB
    Scanner --> DB
    DB --> Export
    DB --> SyncMgr
    SyncMgr --> ERP
```

---

## 🧪 Comprehensive Test Suite

ShelfPulse AI maintains Kotlin/JVM and native C++ tests. Cloud emulator fixtures exercise selected actual UI and native integration paths; passing them does not prove every real-device workflow:

1. **Native C++ ByteTrack Regression Suite (`test_bytetrack.cpp`):**
   - Validates tracker activation, track persistence, and small item retention ($0.03 \times 0.04$ boxes) over multiple synthetic frames. Runs in GitHub Actions CI with `g++ -std=c++17` on Ubuntu.
2. **Sync protocol tests:** Verify HTTPS enforcement, sanitized errors, request formatting and scoped local fixture behavior for supported presets; they do not verify a production ERP.
3. **Domain & View Model Tests:**
   - `DepthAndVarianceTest.kt`: Unit testing of $1\times..20\times$ depth multiplier math, variance calculation, and financial valuation.
   - `ViewModelStateTest.kt`: Validates state contracts across `SnapVerify`, `LiveScan`, and `VideoAudit`.
   - `CsvExporterTest.kt` & `ExportManagerTest.kt`: UTF-8 BOM encoding and schema validation.
   - `ManifestThemeTest.kt`: Proactive AppCompat theme inheritance verification.

---

## 🚀 Quick Start Guide

### Option 1: Install Pre-Built Release APK (Fastest)
1. Check [GitHub Releases](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/latest) for the actually published Android APK and its release notes. This README documents source v2.5.0 (14), not a claim that a new signed APK has been published.
2. Before changing installations, preserve important inventory and read the migration warnings below. Use Android's system installer only after verifying the published checksum and signing identity. A different certificate cannot update an existing install in place.

### Option 2: Train Custom SKU Models on Google Colab
The historical training recipe uses YOLO11 and SKU-110K in Google Colab; check the upstream data/model terms before training or redistributing any derivative:
1. Click the **[![Open In Colab](https://colab.research.google.com/assets/colab-badge.svg)](https://colab.research.google.com/github/tahadeab-ai/shelf-pulse-ai/blob/main/notebooks/train_yolo11_sku110k_colab.ipynb)** badge.
2. Run all cells in `notebooks/train_yolo11_sku110k_colab.ipynb` to download SKU-110K, train with tuned retail data augmentations, evaluate mAP metrics, and export NCNN FP16 weights (`model.ncnn.param`, `model.ncnn.bin`).
3. Evaluate the new weights on independent labeled data, record exact provenance/license/checksums and verify Android inference parity before replacing app assets. Do not distribute an unqualified model.

### Option 3: Automated Cloud CI/CD Build
1. Fork or clone the repository:
   ```bash
   git clone https://github.com/tahadeab-ai/shelf-pulse-ai.git
   cd shelf-pulse-ai
   ```
2. Run the manual GitHub Actions preflight:
   ```bash
   gh workflow run android-release.yml
   ```
3. Preflight runs native regression tests and Android unit tests, then compiles the release variant without fetching model weights. It does not upload an APK, create a release, or attest that hardware tests passed.

### Encrypted inventory backup (schema 8, current source)

Android automatic cloud backup and device-to-device data transfer are disabled to protect inventory and credentials. Clearing app data, uninstalling, or losing the device can permanently erase local inventory. Before relying on a new installation, make an independent encrypted inventory backup and keep its passphrase separately.

1. Open **History → Encrypted inventory backup**. Enter and repeat a 12–256-character passphrase, then choose **Prepare encrypted backup**.
2. Select **Save to new document**. In Android's system document picker, choose a local destination for offline backup; a cloud-backed provider may upload the encrypted file. Keep the file outside the application's private storage. Trust the export only after **Encrypted backup saved and read-back verified** is displayed.
3. To restore, select **Choose backup to restore**, enter the original passphrase, and choose **Verify archive**. Review the authenticated counts, then explicitly select **Confirm restore to empty inventory**. Restore requires both inventory and catalog to be empty and never replaces existing data.

The portable `.spia` archive contains sessions, linked scans, catalog and linked photos; it excludes sync credentials, connection settings, recipient identities and delivery jobs. Restored sessions and linked scan records receive fresh local IDs; the archive's IDs are relationship keys only. Local operator reconciliation acknowledgements are retained with the session until a deliberate deletion; the archive omits them and conservatively restores possible delivery as unknown uncertainty. Possible earlier deliveries remain uncertain after restore; no automatic delivery is scheduled. If an export is cancelled, interrupted or cannot be verified, its destination may contain an empty, partial or unverified file; do not rely on it. Check History before retrying an ambiguous restore. The passphrase cannot be recovered by ShelfPulse. CSV/JSON/PDF and annotated photos remain reports, not restorable archives.

Whole-inventory export is bounded: 10,000 sessions, 500,000 records, 100,000 catalog entries, 8 MiB encoded metadata, 16 MiB per photo and 2 GiB total photo bytes. Normal saves are not subject to these archive limits; larger inventories may be ineligible for portable backup and incremental archives are not implemented. Do not delete inventory to satisfy the limit. If an export exceeds a preflight capacity check, the bilingual dialog identifies the measured count or estimated byte budget and limit without exposing inventory contents or paths. No partial backup is exported; CSV/PDF reports are not restorable backups. A cheap trusted-photo size check rejects an over-budget export before hashing, while actual byte/hash validation remains mandatory. If a capture is interrupted before its photo is attached to the row, the candidate file is retained locally, not automatically recovered or included in backup. Deletion is blocked while a delivery is in progress or remains unresolved.

**Verification:** [Android CI](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51530385751) passed on the candidate. [Offline API-35 emulator fixture](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51536208946) exercised English and Arabic History, actual system document pickers, export and read-back, picker cancellation, authenticated import preview and confirmed restore of a synthetic session. The same run separately verified Room/JCA recovery of synthetic scans, catalog and photo bytes. These are not physical-device, process-death, or production release tests. See [backup architecture and recovery](docs/ARCHITECTURE.md#local-inventory-retention-and-encrypted-portable-backup-schema-8-candidate).

**One-time signing migration from v2.4.0:** The previously published APK used a temporary CI debug certificate whose private key is unavailable. A new persistent release certificate cannot update it in place. Preserve inventory before any uninstall: v2.4.0 CSV/JSON/PDF and annotated images are reports, not restorable `.spia` archives. Do not uninstall an existing copy while inventory is needed and no independently verified compatible backup exists. After transition to the persistent certificate, future updates must use the same signing identity and a higher version code. Downgrading a schema-8 installation to schema 6 is not a safe recovery path.

**OTA:** History → App updates checks the stable GitHub `release.json` asset directly over validated unmetered Wi-Fi. Optional automatic *checking* occurs while the app is open; download and installation require user actions. The updater verifies declared size, SHA-256, archive application/version/signing identity and rechecks before launching Android's system installer. The current source provides a gated release signing workflow and ordinary CI remains debug-signed. This document does not assert a new signed release or physical-device install was verified. Redistribution rights for the exact model files must be resolved before distributing a bundled APK; see the [model card](docs/MODEL_CARD.md).

---

## 🛠️ Open-Source Stack & Credits

ShelfPulse AI is built on the shoulders of remarkable open-source engineering:

- **Object Detection:** [Ultralytics YOLO11](https://github.com/ultralytics/ultralytics) (Glenn Jocher et al.)
- **Neural Network Inference:** [Tencent NCNN](https://github.com/Tencent/ncnn) (nihui) with Vulkan GPU acceleration
- **Computer Vision Utilities:** [opencv-mobile](https://github.com/nihui/opencv-mobile) (nihui)
- **Multi-Object Tracking:** [ByteTrack](https://github.com/ifzhang/ByteTrack) (Zhang et al.)
- **Linear Algebra:** [Eigen 3.4.0](https://gitlab.com/libeigen/eigen)
- **Offline Barcode Scanner:** [zxing-cpp](https://github.com/zxing-cpp/zxing-cpp) via `io.github.zxing-cpp:android`
- **Product Metadata Enrichment:** [Open Food Facts](https://world.openfoodfacts.org/) open database
- **Android Platform:** Kotlin 2.0.21, Jetpack Compose, CameraX, Room SQLite schema 8, WorkManager, Material 3
- **Dataset:** [SKU-110K Dense Object Detection](https://github.com/eg4000/SKU110K_CVPR19) (Goldman et al.)

---

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for test expectations, reporting guidance, and pull request requirements.

## 📄 License & Compliance

- **Application & Native Engine:** Licensed under the [Apache License, Version 2.0](LICENSE) (contains no Ultralytics source code). See [NOTICE](NOTICE) for full attribution and license boundaries.
- **Model asset license:** The exact exported NCNN weights have unverified redistribution terms. Neither the app's Apache-2.0 license nor upstream Ultralytics/SKU-110K terms establish permission to redistribute those specific weights. See the [model card](docs/MODEL_CARD.md) and [model repository](https://huggingface.co/tahadhiab/shelf-pulse-ai).
- **Google Colab Training Notebook:** Uses Ultralytics YOLO11 and SKU-110K under their upstream terms. Running training separately does not establish redistribution permission for the exported weights or an APK that bundles them; see the [model card](docs/MODEL_CARD.md).
