#include "rgba_rotation.h"

constexpr bool matches(int degrees, int in_w, int in_h, int out_w, int out_h, int orientation) {
    const auto plan = shelfpulse::rgba_rotation_plan(degrees, in_w, in_h);
    return plan.width == out_w && plan.height == out_h && plan.ncnn_orientation == orientation;
}

static_assert(matches(0, 640, 480, 640, 480, 1));
static_assert(matches(90, 640, 480, 480, 640, 6));
static_assert(matches(180, 640, 480, 640, 480, 3));
static_assert(matches(270, 640, 480, 480, 640, 8));
static_assert(matches(0, 720, 1280, 720, 1280, 1));
static_assert(matches(90, 720, 1280, 1280, 720, 6));
static_assert(matches(180, 720, 1280, 720, 1280, 3));
static_assert(matches(270, 720, 1280, 1280, 720, 8));

int main() { return 0; }
