# 瞬影空间 · Spatial Snap

> **PICO Space Program 2026 参赛作品**（PICO Spatial 赛道 · 原生 Android Spatial SDK）
>
> 用端侧 AI 将普通 2D 照片一键化为可走入的 3D 空间回忆，在多窗口立体画廊中重温时光。

---

## 核心特性

1. **✌ 空间手势拍照（即拍即现立体瞬间）**
   - 戴着头显在真实空间中比出 **「耶」（✌）手势**即可无感触发空间快门，通过头显透视相机定格眼前画面，并在面前空中即时生成可抓取、可摆放的悬浮拍立得照片卡片，一键转入端侧 3D 高斯重建。
2. **端侧 AI 单图重建 3D 高斯（On-Device 3DGS）**
   - 基于高通 **QNN HTP NPU** 硬件加速管线（C/C++ JNI + `libQnnHtp`），无需将照片上传云端，在 PICO 头显本地即可将单张普通 2D 照片快速重建为带有真实景深与视差的 3D 高斯立体影像。
   - 内置 `GaussSimplify` 点云优化与背景补全模块，兼顾流畅帧率、立体层次与隐私安全。
3. **原生多窗口空间画廊**
   - 支持空间照片墙主窗口与多张独立悬浮 3D 立体画框同屏并行展示，可自由拖拽、缩放与摆放，支持手势与手柄自然交互。
4. **沉浸式空间氛围与情感留声**
   - 支持为每张立体照片编辑**日期、地点、文字留言**并录制**语音备忘录**。
   - 内置 **11 种 3D 空间粒子氛围特效**（微雪、萤火、樱花、细雨、秋叶、光斑、星尘、日光、彩带、气泡、余烬）与 **24 首精选背景音乐**，并支持自定义相册 BGM。
5. **配套手机伴侣无线联动**
   - 提供专属 Android 手机伴侣 App（约 10 MB），同一 Wi-Fi 下自动发现 PICO 头显，支持一键批量无线传图、远程管理相册、便捷输入文字留言、录制语音备忘录与上传自定义音乐。
6. **开箱即享精选相册**
   - 首次安装自动初始化 **5 大主题相册**（「旅游风景」「孩子成长」「人像写真」「都市与生活」「古建与空间」）、**30 张精选示例照片**，每张均已配置默认日期、地点、留言与对应空间特效。

---

## 配套手机伴侣 App（Android APK）下载

- **国内网盘下载（推荐）**：https://wwbrs.lanzoub.com/igUJT4jrqzfc （提取码：`gn4s`）
- **GitHub Releases 备用下载**：https://github.com/suwenyuan-beep/spatial-snap/releases/tag/v1.0

> 使用方式：手机与 PICO 头显连接同一 Wi-Fi，打开头显端「瞬影空间」后，打开手机伴侣即可自动发现头显并无线传图、编辑留言与同步音乐。

---

## 技术栈与项目结构

- **空间框架**：PICO Spatial SDK（`com.pico.spatial:bom:6.1.9`）+ Jetpack Compose + Kotlin Coroutines
- **端侧推理与原生引擎**：C/C++17（NDK + CMake 3.22.1）、Qualcomm QNN HTP Runtime、GaussSimplify PLY 优化
- **应用包名**：`com.yuha.spatialsnap`

```text
.
├── app/
│   ├── build.gradle.kts              # 应用构建配置（单模块 arm64-v8a）
│   └── src/main/
│       ├── AndroidManifest.xml       # PICO Spatial 多窗口与权限配置
│       ├── java/com/yuha/picosharpqnn/
│       │   ├── audio/                # 24 首内置 BGM 与语音备忘录管理
│       │   ├── data/                 # 记忆卡片、相册与默认示例种子库
│       │   ├── platform/             # PICO Spatial Activity 与本地选图入口
│       │   ├── qnn/                  # 端侧 QNN 管线与模型自动下载管理
│       │   └── ui/                   # 空间照片墙、独立 3D 画框、特效与引导 UI
│       ├── cpp/                      # SHARP 预处理/后处理、QNN 运行时、JNI 与 GaussSimplify
│       ├── jniLibs/arm64-v8a/        # QNN Android 运行库
│       └── assets/
│           ├── qnn_skel/             # Hexagon DSP Skel 库
│           └── samples/              # 30 张精选示例图片
├── gradle/                           # Gradle 8.13 Wrapper 与版本目录
├── build.gradle.kts
└── settings.gradle.kts
```

---

## 本地构建与二次开发指南

本仓库已内置 QNN 头文件、运行库与 `GaussSimplify` 源码，**无需额外配置 `qnn.sdk.dir` 即可开箱直接编译**。

### 环境要求
- **JDK**：17
- **Android SDK**：`compileSdk = 35`、`targetSdk = 35`、`minSdk = 35`
- **Gradle / AGP**：Gradle `8.13`（使用仓库自带 Wrapper）、AGP `8.13.2`
- **NDK / CMake**：AGP 默认 NDK 27.x、CMake `3.22.1`

### 一键编译 Release APK
```bash
# macOS / Linux
./gradlew assembleRelease

# Windows PowerShell
.\gradlew.bat assembleRelease
```

编译产物位于：`app/build/outputs/apk/release/app-release-unsigned.apk`（调试安装可使用 `./gradlew assembleDebug`）。

### 关于端侧模型权重（`.dlc`）
端侧 3D 高斯重建所需的量化模型权重（`pe.dlc`、`ie.dlc`，单文件 > 290 MB，超出 GitHub 100 MB 单文件限制）未直接打包在仓库中；**应用首次启动时会自动从国内镜像（ModelScope / HF-Mirror）按需下载到头显本地存储**，下载完成后即可完全离线推理。
