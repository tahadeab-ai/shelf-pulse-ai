# Paired CPU and Vulkan shelf-count evaluation

This is a reproducible comparator, not a device benchmark result. Run both modes
on the same labeled shelf clips, with the same app commit, model and weights
digest, input size, tracking settings, and clip order. Include crowded shelves,
partial occlusion, empty shelves, and reentry after the camera leaves the same
products. Label the unique visible inventory across the complete clip before
running the app. An item that disappears and reappears still counts once.
Completely hidden items with no appearance are out of scope. Keep the depth
multiplier at one. Assign each clip one primary scenario (`dense`, `occlusion`,
`empty` or `reentry`) and record any secondary conditions separately.

On an authorized device, identify the model, Android version and SoC without
collecting a serial or personal content. Record the timing boundary (e.g. frame
received to count returned), warm-up, number of repetitions, and thermal
conditions. Use the same timing boundary and repetition policy for both modes.
In Video Audit, confirm the active backend from its telemetry badge after
processing starts (fed by the native GPU-active flag), not from the setting
used to request the backend. Discard and report runs with a fallback, unknown
backend, or incomplete video separately. A match validates the reported
active configuration, not the execution device of every network operator.
Use a stable clip ID (not a filename containing private details) and preserve
the exact input set.

For a reproducible first hardware run, use one phone and 3 measured passes
per clip per backend after one warm-up per backend. Keep the camera input
fixed by replaying the exact same video. Alternate backend order between
clips and allow the device to cool to a comparable state. Use Video Audit's
final unique track count, record all per-run counts and latency separately,
then put their medians in the paired CSV. For quick timing, measure elapsed
time from Start Audit to completed results, including decode and UI work;
do not label it native inference latency. Flag unstable per-run counts and
report them alongside the median. Record failures, planned clips and valid
paired clips so the denominator is explicit.

```csv
clip_id,scenario,expected,cpu_count,vulkan_count,cpu_ms,vulkan_ms,cpu_backend,vulkan_backend
synthetic-only,dense,12,11,12,35,20,cpu,vulkan
```

```sh
python3 scripts/evaluate_shelf_counts.py paired-counts.csv
python3 -m unittest discover -s scripts/tests -p test_evaluate_shelf_counts.py
```

Record one decided count and representative per-clip latency per mode for every
clip. Report missed clips separately, not as silently discarded observations.
The script reports MAE in items, signed error, exact-match rate, and median of the
provided per-clip latencies both overall and per represented scenario. It does not measure camera FPS, thermal stability,
or infer statistical significance. The example row is synthetic.

## Native tracking regression: temporary loss

Android CI feeds synthetic detections directly into the production ByteTrack wrapper. A recent same-class track can retain its ID only when the overlap is high (IoU at least 0.70), the frame-index gap is at most eight and within the configured lost buffer, and the match is unique in both directions. Active tracks are matched first. The regression covers a short occlusion, stable next frame, and refusal to reuse the ID for distant, differently classified, ambiguous, low-confidence, and long-absent detections. See the [upstream ByteTrack reactivation implementation](https://github.com/FoundationVision/ByteTrack/blob/main/yolox/tracker/byte_tracker.py) for the underlying lost-track concept.

A retained ID is not proof of product identity. This does not compensate for camera motion or deduplicate a shelf revisited after a long absence. The bounds are a conservative starting policy, not tuned on physical clips. Evaluate both overcount from duplicate IDs and undercount from incorrectly merged IDs on annotated clips before treating the count as inventory.
