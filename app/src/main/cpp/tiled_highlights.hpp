// Spektralab-X - https://github.com/Dear-Ded/Spektralab-X
// Copyright (C) 2026 Spektralab-X contributors
// Additional terms under GPL-3.0 section 7 apply; see NOTICE.
#pragma once

#include <algorithm>
#include <cmath>
#include <limits>
#include "output_cancel.hpp"
#include "pipeline/view.hpp"

namespace spk::android {
// The meter thumbnail can miss small lights. Scan every output pixel before
// spatial effects. The first pass needs no halo, nor does the optional boost.
template<class OpenTile>
bool measure_frame_peaks(uint32_t width, uint32_t height, uint32_t tile_w, uint32_t tile_h,
                         int passes, const OutputCancel& cancel, OpenTile open_tile,
                         spk::view::HighlightPeaks& peaks, std::string& error) {
    for (int pass = 0; pass < passes; ++pass) {
        double maximum = -std::numeric_limits<double>::infinity();
        for (uint32_t y = 0; y < height; y += tile_h) {
            for (uint32_t x = 0; x < width; x += tile_w) {
                cancel.check();
                auto tile = open_tile(x, y, std::min(tile_w, width - x), std::min(tile_h, height - y));
                if (!tile) return false;
                cancel.check();
                double local;
                if (!spk::view::measure_highlight_peak(tile.get(), peaks, local, error)) return false;
                maximum = std::fmax(maximum, local);
            }
        }
        if (pass == 0) peaks.exposure = maximum;
        // With boost disabled, headroom uses the first pass directly.
        if (pass + 1 == passes) peaks.boosted = maximum;
    }
    return true;
}
} // namespace spk::android
