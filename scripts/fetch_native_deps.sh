#!/usr/bin/env bash
set -euo pipefail

# ShelfPulse AI - Native Dependencies Fetcher
# Pinned versions:
# - ncnn: 20261020 (vulkan + android)
# - opencv-mobile: 4.10.0
# - eigen: 3.4.0 (header-only)

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"
TARGET_DIR="$PROJECT_ROOT/app/src/main/cpp/third_party"

echo "=== [1/3] Authenticate fresh ncnn-android-vulkan (20261020) ==="
# Existing NCNN directories, stale staging and extracted caches have no
# integrity receipt. Do not overwrite or claim that a directory is trusted.
python3 -B "$SCRIPT_DIR/stage_ncnn_archive.py"
# The helper alone creates the fixed leaf under its retained plain cpp path.
# Legacy steps may run only after successful fresh NCNN admission, never
# following a now-redirected target path.
cd -P -- "$TARGET_DIR"
[[ "$(pwd -P)" == "$TARGET_DIR" ]] || { echo "Native target path changed; HOLD" >&2; exit 1; }

# The remaining legacy dependency paths below are NOT protected by the
# NCNN receipt. Full native dependency/release integrity is still unqualified.
echo "NCNN fresh receipt only; OpenCV/Eigen and extracted-cache integrity NOT VERIFIED; release HOLD"
echo "=== [2/3] Fetching opencv-mobile (v29 / 4.10.0) ==="
OPENCV_MOBILE_VERSION="v29"
OPENCV_URL="https://github.com/nihui/opencv-mobile/releases/download/${OPENCV_MOBILE_VERSION}/opencv-mobile-4.10.0-android.zip"
if [ ! -d "opencv-mobile-android" ]; then
    echo "Downloading opencv-mobile from $OPENCV_URL..."
    curl -L -o opencv.zip "$OPENCV_URL"
    unzip -q opencv.zip
    mv "opencv-mobile-4.10.0-android" opencv-mobile-android
    rm -f opencv.zip
    echo "opencv-mobile installed to $TARGET_DIR/opencv-mobile-android"
else
    echo "opencv-mobile already present. Skipping."
fi

echo "=== [3/3] Fetching Eigen (3.4.0 Header-Only) ==="
EIGEN_VERSION="3.4.0"
EIGEN_URL="https://gitlab.com/libeigen/eigen/-/archive/${EIGEN_VERSION}/eigen-${EIGEN_VERSION}.zip"
if [ ! -d "eigen3" ]; then
    echo "Downloading Eigen from $EIGEN_URL..."
    curl -L -o eigen.zip "$EIGEN_URL"
    unzip -q eigen.zip
    mv "eigen-${EIGEN_VERSION}" eigen3
    rm -f eigen.zip
    echo "Eigen installed to $TARGET_DIR/eigen3"
else
    echo "Eigen already present. Skipping."
fi

echo "=== Legacy dependency fetch complete; OpenCV/Eigen and extracted-cache integrity NOT VERIFIED; release integrity HOLD ==="
