# ShelfPulse AI

**In 30 Seconds:** Android retail inventory counting with **100% offline on-device inference** using **YOLO11 NCNN (C++17)**, native **SAHI tiling**, **ByteTrack**, embedded **zxing-cpp** barcode decoding, bilingual **Arabic/English (RTL/LTR)** UI, human-in-the-loop review, encrypted local backup (`.spia`), and optional ERP/webhook sync that requires connectivity. Weighted development source: **`v2.5.0 (14)`** (not eligible for distribution); published model-free prerelease: [`v2.5.1-manual-rc1 (15)`](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/tag/v2.5.1-manual-rc1); stable Latest remains [`v2.4.0`](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/latest).

[![Android Release Preflight](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-release.yml/badge.svg)](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-release.yml)
[![Android CI](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-ci.yml/badge.svg)](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/workflows/android-ci.yml)
[![GitHub Release](https://img.shields.io/github/v/release/tahadeab-ai/shelf-pulse-ai?color=22c55e&label=release)](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/latest)
[![App source license](https://img.shields.io/badge/App_source-Apache_2.0-blue.svg?style=flat-square)](LICENSE)
[![Hugging Face Model](https://img.shields.io/badge/%F0%9F%A4%97%20Hugging%20Face-Model-yellow)](https://huggingface.co/tahadhiab/shelf-pulse-ai)
[![Platform](https://img.shields.io/badge/Platform-Android_8.0+_(API_26+)-brightgreen.svg)](https://developer.android.com)
[![NDK](https://img.shields.io/badge/NDK-30.0.16248370_C++17-orange.svg)](https://developer.android.com/ndk)

> **Experimental counting.** In [two emulator smoke tests](docs/BENCHMARKS.md), the detector counted 0 detergent facings where reviewers counted 2, and 10 maple syrup facings where reviewers counted 8. Check counts manually before saving.
>
> **App source.** The Android app and native engine are licensed under [Apache-2.0](LICENSE).
>
> **Model weights.** [Redistribution terms](docs/MODEL_CARD.md) for the exported NCNN weights remain unverified. The app license does not grant permission to redistribute the weights, including in an APK.
>
> **Published model-free manual prerelease.** The separately built `-PmodelFree=true` variant imports or captures a photo for manually confirmed facing counts, local history, reports and encrypted backup without running or downloading a detector. Live Scan and Video Audit are unavailable. [Release notes and checksums](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/tag/v2.5.1-manual-rc1) · [manual prerelease verification and boundaries](docs/MANUAL_PRERELEASE.md). **Before uninstalling v2.4.0:** preserve and verify needed reports outside the app; the new persistent signer cannot update the old debug-signed installation in place.

| Metric (source `d6583fe`, API-35 x86_64 emulator) | Result | Scope |
| --- | ---: | --- |
| Detergent crop (2 manual facings) | 0 detected (−2) | Single 640px CPU, 2170.75 ms native |
| Maple syrup crop (8 manual facings) | 10 detected (+2) | Single 640px CPU, 2842.90 ms native |
| Historical SM-N970U report (not reverified) | ~23.5 ms / 149–835 ms | Live 320px / SAHI 640px — see [Benchmarks](docs/BENCHMARKS.md) |

### Current manual-review accessibility gallery (merged source; not an issued APK)

| English · Light · 100% | Arabic · Dark · 100% | English · Light · 200% | Arabic · Dark · 200% |
| --- | --- | --- | --- |
| <img src="docs/assets/screenshots/manual-accessibility-fc46cfd/en-normal-light-navigation.png" alt="English light normal-size source emulator, manual-only review of a synthetic magenta and cyan test image" width="180"/> | <img src="docs/assets/screenshots/manual-accessibility-fc46cfd/ar-normal-dark-navigation.png" alt="Arabic dark normal-size source emulator, mirrored manual-only review of a synthetic test image" width="180"/> | <img src="docs/assets/screenshots/manual-accessibility-fc46cfd/en-compact-light-navigation.png" alt="English light compact source emulator at 200 percent text, full stacked manual-review header and short navigation labels" width="180"/> | <img src="docs/assets/screenshots/manual-accessibility-fc46cfd/ar-compact-dark-navigation.png" alt="Arabic dark compact source emulator at 200 percent text, full mirrored header and compact navigation labels" width="180"/> |

> Four representative, unmodified captures from six successful offline API-35 x86_64 debug emulator jobs in [run 52433079118](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52433079118), bound to exact merged application source [fc46cfd](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/fc46cfd02cf431ed67eef806ac8b001faa2d33e0). Normal profiles are 480 × 960dp at font scale 1.0 (960 × 1920 pixels); compact profiles are 360 × 640dp at font scale 2.0 (720 × 1280 pixels), all at 320 dpi. At 200% text, the title, language selector and description use a stacked layout with mirrored start alignment and a ≥48dp language target. All four navigation targets remain ≥48dp with fully legible compact labels; the manual content below the visible fold remains scrollable. The magenta/cyan bitmap is an app-owned synthetic test fixture seeded into the real Activity; the route sequence returns to its retained draft. No detector, camera, real picker, network or inventory save ran. The captures are scoped UI evidence, not a signed release, full-screen simultaneous control coverage, TalkBack certification, physical-device verification or model-accuracy evidence. [Selected originals and capture manifests](docs/assets/screenshots/manual-accessibility-fc46cfd/) · [Six-profile verification record](docs/assets/screenshots/manual-accessibility-fc46cfd/verification.json).

### Historical weighted-build gallery

| Snap & Verify (EN Light) | Video Audit (AR Dark) | History (EN Dark) | Retired Live review (AR Light) |
| --- | --- | --- | --- |
| <img src="docs/assets/screenshots/v2.5.0/en-light-snap.png" alt="English light Snap result, zero products on synthetic frame" width="180"/> | <img src="docs/assets/screenshots/v2.5.0/ar-dark-video.png" alt="Arabic dark Video Audit, four synthetic samples processed" width="180"/> | <img src="docs/assets/screenshots/v2.5.0/en-dark-history.png" alt="English dark History, one explicitly saved synthetic local session" width="180"/> | <img src="docs/assets/screenshots/v2.5.0/ar-light-live-retired.png" alt="Arabic light retired Live review, no active camera or tracker" width="180"/> |

> Unmodified captures from a debug API-35 x86_64 emulator (`400 × 800`, [run 51954627549](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51954627549), commit [d6583fe](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/d6583fe1779528f8583ca0db4d86f0246b13ec84)) using synthetic inputs — not accuracy evidence or a physical-device release screenshot. [Full 18-image gallery](docs/assets/screenshots/v2.5.0/) · [Manifest](docs/assets/screenshots/v2.5.0/manifest.json) · [Appearance scope](docs/APPEARANCE.md).

### Historical manual-only gallery (v2.5.0 source screenshots; not the signed code 15 APK)

| Manual review (EN Light) | Count confirmation (AR Dark) | Local inventory (EN Light) | Export format menu (AR Dark) |
| --- | --- | --- | --- |
| <img src="docs/assets/screenshots/v2.5.0-manual/en-light-review.png" alt="English manual review with two manually added markers on synthetic rectangles" width="180"/> | <img src="docs/assets/screenshots/v2.5.0-manual/ar-dark-confirm.png" alt="Arabic explicit manual count confirmation, two estimated units at depth one" width="180"/> | <img src="docs/assets/screenshots/v2.5.0-manual/en-light-history.png" alt="English local inventory history with one manual session and two items" width="180"/> | <img src="docs/assets/screenshots/v2.5.0-manual/ar-dark-export.png" alt="Arabic export options menu; no share destination selected" width="180"/> |

> Ten unmodified screenshots captured on an offline debug API-35 x86_64 emulator (480 × 960), from exact merged application source [1d4f9b3](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/1d4f9b31428e6597deceaf70c0c0f7bee6874c32) with test-only x86 fixture in [run 52046541314](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52046541314). The synthetic rectangle image was selected in the real photo picker, and two markers were added via the real Activity ViewModel before explicit UI confirmation and local save. Report serialization and the export-options UI were checked; no external sharing or detector inference occurred. English Light adapts the shell, review controls and History; import/image and legacy modal surfaces remain dark. Arabic RTL is visible; the unspecified-shelf fallback remains English. This is functional UI evidence, not model accuracy, a signed release, or physical-device verification. [Full 10-image gallery](docs/assets/screenshots/v2.5.0-manual/) · [Capture manifest](docs/assets/screenshots/v2.5.0-manual/manifest.json).

### Current manual marker controls (merged source; not an issued APK)

| Review mode (EN Dark) | Coordinate entry (EN Light) | Review mode (AR Light) | Edge-point review (AR Dark) |
| --- | --- | --- | --- |
| <img src="docs/assets/screenshots/manual-marker-controls-d5f174f/en-dark-modes.png" alt="English dark manual Review mode with two manually placed markers on synthetic rectangles" width="180"/> | <img src="docs/assets/screenshots/manual-marker-controls-d5f174f/en-light-add-dialog.png" alt="English light Add marker dialog showing the entered boundary coordinates X 0 and Y 10000" width="180"/> | <img src="docs/assets/screenshots/manual-marker-controls-d5f174f/ar-light-modes.png" alt="Arabic light manual Review mode with mirrored layout and two markers" width="180"/> | <img src="docs/assets/screenshots/manual-marker-controls-d5f174f/ar-dark-review-dialog.png" alt="Arabic dark Review marker list showing the boundary point X 0 Y 10000 and interior point X 5000 Y 5000" width="180"/> |

> Twelve unmodified screenshots from exact merged source [d5f174f](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/d5f174f5f16372d4a5d59382d6cff6fbb2dc3e15), captured in four offline debug API-35 x86_64 emulator jobs in [run 52322587137](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52322587137) (960 × 1920 at 320 dpi). The real picker imports an owned synthetic geometric image; the real manual controls use focused Compose text-entry events to add a boundary point and an interior point without model inference or saving an inventory session. The new marker dialogs and frozen review controls follow the selected shell appearance in English LTR and Arabic RTL; the image viewport surround and unrelated legacy dialogs retain their existing dark styling. These are source-build UI captures, not the signed prerelease, a physical handset or system-keyboard test, a TalkBack certification, or model-accuracy evidence. [Full 12-image gallery](docs/assets/screenshots/manual-marker-controls-d5f174f/) · [Capture manifest](docs/assets/screenshots/manual-marker-controls-d5f174f/manifest.json).

### Compact manual-review Reset control (merged source, 200% text)

| English Light · fitted | English Dark · zoomed | Arabic Light · fitted | Arabic Dark · zoomed |
| --- | --- | --- | --- |
| <img src="docs/assets/screenshots/manual-adaptive-reset-0059779/en-light-reset-disabled.png" alt="English light, fitted synthetic image and disabled Reset Zoom below image" width="180"/> | <img src="docs/assets/screenshots/manual-adaptive-reset-0059779/en-dark-reset-enabled.png" alt="English dark, zoomed synthetic image and enabled Reset Zoom below image" width="180"/> | <img src="docs/assets/screenshots/manual-adaptive-reset-0059779/ar-light-reset-disabled.png" alt="Arabic light, fitted synthetic image and disabled Reset Zoom mirrored below image" width="180"/> | <img src="docs/assets/screenshots/manual-adaptive-reset-0059779/ar-dark-reset-enabled.png" alt="Arabic dark, zoomed synthetic image and enabled Reset Zoom mirrored below image" width="180"/> |

> Eight unmodified, scrolled-to-control captures from exact merged application source [0059779](https://github.com/tahadeab-ai/shelf-pulse-ai/commit/00597799e014596905811c00ba28aa33c80fc8c4), produced in four offline debug API-35 x86_64 emulator jobs in [run 52369312409](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52369312409). The viewport is 360 × 640dp (720 × 1280 pixels at 320 dpi), font scale 2.0, keyboard hidden. The app imported a synthetic magenta/cyan image through the real picker; actual pinch changed the image and enabled Reset. All eight captures have a measured 7–8 pixel separation between the fitted/zoomed image's visible bounds and the adjacent Reset target, which is at least 48dp tall. The image surround remains dark. At that earlier captured revision, English bottom navigation labels wrapped at this extreme font scale (including mid-word History); see the current accessibility gallery above for the subsequent compact-label change. These captures document the scoped Reset improvement, not complete large-text accessibility, a signed APK, physical-device validation, or detector accuracy. No inventory was saved and no inference ran. [All eight captures and four original manifests](docs/assets/screenshots/manual-adaptive-reset-0059779/).


---

## Table of Contents

- [Core Capabilities](#core-capabilities)
- [Quickstart & Releases](#quickstart--releases)
- [Architecture](#architecture)
- [Evaluation & Benchmarks](#evaluation--benchmarks)
- [Encrypted Backup & Migration](#encrypted-backup--migration)
- [Limitations](#limitations)
- [Documentation](#documentation)
- [Open-Source Stack](#open-source-stack)
- [License & NOTICE](#license--notice)

---

## Core Capabilities

- **Offline-first edge inference:** Detection, tracking, barcode decoding, local inventory storage, and report generation run on-device. Optional Open Food Facts lookup, ERP/webhook sync, and GitHub update checks require connectivity.
- **Hardware-accelerated YOLO11 NCNN FP16:** CPU (ARM NEON on `arm64-v8a`) and Vulkan options with 320px Live Scan and 640px Snap & Verify modes.
- **Native SAHI tiling:** C++17 Slicing Aided Hyper Inference with `2×2` (5 passes) and `3×3` (10 passes: 9 overlapping tiles at 20% overlap + 1 global pass) and IoU NMS.
- **ByteTrack multi-object tracking:** 8D Kalman + LAPJV (`Eigen 3.4`) with standalone C++ CI regression tests (`test_bytetrack.cpp`).
- **Coordinate mapping & interactive review:** Unpadded C++ box normalization mapped by `CoordinateMapper.kt`; pinch-to-zoom viewport, confidence slider, torch toggle, and human-in-the-loop box add/exclude before saving.
- **Shelf depth multiplier:** User-entered `1×–20×` depth factor keeps visible facings and estimated total stock strictly separated.
- **Offline barcode decoding:** Embedded `zxing-cpp` (EAN-13/8, UPC-A/E, Code 128, QR) with zero Google Play Services dependency; optional online enrichment via Open Food Facts.
- **Bilingual Arabic / English UI:** Instant in-app RTL/LTR switcher independent of system locale.
- **Local evidence & multi-format exports:** Private session photos (`session_photos/`) embedded into A4 bilingual PDF reports, annotated JPEG proof images, UTF-8 BOM CSV, and structured JSON (Schema 2.2).
  - **Report time zone (development source):** History → Report time zone offers the device default or any supported IANA time zone. The choice persists locally and applies to displayed dates, CSV, PDF, and annotated photos, with the UTC offset calculated at the recorded instant (including daylight-saving changes). CSV retains the same columns but generates human-readable dates as `yyyy-MM-dd HH:mm:ss Z` (for example, `2026-03-08 03:00:00 -0400`); parsers expecting the old date-only format must accept the offset. Machine JSON `dateIso` remains UTC and the original epoch, schema and ERP synchronization are unchanged.
  - **Text share lifetime (development source):** Each CSV or JSON share has its own immutable temporary file while retained. A later export cannot replace an earlier share. The CSV/JSON cache has a separate 32-file / 64 MiB limit and removes recognized expired shares after 24 hours (on startup or a later text export); Android may independently clear temporary cache files. Save reports you need to keep. The inventory, JSON UTC timestamps, PDF and annotated JPEG policy are unchanged.
  - Current development source quotes CSV text cells and prefixes formula-like leading text with an apostrophe for best-effort literal display. This changes only the exported CSV text representation (not stored inventory, JSON or encrypted archives); numeric values, column names/order and the BOM remain unchanged. Spreadsheet importers, particularly after saving/reopening a CSV, may reinterpret or strip markers. Treat CSV as a human-readable report, not a lossless backup or universal formula-execution safety boundary. This note does not describe the already-issued manual APK.
- **Optional ERP & webhook sync:** `Generic Webhook`, `InvenTree REST`, and `ERPNext Stock Reconciliation` presets queued via `WorkManager` with Keystore-backed encrypted credentials and HTTPS enforcement. See [docs/INTEGRATIONS.md](docs/INTEGRATIONS.md).

---

## Quickstart & Releases

### Install the manual-only prerelease

- **Android 8+ / ARM64**: [Download ShelfPulse Manual 2.5.1 APK](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/download/v2.5.1-manual-rc1/ShelfPulse-Manual-2.5.1-arm64-v8a.apk) · [Release notes and verification files](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/tag/v2.5.1-manual-rc1).
- SHA-256: `668dfd9e6ca3c5b3229ec711d7ff775327e4c117fc0e1de0732d785eee36bb41`. Verify the APK checksum and persistent signing certificate before installing.
- Actual signed APK functional checks passed independently in [Arabic](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52091721262/job/161071840205) and [English](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52092619478/job/161074726581) on an offline API-35 x86_64 emulator with ARM64 translation. Real photo picker, two screen taps, explicit count confirmation, local inventory/history after process restart, and export menu were verified. No detector inference, external sharing or physical Samsung-device test occurred.
- **Do not uninstall v2.4.0 just to try this APK.** Preserve all needed reports externally and accept the migration limitations first: [Encrypted Backup & Migration](#encrypted-backup--migration).
- This is a prerelease for manual photo audit, not a stable AI release or automatic OTA update. [Stable Latest v2.4.0](https://github.com/tahadeab-ai/shelf-pulse-ai/releases/latest) is unchanged; the current weighted development profile is not eligible for distribution.

### Train Custom SKU Models (Google Colab)
[![Open In Colab](https://colab.research.google.com/assets/colab-badge.svg)](https://colab.research.google.com/github/tahadeab-ai/shelf-pulse-ai/blob/main/notebooks/train_yolo11_sku110k_colab.ipynb)

Run `notebooks/train_yolo11_sku110k_colab.ipynb` to train YOLO11 on SKU-110K and export NCNN FP16 weights (`model.ncnn.param`, `model.ncnn.bin`). Evaluate on independent labeled data and verify upstream licensing before replacing app assets or distributing weights.

### Local / CI Verification Build
```bash
git clone https://github.com/tahadeab-ai/shelf-pulse-ai.git
cd shelf-pulse-ai
gh workflow run android-ci.yml
```
Android CI runs the existing native C++ ByteTrack, rotation and RGBA preprocessing regressions, all full-source JVM tests, Android lint, and an unsigned ARM64 release-variant compile with `MODEL_FREE=false`. It never downloads model weights (including historical-release and fallback models), restores prior Gradle packaging caches, installs the APK or uploads an APK artifact, including on manual workflow dispatch. Source-set assets are checked before and after compilation; the audited archive verifier rejects bundled model files, unexpected assets, invalid identity/ABI or signed output. This compile-only APK is not a runnable, distributable or manual-only candidate, and these tests do not demonstrate model inference or accuracy. The separate manual-only packaging/signing workflow remains subject to its own exact source, version, rights, and authorization gates.

---

## Architecture

```mermaid
flowchart TD
    subgraph Capture ["Android Client (Kotlin + Jetpack Compose)"]
        Cam["CameraX Preview & ImageAnalysis<br/>(RGBA_8888 640x480 Keep-Latest)"]
        Scanner["zxing-cpp Barcode Scanner<br/>(EAN-13, EAN-8, UPC, Code128, QR)"]
        HUD["Material 3 HUD Canvas<br/>(Bounding Boxes, Threshold & Controls)"]
        Export["Multi-Format Exports<br/>(PDF RTL, JPEG Proof, CSV BOM, JSON 2.2)"]
    end

    subgraph NativeBridge ["JNI Native Bridge (C++17)"]
        DirectBuf["Reusable Buffers<br/>(kanna_rotate_c4 + Row Stride)"]
    end

    subgraph VisionEngine ["Native Vision Engine (lib_shelfpulse_native.so)"]
        Yolo["YOLO11 NCNN FP16<br/>(NEON CPU / Vulkan GPU)"]
        Parser["Dynamic Tensor Parser ([4+C, N])"]
        Tracker["ByteTrack-cpp (Kalman 8D + LAPJV)"]
        SAHI["Native SAHI Tiling (2x2 / 3x3 + NMS)"]
    end

    subgraph DataSync ["Persistence & Optional Sync"]
        DB[("Room SQLite DB v8<br/>Sessions, SKUs, Sync Queue")]
        SyncMgr["WorkManager SyncAuditWorker"]
        ERP["ERP & Webhooks<br/>(Generic, InvenTree, ERPNext)"]
    end

    Cam --> DirectBuf --> Yolo --> Parser
    Cam --> Scanner --> DB
    Parser --> Tracker --> HUD
    Parser --> SAHI --> HUD
    HUD --> DB --> Export
    DB --> SyncMgr --> ERP
```

Deep engineering breakdowns (CameraX RGBA preprocessing, box unpadding, SAHI tiling, ByteTrack Eigen fix, and CameraX contention guard) live in [docs/ENGINEERING_CHALLENGES.md](docs/ENGINEERING_CHALLENGES.md) and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

---

## Evaluation & Benchmarks

- **Actual API-35 emulator smoke tests** on two CC BY-SA 4.0 crops (`d6583fe`) are documented with full source URLs, crop bounds, and canonical RGB SHA-256 digests in [docs/BENCHMARKS.md](docs/BENCHMARKS.md). Both cases had non-zero count errors (`−2` on detergent, `+2` on maple syrup).
- **Historical Samsung Galaxy Note 10 (`SM-N970U`)** single-pass vs SAHI `2×2` / `3×3` and Live Scan CPU vs Vulkan tables are preserved (marked unverified for current source) in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).
- **Automated test suite:** Native C++ `test_bytetrack.cpp` (`g++ -std=c++17`), sync protocol fixture tests, `DepthAndVarianceTest.kt`, `ViewModelStateTest.kt`, `CsvExporterTest.kt`, `ExportManagerTest.kt`, and `ManifestThemeTest.kt`.

---

## Encrypted Backup & Migration

Android cloud backup and device-to-device transfer are disabled. Use **History → Encrypted inventory backup** to create a passphrase-protected `.spia` archive (12–256 chars) covering sessions, linked scans, catalog, and photos (excluding sync credentials and delivery jobs).

- **Limits:** 10,000 sessions, 500,000 records, 100,000 catalog entries, 8 MiB encoded metadata, 16 MiB per photo, 2 GiB total photo bytes. Restore requires an empty inventory and catalog. These whole-inventory archive limits do not cap normal inventory saves. An over-budget export is rejected without creating a partial backup; the bilingual dialog identifies the measured count or estimated byte/storage budget and its limit. Keep the local inventory intact; do not delete records to fit the archive budget. Partitioned/incremental archives and partial restore are not implemented. CSV/PDF reports are not restorable backups.
- **One-time signing migration from `v2.4.0`:** The previously published APK used a temporary CI debug certificate. A persistent release certificate cannot update it in place; preserve inventory before uninstalling. CSV/JSON/PDF reports are **not** restorable `.spia` archives.
- **Database migration verification (current source):** Compiler-exported Room v6 and v8 schemas are tracked and checked in normal Android CI. The isolated [v6→v8 migration test](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/52234693765) passed on an offline API-35 x86_64 emulator with six synthetic sessions, twelve records and six catalog entries retained, legacy uncertain-delivery state preserved, and actual writer-connection foreign-key/cascade behavior verified. The optional [manual migration regression workflow](.github/workflows/room-migration-v6-v8-actual.yml) can be dispatched on main with its exact reviewed 40-character source SHA; it does not run on every PR or upload APKs/archives. It is pinned to the reviewed v6/v8 schemas and implementation, and requires a reviewed profile update for future schema or compiler changes. This does not establish a lossless migration from the old temporary APK signer, restore of a real user's inventory, or physical-device behavior.
- **OTA updates:** History → App updates checks `release.json` over validated unmetered Wi-Fi with size, SHA-256, and signing identity verification. See [docs/OTA_UPDATES.md](docs/OTA_UPDATES.md).

---

## Limitations

- **Detection accuracy:** Current smoke tests produced count errors on real crops; always verify boxes and visible facings manually before saving.
- **Depth multiplier:** User-entered estimate only — does not detect hidden stock.
- **Physical-device validation:** Emulator screenshots and unit tests do not substitute for physical `arm64-v8a` camera, Vulkan, lifecycle, and ERP deployment verification.
- **Model redistribution:** Exported NCNN weight redistribution terms remain unverified; see [docs/MODEL_CARD.md](docs/MODEL_CARD.md).

---

## Documentation

| Document | Contents |
| --- | --- |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | System architecture, schema 8 storage, and backup recovery |
| [docs/ENGINEERING_CHALLENGES.md](docs/ENGINEERING_CHALLENGES.md) | 5 engineering challenges & native C++ fixes |
| [docs/BENCHMARKS.md](docs/BENCHMARKS.md) | Emulator smoke tests, source credits, and historical SM-N970U tables |
| [docs/INTEGRATIONS.md](docs/INTEGRATIONS.md) | Generic Webhook, InvenTree, and ERPNext specs & payloads |
| [docs/MODEL_CARD.md](docs/MODEL_CARD.md) | Model provenance, metrics, and redistribution terms |
| [docs/MODEL_FREE_INTERIM.md](docs/MODEL_FREE_INTERIM.md) | Manual-only photo audit and limitations |
| [docs/MANUAL_PRERELEASE.md](docs/MANUAL_PRERELEASE.md) | Manual packaging evidence, migration and publication gates |
| [docs/OTA_UPDATES.md](docs/OTA_UPDATES.md) | OTA update manifest and verification flow |
| [docs/APPEARANCE.md](docs/APPEARANCE.md) | Theme & localization coverage |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Contribution and test expectations |

---

## Open-Source Stack

- [Ultralytics YOLO11](https://github.com/ultralytics/ultralytics) · [Tencent NCNN](https://github.com/Tencent/ncnn) · [opencv-mobile](https://github.com/nihui/opencv-mobile) · [ByteTrack](https://github.com/ifzhang/ByteTrack) · [Eigen 3.4.0](https://gitlab.com/libeigen/eigen)
- [zxing-cpp](https://github.com/zxing-cpp/zxing-cpp) (`io.github.zxing-cpp:android`) · [Open Food Facts](https://world.openfoodfacts.org/) · [SKU-110K](https://github.com/eg4000/SKU110K_CVPR19)
- Kotlin 2.0.21, Jetpack Compose, CameraX, Room SQLite schema 8, WorkManager, Material 3

---

## License & NOTICE

- **Application & Native Engine:** Licensed under the [Apache License, Version 2.0](LICENSE) (contains no Ultralytics source code). See [NOTICE](NOTICE) for full attribution and license boundaries.
- **Model asset license:** The exact exported NCNN weights have unverified redistribution terms. Neither the app's Apache-2.0 license nor upstream Ultralytics/SKU-110K terms establish permission to redistribute those specific weights. See the [model card](docs/MODEL_CARD.md) and [model repository](https://huggingface.co/tahadhiab/shelf-pulse-ai).
- **Google Colab Training Notebook:** Uses Ultralytics YOLO11 and SKU-110K under their upstream terms. Running training separately does not establish redistribution permission for the exported weights or an APK that bundles them; see the [model card](docs/MODEL_CARD.md).
