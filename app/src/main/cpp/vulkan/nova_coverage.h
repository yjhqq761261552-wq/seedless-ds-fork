#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace seedless_vk {
// Keep the sample count in sync with novaDotLookup in nova_phosphor.glsl.
constexpr unsigned novaSamples = 64;
constexpr unsigned novaTilesPerRow = 8;
constexpr unsigned novaTextureWidth = novaTilesPerRow * novaSamples;
constexpr unsigned novaScreenHeight = novaSamples * novaSamples / novaTilesPerRow;
constexpr unsigned novaScreenBytes = 4 * novaTextureWidth * novaScreenHeight;

inline void fill_nova_coverage(uint8_t *pixels, float width, float height) {
    const float halfWidth = 128.f / width;
    const float halfHeight = 96.f / height;
    const float pixelArea = 4.f * halfWidth * halfHeight;
    constexpr float nodes[] = {-0.8611363116f, -0.3399810436f, 0.3399810436f, 0.8611363116f};
    constexpr float weights[] = {0.3478548451f, 0.6521451549f, 0.6521451549f, 0.3478548451f};
    constexpr float step = 1.f / (novaSamples - 1);

    for (unsigned z = 0; z < novaSamples; ++z) {
        const float radius = .06f + .14f * (z * step);
        for (unsigned x = 0; x < novaSamples; ++x) {
            const float cx = .5f * (x * step);
            const float left = std::max(cx - halfWidth, -radius);
            const float right = std::min(cx + halfWidth, radius);
            const float span = std::max(.5f * (right - left), 0.f);
            const float middle = .5f * (left + right);
            float extents[4]{};
            // The four x samples are identical for the entire column.
            for (unsigned i = 0; i < 4; ++i) {
                const float sample = middle + span * nodes[i];
                extents[i] = std::sqrt(std::max(radius * radius - sample * sample, 0.f));
            }
            for (unsigned y = 0; y < novaSamples; ++y) {
                const float cy = .5f * (y * step);
                float area = 0.f;
                for (unsigned i = 0; i < 4; ++i) {
                    const float top = std::min(cy + halfHeight, extents[i]);
                    const float bottom = std::max(cy - halfHeight, -extents[i]);
                    area += weights[i] * std::max(top - bottom, 0.f);
                }
                const float coverage = std::clamp(area * span / pixelArea, 0.f, 1.f);
                auto texel = [&](unsigned slice) {
                    const unsigned tx = (slice % novaTilesPerRow) * novaSamples + x;
                    const unsigned ty = (slice / novaTilesPerRow) * novaSamples + y;
                    return pixels + 4 * (ty * novaTextureWidth + tx);
                };
                const auto sample = uint8_t(coverage * 255.f + .5f);
                uint8_t *current = texel(z);
                current[0] = sample;
                current[2] = 0;
                current[3] = 255;
                // Store adjacent radii together so xy filtering plus a
                // single shader mix performs trilinear interpolation.
                if (z > 0) texel(z - 1)[1] = sample;
                if (z + 1 == novaSamples) current[1] = sample;
            }
        }
    }
}
}
