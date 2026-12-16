// ply_hd_enhance.cpp — Route 1 non-destructive HD photo re-projection & adaptive 2x2 subdivision.
// Reads an existing binary PLY (with SHARP camera intrinsics/metadata) + EXIF-oriented HD RGB image,
// re-colors front-visible Gaussians from the HD image, and subdivides highest-detail foreground points
// 2x2 while keeping point count strictly <= 995,000 for PICO rendering.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <queue>
#include <string>
#include <string_view>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <vector>

#define TAG "PlyHdEnhance"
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

static_assert(sizeof(PlyVertex) == 56, "PlyVertex must be 56 bytes");

constexpr float kInvShC0 = 3.54490770181f;  // 1 / sqrt(1 / (4 * pi))
constexpr int kMaxOutputPoints = 995000;
constexpr int kTargetSubdivSplits = 45000;

struct MmapGuard {
    void* addr = MAP_FAILED;
    size_t size = 0;

    ~MmapGuard() {
        if (addr != MAP_FAILED) {
            munmap(addr, size);
        }
    }
};

struct ParsedPlyHeader {
    std::string text;
    size_t dataOffset = 0;
    int vertexCount = 0;
    std::vector<uint8_t> metadata;
};

bool openMmap(const char* path, MmapGuard& out) {
    int fd = ::open(path, O_RDONLY);
    if (fd < 0) {
        LOGE("Cannot open PLY for reading: %s", path);
        return false;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        ::close(fd);
        LOGE("Empty or invalid PLY: %s", path);
        return false;
    }
    out.size = static_cast<size_t>(st.st_size);
    out.addr = mmap(nullptr, out.size, PROT_READ, MAP_PRIVATE, fd, 0);
    ::close(fd);
    if (out.addr == MAP_FAILED) {
        LOGE("mmap failed: %s", path);
        return false;
    }
    madvise(out.addr, out.size, MADV_SEQUENTIAL);
    return true;
}

bool parsePlyHeader(const uint8_t* data, size_t fileSize, ParsedPlyHeader& hdr) {
    const size_t scanLen = std::min<size_t>(fileSize, 8192);
    std::string_view view(reinterpret_cast<const char*>(data), scanLen);
    auto endHdr = view.find("end_header\n");
    if (endHdr == std::string_view::npos) {
        LOGE("Missing end_header in PLY");
        return false;
    }
    hdr.dataOffset = endHdr + 11;
    hdr.text.assign(reinterpret_cast<const char*>(data), hdr.dataOffset);

    auto elemPos = view.find("element vertex ");
    if (elemPos == std::string_view::npos) {
        LOGE("Missing element vertex in PLY");
        return false;
    }
    auto numStart = elemPos + 15;
    auto numEnd = view.find('\n', numStart);
    if (numEnd == std::string_view::npos) return false;
    hdr.vertexCount = std::stoi(std::string(view.substr(numStart, numEnd - numStart)));
    if (hdr.vertexCount <= 0) {
        LOGE("Invalid vertex count: %d", hdr.vertexCount);
        return false;
    }

    const size_t vertBytes = static_cast<size_t>(hdr.vertexCount) * sizeof(PlyVertex);
    if (hdr.dataOffset + vertBytes > fileSize) {
        LOGE("PLY truncated: offset=%zu vertBytes=%zu fileSize=%zu",
             hdr.dataOffset, vertBytes, fileSize);
        return false;
    }
    const size_t metaBytes = fileSize - (hdr.dataOffset + vertBytes);
    hdr.metadata.assign(data + hdr.dataOffset + vertBytes, data + fileSize);
    if (metaBytes < 108) {
        LOGE("Metadata too small (%zu bytes)", metaBytes);
        return false;
    }
    return true;
}

bool extractIntrinsics(const ParsedPlyHeader& hdr, float& fPx, uint32_t& origW, uint32_t& origH) {
    if (hdr.metadata.size() < 108) return false;
    float intr[9]{};
    uint32_t imgSize[2]{};
    std::memcpy(intr, hdr.metadata.data() + 64, sizeof(intr));
    std::memcpy(imgSize, hdr.metadata.data() + 100, sizeof(imgSize));
    fPx = intr[0];
    origW = imgSize[0];
    origH = imgSize[1];
    return std::isfinite(fPx) && fPx > 1.0f && origW > 0 && origH > 0;
}

inline float sigmoidFast(float a) {
    return 1.0f / (1.0f + std::exp(-a));
}

inline void sampleBilinearRgb(const std::vector<float>& img, int w, int h,
                              float uNorm, float vNorm,
                              float& outR, float& outG, float& outB) {
    const float fx = std::clamp(uNorm, 0.0f, 1.0f) * static_cast<float>(w - 1);
    const float fy = std::clamp(vNorm, 0.0f, 1.0f) * static_cast<float>(h - 1);
    const int x0 = static_cast<int>(fx);
    const int y0 = static_cast<int>(fy);
    const int x1 = std::min(x0 + 1, w - 1);
    const int y1 = std::min(y0 + 1, h - 1);
    const float tx = fx - static_cast<float>(x0);
    const float ty = fy - static_cast<float>(y0);

    const size_t i00 = (static_cast<size_t>(y0) * w + x0) * 3;
    const size_t i10 = (static_cast<size_t>(y0) * w + x1) * 3;
    const size_t i01 = (static_cast<size_t>(y1) * w + x0) * 3;
    const size_t i11 = (static_cast<size_t>(y1) * w + x1) * 3;

    const float w00 = (1.0f - tx) * (1.0f - ty);
    const float w10 = tx * (1.0f - ty);
    const float w01 = (1.0f - tx) * ty;
    const float w11 = tx * ty;

    outR = w00 * img[i00 + 0] + w10 * img[i10 + 0] + w01 * img[i01 + 0] + w11 * img[i11 + 0];
    outG = w00 * img[i00 + 1] + w10 * img[i10 + 1] + w01 * img[i01 + 1] + w11 * img[i11 + 1];
    outB = w00 * img[i00 + 2] + w10 * img[i10 + 2] + w01 * img[i01 + 2] + w11 * img[i11 + 2];
}

void buildSharpAndGradientMaps(const uint8_t* rgb, int w, int h,
                               std::vector<float>& sharpRgb,
                               std::vector<float>& gradMap) {
    const size_t npix = static_cast<size_t>(w) * h;
    std::vector<float> luma(npix);
    sharpRgb.resize(npix * 3);
    gradMap.assign(npix, 0.0f);

    for (size_t i = 0; i < npix; ++i) {
        const float r = rgb[i * 3 + 0] * (1.0f / 255.0f);
        const float g = rgb[i * 3 + 1] * (1.0f / 255.0f);
        const float b = rgb[i * 3 + 2] * (1.0f / 255.0f);
        sharpRgb[i * 3 + 0] = r;
        sharpRgb[i * 3 + 1] = g;
        sharpRgb[i * 3 + 2] = b;
        luma[i] = 0.299f * r + 0.587f * g + 0.114f * b;
    }

    // Subtle 3x3 unsharp mask (0.35) + Sobel gradient magnitude on interior pixels.
    std::vector<float> tempSharp = sharpRgb;
    constexpr float kUnsharpAmount = 0.35f;
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            const size_t cIdx = static_cast<size_t>(y) * w + x;
            for (int c = 0; c < 3; ++c) {
                float sum = 0.0f;
                for (int dy = -1; dy <= 1; ++dy) {
                    const size_t row = static_cast<size_t>(y + dy) * w;
                    for (int dx = -1; dx <= 1; ++dx) {
                        sum += tempSharp[(row + (x + dx)) * 3 + c];
                    }
                }
                const float blur = sum * (1.0f / 9.0f);
                const float orig = tempSharp[cIdx * 3 + c];
                sharpRgb[cIdx * 3 + c] = std::clamp(orig + kUnsharpAmount * (orig - blur), 0.0f, 1.0f);
            }

            const float l00 = luma[static_cast<size_t>(y - 1) * w + (x - 1)];
            const float l01 = luma[static_cast<size_t>(y - 1) * w + x];
            const float l02 = luma[static_cast<size_t>(y - 1) * w + (x + 1)];
            const float l10 = luma[static_cast<size_t>(y) * w + (x - 1)];
            const float l12 = luma[static_cast<size_t>(y) * w + (x + 1)];
            const float l20 = luma[static_cast<size_t>(y + 1) * w + (x - 1)];
            const float l21 = luma[static_cast<size_t>(y + 1) * w + x];
            const float l22 = luma[static_cast<size_t>(y + 1) * w + (x + 1)];

            const float gx = (-l00 + l02) + 2.0f * (-l10 + l12) + (-l20 + l22);
            const float gy = (-l00 - 2.0f * l01 - l02) + (l20 + 2.0f * l21 + l22);
            gradMap[cIdx] = std::clamp(std::hypot(gx, gy) * 1.6f, 0.0f, 1.0f);
        }
    }
}

bool writePlyAtomic(const char* outPath, const ParsedPlyHeader& hdr,
                    const std::vector<PlyVertex>& vertices) {
    std::string tmpPath = std::string(outPath) + ".tmp";
    FILE* fp = std::fopen(tmpPath.c_str(), "wb");
    if (!fp) {
        LOGE("Cannot open temp PLY for writing: %s", tmpPath.c_str());
        return false;
    }
    setvbuf(fp, nullptr, _IOFBF, 512 * 1024);

    std::string newHeader = hdr.text;
    auto pos = newHeader.find("element vertex ");
    if (pos != std::string::npos) {
        auto endPos = newHeader.find('\n', pos);
        if (endPos != std::string::npos) {
            newHeader.replace(pos, endPos - pos,
                              "element vertex " + std::to_string(vertices.size()));
        }
    }
    std::fwrite(newHeader.data(), 1, newHeader.size(), fp);
    if (!vertices.empty()) {
        std::fwrite(vertices.data(), sizeof(PlyVertex), vertices.size(), fp);
    }
    if (!hdr.metadata.empty()) {
        std::fwrite(hdr.metadata.data(), 1, hdr.metadata.size(), fp);
    }
    if (std::fclose(fp) != 0) {
        LOGE("fclose failed for %s", tmpPath.c_str());
        std::remove(tmpPath.c_str());
        return false;
    }
    if (std::rename(tmpPath.c_str(), outPath) != 0) {
        LOGE("rename failed %s -> %s", tmpPath.c_str(), outPath);
        std::remove(tmpPath.c_str());
        return false;
    }
    return true;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeEnhancePlyWithHdPhoto(
    JNIEnv* env, jobject /*thiz*/,
    jstring jInPlyPath,
    jstring jOutPlyPath,
    jbyteArray jRgbBytes,
    jint jImgW,
    jint jImgH) {

    const auto t0 = std::chrono::steady_clock::now();
    if (!jInPlyPath || !jOutPlyPath || !jRgbBytes || jImgW <= 4 || jImgH <= 4) {
        LOGE("Invalid arguments to nativeEnhancePlyWithHdPhoto");
        return JNI_FALSE;
    }

    const char* inPath = env->GetStringUTFChars(jInPlyPath, nullptr);
    const char* outPath = env->GetStringUTFChars(jOutPlyPath, nullptr);
    if (!inPath || !outPath) {
        if (inPath) env->ReleaseStringUTFChars(jInPlyPath, inPath);
        if (outPath) env->ReleaseStringUTFChars(jOutPlyPath, outPath);
        return JNI_FALSE;
    }

    const jsize expectedBytes = static_cast<jsize>(jImgW) * static_cast<jsize>(jImgH) * 3;
    if (env->GetArrayLength(jRgbBytes) < expectedBytes) {
        LOGE("RGB byte array too short");
        env->ReleaseStringUTFChars(jInPlyPath, inPath);
        env->ReleaseStringUTFChars(jOutPlyPath, outPath);
        return JNI_FALSE;
    }

    MmapGuard mmapFile;
    ParsedPlyHeader hdr;
    if (!openMmap(inPath, mmapFile) ||
        !parsePlyHeader(static_cast<const uint8_t*>(mmapFile.addr), mmapFile.size, hdr)) {
        env->ReleaseStringUTFChars(jInPlyPath, inPath);
        env->ReleaseStringUTFChars(jOutPlyPath, outPath);
        return JNI_FALSE;
    }

    float fPx = 0.0f;
    uint32_t origW = 0, origH = 0;
    if (!extractIntrinsics(hdr, fPx, origW, origH)) {
        LOGE("Invalid PLY camera intrinsics");
        env->ReleaseStringUTFChars(jInPlyPath, inPath);
        env->ReleaseStringUTFChars(jOutPlyPath, outPath);
        return JNI_FALSE;
    }

    std::vector<uint8_t> rawRgb(static_cast<size_t>(expectedBytes));
    env->GetByteArrayRegion(jRgbBytes, 0, expectedBytes,
                            reinterpret_cast<jbyte*>(rawRgb.data()));

    std::vector<float> sharpRgb;
    std::vector<float> gradMap;
    buildSharpAndGradientMaps(rawRgb.data(), jImgW, jImgH, sharpRgb, gradMap);
    rawRgb.clear();
    rawRgb.shrink_to_fit();

    const int N = hdr.vertexCount;
    const auto* srcVerts = reinterpret_cast<const PlyVertex*>(
        static_cast<const uint8_t*>(mmapFile.addr) + hdr.dataOffset);
    std::vector<PlyVertex> verts(srcVerts, srcVerts + N);

    // Stage A: Front-surface min-Z buffer (3x3 min splat to avoid razor-thin gaps).
    const int zW = 1024;
    const int zH = std::clamp(
        static_cast<int>(std::lround(1024.0f * static_cast<float>(origH) / static_cast<float>(origW))),
        256, 1536);
    std::vector<float> zMinBuf(static_cast<size_t>(zW) * zH, 1e9f);

    const float uScale = fPx / static_cast<float>(origW);
    const float vScale = fPx / static_cast<float>(origH);

    for (int i = 0; i < N; ++i) {
        const PlyVertex& v = verts[i];
        if (!std::isfinite(v.x) || !std::isfinite(v.y) || !std::isfinite(v.z) || v.z <= 0.05f) {
            continue;
        }
        if (sigmoidFast(v.opacity) <= 0.15f) continue;

        const float uNorm = 0.5f + (v.x / v.z) * uScale;
        const float vNorm = 0.5f + (v.y / v.z) * vScale;
        if (uNorm < 0.0f || uNorm >= 1.0f || vNorm < 0.0f || vNorm >= 1.0f) continue;

        const int cx = std::clamp(static_cast<int>(uNorm * zW), 0, zW - 1);
        const int cy = std::clamp(static_cast<int>(vNorm * zH), 0, zH - 1);
        for (int dy = -1; dy <= 1; ++dy) {
            const int yy = cy + dy;
            if (yy < 0 || yy >= zH) continue;
            float* rowPtr = zMinBuf.data() + static_cast<size_t>(yy) * zW;
            for (int dx = -1; dx <= 1; ++dx) {
                const int xx = cx + dx;
                if (xx < 0 || xx >= zW) continue;
                if (v.z < rowPtr[xx]) rowPtr[xx] = v.z;
            }
        }
    }

    // Stage B: HD re-coloring of front-visible Gaussians + high-frequency detail scoring.
    std::vector<uint8_t> isFront(static_cast<size_t>(N), 0);
    std::vector<float> detailScore(static_cast<size_t>(N), 0.0f);
    std::vector<float> pointGrad(static_cast<size_t>(N), 0.0f);
    int frontRecolored = 0;

    for (int i = 0; i < N; ++i) {
        PlyVertex& v = verts[i];
        if (!std::isfinite(v.x) || !std::isfinite(v.y) || !std::isfinite(v.z) || v.z <= 0.05f) {
            continue;
        }
        const float uNorm = 0.5f + (v.x / v.z) * uScale;
        const float vNorm = 0.5f + (v.y / v.z) * vScale;
        if (uNorm < 0.001f || uNorm > 0.999f || vNorm < 0.001f || vNorm > 0.999f) continue;

        const int gx = std::clamp(static_cast<int>(uNorm * (jImgW - 1) + 0.5f), 0, jImgW - 1);
        const int gy = std::clamp(static_cast<int>(vNorm * (jImgH - 1) + 0.5f), 0, jImgH - 1);
        const float grad = gradMap[static_cast<size_t>(gy) * jImgW + gx];
        pointGrad[i] = grad;

        const int zx = std::clamp(static_cast<int>(uNorm * zW), 0, zW - 1);
        const int zy = std::clamp(static_cast<int>(vNorm * zH), 0, zH - 1);
        const float zMin = zMinBuf[static_cast<size_t>(zy) * zW + zx];

        if (v.z <= zMin * 1.035f) {
            isFront[i] = 1;
            float r = 0.0f, g = 0.0f, b = 0.0f;
            sampleBilinearRgb(sharpRgb, jImgW, jImgH, uNorm, vNorm, r, g, b);
            const float hd0 = (r - 0.5f) * kInvShC0;
            const float hd1 = (g - 0.5f) * kInvShC0;
            const float hd2 = (b - 0.5f) * kInvShC0;
            v.f_dc_0 = 0.15f * v.f_dc_0 + 0.85f * hd0;
            v.f_dc_1 = 0.15f * v.f_dc_1 + 0.85f * hd1;
            v.f_dc_2 = 0.15f * v.f_dc_2 + 0.85f * hd2;
            ++frontRecolored;

            const float op = sigmoidFast(v.opacity);
            if (op > 0.35f) {
                detailScore[i] = grad * op;
            }
        }
    }

    // Stage C: Free slots safely in dense flat regions if needed to fit 2x2 splits under 995,000.
    std::vector<uint8_t> dropMask(static_cast<size_t>(N), 0);
    int prunedDup = 0;
    const int projectedTotal = N + 3 * kTargetSubdivSplits;
    if (projectedTotal > kMaxOutputPoints) {
        const int needFree = std::min(140000, projectedTotal - kMaxOutputPoints);
        constexpr int kCellG = 768;
        std::vector<int> cellCount(static_cast<size_t>(kCellG) * kCellG, 0);
        std::vector<int> cellKeeper(static_cast<size_t>(kCellG) * kCellG, -1);
        std::vector<float> cellKeeperKey(static_cast<size_t>(kCellG) * kCellG, 1e9f);

        for (int i = 0; i < N; ++i) {
            const PlyVertex& v = verts[i];
            if (!std::isfinite(v.z) || v.z <= 0.05f) continue;
            const float uNorm = 0.5f + (v.x / v.z) * uScale;
            const float vNorm = 0.5f + (v.y / v.z) * vScale;
            if (uNorm < 0.0f || uNorm >= 1.0f || vNorm < 0.0f || vNorm >= 1.0f) continue;

            const int cx = std::clamp(static_cast<int>(uNorm * kCellG), 0, kCellG - 1);
            const int cy = std::clamp(static_cast<int>(vNorm * kCellG), 0, kCellG - 1);
            const size_t cid = static_cast<size_t>(cy) * kCellG + cx;
            ++cellCount[cid];
            const float op = sigmoidFast(v.opacity);
            const float key = (op >= 0.18f) ? v.z : (1e5f - op);
            if (key < cellKeeperKey[cid]) {
                cellKeeperKey[cid] = key;
                cellKeeper[cid] = i;
            }
        }

        std::vector<std::pair<float, int>> candidates;
        candidates.reserve(static_cast<size_t>(N) / 3);
        for (int i = 0; i < N; ++i) {
            if (isFront[i] && detailScore[i] >= 0.06f) continue;
            const PlyVertex& v = verts[i];
            const float op = sigmoidFast(v.opacity);

            bool dupInFlatCell = false;
            if (std::isfinite(v.z) && v.z > 0.05f) {
                const float uNorm = 0.5f + (v.x / v.z) * uScale;
                const float vNorm = 0.5f + (v.y / v.z) * vScale;
                if (uNorm >= 0.0f && uNorm < 1.0f && vNorm >= 0.0f && vNorm < 1.0f) {
                    const int cx = std::clamp(static_cast<int>(uNorm * kCellG), 0, kCellG - 1);
                    const int cy = std::clamp(static_cast<int>(vNorm * kCellG), 0, kCellG - 1);
                    const size_t cid = static_cast<size_t>(cy) * kCellG + cx;
                    dupInFlatCell = (cellCount[cid] >= 2 && cellKeeper[cid] != i && pointGrad[i] < 0.08f);
                }
            }
            if (op < 0.18f || dupInFlatCell) {
                const float importance = op * (0.2f + pointGrad[i]);
                candidates.emplace_back(importance, i);
            }
        }

        const int dropCount = std::min(needFree, static_cast<int>(candidates.size()));
        if (dropCount > 0) {
            std::nth_element(candidates.begin(), candidates.begin() + dropCount, candidates.end(),
                             [](const auto& a, const auto& b) { return a.first < b.first; });
            for (int k = 0; k < dropCount; ++k) {
                dropMask[candidates[k].second] = 1;
            }
            prunedDup = dropCount;
        }
    }

    const int keptCount = N - prunedDup;
    const int actualMaxSplits = std::min(kTargetSubdivSplits,
                                         std::max(0, (kMaxOutputPoints - keptCount) / 3));

    std::vector<std::pair<float, int>> splitCandidates;
    splitCandidates.reserve(static_cast<size_t>(N) / 5);
    for (int i = 0; i < N; ++i) {
        if (!dropMask[i] && isFront[i] && detailScore[i] > 0.06f) {
            splitCandidates.emplace_back(detailScore[i], i);
        }
    }

    const int numSplits = std::min(actualMaxSplits, static_cast<int>(splitCandidates.size()));
    std::vector<uint8_t> splitMask(static_cast<size_t>(N), 0);
    if (numSplits > 0) {
        std::nth_element(splitCandidates.begin(), splitCandidates.begin() + numSplits,
                         splitCandidates.end(),
                         [](const auto& a, const auto& b) { return a.first > b.first; });
        for (int k = 0; k < numSplits; ++k) {
            splitMask[splitCandidates[k].second] = 1;
        }
    }

    std::vector<PlyVertex> outVerts;
    outVerts.reserve(static_cast<size_t>(keptCount) + static_cast<size_t>(numSplits) * 3);

    const float scaleShrink = std::log(0.58f);
    constexpr float kOffsets[4][2] = {{-1.0f, -1.0f}, {1.0f, -1.0f}, {-1.0f, 1.0f}, {1.0f, 1.0f}};

    for (int i = 0; i < N; ++i) {
        if (dropMask[i]) continue;
        const PlyVertex& v = verts[i];
        if (!splitMask[i]) {
            outVerts.push_back(v);
            continue;
        }

        const float sx0 = std::exp(v.scale_0);
        const float sy0 = std::exp(v.scale_1);
        const float maxPlaneScale = std::max(sx0, sy0);
        const float pxWorld = v.z / fPx;
        const float step = std::clamp(0.45f * maxPlaneScale, 0.40f * pxWorld, 1.35f * pxWorld);

        for (int k = 0; k < 4; ++k) {
            PlyVertex child = v;
            child.x += kOffsets[k][0] * step;
            child.y += kOffsets[k][1] * step;
            child.scale_0 += scaleShrink;
            child.scale_1 += scaleShrink;
            child.scale_2 += scaleShrink * 0.5f;

            const float uChild = 0.5f + (child.x / child.z) * uScale;
            const float vChild = 0.5f + (child.y / child.z) * vScale;
            if (uChild >= 0.0f && uChild <= 1.0f && vChild >= 0.0f && vChild <= 1.0f) {
                float r = 0.0f, g = 0.0f, b = 0.0f;
                sampleBilinearRgb(sharpRgb, jImgW, jImgH, uChild, vChild, r, g, b);
                child.f_dc_0 = 0.10f * v.f_dc_0 + 0.90f * ((r - 0.5f) * kInvShC0);
                child.f_dc_1 = 0.10f * v.f_dc_1 + 0.90f * ((g - 0.5f) * kInvShC0);
                child.f_dc_2 = 0.10f * v.f_dc_2 + 0.90f * ((b - 0.5f) * kInvShC0);
            }
            outVerts.push_back(child);
        }
    }

    const bool ok = writePlyAtomic(outPath, hdr, outVerts);
    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

    LOGI("PlyHdEnhance: in=%d -> out=%zu (frontRecolored=%d, prunedDup=%d, split2x2=%d, img=%dx%d) in %ld ms ok=%d",
         N, outVerts.size(), frontRecolored, prunedDup, numSplits, jImgW, jImgH, ms, ok ? 1 : 0);

    env->ReleaseStringUTFChars(jInPlyPath, inPath);
    env->ReleaseStringUTFChars(jOutPlyPath, outPath);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeBuildHdShellPly(
    JNIEnv* env, jobject /*thiz*/,
    jstring jBasePlyPath,
    jstring jOutShellPlyPath,
    jbyteArray jRgbBytes,
    jint jImgW,
    jint jImgH) {

    const auto t0 = std::chrono::steady_clock::now();
    if (!jBasePlyPath || !jOutShellPlyPath || !jRgbBytes || jImgW <= 4 || jImgH <= 4) {
        LOGE("Invalid arguments to nativeBuildHdShellPly");
        return JNI_FALSE;
    }

    const char* basePath = env->GetStringUTFChars(jBasePlyPath, nullptr);
    const char* outPath = env->GetStringUTFChars(jOutShellPlyPath, nullptr);
    if (!basePath || !outPath) {
        if (basePath) env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        if (outPath) env->ReleaseStringUTFChars(jOutShellPlyPath, outPath);
        return JNI_FALSE;
    }

    const jsize expectedBytes = static_cast<jsize>(jImgW) * static_cast<jsize>(jImgH) * 3;
    if (env->GetArrayLength(jRgbBytes) < expectedBytes) {
        LOGE("RGB byte array too short for nativeBuildHdShellPly");
        env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        env->ReleaseStringUTFChars(jOutShellPlyPath, outPath);
        return JNI_FALSE;
    }

    MmapGuard mmapFile;
    ParsedPlyHeader hdr;
    if (!openMmap(basePath, mmapFile) ||
        !parsePlyHeader(static_cast<const uint8_t*>(mmapFile.addr), mmapFile.size, hdr)) {
        env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        env->ReleaseStringUTFChars(jOutShellPlyPath, outPath);
        return JNI_FALSE;
    }

    float fPx = 0.0f;
    uint32_t origW = 0, origH = 0;
    if (!extractIntrinsics(hdr, fPx, origW, origH)) {
        LOGE("Invalid PLY camera intrinsics in nativeBuildHdShellPly");
        env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        env->ReleaseStringUTFChars(jOutShellPlyPath, outPath);
        return JNI_FALSE;
    }

    std::vector<uint8_t> rawRgb(static_cast<size_t>(expectedBytes));
    env->GetByteArrayRegion(jRgbBytes, 0, expectedBytes,
                            reinterpret_cast<jbyte*>(rawRgb.data()));

    // Build sharpened HD RGB buffer (amount = 0.45) for crisp surface sampling.
    const size_t npix = static_cast<size_t>(jImgW) * jImgH;
    std::vector<float> origRgb(npix * 3);
    for (size_t i = 0; i < npix * 3; ++i) {
        origRgb[i] = rawRgb[i] * (1.0f / 255.0f);
    }
    rawRgb.clear();
    rawRgb.shrink_to_fit();

    std::vector<float> sharpRgb = origRgb;
    constexpr float kShellUnsharp = 0.45f;
    for (int y = 1; y < jImgH - 1; ++y) {
        for (int x = 1; x < jImgW - 1; ++x) {
            const size_t cIdx = static_cast<size_t>(y) * jImgW + x;
            for (int c = 0; c < 3; ++c) {
                float sum = 0.0f;
                for (int dy = -1; dy <= 1; ++dy) {
                    const size_t row = static_cast<size_t>(y + dy) * jImgW;
                    for (int dx = -1; dx <= 1; ++dx) {
                        sum += origRgb[(row + (x + dx)) * 3 + c];
                    }
                }
                const float blur = sum * (1.0f / 9.0f);
                const float v = origRgb[cIdx * 3 + c];
                sharpRgb[cIdx * 3 + c] = std::clamp(v + kShellUnsharp * (v - blur), 0.0f, 1.0f);
            }
        }
    }
    origRgb.clear();
    origRgb.shrink_to_fit();

    // Aspect-matched dense shell grid <= 990,000 points.
    constexpr int kTargetGridPixels = 940000;
    const float aspect = static_cast<float>(origW) / static_cast<float>(origH);
    int gridW = std::clamp(
        static_cast<int>(std::lround(std::sqrt(static_cast<float>(kTargetGridPixels) * aspect))),
        256, 1600);
    int gridH = std::clamp(
        static_cast<int>(std::lround(static_cast<float>(kTargetGridPixels) / static_cast<float>(gridW))),
        256, 1600);
    while (gridW * gridH > 990000 && gridH > 256) {
        --gridH;
    }

    const size_t gridCount = static_cast<size_t>(gridW) * gridH;
    std::vector<float> zRaw(gridCount, 1e9f);

    const int N = hdr.vertexCount;
    const auto* srcVerts = reinterpret_cast<const PlyVertex*>(
        static_cast<const uint8_t*>(mmapFile.addr) + hdr.dataOffset);

    const float uScale = fPx / static_cast<float>(origW);
    const float vScale = fPx / static_cast<float>(origH);

    // 5x5 min-Z splat from base PLY to build dense pinhole-free depth map.
    for (int i = 0; i < N; ++i) {
        const PlyVertex& v = srcVerts[i];
        if (!std::isfinite(v.x) || !std::isfinite(v.y) || !std::isfinite(v.z) || v.z <= 0.05f) {
            continue;
        }
        if (sigmoidFast(v.opacity) <= 0.25f) continue;

        const float uNorm = 0.5f + (v.x / v.z) * uScale;
        const float vNorm = 0.5f + (v.y / v.z) * vScale;
        if (uNorm < 0.0f || uNorm >= 1.0f || vNorm < 0.0f || vNorm >= 1.0f) continue;

        const int cx = std::clamp(static_cast<int>(uNorm * gridW), 0, gridW - 1);
        const int cy = std::clamp(static_cast<int>(vNorm * gridH), 0, gridH - 1);
        for (int dy = -2; dy <= 2; ++dy) {
            const int yy = cy + dy;
            if (yy < 0 || yy >= gridH) continue;
            float* rowPtr = zRaw.data() + static_cast<size_t>(yy) * gridW;
            for (int dx = -2; dx <= 2; ++dx) {
                const int xx = cx + dx;
                if (xx < 0 || xx >= gridW) continue;
                if (v.z < rowPtr[xx]) rowPtr[xx] = v.z;
            }
        }
    }

    // 3x3 median filter + small-hole fill into zClean.
    std::vector<float> zClean(gridCount, 1e9f);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            float vals[9];
            int cnt = 0;
            for (int dy = -1; dy <= 1; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const float* rowPtr = zRaw.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    const float zv = rowPtr[xx];
                    if (zv < 1e8f && zv > 0.05f) {
                        vals[cnt++] = zv;
                    }
                }
            }
            const float centerZ = zRaw[static_cast<size_t>(y) * gridW + x];
            if (cnt >= (centerZ < 1e8f ? 1 : 3)) {
                std::nth_element(vals, vals + (cnt / 2), vals + cnt);
                zClean[static_cast<size_t>(y) * gridW + x] = vals[cnt / 2];
            }
        }
    }
    zRaw.clear();
    zRaw.shrink_to_fit();

    // Emit crisp HD front-surface Gaussians matching Vision-Pro edge crop & cliff guard.
    constexpr float kCropMargin = 0.06f;
    constexpr float kCornerRadius = 0.08f;
    constexpr float kFeatherWidth = 0.03f;
    constexpr float kHalfExt = 1.0f - kCropMargin;
    constexpr float kInnerHalf = kHalfExt - kCornerRadius;

    std::vector<PlyVertex> outVerts;
    outVerts.reserve(gridCount);

    const float invFpxOrigW = static_cast<float>(origW) / fPx;
    const float invFpxOrigH = static_cast<float>(origH) / fPx;
    const float cellRatioX = (static_cast<float>(origW) / static_cast<float>(gridW)) / fPx;
    const float cellRatioY = (static_cast<float>(origH) / static_cast<float>(gridH)) / fPx;

    for (int y = 0; y < gridH; ++y) {
        const float vNorm = (static_cast<float>(y) + 0.5f) / static_cast<float>(gridH);
        const float ny = (vNorm - 0.5f) * 2.0f;
        const float qy = std::fabs(ny) - kInnerHalf;

        for (int x = 0; x < gridW; ++x) {
            const float z = zClean[static_cast<size_t>(y) * gridW + x];
            if (z >= 1e8f || z <= 0.05f) continue;

            const float uNorm = (static_cast<float>(x) + 0.5f) / static_cast<float>(gridW);
            const float nx = (uNorm - 0.5f) * 2.0f;
            const float qx = std::fabs(nx) - kInnerHalf;
            const float sdf = std::hypot(std::max(qx, 0.0f), std::max(qy, 0.0f))
                            + std::min(std::max(qx, qy), 0.0f) - kCornerRadius;
            if (sdf > 0.0f) continue;

            // Depth-cliff guard against 4-connected neighbors.
            const float cliffThresh = 0.06f * z;
            bool nearCliff = false;
            if (x > 0) {
                const float zn = zClean[static_cast<size_t>(y) * gridW + (x - 1)];
                if (zn < 1e8f && std::fabs(zn - z) > cliffThresh) nearCliff = true;
            }
            if (!nearCliff && x + 1 < gridW) {
                const float zn = zClean[static_cast<size_t>(y) * gridW + (x + 1)];
                if (zn < 1e8f && std::fabs(zn - z) > cliffThresh) nearCliff = true;
            }
            if (!nearCliff && y > 0) {
                const float zn = zClean[static_cast<size_t>(y - 1) * gridW + x];
                if (zn < 1e8f && std::fabs(zn - z) > cliffThresh) nearCliff = true;
            }
            if (!nearCliff && y + 1 < gridH) {
                const float zn = zClean[static_cast<size_t>(y + 1) * gridW + x];
                if (zn < 1e8f && std::fabs(zn - z) > cliffThresh) nearCliff = true;
            }
            if (nearCliff) continue;

            float featherW = 1.0f;
            if (sdf > -kFeatherWidth) {
                const float t = std::clamp(-sdf / kFeatherWidth, 0.0f, 1.0f);
                featherW = t * t * (3.0f - 2.0f * t);
            }

            const float zShell = z * 0.996f;
            float r = 0.0f, g = 0.0f, b = 0.0f;
            sampleBilinearRgb(sharpRgb, jImgW, jImgH, uNorm, vNorm, r, g, b);

            const float cellWorldX = cellRatioX * zShell;
            const float cellWorldY = cellRatioY * zShell;
            const float op = std::clamp(0.95f * featherW, 0.02f, 0.98f);

            PlyVertex v{};
            v.x = (uNorm - 0.5f) * invFpxOrigW * zShell;
            v.y = (vNorm - 0.5f) * invFpxOrigH * zShell;
            v.z = zShell;
            v.f_dc_0 = (r - 0.5f) * kInvShC0;
            v.f_dc_1 = (g - 0.5f) * kInvShC0;
            v.f_dc_2 = (b - 0.5f) * kInvShC0;
            v.opacity = std::log(op / (1.0f - op));
            v.scale_0 = std::log(std::max(1e-5f, 0.68f * cellWorldX));
            v.scale_1 = std::log(std::max(1e-5f, 0.68f * cellWorldY));
            v.scale_2 = std::log(std::max(1e-5f, 0.15f * std::min(cellWorldX, cellWorldY)));
            v.rot_0 = 1.0f;
            v.rot_1 = 0.0f;
            v.rot_2 = 0.0f;
            v.rot_3 = 0.0f;
            outVerts.push_back(v);
        }
    }

    if (outVerts.size() > 995000) {
        outVerts.resize(995000);
    }

    const bool ok = !outVerts.empty() && writePlyAtomic(outPath, hdr, outVerts);
    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

    LOGI("PlyHdShell: base=%d -> shell=%zu (grid=%dx%d, img=%dx%d) in %ld ms ok=%d",
         N, outVerts.size(), gridW, gridH, jImgW, jImgH, ms, ok ? 1 : 0);

    env->ReleaseStringUTFChars(jBasePlyPath, basePath);
    env->ReleaseStringUTFChars(jOutShellPlyPath, outPath);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeBuildDepthMeshFromPly(
    JNIEnv* env, jobject /*thiz*/,
    jstring jBasePlyPath,
    jint jMaxGridSide) {

    const auto t0 = std::chrono::steady_clock::now();
    if (!jBasePlyPath) {
        LOGE("nativeBuildDepthMeshFromPly: null path");
        return nullptr;
    }

    const char* basePath = env->GetStringUTFChars(jBasePlyPath, nullptr);
    if (!basePath) return nullptr;

    MmapGuard mmapFile;
    ParsedPlyHeader hdr;
    if (!openMmap(basePath, mmapFile) ||
        !parsePlyHeader(static_cast<const uint8_t*>(mmapFile.addr), mmapFile.size, hdr)) {
        env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        return nullptr;
    }

    float fPx = 0.0f;
    uint32_t origW = 0, origH = 0;
    if (!extractIntrinsics(hdr, fPx, origW, origH)) {
        LOGE("nativeBuildDepthMeshFromPly: invalid camera intrinsics");
        env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        return nullptr;
    }

    const int maxSide = std::clamp(static_cast<int>(jMaxGridSide), 128, 768);
    int gridW = 0, gridH = 0;
    if (origW >= origH) {
        gridW = maxSide;
        gridH = std::max(64, static_cast<int>(std::lround(
            static_cast<float>(maxSide) * static_cast<float>(origH) / static_cast<float>(origW))));
    } else {
        gridH = maxSide;
        gridW = std::max(64, static_cast<int>(std::lround(
            static_cast<float>(maxSide) * static_cast<float>(origW) / static_cast<float>(origH))));
    }

    const size_t gridCount = static_cast<size_t>(gridW) * gridH;
    std::vector<float> zRaw(gridCount, 1e9f);

    const int N = hdr.vertexCount;
    const auto* srcVerts = reinterpret_cast<const PlyVertex*>(
        static_cast<const uint8_t*>(mmapFile.addr) + hdr.dataOffset);

    const float uScale = fPx / static_cast<float>(origW);
    const float vScale = fPx / static_cast<float>(origH);

    // 3x3 Min-Z splat from PLY vertices.
    for (int i = 0; i < N; ++i) {
        const PlyVertex& v = srcVerts[i];
        if (!std::isfinite(v.x) || !std::isfinite(v.y) || !std::isfinite(v.z) || v.z <= 0.05f) {
            continue;
        }
        if (sigmoidFast(v.opacity) <= 0.25f) continue;

        const float uNorm = 0.5f + (v.x / v.z) * uScale;
        const float vNorm = 0.5f + (v.y / v.z) * vScale;
        if (uNorm < 0.0f || uNorm >= 1.0f || vNorm < 0.0f || vNorm >= 1.0f) continue;

        const int cx = std::clamp(static_cast<int>(uNorm * gridW), 0, gridW - 1);
        const int cy = std::clamp(static_cast<int>(vNorm * gridH), 0, gridH - 1);
        for (int dy = -1; dy <= 1; ++dy) {
            const int yy = cy + dy;
            if (yy < 0 || yy >= gridH) continue;
            float* rowPtr = zRaw.data() + static_cast<size_t>(yy) * gridW;
            for (int dx = -1; dx <= 1; ++dx) {
                const int xx = cx + dx;
                if (xx < 0 || xx >= gridW) continue;
                if (v.z < rowPtr[xx]) rowPtr[xx] = v.z;
            }
        }
    }

    // 1-pass 3x3 median filter + small-hole fill into zClean.
    std::vector<float> zClean(gridCount, 1e9f);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            float vals[9];
            int cnt = 0;
            for (int dy = -1; dy <= 1; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const float* rowPtr = zRaw.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    const float zv = rowPtr[xx];
                    if (zv < 1e8f && zv > 0.05f) {
                        vals[cnt++] = zv;
                    }
                }
            }
            const float centerZ = zRaw[static_cast<size_t>(y) * gridW + x];
            if (cnt >= (centerZ < 1e8f ? 1 : 3)) {
                std::nth_element(vals, vals + (cnt / 2), vals + cnt);
                zClean[static_cast<size_t>(y) * gridW + x] = vals[cnt / 2];
            }
        }
    }
    zRaw.clear();
    zRaw.shrink_to_fit();

    // Slightly inset inside PLY's feathered border so the backing 3D Gaussian softens the outer rim.
    constexpr float kCropMargin = 0.072f;
    constexpr float kCornerRadius = 0.08f;
    constexpr float kHalfExt = 1.0f - kCropMargin;
    constexpr float kInnerHalf = kHalfExt - kCornerRadius;

    std::vector<int32_t> gridToVertIdx(gridCount, -1);
    std::vector<float> vertData;
    vertData.reserve(gridCount * 5);

    const float invFpxOrigW = static_cast<float>(origW) / fPx;
    const float invFpxOrigH = static_cast<float>(origH) / fPx;
    int vertCount = 0;

    for (int y = 0; y < gridH; ++y) {
        const float vNorm = (static_cast<float>(y) + 0.5f) / static_cast<float>(gridH);
        const float ny = (vNorm - 0.5f) * 2.0f;
        const float qy = std::fabs(ny) - kInnerHalf;

        for (int x = 0; x < gridW; ++x) {
            const size_t gid = static_cast<size_t>(y) * gridW + x;
            const float z = zClean[gid];
            if (z >= 1e8f || z <= 0.05f) continue;

            const float uNorm = (static_cast<float>(x) + 0.5f) / static_cast<float>(gridW);
            const float nx = (uNorm - 0.5f) * 2.0f;
            const float qx = std::fabs(nx) - kInnerHalf;
            const float sdf = std::hypot(std::max(qx, 0.0f), std::max(qy, 0.0f))
                            + std::min(std::max(qx, qy), 0.0f) - kCornerRadius;
            if (sdf > 0.0f) continue;

            const float zMesh = z * 0.994f;
            const float px = (uNorm - 0.5f) * invFpxOrigW * zMesh;
            const float py = (vNorm - 0.5f) * invFpxOrigH * zMesh;

            gridToVertIdx[gid] = vertCount++;
            vertData.push_back(px);
            vertData.push_back(py);
            vertData.push_back(zMesh);
            vertData.push_back(uNorm);
            vertData.push_back(vNorm);
        }
    }

    std::vector<int32_t> indices;
    indices.reserve(gridCount * 6);
    for (int y = 0; y < gridH - 1; ++y) {
        const size_t r0 = static_cast<size_t>(y) * gridW;
        const size_t r1 = static_cast<size_t>(y + 1) * gridW;
        for (int x = 0; x < gridW - 1; ++x) {
            const int32_t i00 = gridToVertIdx[r0 + x];
            const int32_t i10 = gridToVertIdx[r0 + x + 1];
            const int32_t i01 = gridToVertIdx[r1 + x];
            const int32_t i11 = gridToVertIdx[r1 + x + 1];
            if (i00 < 0 || i10 < 0 || i01 < 0 || i11 < 0) continue;

            const float z00 = zClean[r0 + x];
            const float z10 = zClean[r0 + x + 1];
            const float z01 = zClean[r1 + x];
            const float z11 = zClean[r1 + x + 1];
            const float zMin = std::min({z00, z10, z01, z11});
            const float zMax = std::max({z00, z10, z01, z11});
            if (zMax > zMin * 1.045f) continue;

            indices.push_back(i00);
            indices.push_back(i10);
            indices.push_back(i11);
            indices.push_back(i00);
            indices.push_back(i11);
            indices.push_back(i01);
        }
    }

    env->ReleaseStringUTFChars(jBasePlyPath, basePath);

    if (vertCount == 0 || indices.empty()) {
        LOGE("nativeBuildDepthMeshFromPly: empty mesh (verts=%d, idx=%zu)", vertCount, indices.size());
        return nullptr;
    }

    jfloatArray jVerts = env->NewFloatArray(static_cast<jsize>(vertData.size()));
    jintArray jIdx = env->NewIntArray(static_cast<jsize>(indices.size()));
    jclass objCls = env->FindClass("java/lang/Object");
    if (!jVerts || !jIdx || !objCls) {
        if (jVerts) env->DeleteLocalRef(jVerts);
        if (jIdx) env->DeleteLocalRef(jIdx);
        if (objCls) env->DeleteLocalRef(objCls);
        return nullptr;
    }
    env->SetFloatArrayRegion(jVerts, 0, static_cast<jsize>(vertData.size()), vertData.data());
    env->SetIntArrayRegion(jIdx, 0, static_cast<jsize>(indices.size()), indices.data());

    jobjectArray result = env->NewObjectArray(2, objCls, nullptr);
    if (result) {
        env->SetObjectArrayElement(result, 0, jVerts);
        env->SetObjectArrayElement(result, 1, jIdx);
    }
    env->DeleteLocalRef(jVerts);
    env->DeleteLocalRef(jIdx);
    env->DeleteLocalRef(objCls);

    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    LOGI("PlyDepthMesh: base=%d -> mesh verts=%d tris=%zu (grid=%dx%d) in %ld ms",
         N, vertCount, indices.size() / 3, gridW, gridH, ms);

    return result;
}

static bool buildAlignedDepthAndAlphaGrid(
    const char* basePath,
    int maxGridSide,
    const uint8_t* guideRawPtr,
    int guideW,
    int guideH,
    std::vector<float>& outZAligned,
    std::vector<uint8_t>& outSmoothAlpha,
    int& outGridW,
    int& outGridH,
    float& outFpx,
    uint32_t& outOrigW,
    uint32_t& outOrigH,
    int& outBaseN,
    bool detailPreservingBilateral = false) {

    if (!basePath) {
        LOGE("buildAlignedDepthAndAlphaGrid: null basePath");
        return false;
    }

    MmapGuard mmapFile;
    ParsedPlyHeader hdr;
    if (!openMmap(basePath, mmapFile) ||
        !parsePlyHeader(static_cast<const uint8_t*>(mmapFile.addr), mmapFile.size, hdr)) {
        return false;
    }

    float fPx = 0.0f;
    uint32_t origW = 0, origH = 0;
    if (!extractIntrinsics(hdr, fPx, origW, origH)) {
        LOGE("buildAlignedDepthAndAlphaGrid: invalid camera intrinsics");
        return false;
    }
    outFpx = fPx;
    outOrigW = origW;
    outOrigH = origH;

    const int maxSide = std::clamp(maxGridSide, 128, 640);
    int gridW = 0, gridH = 0;
    if (origW >= origH) {
        gridW = maxSide;
        gridH = std::max(64, static_cast<int>(std::lround(
            static_cast<float>(maxSide) * static_cast<float>(origH) / static_cast<float>(origW))));
    } else {
        gridH = maxSide;
        gridW = std::max(64, static_cast<int>(std::lround(
            static_cast<float>(maxSide) * static_cast<float>(origW) / static_cast<float>(origH))));
    }
    outGridW = gridW;
    outGridH = gridH;

    const size_t gridCount = static_cast<size_t>(gridW) * gridH;
    std::vector<float> zRaw(gridCount, 1e9f);

    const int N = hdr.vertexCount;
    outBaseN = N;
    const auto* srcVerts = reinterpret_cast<const PlyVertex*>(
        static_cast<const uint8_t*>(mmapFile.addr) + hdr.dataOffset);

    const float uScale = fPx / static_cast<float>(origW);
    const float vScale = fPx / static_cast<float>(origH);

    // 1) Single-cell min-Z projection with low opacity threshold (0.12f) to keep thin objects intact.
    for (int i = 0; i < N; ++i) {
        const PlyVertex& v = srcVerts[i];
        if (!std::isfinite(v.x) || !std::isfinite(v.y) || !std::isfinite(v.z) || v.z <= 0.05f) {
            continue;
        }
        if (sigmoidFast(v.opacity) <= 0.12f) continue;

        const float uNorm = 0.5f + (v.x / v.z) * uScale;
        const float vNorm = 0.5f + (v.y / v.z) * vScale;
        if (uNorm < 0.0f || uNorm >= 1.0f || vNorm < 0.0f || vNorm >= 1.0f) continue;

        const int cx = std::clamp(static_cast<int>(uNorm * gridW), 0, gridW - 1);
        const int cy = std::clamp(static_cast<int>(vNorm * gridH), 0, gridH - 1);
        const size_t cid = static_cast<size_t>(cy) * gridW + cx;
        if (v.z < zRaw[cid]) {
            zRaw[cid] = v.z;
        }
    }

    double validSum = 0.0;
    size_t validCount = 0;
    for (size_t i = 0; i < gridCount; ++i) {
        if (zRaw[i] < 1e8f && zRaw[i] > 0.05f) {
            validSum += static_cast<double>(zRaw[i]);
            ++validCount;
        }
    }
    const float fallbackZ = (validCount > 0) ? static_cast<float>(validSum / static_cast<double>(validCount)) : 2.0f;

    // Iterative 8-neighbor median hole fill (up to 16 passes).
    std::vector<float> zFilled = zRaw;
    std::vector<float> zNext(gridCount, 1e9f);
    for (int pass = 0; pass < 16; ++pass) {
        int remaining = 0;
        for (int y = 0; y < gridH; ++y) {
            for (int x = 0; x < gridW; ++x) {
                const size_t gid = static_cast<size_t>(y) * gridW + x;
                const float cur = zFilled[gid];
                if (cur < 1e8f && cur > 0.05f) {
                    zNext[gid] = cur;
                    continue;
                }
                float vals[8];
                int cnt = 0;
                for (int dy = -1; dy <= 1; ++dy) {
                    const int yy = y + dy;
                    if (yy < 0 || yy >= gridH) continue;
                    const float* rowPtr = zFilled.data() + static_cast<size_t>(yy) * gridW;
                    for (int dx = -1; dx <= 1; ++dx) {
                        if (dx == 0 && dy == 0) continue;
                        const int xx = x + dx;
                        if (xx < 0 || xx >= gridW) continue;
                        const float zv = rowPtr[xx];
                        if (zv < 1e8f && zv > 0.05f) vals[cnt++] = zv;
                    }
                }
                if (cnt > 0) {
                    std::nth_element(vals, vals + (cnt / 2), vals + cnt);
                    zNext[gid] = vals[cnt / 2];
                } else {
                    zNext[gid] = 1e9f;
                    ++remaining;
                }
            }
        }
        zFilled.swap(zNext);
        if (remaining == 0) break;
    }
    for (size_t i = 0; i < gridCount; ++i) {
        if (zFilled[i] >= 1e8f || zFilled[i] <= 0.05f) zFilled[i] = fallbackZ;
    }
    zNext.clear();
    zNext.shrink_to_fit();
    zRaw.clear();
    zRaw.shrink_to_fit();

    // 1 pass 3x3 median filter.
    std::vector<float> zMed1(gridCount, fallbackZ);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            float vals[9];
            int cnt = 0;
            for (int dy = -1; dy <= 1; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const float* rowPtr = zFilled.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    vals[cnt++] = rowPtr[xx];
                }
            }
            std::nth_element(vals, vals + (cnt / 2), vals + cnt);
            zMed1[static_cast<size_t>(y) * gridW + x] = vals[cnt / 2];
        }
    }
    zFilled.clear();
    zFilled.shrink_to_fit();

    // 2) Optional RGB-guided joint bilateral depth alignment (2 passes, 5x5 window).
    std::vector<float> zAligned = zMed1;
    if (guideRawPtr != nullptr && guideW > 4 && guideH > 4) {
        std::vector<float> guideGrid(gridCount * 3);
        for (int y = 0; y < gridH; ++y) {
            const float gy = (static_cast<float>(y) + 0.5f) / static_cast<float>(gridH) * (guideH - 1);
            const int y0 = std::clamp(static_cast<int>(gy), 0, guideH - 1);
            const int y1 = std::min(y0 + 1, guideH - 1);
            const float ty = gy - static_cast<float>(y0);
            for (int x = 0; x < gridW; ++x) {
                const float gx = (static_cast<float>(x) + 0.5f) / static_cast<float>(gridW) * (guideW - 1);
                const int x0 = std::clamp(static_cast<int>(gx), 0, guideW - 1);
                const int x1 = std::min(x0 + 1, guideW - 1);
                const float tx = gx - static_cast<float>(x0);

                const size_t i00 = (static_cast<size_t>(y0) * guideW + x0) * 3;
                const size_t i10 = (static_cast<size_t>(y0) * guideW + x1) * 3;
                const size_t i01 = (static_cast<size_t>(y1) * guideW + x0) * 3;
                const size_t i11 = (static_cast<size_t>(y1) * guideW + x1) * 3;
                const float w00 = (1.0f - tx) * (1.0f - ty);
                const float w10 = tx * (1.0f - ty);
                const float w01 = (1.0f - tx) * ty;
                const float w11 = tx * ty;

                const size_t dst = (static_cast<size_t>(y) * gridW + x) * 3;
                for (int c = 0; c < 3; ++c) {
                    const float val = w00 * guideRawPtr[i00 + c] + w10 * guideRawPtr[i10 + c] +
                                      w01 * guideRawPtr[i01 + c] + w11 * guideRawPtr[i11 + c];
                    guideGrid[dst + c] = val * (1.0f / 255.0f);
                }
            }
        }

        const int rad = detailPreservingBilateral ? 1 : 2;
        const int numPasses = detailPreservingBilateral ? 1 : 2;
        const float sigmaS = detailPreservingBilateral ? 1.0f : 1.5f;
        float wSpatial[5][5]{};
        const float kInvTwoSigmaS2 = 1.0f / (2.0f * sigmaS * sigmaS);
        for (int dy = -rad; dy <= rad; ++dy) {
            for (int dx = -rad; dx <= rad; ++dx) {
                wSpatial[dy + 2][dx + 2] = std::exp(-static_cast<float>(dx * dx + dy * dy) * kInvTwoSigmaS2);
            }
        }
        constexpr float kInvTwoSigmaC2 = 1.0f / (2.0f * 0.08f * 0.08f * 3.0f);

        std::vector<float> zBilaDst(gridCount, fallbackZ);
        for (int pass = 0; pass < numPasses; ++pass) {
            for (int y = 0; y < gridH; ++y) {
                for (int x = 0; x < gridW; ++x) {
                    const size_t gid = static_cast<size_t>(y) * gridW + x;
                    const float zc = zAligned[gid];
                    const float rc = guideGrid[gid * 3 + 0];
                    const float gc = guideGrid[gid * 3 + 1];
                    const float bc = guideGrid[gid * 3 + 2];

                    float zSum = 0.0f;
                    float wSum = 0.0f;
                    for (int dy = -rad; dy <= rad; ++dy) {
                        const int yy = y + dy;
                        if (yy < 0 || yy >= gridH) continue;
                        for (int dx = -rad; dx <= rad; ++dx) {
                            const int xx = x + dx;
                            if (xx < 0 || xx >= gridW) continue;
                            const size_t nid = static_cast<size_t>(yy) * gridW + xx;
                            const float zn = zAligned[nid];
                            if (std::max(zc, zn) > std::min(zc, zn) * 1.10f) {
                                continue;
                            }
                            const float dr = guideGrid[nid * 3 + 0] - rc;
                            const float dg = guideGrid[nid * 3 + 1] - gc;
                            const float db = guideGrid[nid * 3 + 2] - bc;
                            const float dc2 = dr * dr + dg * dg + db * db;
                            const float w = wSpatial[dy + 2][dx + 2] * std::exp(-dc2 * kInvTwoSigmaC2);
                            zSum += zn * w;
                            wSum += w;
                        }
                    }
                    zBilaDst[gid] = (wSum > 1e-6f) ? (zSum / wSum) : zc;
                }
            }
            zAligned.swap(zBilaDst);
        }
    }
    zMed1.clear();
    zMed1.shrink_to_fit();

    // 3) Smooth cliff alpha map (cliff0 -> 0, cliff1 -> 150, interior -> 255) smoothed 2x with 3x3 box blur.
    // Exact original version-C parameters (1.12f cliff ratio) for clean, zero-stretching, zero-jagged edges
    // on both full-space 3DGS HD meshes and volumetric relief cards.
    std::vector<uint8_t> cliff0(gridCount, 0);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            const size_t gid = static_cast<size_t>(y) * gridW + x;
            const float z = zAligned[gid];
            bool isCliff = false;
            for (int dy = -1; dy <= 1 && !isCliff; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const float* rowPtr = zAligned.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    if (dx == 0 && dy == 0) continue;
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    const float zn = rowPtr[xx];
                    if (std::max(z, zn) > std::min(z, zn) * 1.08f) {
                        isCliff = true;
                        break;
                    }
                }
            }
            cliff0[gid] = isCliff ? 1 : 0;
        }
    }

    std::vector<uint8_t> cliff1(gridCount, 0);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            uint8_t hit = 0;
            for (int dy = -1; dy <= 1 && !hit; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const uint8_t* rowPtr = cliff0.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    if (rowPtr[xx]) {
                        hit = 1;
                        break;
                    }
                }
            }
            cliff1[static_cast<size_t>(y) * gridW + x] = hit;
        }
    }

    std::vector<uint8_t> rawAlpha(gridCount, 255);
    for (size_t i = 0; i < gridCount; ++i) {
        if (cliff0[i]) {
            rawAlpha[i] = 0;
        } else if (cliff1[i]) {
            rawAlpha[i] = 150;
        }
    }
    cliff0.clear();
    cliff0.shrink_to_fit();
    cliff1.clear();
    cliff1.shrink_to_fit();

    outSmoothAlpha = std::move(rawAlpha);
    std::vector<uint8_t> alphaDst(gridCount, 255);
    for (int pass = 0; pass < 2; ++pass) {
        for (int y = 0; y < gridH; ++y) {
            for (int x = 0; x < gridW; ++x) {
                int sum = 0;
                int cnt = 0;
                for (int dy = -1; dy <= 1; ++dy) {
                    const int yy = y + dy;
                    if (yy < 0 || yy >= gridH) continue;
                    const uint8_t* rowPtr = outSmoothAlpha.data() + static_cast<size_t>(yy) * gridW;
                    for (int dx = -1; dx <= 1; ++dx) {
                        const int xx = x + dx;
                        if (xx < 0 || xx >= gridW) continue;
                        sum += rowPtr[xx];
                        ++cnt;
                    }
                }
                alphaDst[static_cast<size_t>(y) * gridW + x] =
                    static_cast<uint8_t>(std::clamp(sum / std::max(1, cnt), 0, 255));
            }
        }
        outSmoothAlpha.swap(alphaDst);
    }

    outZAligned = std::move(zAligned);
    return true;
}

static void sortTrianglesBackToFront(
    const std::vector<float>& vertData,
    const std::vector<int32_t>& indices,
    std::vector<int32_t>& sortedIndices) {

    const size_t triCount = indices.size() / 3;
    std::vector<std::pair<float, size_t>> triOrder;
    triOrder.reserve(triCount);
    for (size_t t = 0; t < triCount; ++t) {
        const int32_t ia = indices[t * 3 + 0];
        const int32_t ib = indices[t * 3 + 1];
        const int32_t ic = indices[t * 3 + 2];
        const float zSumTri = vertData[static_cast<size_t>(ia) * 5 + 2] +
                              vertData[static_cast<size_t>(ib) * 5 + 2] +
                              vertData[static_cast<size_t>(ic) * 5 + 2];
        triOrder.emplace_back(zSumTri * (1.0f / 3.0f), t);
    }
    std::sort(triOrder.begin(), triOrder.end(),
              [](const auto& a, const auto& b) { return a.first > b.first; });

    sortedIndices.resize(indices.size());
    for (size_t t = 0; t < triCount; ++t) {
        const size_t srcT = triOrder[t].second;
        sortedIndices[t * 3 + 0] = indices[srcT * 3 + 0];
        sortedIndices[t * 3 + 1] = indices[srcT * 3 + 1];
        sortedIndices[t * 3 + 2] = indices[srcT * 3 + 2];
    }
}

static bool computeProjectiveMesh(
    const char* basePath,
    int maxGridSide,
    const uint8_t* guideRawPtr,
    int guideW,
    int guideH,
    std::vector<float>& vertData,
    std::vector<int32_t>& sortedIndices,
    std::vector<uint8_t>& smoothAlpha,
    int& outGridW,
    int& outGridH,
    int& outBaseN) {

    if (!basePath || !guideRawPtr || guideW <= 4 || guideH <= 4) {
        LOGE("computeProjectiveMesh: invalid args");
        return false;
    }

    std::vector<float> zAligned;
    float fPx = 0.0f;
    uint32_t origW = 0, origH = 0;
    if (!buildAlignedDepthAndAlphaGrid(
            basePath, maxGridSide, guideRawPtr, guideW, guideH,
            zAligned, smoothAlpha, outGridW, outGridH, fPx, origW, origH, outBaseN)) {
        return false;
    }

    const int gridW = outGridW;
    const int gridH = outGridH;
    const size_t gridCount = static_cast<size_t>(gridW) * gridH;

    // 4) Emit all vertices inside [0.022f, 0.978f] at zMesh = zAligned * 0.985f (no vertex deletion).
    std::vector<int32_t> gridToVertIdx(gridCount, -1);
    vertData.clear();
    vertData.reserve(gridCount * 5);

    const float invFpxOrigW = static_cast<float>(origW) / fPx;
    const float invFpxOrigH = static_cast<float>(origH) / fPx;
    int vertCount = 0;

    for (int y = 0; y < gridH; ++y) {
        const float vNorm = (static_cast<float>(y) + 0.5f) / static_cast<float>(gridH);
        if (vNorm < 0.022f || vNorm > 0.978f) continue;

        for (int x = 0; x < gridW; ++x) {
            const size_t gid = static_cast<size_t>(y) * gridW + x;
            const float z = zAligned[gid];
            if (z >= 1e8f || z <= 0.05f) continue;

            const float uNorm = (static_cast<float>(x) + 0.5f) / static_cast<float>(gridW);
            if (uNorm < 0.022f || uNorm > 0.978f) continue;

            const float zMesh = z * 0.985f;
            const float px = (uNorm - 0.5f) * invFpxOrigW * zMesh;
            const float py = (vNorm - 0.5f) * invFpxOrigH * zMesh;

            gridToVertIdx[gid] = vertCount++;
            vertData.push_back(px);
            vertData.push_back(py);
            vertData.push_back(zMesh);
            vertData.push_back(uNorm);
            vertData.push_back(vNorm);
        }
    }

    std::vector<int32_t> indices;
    indices.reserve(gridCount * 6);
    auto emitTri = [&](int32_t a, float za, int32_t b, float zb, int32_t c, float zc) {
        if (a < 0 || b < 0 || c < 0) return;
        const float zMin = std::min({za, zb, zc});
        const float zMax = std::max({za, zb, zc});
        if (zMax > zMin * 1.08f) return;
        // Front-facing CCW in splatFlip-rotated viewer space (normal -> -Z_local = +Z_world toward viewer).
        indices.push_back(a);
        indices.push_back(c);
        indices.push_back(b);
    };

    for (int y = 0; y < gridH - 1; ++y) {
        const size_t r0 = static_cast<size_t>(y) * gridW;
        const size_t r1 = static_cast<size_t>(y + 1) * gridW;
        for (int x = 0; x < gridW - 1; ++x) {
            const int32_t i00 = gridToVertIdx[r0 + x];
            const int32_t i10 = gridToVertIdx[r0 + x + 1];
            const int32_t i01 = gridToVertIdx[r1 + x];
            const int32_t i11 = gridToVertIdx[r1 + x + 1];
            const int validCnt = (i00 >= 0 ? 1 : 0) + (i10 >= 0 ? 1 : 0) +
                                 (i01 >= 0 ? 1 : 0) + (i11 >= 0 ? 1 : 0);
            if (validCnt < 3) continue;

            const float z00 = zAligned[r0 + x];
            const float z10 = zAligned[r0 + x + 1];
            const float z01 = zAligned[r1 + x];
            const float z11 = zAligned[r1 + x + 1];

            if (validCnt == 4) {
                if (std::fabs(z00 - z11) <= std::fabs(z10 - z01)) {
                    emitTri(i00, z00, i10, z10, i11, z11);
                    emitTri(i00, z00, i11, z11, i01, z01);
                } else {
                    emitTri(i00, z00, i10, z10, i01, z01);
                    emitTri(i10, z10, i11, z11, i01, z01);
                }
            } else if (i00 < 0) {
                emitTri(i10, z10, i11, z11, i01, z01);
            } else if (i10 < 0) {
                emitTri(i00, z00, i11, z11, i01, z01);
            } else if (i01 < 0) {
                emitTri(i00, z00, i10, z10, i11, z11);
            } else {
                emitTri(i00, z00, i10, z10, i01, z01);
            }
        }
    }

    if (vertCount == 0 || indices.empty()) {
        LOGE("computeProjectiveMesh: empty mesh (verts=%d, idx=%zu)", vertCount, indices.size());
        return false;
    }

    sortTrianglesBackToFront(vertData, indices, sortedIndices);
    return true;
}

static bool computeAdaptiveVolumetricMesh(
    const char* basePath,
    int maxTriangles,
    float foregroundKeepRatio,
    const uint8_t* guideRawPtr,
    int guideW,
    int guideH,
    std::vector<float>& vertData,
    std::vector<int32_t>& sortedIndices,
    std::vector<uint8_t>& smoothAlpha,
    int& outGridW,
    int& outGridH,
    int& outBaseN) {

    const int budgetTris = std::clamp(maxTriangles, 4000, 120000);
    std::vector<float> zAligned;
    float fPx = 0.0f;
    uint32_t origW = 0, origH = 0;
    if (!buildAlignedDepthAndAlphaGrid(
            basePath, 512, guideRawPtr, guideW, guideH,
            zAligned, smoothAlpha, outGridW, outGridH, fPx, origW, origH, outBaseN, true)) {
        return false;
    }

    const int gridW = outGridW;
    const int gridH = outGridH;
    const size_t gridCount = static_cast<size_t>(gridW) * gridH;
    const bool filterForeground = (foregroundKeepRatio < 0.99f);
    float zCutoff = 1e9f;
    if (filterForeground) {
        const float keep = std::clamp(foregroundKeepRatio, 0.20f, 0.95f);
        std::vector<float> zSamples;
        zSamples.reserve(zAligned.size());
        for (float zv : zAligned) {
            if (zv > 0.05f && zv < 1e7f) {
                zSamples.push_back(zv);
            }
        }
        if (zSamples.size() > 32) {
            const size_t kIdx = std::min(
                zSamples.size() - 1,
                static_cast<size_t>(std::lround(keep * static_cast<float>(zSamples.size() - 1))));
            std::nth_element(zSamples.begin(), zSamples.begin() + kIdx, zSamples.end());
            zCutoff = zSamples[kIdx];
        }
    }

    const int cellCols = std::max(16, ((gridW + 8) / 16) * 16);
    const int cellRows = std::max(16, ((gridH + 8) / 16) * 16);
    const int vCols = cellCols + 1;
    const int vRows = cellRows + 1;
    const size_t vCount = static_cast<size_t>(vCols) * vRows;

    std::vector<float> vU(vCount);
    std::vector<float> vV(vCount);
    std::vector<float> vZ(vCount);
    for (int vy = 0; vy < vRows; ++vy) {
        const float vNorm = static_cast<float>(vy) / static_cast<float>(cellRows);
        const int gy = std::clamp(static_cast<int>(std::lround(vNorm * static_cast<float>(gridH) - 0.5f)), 0, gridH - 1);
        for (int vx = 0; vx < vCols; ++vx) {
            const float uNorm = static_cast<float>(vx) / static_cast<float>(cellCols);
            const int gx = std::clamp(static_cast<int>(std::lround(uNorm * static_cast<float>(gridW) - 0.5f)), 0, gridW - 1);
            const size_t vid = static_cast<size_t>(vy) * vCols + vx;
            float z = zAligned[static_cast<size_t>(gy) * gridW + gx];
            if (z >= 1e8f || z <= 0.05f) z = 2.0f;
            vU[vid] = uNorm;
            vV[vid] = vNorm;
            vZ[vid] = z;
        }
    }

    std::vector<float> validZs;
    validZs.reserve(vCount / 2);
    for (size_t vid = 0; vid < vCount; ++vid) {
        const float zv = vZ[vid];
        if (zv > 0.05f && zv < 1e7f && (!filterForeground || zv <= zCutoff * 1.02f)) {
            validZs.push_back(zv);
        }
    }
    float zNear = 1.0f;
    float zFg = 1.5f;
    if (validZs.size() > 32) {
        const size_t iNear = (validZs.size() * 2) / 100;
        const size_t iFg = std::min(validZs.size() - 1, (validZs.size() * 20) / 100);
        std::nth_element(validZs.begin(), validZs.begin() + iNear, validZs.end());
        zNear = validZs[iNear];
        std::nth_element(validZs.begin() + iNear, validZs.begin() + iFg, validZs.end());
        zFg = std::max(validZs[iFg], zNear);
    }

    const float maxOrigDim = static_cast<float>(std::max(origW, origH));
    const float spanFg = std::max(0.25f, zFg * (maxOrigDim / std::max(1.0f, fPx)));
    constexpr float kFgGain = 1.15f;
    constexpr float kULin = 0.30f;
    constexpr float kA = kFgGain * kULin; // 0.345f uncompressed spherical foreground zone
    constexpr float kB = 0.205f;          // C1 soft-knee background compression -> max 0.55f
    constexpr float kMaxDepth = kA + kB;  // 0.55f
    auto mapZToPz = [&](float zv) -> float {
        const float safeZ = (zv > 0.05f && zv < 1e7f) ? zv : zFg;
        const float u = std::max(0.0f, (safeZ - zNear) / spanFg);
        if (u <= kULin) {
            return kFgGain * u;
        }
        const float du = kFgGain * (u - kULin);
        return kA + kB * (du / (kB + du));
    };

    std::vector<float> vPz(vCount);
    std::vector<float> vFgWeight(vCount);
    for (size_t vid = 0; vid < vCount; ++vid) {
        const float pz = mapZToPz(vZ[vid]);
        vPz[vid] = pz;
        vFgWeight[vid] = std::clamp(1.0f - pz / kMaxDepth, 0.0f, 1.0f);
    }

    // Rebuild smoothAlpha in rendered Pz space so slanted background walls/floors never get holes.
    std::vector<float> gridPz(gridCount);
    for (size_t i = 0; i < gridCount; ++i) {
        gridPz[i] = mapZToPz(zAligned[i]);
    }
    std::vector<uint8_t> cliff0(gridCount, 0);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            const size_t gid = static_cast<size_t>(y) * gridW + x;
            const float pzc = gridPz[gid];
            bool isCliff = false;
            for (int dy = -1; dy <= 1 && !isCliff; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const float* rowPtr = gridPz.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    if (dx == 0 && dy == 0) continue;
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    if (std::fabs(pzc - rowPtr[xx]) > 0.075f) {
                        isCliff = true;
                        break;
                    }
                }
            }
            cliff0[gid] = isCliff ? 1 : 0;
        }
    }
    std::vector<uint8_t> cliff1(gridCount, 0);
    for (int y = 0; y < gridH; ++y) {
        for (int x = 0; x < gridW; ++x) {
            uint8_t hit = 0;
            for (int dy = -1; dy <= 1 && !hit; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= gridH) continue;
                const uint8_t* rowPtr = cliff0.data() + static_cast<size_t>(yy) * gridW;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int xx = x + dx;
                    if (xx < 0 || xx >= gridW) continue;
                    if (rowPtr[xx]) {
                        hit = 1;
                        break;
                    }
                }
            }
            cliff1[static_cast<size_t>(y) * gridW + x] = hit;
        }
    }
    std::vector<uint8_t> rawAlpha(gridCount, 255);
    for (size_t i = 0; i < gridCount; ++i) {
        if (cliff0[i]) {
            rawAlpha[i] = 0;
        } else if (cliff1[i]) {
            rawAlpha[i] = 160;
        }
    }
    smoothAlpha = std::move(rawAlpha);
    std::vector<uint8_t> alphaDst(gridCount, 255);
    for (int pass = 0; pass < 2; ++pass) {
        for (int y = 0; y < gridH; ++y) {
            for (int x = 0; x < gridW; ++x) {
                int sum = 0;
                int cnt = 0;
                for (int dy = -1; dy <= 1; ++dy) {
                    const int yy = y + dy;
                    if (yy < 0 || yy >= gridH) continue;
                    const uint8_t* rowPtr = smoothAlpha.data() + static_cast<size_t>(yy) * gridW;
                    for (int dx = -1; dx <= 1; ++dx) {
                        const int xx = x + dx;
                        if (xx < 0 || xx >= gridW) continue;
                        sum += static_cast<int>(rowPtr[xx]);
                        ++cnt;
                    }
                }
                alphaDst[static_cast<size_t>(y) * gridW + x] =
                    static_cast<uint8_t>(std::clamp((cnt > 0) ? ((sum + cnt / 2) / cnt) : 255, 0, 255));
            }
        }
        smoothAlpha.swap(alphaDst);
    }
    if (filterForeground && zCutoff < 1e8f) {
        const float zFadeStart = zCutoff * 0.90f;
        const float zFadeEnd = zCutoff * 1.01f;
        const float invFadeSpan = 1.0f / std::max(1e-4f, zFadeEnd - zFadeStart);
        for (size_t i = 0; i < gridCount; ++i) {
            const float zv = zAligned[i];
            if (zv >= zFadeEnd) {
                smoothAlpha[i] = 0;
            } else if (zv > zFadeStart) {
                const float t = std::clamp((zv - zFadeStart) * invFadeSpan, 0.0f, 1.0f);
                const float fade = 1.0f - t * t * (3.0f - 2.0f * t);
                smoothAlpha[i] = static_cast<uint8_t>(std::clamp(
                    static_cast<int>(std::lround(static_cast<float>(smoothAlpha[i]) * fade)), 0, 255));
            }
        }
    }

    struct QuadCand {
        float score;
        int x0;
        int y0;
        uint8_t level;
        bool operator<(const QuadCand& o) const {
            return score < o.score;
        }
    };

    auto scoreBlock = [&](int x0, int y0, int s) -> float {
        if (s <= 1) return 0.0f;
        const size_t i00 = static_cast<size_t>(y0) * vCols + x0;
        const size_t i10 = static_cast<size_t>(y0) * vCols + (x0 + s);
        const size_t i01 = static_cast<size_t>(y0 + s) * vCols + x0;
        const size_t i11 = static_cast<size_t>(y0 + s) * vCols + (x0 + s);
        const float p00 = vPz[i00];
        const float p10 = vPz[i10];
        const float p01 = vPz[i01];
        const float p11 = vPz[i11];
        const float invS = 1.0f / static_cast<float>(s);

        float maxErr = 0.0f;
        float pzMin = 1e9f;
        float pzMax = -1e9f;
        float zMin = 1e9f;
        for (int y = y0; y <= y0 + s; ++y) {
            const float ty = static_cast<float>(y - y0) * invS;
            const size_t rowBase = static_cast<size_t>(y) * vCols;
            for (int x = x0; x <= x0 + s; ++x) {
                const float tx = static_cast<float>(x - x0) * invS;
                const float pTop = p00 + (p10 - p00) * tx;
                const float pBot = p01 + (p11 - p01) * tx;
                const float pEst = pTop + (pBot - pTop) * ty;
                const float pzv = vPz[rowBase + x];
                const float err = std::fabs(pzv - pEst);
                if (err > maxErr) maxErr = err;
                if (pzv < pzMin) pzMin = pzv;
                if (pzv > pzMax) pzMax = pzv;
                const float zv = vZ[rowBase + x];
                if (zv < zMin) zMin = zv;
            }
        }
        if (filterForeground && zMin > zCutoff * 1.04f) return 0.0f;
        const bool isTrueCliff = (pzMax - pzMin) > 0.068f;
        const float avgFg = 0.25f * (vFgWeight[i00] + vFgWeight[i10] + vFgWeight[i01] + vFgWeight[i11]);
        const float fgPriority = 0.10f + 3.0f * avgFg * avgFg;
        if (isTrueCliff) {
            return (maxErr * fgPriority + 0.12f) * static_cast<float>(s);
        }
        if (maxErr < 0.0012f) return 0.0f;
        return (maxErr * fgPriority) * static_cast<float>(s);
    };

    const int initLeaves = (cellCols / 16) * (cellRows / 16);
    int targetLeaves = std::max(initLeaves, static_cast<int>(static_cast<float>(budgetTris) * 0.37f));

    std::vector<int32_t> rawGridIndices;
    std::vector<uint8_t> cellLevel(static_cast<size_t>(cellCols) * cellRows, 0);

    for (int attempt = 0; attempt < 4; ++attempt) {
        std::fill(cellLevel.begin(), cellLevel.end(), 0);
        rawGridIndices.clear();
        rawGridIndices.reserve(static_cast<size_t>(budgetTris) * 3);

        int activeLeaves = initLeaves;
        std::priority_queue<QuadCand> pq;
        for (int y0 = 0; y0 < cellRows; y0 += 16) {
            for (int x0 = 0; x0 < cellCols; x0 += 16) {
                const float sc = scoreBlock(x0, y0, 16);
                if (sc > 0.0f) pq.push(QuadCand{sc, x0, y0, 0});
            }
        }

        auto splitLeafAndBalance = [&](auto& self, int x, int y, uint8_t L) -> void {
            if (L >= 4) return;
            const int s = 16 >> L;
            const int x0 = x & ~(s - 1);
            const int y0 = y & ~(s - 1);
            if (cellLevel[static_cast<size_t>(y0) * cellCols + x0] != L) return;

            if (L > 0) {
                const int nx[4] = { x0 - s, x0 + s, x0, x0 };
                const int ny[4] = { y0, y0, y0 - s, y0 + s };
                for (int d = 0; d < 4; ++d) {
                    if (nx[d] < 0 || nx[d] >= cellCols || ny[d] < 0 || ny[d] >= cellRows) continue;
                    const uint8_t nL = cellLevel[static_cast<size_t>(ny[d]) * cellCols + nx[d]];
                    if (nL < L) {
                        self(self, nx[d], ny[d], nL);
                    }
                }
            }
            if (cellLevel[static_cast<size_t>(y0) * cellCols + x0] != L) return;

            const uint8_t childL = static_cast<uint8_t>(L + 1);
            for (int yy = y0; yy < y0 + s; ++yy) {
                std::fill_n(cellLevel.data() + static_cast<size_t>(yy) * cellCols + x0, s, childL);
            }
            activeLeaves += 3;

            const int half = s >> 1;
            if (childL < 4 && activeLeaves + 12 <= targetLeaves) {
                const int cx[4] = { x0, x0 + half, x0, x0 + half };
                const int cy[4] = { y0, y0, y0 + half, y0 + half };
                for (int c = 0; c < 4; ++c) {
                    const float sc = scoreBlock(cx[c], cy[c], half);
                    if (sc > 0.0f) pq.push(QuadCand{sc, cx[c], cy[c], childL});
                }
            }
        };

        while (!pq.empty() && activeLeaves < targetLeaves) {
            const QuadCand cand = pq.top();
            pq.pop();
            if (cellLevel[static_cast<size_t>(cand.y0) * cellCols + cand.x0] != cand.level) continue;
            splitLeafAndBalance(splitLeafAndBalance, cand.x0, cand.y0, cand.level);
        }

        auto emitGridTri = [&](int32_t va, int32_t vb, int32_t vc, int cellSize) {
            if (filterForeground) {
                const float zMax = std::max({vZ[va], vZ[vb], vZ[vc]});
                if (zMax > zCutoff * 1.02f) return;
            }
            if (cellSize <= 2) {
                const float pzMin = std::min({vPz[va], vPz[vb], vPz[vc]});
                const float pzMax = std::max({vPz[va], vPz[vb], vPz[vc]});
                if ((pzMax - pzMin) > 0.068f) return;
            }
            rawGridIndices.push_back(va);
            rawGridIndices.push_back(vc);
            rawGridIndices.push_back(vb);
        };

        auto vIdx = [&](int vx, int vy) -> int32_t {
            return static_cast<int32_t>(static_cast<size_t>(vy) * vCols + vx);
        };

        for (int y = 0; y < cellRows; ++y) {
            for (int x = 0; x < cellCols; ++x) {
                const uint8_t L = cellLevel[static_cast<size_t>(y) * cellCols + x];
                const int s = 16 >> L;
                if ((x & (s - 1)) != 0 || (y & (s - 1)) != 0) continue;

                const int32_t i00 = vIdx(x, y);
                const int32_t i10 = vIdx(x + s, y);
                const int32_t i11 = vIdx(x + s, y + s);
                const int32_t i01 = vIdx(x, y + s);

                if (s == 1) {
                    if (std::fabs(vPz[i00] - vPz[i11]) <= std::fabs(vPz[i10] - vPz[i01])) {
                        emitGridTri(i00, i10, i11, 1);
                        emitGridTri(i00, i11, i01, 1);
                    } else {
                        emitGridTri(i00, i10, i01, 1);
                        emitGridTri(i10, i11, i01, 1);
                    }
                    continue;
                }

                const int mid = s >> 1;
                const bool splitTop = (y > 0) && (cellLevel[static_cast<size_t>(y - 1) * cellCols + x] > L);
                const bool splitRight = (x + s < cellCols) && (cellLevel[static_cast<size_t>(y) * cellCols + (x + s)] > L);
                const bool splitBottom = (y + s < cellRows) && (cellLevel[static_cast<size_t>(y + s) * cellCols + x] > L);
                const bool splitLeft = (x > 0) && (cellLevel[static_cast<size_t>(y) * cellCols + (x - 1)] > L);

                if (!splitTop && !splitRight && !splitBottom && !splitLeft) {
                    if (std::fabs(vPz[i00] - vPz[i11]) <= std::fabs(vPz[i10] - vPz[i01])) {
                        emitGridTri(i00, i10, i11, s);
                        emitGridTri(i00, i11, i01, s);
                    } else {
                        emitGridTri(i00, i10, i01, s);
                        emitGridTri(i10, i11, i01, s);
                    }
                } else {
                    int32_t ring[8];
                    int m = 0;
                    ring[m++] = i00;
                    if (splitTop) ring[m++] = vIdx(x + mid, y);
                    ring[m++] = i10;
                    if (splitRight) ring[m++] = vIdx(x + s, y + mid);
                    ring[m++] = i11;
                    if (splitBottom) ring[m++] = vIdx(x + mid, y + s);
                    ring[m++] = i01;
                    if (splitLeft) ring[m++] = vIdx(x, y + mid);

                    const int32_t ic = vIdx(x + mid, y + mid);
                    for (int k = 0; k < m; ++k) {
                        emitGridTri(ic, ring[k], ring[(k + 1) % m], s);
                    }
                }
            }
        }

        const int builtTris = static_cast<int>(rawGridIndices.size() / 3);
        if (builtTris <= budgetTris) {
            break;
        }
        targetLeaves = std::max(initLeaves, static_cast<int>(
            static_cast<float>(targetLeaves) * (static_cast<float>(budgetTris) * 0.88f / static_cast<float>(builtTris))));
    }

    if (static_cast<int>(rawGridIndices.size() / 3) > budgetTris) {
        rawGridIndices.resize(static_cast<size_t>(budgetTris) * 3);
    }
    if (rawGridIndices.empty()) {
        LOGE("computeAdaptiveVolumetricMesh: empty mesh");
        return false;
    }

    // Compact referenced vertices and compute orthographic aspect-preserving relief positions.
    std::vector<int32_t> remap(vCount, -1);
    vertData.clear();
    vertData.reserve(std::min(vCount, rawGridIndices.size()) * 5);

    const float aspect = (origH > 0)
        ? std::clamp(static_cast<float>(origW) / static_cast<float>(origH), 0.35f, 3.0f)
        : 1.0f;
    const float frameW = (aspect >= 1.0f) ? 1.0f : aspect;
    const float frameH = (aspect >= 1.0f) ? (1.0f / aspect) : 1.0f;

    std::vector<int32_t> compactIndices(rawGridIndices.size());
    int32_t nextCompactId = 0;

    for (size_t i = 0; i < rawGridIndices.size(); ++i) {
        const int32_t gid = rawGridIndices[i];
        int32_t cid = remap[gid];
        if (cid < 0) {
            cid = nextCompactId++;
            remap[gid] = cid;
            const float uNorm = vU[gid];
            const float vNorm = vV[gid];
            const float px = (uNorm - 0.5f) * frameW;
            const float py = (vNorm - 0.5f) * frameH;
            const float pz = vPz[gid];
            vertData.push_back(px);
            vertData.push_back(py);
            vertData.push_back(pz);
            vertData.push_back(uNorm);
            vertData.push_back(vNorm);
        }
        compactIndices[i] = cid;
    }

    sortTrianglesBackToFront(vertData, compactIndices, sortedIndices);
    return true;
}

static bool writeProjectiveMeshGlb(
    const char* outGlbPath,
    const std::vector<float>& vertData,
    const std::vector<int32_t>& sortedIndices) {

    if (!outGlbPath || vertData.empty() || sortedIndices.empty()) return false;
    const size_t vertCount = vertData.size() / 5;
    const size_t idxCount = sortedIndices.size();
    if (vertCount == 0 || idxCount == 0) return false;

    std::vector<float> positions(vertCount * 3);
    std::vector<float> uvs(vertCount * 2);
    float minX = 1e9f, minY = 1e9f, minZ = 1e9f;
    float maxX = -1e9f, maxY = -1e9f, maxZ = -1e9f;
    for (size_t i = 0; i < vertCount; ++i) {
        const float px = vertData[i * 5 + 0];
        const float py = vertData[i * 5 + 1];
        const float pz = vertData[i * 5 + 2];
        const float u = vertData[i * 5 + 3];
        const float v = vertData[i * 5 + 4];
        positions[i * 3 + 0] = px;
        positions[i * 3 + 1] = py;
        positions[i * 3 + 2] = pz;
        uvs[i * 2 + 0] = u;
        uvs[i * 2 + 1] = v;
        if (px < minX) minX = px;
        if (px > maxX) maxX = px;
        if (py < minY) minY = py;
        if (py > maxY) maxY = py;
        if (pz < minZ) minZ = pz;
        if (pz > maxZ) maxZ = pz;
    }

    std::vector<uint32_t> idxU32(idxCount);
    for (size_t i = 0; i < idxCount; ++i) {
        idxU32[i] = static_cast<uint32_t>(sortedIndices[i]);
    }

    const uint32_t posBytes = static_cast<uint32_t>(positions.size() * sizeof(float));
    const uint32_t uvBytes = static_cast<uint32_t>(uvs.size() * sizeof(float));
    const uint32_t idxBytes = static_cast<uint32_t>(idxU32.size() * sizeof(uint32_t));
    const uint32_t uvOffset = posBytes;
    const uint32_t idxOffset = posBytes + uvBytes;
    const uint32_t binLenRaw = posBytes + uvBytes + idxBytes;
    const uint32_t binPad = (4U - (binLenRaw & 3U)) & 3U;
    const uint32_t binLen = binLenRaw + binPad;

    char jsonBuf[1024];
    const int jsonRawLen = std::snprintf(
        jsonBuf,
        sizeof(jsonBuf),
        "{\"asset\":{\"version\":\"2.0\"},\"scene\":0,\"scenes\":[{\"nodes\":[0]}],"
        "\"nodes\":[{\"mesh\":0}],\"meshes\":[{\"name\":\"ProjectiveMesh\","
        "\"primitives\":[{\"attributes\":{\"POSITION\":0,\"TEXCOORD_0\":1},\"indices\":2,\"mode\":4}]}],"
        "\"buffers\":[{\"byteLength\":%u}],"
        "\"bufferViews\":[{\"buffer\":0,\"byteOffset\":0,\"byteLength\":%u,\"target\":34962},"
        "{\"buffer\":0,\"byteOffset\":%u,\"byteLength\":%u,\"target\":34962},"
        "{\"buffer\":0,\"byteOffset\":%u,\"byteLength\":%u,\"target\":34963}],"
        "\"accessors\":[{\"bufferView\":0,\"componentType\":5126,\"count\":%zu,\"type\":\"VEC3\","
        "\"min\":[%.9g,%.9g,%.9g],\"max\":[%.9g,%.9g,%.9g]},"
        "{\"bufferView\":1,\"componentType\":5126,\"count\":%zu,\"type\":\"VEC2\"},"
        "{\"bufferView\":2,\"componentType\":5125,\"count\":%zu,\"type\":\"SCALAR\"}]}",
        binLen,
        posBytes,
        uvOffset, uvBytes,
        idxOffset, idxBytes,
        vertCount,
        static_cast<double>(minX), static_cast<double>(minY), static_cast<double>(minZ),
        static_cast<double>(maxX), static_cast<double>(maxY), static_cast<double>(maxZ),
        vertCount,
        idxCount);
    if (jsonRawLen <= 0 || static_cast<size_t>(jsonRawLen) >= sizeof(jsonBuf)) {
        LOGE("writeProjectiveMeshGlb: JSON formatting overflow (%d)", jsonRawLen);
        return false;
    }

    std::string jsonStr(jsonBuf, static_cast<size_t>(jsonRawLen));
    while ((jsonStr.size() & 3U) != 0U) {
        jsonStr.push_back(' ');
    }
    const uint32_t jsonChunkLen = static_cast<uint32_t>(jsonStr.size());
    const uint32_t totalLength = 12U + 8U + jsonChunkLen + 8U + binLen;

    const std::string tmpPath = std::string(outGlbPath) + ".tmp";
    FILE* fp = std::fopen(tmpPath.c_str(), "wb");
    if (!fp) {
        LOGE("writeProjectiveMeshGlb: failed to open %s", tmpPath.c_str());
        return false;
    }

    const uint32_t header[3] = { 0x46546C67U, 2U, totalLength };
    const uint32_t jsonChunkHdr[2] = { jsonChunkLen, 0x4E4F534AU };
    const uint32_t binChunkHdr[2] = { binLen, 0x004E4942U };
    const uint8_t zeroPad[4] = { 0, 0, 0, 0 };

    bool ok = true;
    ok = ok && (std::fwrite(header, sizeof(uint32_t), 3, fp) == 3);
    ok = ok && (std::fwrite(jsonChunkHdr, sizeof(uint32_t), 2, fp) == 2);
    ok = ok && (std::fwrite(jsonStr.data(), 1, jsonChunkLen, fp) == jsonChunkLen);
    ok = ok && (std::fwrite(binChunkHdr, sizeof(uint32_t), 2, fp) == 2);
    ok = ok && (std::fwrite(positions.data(), 1, posBytes, fp) == posBytes);
    ok = ok && (std::fwrite(uvs.data(), 1, uvBytes, fp) == uvBytes);
    ok = ok && (std::fwrite(idxU32.data(), 1, idxBytes, fp) == idxBytes);
    if (binPad > 0) {
        ok = ok && (std::fwrite(zeroPad, 1, binPad, fp) == binPad);
    }
    ok = ok && (std::fflush(fp) == 0);
    if (std::fclose(fp) != 0) ok = false;

    if (!ok) {
        std::remove(tmpPath.c_str());
        LOGE("writeProjectiveMeshGlb: write error for %s", outGlbPath);
        return false;
    }
    if (std::rename(tmpPath.c_str(), outGlbPath) != 0) {
        std::remove(tmpPath.c_str());
        LOGE("writeProjectiveMeshGlb: rename failed for %s", outGlbPath);
        return false;
    }
    return true;
}

static bool writeAlphaMapFile(
    const char* outAlphaPath,
    int gridW,
    int gridH,
    const std::vector<uint8_t>& smoothAlpha) {

    if (!outAlphaPath || gridW <= 0 || gridH <= 0) return false;
    const size_t expectedSize = static_cast<size_t>(gridW) * static_cast<size_t>(gridH);
    if (smoothAlpha.size() < expectedSize) return false;

    const std::string tmpPath = std::string(outAlphaPath) + ".tmp";
    FILE* fp = std::fopen(tmpPath.c_str(), "wb");
    if (!fp) {
        LOGE("writeAlphaMapFile: failed to open %s", tmpPath.c_str());
        return false;
    }

    const int32_t dims[2] = { static_cast<int32_t>(gridW), static_cast<int32_t>(gridH) };
    bool ok = true;
    ok = ok && (std::fwrite(dims, sizeof(int32_t), 2, fp) == 2);
    ok = ok && (std::fwrite(smoothAlpha.data(), 1, expectedSize, fp) == expectedSize);
    ok = ok && (std::fflush(fp) == 0);
    if (std::fclose(fp) != 0) ok = false;

    if (!ok) {
        std::remove(tmpPath.c_str());
        LOGE("writeAlphaMapFile: write error for %s", outAlphaPath);
        return false;
    }
    if (std::rename(tmpPath.c_str(), outAlphaPath) != 0) {
        std::remove(tmpPath.c_str());
        LOGE("writeAlphaMapFile: rename failed for %s", outAlphaPath);
        return false;
    }
    return true;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeBuildProjectiveMeshFromPly(
    JNIEnv* env, jobject /*thiz*/,
    jstring jBasePlyPath,
    jint jMaxGridSide,
    jbyteArray jGuideRgb,
    jint jGuideW,
    jint jGuideH) {

    const auto t0 = std::chrono::steady_clock::now();
    if (!jBasePlyPath || !jGuideRgb || jGuideW <= 4 || jGuideH <= 4) {
        LOGE("nativeBuildProjectiveMeshFromPly: invalid args");
        return nullptr;
    }

    const jsize expectedGuideBytes = static_cast<jsize>(jGuideW) * static_cast<jsize>(jGuideH) * 3;
    if (env->GetArrayLength(jGuideRgb) < expectedGuideBytes) {
        LOGE("nativeBuildProjectiveMeshFromPly: guide RGB buffer too short");
        return nullptr;
    }

    const char* basePath = env->GetStringUTFChars(jBasePlyPath, nullptr);
    if (!basePath) return nullptr;

    std::vector<uint8_t> guideRaw(static_cast<size_t>(expectedGuideBytes));
    env->GetByteArrayRegion(jGuideRgb, 0, expectedGuideBytes, reinterpret_cast<jbyte*>(guideRaw.data()));

    std::vector<float> vertData;
    std::vector<int32_t> sortedIndices;
    std::vector<uint8_t> smoothAlpha;
    int gridW = 0, gridH = 0, baseN = 0;
    const bool built = computeProjectiveMesh(
        basePath,
        static_cast<int>(jMaxGridSide),
        guideRaw.data(),
        static_cast<int>(jGuideW),
        static_cast<int>(jGuideH),
        vertData,
        sortedIndices,
        smoothAlpha,
        gridW,
        gridH,
        baseN);
    env->ReleaseStringUTFChars(jBasePlyPath, basePath);
    if (!built) {
        return nullptr;
    }

    const int vertCount = static_cast<int>(vertData.size() / 5);
    const size_t triCount = sortedIndices.size() / 3;

    jfloatArray jVerts = env->NewFloatArray(static_cast<jsize>(vertData.size()));
    jintArray jIdx = env->NewIntArray(static_cast<jsize>(sortedIndices.size()));
    jbyteArray jAlpha = env->NewByteArray(static_cast<jsize>(smoothAlpha.size()));
    jintArray jDims = env->NewIntArray(2);
    jclass objCls = env->FindClass("java/lang/Object");
    if (!jVerts || !jIdx || !jAlpha || !jDims || !objCls) {
        if (jVerts) env->DeleteLocalRef(jVerts);
        if (jIdx) env->DeleteLocalRef(jIdx);
        if (jAlpha) env->DeleteLocalRef(jAlpha);
        if (jDims) env->DeleteLocalRef(jDims);
        if (objCls) env->DeleteLocalRef(objCls);
        return nullptr;
    }

    env->SetFloatArrayRegion(jVerts, 0, static_cast<jsize>(vertData.size()), vertData.data());
    env->SetIntArrayRegion(jIdx, 0, static_cast<jsize>(sortedIndices.size()), sortedIndices.data());
    env->SetByteArrayRegion(jAlpha, 0, static_cast<jsize>(smoothAlpha.size()),
                            reinterpret_cast<const jbyte*>(smoothAlpha.data()));
    jint dimsArr[2] = { gridW, gridH };
    env->SetIntArrayRegion(jDims, 0, 2, dimsArr);

    jobjectArray result = env->NewObjectArray(4, objCls, nullptr);
    if (result) {
        env->SetObjectArrayElement(result, 0, jVerts);
        env->SetObjectArrayElement(result, 1, jIdx);
        env->SetObjectArrayElement(result, 2, jAlpha);
        env->SetObjectArrayElement(result, 3, jDims);
    }

    env->DeleteLocalRef(jVerts);
    env->DeleteLocalRef(jIdx);
    env->DeleteLocalRef(jAlpha);
    env->DeleteLocalRef(jDims);
    env->DeleteLocalRef(objCls);

    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    LOGI("PlyProjectiveMesh: base=%d -> verts=%d tris=%zu (grid=%dx%d) in %ld ms",
         baseN, vertCount, triCount, gridW, gridH, ms);

    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeBuildProjectiveMeshGlb(
    JNIEnv* env, jobject /*thiz*/,
    jstring jBasePlyPath,
    jstring jOutGlbPath,
    jstring jOutAlphaPath,
    jint jMaxGridSide,
    jbyteArray jGuideRgb,
    jint jGuideW,
    jint jGuideH) {

    const auto t0 = std::chrono::steady_clock::now();
    if (!jBasePlyPath || !jOutGlbPath || !jOutAlphaPath || !jGuideRgb || jGuideW <= 4 || jGuideH <= 4) {
        LOGE("nativeBuildProjectiveMeshGlb: invalid args");
        return JNI_FALSE;
    }

    const jsize expectedGuideBytes = static_cast<jsize>(jGuideW) * static_cast<jsize>(jGuideH) * 3;
    if (env->GetArrayLength(jGuideRgb) < expectedGuideBytes) {
        LOGE("nativeBuildProjectiveMeshGlb: guide RGB buffer too short");
        return JNI_FALSE;
    }

    const char* basePath = env->GetStringUTFChars(jBasePlyPath, nullptr);
    const char* outGlbPath = env->GetStringUTFChars(jOutGlbPath, nullptr);
    const char* outAlphaPath = env->GetStringUTFChars(jOutAlphaPath, nullptr);
    if (!basePath || !outGlbPath || !outAlphaPath) {
        if (basePath) env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        if (outGlbPath) env->ReleaseStringUTFChars(jOutGlbPath, outGlbPath);
        if (outAlphaPath) env->ReleaseStringUTFChars(jOutAlphaPath, outAlphaPath);
        return JNI_FALSE;
    }

    std::vector<uint8_t> guideRaw(static_cast<size_t>(expectedGuideBytes));
    env->GetByteArrayRegion(jGuideRgb, 0, expectedGuideBytes, reinterpret_cast<jbyte*>(guideRaw.data()));

    std::vector<float> vertData;
    std::vector<int32_t> sortedIndices;
    std::vector<uint8_t> smoothAlpha;
    int gridW = 0, gridH = 0, baseN = 0;
    const bool built = computeProjectiveMesh(
        basePath,
        static_cast<int>(jMaxGridSide),
        guideRaw.data(),
        static_cast<int>(jGuideW),
        static_cast<int>(jGuideH),
        vertData,
        sortedIndices,
        smoothAlpha,
        gridW,
        gridH,
        baseN);

    bool ok = false;
    if (built) {
        ok = writeProjectiveMeshGlb(outGlbPath, vertData, sortedIndices) &&
             writeAlphaMapFile(outAlphaPath, gridW, gridH, smoothAlpha);
    }

    struct stat st{};
    long glbKB = (ok && ::stat(outGlbPath, &st) == 0) ? static_cast<long>(st.st_size / 1024L) : 0L;

    env->ReleaseStringUTFChars(jBasePlyPath, basePath);
    env->ReleaseStringUTFChars(jOutGlbPath, outGlbPath);
    env->ReleaseStringUTFChars(jOutAlphaPath, outAlphaPath);

    if (!ok) {
        return JNI_FALSE;
    }

    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    const size_t vertCount = vertData.size() / 5;
    const size_t triCount = sortedIndices.size() / 3;
    LOGI("PlyProjectiveMeshGlb: base=%d -> verts=%zu tris=%zu glbKB=%ld (grid=%dx%d) in %ld ms",
         baseN, vertCount, triCount, glbKB, gridW, gridH, ms);

    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeBuildVolumetricMeshGlb(
    JNIEnv* env, jobject /*thiz*/,
    jstring jBasePlyPath,
    jstring jOutGlbPath,
    jstring jOutAlphaPath,
    jint jMaxTriangles,
    jfloat jForegroundKeepRatio,
    jbyteArray jGuideRgb,
    jint jGuideW,
    jint jGuideH) {

    const auto t0 = std::chrono::steady_clock::now();
    if (!jBasePlyPath || !jOutGlbPath || !jOutAlphaPath) {
        LOGE("nativeBuildVolumetricMeshGlb: invalid path args");
        return -1;
    }

    const char* basePath = env->GetStringUTFChars(jBasePlyPath, nullptr);
    const char* outGlbPath = env->GetStringUTFChars(jOutGlbPath, nullptr);
    const char* outAlphaPath = env->GetStringUTFChars(jOutAlphaPath, nullptr);
    if (!basePath || !outGlbPath || !outAlphaPath) {
        if (basePath) env->ReleaseStringUTFChars(jBasePlyPath, basePath);
        if (outGlbPath) env->ReleaseStringUTFChars(jOutGlbPath, outGlbPath);
        if (outAlphaPath) env->ReleaseStringUTFChars(jOutAlphaPath, outAlphaPath);
        return -1;
    }

    std::vector<uint8_t> guideRaw;
    int gw = 0, gh = 0;
    if (jGuideRgb != nullptr && jGuideW > 4 && jGuideH > 4) {
        const jsize expectedGuideBytes = static_cast<jsize>(jGuideW) * static_cast<jsize>(jGuideH) * 3;
        if (env->GetArrayLength(jGuideRgb) >= expectedGuideBytes) {
            guideRaw.resize(static_cast<size_t>(expectedGuideBytes));
            env->GetByteArrayRegion(jGuideRgb, 0, expectedGuideBytes, reinterpret_cast<jbyte*>(guideRaw.data()));
            gw = static_cast<int>(jGuideW);
            gh = static_cast<int>(jGuideH);
        }
    }

    std::vector<float> vertData;
    std::vector<int32_t> sortedIndices;
    std::vector<uint8_t> smoothAlpha;
    int gridW = 0, gridH = 0, baseN = 0;
    const bool built = computeAdaptiveVolumetricMesh(
        basePath,
        static_cast<int>(jMaxTriangles),
        static_cast<float>(jForegroundKeepRatio),
        guideRaw.empty() ? nullptr : guideRaw.data(),
        gw,
        gh,
        vertData,
        sortedIndices,
        smoothAlpha,
        gridW,
        gridH,
        baseN);

    bool ok = false;
    if (built) {
        ok = writeProjectiveMeshGlb(outGlbPath, vertData, sortedIndices) &&
             writeAlphaMapFile(outAlphaPath, gridW, gridH, smoothAlpha);
    }

    struct stat st{};
    long glbKB = (ok && ::stat(outGlbPath, &st) == 0) ? static_cast<long>(st.st_size / 1024L) : 0L;

    env->ReleaseStringUTFChars(jBasePlyPath, basePath);
    env->ReleaseStringUTFChars(jOutGlbPath, outGlbPath);
    env->ReleaseStringUTFChars(jOutAlphaPath, outAlphaPath);

    if (!ok) {
        return -1;
    }

    const auto t1 = std::chrono::steady_clock::now();
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    const size_t vertCount = vertData.size() / 5;
    const jint triCount = static_cast<jint>(sortedIndices.size() / 3);
    LOGI("PlyVolumetricMeshGlb: base=%d -> verts=%zu tris=%d (budget=%d) glbKB=%ld (grid=%dx%d) in %ld ms",
         baseN, vertCount, triCount, static_cast<int>(jMaxTriangles), glbKB, gridW, gridH, ms);

    return triCount;
}

extern "C" JNIEXPORT void JNICALL
Java_com_sharp_qnn_pipeline_QnnJni_nativeApplyStraightAlphaMask(
    JNIEnv* env, jobject /*thiz*/,
    jintArray jArgbPixels,
    jint jWidth,
    jint jHeight,
    jbyteArray jCliffAlphaMap,
    jint jAlphaW,
    jint jAlphaH,
    jbyteArray jOutRgbaBytes,
    jboolean jCropOuterBorder) {

    const bool cropOuter = (jCropOuterBorder != JNI_FALSE);

    const int w = static_cast<int>(jWidth);
    const int h = static_cast<int>(jHeight);
    const int alphaW = static_cast<int>(jAlphaW);
    const int alphaH = static_cast<int>(jAlphaH);
    if (!jArgbPixels || !jOutRgbaBytes || w <= 0 || h <= 0) return;

    const jsize npix = static_cast<jsize>(w) * static_cast<jsize>(h);
    if (env->GetArrayLength(jArgbPixels) < npix || env->GetArrayLength(jOutRgbaBytes) < npix * 4) {
        LOGE("nativeApplyStraightAlphaMask: array length mismatch");
        return;
    }

    const bool hasCliff = (jCliffAlphaMap != nullptr && alphaW > 0 && alphaH > 0 &&
                           env->GetArrayLength(jCliffAlphaMap) >= static_cast<jsize>(alphaW) * alphaH);

    jint* argbPtr = env->GetIntArrayElements(jArgbPixels, nullptr);
    jbyte* outPtr = env->GetByteArrayElements(jOutRgbaBytes, nullptr);
    jbyte* cliffPtr = hasCliff ? env->GetByteArrayElements(jCliffAlphaMap, nullptr) : nullptr;
    if (!argbPtr || !outPtr) {
        if (argbPtr) env->ReleaseIntArrayElements(jArgbPixels, argbPtr, JNI_ABORT);
        if (outPtr) env->ReleaseByteArrayElements(jOutRgbaBytes, outPtr, JNI_ABORT);
        if (cliffPtr) env->ReleaseByteArrayElements(jCliffAlphaMap, cliffPtr, JNI_ABORT);
        return;
    }

    const uint32_t* px = reinterpret_cast<const uint32_t*>(argbPtr);
    uint8_t* rgba = reinterpret_cast<uint8_t*>(outPtr);
    const uint8_t* cliff = reinterpret_cast<const uint8_t*>(cliffPtr);

    constexpr float kMarginNorm = 0.034f * 2.0f;
    constexpr float kHalfExt = 1.0f - kMarginNorm;
    constexpr float kCornerRadius = 0.08f;
    constexpr float kInnerHalf = kHalfExt - kCornerRadius;
    constexpr float kFeatherWidth = 0.05f;

    const float invW = 1.0f / static_cast<float>(w);
    const float invH = 1.0f / static_cast<float>(h);
    const float maxAx = static_cast<float>(std::max(0, alphaW - 1));
    const float maxAy = static_cast<float>(std::max(0, alphaH - 1));

    size_t idx = 0;
    size_t out = 0;
    for (int y = 0; y < h; ++y) {
        const float vNorm = (static_cast<float>(y) + 0.5f) * invH;
        const float ny = (vNorm - 0.5f) * 2.0f;
        const float qy = std::fabs(ny) - kInnerHalf;

        int ay0 = 0, ay1 = 0;
        float ty = 0.0f;
        if (hasCliff && cliff) {
            const float fy = std::clamp(vNorm * static_cast<float>(alphaH) - 0.5f, 0.0f, maxAy);
            ay0 = static_cast<int>(fy);
            ay1 = std::min(ay0 + 1, alphaH - 1);
            ty = fy - static_cast<float>(ay0);
        }
        const size_t row0 = static_cast<size_t>(ay0) * alphaW;
        const size_t row1 = static_cast<size_t>(ay1) * alphaW;

        for (int x = 0; x < w; ++x) {
            const uint32_t c = px[idx++];
            const float uNorm = (static_cast<float>(x) + 0.5f) * invW;
            const float nx = (uNorm - 0.5f) * 2.0f;
            const float qx = std::fabs(nx) - kInnerHalf;

            int outerA;
            if (!cropOuter || (qx < -kFeatherWidth && qy < -kFeatherWidth)) {
                outerA = 255;
            } else {
                const float mx = std::max(qx, 0.0f);
                const float my = std::max(qy, 0.0f);
                const float sdf = std::hypot(mx, my) + std::min(std::max(qx, qy), 0.0f) - kCornerRadius;
                if (sdf >= 0.0f) {
                    outerA = 0;
                } else if (sdf <= -kFeatherWidth) {
                    outerA = 255;
                } else {
                    const float t = std::clamp(-sdf / kFeatherWidth, 0.0f, 1.0f);
                    const float smooth = t * t * (3.0f - 2.0f * t);
                    outerA = std::clamp(static_cast<int>(smooth * 255.0f + 0.5f), 0, 255);
                }
            }

            int cliffA = 255;
            if (hasCliff && cliff && outerA > 0) {
                const float fx = std::clamp(uNorm * static_cast<float>(alphaW) - 0.5f, 0.0f, maxAx);
                const int ax0 = static_cast<int>(fx);
                const int ax1 = std::min(ax0 + 1, alphaW - 1);
                const float tx = fx - static_cast<float>(ax0);

                const float a00 = static_cast<float>(cliff[row0 + ax0]);
                const float a10 = static_cast<float>(cliff[row0 + ax1]);
                const float a01 = static_cast<float>(cliff[row1 + ax0]);
                const float a11 = static_cast<float>(cliff[row1 + ax1]);
                const float top = a00 + (a10 - a00) * tx;
                const float bot = a01 + (a11 - a01) * tx;
                cliffA = std::clamp(static_cast<int>(top + (bot - top) * ty + 0.5f), 0, 255);
            }

            const int finalA = (outerA * cliffA) / 255;
            rgba[out++] = static_cast<uint8_t>((c >> 16) & 0xFFU);
            rgba[out++] = static_cast<uint8_t>((c >> 8) & 0xFFU);
            rgba[out++] = static_cast<uint8_t>(c & 0xFFU);
            rgba[out++] = static_cast<uint8_t>(finalA);
        }
    }

    if (cliffPtr) env->ReleaseByteArrayElements(jCliffAlphaMap, cliffPtr, JNI_ABORT);
    env->ReleaseIntArrayElements(jArgbPixels, argbPtr, JNI_ABORT);
    env->ReleaseByteArrayElements(jOutRgbaBytes, outPtr, 0);
}
