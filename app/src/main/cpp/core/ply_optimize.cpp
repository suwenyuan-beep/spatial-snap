// ply_optimize.cpp — PLY optimization using GaussSimplify
// Reads a binary PLY file, converts to GaussianCloudIR,
// calls gs::simplify, and writes the optimized result back.

#include <jni.h>
#include <android/log.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>
#include <cstdint>
#include <chrono>
#include <thread>
#include <algorithm>
#include <atomic>
#include <cmath>

#include <sys/mman.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>

#include "gs/simplify.h"
#include "gf/core/gauss_ir.h"
#include "gf/core/metadata.h"
#include "../include/sharp_pipeline.h"

#define TAG "PlyOptimize"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct PlyVertex {
    float x, y, z;
    float f_dc_0, f_dc_1, f_dc_2;
    float opacity;
    float scale_0, scale_1, scale_2;
    float rot_0, rot_1, rot_2, rot_3;
};

static constexpr size_t kPlyVertexSize = sizeof(PlyVertex);
static constexpr size_t kWriteBatchSize = 524288;  // 512KB
static constexpr size_t kWriteBatchVertices = kWriteBatchSize / kPlyVertexSize;

// Parsed PLY header + cached metadata (avoids re-reading the file on write)
struct PlyHeader {
    std::string text;               // full header text including "end_header\n"
    long data_offset = 0;           // byte offset of vertex data
    int vertex_count = 0;
    std::vector<uint8_t> metadata;  // bytes after vertex data (extrinsic, intrinsic, etc.)
};

// RAII wrapper for mmap
struct MmapFile {
    void* addr = MAP_FAILED;
    size_t size = 0;

    ~MmapFile() { close(); }
    void close() {
        if (addr != MAP_FAILED) { munmap(addr, size); addr = MAP_FAILED; }
        size = 0;
    }
    [[nodiscard]] bool valid() const { return addr != MAP_FAILED; }
};

// Open + mmap a file for reading. Returns the mapped pointer and size.
bool open_mmap(const char* path, MmapFile& out) {
    int fd = ::open(path, O_RDONLY);
    if (fd < 0) {
        LOGE("Cannot open for mmap: %s", path);
        return false;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        LOGE("fstat failed or empty file: %s", path);
        ::close(fd);
        return false;
    }
    out.size = static_cast<size_t>(st.st_size);
    out.addr = mmap(nullptr, out.size, PROT_READ, MAP_PRIVATE, fd, 0);
    ::close(fd);
    if (out.addr == MAP_FAILED) {
        LOGE("mmap failed: %s (size=%zu)", path, out.size);
        return false;
    }
    // Advise sequential read
    madvise(out.addr, out.size, MADV_SEQUENTIAL);
    return true;
}

// Parse header from mmap'd memory in one pass.
// Extracts vertex count, data offset, and caches metadata.
bool parse_header(const uint8_t* data, size_t size, PlyHeader& header) {
    std::string_view view(reinterpret_cast<const char*>(data), size);

    auto end_hdr = view.find("end_header\n");
    if (end_hdr == std::string_view::npos) {
        LOGE("Cannot find end_header in PLY data");
        return false;
    }
    header.data_offset = static_cast<long>(end_hdr) + 11;  // "end_header\n" = 11 chars
    header.text = std::string(view.substr(0, header.data_offset));

    auto elem_pos = view.find("element vertex ");
    if (elem_pos == std::string_view::npos) {
        LOGE("Cannot find element vertex in header");
        return false;
    }
    auto num_start = elem_pos + 15;  // "element vertex " = 15 chars
    auto num_end = view.find('\n', num_start);
    if (num_end == std::string_view::npos) {
        LOGE("Malformed element vertex line");
        return false;
    }
    std::string num_str(view.substr(num_start, num_end - num_start));
    header.vertex_count = std::stoi(num_str);
    if (header.vertex_count <= 0) {
        LOGE("Invalid vertex count: %d", header.vertex_count);
        return false;
    }

    // Cache metadata (bytes after vertex data)
    size_t meta_start = header.data_offset + static_cast<size_t>(header.vertex_count) * kPlyVertexSize;
    if (meta_start < size) {
        size_t meta_size = size - meta_start;
        header.metadata.assign(data + meta_start, data + size);
        LOGI("Cached %zu bytes metadata", meta_size);
    }

    return true;
}

// Multi-threaded vertex parsing: split N vertices across hw threads.
// Each thread writes directly into pre-allocated GaussianCloudIR ranges.
void parse_vertices_range(const PlyVertex* src, size_t start, size_t end,
                          gf::GaussianCloudIR& ir) {
    for (size_t i = start; i < end; ++i) {
        const auto& v = src[i];
        const size_t i3 = i * 3;
        const size_t i4 = i * 4;

        ir.positions[i3 + 0] = v.x;
        ir.positions[i3 + 1] = v.y;
        ir.positions[i3 + 2] = v.z;

        ir.colors[i3 + 0] = v.f_dc_0;
        ir.colors[i3 + 1] = v.f_dc_1;
        ir.colors[i3 + 2] = v.f_dc_2;

        ir.alphas[i] = v.opacity;

        ir.scales[i3 + 0] = v.scale_0;
        ir.scales[i3 + 1] = v.scale_1;
        ir.scales[i3 + 2] = v.scale_2;

        ir.rotations[i4 + 0] = v.rot_0;
        ir.rotations[i4 + 1] = v.rot_1;
        ir.rotations[i4 + 2] = v.rot_2;
        ir.rotations[i4 + 3] = v.rot_3;
    }
}

// Parse PLY vertex data into GaussianCloudIR using mmap + multi-threading.
bool parse_ply_to_ir(const char* ply_path, gf::GaussianCloudIR& ir, PlyHeader& header) {
    MmapFile mf;
    if (!open_mmap(ply_path, mf)) return false;

    const auto* data = static_cast<const uint8_t*>(mf.addr);
    if (!parse_header(data, mf.size, header)) return false;

    int N = header.vertex_count;
    LOGI("PLY: %d vertices, data offset %ld", N, header.data_offset);

    ir.numPoints = N;
    ir.positions.resize(static_cast<size_t>(N) * 3);
    ir.scales.resize(static_cast<size_t>(N) * 3);
    ir.rotations.resize(static_cast<size_t>(N) * 4);
    ir.alphas.resize(static_cast<size_t>(N));
    ir.colors.resize(static_cast<size_t>(N) * 3);

    const auto* vertices = reinterpret_cast<const PlyVertex*>(data + header.data_offset);

    // Multi-threaded parse
    unsigned int num_threads = std::min<unsigned int>(
        std::thread::hardware_concurrency(), 8);
    if (num_threads < 2 || N < 100000) {
        // Small files: single-threaded
        parse_vertices_range(vertices, 0, static_cast<size_t>(N), ir);
    } else {
        std::vector<std::thread> threads;
        threads.reserve(num_threads);
        size_t chunk = static_cast<size_t>(N) / num_threads;
        for (unsigned int t = 0; t < num_threads; ++t) {
            size_t start = t * chunk;
            size_t end = (t == num_threads - 1) ? static_cast<size_t>(N) : start + chunk;
            threads.emplace_back(parse_vertices_range, vertices, start, end, std::ref(ir));
        }
        for (auto& th : threads) th.join();
    }

    ir.meta.color = gf::ColorSpace::kSRGB;
    ir.meta.shDegree = 0;

    LOGI("PLY parsed: %d vertices (threads=%u)", N, num_threads);
    return true;
}

// Write GaussianCloudIR back to the PLY file using cached header + metadata.
// No re-reading of the original file is needed.
bool write_ir_to_ply(const char* ply_path, const gf::GaussianCloudIR& ir,
                     const PlyHeader& header) {
    FILE* fp_out = fopen(ply_path, "wb");
    if (!fp_out) {
        LOGE("Cannot open PLY for writing: %s", ply_path);
        return false;
    }
    setvbuf(fp_out, nullptr, _IOFBF, 512 * 1024);  // 512KB write buffer

    // Update vertex count in header
    std::string new_header = header.text;
    auto pos = new_header.find("element vertex ");
    if (pos != std::string::npos) {
        auto end_pos = new_header.find('\n', pos);
        if (end_pos != std::string::npos) {
            std::string new_line = "element vertex " + std::to_string(ir.numPoints);
            new_header.replace(pos, end_pos - pos, new_line);
        }
    }
    fprintf(fp_out, "%s", new_header.c_str());

    // Write vertex data (512KB batches)
    const int N = ir.numPoints;
    std::vector<PlyVertex> batch(kWriteBatchVertices);
    size_t written = 0;
    while (written < static_cast<size_t>(N)) {
        size_t to_write = static_cast<size_t>(N) - written;
        if (to_write > kWriteBatchVertices) to_write = kWriteBatchVertices;
        for (size_t i = 0; i < to_write; ++i) {
            const size_t idx = written + i;
            const size_t i3 = idx * 3;
            const size_t i4 = idx * 4;
            auto& v = batch[i];
            v.x = ir.positions[i3 + 0];
            v.y = ir.positions[i3 + 1];
            v.z = ir.positions[i3 + 2];
            v.f_dc_0 = ir.colors[i3 + 0];
            v.f_dc_1 = ir.colors[i3 + 1];
            v.f_dc_2 = ir.colors[i3 + 2];
            v.opacity = ir.alphas[idx];
            v.scale_0 = ir.scales[i3 + 0];
            v.scale_1 = ir.scales[i3 + 1];
            v.scale_2 = ir.scales[i3 + 2];
            v.rot_0 = ir.rotations[i4 + 0];
            v.rot_1 = ir.rotations[i4 + 1];
            v.rot_2 = ir.rotations[i4 + 2];
            v.rot_3 = ir.rotations[i4 + 3];
        }
        fwrite(batch.data(), kPlyVertexSize, to_write, fp_out);
        written += to_write;
    }

    // Write cached metadata (no re-read needed)
    if (!header.metadata.empty()) {
        fwrite(header.metadata.data(), 1, header.metadata.size(), fp_out);
    }
    fclose(fp_out);

    LOGI("PLY written: %d vertices", N);
    return true;
}

inline void copy_ir_vertex(gf::GaussianCloudIR& ir, int dst, int src) {
    if (dst == src) return;
    const size_t d3 = static_cast<size_t>(dst) * 3;
    const size_t s3 = static_cast<size_t>(src) * 3;
    const size_t d4 = static_cast<size_t>(dst) * 4;
    const size_t s4 = static_cast<size_t>(src) * 4;

    ir.positions[d3 + 0] = ir.positions[s3 + 0];
    ir.positions[d3 + 1] = ir.positions[s3 + 1];
    ir.positions[d3 + 2] = ir.positions[s3 + 2];

    ir.colors[d3 + 0] = ir.colors[s3 + 0];
    ir.colors[d3 + 1] = ir.colors[s3 + 1];
    ir.colors[d3 + 2] = ir.colors[s3 + 2];

    ir.scales[d3 + 0] = ir.scales[s3 + 0];
    ir.scales[d3 + 1] = ir.scales[s3 + 1];
    ir.scales[d3 + 2] = ir.scales[s3 + 2];

    ir.rotations[d4 + 0] = ir.rotations[s4 + 0];
    ir.rotations[d4 + 1] = ir.rotations[s4 + 1];
    ir.rotations[d4 + 2] = ir.rotations[s4 + 2];
    ir.rotations[d4 + 3] = ir.rotations[s4 + 3];

    ir.alphas[dst] = ir.alphas[src];
}

bool extract_camera_intrinsics(const PlyHeader& header, float& f_px, uint32_t& W, uint32_t& H) {
    if (header.metadata.size() < 108) {
        return false;
    }
    float intr[9]{};
    uint32_t img_size[2]{};
    std::memcpy(intr, header.metadata.data() + 64, sizeof(intr));
    std::memcpy(img_size, header.metadata.data() + 100, sizeof(img_size));
    f_px = intr[0];
    W = img_size[0];
    H = img_size[1];
    return std::isfinite(f_px) && f_px > 1.0f && W > 0 && H > 0;
}

struct CameraProjParams {
    float scaleX = 1.0f;
    float scaleY = 1.0f;
    float pixelFactor = 1.0f / 768.0f;
    bool valid = false;
};

// Crop outer frustum edges to a Vision-Pro-style rounded rectangle and feather border opacity.
// Returns depth-invariant CameraProjParams for subsequent visibility cap and Projective Log-Depth SOR.
CameraProjParams crop_frustum_edges(gf::GaussianCloudIR& ir, const PlyHeader& header,
                                      std::vector<uint8_t>& layerIds,
                                      float cropMargin = 0.06f, float cornerRadius = 0.08f,
                                      float featherWidth = 0.03f) {
    CameraProjParams fallback{};
    float f_px = 0.0f;
    uint32_t W = 0, H = 0;
    if (!extract_camera_intrinsics(header, f_px, W, H)) {
        LOGI("EdgeCrop skipped: metadata size=%zu or invalid intrinsics", header.metadata.size());
        return fallback;
    }

    const int N = ir.numPoints;
    const float scaleX = (2.0f * f_px) / static_cast<float>(W);
    const float scaleY = (2.0f * f_px) / static_cast<float>(H);
    const float pixelFactor = 2.0f / (768.0f * scaleX);
    CameraProjParams proj{scaleX, scaleY, pixelFactor, true};
    if (N <= 0) return proj;

    const float halfExt = 1.0f - cropMargin;
    const float innerHalfX = std::max(0.0f, halfExt - cornerRadius);
    const float innerHalfY = std::max(0.0f, halfExt - cornerRadius);

    struct KeptPoint {
        int idx;
        float weight;
    };
    std::vector<KeptPoint> kept;
    kept.reserve(static_cast<size_t>(N));

    for (int i = 0; i < N; ++i) {
        const size_t i3 = static_cast<size_t>(i) * 3;
        const float x = ir.positions[i3 + 0];
        const float y = ir.positions[i3 + 1];
        const float z = ir.positions[i3 + 2];
        if (!std::isfinite(z) || z <= 0.05f || !std::isfinite(x) || !std::isfinite(y)) {
            continue;
        }

        const float nx = (x / z) * scaleX;
        const float ny = (y / z) * scaleY;
        const float qx = std::fabs(nx) - innerHalfX;
        const float qy = std::fabs(ny) - innerHalfY;
        const float sdf = std::hypot(std::max(qx, 0.0f), std::max(qy, 0.0f))
                        + std::min(std::max(qx, qy), 0.0f) - cornerRadius;
        if (sdf > 0.0f) {
            continue;
        }

        float w = 1.0f;
        if (featherWidth > 0.0f && sdf > -featherWidth) {
            const float t = std::clamp(-sdf / featherWidth, 0.0f, 1.0f);
            w = t * t * (3.0f - 2.0f * t);
        }
        kept.push_back({i, w});
    }

    const int keptCount = static_cast<int>(kept.size());
    if (keptCount < N / 2) {
        LOGE("EdgeCrop safety guard triggered: kept %d / %d (<50%%), skipping crop", keptCount, N);
        return proj;
    }

    for (int dst = 0; dst < keptCount; ++dst) {
        const int src = kept[dst].idx;
        const float w = kept[dst].weight;
        copy_ir_vertex(ir, dst, src);
        layerIds[dst] = layerIds[src];

        if (w < 0.999f) {
            float alpha = ir.alphas[dst];
            const float op = 1.0f / (1.0f + std::exp(-alpha));
            const float opNew = std::clamp(op * w, 1e-4f, 1.0f - 1e-4f);
            ir.alphas[dst] = std::log(opNew / (1.0f - opNew));
        }
    }

    ir.positions.resize(static_cast<size_t>(keptCount) * 3);
    ir.colors.resize(static_cast<size_t>(keptCount) * 3);
    ir.scales.resize(static_cast<size_t>(keptCount) * 3);
    ir.rotations.resize(static_cast<size_t>(keptCount) * 4);
    ir.alphas.resize(static_cast<size_t>(keptCount));
    layerIds.resize(static_cast<size_t>(keptCount));
    ir.numPoints = keptCount;

    const double trimmedPct = (1.0 - static_cast<double>(keptCount) / static_cast<double>(N)) * 100.0;
    LOGI("EdgeCrop: %d -> %d points (trimmed %.1f%%, margin=%.2f, f_px=%.1f, %ux%u)",
         N, keptCount, trimmedPct, cropMargin, f_px, W, H);
    return proj;
}

// Keep top-scoring points up to maxPoints using depth-invariant layer-aware screen-space visibility.
// Preserves 100% of sharp foreground Layer 0, far backgrounds at any Z, and bg_inpaint fill.
void prune_to_sharp_limit(gf::GaussianCloudIR& ir, const std::vector<uint8_t>& layerIds,
                          float pixelFactor, float minOpacity, int maxPoints) {
    const int N = ir.numPoints;
    if (N <= 0 || maxPoints <= 0) return;

    const float clampedMin = std::clamp(minOpacity, 0.0f, 0.99f);
    const float minLogit = (clampedMin > 1e-6f)
        ? std::log(clampedMin / (1.0f - clampedMin))
        : -1e9f;

    std::vector<int> candidates;
    candidates.reserve(static_cast<size_t>(N));
    for (int i = 0; i < N; ++i) {
        const size_t i3 = static_cast<size_t>(i) * 3;
        const float x = ir.positions[i3 + 0];
        const float y = ir.positions[i3 + 1];
        const float z = ir.positions[i3 + 2];
        const float a = ir.alphas[i];
        if (!std::isfinite(x) || !std::isfinite(y) || !std::isfinite(z) || !std::isfinite(a)) {
            continue;
        }
        if (a >= minLogit) {
            candidates.push_back(i);
        }
    }

    if (candidates.empty()) {
        LOGE("prune_to_sharp_limit: 0 candidates survived minOpacity=%.4f, skipping", clampedMin);
        return;
    }

    std::vector<uint8_t> keepMask(static_cast<size_t>(N), 0);
    if (static_cast<int>(candidates.size()) <= maxPoints) {
        for (int idx : candidates) {
            keepMask[static_cast<size_t>(idx)] = 1;
        }
    } else {
        std::vector<float> scores(candidates.size());
        for (size_t c = 0; c < candidates.size(); ++c) {
            const int idx = candidates[c];
            const size_t i3 = static_cast<size_t>(idx) * 3;
            const float op = 1.0f / (1.0f + std::exp(-ir.alphas[static_cast<size_t>(idx)]));
            const float z = std::max(std::fabs(ir.positions[i3 + 2]), 0.05f);
            const float s0 = std::exp(std::clamp(ir.scales[i3 + 0], -15.0f, 10.0f));
            const float s1 = std::exp(std::clamp(ir.scales[i3 + 1], -15.0f, 10.0f));
            const float s2 = std::exp(std::clamp(ir.scales[i3 + 2], -15.0f, 10.0f));

            const float sMin = std::min({s0, s1, s2});
            const float sMaj = std::max({s0, s1, s2});
            const float sMid = (s0 + s1 + s2) - sMin - sMaj;

            const float pxMetric = std::max(z * pixelFactor, 1e-5f);
            const float normArea = std::clamp((sMaj * sMid) / (pxMetric * pxMetric), 1e-4f, 1.5f);
            const uint8_t layer = (idx < static_cast<int>(layerIds.size())) ? layerIds[static_cast<size_t>(idx)] : 0;
            const float vis = op * std::sqrt(normArea);
            scores[c] = (layer == 2)
                ? (20.0f + vis)
                : ((layer == 0 && op >= 0.05f) ? (10.0f + vis) : vis);
        }

        std::vector<float> sortedScores = scores;
        std::nth_element(
            sortedScores.begin(),
            sortedScores.begin() + (maxPoints - 1),
            sortedScores.end(),
            [](float a, float b) { return a > b; }
        );
        const float cutoffScore = sortedScores[static_cast<size_t>(maxPoints - 1)];

        int keptTotal = 0;
        for (size_t c = 0; c < candidates.size(); ++c) {
            if (scores[c] > cutoffScore && keptTotal < maxPoints) {
                keepMask[static_cast<size_t>(candidates[c])] = 1;
                ++keptTotal;
            }
        }
        for (size_t c = 0; c < candidates.size(); ++c) {
            if (keptTotal >= maxPoints) break;
            const int idx = candidates[c];
            if (keepMask[static_cast<size_t>(idx)] == 0 && scores[c] == cutoffScore) {
                keepMask[static_cast<size_t>(idx)] = 1;
                ++keptTotal;
            }
        }
    }

    int droppedL0 = 0, droppedL1 = 0, droppedBg = 0;
    float droppedMaxOp = 0.0f;
    double droppedOpSum = 0.0;
    int droppedCount = 0;
    for (int i = 0; i < N; ++i) {
        if (keepMask[static_cast<size_t>(i)] == 0) {
            const uint8_t layer = (i < static_cast<int>(layerIds.size())) ? layerIds[static_cast<size_t>(i)] : 0;
            if (layer == 2) ++droppedBg;
            else if (layer == 0) ++droppedL0;
            else ++droppedL1;

            const float a = ir.alphas[i];
            if (std::isfinite(a)) {
                const float op = 1.0f / (1.0f + std::exp(-a));
                if (op > droppedMaxOp) droppedMaxOp = op;
                droppedOpSum += op;
                ++droppedCount;
            }
        }
    }

    int dst = 0;
    for (int src = 0; src < N; ++src) {
        if (keepMask[static_cast<size_t>(src)] == 0) continue;
        copy_ir_vertex(ir, dst, src);
        ++dst;
    }

    ir.positions.resize(static_cast<size_t>(dst) * 3);
    ir.colors.resize(static_cast<size_t>(dst) * 3);
    ir.scales.resize(static_cast<size_t>(dst) * 3);
    ir.rotations.resize(static_cast<size_t>(dst) * 4);
    ir.alphas.resize(static_cast<size_t>(dst));
    ir.numPoints = dst;

    const float droppedAvgOp = droppedCount > 0 ? static_cast<float>(droppedOpSum / droppedCount) : 0.0f;
    LOGI("ZeroMergeSharpCap: %d -> %d points (droppedL0=%d, droppedL1=%d, droppedBg=%d, avgDropOp=%.4f, maxDropOp=%.4f)",
         N, dst, droppedL0, droppedL1, droppedBg, droppedAvgOp, droppedMaxOp);
}

// Scheme B+ Pass 1: opacity prune + depth-invariant Projective Log-Depth SOR in (u, v, 28*ln(z)) space.
// Smooth unoccluded surfaces (near, far, reflections) and bg_inpaint (Layer 2) are strictly protected (0% deletion).
void filter_projective_log_depth_sor(gf::GaussianCloudIR& ir,
                                     std::vector<uint8_t>& layerIds,
                                     const CameraProjParams& proj,
                                     float minOpacity,
                                     int sorNeighbors,
                                     float sorStdRatio) {
    const auto t0 = std::chrono::steady_clock::now();
    const int nInput = ir.numPoints;
    if (nInput <= 0) return;

    // Pass A: Opacity & validity prune (never drop Layer 2 bg_inpaint)
    const float clampedMin = std::clamp(minOpacity, 0.0f, 0.99f);
    const float minLogit = (clampedMin > 1e-6f)
        ? std::log(clampedMin / (1.0f - clampedMin))
        : -1e9f;

    int dstA = 0;
    for (int src = 0; src < nInput; ++src) {
        const size_t s3 = static_cast<size_t>(src) * 3;
        const float x = ir.positions[s3 + 0];
        const float y = ir.positions[s3 + 1];
        const float z = ir.positions[s3 + 2];
        const float a = ir.alphas[src];
        if (!std::isfinite(x) || !std::isfinite(y) || !std::isfinite(z) || !std::isfinite(a) || z <= 0.05f) {
            continue;
        }
        const uint8_t layer = (src < static_cast<int>(layerIds.size())) ? layerIds[src] : 0;
        if (layer != 2 && a < minLogit) {
            continue;
        }
        copy_ir_vertex(ir, dstA, src);
        layerIds[dstA] = layer;
        ++dstA;
    }

    ir.positions.resize(static_cast<size_t>(dstA) * 3);
    ir.colors.resize(static_cast<size_t>(dstA) * 3);
    ir.scales.resize(static_cast<size_t>(dstA) * 3);
    ir.rotations.resize(static_cast<size_t>(dstA) * 4);
    ir.alphas.resize(static_cast<size_t>(dstA));
    layerIds.resize(static_cast<size_t>(dstA));
    ir.numPoints = dstA;

    const int opPruned = nInput - dstA;
    if (!proj.valid || sorNeighbors <= 0 || sorStdRatio <= 0.0f || dstA < 1000) {
        LOGI("ProjectiveLogDepthSOR skipped PassB (opPruned=%d, remaining=%d, valid=%d)",
             opPruned, dstA, proj.valid ? 1 : 0);
        return;
    }

    // Pass B: Projective Log-Depth SOR in (u, v, alpha * ln(z))
    constexpr int G = 384; // 2x2 px cells covering [0, 768)
    constexpr int G2 = G * G;
    constexpr float kLogDepthAlpha = 28.0f;
    constexpr float kCliffRatioMin = 1.25f;
    constexpr float kMinMeanDistFloor = 3.2f;
    const int K = std::clamp(sorNeighbors, 4, 20);

    const int N = dstA;
    std::vector<float> u(static_cast<size_t>(N), 0.0f);
    std::vector<float> v(static_cast<size_t>(N), 0.0f);
    std::vector<float> w(static_cast<size_t>(N), 0.0f);
    std::vector<int> cu(static_cast<size_t>(N), 0);
    std::vector<int> cv(static_cast<size_t>(N), 0);

    std::vector<int> cellCnt(G2, 0);
    std::vector<float> l0Min(G2, 1e9f);
    std::vector<float> l0Max(G2, 0.0f);
    int l01Count = 0;
    int keptL2 = 0;

    for (int i = 0; i < N; ++i) {
        const uint8_t layer = layerIds[static_cast<size_t>(i)];
        if (layer >= 2) {
            ++keptL2;
            continue;
        }
        const size_t i3 = static_cast<size_t>(i) * 3;
        const float x = ir.positions[i3 + 0];
        const float y = ir.positions[i3 + 1];
        const float z = std::max(ir.positions[i3 + 2], 0.05f);
        const float ui = ((x / z) * proj.scaleX * 0.5f + 0.5f) * 768.0f;
        const float vi = ((y / z) * proj.scaleY * 0.5f + 0.5f) * 768.0f;
        u[i] = ui;
        v[i] = vi;
        w[i] = kLogDepthAlpha * std::log(z);

        const int cx = std::clamp(static_cast<int>(std::floor(ui * 0.5f)), 0, G - 1);
        const int cy = std::clamp(static_cast<int>(std::floor(vi * 0.5f)), 0, G - 1);
        cu[i] = cx;
        cv[i] = cy;
        const int cid = cy * G + cx;
        ++cellCnt[cid];
        ++l01Count;

        if (layer == 0) {
            if (z < l0Min[cid]) l0Min[cid] = z;
            if (z > l0Max[cid]) l0Max[cid] = z;
        }
    }

    if (l01Count < K + 1) {
        return;
    }

    std::vector<int> cellStart(G2 + 1, 0);
    for (int c = 0; c < G2; ++c) {
        cellStart[c + 1] = cellStart[c] + cellCnt[c];
    }
    std::vector<int> cellPts(static_cast<size_t>(l01Count));
    std::vector<int> cursor = cellStart;
    for (int i = 0; i < N; ++i) {
        if (layerIds[static_cast<size_t>(i)] < 2) {
            const int cid = cv[i] * G + cu[i];
            cellPts[static_cast<size_t>(cursor[cid]++)] = i;
        }
    }

    std::vector<float> meanDist(static_cast<size_t>(N), 0.0f);
    std::vector<uint8_t> inCliffOrBehind(static_cast<size_t>(N), 0);

    const unsigned int hw = std::thread::hardware_concurrency();
    const unsigned int numThreads = std::max(1u, std::min<unsigned int>(hw > 0 ? hw : 4u, 8u));
    auto worker = [&](int start, int end) {
        float best[20];
        for (int i = start; i < end; ++i) {
            const uint8_t layer = layerIds[static_cast<size_t>(i)];
            if (layer >= 2) continue;

            const int cx = cu[i];
            const int cy = cv[i];
            float nbMin = 1e9f;
            float nbMax = 0.0f;
            for (int dy = -1; dy <= 1; ++dy) {
                const int ny = cy + dy;
                if (ny < 0 || ny >= G) continue;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int nx = cx + dx;
                    if (nx < 0 || nx >= G) continue;
                    const int cid = ny * G + nx;
                    if (l0Min[cid] < nbMin) nbMin = l0Min[cid];
                    if (l0Max[cid] > nbMax) nbMax = l0Max[cid];
                }
            }
            const float l0Ratio = (nbMin < 1e8f && nbMax > 0.0f)
                ? (nbMax / std::max(nbMin, 1e-4f))
                : 1.0f;
            const int cid0 = cy * G + cx;
            const float l0Here = l0Min[cid0];
            const float zi = ir.positions[static_cast<size_t>(i) * 3 + 2];
            if (l0Ratio >= kCliffRatioMin || (layer == 1 && l0Here < 1e8f && zi > l0Here * 1.15f)) {
                inCliffOrBehind[i] = 1;
            }

            const float ui = u[i];
            const float vi = v[i];
            const float wi = w[i];
            for (int k = 0; k < K; ++k) best[k] = 1e9f;
            int found = 0;
            float worstD2 = 1e9f;
            int worstIdx = 0;

            for (int r = 0; r <= 4; ++r) {
                if (found == K && r > 1) {
                    const float minRingDist = 2.0f * static_cast<float>(r - 1);
                    if (minRingDist * minRingDist > worstD2) break;
                }
                for (int dy = -r; dy <= r; ++dy) {
                    const int ny = cy + dy;
                    if (ny < 0 || ny >= G) continue;
                    for (int dx = -r; dx <= r; ++dx) {
                        if (r > 0 && std::abs(dx) != r && std::abs(dy) != r) continue;
                        const int nx = cx + dx;
                        if (nx < 0 || nx >= G) continue;
                        const int cid = ny * G + nx;
                        const int s = cellStart[cid];
                        const int e = cellStart[cid + 1];
                        for (int p = s; p < e; ++p) {
                            const int j = cellPts[static_cast<size_t>(p)];
                            if (j == i) continue;
                            const float du = u[j] - ui;
                            const float dv = v[j] - vi;
                            const float dw = w[j] - wi;
                            const float d2 = du * du + dv * dv + dw * dw;
                            if (found < K) {
                                best[found++] = d2;
                                if (found == K) {
                                    worstD2 = best[0];
                                    worstIdx = 0;
                                    for (int k = 1; k < K; ++k) {
                                        if (best[k] > worstD2) {
                                            worstD2 = best[k];
                                            worstIdx = k;
                                        }
                                    }
                                }
                            } else if (d2 < worstD2) {
                                best[worstIdx] = d2;
                                worstD2 = best[0];
                                worstIdx = 0;
                                for (int k = 1; k < K; ++k) {
                                    if (best[k] > worstD2) {
                                        worstD2 = best[k];
                                        worstIdx = k;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            float sum = 0.0f;
            for (int k = 0; k < found; ++k) {
                sum += std::sqrt(best[k]);
            }
            meanDist[i] = (found > 0) ? (sum / static_cast<float>(found)) : 99.0f;
        }
    };

    if (numThreads <= 1) {
        worker(0, N);
    } else {
        std::vector<std::thread> threads;
        threads.reserve(numThreads);
        const int chunk = N / static_cast<int>(numThreads);
        for (unsigned int t = 0; t < numThreads; ++t) {
            const int s = static_cast<int>(t) * chunk;
            const int e = (t == numThreads - 1) ? N : (s + chunk);
            threads.emplace_back(worker, s, e);
        }
        for (auto& th : threads) th.join();
    }

    double sum1 = 0.0;
    double sum2 = 0.0;
    for (int i = 0; i < N; ++i) {
        if (layerIds[static_cast<size_t>(i)] < 2) {
            const double md = static_cast<double>(meanDist[i]);
            sum1 += md;
            sum2 += md * md;
        }
    }
    const double mu = sum1 / static_cast<double>(l01Count);
    const double var = std::max(0.0, sum2 / static_cast<double>(l01Count) - mu * mu);
    const double sd = std::sqrt(var);
    const float th = std::max(kMinMeanDistFloor, static_cast<float>(mu + static_cast<double>(sorStdRatio) * sd));

    int sorDroppedL0 = 0;
    int sorDroppedL1 = 0;
    int dstB = 0;
    for (int src = 0; src < N; ++src) {
        const uint8_t layer = layerIds[static_cast<size_t>(src)];
        if (layer < 2 && inCliffOrBehind[src] && meanDist[src] > th) {
            if (layer == 0) ++sorDroppedL0;
            else ++sorDroppedL1;
            continue;
        }
        copy_ir_vertex(ir, dstB, src);
        layerIds[dstB] = layer;
        ++dstB;
    }

    ir.positions.resize(static_cast<size_t>(dstB) * 3);
    ir.colors.resize(static_cast<size_t>(dstB) * 3);
    ir.scales.resize(static_cast<size_t>(dstB) * 3);
    ir.rotations.resize(static_cast<size_t>(dstB) * 4);
    ir.alphas.resize(static_cast<size_t>(dstB));
    layerIds.resize(static_cast<size_t>(dstB));
    ir.numPoints = dstB;

    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    LOGI("ProjectiveLogDepthSOR: %d -> %d -> %d (opPruned=%d, sorDroppedL0=%d, sorDroppedL1=%d, keptL2=%d, mu=%.3f, sd=%.3f, th=%.2f) in %ld ms",
         nInput, dstA, dstB, opPruned, sorDroppedL0, sorDroppedL1, keptL2, mu, sd, th, ms);
}

} // namespace

// JNI: optimize a PLY file.
// Supports all saved schemes cleanly:
// - Scheme A2 (jMergeK == -2): DepthBridgeFilter + EdgeCrop + zero-merge zero-SOR tiered visibility cap.
// - Scheme A  (jMergeK <= 0 && jSorNeighbors <= 0): EdgeCrop + zero-merge zero-SOR tiered visibility cap.
// - Scheme B+ (default baseline): EdgeCrop + Projective Log-Depth SOR (zero unoccluded holes) + light kNN merge to 995,000.
extern "C" jboolean
Java_com_sharp_qnn_pipeline_QnnJni_nativeOptimizePly(
    JNIEnv* env, jobject /*thiz*/,
    jstring jPlyPath,
    jint jMergeK,
    jdouble jMergeRatio,
    jdouble jMergeCap,
    jdouble jPruneThreshold,
    jint jSorNeighbors,
    jdouble jSorStdRatio) {

    const char* ply_path = env->GetStringUTFChars(jPlyPath, nullptr);
    if (!ply_path) return JNI_FALSE;

    const bool useSchemeA2 = (jMergeK == -2);
    const bool useSchemeA = (jMergeK <= 0 && jSorNeighbors <= 0);
    const char* schemeName = useSchemeA2
        ? "SchemeA2_CleanBgInpaintZeroMerge"
        : (useSchemeA ? "SchemeA_ZeroMergeSharp" : "SchemeBPlus_EdgeCropLogDepthSOR");
    LOGI("Optimizing PLY (%s): %s (k=%d, ratio=%.2f, cap=%.2f, prune=%.4f, sor_nb=%d, sor_std=%.2f)",
         schemeName,
         ply_path, jMergeK, jMergeRatio, jMergeCap, jPruneThreshold, jSorNeighbors, jSorStdRatio);

    PlyHeader header;
    gf::GaussianCloudIR ir;
    if (!parse_ply_to_ir(ply_path, ir, header)) {
        LOGE("Failed to parse PLY: %s", ply_path);
        env->ReleaseStringUTFChars(jPlyPath, ply_path);
        return JNI_FALSE;
    }

    const int raw_count = ir.numPoints;
    constexpr int kLayerSize = 768 * 768;
    std::vector<uint8_t> layerIds(static_cast<size_t>(raw_count), 0);
    if (raw_count >= 2 * kLayerSize) {
        std::fill(layerIds.begin(), layerIds.begin() + kLayerSize, uint8_t{0});
        std::fill(layerIds.begin() + kLayerSize, layerIds.begin() + 2 * kLayerSize, uint8_t{1});
        if (raw_count > 2 * kLayerSize) {
            std::fill(layerIds.begin() + 2 * kLayerSize, layerIds.end(), uint8_t{2});
        }
    }

    const CameraProjParams proj = crop_frustum_edges(ir, header, layerIds);

    constexpr int kPicoHardLimit = 1000000;
    constexpr int kMergeTarget = 995000;

    if (useSchemeA) {
        cbProgress(SHARP_STAGE_PLY_OPTIMIZE, 0, 0, 0, "stage_ply_prune");
        prune_to_sharp_limit(ir, layerIds, proj.pixelFactor, static_cast<float>(jPruneThreshold), kMergeTarget);

        LOGI("Optimized (%s): %d -> %d points (%.1f%% reduction)",
             schemeName, raw_count, ir.numPoints,
             (1.0 - static_cast<double>(ir.numPoints) / static_cast<double>(raw_count)) * 100.0);

        if (!write_ir_to_ply(ply_path, ir, header)) {
            LOGE("Failed to write optimized PLY: %s", ply_path);
            env->ReleaseStringUTFChars(jPlyPath, ply_path);
            return JNI_FALSE;
        }
    } else {
        int original_count = ir.numPoints;
        LOGI("Input after EdgeCrop: %d points", original_count);

        cbProgress(SHARP_STAGE_PLY_OPTIMIZE, 0, 0, 0, "stage_ply_prune");
        cbProgress(SHARP_STAGE_PLY_OPTIMIZE, 1, 0, 0, "stage_ply_sor");
        filter_projective_log_depth_sor(
            ir,
            layerIds,
            proj,
            static_cast<float>(jPruneThreshold),
            static_cast<int>(jSorNeighbors),
            static_cast<float>(jSorStdRatio)
        );

        if (ir.numPoints >= kPicoHardLimit) {
            LOGI("Post-denoise count %d >= %d, running light merge to %d...",
                 ir.numPoints, kPicoHardLimit, kMergeTarget);
            cbProgress(SHARP_STAGE_PLY_OPTIMIZE, 2, 0, 0, "stage_ply_knn");

            gs::ProgressCallback progress = [&](float p, const std::string& stage) -> bool {
                LOGI("Simplify: %.1f%% - %s", p * 100.0f, stage.c_str());
                return true;
            };

            gs::SimplifyOptions mergeOpts;
            mergeOpts.knn_k = static_cast<int>(jMergeK);
            mergeOpts.ratio = static_cast<double>(kMergeTarget) / static_cast<double>(ir.numPoints);
            mergeOpts.merge_cap = static_cast<double>(jMergeCap);
            mergeOpts.opacity_prune_threshold = 0.0f;
            mergeOpts.sor_nb_neighbors = 0;
            mergeOpts.sor_std_ratio = 0.0f;
            mergeOpts.target_sh_degree = -1;

            auto mergeResult = gs::simplify(ir, mergeOpts, progress);
            if (!mergeResult) {
                LOGE("Merge pass failed: %s", mergeResult.error().message.c_str());
                env->ReleaseStringUTFChars(jPlyPath, ply_path);
                return JNI_FALSE;
            }
            gf::GaussianCloudIR optimized = std::move(mergeResult.value());
            LOGI("Optimized (%s): %d -> %d points (%.1f%% reduction)",
                 schemeName, original_count, optimized.numPoints,
                 (1.0 - static_cast<double>(optimized.numPoints) / static_cast<double>(original_count)) * 100.0);

            if (!write_ir_to_ply(ply_path, optimized, header)) {
                LOGE("Failed to write optimized PLY: %s", ply_path);
                env->ReleaseStringUTFChars(jPlyPath, ply_path);
                return JNI_FALSE;
            }
        } else {
            LOGI("Post-denoise count %d < %d, skipping kNN merge (zero merge loss!)",
                 ir.numPoints, kPicoHardLimit);
            LOGI("Optimized (%s): %d -> %d points (%.1f%% reduction)",
                 schemeName, original_count, ir.numPoints,
                 (1.0 - static_cast<double>(ir.numPoints) / static_cast<double>(original_count)) * 100.0);

            if (!write_ir_to_ply(ply_path, ir, header)) {
                LOGE("Failed to write optimized PLY: %s", ply_path);
                env->ReleaseStringUTFChars(jPlyPath, ply_path);
                return JNI_FALSE;
            }
        }
    }

    LOGI("PLY optimization complete: %s", ply_path);
    env->ReleaseStringUTFChars(jPlyPath, ply_path);
    return JNI_TRUE;
}
