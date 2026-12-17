// negative_inversion.hpp -- Densitometric C-41 color negative (orange-mask removal)
// and B&W silver negative scan inversion in linear ProPhoto RGB (D50).
//
// Applied at source decode before the engine opens (or tiles) the frame:
//   1. Samples the central 80% gate region to ignore film-holder borders and bare
//      backlight margins, estimating 98.5th-percentile film-base transmittance
//      B_c (D_min + integral orange coupler mask).
//   2. Computes optical density above base D_c = log10(B_c / max(eps, T_c)) and
//      measures 99.0th-percentile highlight density D_hi,c so differential C-41
//      channel gamma slopes normalize cleanly without clipping scene color casts.
//   3. Maps normalized density through a soft toe + gamma curve into scene-referred
//      linear ProPhoto RGB [0, 1.65], preserving highlight shoulder headroom.
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <thread>
#include <vector>

#include "row_workers.hpp"

namespace spk::android {

struct NegativeScanOptions {
    bool enabled = false;
    bool bw = false;
    float contrast = 1.0f;
};

namespace neg_detail {

constexpr float kMinTransmittance = 1e-5f;
constexpr float kMinDensityRange = 0.25f;
constexpr float kProPhotoLumaR = 0.2880402f;
constexpr float kProPhotoLumaG = 0.7118741f;
constexpr float kProPhotoLumaB = 0.0000857f;

inline float percentile_in_place(std::vector<float>& values, double q) {
    if (values.empty()) return 0.5f;
    const double clamped = std::clamp(q, 0.0, 1.0);
    const size_t idx = std::min(values.size() - 1, size_t(std::llround(clamped * double(values.size() - 1))));
    std::nth_element(values.begin(), values.begin() + std::ptrdiff_t(idx), values.end());
    return values[idx];
}

// Deterministic per-cell hash (murmur3-style finalizer). The calibration samples one
// jittered point per stride x stride cell instead of the cell corner, so a periodic
// pattern (checkerboard, fine screen) cannot lock onto a single phase of a fixed grid.
// Kotlin `NegativeInversion.cellHash` mirrors this bit for bit.
inline uint32_t cell_hash(uint32_t i, uint32_t j) {
    uint32_t h = (i * 0x9E3779B1u) ^ (j * 0x85EBCA77u);
    h ^= h >> 15;
    h *= 0x2C1B3C6Du;
    h ^= h >> 12;
    h *= 0x297A2D39u;
    h ^= h >> 15;
    return h;
}

inline float smooth_density_toe(float u) {
    if (u <= 0.0f) return 0.0f;
    // Gentle parabolic toe below u = 0.04 suppresses unexposed film-base fog grain.
    constexpr float kToe = 0.04f;
    if (u < kToe) {
        const float t = u / kToe;
        return u * (0.5f * t + 0.5f * t * t);
    }
    return u;
}

inline float density_to_linear_positive(float norm_density, float exponent) {
    const float u = smooth_density_toe(std::clamp(norm_density, 0.0f, 1.25f));
    if (u <= 0.0f) return 0.0f;
    if (u <= 1.0f) {
        return std::pow(u, exponent);
    }
    // Smooth highlight roll-off above scene white (1.0 .. 1.65 linear ProPhoto).
    const float over = u - 1.0f;
    return 1.0f + 0.65f * (over / (0.25f + over));
}

}  // namespace neg_detail

struct NegativeCalibration {
    bool active = false;
    bool bw = false;
    float base[3] = {0.5f, 0.5f, 0.5f};
    float inv_d_scale[3] = {1.0f, 1.0f, 1.0f};
    float exponent = 2.2f;

    void apply_row(float* row, uint32_t w) const {
        if (!active) return;
        if (bw) {
            for (uint32_t x = 0; x < w; ++x) {
                const float r = std::isfinite(row[3 * x + 0]) ? std::max(0.0f, row[3 * x + 0]) : 0.0f;
                const float g = std::isfinite(row[3 * x + 1]) ? std::max(0.0f, row[3 * x + 1]) : 0.0f;
                const float b = std::isfinite(row[3 * x + 2]) ? std::max(0.0f, row[3 * x + 2]) : 0.0f;
                const float t = std::max(neg_detail::kMinTransmittance,
                    neg_detail::kProPhotoLumaR * r +
                    neg_detail::kProPhotoLumaG * g +
                    neg_detail::kProPhotoLumaB * b);
                const float d = std::max(0.0f, std::log10(base[0] / t));
                const float pos = neg_detail::density_to_linear_positive(d * inv_d_scale[0], exponent);
                row[3 * x + 0] = pos;
                row[3 * x + 1] = pos;
                row[3 * x + 2] = pos;
            }
        } else {
            for (uint32_t x = 0; x < w; ++x) {
                for (int c = 0; c < 3; ++c) {
                    const float v = row[3 * x + c];
                    const float t = std::isfinite(v) ? std::max(neg_detail::kMinTransmittance, v) : base[c];
                    const float d = std::max(0.0f, std::log10(base[c] / t));
                    row[3 * x + c] = neg_detail::density_to_linear_positive(d * inv_d_scale[c], exponent);
                }
            }
        }
    }
};

// Estimate one film base from the original frame, independent of any crop
// or tile grid. The sampler returns a single linear ProPhoto pixel.
template <typename ReadPixel>
NegativeCalibration calibrate_negative(uint32_t w, uint32_t h, const NegativeScanOptions& opts,
                                        ReadPixel&& read_pixel) {
    NegativeCalibration calibration;
    if (!opts.enabled || !w || !h) return calibration;
    const uint32_t x0 = w >= 10 ? w / 10 : 0u;
    const uint32_t y0 = h >= 10 ? h / 10 : 0u;
    const uint32_t x1 = w >= 10 ? (w - w / 10) : w;
    const uint32_t y1 = h >= 10 ? (h - h / 10) : h;
    const uint32_t cw = std::max(1u, x1 - x0);
    const uint32_t ch = std::max(1u, y1 - y0);

    const uint64_t crop_px = uint64_t(cw) * ch;
    const uint32_t stride = crop_px > 16384u
        ? std::max(1u, uint32_t(std::sqrt(double(crop_px) / 16384.0)))
        : 1u;

    std::array<std::vector<float>, 3> samples;
    const size_t est = size_t((cw + stride - 1) / stride) * ((ch + stride - 1) / stride);
    for (int c = 0; c < 3; ++c) samples[c].reserve(est);

    // One jittered point per stride x stride cell; offsets outside the gate are skipped.
    for (uint32_t y = y0, j = 0; y < y1; y += stride, ++j) {
        for (uint32_t x = x0, i = 0; x < x1; x += stride, ++i) {
            const uint32_t cell = neg_detail::cell_hash(i, j);
            const uint32_t sx = x + cell % stride;
            const uint32_t sy = y + (cell >> 16) % stride;
            if (sx >= x1 || sy >= y1) continue;
            float c[3];
            read_pixel(sx, sy, c);
            const float r = c[0], g = c[1], b = c[2];
            if (!std::isfinite(r) || !std::isfinite(g) || !std::isfinite(b)) continue;
            if (opts.bw) {
                const float lum = std::max(neg_detail::kMinTransmittance,
                    neg_detail::kProPhotoLumaR * std::max(0.0f, r) +
                    neg_detail::kProPhotoLumaG * std::max(0.0f, g) +
                    neg_detail::kProPhotoLumaB * std::max(0.0f, b));
                samples[0].push_back(lum);
            } else {
                samples[0].push_back(std::max(neg_detail::kMinTransmittance, r));
                samples[1].push_back(std::max(neg_detail::kMinTransmittance, g));
                samples[2].push_back(std::max(neg_detail::kMinTransmittance, b));
            }
        }
    }

    if (samples[0].empty()) return calibration;
    calibration.active = true;
    calibration.bw = opts.bw;
    auto& base = calibration.base;
    auto& inv_d_scale = calibration.inv_d_scale;

    if (opts.bw) {
        std::vector<float> lum_copy = samples[0];
        const float b_y = std::max(1e-4f, neg_detail::percentile_in_place(lum_copy, 0.985));
        const float t_lo = std::max(neg_detail::kMinTransmittance, neg_detail::percentile_in_place(samples[0], 0.010));
        const float d_hi = std::max(neg_detail::kMinDensityRange, std::log10(std::max(1.001f, b_y / t_lo)));
        base[0] = base[1] = base[2] = b_y;
        inv_d_scale[0] = inv_d_scale[1] = inv_d_scale[2] = 1.0f / d_hi;
    } else {
        float d_hi[3] = {1.0f, 1.0f, 1.0f};
        for (int c = 0; c < 3; ++c) {
            std::vector<float> hi_copy = samples[c];
            base[c] = std::max(1e-4f, neg_detail::percentile_in_place(hi_copy, 0.985));
            const float t_lo = std::max(neg_detail::kMinTransmittance, neg_detail::percentile_in_place(samples[c], 0.010));
            d_hi[c] = std::max(neg_detail::kMinDensityRange, std::log10(std::max(1.001f, base[c] / t_lo)));
        }
        // 85% per-channel density span + 15% mean span removes differential C-41 orange-mask
        // coupler gamma imbalance while retaining authentic scene illuminant warmth/coolness.
        const float mean_d = (d_hi[0] + d_hi[1] + d_hi[2]) / 3.0f;
        for (int c = 0; c < 3; ++c) {
            const float eff_d = std::max(neg_detail::kMinDensityRange, 0.85f * d_hi[c] + 0.15f * mean_d);
            inv_d_scale[c] = 1.0f / eff_d;
        }
    }

    const float contrast = std::isfinite(opts.contrast) ? std::clamp(opts.contrast, 0.4f, 2.5f) : 1.0f;
    calibration.exponent = 2.2f / contrast;
    return calibration;
}

inline void invert_negative_prophoto_rgb(std::vector<float>& rgb,
                                         uint32_t w,
                                         uint32_t h,
                                         const NegativeScanOptions& opts) {
    if (!opts.enabled || !w || !h || rgb.size() < size_t(w) * h * 3) return;
    const auto calibration = calibrate_negative(w, h, opts, [&](uint32_t x, uint32_t y, float* out) {
        std::copy_n(rgb.data() + (size_t(y) * w + x) * 3, 3, out);
    });
    if (!calibration.active) return;
    const auto process_rows = [&](uint32_t ry0, uint32_t ry1) {
        for (uint32_t y = ry0; y < ry1; ++y)
            calibration.apply_row(rgb.data() + size_t(y) * w * 3, w);
    };

    const uint64_t total_px = uint64_t(w) * h;
    const uint32_t workers = total_px < 500'000u ? 1u : std::min(4u, std::max(1u, std::thread::hardware_concurrency()));
    run_rows(h, workers, process_rows);
}

}  // namespace spk::android
