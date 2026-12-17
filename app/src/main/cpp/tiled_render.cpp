#include "tiled_render.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <stdexcept>

#include "float_frame_check.hpp"
#include "jpeg444.hpp"
#include "json.hpp"
#include "pipeline/view.hpp"
#include "resize.hpp"
#include "rgba16_frame_check.hpp"
#include "rgba8_spool.hpp"
#include "tiled_highlights.hpp"

namespace spk::android {
namespace {

constexpr double kPi = 3.14159265358979323846;

inline float saturate01(float v) {
    return std::isfinite(v) ? std::min(1.0f, std::max(0.0f, v)) : 0.0f;
}

struct GeometrySpec {
    double crop_x = 0.0;
    double crop_y = 0.0;
    double crop_w = 1.0;
    double crop_h = 1.0;
    double rotation_deg = 0.0;
    int quarter_turns = 0;
    bool flip_h = false;
    bool flip_v = false;

    uint32_t out_w = 1;
    uint32_t out_h = 1;
    uint32_t crop_px_w = 1;
    uint32_t crop_px_h = 1;
    uint32_t src_w = 1;
    uint32_t src_h = 1;
    double scale_x = 1.0;
    double scale_y = 1.0;
    double half_w = 0.5;
    double half_h = 0.5;
    double cx = 0.0;
    double cy = 0.0;
    double cos_a = 1.0;
    double sin_a = 0.0;

    static GeometrySpec from_params(const spk::Json& p, uint32_t sw, uint32_t sh) {
        GeometrySpec g;
        g.src_w = std::max(1u, sw);
        g.src_h = std::max(1u, sh);
        g.crop_x = std::clamp(p.at("geometry_crop_x").as_double(0.0), 0.0, 1.0);
        g.crop_y = std::clamp(p.at("geometry_crop_y").as_double(0.0), 0.0, 1.0);
        g.crop_w = std::clamp(p.at("geometry_crop_w").as_double(1.0), 1e-4, std::max(1e-4, 1.0 - g.crop_x));
        g.crop_h = std::clamp(p.at("geometry_crop_h").as_double(1.0), 1e-4, std::max(1e-4, 1.0 - g.crop_y));
        g.rotation_deg = std::clamp(p.at("geometry_rotation_deg").as_double(0.0), -45.0, 45.0);
        g.quarter_turns = ((p.at("geometry_quarter_turns").as_int(0) % 4) + 4) % 4;
        g.flip_h = p.at("geometry_flip_h").as_bool(false);
        g.flip_v = p.at("geometry_flip_v").as_bool(false);

        uint32_t oh = uint32_t(std::max<long>(1L, std::lround(g.crop_h * double(g.src_h))));
        uint32_t ow = uint32_t(std::max<long>(1L, std::lround(g.crop_w * double(g.src_w))));
        if (g.quarter_turns % 2 == 1) std::swap(oh, ow);
        g.out_w = std::max(ow, 1u);
        g.out_h = std::max(oh, 1u);
        g.crop_px_w = g.quarter_turns % 2 == 0 ? g.out_w : g.out_h;
        g.crop_px_h = g.quarter_turns % 2 == 0 ? g.out_h : g.out_w;

        const double rad = g.rotation_deg * kPi / 180.0;
        g.scale_x = g.crop_w * double(g.src_w) / double(g.crop_px_w);
        g.scale_y = g.crop_h * double(g.src_h) / double(g.crop_px_h);
        g.half_w = g.crop_w * double(g.src_w) / 2.0;
        g.half_h = g.crop_h * double(g.src_h) / 2.0;
        g.cx = (g.crop_x + g.crop_w / 2.0) * double(g.src_w) - 0.5;
        g.cy = (g.crop_y + g.crop_h / 2.0) * double(g.src_h) - 0.5;
        g.cos_a = std::cos(rad);
        g.sin_a = std::sin(rad);
        return g;
    }

    // Exact inverse of spk_geometry_resample_df: maps output pixel index (ox, oy)
    // to continuous source pixel coordinates (fx, fy).
    void map_to_source(uint32_t ox, uint32_t oy, double& fx, double& fy) const {
        double u = double(ox) + 0.5;
        double v = double(oy) + 0.5;
        if (flip_h) u = double(out_w) - u;
        if (flip_v) v = double(out_h) - v;
        double t = 0.0;
        switch (quarter_turns) {
            case 1: t = u; u = v; v = double(out_w) - t; break;
            case 2: u = double(out_w) - u; v = double(out_h) - v; break;
            case 3: t = u; u = double(out_h) - v; v = t; break;
            default: break;
        }
        const double px = scale_x * u - half_w;
        const double py = scale_y * v - half_h;
        fx = cx + (px * cos_a - py * sin_a);
        fy = cy + (px * sin_a + py * cos_a);
    }

    void source_bbox(uint32_t ox0, uint32_t oy0, uint32_t ow, uint32_t oh,
                     uint32_t& sx0, uint32_t& sy0, uint32_t& sw, uint32_t& sh) const {
        const uint32_t ox_last = ox0 + std::max(1u, ow) - 1u;
        const uint32_t oy_last = oy0 + std::max(1u, oh) - 1u;
        const uint32_t corners[4][2] = {
            {ox0, oy0}, {ox_last, oy0}, {ox0, oy_last}, {ox_last, oy_last}
        };
        double min_x = double(src_w - 1u), max_x = 0.0;
        double min_y = double(src_h - 1u), max_y = 0.0;
        for (const auto& c : corners) {
            double fx = 0.0, fy = 0.0;
            map_to_source(c[0], c[1], fx, fy);
            min_x = std::min(min_x, fx);
            max_x = std::max(max_x, fx);
            min_y = std::min(min_y, fy);
            max_y = std::max(max_y, fy);
        }
        const int ix0 = std::clamp(int(std::floor(min_x)) - 1, 0, int(src_w) - 1);
        const int iy0 = std::clamp(int(std::floor(min_y)) - 1, 0, int(src_h) - 1);
        const int ix1 = std::clamp(int(std::ceil(max_x)) + 1, ix0, int(src_w) - 1);
        const int iy1 = std::clamp(int(std::ceil(max_y)) + 1, iy0, int(src_h) - 1);
        sx0 = uint32_t(ix0);
        sy0 = uint32_t(iy0);
        sw = uint32_t(ix1 - ix0 + 1);
        sh = uint32_t(iy1 - iy0 + 1);
    }

    void resample_subrect(const float* sub_rgb, uint32_t sub_x0, uint32_t sub_y0,
                          uint32_t sub_w, uint32_t sub_h,
                          uint32_t ox0, uint32_t oy0, uint32_t ow, uint32_t oh,
                          std::vector<float>& dst) const {
        dst.resize(size_t(ow) * oh * 3);
        const double max_sx = double(src_w - 1u);
        const double max_sy = double(src_h - 1u);
        for (uint32_t y = 0; y < oh; ++y) {
            float* out_row = dst.data() + size_t(y) * ow * 3;
            for (uint32_t x = 0; x < ow; ++x) {
                double fx = 0.0, fy = 0.0;
                map_to_source(ox0 + x, oy0 + y, fx, fy);
                double x0f = 0.0, tx = 0.0;
                if (fx <= 0.0) { x0f = 0.0; tx = 0.0; }
                else if (fx >= max_sx) { x0f = max_sx; tx = 0.0; }
                else { x0f = std::floor(fx); tx = std::clamp(fx - x0f, 0.0, 1.0); }

                double y0f = 0.0, ty = 0.0;
                if (fy <= 0.0) { y0f = 0.0; ty = 0.0; }
                else if (fy >= max_sy) { y0f = max_sy; ty = 0.0; }
                else { y0f = std::floor(fy); ty = std::clamp(fy - y0f, 0.0, 1.0); }

                const uint32_t gx0 = uint32_t(x0f);
                const uint32_t gy0 = uint32_t(y0f);
                const uint32_t gx1 = std::min(gx0 + 1u, src_w - 1u);
                const uint32_t gy1 = std::min(gy0 + 1u, src_h - 1u);

                const uint32_t lx0 = std::clamp(gx0 > sub_x0 ? gx0 - sub_x0 : 0u, 0u, sub_w - 1u);
                const uint32_t lx1 = std::clamp(gx1 > sub_x0 ? gx1 - sub_x0 : 0u, 0u, sub_w - 1u);
                const uint32_t ly0 = std::clamp(gy0 > sub_y0 ? gy0 - sub_y0 : 0u, 0u, sub_h - 1u);
                const uint32_t ly1 = std::clamp(gy1 > sub_y0 ? gy1 - sub_y0 : 0u, 0u, sub_h - 1u);

                const float* p00 = sub_rgb + (size_t(ly0) * sub_w + lx0) * 3;
                const float* p10 = sub_rgb + (size_t(ly0) * sub_w + lx1) * 3;
                const float* p01 = sub_rgb + (size_t(ly1) * sub_w + lx0) * 3;
                const float* p11 = sub_rgb + (size_t(ly1) * sub_w + lx1) * 3;
                const float ftx = float(tx), fty = float(ty);
                for (int c = 0; c < 3; ++c) {
                    const float top = p00[c] * (1.0f - ftx) + p10[c] * ftx;
                    const float bot = p01[c] * (1.0f - ftx) + p11[c] * ftx;
                    out_row[3 * x + c] = top * (1.0f - fty) + bot * fty;
                }
            }
        }
    }
};

struct TileSpan {
    uint32_t start = 0;
    uint32_t len = 0;
    uint32_t left_overlap = 0;
    uint32_t right_overlap = 0;
};

std::vector<TileSpan> make_tile_spans(uint32_t total, uint32_t tile_size, uint32_t overlap) {
    std::vector<TileSpan> spans;
    if (total == 0) return spans;
    if (total <= tile_size || overlap == 0 || overlap >= tile_size) {
        spans.push_back({0u, total, 0u, 0u});
        return spans;
    }
    const uint32_t step = tile_size - overlap;
    for (uint32_t pos = 0; pos < total;) {
        uint32_t len = std::min(tile_size, total - pos);
        if (pos + len < total && total - pos <= tile_size + overlap) {
            len = total - pos;
        }
        const bool first = spans.empty();
        const bool last = (pos + len >= total);
        spans.push_back({pos, len, first ? 0u : overlap, last ? 0u : overlap});
        if (last) break;
        pos += step;
    }
    return spans;
}

inline float cosine_ramp_in(uint32_t i, uint32_t overlap) {
    if (overlap == 0) return 1.0f;
    const double t = (double(i) + 0.5) / double(overlap);
    return float(0.5 - 0.5 * std::cos(kPi * std::clamp(t, 0.0, 1.0)));
}

inline float tile_weight_1d(uint32_t local_idx, const TileSpan& span) {
    if (span.left_overlap > 0 && local_idx < span.left_overlap) {
        return cosine_ramp_in(local_idx, span.left_overlap);
    }
    if (span.right_overlap > 0 && local_idx >= span.len - span.right_overlap) {
        const uint32_t k = local_idx - (span.len - span.right_overlap);
        return 1.0f - cosine_ramp_in(k, span.right_overlap);
    }
    return 1.0f;
}

// Prepares tile opening JSON: identity geometry, overscan/date off, locked metered EV,
// and scaled film_format_mm so physical pixel_size_um matches the full source frame.
std::string make_tile_params_json(const spk::Json& base_params,
                                  uint32_t full_src_long_edge,
                                  uint32_t tile_long_edge,
                                  bool lock_ev,
                                  double metered_ev) {
    spk::Json p = spk::Json::object();
    for (const auto& kv : base_params.fields()) {
        p.set(kv.first, kv.second);
    }
    const double user_format = std::clamp(base_params.at("film_format_mm").as_double(36.0), 4.0, 200.0);
    const double scale = double(std::max(1u, tile_long_edge)) / double(std::max(1u, full_src_long_edge));
    const double tile_format = std::clamp(user_format * scale, 4.0, 200.0);

    p.set("film_format_mm", spk::Json(tile_format));
    p.set("geometry_crop_x", spk::Json(0.0));
    p.set("geometry_crop_y", spk::Json(0.0));
    p.set("geometry_crop_w", spk::Json(1.0));
    p.set("geometry_crop_h", spk::Json(1.0));
    p.set("geometry_rotation_deg", spk::Json(0.0));
    p.set("geometry_quarter_turns", spk::Json(0.0));
    p.set("geometry_flip_h", spk::Json(false));
    p.set("geometry_flip_v", spk::Json(false));
    p.set("overscan_active", spk::Json(false));
    p.set("date_imprint_active", spk::Json(false));
    p.set("input_color_space", spk::Json(std::string("ProPhoto RGB")));
    p.set("input_cctf_decoding", spk::Json(false));
    p.set("output_color_space", spk::Json(std::string("ProPhoto RGB")));
    p.set("output_cctf_encoding", spk::Json(true));
    p.set("extended_dynamic_range", spk::Json(false));
    if (lock_ev) {
        p.set("auto_exposure", spk::Json(false));
        p.set("exposure_baseline_ev", spk::Json(std::clamp(metered_ev, -64.0, 64.0)));
    }
    return p.dump();
}

bool solve_session_ev(spk_session* session, const spk::Json& params, double& ev_out) {
    if (!params.at("auto_exposure").as_bool(true)) {
        ev_out = params.at("exposure_baseline_ev").as_double(0.0);
        return true;
    }
    char* reply = nullptr;
    const spk_status st = spk_solve(session, "exposure", &reply);
    std::unique_ptr<char, decltype(&spk_string_free)> owned(reply, &spk_string_free);
    if (st != SPK_OK || !reply) return false;
    spk::Json parsed;
    std::string err;
    if (!spk::Json::parse(reply, parsed, err)) return false;
    const spk::Json& solved = parsed.at("solved_params");
    if (!solved.is_object() || !solved.at("exposure_compensation_ev").is_number()) return false;
    ev_out = solved.at("exposure_compensation_ev").as_double(0.0);
    return std::isfinite(ev_out);
}

struct ScopedResult {
    spk_result r{};
    std::vector<float> float_rgb;
    ScopedResult() { std::memset(&r, 0, sizeof r); }
    ~ScopedResult() { spk_result_free(&r); }
};

using TileSession = std::unique_ptr<spk_session, decltype(&spk_session_release)>;

TileSession open_tile_session(spk_engine* engine, const std::vector<float>& tile_rgb,
                              uint32_t tw, uint32_t th, const std::string& tile_params,
                              const OutputCancel& cancel, std::string& error) {
    cancel.check();
    const spk_image input{tile_rgb.data(), tw, th, 3};
    TileSession tile_sess(spk_open(engine, &input, tile_params.c_str(), nullptr), &spk_session_release);
    if (!tile_sess) {
        const char* e = spk_last_error(nullptr);
        error = std::string("tile open: ") + (e && *e ? e : "unknown error");
    }
    return tile_sess;
}

bool render_tile_session(TileSession tile_sess, uint32_t tw, uint32_t th,
                         const ViewFlags& view, const OutputCancel& cancel,
                         ScopedResult& result, std::string& error) {
    if (!tile_sess) return false;
    if (view.no_film) {
        if (!render_view_float(tile_sess.get(), "full", result.r, result.float_rgb, error, cancel)) {
            return false;
        }
    } else if (view.di()) {
        if (!render_view(tile_sess.get(), "full", false, result.r, error, cancel)) {
            return false;
        }
    } else {
        const spk_status st = spk_render(tile_sess.get(), "full", &result.r);
        if (st != SPK_OK || !result.r.rgba16 || result.r.width != tw || result.r.height != th) {
            const char* e = spk_last_error(nullptr);
            error = std::string("tile render: ") + (e && *e ? e : "invalid result");
            return false;
        }
    }
    cancel.check();
    return true;
}

inline void grade_and_convert_pixel(float c[3],
                                    bool is_float_no_film,
                                    float u,
                                    float v,
                                    const Layer2* look,
                                    const Layer2::Frame& frame,
                                    const OutputTransform* xf,
                                    const RawDevelopment* development,
                                    uint8_t dst_rgba[4]) {
    if (is_float_no_film && development) {
        development->apply_encoded_prophoto(c);
    }
    if (look) {
        look->apply(c[0], c[1], c[2], u, v, frame, is_float_no_film);
    }
    if (xf) {
        uint16_t q[3];
        for (int k = 0; k < 3; ++k) {
            q[k] = uint16_t(std::floor(saturate01(c[k]) * 65535.0f + 0.5f));
        }
        xf->apply16(q, c);
    }
    dst_rgba[0] = uint8_t(std::lround(saturate01(c[0]) * 255.0f));
    dst_rgba[1] = uint8_t(std::lround(saturate01(c[1]) * 255.0f));
    dst_rgba[2] = uint8_t(std::lround(saturate01(c[2]) * 255.0f));
    dst_rgba[3] = 255;
}

}  // namespace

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
                         std::string& error) {
    if (!engine || !session) {
        error = "no active session";
        return false;
    }
    cancel.check();
    char* params_str = nullptr;
    if (spk_get_params(session, &params_str) != SPK_OK || !params_str) {
        error = "cannot read session parameters";
        return false;
    }
    spk::Json params;
    const bool parsed = spk::Json::parse(params_str, params, error);
    spk_string_free(params_str);
    if (!parsed || !params.is_object()) {
        error = "invalid session parameters";
        return false;
    }

    // Probe source dimensions using a 1x1 read at (0,0).
    std::vector<float> tiny;
    uint32_t src_w = 0, src_h = 0;
    if (!spk::view::read_source_rect(session, 0, 0, 1, 1, tiny, src_w, src_h, error)) {
        return false;
    }
    const GeometrySpec geom = GeometrySpec::from_params(params, src_w, src_h);
    const uint32_t full_src_long = std::max(src_w, src_h);
    const double user_format = std::clamp(params.at("film_format_mm").as_double(36.0), 4.0, 200.0);
    // Ensure scaled film_format_mm stays >= 4.0 mm (engine schema floor) while staying <= 2048 px.
    const uint32_t min_for_format = uint32_t(std::ceil(4.0 / user_format * double(full_src_long)));
    const uint32_t target_edge = std::clamp(std::max(roi_edge_px, min_for_format), 256u, 1792u);

    const uint32_t roi_w = std::min(geom.out_w, target_edge);
    const uint32_t roi_h = std::min(geom.out_h, target_edge);
    const float cx = std::isfinite(norm_cx) ? std::clamp(norm_cx, 0.0f, 1.0f) : 0.5f;
    const float cy = std::isfinite(norm_cy) ? std::clamp(norm_cy, 0.0f, 1.0f) : 0.5f;
    const int want_x0 = int(std::lround(double(cx) * double(geom.out_w) - double(roi_w) * 0.5));
    const int want_y0 = int(std::lround(double(cy) * double(geom.out_h) - double(roi_h) * 0.5));
    const uint32_t ox0 = uint32_t(std::clamp(want_x0, 0, int(geom.out_w - roi_w)));
    const uint32_t oy0 = uint32_t(std::clamp(want_y0, 0, int(geom.out_h - roi_h)));

    const uint32_t halo = view.no_film ? 0u : 96u;
    const uint32_t pad_x0 = ox0 > halo ? ox0 - halo : 0u;
    const uint32_t pad_y0 = oy0 > halo ? oy0 - halo : 0u;
    const uint32_t pad_x1 = std::min(geom.out_w, ox0 + roi_w + halo);
    const uint32_t pad_y1 = std::min(geom.out_h, oy0 + roi_h + halo);
    const uint32_t pad_w = pad_x1 - pad_x0;
    const uint32_t pad_h = pad_y1 - pad_y0;

    double metered_ev = 0.0;
    const bool lock_ev = !view.no_film && solve_session_ev(session, params, metered_ev);

    uint32_t sub_x0 = 0, sub_y0 = 0, sub_w = 0, sub_h = 0;
    geom.source_bbox(pad_x0, pad_y0, pad_w, pad_h, sub_x0, sub_y0, sub_w, sub_h);
    std::vector<float> sub_rgb;
    if (!spk::view::read_source_rect(session, sub_x0, sub_y0, sub_w, sub_h, sub_rgb, src_w, src_h, error)) {
        return false;
    }
    cancel.check();

    std::vector<float> tile_rgb;
    geom.resample_subrect(sub_rgb.data(), sub_x0, sub_y0, sub_w, sub_h, pad_x0, pad_y0, pad_w, pad_h, tile_rgb);
    std::vector<float>().swap(sub_rgb);

    const std::string tile_params = make_tile_params_json(
        params, full_src_long, std::max(pad_w, pad_h), lock_ev, metered_ev);

    ScopedResult result;
    auto tile = open_tile_session(engine, tile_rgb, pad_w, pad_h, tile_params, cancel, error);
    if (!render_tile_session(std::move(tile), pad_w, pad_h, view, cancel, result, error)) {
        return false;
    }

    const uint32_t inner_dx = ox0 - pad_x0;
    const uint32_t inner_dy = oy0 - pad_y0;
    out.width = roi_w;
    out.height = roi_h;
    out.full_width = geom.out_w;
    out.full_height = geom.out_h;
    out.offset_x = ox0;
    out.offset_y = oy0;
    out.rgba8.resize(size_t(roi_w) * roi_h * 4);

    const Layer2::Frame frame = look ? look->frame(geom.out_w, geom.out_h) : Layer2::Frame{};
    const float inv_fw = 1.0f / float(geom.out_w);
    const float inv_fh = 1.0f / float(geom.out_h);
    const bool is_float = !result.float_rgb.empty();

    for (uint32_t y = 0; y < roi_h; ++y) {
        cancel.check();
        const uint32_t sy = inner_dy + y;
        const float v = (float(oy0 + y) + 0.5f) * inv_fh;
        uint8_t* dst_row = out.rgba8.data() + size_t(y) * roi_w * 4;
        for (uint32_t x = 0; x < roi_w; ++x) {
            const uint32_t sx = inner_dx + x;
            const float u = (float(ox0 + x) + 0.5f) * inv_fw;
            float c[3];
            if (is_float) {
                const float* p = result.float_rgb.data() + (size_t(sy) * result.r.row_stride_px + sx) * 3;
                c[0] = p[0]; c[1] = p[1]; c[2] = p[2];
            } else {
                const uint16_t* p = result.r.rgba16 + (size_t(sy) * result.r.row_stride_px + sx) * 4;
                c[0] = p[0] / 65535.0f;
                c[1] = p[1] / 65535.0f;
                c[2] = p[2] / 65535.0f;
            }
            grade_and_convert_pixel(c, is_float, u, v, look, frame, xf, development, dst_row + 4 * size_t(x));
        }
    }
    return true;
}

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
                          std::string& error) {
    if (!engine || src_rgb.size() != size_t(src_w) * src_h * 3 || !src_w || !src_h) {
        error = "invalid source frame for tiled export";
        return false;
    }
    if (!xf.ready() || icc.empty()) {
        error = "output transform or ICC profile unavailable";
        return false;
    }
    cancel.check();

    ViewFlags view;
    if (!take_app_keys(params_json, view, error)) return false;
    spk::Json params;
    if (!spk::Json::parse(params_json, params, error) || !params.is_object()) {
        error = "invalid tiled export parameters";
        return false;
    }

    const GeometrySpec geom = GeometrySpec::from_params(params, src_w, src_h);
    out_w = geom.out_w;
    out_h = geom.out_h;
    const uint32_t full_src_long = std::max(src_w, src_h);

    // Solve full-frame exposure once on a lightweight 512 px meter frame.
    double metered_ev = 0.0;
    bool lock_ev = false;
    int highlight_passes = 0;
    if (!view.no_film) {
        uint32_t mw = src_w, mh = src_h;
        fit_rgb_size(src_w, src_h, 512u, 0, mw, mh);
        std::vector<float> meter_rgb;
        if (mw != src_w || mh != src_h) {
            resize_area_rgb(src_rgb, src_w, src_h, mw, mh, meter_rgb);
        } else {
            meter_rgb = src_rgb;
        }
        const spk_image meter_img{meter_rgb.data(), mw, mh, 3};
        std::unique_ptr<spk_session, decltype(&spk_session_release)> meter_sess(
            spk_open(engine, &meter_img, params_json.c_str(), nullptr), &spk_session_release);
        if (!meter_sess) {
            const char* e = spk_last_error(nullptr);
            error = std::string("meter open: ") + (e && *e ? e : "unknown error");
            return false;
        }
        spk::Json resolved_params = params;
        char* resolved_text = nullptr;
        if (spk_get_params(meter_sess.get(), &resolved_text) == SPK_OK && resolved_text) {
            std::string ignore;
            spk::Json::parse(resolved_text, resolved_params, ignore);
            spk_string_free(resolved_text);
        }
        params = resolved_params;
        lock_ev = solve_session_ev(meter_sess.get(), params, metered_ev);
        highlight_passes = spk::view::highlight_passes(meter_sess.get());
    }

    constexpr uint32_t kTileW = 1920;
    constexpr uint32_t kTileH = 1408;
    constexpr uint32_t kOverlap = 128;
    const uint32_t halo = view.no_film ? 0u : 64u;

    const auto x_spans = make_tile_spans(out_w, kTileW, kOverlap);
    const auto y_spans = make_tile_spans(out_h, kTileH, kOverlap);

    const bool film_tiles = !view.no_film && (x_spans.size() > 1 || y_spans.size() > 1);
    if (film_tiles && !lock_ev) {
        error = "cannot meter the full frame for tiled export";
        return false;
    }
    // Measure the same cropped, oriented pixels that enter the film pass.
    // Multi-tile film uses the real source edge instead of shrinking film_format_mm.
    const auto open_tile = [&](uint32_t x, uint32_t y, uint32_t w, uint32_t h) {
        std::vector<float> rgb;
        geom.resample_subrect(src_rgb.data(), 0, 0, src_w, src_h, x, y, w, h, rgb);
        const auto wire = make_tile_params_json(params, full_src_long,
            film_tiles ? full_src_long : std::max(w, h), lock_ev, metered_ev);
        auto tile = open_tile_session(engine, rgb, w, h, wire, cancel, error);
        if (tile && film_tiles)
            spk::view::set_texture_frame(tile.get(), full_src_long, out_w, y * out_w + x, 0);
        return tile;
    };
    spk::view::HighlightPeaks peaks;
    if (film_tiles && highlight_passes &&
        !measure_frame_peaks(out_w, out_h, kTileW, kTileH, highlight_passes, cancel, open_tile, peaks, error))
        return false;

    auto spool = Rgba8Spool::create(path, out_w, out_h);
    const Layer2::Frame frame = look ? look->frame(out_w, out_h) : Layer2::Frame{};
    const float inv_fw = 1.0f / float(out_w);
    const float inv_fh = 1.0f / float(out_h);

    std::vector<float> prev_overlap;   // kOverlap * out_w * 3
    std::vector<float> band_accum;
    std::vector<uint8_t> row_scratch;
    FloatFrameCheck frame_check;

    for (size_t ty = 0; ty < y_spans.size(); ++ty) {
        cancel.check();
        const TileSpan& ys = y_spans[ty];
        band_accum.assign(size_t(ys.len) * out_w * 3, 0.0f);

        for (size_t tx = 0; tx < x_spans.size(); ++tx) {
            cancel.check();
            const TileSpan& xs = x_spans[tx];

            const uint32_t pad_x0 = xs.start > halo ? xs.start - halo : 0u;
            const uint32_t pad_y0 = ys.start > halo ? ys.start - halo : 0u;
            const uint32_t pad_x1 = std::min(out_w, xs.start + xs.len + halo);
            const uint32_t pad_y1 = std::min(out_h, ys.start + ys.len + halo);
            const uint32_t pad_w = pad_x1 - pad_x0;
            const uint32_t pad_h = pad_y1 - pad_y0;

            auto tile = open_tile(pad_x0, pad_y0, pad_w, pad_h);
            if (tile && peaks.exposure) spk::view::set_highlight_peaks(tile.get(), peaks);
            ScopedResult tile_res;
            if (!render_tile_session(std::move(tile), pad_w, pad_h, view, cancel, tile_res, error)) {
                return false;
            }

            const uint32_t dx0 = xs.start - pad_x0;
            const uint32_t dy0 = ys.start - pad_y0;
            const bool is_float = !tile_res.float_rgb.empty();

            std::vector<float> wx(xs.len);
            for (uint32_t lx = 0; lx < xs.len; ++lx) wx[lx] = tile_weight_1d(lx, xs);

            for (uint32_t ly = 0; ly < ys.len; ++ly) {
                const float wy = tile_weight_1d(ly, ys);
                float* dst_row = band_accum.data() + size_t(ly) * out_w * 3 + size_t(xs.start) * 3;
                const uint32_t sy = dy0 + ly;
                if (is_float) {
                    const float* srow = tile_res.float_rgb.data() + (size_t(sy) * tile_res.r.row_stride_px + dx0) * 3;
                    for (uint32_t lx = 0; lx < xs.len; ++lx) {
                        const float w = wx[lx] * wy;
                        dst_row[3 * lx + 0] += srow[3 * lx + 0] * w;
                        dst_row[3 * lx + 1] += srow[3 * lx + 1] * w;
                        dst_row[3 * lx + 2] += srow[3 * lx + 2] * w;
                    }
                } else {
                    const uint16_t* srow = tile_res.r.rgba16 + (size_t(sy) * tile_res.r.row_stride_px + dx0) * 4;
                    constexpr float inv65535 = 1.0f / 65535.0f;
                    for (uint32_t lx = 0; lx < xs.len; ++lx) {
                        const float w = wx[lx] * wy * inv65535;
                        dst_row[3 * lx + 0] += float(srow[4 * lx + 0]) * w;
                        dst_row[3 * lx + 1] += float(srow[4 * lx + 1]) * w;
                        dst_row[3 * lx + 2] += float(srow[4 * lx + 2]) * w;
                    }
                }
            }
        }

        // Fold in previous vertical overlap rows (already weighted by wy_prev).
        if (ys.left_overlap > 0 && prev_overlap.size() == size_t(ys.left_overlap) * out_w * 3) {
            const size_t n = prev_overlap.size();
            for (size_t i = 0; i < n; ++i) {
                band_accum[i] += prev_overlap[i];
            }
        }

        const uint32_t ready_rows = ys.len - ys.right_overlap;
        if (ready_rows > 0) {
            if (!frame_check.append(band_accum.data(), out_w, out_w, out_h, ys.start, ready_rows)) {
                error = "export check: " + frame_check.finish();
                return false;
            }
            for (uint32_t r = 0; r < ready_rows; r += 32u) {
                cancel.check();
                const uint32_t count = std::min(32u, ready_rows - r);
                row_scratch.resize(size_t(out_w) * count * 4);
                for (uint32_t rr = 0; rr < count; ++rr) {
                    const uint32_t gy = ys.start + r + rr;
                    const float v = (float(gy) + 0.5f) * inv_fh;
                    const float* srow = band_accum.data() + size_t(r + rr) * out_w * 3;
                    uint8_t* drow = row_scratch.data() + size_t(rr) * out_w * 4;
                    for (uint32_t x = 0; x < out_w; ++x) {
                        float c[3] = {srow[3 * x], srow[3 * x + 1], srow[3 * x + 2]};
                        grade_and_convert_pixel(
                            c, view.no_film, (float(x) + 0.5f) * inv_fw, v,
                            look, frame, &xf, view.no_film ? development : nullptr,
                            drow + 4 * size_t(x));
                    }
                }
                spool->append(row_scratch);
            }
        }

        if (ys.right_overlap > 0) {
            const size_t tail_floats = size_t(ys.right_overlap) * out_w * 3;
            prev_overlap.assign(
                band_accum.data() + size_t(ready_rows) * out_w * 3,
                band_accum.data() + size_t(ready_rows) * out_w * 3 + tail_floats);
        } else {
            prev_overlap.clear();
        }
    }

    const std::string check_err = frame_check.finish();
    if (!check_err.empty()) {
        error = "export check: " + check_err;
        return false;
    }
    std::vector<float>().swap(band_accum);
    std::vector<float>().swap(prev_overlap);
    spool->seal();

    const JpegRowSource source = [&](uint32_t y0, uint32_t count, std::vector<uint8_t>& scratch) {
        cancel.check();
        return spool->read(y0, count, scratch);
    };
    cancel.check();
    if (!write_jpeg444(path, out_w, out_h, quality, icc, source, error)) {
        return false;
    }
    if (cancel.cancelled()) {
        std::remove(path.c_str());
        cancel.check();
    }
    return true;
}

}  // namespace spk::android
