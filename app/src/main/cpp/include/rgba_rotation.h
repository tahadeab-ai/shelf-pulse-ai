#pragma once

namespace shelfpulse {

struct RgbaRotationPlan {
    int width;
    int height;
    int ncnn_orientation;
};

// CameraX degrees are clockwise, while NCNN rotation uses EXIF codes.
constexpr RgbaRotationPlan rgba_rotation_plan(int degrees, int width, int height) {
    switch (degrees) {
        case 90: return {height, width, 6};
        case 180: return {width, height, 3};
        case 270: return {height, width, 8};
        default: return {width, height, 1};
    }
}

}  // namespace shelfpulse
