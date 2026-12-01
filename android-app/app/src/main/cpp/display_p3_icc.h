// SPDX-License-Identifier: Apache-2.0
// Project-authored ICC serialization of public Display P3 colorimetry; no image data.
// Provenance and the frozen color parameters are documented in P3_COLOR_PROFILE.md.
#ifndef MOBILEHARNESS_DISPLAY_P3_ICC_H
#define MOBILEHARNESS_DISPLAY_P3_ICC_H

#include <array>
#include <cstddef>
#include <cstdint>

namespace mobileharness::png_color {

// ICC matrix/TRC profile, v4.3, display/RGB/XYZ D50. Matrix entries and curve
// parameters use signed 16.16. The matrix is row-major, not native pixel order.
// Frozen from the public Android 13 named Display P3 definition and Bradford
// native-color-space adaptation. The synthetic system-encoder probe agrees
// exactly. These are standard color metadata, not panel calibration or pixels.
inline constexpr std::int32_t kP3MatrixD50[9] = {
    0x000083dd, 0x00004abf, 0x0000283b,
    0x00003dbe, 0x0000b137, 0x0000110b,
    -69,        0x00000ab9, 0x0000c8cb,
};
// ICC parametricCurveType function 4: g, a, b, c, d, e, f.
inline constexpr std::int32_t kP3Transfer[7] = {
    0x00026666, 0x0000f2a7, 0x00000d59, 0x000013d0,
    0x00000a5b, 0, 0,
};

inline constexpr std::size_t kProfileBytes = 536;
using Profile = std::array<std::uint8_t, kProfileBytes>;

constexpr void u32(Profile& out, std::size_t at, std::uint32_t value) {
    out[at] = static_cast<std::uint8_t>(value >> 24);
    out[at + 1] = static_cast<std::uint8_t>(value >> 16);
    out[at + 2] = static_cast<std::uint8_t>(value >> 8);
    out[at + 3] = static_cast<std::uint8_t>(value);
}

constexpr std::uint32_t signature(char a, char b, char c, char d) {
    return (static_cast<std::uint32_t>(a) << 24) |
        (static_cast<std::uint32_t>(b) << 16) |
        (static_cast<std::uint32_t>(c) << 8) | static_cast<std::uint32_t>(d);
}

constexpr void text(Profile& out, std::size_t at, const char* value, std::size_t bytes) {
    u32(out, at, signature('m', 'l', 'u', 'c'));
    u32(out, at + 8, 1); // One localized string.
    u32(out, at + 12, 12);
    u32(out, at + 16, signature('e', 'n', 'U', 'S'));
    u32(out, at + 20, static_cast<std::uint32_t>(bytes));
    u32(out, at + 24, 28);
    // A fixed UTF-16BE field, with the remaining bytes initialized to zero.
    for (std::size_t index = 0; value[index] != '\0' && index * 2 < bytes; ++index)
        out[at + 28 + index * 2 + 1] = static_cast<std::uint8_t>(value[index]);
}

constexpr Profile makeDisplayP3() {
    Profile out = {};
    u32(out, 0, static_cast<std::uint32_t>(kProfileBytes));
    u32(out, 8, 0x04300000); // ICC 4.3.
    u32(out, 12, signature('m', 'n', 't', 'r'));
    u32(out, 16, signature('R', 'G', 'B', ' '));
    u32(out, 20, signature('X', 'Y', 'Z', ' '));
    // A fixed valid creation date, not an observation timestamp.
    out[24] = 0x07; out[25] = 0xea; // 2026.
    out[27] = 1; out[29] = 1;
    u32(out, 36, signature('a', 'c', 's', 'p'));
    u32(out, 64, 1); // Relative colorimetric intent.
    u32(out, 68, 0x0000f6d6); u32(out, 72, 0x00010000); u32(out, 76, 0x0000d32d);
    u32(out, 128, 9);
    constexpr std::uint32_t tags[9] = {
        signature('d', 'e', 's', 'c'), signature('r', 'X', 'Y', 'Z'),
        signature('g', 'X', 'Y', 'Z'), signature('b', 'X', 'Y', 'Z'),
        signature('r', 'T', 'R', 'C'), signature('g', 'T', 'R', 'C'),
        signature('b', 'T', 'R', 'C'), signature('w', 't', 'p', 't'),
        signature('c', 'p', 'r', 't'),
    };
    constexpr std::uint32_t offsets[9] = {240, 356, 376, 396, 416, 416, 416, 456, 476};
    constexpr std::uint32_t lengths[9] = {116, 20, 20, 20, 40, 40, 40, 20, 60};
    for (std::size_t index = 0; index < 9; ++index) {
        u32(out, 132 + index * 12, tags[index]);
        u32(out, 136 + index * 12, offsets[index]);
        u32(out, 140 + index * 12, lengths[index]);
    }
    text(out, 240, "Display P3 / MobileHarness", 88);
    for (std::size_t column = 0; column < 3; ++column) {
        const std::size_t at = 356 + column * 20;
        u32(out, at, signature('X', 'Y', 'Z', ' '));
        for (std::size_t row = 0; row < 3; ++row)
            u32(out, at + 8 + row * 4, static_cast<std::uint32_t>(kP3MatrixD50[row * 3 + column]));
    }
    u32(out, 416, signature('p', 'a', 'r', 'a'));
    out[424] = 0; out[425] = 4;
    for (std::size_t index = 0; index < 7; ++index)
        u32(out, 428 + index * 4, static_cast<std::uint32_t>(kP3Transfer[index]));
    u32(out, 456, signature('X', 'Y', 'Z', ' '));
    u32(out, 464, 0x0000f6d6); u32(out, 468, 0x00010000); u32(out, 472, 0x0000d32d);
    text(out, 476, "MobileHarness", 32);
    return out;
}

// This constant contains public color-description metadata only. It is shared
// read-only and cannot retain a captured image or data from an encode call.
inline constexpr Profile kDisplayP3 = makeDisplayP3();
static_assert(kDisplayP3.size() == kProfileBytes);

} // namespace mobileharness::png_color

#endif
