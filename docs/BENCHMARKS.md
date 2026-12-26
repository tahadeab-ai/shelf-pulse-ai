# Evaluation & Historical Measurements

## Actual Android Photo-Picker Smoke Test on Two Public-Source Crops

The source [d6583fe](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/d6583fe1779528f8583ca0db4d86f0246b13ec84) was tested through the real Android photo picker, production ViewModel/native NCNN inference path and visible Compose count, on an API-35 x86_64 debug emulator. These two manually counted examples use CPU, Single 640px, native confidence threshold 0.25, display threshold 0.32 and NMS IoU 0.45; no thresholds or weights were changed. Neither case saved an inventory session.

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

## Historical Reports (Not Current Acceptance)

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
