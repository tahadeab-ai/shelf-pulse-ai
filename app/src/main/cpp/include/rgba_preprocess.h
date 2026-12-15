#pragma once

#include <cstddef>
#include <cstring>
#include <limits>
#include <vector>
#include <mat.h>

#include "rgba_rotation.h"

namespace shelfpulse {

struct PackedRgbaFrame {
    const unsigned char* data = nullptr;
    int width = 0;
    int height = 0;
};

// Input may omit padding after its final row. The caller owns both reusable buffers.
inline PackedRgbaFrame prepare_rgba_frame(
    const unsigned char* source, std::size_t available, int width, int height,
    int row_stride, int degrees, std::vector<unsigned char>& packed,
    std::vector<unsigned char>& rotated) {
    if (!source || width <= 0 || height <= 0 ||
        width > std::numeric_limits<int>::max() / 4 ||
        height > std::numeric_limits<int>::max() / 4) return {};

    const auto row_bytes = static_cast<std::size_t>(width) * 4;
    if (row_stride < 0 || static_cast<std::size_t>(row_stride) < row_bytes ||
        available < row_bytes) return {};
    const auto stride = static_cast<std::size_t>(row_stride);
    const auto last_row = static_cast<std::size_t>(height - 1);
    // Division keeps the bounds check valid without multiplying an unchecked stride.
    if (last_row > (available - row_bytes) / stride) return {};

    if (stride != row_bytes) {
        packed.resize(row_bytes * static_cast<std::size_t>(height));
        for (std::size_t y = 0; y <= last_row; ++y) {
            std::memcpy(packed.data() + y * row_bytes, source + y * stride, row_bytes);
        }
        source = packed.data();
    }
    const auto plan = rgba_rotation_plan(degrees, width, height);
    if (plan.ncnn_orientation != 1) {
        rotated.resize(row_bytes * static_cast<std::size_t>(height));
        ncnn::kanna_rotate_c4(
            source, width, height, rotated.data(), plan.width, plan.height, plan.ncnn_orientation);
        source = rotated.data();
    }
    return {source, plan.width, plan.height};
}

}  // namespace shelfpulse
