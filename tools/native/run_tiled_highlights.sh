#!/usr/bin/env bash
set -euo pipefail
: "${UP:?patched upstream required}" "${B:?matching engine build required}"
: "${BUILD_DIR:?isolated output directory required}"
root="$(cd "$(dirname "$0")/../.." && pwd)"
mkdir -p "$BUILD_DIR"
"${CXX:-c++}" -std=c++20 -O2 -ffp-contract=off -pthread -DSPK_VULKAN_BACKEND=1 \
    -I"$root/app/src/main/cpp" -I"$UP/engine/include" -I"$UP/engine/src" -I"$UP/engine/src/core" \
    "$root/tools/native/tiled_highlights.cpp" -Wl,--start-group \
    "$B/engine/libspektralab_engine.a" "$B/engine/libspektralab_core.a" \
    "$B/engine/libspk_volk.a" -Wl,--end-group -ldl -o "$BUILD_DIR/tiled_highlights"
"$BUILD_DIR/tiled_highlights" "$B/engine/resources/vulkan"
