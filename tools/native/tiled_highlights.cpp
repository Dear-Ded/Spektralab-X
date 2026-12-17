// Spektralab-X - https://github.com/Dear-Ded/Spektralab-X
// Copyright (C) 2026 Spektralab-X contributors
// Additional terms under GPL-3.0 section 7 apply; see NOTICE.
// Two equal lights straddling a tile boundary, with a stronger point on either side.
#include "tiled_highlights.hpp"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

using RGB = std::vector<float>;
using RGBA = std::vector<uint16_t>;
using Session = std::unique_ptr<spk_session,decltype(&spk_session_release)>;
using spk::view::HighlightPeaks;
constexpr unsigned w = 160, h = 80, pad = 24;
constexpr size_t center = (w*(h/2)+w/2)*4;

void check(bool ok, std::string err) {
    if (ok) return;
    const char* reason = spk_last_error(nullptr);
    throw std::runtime_error(err + " " + (reason ? reason : ""));
}
RGBA render(spk_session* session, unsigned height) {
    spk_result result{};
    check(spk_render(session,"full",&result) == SPK_OK, "render");
    RGBA out;
    check(result.width == w && result.height == height && result.rgba16 && result.row_stride_px >= w, "dimensions");
    for (unsigned y=0; y<result.height; ++y) {
        const auto* line = result.rgba16 + y*4*result.row_stride_px;
        out.insert(out.end(),line,line+w*4);
    }
    spk_result_free(&result);
    return out;
}
int diff(const RGBA& a, const RGBA& b) {
    check(a.size() == b.size(),"shape");
    int d = 0;
    for (size_t i=0; i<a.size(); ++i) d = std::max(d,std::abs(int(a[i])-int(b[i])));
    return d;
}
unsigned trial(spk_engine* engine, bool cine, double boost, int hot) {
    const char* film = cine ? "cinestill_800t" : "kodak_portra_400";
    auto params = std::string(R"({"input_color_space":"ProPhoto RGB","input_cctf_decoding":false,
        "output_color_space":"ProPhoto RGB","output_cctf_encoding":true,"auto_exposure":false,
        "exposure_baseline_ev":0,"grain_active":false,"glare_active":false,
        "dir_couplers_active":false,"halation_scatter_amount":0,"lens_blur_um":0,
        "scanner_lens_blur":0,"scanner_unsharp_amount":0,"contrast_mask_active":false,
        "print_stock":"kodak_portra_endura","film_stock":")") + film + R"(","halation_active":)" +
        (cine ? "true" : "false") + R"(,"halation_boost_ev":)" + std::to_string(boost) + "}";
    RGB frame(2*w*h*3,.028f);
    auto dot = [&](int x,int y,float v) {
        auto pos = frame.begin()+3*(w*y+x);
        pos[0]=v; pos[1]=v*.83f; pos[2]=v*.71f;
    };
    for(int t : {0,1}) for (int y=-2; y<=2; ++y) for (int x=-2; x<=2; ++x)
        dot(w/2+x,h/2+t*h+y,4.f);
    if (hot>=0) dot(12,hot*h+h/2,16.f);
    auto open = [&](int which, bool padded = false) -> Session {
        unsigned begin = which==1 ? h-(padded?pad:0) : 0;
        unsigned rows = which<0 ? 2*h : h+(padded?pad:0);
        spk_image input{frame.data()+3*w*begin,w,rows,3};
        Session session(spk_open(engine,&input,params.c_str(),nullptr),&spk_session_release);
        check(bool(session),"open");
        spk::view::set_texture_frame(session.get(),2*h,w,begin*w,0);
        return session;
    };
    auto whole = open(-1);
    const int passes = spk::view::highlight_passes(whole.get());
    check(passes == int(cine) + int(boost!=0),"passes");
    const auto ref = render(whole.get(), 2*h);
    whole.reset();
    HighlightPeaks peaks;
    std::string err;
    int reads = 0;
    auto open_part = [&](unsigned x, unsigned y, unsigned width, unsigned height) {
        check(!x && (y == 0 || y == h) && width == w && height == h, "scan rectangle");
        ++reads;
        return open(int(y / h));
    };
    const bool ok = spk::android::measure_frame_peaks(w, 2*h, w, h, passes, {}, open_part, peaks, err);
    check(ok, "scan " + err);
    check(reads == 2 * passes, "scan count");
    if (passes) {
        auto measure = [&](HighlightPeaks known) {
            auto full = open(-1);
            double val = 0;
            const bool measured = spk::view::measure_highlight_peak(full.get(), known, val, err);
            check(measured && std::isfinite(val), "measure " + err);
            return val;
        };
        check(peaks.exposure == measure({}), "exposure peak mismatch");
        const double boosted = passes == 2 ? measure({peaks.exposure, {}}) : *peaks.exposure;
        check(peaks.boosted == boosted, "headroom peak mismatch");
    }
    if (passes == 2 && hot == 1 && boost == .8) {
        std::atomic<uint64_t> stopped{0};
        spk::android::OutputCancel cancel(stopped);
        HighlightPeaks unused;
        reads = 0;
        bool cancelled = false;
        try {
            spk::android::measure_frame_peaks(w, 2*h, w, h, passes, cancel,
                [&](unsigned x, unsigned y, unsigned width, unsigned height) {
                    auto tile = open_part(x, y, width, height);
                    stopped.fetch_add(1);
                    return tile;
                }, unused, err);
        } catch (const std::runtime_error& e) {
            cancelled = std::string(e.what()) == "render cancelled";
        }
        check(cancelled && reads == 1 && !unused.exposure, "scan cancellation");
    }
    RGBA parts[2];
    for (int corrected : {0,1}) for (int t : {0,1}) {
        auto tile = open(t,true);
        if (corrected && peaks.exposure) spk::view::set_highlight_peaks(tile.get(),peaks);
        auto piece = render(tile.get(), h + pad);
        auto start = piece.begin()+4*w*(t?pad:0);
        parts[corrected].insert(parts[corrected].end(),start,start+4*w*h);
    }
    int before = diff(ref,parts[0]), after = diff(ref,parts[1]);
    std::printf("%s,%.1f,%d,%d,%.9g,%.9g,%u,%u,%u,%u,%u,%u,%d,%d\n",film,boost,hot,passes,
        peaks.exposure.value_or(0),peaks.boosted.value_or(0),ref[center],ref[center+4*w*h],
        parts[0][center],parts[0][center+4*w*h],parts[1][center],parts[1][center+4*w*h],before,after);
    std::fflush(stdout);
    check(after==0,"output mismatch");
    if (passes==0 || hot<0) check(before==0,"unexpected difference on control");
    return unsigned(before>0);
}
int main(int argc, char** argv) try {
    check(argc==2,"resources");
    std::unique_ptr<spk_engine,decltype(&spk_engine_destroy)> engine(
        spk_engine_create(argv[1],nullptr),&spk_engine_destroy);
    check(bool(engine),"engine_create");
    std::puts("film,boostEV,hot,passes,peak1,peak2,fullAR,fullBR,oldAR,oldBR,newAR,newBR,maxOldDelta,maxNewDelta");
    unsigned n = 0;
    for (bool cine : {false,true}) for (double ev : {0.,.8,3.}) for (int hot : {1,0,-1})
        n += trial(engine.get(),cine,ev,hot);
    check(n > 0, "fixture missed the local peak error");
    std::printf("PASS 18 comparisons, %u local disagreements resolved\n",n);

    return 0;
} catch (const std::exception& e) {
    std::fprintf(stderr,"FAIL %s\n",e.what());
    return 1;
}
