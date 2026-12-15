#include "rgba_preprocess.h"

#include <algorithm>
#include <array>
#include <cstdlib>
#include <iostream>

namespace {

std::array<unsigned char, 4> pixel_at(int x, int y) {
    return {
        static_cast<unsigned char>(x * 3 + y),
        static_cast<unsigned char>(17 + x + y * 7),
        static_cast<unsigned char>(200 - x * 2 + y),
        static_cast<unsigned char>(51 + x * 9 + y * 5),
    };
}

void check_rotation(int width, int height, int padding, int degrees) {
    const int stride = width * 4 + padding;
    // ByteBuffer need not include any padding after the final row.
    std::vector<unsigned char> bytes(stride * (height - 1) + width * 4, 0xee);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const auto pixel = pixel_at(x, y);
            std::copy(pixel.begin(), pixel.end(), bytes.begin() + y * stride + x * 4);
        }
    }
    const auto original = bytes;
    std::vector<unsigned char> packed, rotated;
    const auto frame = shelfpulse::prepare_rgba_frame(
        bytes.data(), bytes.size(), width, height, stride, degrees, packed, rotated);
    const bool swap = degrees == 90 || degrees == 270;
    if (!frame.data || frame.width != (swap ? height : width) ||
        frame.height != (swap ? width : height) || bytes != original) {
        std::cerr << "Bad RGBA geometry or mutated input: " << degrees << '\n';
        std::exit(1);
    }
    if (degrees == 0 && padding == 0 && frame.data != bytes.data()) {
        std::cerr << "Expected zero-copy tightly packed input\n";
        std::exit(1);
    }
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            int dx = x, dy = y;
            if (degrees == 90) { dx = height - 1 - y; dy = x; }
            if (degrees == 180) { dx = width - 1 - x; dy = height - 1 - y; }
            if (degrees == 270) { dx = y; dy = width - 1 - x; }
            const auto expected = pixel_at(x, y);
            const auto* actual = frame.data + (dy * frame.width + dx) * 4;
            if (!std::equal(expected.begin(), expected.end(), actual)) {
                std::cerr << "RGBA bytes differ: " << width << 'x' << height << ", padding "
                          << padding << ", clockwise " << degrees << ", pixel "
                          << x << ',' << y << '\n';
                std::exit(1);
            }
        }
    }
}

}  // namespace

int main() {
    for (int degrees : {0, 90, 180, 270}) {
        for (int padding : {0, 8}) {
            check_rotation(19, 13, padding, degrees);
            check_rotation(8, 12, padding, degrees);
        }
    }
    std::array<unsigned char, 24> bytes{};
    std::vector<unsigned char> packed, rotated;
    if (shelfpulse::prepare_rgba_frame(bytes.data(), 19, 2, 2, 12, 90, packed, rotated).data ||
        shelfpulse::prepare_rgba_frame(bytes.data(), bytes.size(), 2, 2, 7, 90, packed, rotated).data) {
        std::cerr << "Invalid direct buffer extent or stride was accepted\n";
        return 1;
    }
    std::cout << "16 packed/padded RGBA pixel cases and two rejected layouts passed\n";
}
