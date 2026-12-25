# ShelfPulse AI — System Architecture & Technical Specification

ShelfPulse AI is a high-performance, 100% offline edge-AI retail inventory counting system. It pairs modern Android technologies (**Kotlin, Jetpack Compose, CameraX, Room SQLite, WorkManager**) with an ultra-optimized native **C++17 Vision Pipeline (YOLO11, NCNN Vulkan, ByteTrack-cpp, zxing-cpp, opencv-mobile, Eigen 3.4)**.

---

## 1. High-Level System Architecture

```mermaid
flowchart TD
    subgraph UI ["Jetpack Compose UI (Material 3)"]
        LiveScan["Live Scan HUD<br/>(CameraX Preview + Telemetry)"]
        SnapVerify["Snap & Verify Viewport<br/>(Pinch-Zoom + Corner Brackets)"]
        BarcodeSheet["Barcode Scanner Sheet<br/>(zxing-cpp + Open Food Facts)"]
        History["Inventory Audit Log<br/>(Room DB + Multi-Export + Sync)"]
    end

    subgraph State ["MVVM Architecture"]
        LiveVM["LiveScanViewModel<br/>StateFlow & Coroutines"]
        SnapVM["SnapVerifyViewModel<br/>MutableState"]
        HistoryVM["HistoryViewModel<br/>Export & Sync Controls"]
        Repo["InventoryRepository<br/>Room DAO Bridge"]
    end

    subgraph JNI ["Zero-Copy JNI Bridge (`native-lib`)"]
        DirectBuf["DirectByteBuffer Planes<br/>(YUV_420_888 Strides & Rotation)"]
        JniBridge["jni_bridge.cpp<br/>Thread-Safe Mutex"]
    end

    subgraph NativeEngine ["C++17 Vision Engine (`lib_shelfpulse_native.so`)"]
        Yolo["Yolo11Ncnn Detector<br/>(Vulkan GPU / OpenMP CPU)"]
        Letterbox["Letterbox Pre/Post Processor<br/>(Dynamic [4+C, N] Tensor)"]
        ByteTrack["ByteTrack Tracker<br/>(Kalman 8D + Eigen LAPJV)"]
        SAHI["Native SAHI 2x2 Tiling<br/>(Slice Extraction + Global NMS)"]
        Embedder["IEmbedder Stub<br/>(Phase-2 MobileNetV3)"]
    end

    subgraph Persistence ["Offline Storage & Multi-Export"]
        RoomDB[("Room SQLite DB v4<br/>Sessions, Items, Catalog")]
        Exporter["ExportManager<br/>(PDF RTL, JPEG Proof, CSV BOM, JSON 2.2)"]
    end

    subgraph EnterpriseSync ["Enterprise Integrations"]
        WorkMgr["WorkManager<br/>SyncAuditWorker"]
        Connectors["InventorySyncConnector<br/>(Generic Webhook, InvenTree, ERPNext)"]
    end

    LiveScan --> LiveVM
    SnapVerify --> SnapVM
    SnapVerify --> BarcodeSheet
    History --> HistoryVM
    HistoryVM --> Repo
    LiveVM --> DirectBuf
    SnapVM --> JniBridge
    DirectBuf --> JniBridge
    JniBridge --> NativeEngine
    NativeEngine --> Yolo
    Yolo --> Letterbox
    Yolo --> ByteTrack
    Yolo --> SAHI
    ByteTrack --> JniBridge
    SAHI --> JniBridge
    JniBridge --> LiveVM
    LiveVM --> Repo
    SnapVM --> Repo
    Repo --> RoomDB
    RoomDB --> Exporter
    RoomDB --> WorkMgr
    WorkMgr --> Connectors
```

---

## 2. Native C++17 Vision Engine

The native engine is located in `app/src/main/cpp/` and compiled as a shared library (`lib_shelfpulse_native.so`) targeting `arm64-v8a` with `-O3` vectorization, OpenMP multithreading, and Vulkan GPU acceleration.

### A. Dynamic Class Count & Tensor Layout Parser (`yolo11_ncnn.cpp`)
Ultralytics YOLO11 NCNN exports generate an output layer (`out0`) containing predicted boxes and class scores.
1. **Dynamic Tensor Shape:**
   - Ultralytics exports format tensors as `[Channels, Anchors]` where Channels = $4 + \text{num\_classes}$ and Anchors = $8400$ (for $640 \times 640$ inputs).
   - `yolo11_ncnn.cpp` inspects `out0.c`, `out0.h`, `out0.w`, and `out0.d` at runtime:
     $$\text{num\_classes} = \text{channels} - 4$$
   - This ensures **zero-code-change switching** between baseline 80-class COCO smoke-test models and fine-tuned 1-class SKU-110K retail models.
2. **Sigmoid Activation:**
   - Ultralytics PNNX exports already activate class confidence scores with sigmoid inside the computational graph. The C++ parser directly reads raw probabilities without duplicate activation.
3. **Exact Letterbox Reversal & Normalization (v2.0.1 Fix):**
   - Coordinates $[cx, cy, w, h]$ are transformed from letterboxed dimensions ($640 \times 640$) back to the unpadded original image coordinate space:
     $$x_{\text{unpad}} = \frac{cx - 0.5w - \text{pad}_w}{\text{scale}}, \quad y_{\text{unpad}} = \frac{cy - 0.5h - \text{pad}_h}{\text{scale}}$$
   - Normalized coordinates $[0.0, 1.0]$ are computed relative to the **original unpadded image dimensions** $(W_{\text{orig}}, H_{\text{orig}})$:
     $$x1 = \text{clamp}\left(\frac{x_{\text{unpad}}}{W_{\text{orig}}}, 0.0, 1.0\right), \quad y1 = \text{clamp}\left(\frac{y_{\text{unpad}}}{H_{\text{orig}}}, 0.0, 1.0\right)$$
   - This eliminates coordinate drift and guarantees bounding boxes remain perfectly aligned with image features, preventing boxes from bleeding into letterbox bars.

### B. High-Precision Real ByteTrack-cpp (`bytetrack/`)
Real-time video tracking requires temporal consistency to prevent duplicate counting as items pass through the camera frame:
- **Kalman Filter (8-Dimensional State Vector):**
  $$x = [c_x, c_y, a, h, \dot{c}_x, \dot{c}_y, \dot{a}, \dot{h}]^T$$
  where $c_x, c_y$ is the bounding box center, $a = w/h$ is the aspect ratio, $h$ is height, and their corresponding velocities.
- **Tuned Thresholds (v2.0.1):**
  - $\text{track\_thresh} = 0.25f$, $\text{high\_thresh} = 0.30f$, $\text{track\_buffer} = 60$ frames.
  - Normalized minimum box area threshold: $\text{min\_box\_area} \le 0.0001f$, preventing dropping of small normalized retail boxes.
- **Two-Stage Association (LAPJV via Eigen 3.4.0):**
  1. **First Association:** Matches high-confidence detections ($\text{score} \ge \text{track\_thresh}$) with existing confirmed tracks using Intersection over Union (IoU) distance matrix solved by the Jonker-Volgenant algorithm (`lapjv`).
  2. **Second Association:** Unmatched tracks are associated with remaining low-confidence detections ($\text{high\_thresh} > \text{score} \ge \text{low\_thresh}$) to recover partially occluded products.
  3. **Track Lifecycle:** Unmatched high-confidence detections initiate new track candidates; unmatched tracks are maintained for $60$ frames (`track_buffer`) before deletion.

---

## 3. Viewport Geometry & Coordinate Mapping (`CoordinateMapper.kt`)

In Android Jetpack Compose, an image displayed with `ContentScale.Fit` creates letterbox or pillarbox bars when the image aspect ratio differs from the Canvas aspect ratio.

`CoordinateMapper.kt` provides deterministic, sub-pixel mathematical translation between normalized coordinates and screen pixels:

```
+-------------------------------------------------------+
| Canvas Height (canvasH)                               |
|   +-----------------------------------------------+   |
|   | Pillarbox Offset (offsetY)                    |   |
|   +-----------------------------------------------+   |
|   | Rendered Image Viewport                       |   |
|   | (drawnWidth = imgW * scale, drawnHeight = ...) |   |
|   |                                               |   |
|   |   [x1, y1] --------+                          |   |
|   |      |   Bounding  |                          |   |
|   |      +-------- [x2, y2]                       |   |
|   +-----------------------------------------------+   |
|   | Pillarbox Offset (offsetY)                    |   |
|   +-----------------------------------------------+   |
+-------------------------------------------------------+
```

1. **Scale Factor & Viewport Computation:**
   $$\text{scale} = \min\left(\frac{\text{canvasW}}{W_{\text{img}}}, \frac{\text{canvasH}}{H_{\text{img}}}\right)$$
   $$\text{drawnW} = W_{\text{img}} \times \text{scale}, \quad \text{drawnH} = H_{\text{img}} \times \text{scale}$$
   $$\text{offsetX} = \frac{\text{canvasW} - \text{drawnW}}{2}, \quad \text{offsetY} = \frac{\text{canvasH} - \text{drawnH}}{2}$$
2. **Normalized Box to Canvas Projection:**
   $$\text{left} = \text{offsetX} + x_1 \times \text{drawnW}, \quad \text{top} = \text{offsetY} + y_1 \times \text{drawnH}$$
   $$\text{right} = \text{offsetX} + x_2 \times \text{drawnW}, \quad \text{bottom} = \text{offsetY} + y_2 \times \text{drawnH}$$
3. **Screen Tap to Normalized Image Inversion:**
   $$x_{\text{norm}} = \frac{\text{tapX} - \text{offsetX}}{\text{drawnW}}, \quad y_{\text{norm}} = \frac{\text{tapY} - \text{offsetY}}{\text{drawnH}}$$
   If $\text{tapX} < \text{offsetX}$ or $\text{tapX} > \text{offsetX} + \text{drawnW}$ (or along the Y axis), the tap falls on letterbox bars and returns `null`, preventing phantom $+1/-1$ tally modifications.

---

## 4. Media Studio: Native SAHI 2x2 & 3x3 Ultra Tiling & Video Walkthrough Audit (v2.3.0)

### A. Native C++17 SAHI Tiling (`detect_tiled` in `yolo11_ncnn.cpp`)
High-resolution shelf photographs suffer from scale disparity: small retail products (~30–50px) vanish when downsampled to a standard $640 \times 640$ model input. ShelfPulse AI implements a native C++17 **Slicing Aided Hyper Inference (SAHI)** pipeline supporting both $2 \times 2$ (5 passes) and $3 \times 3\ \text{Ultra}$ (10 passes):

```mermaid
flowchart TD
    Raw["High-Res Image (up to 2048px)"] --> Mode{"SAHI Grid Mode"}
    Mode -- "2x2 Tiling (5 passes)" --> Slices2["4 Overlapping Tiles (20% overlap)<br/>+ 1 Full Overview Pass"]
    Mode -- "3x3 Ultra (10 passes)" --> Slices3["9 Overlapping Tiles (20% overlap)<br/>+ 1 Full Overview Pass"]
    Slices2 --> Inf["Tile Inferences @ 640px<br/>(Kryo 485 OpenMP CPU / Vulkan)"]
    Slices3 --> Inf
    Inf --> GeoFilter["Geometric False-Positive Filter:<br/>area ≤ 0.45 & 0.125 ≤ aspect_ratio ≤ 8.0"]
    GeoFilter --> Map["Coordinate Remapping to Root Space:<br/>x_orig = (x_tile + tile_x_offset) / W_orig<br/>y_orig = (y_tile + tile_y_offset) / H_orig"]
    Map --> GNMS["Global NMS Pass<br/>(IoU threshold = 0.45)"]
    GNMS --> Merged["Deduplicated Detections (+31.6% to +48% Recall)"]
```

1. **Slice Geometry Formulation:**
   Given an image of dimensions $W \times H$, grid size $G \in \{2, 3\}$, and overlap ratio $\rho = 0.20$:
   $$W_{\text{slice}} = \left\lceil \frac{W \cdot (1 + \rho \cdot (G - 1))}{G} \right\rceil, \quad H_{\text{slice}} = \left\lceil \frac{H \cdot (1 + \rho \cdot (G - 1))}{G} \right\rceil$$
   Tile steps along each axis are computed to evenly distribute the overlap across the $G$ segments.
2. **Global Overview Pass:**
   In addition to the $G \times G$ overlapping tiles, an overview pass of the entire downscaled image is executed to capture large objects spanning multiple tiles.
3. **Smart Geometric False-Positive Filtering:**
   Before accumulating candidate boxes, C++ post-processing filters out geometrically impossible shapes that typically represent shelf rails, wall signs, or floor borders:
   - Area constraint: $\text{box\_area} \le 0.45 \times \text{frame\_area}$ (eliminates giant background regions).
   - Aspect ratio constraint: $0.125 \le \frac{w}{h} \le 8.0$ (eliminates thin horizontal shelf bars or vertical partition seams).
4. **Global Non-Maximum Suppression (Global NMS):**
   Raw candidate boxes from all passes are accumulated into a contiguous buffer and filtered using greedy NMS with $\text{IoU} = 0.45$, merging seam duplicates.

### B. Video Walkthrough Audit Architecture
Designed for handheld video recording of supermarket aisles:
1. **Photo Picker Integration:** Uses Android's modern `ActivityResultContracts.PickVisualMedia` with `VideoOnly`, requiring zero storage permission declarations in `AndroidManifest.xml`.
2. **Background Sampling Coroutine:** Executes on `Dispatchers.Default` at a controlled 4 FPS rate (`FRAME_INTERVAL_MS = 250L`) using `MediaMetadataRetriever.getScaledFrameAtTime(timeUs, OPTION_CLOSEST, 640, 640)` with user toggle between 320px Fast and 640px HD.
3. **Software ARGB_8888 Memory Bridge:** Automatically checks and copies hardware buffers to non-hardware `ARGB_8888` bitmaps, ensuring 100% crash-free NDK `AndroidBitmap_lockPixels` safety.
4. **ByteTrack-cpp Continuity:** Immediate track activation on frame 1 (`frame_id == 1` or high-confidence detections) assigns sequential positive track IDs without waiting for multi-frame confirmation, solving 0-tracked counts on short video clips. Coordinates operate cleanly in $[0.0f, 1.0f]$ normalized space.

---

## 5. Offline Barcode Scanner & Open Food Facts (`zxing-cpp`)

To bind physical products to counts, ShelfPulse AI v2.1.0 integrates an embedded, offline C++17 barcode reader:

- **Engine:** `io.github.zxing-cpp:android:2.3.0` (Apache-2.0 license).
- **Supported Formats:** EAN-13, EAN-8, UPC-A, UPC-E, Code 128, QR Code.
- **Zero Cloud Footprint:** Runs 100% locally on CameraX image frames via `BarcodeScannerHelper.kt`.
- **Online Enrichment Fallback (`OpenFoodFactsClient.kt`):**
  - When network is connected, queries `GET https://world.openfoodfacts.org/api/v2/product/{barcode}.json?fields=product_name,brands,quantity`.
  - Built with lightweight `HttpURLConnection` with a strict 5-second timeout and custom User-Agent (`ShelfPulseAI/2.1 (Android)`).
  - Gracefully falls back to manual SKU name entry if offline or if product is unlisted.
- **Product Catalog Persistence:** Persisted in Room table `product_catalog` with expected stock and unit prices.

---

## 6. Enterprise Multi-Format Export Suite (`ExportManager.kt`)

Audits can be shared or archived in 4 complementary formats via Android `FileProvider`:

1. **PDF Audit Report:**
   - Generated with native Android `android.graphics.pdf.PdfDocument` (A4 standard format: $595 \times 842$ pt).
   - Bi-directional text layout: handles English and Arabic Right-to-Left (RTL) typography with correct text alignment and line breaks.
   - Includes summary header, barcode / SKU info, variance analysis, and itemized detection log.
2. **Annotated Proof Photo (JPEG):**
   - High-resolution canvas rendering of the shelf photograph with emerald bounding boxes and index pills.
   - Bottom audit metadata banner displaying timestamp, session ID, total count, barcode, and operator notes.
3. **Excel-Compatible CSV:**
   - Pre-pended with UTF-8 Byte Order Mark (`\uFEFF`) to ensure Microsoft Excel correctly parses Arabic and international characters without encoding corruption.
4. **Standardized JSON (Schema 2.2):**
   - Complete machine-readable session dump including normalized bounding box coordinates $[x1, y1, x2, y2]$, confidence scores, SKU metadata, and variance metrics.

---

## 7. Pluggable ERP & Webhook Integrations (v2.2.0)

ShelfPulse AI v2.2.0 connects directly to modern enterprise ERPs, warehouse management systems, and workflow engines.

```mermaid
flowchart TD
    Session["Inventory Session<br/>(Audit Complete)"] --> Prefs{"Auto-Sync<br/>Enabled?"}
    Prefs -- Yes --> Worker["SyncAuditWorker<br/>(One-Time WorkRequest)"]
    Prefs -- No --> Local["Session Saved<br/>(Status: LOCAL_ONLY)"]
    Worker --> Constraints{"Network Connected?"}
    Constraints -- No --> Retry["WorkManager Backoff<br/>(Status: QUEUED)"]
    Constraints -- Yes --> Connector["HttpSyncConnector.pushSession()"]
    Connector --> Format{"PayloadFormatter Preset"}
    Format --> GW["GENERIC_WEBHOOK<br/>(n8n, Zapier, Custom POS)"]
    Format --> IT["INVENTREE_REST<br/>(InvenTree Stock Count)"]
    Format --> EN["ERPNEXT_STOCK_RECONCILIATION<br/>(ERPNext Ledger)"]
    Connector -- HTTP 2xx --> Synced["Room DB v4<br/>(Status: SYNCED)"]
    Connector -- HTTP Error --> Failed["Room DB v4<br/>(Status: FAILED)"]
    Failed --> ManualRetry["History Screen<br/>Tap Pill to Retry"]
    ManualRetry --> Worker
```

### Connector Presets & Payload Architecture
- **`GENERIC_WEBHOOK`**: Standardized JSON event payload (`inventory.audit.completed`) compatible with n8n, Zapier, Make, and custom HTTP endpoints.
- **`INVENTREE_REST`**: Formatted for InvenTree `/api/stock/count/` endpoint (`barcode`, `quantity`, `notes`).
- **`ERPNEXT_STOCK_RECONCILIATION`**: Formatted for ERPNext Stock Reconciliation doctype (`item_code`, `qty`, `valuation_rate`).
- **Security:** Bearer token authentication stored locally via encrypted `SharedPreferences`.

---

## 8. Room Database Evolution & Migration History

ShelfPulse AI provides explicit forward SQLite migrations. New builds fail closed on unsupported schema changes instead of destructively recreating the inventory database. Compatibility with older installed binaries is not guaranteed:

| DB Version | Release | Changes / Migration Logic |
| :--- | :--- | :--- |
| **v1** | v1.0.0 | Initial tables: `inventory_sessions` (`id`, `timestamp`, `totalCount`, `operatorNotes`, `imageUri`), `count_items` (`id`, `sessionId`, `x1`, `y1`, `x2`, `y2`, `confidence`, `trackId`, `isManual`, `skuId`, `embeddingBlob`). |
| **v2** | v2.0.0 | `MIGRATION_1_2`: Added Media Studio fields to `inventory_sessions`: `mode TEXT NOT NULL DEFAULT 'STILL'`, `rawBoxCount INTEGER NOT NULL DEFAULT 0`, `mergedBoxCount INTEGER NOT NULL DEFAULT 0`, `tileCount INTEGER NOT NULL DEFAULT 1`, `durationMs INTEGER NOT NULL DEFAULT 0`. |
| **v3** | v2.1.0 | `MIGRATION_2_3`: Created `product_catalog` table (`barcode PRIMARY KEY`, `name`, `brand`, `expectedStock`, `unitPrice`, `updatedAt`). Added SKU binding columns to `inventory_sessions`: `barcode TEXT`, `productName TEXT`, `expectedStock INTEGER`, `unitPrice REAL`. |
| **v4** | v2.2.0 | `MIGRATION_3_4`: Added background sync tracking to `inventory_sessions`: `syncStatus TEXT NOT NULL DEFAULT 'LOCAL_ONLY'`, `lastSyncedAt INTEGER`. |
| **v5** | v2.2.0 | `MIGRATION_4_5`: Added internal session photo path: `photoPath TEXT`. Managed by `SessionPhotoStore.kt` in private internal storage (`session_photos/session_<id>.jpg`) and embedded in PDF reports. |
| **v6** | v2.3.0 | `MIGRATION_5_6`: Added shelf depth multiplier: `depthMultiplier INTEGER NOT NULL DEFAULT 1` to compute rear product quantities. |
| **v7** | Unreleased candidate | `MIGRATION_6_7`: Adds `syncConnectionId`, monotonic `syncRevision`, and non-secret `syncRecipientLabel`; creates `sync_uncertain_recipients`, keyed by session and opaque receiver (explicit unknown legacy sentinel), to preserve one unresolved-receiver record independently of the next request. Legacy queued/failed deliveries are marked UNCERTAIN and require review; inventory, scan records and product catalog are preserved. |

| **v8** | Unreleased candidate | `MIGRATION_7_8`: Adds a local recipient-scoped settlement audit; preserves every existing session, record, catalog entry and unresolved recipient. |

### Local inventory retention and encrypted portable backup (schema-8 candidate)

The application declares `android:allowBackup="false"`, legacy full-backup exclusions and Android 12+ cloud/device-transfer exclusions for the app data domains. Inventory sessions, scan records, catalog and photos remain in local application storage. Clearing data, uninstalling or device loss can erase the only local copy. The unreleased candidate provides a separate, user-initiated inventory archive; it is not an automatic OS backup, a whole-app clone or a rollback APK. CSV/JSON/PDF/annotated image exports remain non-restorable reports.

- **Export:** History → Encrypted inventory backup → Prepare encrypted backup. The user enters and repeats a 12–256-character passphrase. Room captures inventory through a dedicated read boundary; the export is built and authenticated in app-private temporary storage before Android `CreateDocument`. The chosen destination is written, closed and read back; exact size and SHA-256 must match before the UI reports success. Use a local storage provider for offline operation. The picker can also expose cloud providers, which may upload the encrypted document.
- **Format:** `.spia` v1 uses PBKDF2-HMAC-SHA256 (600,000 iterations, random 128-bit salt) and AES-256-GCM with distinct frame nonces. Authenticated metadata contains the inventory graph and photo descriptors; each photo and the footer are authenticated. Hard limits include 8 MiB metadata, 16 MiB per photo and 2 GiB total photo bytes, plus row limits. Missing or changed source photos fail export. The passphrase is not saved and is required for every restore; ShelfPulse cannot recover it.
- **Restore:** `OpenDocument` selects the encrypted archive. It must authenticate completely and stage verified photos privately before a preview is shown. Only an explicit confirmation can start restoration. The repository checks empty inventory and catalog before restoration and again inside the insertion transaction. The transaction allocates fresh local session and scan-record IDs, remaps the archive graph, and copies verified photos under the new session IDs in a separate private namespace; the archive's IDs are relationship keys only. Photo copying is bounded and cancellation-aware, but large archives can hold the empty-inventory write transaction for longer. Committed photo references are checked before cleanup. No existing inventory is overwritten; no connection settings, credentials, recipient identities or delivery jobs are restored. Possible past deliveries become UNCERTAIN (unknown recipient); other rows become HELD. No automatic sync is requested.
- **Capacity and interrupted captures:** The v1 format has hard ceilings of 10,000 sessions, 500,000 records, 100,000 catalog entries, 8 MiB encoded metadata, 16 MiB per photo and 2 GiB total photo bytes. Ordinary inventory saves are not capped by the archive format. A larger or metadata-heavy inventory cannot necessarily be exported as one archive; no incremental/partitioned restore is implemented. Export reports separately and retain original app data if preparation fails; do not delete inventory merely to meet archive limits. Only photos attached by a committed database path are included. Startup cleanup preserves a normal candidate photo whenever its local session ID still exists, even if the path was not attached before a crash. Such files are not automatically reattached or included because completeness is unverified. A deliberate deletion is blocked atomically while a delivery is SENDING/UNCERTAIN/FAILED or any unresolved recipient remains; protection is checked in the same transaction as deletion, not only in the UI.
- **Failure semantics:** A cancelled or failed export, or an interruption such as process death, can leave an empty, partial or unverified destination document. Do not use it unless export reports read-back verification; the app does not delete that destination or retry automatically. A failed or cancelled restore may have committed before its result was observed, so review History before any retry. Only explicitly selected documents are read/written. Private operation handles are closed after their workers drain; known orphan staging is reclaimed at startup. Keep a verified archive and passphrase separately from the device.

The [Android CI run 51530385751](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51530385751) passed for production candidate `f83bf1648de0814800884aab03d26b647c3d9759`. The [API-35 x86_64 offline emulator run 51536208946](https://github.com/tahadeab-ai/shelf-pulse-ai/actions/runs/51536208946) exercised the same candidate on test branch commit `25cd4f001988907b0262ef52d4a147e726e7b8ee`: real English and Arabic History flows, actual Android CreateDocument/OpenDocument, picker cancellation, verified encrypted export, authenticated preview without mutation, explicit restore into empty inventory, and a restored synthetic row held without pending sync. A separate isolated in-memory Room/JCA fixture on that run verifies linked scans, catalog, exact photo bytes, tamper rejection and rejection of restore without confirmation or into non-empty inventory. The bilingual UI fixture uses one synthetic session per locale, not a real store inventory. Physical ARM64/Samsung testing, process-death recovery, cloud-provider compatibility and production signing/release verification remain outside this evidence.

A delivery that may have reached an earlier receiver is recorded separately from the next request. History permits explicit recipient-scoped operator confirmation of external reconciliation, only against the exact reviewed session revision and ledger entry when no send is queued or in progress. An unknown recipient requires a separate all-possible-recipients acknowledgement. The transaction records an audit entry and retires only that unresolved entry; the last unresolved UNCERTAIN/FAILED session becomes HELD, not SYNCED. No receiver contact, worker, automatic retry or deletion follows. The local audit survives requeue and future uncertain deliveries; deliberate session deletion also deletes its local audit. Portable archives omit settlement and recipient details and retain a conservative possible-delivery bit, requiring fresh review after restore. A manual retry is a new revision-bound authorization and never clears the earlier uncertainty; confirmed requeue/hold or a later successful write does not prove the first outcome. Temporary secure-storage reads that fail closed defer a queued send; when the same receiver is readable again the original authorization can proceed. A confirmed replacement or disconnect holds the old receiver's pending rows for review. After removing the credentials and legacy store, Disconnect records a nonsecret local revocation marker; even if Keystore access or marker cleanup remains blocked, only confirmed removal permits retiring queued IDs when the secure store is unreadable. Local recovery snapshots queued connection IDs before reading the current binding and holds only exact retired QUEUED IDs, without network access. Startup and History can repeat this recovery after interruption. Replacement IDs are never reused; in-flight and uncertain deliveries and their recipient ledger are not settled by this maintenance.

### Forward-only recovery after the schema-8 upgrade

Do **not** downgrade, reinstall the older v2.4.0/schema-6 APK over an upgraded installation, clear application data, or uninstall to recover from an issue. The historical binary used Room destructive fallback and cannot safely open schema 8; the new binary cannot retroactively change that behavior. Android's ordinary update version-code protection is an additional boundary, not a substitute for database recovery.

The release gate is a signed forward-compatible recovery APK with the same application ID and signing certificate, a monotonically higher version code than the affected build, schema 8 (or an explicit forward migration), and automatic destructive migration disabled. Preserve the original database and session photos; retain a verified encrypted inventory archive as an independent copy, not as a claim of a full app-state backup. Do not re-enable auto-sync or replay uncertain rows automatically. Before any rollout, exercise an isolated upgrade/recovery fixture with pre-existing schema-6 sessions, linked scan records and catalog entries; reopen the resulting schema-8 database from the recovery build and verify those rows and an additional post-upgrade session remain intact. This recovery-build acceptance is pending and must not be represented as a verified rollback. No old APK is a recovery artifact.


---

## 9. Shelf Depth Multiplier & Financial Valuation (v2.3.0)

In physical retail environments, products sit in rows behind the front-facing item. ShelfPulse AI introduces the **Shelf Depth Multiplier** ($1\times$ to $20\times$, default $1\times$):

$$\text{totalCount} = \text{frontFacings} \times \text{depthMultiplier}$$
$$\text{variance} = \text{totalCount} - \text{expectedStock}$$
$$\text{totalFinancialValue} = \text{totalCount} \times \text{unitPrice}$$

- **Real-Time HUD Stepper:** Operators adjust depth with `-` / `+` chips on `SnapVerifyScreen.kt`, instantly recomputing total units and variance before saving.
- **Export Consistency:** The depth multiplier and computed total count are propagated across PDF reports, CSV BOM exports, JSON schema 2.3, and ERP payloads.

---

## 10. In-App Bilingual Localization Architecture (v2.3.0)

ShelfPulse AI supports complete in-app locale switching between **English (LTR)** and **Arabic / العربية (RTL)** without changing the host Android OS system language:

1. **Per-App Language API:** Built on `androidx.appcompat:appcompat:1.7.0` and `AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(langTag))`.
2. **Persistence:** Android's `AppLocalesMetadataHolderService` declared in `AndroidManifest.xml` automatically persists the selected locale across application process lifecycles.
3. **UI Integration:** Accessible via a compact globe button in the top app bar and in the Settings & Integrations sheet.
4. **Complete RTL Layout:** All components dynamically adapt layout directions (`LayoutDirection.Rtl`), margins, and alignments.

---

## 11. Localhost HTTP Integration Testing Architecture (v2.3.0)

To ensure enterprise-grade stability for ERP and Webhook synchronization without external network dependencies, `SyncIntegrationTest.kt` utilizes the JDK built-in HTTP server:

```mermaid
flowchart LR
    Test["SyncIntegrationTest<br/>(JUnit 4)"] --> Ephemeral["HttpServer.create()<br/>(127.0.0.1:0 Ephemeral Port)"]
    Ephemeral --> Connector["HttpSyncConnector<br/>(Client Under Test)"]
    Connector -->|HTTP POST| Ephemeral
    Ephemeral --> Assertions["Server Handler Assertions:<br/>1. Method == POST<br/>2. Header: Authorization & Content-Type<br/>3. Body: depthMultiplier, totalCount, variance<br/>4. Status: 200, 201, 401, 500"]
```

- **Zero External Dependencies:** Uses standard JVM `java.net.ServerSocket`, requiring zero additional Gradle dependencies or MockWebServer bloat.
- **Port Collision Immune:** Binds to `InetSocketAddress("127.0.0.1", 0)`, allowing the OS kernel to assign an ephemeral free port.
- **Full Coverage:** Validates `GENERIC_WEBHOOK`, `INVENTREE_REST`, `ERPNEXT_STOCK_RECONCILIATION`, header formats, JSON schemas, and error code propagation.

---

## 12. Phase-2 Roadmap: SKU Embedding & Catalog Matching

The native architecture exposes an extensible `IEmbedder` interface in `interfaces.h`:
```cpp
class IEmbedder {
public:
    virtual ~IEmbedder() = default;
    virtual std::vector<float> extractEmbedding(const cv::Mat& crop) = 0;
};
```

1. **Lightweight Feature Extractor:** Integration of MobileNetV3 / EfficientNet-Lite trained on metric learning (Triplet Loss / ArcFace) to generate 128-D or 256-D feature vectors per detected bounding box.
2. **On-Device Cosine Similarity:** In-memory vector index comparing box embeddings against retail SKU catalog embeddings to classify specific products (e.g. *Beverage Brand A 330ml* vs *Brand B 330ml*).
3. **Database Schema Preparedness:** The Room `count_items` schema already includes nullable `skuId: String?` and `embeddingBlob: ByteArray?` columns for seamless backward-compatible database migrations.
