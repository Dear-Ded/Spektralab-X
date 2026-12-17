// Spektralab-X - https://github.com/Dear-Ded/Spektralab-X
// Copyright (C) 2026 Spektralab-X contributors
// Additional terms under GPL-3.0 section 7 apply. See NOTICE.
#include "negative_inversion.hpp"

#include <cstdio>
#include <stdexcept>

// Each of the period's levels fills at least 1/32 of a full cycle. Even on this
// odd-sized gate the 1% and 98.5% quantiles are the two endpoints for every shift.
static void check_periodic_scans() {
    using namespace spk::android;
    constexpr uint32_t w = 493, h = 487;  // 395 x 391 gate, stride 3 with partial cells
    constexpr float mask[] = {0.72f, 0.36f, 0.18f};
    int cases = 0;
    for (uint32_t period = 2; period <= 32; ++period) {
        for (uint32_t phase = 0; phase < period; ++phase) {
            for (int axis = 0; axis < 3; ++axis) {
                const bool bw = axis == 1;
                const auto cal = calibrate_negative(w, h, {true, bw, 1.0f},
                    [&](uint32_t x, uint32_t y, float* out) {
                        if (x < w / 10 || x >= w - w / 10 || y < h / 10 || y >= h - h / 10)
                            throw std::runtime_error("periodic scan outside gate");
                        const uint32_t pos = axis == 0 ? x : axis == 1 ? y : x + y;
                        const float t = float((pos + phase) % period) / float(period - 1);
                        for (int c = 0; c < 3; ++c)
                            out[c] = bw ? 0.48f + 0.02f * t : mask[c] * (0.125f + 0.875f * t);
                    });
                const float span = bw ? 0.25f : std::log10(8.0f);
                for (int c = 0; c < 3; ++c) {
                    const float base = bw ? 0.5f : mask[c];
                    if (!cal.active || !(std::abs(cal.base[c] - base) <= 1e-6f) ||
                        !(std::abs(cal.inv_d_scale[c] * span - 1.0f) <= 1e-5f)) {
                        std::fprintf(stderr, "period=%u phase=%u axis=%d channel=%d\n", period, phase, axis, c);
                        throw std::runtime_error("periodic scan: wrong film base or span");
                    }
                }
                ++cases;
            }
        }
    }
    std::printf("negative tiles: %d shifted stripe and diagonal cases passed\n", cases);
}

int main() {
    using namespace spk::android;
    constexpr uint32_t w = 997, h = 557;
    std::vector<float> input(size_t(w) * h * 3);
    for (uint32_t y = 0; y < h; ++y) for (uint32_t x = 0; x < w; ++x) {
        const bool border = x < 32 || y < 19 || x > w - 25;
        for (uint32_t c = 0; c < 3; ++c)
            input[(size_t(y) * w + x) * 3 + c] = border ? 1.5f : float((x * 73 + y * 11 + c * 97) % 1237) / 1527;
    }
    for (bool bw : {false, true}) for (float contrast : {0.4f, 1.0f, 2.5f}) {
        NegativeScanOptions opts{true, bw, contrast};
        auto whole = input;
        invert_negative_prophoto_rgb(whole, w, h, opts);
        size_t reads = 0;
        const auto profile = calibrate_negative(w, h, opts, [&](uint32_t x, uint32_t y, float* out) {
            if (x < w / 10 || y < h / 10 || x >= w - w / 10 || y >= h - h / 10)
                throw std::runtime_error("sample outside gate");
            ++reads;
            std::copy_n(input.data() + (size_t(y) * w + x) * 3, 3, out);
        });
        auto tiled = input;
        for (uint32_t y = 0; y < h; ++y) for (uint32_t x = 0; x < w; x += 173)
            profile.apply_row(tiled.data() + (size_t(y) * w + x) * 3, std::min(w - x, 173u));
        if (!reads || reads >= w * h / 4 || tiled != whole || tiled == input)
            throw std::runtime_error("negative inversion changed across tiles");
        for (size_t i = 0; i < tiled.size(); i += 3) {
            if (bw && (tiled[i] != tiled[i + 1] || tiled[i] != tiled[i + 2]))
                throw std::runtime_error("non-neutral monochrome");
            if (!std::isfinite(tiled[i]) || tiled[i] < 0 || tiled[i] > 1.65f)
                throw std::runtime_error("invalid density result");
        }
    }
    // Checkerboard regression. On a 320x320 frame the gate is [32, 288) and the stride is 2,
    // so the old fixed grid (x0 + 2k, y0 + 2m) always has x + y even: it reads ONE checker
    // phase. Both phases of the board are tested; the reference is an independent full-gate
    // sort that does not reuse the production sampler.
    {
        constexpr uint32_t n = 320, g0 = n / 10, g1 = n - n / 10, old_stride = 2;
        const auto near = [](float a, float b, float tol) { return std::fabs(a - b) <= tol; };
        for (uint32_t phase = 0; phase < 2; ++phase) {
            std::vector<float> board(size_t(n) * n * 3);
            for (uint32_t y = 0; y < n; ++y) for (uint32_t x = 0; x < n; ++x)
                for (uint32_t c = 0; c < 3; ++c)
                    board[(size_t(y) * n + x) * 3 + c] = ((x + y + phase) & 1) ? 0.8f : 0.1f;

            size_t old_hits[2] = {0, 0};  // the old grid, counted by checker value
            for (uint32_t y = g0; y < g1; y += old_stride) for (uint32_t x = g0; x < g1; x += old_stride)
                ++old_hits[(x + y + phase) & 1];
            if (old_hits[0] != 0 && old_hits[1] != 0)
                throw std::runtime_error("checkerboard setup: old grid no longer single-phase");

            std::vector<float> all;
            for (uint32_t y = g0; y < g1; ++y) for (uint32_t x = g0; x < g1; ++x)
                all.push_back(board[(size_t(y) * n + x) * 3]);
            std::sort(all.begin(), all.end());
            const auto at = [&](double q) { return all[size_t(std::llround(q * double(all.size() - 1)))]; };
            const float ref_base = at(0.985), ref_lo = at(0.010);
            const float ref_d = std::max(0.25f, std::log10(std::max(1.001f, ref_base / ref_lo)));

            size_t seen[2] = {0, 0};
            const NegativeScanOptions opts{true, false, 1.0f};
            const auto cal = calibrate_negative(n, n, opts, [&](uint32_t x, uint32_t y, float* out) {
                ++seen[(x + y) & 1];
                std::copy_n(board.data() + (size_t(y) * n + x) * 3, 3, out);
            });
            const size_t total = seen[0] + seen[1];
            if (!total || seen[0] * 10 < total * 4 || seen[1] * 10 < total * 4)
                throw std::runtime_error("checkerboard: sampler is locked to one phase");
            for (int c = 0; c < 3; ++c)
                if (!near(cal.base[c], ref_base, 1e-6f) || !near(cal.inv_d_scale[c] * ref_d, 1.0f, 1e-5f))
                    throw std::runtime_error("checkerboard: base/span differs from full-gate percentiles");

            auto out = board;
            invert_negative_prophoto_rgb(out, n, n, opts);
            for (size_t i = 0; i < out.size(); ++i) {
                const float expect = board[i] < 0.5f ? 1.0f : 0.0f;  // 0.1 -> full density, 0.8 -> base
                if (!near(out[i], expect, 1e-5f))
                    throw std::runtime_error("checkerboard: inversion differs from full-gate reference");
            }
        }
    }
    std::puts("negative tiles: six exact matches");
    std::puts("negative tiles: checkerboard matches full-gate percentiles");
    check_periodic_scans();
}
