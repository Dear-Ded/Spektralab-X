// tiled_render.hpp -- Physical micron-equivalent 1:1 ROI Loupe rendering and
// overlapped raised-cosine 2D tiled full-resolution export for mobile GPUs
// whose maxStorageBufferRange (e.g. 128 MiB on Adreno 7xx) caps single-plane
// renders at ~8 MP.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "layer2.hpp"
#include "output_cancel.hpp"
#include "output_transform.hpp"
#include "passthrough.hpp"
#include "raw_development.hpp"
#include "spektrafilm/spk_engine.h"

namespace spk::android {

struct RegionRenderResult {
    std::vector<uint8_t> rgba8;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t full_width = 0;
    uint32_t full_height = 0;
    uint32_t offset_x = 0;
    uint32_t offset_y = 0;
};

// Renders a 1:1 pixel-accurate sub-region centered at (norm_cx, norm_cy) in [0,1]^2
// of the session's oriented, cropped output frame without allocating a full-frame
// GPU plane or Bitmap. Preserves exact physical grain/halation scale and global
// Layer 2 mask/vignette coordinates.
bool render_region_rgba8(spk_engine* engine,
                         spk_session* session,
                         const ViewFlags& view,
                         float norm_cx,
                         float norm_cy,
                         uint32_t roi_edge_px,
                         const Layer2* look,
                         const OutputTransform* xf,
                         const RawDevelopment* development,
                         const OutputCancel& cancel,
                         RegionRenderResult& out,
                         std::string& error);

// Renders a full-resolution linear ProPhoto RGB frame via overlapped 2D tiles
// (with raised-cosine partition-of-unity blending and outer IIR halo) and streams
// finished rows through Layer 2 + CAM16 OutputTransform into a 4:4:4 JPEG.
bool export_tiled_jpeg444(spk_engine* engine,
                          const std::vector<float>& src_rgb,
                          uint32_t src_w,
                          uint32_t src_h,
                          std::string params_json,
                          const Layer2* look,
                          const OutputTransform& xf,
                          const RawDevelopment* development,
                          const std::string& path,
                          int quality,
                          const std::vector<uint8_t>& icc,
                          const OutputCancel& cancel,
                          uint32_t& out_w,
                          uint32_t& out_h,
                          std::string& error);

}  // namespace spk::android
