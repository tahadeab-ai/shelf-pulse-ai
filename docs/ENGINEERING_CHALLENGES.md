# Engineering Challenges & Implementation Notes

On-device computer vision requires careful preprocessing, geometry, tracking, and lifecycle engineering. The following describes implementation techniques in ShelfPulse AI, not current performance guarantees:

## 1. CameraX RGBA_8888 Native Preprocessing
- **Challenge:** CameraX YUV_420_888 planes have platform-specific row strides and rotations; repeated color conversion can be costly.
- **Solution:** `ImageAnalysis` uses `OUTPUT_IMAGE_FORMAT_RGBA_8888`; the native JNI bridge uses NCNN's `kanna_rotate_c4` and row-stride handling to avoid unnecessary conversion and allocation. Timing depends on the device and has not been remeasured on the current source.

## 2. Sub-Pixel Bounding Box Alignment & Dynamic Aspect Ratios
- **Challenge:** YOLO models require fixed square letterboxed inputs (320×320 or 640×640). When rendering detections back onto arbitrary phone screens (16:9, 20:9, 19.5:9) with pinch-to-zoom, bounding boxes drifted and floated outside products.
- **Root-Cause Solution:** Integrated mathematical unpadding inside C++ `yolo11_ncnn.cpp`: bounding boxes are normalized to `[0.0, 1.0]` relative to the original unpadded sensor coordinate system before crossing the JNI boundary. On the UI layer, `CoordinateMapper.kt` applies strict letterbox aspect math with clamping, to preserve coordinate mapping across orientations and zoom; physical-device behavior still requires validation.

## 3. Small Dense Product Recall via Native SAHI 3x3 Ultra Tiling
- **Challenge:** Large retail shelves and warehouse racks contain 100+ tiny products (occupying as little as 20×30 pixels). Standard single-pass 640px inference downsizes products below the receptive field, missing occluded items in the distance.
- **Root-Cause Solution:** Implemented native C++ Slicing Aided Hyper Inference (SAHI). `SAHI 3x3 Ultra` slices the image into 9 overlapping sub-windows (20% overlap) plus 1 global overview (10 total inferences), shifting window coordinates back to global canvas and merging candidate clusters via high-speed IoU NMS. Geometric filtering is intended to suppress some shelf rails, wall signs and seam artifacts. More boxes are not necessarily more correct products: the historical 57/75/101 counts lacked matched ground-truth annotations.

## 4. ByteTrack Eigen Fixed-Vector Bug & Standalone C++ CI Test
- **Challenge:** In Live Scan and Video Audit, `SnapVerify` accurately detected 57–101 products, but multi-object tracking returned `0 Active Tracks` / `0 Unique Products Tracked`.
- **Root-Cause Solution:** In `STrack::tlwh()`, Kalman state `mean` is defined as `Eigen::Matrix<float, 1, 8, Eigen::RowMajor>`. Because it is a fixed-size Eigen vector, `mean.size()` is a compile-time constant of `8` and **never `0`**. The check `if (mean.size() == 0) return _tlwh;` evaluated to `false` for new, unactivated detections, returning `w = 1e-4, h = 1e-4` (`area = 1e-8 <= 1e-7`) which got silently discarded by `BYTETracker::update()`.
- **Fix & Guard:** Replaced the condition with `if (!is_activated) return _tlwh;` and added a standalone native C++ test (`app/src/main/cpp/tests/test_bytetrack.cpp`) running in GitHub Actions CI with `g++ -std=c++17` on Ubuntu, guarding this specific activation regression. Occlusion and detector/tracker errors can still cause missed or duplicate tracks.

## 5. Unified Workflows & CameraX Hardware Contention Guard
- **Challenge:** When scanning barcodes inside live camera modes, CameraX would fail or crash because physical Android devices allow only one active client per back camera sensor. Furthermore, SKU linking and Depth Multiplier were previously fragmented across modes.
- **Root-Cause Solution:** The three modes share SKU/depth and explicit-save concepts. Camera lifecycle and tracker ownership guards release resources before transitioning between camera, video and barcode use; a real phone must still be tested for hardware contention and recovery.
