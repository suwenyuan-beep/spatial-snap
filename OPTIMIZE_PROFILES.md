# Spatial Snap 点云优化参数方案记录（方案 A / 方案 A2 vs 方案 B）

为方便在 PICO 头显上直接做画质对比，当前工程同时保留了三套完整的点云后处理与补洞配置，可通过修改两处常量一键切换。

---

## 方案 A2（`SCHEME_A2`）：生成期前后景纯净分割补洞 + 零合并锐度版

- **核心思路**：直接在生成阶段（`bg_inpaint.cpp`）做干净的前后景分离与纯后景补洞，避免补洞点被前景深度/前景颜色污染而落入前后景半空中，使点云优化阶段无需再做额外拉丝后过滤：
  1. `downsample_to_512` 启用 `useMaxEdgeDepth = true`：在 `3×3` 下采样边缘格取深侧 `d_max`，并**仅平均该单元格中 `dv >= 0.90 * d_max` 的后景像素 RGB**，彻底隔离边界像素混色。
  2. `build_disocclusion_masks` + `push_pull_inpaint` 启用 `cleanBgOnly = true`：
     - 从深度跳变（`±1..±3` 探测）的后景锚点出发，仅在后景深度连续区域扩展半径 `16px` 且避开 `3×3` 悬崖混叠边缘，构建 `bg_source`；
     - `Push-Pull` 金字塔第 0 层仅采纳 `bg_source == 1 && mask == 0` 的纯后景像素（权重 `1.0`），确保**前景物体的深度与颜色 0% 进入后景补洞**；
     - 回压后景深度至 `max(bg_depth, floor_bg) * 1.02` 且不近于 `depth * 1.15`。
  3. 生成期零拉丝抑制：在 `L0`/`L1` 仍保留 `768×768` 规则网格时，抑制深度跳变（`>1.18×`）中间悬浮过渡像素，以及落在 `mask` 区域内却浮在前景背后的低质量 `L1` 点；随后由方案 A 同款 `EdgeCrop + ZeroMergeSharpCap`（`995,000` 点）自动清理。
- **Kotlin 配置**（`QnnSharpPipeline.kt`）：
  - `OptimizeScheme.SCHEME_A2`
  - `mergeK = -2`, `mergeRatio = 0.0`, `mergeCap = 0.0`
  - `pruneThreshold = 0.005`
  - `sorNeighbors = 0`, `sorStdRatio = 0.0`
- **C++ 补洞配置**（`bg_inpaint.cpp` → `kSchemeA2`）：
  - `useMaxEdgeDepth = true`, `cleanBgOnly = true`
  - `safeBgMul = 1.02f`, `safeFgMul = 1.15f`
  - 其余远景与孔洞参数同 `kSchemeA`

---

## 方案 A（`SCHEME_A`）：零合并分层锐度 + 无 SOR 远景无损版

- **核心思路**：关闭全局欧氏距离 SOR（防止误删远景与补洞点）、取消前景 `kNN Merge`（100% 保留 `768×768` 主层原始锐度），当裁切后超过 PICO 100 万点数上限时，通过分层屏幕空间可见度评分仅裁剪低透明度点与次级冗余层（Layer 1），保护全部 `op >= 0.05` 的 Layer 0 主表面与 `bg_inpaint` 补全点。
- **Kotlin 配置**（`QnnSharpPipeline.kt`）：
  - `OptimizeScheme.SCHEME_A`
  - `mergeK = 0`, `mergeRatio = 0.0`, `mergeCap = 0.0`
  - `pruneThreshold = 0.005`
  - `sorNeighbors = 0`, `sorStdRatio = 0.0`
- **C++ 补洞配置**（`bg_inpaint.cpp` → `kSchemeA`）：
  - `maxBgDepth = 1000.0f`（解除 100m 远景深度截断）
  - `safeBgMul = 1.03f`, `safeFgMul = 1.08f`
  - `bgScaleMul = 0.92f`, `bgZMul = 0.24f`, `bgOpacity = 0.92f`
  - `pinholeMaxOp = 0.15f`, `pinholeDepthMul = 1.035f`, `pinholeScaleMul = 0.88f`, `pinholeZMul = 0.24f`, `pinholeOpacity = 0.85f`
- **真机实测指标（`199719.jpg`）**：
  - 总耗时：`13.85s`
  - `bg_inpaint`：`bg=23980, pinhole=0`
  - 裁剪淘汰：`droppedL0=8075`（仅 `<0.05` 极透明点）、`droppedL1=57400`、`droppedBg=0` → `995,000` 点
  - 挂载深度：`zNear=2.945m`, `zFar=239.658m`

---

## 方案 B+（`SCHEME_B`，当前激活）：EdgeCrop + 视锥对数深度 SOR（无遮挡零破洞）

- **核心思路**：先做 frustum 圆角羽化裁切（`EdgeCrop`），再执行 Pass 1 透明度裁剪（`pruneThreshold = 0.01`）与**视锥对数深度空间 SOR**（在 `(u, v, 28·ln z)` 空间对 `L0/L1` 且存在 `6×6 px` 深度跳变 `≥1.25×` 或处于前景后方的孤立半空拉丝点做精确 `kNN` 剔除，无遮挡光滑表面与 `L2` 补洞点 0% 误删）；Pass 2 若超过 `1,000,000` 则轻度 `kNN Merge` 到 `995,000`。
- **Kotlin 配置**（`QnnSharpPipeline.kt`）：
  - `OptimizeScheme.SCHEME_B`
  - `mergeK = 16`, `mergeRatio = 0.95`, `mergeCap = 0.20`
  - `pruneThreshold = 0.01`
  - `sorNeighbors = 10`, `sorStdRatio = 2.5`
- **C++ 补洞配置**（`bg_inpaint.cpp` → `kSchemeB`）：
  - `maxBgDepth = 1000.0f`（解除 100m 远景深度截断）
  - `safeBgMul = 1.015f`, `safeFgMul = 1.05f`
  - `bgScaleMul = 0.90f`, `bgZMul = 0.25f`, `bgOpacity = 0.94f`
  - `pinholeMaxOp = 0.40f`, `pinholeDepthMul = 1.008f`, `pinholeScaleMul = 0.90f`, `pinholeZMul = 0.25f`, `pinholeOpacity = 0.92f`

---

## 如何切换方案

只需同时修改以下两处并重新编译安装即可：
1. `app/src/main/java/com/yuha/picosharpqnn/qnn/QnnSharpPipeline.kt`：
   - 修改 `val ACTIVE_SCHEME = OptimizeScheme.SCHEME_A`（或 `SCHEME_A2` / `SCHEME_B`）
2. `app/src/main/cpp/core/bg_inpaint.cpp`：
   - 修改 `static constexpr const BgInpaintProfile& kActiveBgProfile = kSchemeA;`（或 `kSchemeA2` / `kSchemeB`）

---

## 已知偶发现象记录（待观察）

- **单图局部黑斑伪影（已在 `9.webp` 下巴/手缝与小臂中部观测到）**：
  - **现象**：正面视角看似有一小块“黑色空缺”，但并非点云缺失（空缺像素 `= 0`），而是紧邻正常肤色的 **4～6 个 QNN W8A16 推理异常点**被浮在皮肤前方 `1～2cm` 处。
  - **特征**：`delta` 在暗部夹缝触发尖峰，使 `composer.c` 输出颜色跌至深黑褐 `linRGB ≈ (0.05, 0.06, 0.04)`、尺度顶满 `max_scale = 10.0`（约 `7.5px` 巨片）、透明度 `op ≈ 0.96～0.999`、且 `xy` 漂移超 `20px`。
  - **后续处理预案**：若后续其他图片也频繁出现此类黑斑，可在 `composer.c` 针对 `d_xy` 异常漂移 + 亮度相对底色骤降变黑 + 尺度膨胀 `> 5×` 的点做局部回落/抑制。
