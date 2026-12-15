# Paired CPU and Vulkan shelf-count evaluation

This is a reproducible comparator, not a device benchmark result. Run both modes
on the same labeled shelf clips, with the same app commit, model and weights
digest, input size, tracking settings, and clip order. Include crowded shelves,
partial occlusion and empty shelves. Label the true front-facing inventory in
each clip independently before running the app. Keep depth multiplier at one.

On an authorized device, identify the model, Android version and SoC without
collecting a serial or personal content. Record the timing boundary (e.g. frame
received to count returned), warm-up, number of repetitions, and thermal
conditions. Use the same timing boundary and repetition policy for both modes.
Do not report Vulkan results if the app fell back to CPU. Use a stable clip ID
(not a filename containing private details) and preserve the exact input set.

```csv
clip_id,expected,cpu_count,vulkan_count,cpu_ms,vulkan_ms
synthetic-only,12,11,12,35,20
```

```sh
python3 scripts/evaluate_shelf_counts.py paired-counts.csv
python3 -m unittest discover -s scripts/tests -p test_evaluate_shelf_counts.py
```

Record one decided count and representative per-clip latency per mode for every
clip. Report missed clips separately, not as silently discarded observations.
The script reports MAE in items, signed error, exact-match rate, and median of the
provided per-clip latencies. It does not measure camera FPS, thermal stability,
or infer statistical significance. The example row is synthetic.
