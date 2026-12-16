/**
 * bg_inpaint.cpp — Depth-discontinuity disocclusion detection, multi-scale
 * Push-Pull background synthesis (with MI-GAN NPU override hook), and
 * metric 3D Gaussian back-projection.
 */
#include "bg_inpaint.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <sys/stat.h>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#define BG_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "SharpCore", __VA_ARGS__)
#define BG_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "SharpCore", __VA_ARGS__)
#define BG_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "SharpCore", __VA_ARGS__)
#else
#define BG_LOGI(...) do { fprintf(stdout, "[SharpCore] " __VA_ARGS__); fprintf(stdout, "\n"); } while (0)
#define BG_LOGW(...) do { fprintf(stderr, "[SharpCore] WARN: " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define BG_LOGE(...) do { fprintf(stderr, "[SharpCore] ERROR: " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

namespace {

constexpr int S = BG_INPAINT_SIZE;
constexpr int S2 = S * S;
constexpr int kBorderMargin = 4;
constexpr float kMaxMaskFraction = 0.45f;

struct BgInpaintProfile {
    const char* name;
    float maxBgDepth;
    float safeBgMul;
    float safeFgMul;
    float bgScaleMul;
    float bgZMul;
    float bgOpacity;
    float pinholeMaxOp;
    float pinholeDepthMul;
    float pinholeScaleMul;
    float pinholeZMul;
    float pinholeOpacity;
    bool useMaxEdgeDepth;
    bool cleanBgOnly;
};

// 方案 A：零合并锐度版配套的远景/孔洞保守参数（已归档）
constexpr BgInpaintProfile kSchemeA {
    "SchemeA", 1000.0f, 1.03f, 1.08f, 0.92f, 0.24f, 0.92f, 0.15f, 1.035f, 0.88f, 0.24f, 0.85f, false, false
};

// 方案 A2：前后景纯净分割 + 纯后景采样补洞 + 生成期防拉丝（已归档）
constexpr BgInpaintProfile kSchemeA2 {
    "SchemeA2", 1000.0f, 1.02f, 1.15f, 0.92f, 0.24f, 0.92f, 0.15f, 1.035f, 0.88f, 0.24f, 0.85f, true, true
};

// 方案 B+：EdgeCrop + 视锥对数深度 SOR + 远景无截断（当前启用）
constexpr BgInpaintProfile kSchemeB {
    "SchemeB", 1000.0f, 1.015f, 1.05f, 0.90f, 0.25f, 0.94f, 0.40f, 1.008f, 0.90f, 0.25f, 0.92f, false, false
};

static constexpr const BgInpaintProfile& kActiveBgProfile = kSchemeB;

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float srgb_to_linear(float c) {
    c = clampf(c, 0.0f, 1.0f);
    if (c <= 0.04045f) {
        return c / 12.92f;
    }
    return powf((c + 0.055f) / 1.055f, 2.4f);
}

void downsample_to_512(
    const float *image_nchw,
    const float *depth_layer0,
    int img_size,
    std::vector<float> &rgb_out,
    std::vector<float> &depth_out)
{
    rgb_out.assign(3 * S2, 0.0f);
    depth_out.assign(S2, 1.0f);

    const int block = img_size / S;
    const bool exact_block = (block >= 1 && block * S == img_size);
    const float inv_area = exact_block ? (1.0f / static_cast<float>(block * block)) : 1.0f;

    for (int y = 0; y < S; ++y) {
        for (int x = 0; x < S; ++x) {
            const int dst_idx = y * S + x;
            if (exact_block) {
                const int sy0 = y * block;
                const int sx0 = x * block;
                float r_sum = 0.0f, g_sum = 0.0f, b_sum = 0.0f;
                float d_sum = 0.0f;
                float d_min = 1e9f;
                float d_max = 0.0f;
                int d_cnt = 0;
                for (int dy = 0; dy < block; ++dy) {
                    const int sy = sy0 + dy;
                    const int row = sy * img_size;
                    for (int dx = 0; dx < block; ++dx) {
                        const int src_idx = row + (sx0 + dx);
                        r_sum += image_nchw[0 * img_size * img_size + src_idx];
                        g_sum += image_nchw[1 * img_size * img_size + src_idx];
                        b_sum += image_nchw[2 * img_size * img_size + src_idx];
                        const float dv = depth_layer0[src_idx];
                        if (std::isfinite(dv) && dv > 0.0f) {
                            const float dc = clampf(dv, 1e-3f, 1e4f);
                            d_sum += dc;
                            d_min = std::min(d_min, dc);
                            d_max = std::max(d_max, dc);
                            ++d_cnt;
                        }
                    }
                }
                float d_cell = 10.0f;
                if (d_cnt > 0 && kActiveBgProfile.useMaxEdgeDepth && d_max > d_min * 1.15f) {
                    d_cell = d_max;
                    float bg_r = 0.0f, bg_g = 0.0f, bg_b = 0.0f;
                    int bg_cnt = 0;
                    const float bg_thresh = d_max * 0.90f;
                    for (int dy = 0; dy < block; ++dy) {
                        const int row = (sy0 + dy) * img_size;
                        for (int dx = 0; dx < block; ++dx) {
                            const int src_idx = row + (sx0 + dx);
                            const float dv = depth_layer0[src_idx];
                            if (std::isfinite(dv) && dv >= bg_thresh) {
                                bg_r += image_nchw[0 * img_size * img_size + src_idx];
                                bg_g += image_nchw[1 * img_size * img_size + src_idx];
                                bg_b += image_nchw[2 * img_size * img_size + src_idx];
                                ++bg_cnt;
                            }
                        }
                    }
                    if (bg_cnt > 0) {
                        const float inv_bg = 1.0f / static_cast<float>(bg_cnt);
                        r_sum = bg_r / (inv_area * static_cast<float>(bg_cnt));
                        g_sum = bg_g / (inv_area * static_cast<float>(bg_cnt));
                        b_sum = bg_b / (inv_area * static_cast<float>(bg_cnt));
                        (void)inv_bg;
                    }
                } else if (d_cnt > 0) {
                    d_cell = d_sum / static_cast<float>(d_cnt);
                }
                rgb_out[0 * S2 + dst_idx] = clampf(r_sum * inv_area, 0.0f, 1.0f);
                rgb_out[1 * S2 + dst_idx] = clampf(g_sum * inv_area, 0.0f, 1.0f);
                rgb_out[2 * S2 + dst_idx] = clampf(b_sum * inv_area, 0.0f, 1.0f);
                depth_out[dst_idx] = clampf(d_cell, 1e-3f, 1e4f);
            } else {
                const int sy = std::min(img_size - 1, (y * img_size) / S);
                const int sx = std::min(img_size - 1, (x * img_size) / S);
                const int src_idx = sy * img_size + sx;
                rgb_out[0 * S2 + dst_idx] = clampf(image_nchw[0 * img_size * img_size + src_idx], 0.0f, 1.0f);
                rgb_out[1 * S2 + dst_idx] = clampf(image_nchw[1 * img_size * img_size + src_idx], 0.0f, 1.0f);
                rgb_out[2 * S2 + dst_idx] = clampf(image_nchw[2 * img_size * img_size + src_idx], 0.0f, 1.0f);
                const float dv = depth_layer0[src_idx];
                depth_out[dst_idx] = (std::isfinite(dv) && dv > 0.0f) ? clampf(dv, 1e-3f, 1e4f) : 10.0f;
            }
        }
    }
}

struct BfsNode {
    int idx;
    float fg_depth;
    float bg_depth;
    int dist;
};

int build_disocclusion_masks(
    const std::vector<float> &depth,
    float jump_ratio,
    int fg_radius,
    std::vector<uint8_t> &mask,
    std::vector<uint8_t> &fg_blocked,
    std::vector<uint8_t> &bg_source,
    std::vector<float> &pixel_bg_depth,
    int *out_bg_source_count)
{
    mask.assign(S2, 0);
    fg_blocked.assign(S2, 0);
    bg_source.assign(S2, 0);
    pixel_bg_depth.assign(S2, 0.0f);
    if (out_bg_source_count) *out_bg_source_count = 0;

    std::vector<int> best_dist(S2, fg_radius + 1);
    std::deque<BfsNode> q;
    std::vector<int> bg_anchor_qs;

    static constexpr int kProbeOffsets[12][2] = {
        {-1, 0}, {1, 0}, {0, -1}, {0, 1},
        {-2, 0}, {2, 0}, {0, -2}, {0, 2},
        {-3, 0}, {3, 0}, {0, -3}, {0, 3}
    };
    const int probe_count = kActiveBgProfile.cleanBgOnly ? 12 : 8;
    static constexpr int kNbr4[4][2] = {
        {-1, 0}, {1, 0}, {0, -1}, {0, 1}
    };

    // Compute median depth via subsampling (every 16th pixel) for depth-adaptive edge detection
    std::vector<float> depth_samples;
    depth_samples.reserve(S2 / 16 + 1);
    for (int i = 0; i < S2; i += 16) {
        depth_samples.push_back(depth[i]);
    }
    const size_t mid = depth_samples.size() / 2;
    std::nth_element(depth_samples.begin(), depth_samples.begin() + mid, depth_samples.end());
    const float med_depth = depth_samples[mid];
    const float near_jump = (jump_ratio <= 1.20f) ? 1.09f : 1.22f;

    // 1. Seed foreground jump edges
    for (int y = kBorderMargin; y < S - kBorderMargin; ++y) {
        for (int x = kBorderMargin; x < S - kBorderMargin; ++x) {
            const int p = y * S + x;
            const float dp = depth[p];
            const float local_jump = (dp < med_depth) ? std::min(jump_ratio, near_jump) : jump_ratio;
            float max_bg = 0.0f;
            int best_q = -1;
            bool is_seed = false;
            for (int k = 0; k < probe_count; ++k) {
                const int nx = x + kProbeOffsets[k][0];
                const int ny = y + kProbeOffsets[k][1];
                if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
                const int nidx = ny * S + nx;
                const float dq = depth[nidx];
                if (dq / dp > local_jump) {
                    is_seed = true;
                    if (dq > max_bg) {
                        max_bg = dq;
                        best_q = nidx;
                    }
                }
            }
            if (is_seed) {
                mask[p] = 1;
                best_dist[p] = 0;
                pixel_bg_depth[p] = max_bg;
                q.push_back({p, dp, max_bg, 0});
                if (best_q >= 0) {
                    bg_anchor_qs.push_back(best_q);
                }
            }
        }
    }

    if (q.empty()) {
        return 0;
    }

    // 2. Bounded BFS into foreground side
    const float fg_stop_mul = kActiveBgProfile.cleanBgOnly ? 0.90f : 0.92f;
    while (!q.empty()) {
        const BfsNode cur = q.front();
        q.pop_front();
        if (cur.dist >= fg_radius) continue;

        const int cx = cur.idx % S;
        const int cy = cur.idx / S;
        for (int k = 0; k < 4; ++k) {
            const int nx = cx + kNbr4[k][0];
            const int ny = cy + kNbr4[k][1];
            if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
            const int nidx = ny * S + nx;
            const int ndist = cur.dist + 1;
            if (ndist >= best_dist[nidx]) continue;

            const float dn = depth[nidx];
            if (dn < cur.bg_depth * fg_stop_mul && fabsf(logf(dn / cur.fg_depth)) < 0.35f) {
                mask[nidx] = 1;
                best_dist[nidx] = ndist;
                pixel_bg_depth[nidx] = cur.bg_depth;
                q.push_back({nidx, cur.fg_depth, cur.bg_depth, ndist});
            }
        }
    }

    if (kActiveBgProfile.cleanBgOnly) {
        // 3a. Identify transition/fringe pixels on 512x512 whose 3x3 neighborhood spans a depth cliff
        std::vector<uint8_t> is_edge_fringe(S2, 0);
        for (int y = 1; y < S - 1; ++y) {
            for (int x = 1; x < S - 1; ++x) {
                const int p = y * S + x;
                float zmin = depth[p], zmax = depth[p];
                for (int dy = -1; dy <= 1; ++dy) {
                    for (int dx = -1; dx <= 1; ++dx) {
                        const float d = depth[(y + dy) * S + (x + dx)];
                        if (d < zmin) zmin = d;
                        if (d > zmax) zmax = d;
                    }
                }
                if (zmax > zmin * 1.12f) {
                    is_edge_fringe[p] = 1;
                }
            }
        }

        // 3b. Bounded BFS strictly on the background side from bg anchors (never enters foreground)
        struct BgBfsNode { int idx; float anchor_d; int dist; };
        std::vector<int> bg_best_dist(S2, 17);
        std::deque<BgBfsNode> bg_q;
        for (int aq : bg_anchor_qs) {
            if (mask[aq] == 1) continue;
            if (bg_best_dist[aq] > 0) {
                bg_best_dist[aq] = 0;
                bg_q.push_back({aq, depth[aq], 0});
            }
        }
        while (!bg_q.empty()) {
            const BgBfsNode cur = bg_q.front();
            bg_q.pop_front();
            if (cur.dist >= 2 && !is_edge_fringe[cur.idx]) {
                bg_source[cur.idx] = 1;
            }
            if (cur.dist >= 16) continue;
            const int cx = cur.idx % S;
            const int cy = cur.idx / S;
            for (int k = 0; k < 4; ++k) {
                const int nx = cx + kNbr4[k][0];
                const int ny = cy + kNbr4[k][1];
                if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
                const int nidx = ny * S + nx;
                const int ndist = cur.dist + 1;
                if (ndist >= bg_best_dist[nidx]) continue;
                if (mask[nidx] == 1) continue;
                const float dn = depth[nidx];
                if (dn >= cur.anchor_d * 0.88f && dn <= cur.anchor_d * 1.30f) {
                    bg_best_dist[nidx] = ndist;
                    bg_q.push_back({nidx, cur.anchor_d, ndist});
                }
            }
        }

        // Fallback for narrow background slits: ensure every anchor neighborhood has >=1 bg_source pixel
        for (int aq : bg_anchor_qs) {
            if (mask[aq] == 1) continue;
            const int ax = aq % S;
            const int ay = aq / S;
            bool has_src = false;
            for (int dy = -2; dy <= 2 && !has_src; ++dy) {
                const int ny = ay + dy;
                if (ny < 0 || ny >= S) continue;
                for (int dx = -2; dx <= 2; ++dx) {
                    const int nx = ax + dx;
                    if (nx < 0 || nx >= S) continue;
                    if (bg_source[ny * S + nx] == 1) { has_src = true; break; }
                }
            }
            if (!has_src) {
                bg_source[aq] = 1;
            }
        }

        // 4a. Dilate mask by 2 pixels ONLY into transition fringe pixels not marked as bg_source
        for (int iter = 0; iter < 2; ++iter) {
            std::vector<uint8_t> next_mask = mask;
            std::vector<float> next_bg_d = pixel_bg_depth;
            for (int y = 0; y < S; ++y) {
                for (int x = 0; x < S; ++x) {
                    const int p = y * S + x;
                    if (mask[p] != 1) continue;
                    for (int k = 0; k < 4; ++k) {
                        const int nx = x + kNbr4[k][0];
                        const int ny = y + kNbr4[k][1];
                        if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
                        const int nidx = ny * S + nx;
                        if (next_mask[nidx] == 0 && is_edge_fringe[nidx] == 1 && bg_source[nidx] == 0) {
                            next_mask[nidx] = 1;
                            if (next_bg_d[nidx] <= 0.0f) {
                                next_bg_d[nidx] = pixel_bg_depth[p];
                            }
                        }
                    }
                }
            }
            mask.swap(next_mask);
            pixel_bg_depth.swap(next_bg_d);
        }

        int src_cnt = 0;
        int count = 0;
        for (int i = 0; i < S2; ++i) {
            if (bg_source[i] == 1) ++src_cnt;
            if (mask[i] == 1) ++count;
        }
        if (out_bg_source_count) *out_bg_source_count = src_cnt;
        return count;
    }

    // Legacy SchemeA / SchemeB path: 3-pixel fg_blocked + unblocked mask dilation
    std::vector<float> block_bg_depth(S2, 0.0f);
    std::deque<std::pair<int, int>> block_q;
    for (int y = 0; y < S; ++y) {
        for (int x = 0; x < S; ++x) {
            const int p = y * S + x;
            if (mask[p] != 1) continue;
            const float bgd = pixel_bg_depth[p];
            for (int k = 0; k < 4; ++k) {
                const int nx = x + kNbr4[k][0];
                const int ny = y + kNbr4[k][1];
                if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
                const int nidx = ny * S + nx;
                if (mask[nidx] == 0 && depth[nidx] < bgd * 0.92f) {
                    if (fg_blocked[nidx] == 0) {
                        fg_blocked[nidx] = 1;
                        block_bg_depth[nidx] = bgd;
                        block_q.push_back({nidx, 0});
                    }
                }
            }
        }
    }

    // Dilate fg_blocked by 3 pixels into foreground-depth pixels
    while (!block_q.empty()) {
        const int cur = block_q.front().first;
        const int dist = block_q.front().second;
        block_q.pop_front();
        if (dist >= 3) continue;

        const int cx = cur % S;
        const int cy = cur / S;
        const float bgd = block_bg_depth[cur];
        for (int k = 0; k < 4; ++k) {
            const int nx = cx + kNbr4[k][0];
            const int ny = cy + kNbr4[k][1];
            if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
            const int nidx = ny * S + nx;
            if (mask[nidx] == 0 && fg_blocked[nidx] == 0 && depth[nidx] < bgd * 0.92f) {
                fg_blocked[nidx] = 1;
                block_bg_depth[nidx] = bgd;
                block_q.push_back({nidx, dist + 1});
            }
        }
    }

    // 4. Dilate mask by 2 pixels into the background side (unblocked pixels)
    //    to remove anti-aliased foreground color bleed at the silhouette.
    for (int iter = 0; iter < 2; ++iter) {
        std::vector<uint8_t> next_mask = mask;
        for (int y = 0; y < S; ++y) {
            for (int x = 0; x < S; ++x) {
                const int p = y * S + x;
                if (mask[p] != 1) continue;
                for (int k = 0; k < 4; ++k) {
                    const int nx = x + kNbr4[k][0];
                    const int ny = y + kNbr4[k][1];
                    if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
                    const int nidx = ny * S + nx;
                    if (next_mask[nidx] == 0 && fg_blocked[nidx] == 0) {
                        next_mask[nidx] = 1;
                    }
                }
            }
        }
        mask.swap(next_mask);
    }

    int count = 0;
    for (int i = 0; i < S2; ++i) {
        if (mask[i] == 1) ++count;
    }
    return count;
}

struct PyrLevel {
    int size;
    // 5 channels per pixel: r*w, g*w, b*w, log_depth*w, w
    std::vector<float> data;
};

void push_pull_inpaint(
    const std::vector<float> &rgb,
    const std::vector<float> &depth,
    const std::vector<uint8_t> &mask,
    const std::vector<uint8_t> &fg_blocked,
    const std::vector<uint8_t> &bg_source,
    const std::vector<float> &pixel_bg_depth,
    std::vector<float> &bg_rgb,
    std::vector<float> &bg_depth)
{
    static constexpr int kLevels = 8; // 512, 256, 128, 64, 32, 16, 8, 4
    std::vector<PyrLevel> pyr(kLevels);

    // Level 0 (512x512): in cleanBgOnly mode, ONLY verified background pixels have w=1.0
    pyr[0].size = S;
    pyr[0].data.resize(static_cast<size_t>(S2) * 5);
    for (int i = 0; i < S2; ++i) {
        const float w = kActiveBgProfile.cleanBgOnly
            ? ((bg_source[i] == 1 && mask[i] == 0) ? 1.0f : 0.0f)
            : ((mask[i] == 0 && fg_blocked[i] == 0) ? 1.0f : 0.0f);
        float *dst = &pyr[0].data[static_cast<size_t>(i) * 5];
        dst[0] = rgb[0 * S2 + i] * w;
        dst[1] = rgb[1 * S2 + i] * w;
        dst[2] = rgb[2 * S2 + i] * w;
        dst[3] = logf(depth[i]) * w;
        dst[4] = w;
    }

    // Pull phase: 2x2 sum downsample
    for (int lvl = 1; lvl < kLevels; ++lvl) {
        const int ps = pyr[lvl - 1].size;
        const int cs = ps / 2;
        pyr[lvl].size = cs;
        pyr[lvl].data.assign(static_cast<size_t>(cs) * cs * 5, 0.0f);

        const float *src = pyr[lvl - 1].data.data();
        float *dst = pyr[lvl].data.data();
        for (int y = 0; y < cs; ++y) {
            for (int x = 0; x < cs; ++x) {
                float acc[5] = {0, 0, 0, 0, 0};
                for (int dy = 0; dy < 2; ++dy) {
                    for (int dx = 0; dx < 2; ++dx) {
                        const int sidx = ((2 * y + dy) * ps + (2 * x + dx)) * 5;
                        for (int c = 0; c < 5; ++c) {
                            acc[c] += src[sidx + c];
                        }
                    }
                }
                const int didx = (y * cs + x) * 5;
                for (int c = 0; c < 5; ++c) {
                    dst[didx + c] = acc[c];
                }
            }
        }
    }

    // Normalize coarsest level fallback in case a node had zero weight
    {
        PyrLevel &top = pyr[kLevels - 1];
        const int ts2 = top.size * top.size;
        double sum_c[4] = {0, 0, 0, 0};
        double sum_w = 0.0;
        for (int i = 0; i < ts2; ++i) {
            const float *p = &top.data[static_cast<size_t>(i) * 5];
            sum_c[0] += p[0];
            sum_c[1] += p[1];
            sum_c[2] += p[2];
            sum_c[3] += p[3];
            sum_w += p[4];
        }
        if (sum_w > 1e-6) {
            for (int i = 0; i < ts2; ++i) {
                float *p = &top.data[static_cast<size_t>(i) * 5];
                if (p[4] <= 1e-6f) {
                    p[0] = static_cast<float>(sum_c[0] / sum_w);
                    p[1] = static_cast<float>(sum_c[1] / sum_w);
                    p[2] = static_cast<float>(sum_c[2] / sum_w);
                    p[3] = static_cast<float>(sum_c[3] / sum_w);
                    p[4] = 1.0f;
                }
            }
        }
    }

    // Push phase: bilinearly upsample parent normalized values into pixels with w < 1
    for (int lvl = kLevels - 2; lvl >= 0; --lvl) {
        const int cs = pyr[lvl].size;
        const int ps = pyr[lvl + 1].size;
        const float *parent = pyr[lvl + 1].data.data();
        float *cur = pyr[lvl].data.data();

        for (int y = 0; y < cs; ++y) {
            const float py = (static_cast<float>(y) + 0.5f) * 0.5f - 0.5f;
            const int y0 = std::max(0, static_cast<int>(floorf(py)));
            const int y1 = std::min(ps - 1, y0 + 1);
            const float fy = clampf(py - static_cast<float>(y0), 0.0f, 1.0f);

            for (int x = 0; x < cs; ++x) {
                float *dst = &cur[(y * cs + x) * 5];
                const float w = dst[4];
                if (w >= 0.9999f) continue;

                const float px = (static_cast<float>(x) + 0.5f) * 0.5f - 0.5f;
                const int x0 = std::max(0, static_cast<int>(floorf(px)));
                const int x1 = std::min(ps - 1, x0 + 1);
                const float fx = clampf(px - static_cast<float>(x0), 0.0f, 1.0f);

                const int idx00 = (y0 * ps + x0) * 5;
                const int idx10 = (y0 * ps + x1) * 5;
                const int idx01 = (y1 * ps + x0) * 5;
                const int idx11 = (y1 * ps + x1) * 5;

                const float bweights[4] = {
                    (1.0f - fx) * (1.0f - fy),
                    fx * (1.0f - fy),
                    (1.0f - fx) * fy,
                    fx * fy
                };
                const int idxs[4] = {idx00, idx10, idx01, idx11};

                float pval[4] = {0, 0, 0, 0};
                float wsum = 0.0f;
                for (int t = 0; t < 4; ++t) {
                    const float pw = parent[idxs[t] + 4];
                    if (pw > 1e-6f) {
                        const float tw = bweights[t];
                        wsum += tw;
                        for (int c = 0; c < 4; ++c) {
                            pval[c] += tw * (parent[idxs[t] + c] / pw);
                        }
                    }
                }
                if (wsum > 1e-6f) {
                    for (int c = 0; c < 4; ++c) {
                        const float parent_norm = pval[c] / wsum;
                        dst[c] = dst[c] + (1.0f - w) * parent_norm;
                    }
                    dst[4] = 1.0f;
                }
            }
        }
    }

    bg_rgb.resize(3 * S2);
    bg_depth.resize(S2);
    for (int i = 0; i < S2; ++i) {
        const float *src = &pyr[0].data[static_cast<size_t>(i) * 5];
        const float w = src[4] > 1e-6f ? src[4] : 1.0f;
        bg_rgb[0 * S2 + i] = clampf(src[0] / w, 0.0f, 1.0f);
        bg_rgb[1 * S2 + i] = clampf(src[1] / w, 0.0f, 1.0f);
        bg_rgb[2 * S2 + i] = clampf(src[2] / w, 0.0f, 1.0f);
        bg_depth[i] = clampf(expf(src[3] / w), 0.05f, kActiveBgProfile.maxBgDepth);
    }

    // 8 iterations of 4-neighbor Jacobi smoothing on bg_depth strictly inside mask == 1
    static constexpr int kNbr4[4][2] = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
    std::vector<float> tmp_depth = bg_depth;
    for (int iter = 0; iter < 8; ++iter) {
        for (int y = 0; y < S; ++y) {
            for (int x = 0; x < S; ++x) {
                const int p = y * S + x;
                if (mask[p] != 1) continue;
                float sum = bg_depth[p];
                int cnt = 1;
                for (int k = 0; k < 4; ++k) {
                    const int nx = x + kNbr4[k][0];
                    const int ny = y + kNbr4[k][1];
                    if (nx < 0 || nx >= S || ny < 0 || ny >= S) continue;
                    const int nidx = ny * S + nx;
                    const bool valid_nbr = kActiveBgProfile.cleanBgOnly
                        ? (mask[nidx] == 1 || bg_source[nidx] == 1)
                        : (mask[nidx] == 1 || fg_blocked[nidx] == 0);
                    if (valid_nbr) {
                        sum += bg_depth[nidx];
                        ++cnt;
                    }
                }
                tmp_depth[p] = sum / static_cast<float>(cnt);
            }
        }
        bg_depth.swap(tmp_depth);
    }

    // Background safety push-back so synthesized Gaussians stay strictly behind crisp foreground
    for (int i = 0; i < S2; ++i) {
        if (mask[i] == 1) {
            if (kActiveBgProfile.cleanBgOnly) {
                const float floor_bg = (pixel_bg_depth[i] > 0.05f) ? pixel_bg_depth[i] : bg_depth[i];
                const float safe_d = std::max(
                    std::max(bg_depth[i], floor_bg) * kActiveBgProfile.safeBgMul,
                    depth[i] * kActiveBgProfile.safeFgMul
                );
                bg_depth[i] = clampf(safe_d, 0.05f, kActiveBgProfile.maxBgDepth);
            } else {
                const float safe_d = std::max(
                    bg_depth[i] * kActiveBgProfile.safeBgMul,
                    depth[i] * kActiveBgProfile.safeFgMul
                );
                bg_depth[i] = clampf(safe_d, 0.05f, kActiveBgProfile.maxBgDepth);
            }
        }
    }
}

bool try_load_npu_bg_rgb(const char *work_dir, std::vector<float> &bg_rgb) {
    if (!work_dir || work_dir[0] == '\0') return false;
    char path[512];
    snprintf(path, sizeof(path), "%s/inpaint_bg_rgb.raw", work_dir);
    struct stat st{};
    if (stat(path, &st) != 0) return false;
    const size_t expected_bytes = static_cast<size_t>(3 * S2) * sizeof(float);
    if (static_cast<size_t>(st.st_size) != expected_bytes) {
        BG_LOGW("bg_inpaint: %s size=%lld != expected %zu, ignoring",
                path, static_cast<long long>(st.st_size), expected_bytes);
        return false;
    }
    FILE *f = fopen(path, "rb");
    if (!f) return false;
    std::vector<float> buf(3 * S2);
    const size_t got = fread(buf.data(), sizeof(float), 3 * S2, f);
    fclose(f);
    if (got != static_cast<size_t>(3 * S2)) return false;

    bg_rgb.swap(buf);
    BG_LOGI("bg_inpaint: loaded NPU inpainted RGB from %s", path);
    return true;
}

void dump_debug_raws(
    const char *work_dir,
    const std::vector<uint8_t> &mask,
    const std::vector<float> &bg_rgb)
{
    if (!work_dir || work_dir[0] == '\0') return;
    if (!getenv("BG_INPAINT_DUMP")) return;

    char path[512];
    snprintf(path, sizeof(path), "%s/inpaint_mask.raw", work_dir);
    if (FILE *fm = fopen(path, "wb")) {
        std::vector<float> mask_f(S2);
        for (int i = 0; i < S2; ++i) mask_f[i] = mask[i] ? 1.0f : 0.0f;
        fwrite(mask_f.data(), sizeof(float), S2, fm);
        fclose(fm);
    }
    snprintf(path, sizeof(path), "%s/inpaint_bg_rgb.raw", work_dir);
    if (FILE *fr = fopen(path, "wb")) {
        fwrite(bg_rgb.data(), sizeof(float), 3 * S2, fr);
        fclose(fr);
    }
}

bool append_soa_gaussians(
    Gaussians3DFlat *g,
    int M,
    const std::vector<float> &add_mean,
    const std::vector<float> &add_sv,
    const std::vector<float> &add_quat,
    const std::vector<float> &add_col,
    const std::vector<float> &add_op)
{
    if (!g || M <= 0) return true;
    const int N = g->num_points;
    const size_t total = static_cast<size_t>(N) + static_cast<size_t>(M);

    auto realloc_soa = [&](float *&ptr, int channels, const std::vector<float> &add_buf) -> bool {
        float *dst = static_cast<float *>(malloc(static_cast<size_t>(channels) * total * sizeof(float)));
        if (!dst) return false;
        for (int c = 0; c < channels; ++c) {
            if (N > 0 && ptr) {
                memcpy(dst + static_cast<size_t>(c) * total,
                       ptr + static_cast<size_t>(c) * N,
                       static_cast<size_t>(N) * sizeof(float));
            }
            memcpy(dst + static_cast<size_t>(c) * total + N,
                   add_buf.data() + static_cast<size_t>(c) * M,
                   static_cast<size_t>(M) * sizeof(float));
        }
        free(ptr);
        ptr = dst;
        return true;
    };

    float *new_mean = g->mean_vectors;
    float *new_sv = g->singular_values;
    float *new_quat = g->quaternions;
    float *new_col = g->colors;
    float *new_op = g->opacities;

    if (!realloc_soa(new_mean, 3, add_mean) ||
        !realloc_soa(new_sv, 3, add_sv) ||
        !realloc_soa(new_quat, 4, add_quat) ||
        !realloc_soa(new_col, 3, add_col) ||
        !realloc_soa(new_op, 1, add_op)) {
        g->mean_vectors = new_mean;
        g->singular_values = new_sv;
        g->quaternions = new_quat;
        g->colors = new_col;
        g->opacities = new_op;
        return false;
    }

    g->mean_vectors = new_mean;
    g->singular_values = new_sv;
    g->quaternions = new_quat;
    g->colors = new_col;
    g->opacities = new_op;
    g->num_points = static_cast<int>(total);
    return true;
}

} // namespace

extern "C" int bg_inpaint_append_gaussians(
    Gaussians3DFlat *g,
    const float *image_nchw,
    const float *depth_layer0,
    int img_size,
    float fpx,
    int orig_w,
    int orig_h,
    const char *work_dir)
{
    if (!g || !image_nchw || !depth_layer0 || img_size <= 0 ||
        orig_w <= 0 || orig_h <= 0 || fpx <= 1.0f) {
        BG_LOGW("bg_inpaint: invalid input arguments, skipping");
        return -1;
    }

    const auto t0 = std::chrono::steady_clock::now();

    std::vector<float> rgb;
    std::vector<float> depth;
    downsample_to_512(image_nchw, depth_layer0, img_size, rgb, depth);

    std::vector<uint8_t> mask;
    std::vector<uint8_t> fg_blocked;
    std::vector<uint8_t> bg_source;
    std::vector<float> pixel_bg_depth;
    int bg_source_count = 0;
    const int init_fg_radius = kActiveBgProfile.cleanBgOnly ? 24 : 22;
    int mask_count = build_disocclusion_masks(
        depth, 1.15f, init_fg_radius, mask, fg_blocked, bg_source, pixel_bg_depth, &bg_source_count);

    bool has_bg_mask = (mask_count > 0);
    if (mask_count > static_cast<int>(S2 * kMaxMaskFraction)) {
        BG_LOGW("bg_inpaint: mask_count=%d (>45%%), tightening jump threshold", mask_count);
        mask_count = build_disocclusion_masks(
            depth, 1.30f, 14, mask, fg_blocked, bg_source, pixel_bg_depth, &bg_source_count);
        if (mask_count > static_cast<int>(S2 * kMaxMaskFraction)) {
            BG_LOGW("bg_inpaint: tightened mask_count=%d still >45%%, skipping bg disocclusion", mask_count);
            has_bg_mask = false;
        } else {
            has_bg_mask = (mask_count > 0);
        }
    }

    std::vector<float> bg_rgb;
    std::vector<float> bg_depth;
    bool used_npu = false;
    if (has_bg_mask) {
        push_pull_inpaint(rgb, depth, mask, fg_blocked, bg_source, pixel_bg_depth, bg_rgb, bg_depth);

        // Optional Step 2 hook: override RGB with MI-GAN NPU output if present
        used_npu = try_load_npu_bg_rgb(work_dir, bg_rgb);
        if (!used_npu) {
            dump_debug_raws(work_dir, mask, bg_rgb);
        }
    }

    // Camera transform constants matching pipeline_core.c:564-569
    const float fx = fpx * static_cast<float>(img_size) / static_cast<float>(orig_w);
    const float fy = fpx * static_cast<float>(img_size) / static_cast<float>(orig_h);
    const float cx = static_cast<float>(orig_w - 1) * 0.5f * static_cast<float>(img_size) / static_cast<float>(orig_w);
    const float cy = static_cast<float>(orig_h - 1) * 0.5f * static_cast<float>(img_size) / static_cast<float>(orig_h);
    const float a = 2.0f * fx / static_cast<float>(img_size);
    const float b = 2.0f * cx / static_cast<float>(img_size) - 1.0f;
    const float c2 = 2.0f * fy / static_cast<float>(img_size);
    const float d = 2.0f * cy / static_cast<float>(img_size) - 1.0f;

    constexpr int kHalfS = S / 2; // 256x256 stride-2 grid
    constexpr int kBaseW = 768;
    constexpr int kLayerPlane = kBaseW * kBaseW;
    const int np = g->num_points;
    const bool check_pinholes = (
        np == 2 * kLayerPlane &&
        g->opacities != nullptr &&
        g->singular_values != nullptr &&
        g->mean_vectors != nullptr
    );

    if (kActiveBgProfile.cleanBgOnly && check_pinholes) {
        const float *z_ptr = g->mean_vectors + static_cast<size_t>(2) * np;
        int suppressed_ramp = 0;
        int suppressed_l1_behind = 0;

        // A. Suppress mid-air depth-ramp pixels on Layer 0 and Layer 1 at generation time
        for (int layer = 0; layer < 2; ++layer) {
            const int base = layer * kLayerPlane;
            for (int y = 2; y < kBaseW - 2; ++y) {
                for (int x = 2; x < kBaseW - 2; ++x) {
                    const int idx = base + y * kBaseW + x;
                    const float z = z_ptr[idx];
                    if (!std::isfinite(z) || z <= 0.05f) continue;

                    float zMin = z, zMax = z;
                    for (int dy = -1; dy <= 1; ++dy) {
                        for (int dx = -1; dx <= 1; ++dx) {
                            if (dx == 0 && dy == 0) continue;
                            const float zn1 = z_ptr[base + (y + dy) * kBaseW + (x + dx)];
                            if (std::isfinite(zn1) && zn1 > 0.05f) {
                                zMin = std::min(zMin, zn1);
                                zMax = std::max(zMax, zn1);
                            }
                            const float zn2 = z_ptr[base + (y + 2 * dy) * kBaseW + (x + 2 * dx)];
                            if (std::isfinite(zn2) && zn2 > 0.05f) {
                                zMin = std::min(zMin, zn2);
                                zMax = std::max(zMax, zn2);
                            }
                        }
                    }

                    if (zMax > zMin * 1.18f && z > zMin * 1.05f && z < zMax / 1.05f) {
                        g->opacities[idx] = 0.0f;
                        ++suppressed_ramp;
                    }
                }
            }
        }

        // B. Suppress foreground-colored Layer 1 points floating behind foreground silhouettes where bg_inpaint fills
        if (has_bg_mask) {
            for (int y = 0; y < kBaseW; ++y) {
                const int sy = std::min(S - 1, (y * S) / kBaseW);
                for (int x = 0; x < kBaseW; ++x) {
                    const int sx = std::min(S - 1, (x * S) / kBaseW);
                    if (mask[sy * S + sx] != 1) continue;
                    const int p = y * kBaseW + x;
                    const float z0 = z_ptr[p];
                    const float z1 = z_ptr[kLayerPlane + p];
                    if (std::isfinite(z0) && std::isfinite(z1) && z0 > 0.05f && z1 > z0 * 1.12f) {
                        g->opacities[kLayerPlane + p] = 0.0f;
                        ++suppressed_l1_behind;
                    }
                }
            }
        }

        BG_LOGI("bg_inpaint: cleanBgOnly suppressed ramp=%d, l1Behind=%d, bgSourcePx=%d, maskPx=%d",
                suppressed_ramp, suppressed_l1_behind, bg_source_count, mask_count);
    }

    std::vector<float> v_mx, v_my, v_mz;
    std::vector<float> v_sx, v_sy, v_sz;
    std::vector<float> v_cr, v_cg, v_cb;
    std::vector<float> v_op;

    const size_t est = has_bg_mask ? static_cast<size_t>(mask_count / 4 + 1024) : 1024;
    v_mx.reserve(est); v_my.reserve(est); v_mz.reserve(est);
    v_sx.reserve(est); v_sy.reserve(est); v_sz.reserve(est);
    v_cr.reserve(est); v_cg.reserve(est); v_cb.reserve(est);
    v_op.reserve(est);

    int bg_count = 0;
    int pinhole_count = 0;

    for (int by = 0; by < kHalfS; ++by) {
        const float ndc_y = 2.0f * (2.0f * static_cast<float>(by) + 1.0f) / static_cast<float>(S) - 1.0f;
        for (int bx = 0; bx < kHalfS; ++bx) {
            const float ndc_x = 2.0f * (2.0f * static_cast<float>(bx) + 1.0f) / static_cast<float>(S) - 1.0f;

            // Check 2x2 block in 512x512 for background disocclusion mask
            int m_cnt = 0;
            float r_sum = 0.0f, g_sum = 0.0f, b_sum = 0.0f, d_sum = 0.0f;
            if (has_bg_mask) {
                for (int dy = 0; dy < 2; ++dy) {
                    const int py = 2 * by + dy;
                    for (int dx = 0; dx < 2; ++dx) {
                        const int px = 2 * bx + dx;
                        const int idx = py * S + px;
                        if (mask[idx] == 1) {
                            r_sum += bg_rgb[0 * S2 + idx];
                            g_sum += bg_rgb[1 * S2 + idx];
                            b_sum += bg_rgb[2 * S2 + idx];
                            d_sum += bg_depth[idx];
                            ++m_cnt;
                        }
                    }
                }
            }

            if (m_cnt > 0) {
                const float inv_m = 1.0f / static_cast<float>(m_cnt);
                const float z = clampf(d_sum * inv_m, 0.05f, kActiveBgProfile.maxBgDepth);
                const float px_w = fabsf(z * (4.0f / static_cast<float>(S)) / a);
                const float px_h = fabsf(z * (4.0f / static_cast<float>(S)) / c2);

                v_mx.push_back(z * (ndc_x - b) / a);
                v_my.push_back(z * (ndc_y - d) / c2);
                v_mz.push_back(z);
                v_sx.push_back(std::max(1e-5f, kActiveBgProfile.bgScaleMul * px_w));
                v_sy.push_back(std::max(1e-5f, kActiveBgProfile.bgScaleMul * px_h));
                v_sz.push_back(std::max(1e-5f, kActiveBgProfile.bgZMul * std::min(px_w, px_h)));
                v_cr.push_back(srgb_to_linear(r_sum * inv_m));
                v_cg.push_back(srgb_to_linear(g_sum * inv_m));
                v_cb.push_back(srgb_to_linear(b_sum * inv_m));
                v_op.push_back(kActiveBgProfile.bgOpacity);
                ++bg_count;
            } else if (check_pinholes && bx >= 2 && bx < kHalfS - 2 && by >= 2 && by < kHalfS - 2) {
                const int gx0 = bx * 3;
                const int gy0 = by * 3;
                float max_op = 0.0f;
                for (int gy = gy0; gy < gy0 + 3; ++gy) {
                    const int row = gy * kBaseW;
                    for (int gx = gx0; gx < gx0 + 3; ++gx) {
                        const int base_idx = row + gx;
                        const float op0 = g->opacities[base_idx];
                        const float op1 = g->opacities[kLayerPlane + base_idx];
                        if (op0 > max_op) max_op = op0;
                        if (op1 > max_op) max_op = op1;
                    }
                }

                if (max_op < kActiveBgProfile.pinholeMaxOp) {
                    float pr_sum = 0.0f, pg_sum = 0.0f, pb_sum = 0.0f, pd_sum = 0.0f;
                    for (int dy = 0; dy < 2; ++dy) {
                        const int py = 2 * by + dy;
                        for (int dx = 0; dx < 2; ++dx) {
                            const int px = 2 * bx + dx;
                            const int idx = py * S + px;
                            pr_sum += rgb[0 * S2 + idx];
                            pg_sum += rgb[1 * S2 + idx];
                            pb_sum += rgb[2 * S2 + idx];
                            pd_sum += depth[idx];
                        }
                    }
                    const float z = clampf(
                        (pd_sum * 0.25f) * kActiveBgProfile.pinholeDepthMul,
                        0.05f,
                        kActiveBgProfile.maxBgDepth
                    );
                    const float px_w = fabsf(z * (4.0f / static_cast<float>(S)) / a);
                    const float px_h = fabsf(z * (4.0f / static_cast<float>(S)) / c2);

                    v_mx.push_back(z * (ndc_x - b) / a);
                    v_my.push_back(z * (ndc_y - d) / c2);
                    v_mz.push_back(z);
                    v_sx.push_back(std::max(1e-5f, kActiveBgProfile.pinholeScaleMul * px_w));
                    v_sy.push_back(std::max(1e-5f, kActiveBgProfile.pinholeScaleMul * px_h));
                    v_sz.push_back(std::max(1e-5f, kActiveBgProfile.pinholeZMul * std::min(px_w, px_h)));
                    v_cr.push_back(srgb_to_linear(pr_sum * 0.25f));
                    v_cg.push_back(srgb_to_linear(pg_sum * 0.25f));
                    v_cb.push_back(srgb_to_linear(pb_sum * 0.25f));
                    v_op.push_back(kActiveBgProfile.pinholeOpacity);
                    ++pinhole_count;
                }
            }
        }
    }

    const int M = static_cast<int>(v_op.size());
    if (M == 0) {
        BG_LOGI("bg_inpaint: 0 bg/pinhole Gaussians needed, skipping");
        return 0;
    }

    std::vector<float> add_mean(static_cast<size_t>(3) * M);
    std::vector<float> add_sv(static_cast<size_t>(3) * M);
    std::vector<float> add_quat(static_cast<size_t>(4) * M, 0.0f);
    std::vector<float> add_col(static_cast<size_t>(3) * M);

    const size_t m_bytes = static_cast<size_t>(M) * sizeof(float);
    memcpy(add_mean.data() + 0 * M, v_mx.data(), m_bytes);
    memcpy(add_mean.data() + 1 * M, v_my.data(), m_bytes);
    memcpy(add_mean.data() + 2 * M, v_mz.data(), m_bytes);
    memcpy(add_sv.data() + 0 * M, v_sx.data(), m_bytes);
    memcpy(add_sv.data() + 1 * M, v_sy.data(), m_bytes);
    memcpy(add_sv.data() + 2 * M, v_sz.data(), m_bytes);
    std::fill(add_quat.begin(), add_quat.begin() + M, 1.0f);
    memcpy(add_col.data() + 0 * M, v_cr.data(), m_bytes);
    memcpy(add_col.data() + 1 * M, v_cg.data(), m_bytes);
    memcpy(add_col.data() + 2 * M, v_cb.data(), m_bytes);

    const int orig_n = g->num_points;
    if (!append_soa_gaussians(g, M, add_mean, add_sv, add_quat, add_col, v_op)) {
        BG_LOGE("bg_inpaint: OOM appending %d background Gaussians", M);
        return -1;
    }

    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    BG_LOGI("bg_inpaint: appended %d Gaussians (bg=%d, pinhole=%d, %d -> %d, npu=%d) in %ld ms",
            M, bg_count, pinhole_count, orig_n, g->num_points, used_npu ? 1 : 0, ms);
    return 0;
}
