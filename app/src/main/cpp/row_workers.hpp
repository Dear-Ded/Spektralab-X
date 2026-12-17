// Spektralab-X - https://github.com/Dear-Ded/Spektralab-X
// Copyright (C) 2026 Spektralab-X contributors
// Additional terms under GPL-3.0 section 7 apply. See NOTICE.
#pragma once

#include <algorithm>
#include <cstdint>
#include <thread>
#include <vector>

namespace spk::android {

// Runs body(y0, y1) over [0, rows) on up to `workers` threads, the caller
// taking the first slice. If a thread cannot be created (memory or thread
// limits), the rows it would have taken run on the caller instead: a vector
// of joinable threads must never be unwound, that is std::terminate.
template <typename F>
void run_rows(uint32_t rows, uint32_t workers, F&& body) {
    if (rows == 0) return;
    workers = std::max(1u, workers);
    const uint32_t chunk = (rows + workers - 1) / workers;
    std::vector<std::thread> threads;
    uint32_t spawned_to = std::min(rows, chunk);
    try {
        threads.reserve(workers);
        for (uint32_t y = chunk; y < rows; y += chunk) {
            const uint32_t y1 = std::min(rows, y + chunk);
            threads.emplace_back(body, y, y1);
            spawned_to = y1;
        }
    } catch (...) {
        // Fall through: whatever was not spawned runs here.
    }
    body(0u, std::min(rows, chunk));
    if (spawned_to < rows) body(spawned_to, rows);
    for (auto& t : threads) t.join();
}

}  // namespace spk::android
