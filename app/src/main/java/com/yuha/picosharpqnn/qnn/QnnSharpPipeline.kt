package com.yuha.picosharpqnn.qnn

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import com.sharp.qnn.pipeline.ProgressCallback
import com.sharp.qnn.pipeline.QnnJni
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SharpUiState(
    val htpArch: String = "未探测",
    val qnnInitialized: Boolean = false,
    val readyDlcCount: Int = 0,
    val cachedBinCount: Int = 0,
    val isRunning: Boolean = false,
    val convertingPhotoPath: String? = null,
    val currentStage: String = "就绪",
    val progress: Float = 0f,
    val progressDetail: String = "",
    val lastElapsedMs: Long = 0L,
    val lastPlyPath: String? = null,
    val lastPlyPointEstimate: String = "",
    val errorMessage: String? = null,
    val logs: List<String> = emptyList(),
    val photos: List<File> = emptyList(),
    val plyFiles: List<File> = emptyList(),
    val pendingPreviewPhoto: File? = null,
    val pendingPreviewPly: File? = null,
    val savedCacheTotalBytes: Long = 0L,
    val modelWasRemoved: Boolean = false
)

enum class OptimizeScheme(
    val label: String,
    val mergeK: Int,
    val mergeRatio: Double,
    val mergeCap: Double,
    val pruneThreshold: Double,
    val sorNeighbors: Int,
    val sorStdRatio: Double
) {
    SCHEME_A(
        label = "方案A：零合并分层锐度 + 无SOR远景保留",
        mergeK = 0,
        mergeRatio = 0.0,
        mergeCap = 0.0,
        pruneThreshold = 0.005,
        sorNeighbors = 0,
        sorStdRatio = 0.0
    ),
    SCHEME_A2(
        label = "方案A2：前后景纯净分割补洞 + 零合并锐度保真",
        mergeK = -2,
        mergeRatio = 0.0,
        mergeCap = 0.0,
        pruneThreshold = 0.005,
        sorNeighbors = 0,
        sorStdRatio = 0.0
    ),
    SCHEME_B(
        label = "方案B+：边缘裁切 + 视锥对数深度去拉丝(无遮挡零破洞)",
        mergeK = 16,
        mergeRatio = 0.95,
        mergeCap = 0.20,
        pruneThreshold = 0.01,
        sorNeighbors = 10,
        sorStdRatio = 2.5
    )
}

data class ModelCompileState(
    val isCompiling: Boolean = false,
    val completedCount: Int = 0,
    val totalCount: Int = 5,
    val currentSlot: String = "",
    val progress: Float = 0f,
    val statusText: String = "",
    val errorMessage: String? = null,
    val completedSuccessfully: Boolean = false
)

class QnnSharpPipeline(private val context: Context) : ProgressCallback {

    companion object {
        private const val TAG = "QnnSharpPipeline"
        val MODEL_SLOTS = listOf("pe", "ie", "rest_a", "rest_b", "rest_c")
        val ACTIVE_SCHEME = OptimizeScheme.SCHEME_B
        val LEGACY_SAMPLE_NAMES_V1 = setOf(
            "1.jpg", "10.webp", "11.webp", "111.png", "112.png", "113.png", "114.png",
            "12.webp", "13.jpg", "13_w.webp", "14.jpg", "17.webp", "2.jpg", "3.jpeg",
            "5.webp", "6.webp", "7.jpeg", "8.webp", "9.webp", "Screenshot_1794384076.png"
        )
    }

    private val _uiState = MutableStateFlow(SharpUiState())
    val uiState: StateFlow<SharpUiState> = _uiState.asStateFlow()

    val modelDownloader = ModelDownloadManager(context)
    private val _compileState = MutableStateFlow(ModelCompileState())
    val compileState: StateFlow<ModelCompileState> = _compileState.asStateFlow()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val runMutex = Mutex()
    private val hd1Mutex = Mutex()
    private val volumetricMutex = Mutex()
    private val fileLock = Any()

    @Volatile
    private var qnnInitialized = false

    @Volatile
    private var detectedArch: String = ""

    @Volatile
    private var samplesExtracted = false

    @Volatile
    private var pendingPhotoRef: File? = null

    @Volatile
    private var pendingPlyRef: File? = null

    fun baseExternalDir(): File = context.getExternalFilesDir(null) ?: context.filesDir

    fun modelsDir(): File = File(baseExternalDir(), "models/w8a16").apply { mkdirs() }

    fun userModelsDir(): File = File("/sdcard/SpatialModels").apply { runCatching { mkdirs() } }

    fun setModelDownloadChannel(channel: ModelDownloadChannel) {
        modelDownloader.setChannel(channel)
    }

    fun startModelDownload(channel: ModelDownloadChannel) {
        if (channel.isPrecompiledBin) {
            val targetBinDir = binDir("v81")
            modelDownloader.startDownload(
                targetDir = targetBinDir,
                channel = channel,
                scope = downloadScope,
                existingSlotResolver = { slot ->
                    File(targetBinDir, "$slot.bin").takeIf { it.exists() && it.length() > 1024L * 1024L }
                },
                onFinished = {
                    refreshAssetsAndFiles()
                }
            )
        } else {
            modelDownloader.startDownload(
                targetDir = modelsDir(),
                channel = channel,
                scope = downloadScope,
                existingSlotResolver = { slot -> findDlcFile(slot) },
                onFinished = {
                    refreshAssetsAndFiles()
                    if (isModelEngineReady() && _uiState.value.cachedBinCount < MODEL_SLOTS.size) {
                        precompileModelsForDevice()
                    }
                }
            )
        }
    }

    fun precompileModelsForDevice() {
        if (_compileState.value.isCompiling) return
        if (!isModelEngineReady()) {
            refreshAssetsAndFiles()
            if (!isModelEngineReady()) {
                _compileState.value = ModelCompileState(
                    isCompiling = false,
                    errorMessage = "请先下载全部 5 个 SHARP 模型文件后再编译"
                )
                return
            }
        }
        downloadScope.launch(Dispatchers.IO) {
            runMutex.withLock {
                if (_compileState.value.isCompiling) return@withLock
                _compileState.value = ModelCompileState(
                    isCompiling = true,
                    completedCount = 0,
                    totalCount = MODEL_SLOTS.size,
                    progress = 0.02f,
                    statusText = "正在初始化头显 Hexagon 芯片..."
                )
                val wakeLock = runCatching {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SpatialSnap:ModelCompile")?.apply {
                        setReferenceCounted(false)
                        acquire(30L * 60L * 1000L)
                    }
                }.getOrNull()
                val totalStartMs = System.currentTimeMillis()
                try {
                    val arch = ensureQnnInitialized()
                    val bDir = binDir(arch)
                    var doneCount = 0
                    // Fastest-to-slowest on PICO HTP V81 (~63s, ~64s, ~69s, ~179s, ~317s) for better perceived progress
                    val compileOrder = listOf("ie", "pe", "rest_a", "rest_b", "rest_c")
                    for ((idx, slot) in compileOrder.withIndex()) {
                        val binFile = File(bDir, "$slot.bin")
                        val binValid = binFile.exists() && QnnJni.validateModelFile(binFile.absolutePath, "bin") == null
                        if (binValid) {
                            doneCount++
                            _compileState.value = ModelCompileState(
                                isCompiling = true,
                                completedCount = doneCount,
                                totalCount = MODEL_SLOTS.size,
                                currentSlot = slot,
                                progress = (doneCount.toFloat() / MODEL_SLOTS.size).coerceIn(0.05f, 0.98f),
                                statusText = "已缓存 $slot.bin (${idx + 1}/${MODEL_SLOTS.size})"
                            )
                            continue
                        }
                        val dlcFile = findDlcFile(slot)
                            ?: throw IllegalStateException("缺少模型 $slot.dlc")
                        _compileState.value = ModelCompileState(
                            isCompiling = true,
                            completedCount = doneCount,
                            totalCount = MODEL_SLOTS.size,
                            currentSlot = slot,
                            progress = ((idx + 0.15f) / MODEL_SLOTS.size).coerceIn(0.05f, 0.96f),
                            statusText = "正在为芯片 $arch 编译 (${idx + 1}/${MODEL_SLOTS.size}): $slot.dlc → $slot.bin..."
                        )
                        appendLog("预编译 $slot.dlc -> ${binFile.name} ...")
                        val t0 = System.currentTimeMillis()
                        val ok = QnnJni.compileDlc(slot, dlcFile.absolutePath, binFile.absolutePath)
                        if (!ok) {
                            throw IllegalStateException("编译 $slot.dlc 失败")
                        }
                        doneCount++
                        val sec = (System.currentTimeMillis() - t0) / 1000L
                        appendLog("预编译完成 $slot.bin (${sec}s, ${binFile.length() / (1024 * 1024)} MB)")
                        refreshAssetsAndFiles()
                        _compileState.value = ModelCompileState(
                            isCompiling = true,
                            completedCount = doneCount,
                            totalCount = MODEL_SLOTS.size,
                            currentSlot = slot,
                            progress = (doneCount.toFloat() / MODEL_SLOTS.size).coerceIn(0.05f, 0.98f),
                            statusText = "已完成 $slot.bin (${doneCount}/${MODEL_SLOTS.size}，耗时 ${sec}s)"
                        )
                    }
                    val totalSec = ((System.currentTimeMillis() - totalStartMs) / 1000L).coerceAtLeast(1L)
                    appendLog("预编译全部完成，总耗时 ${totalSec}s")
                    refreshAssetsAndFiles()
                    _compileState.value = ModelCompileState(
                        isCompiling = false,
                        completedCount = MODEL_SLOTS.size,
                        totalCount = MODEL_SLOTS.size,
                        progress = 1f,
                        statusText = "全部 5 个 3D 引擎模块编译完成（共耗时 ${totalSec}s），后续生成每张照片只需数秒！",
                        completedSuccessfully = true
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "precompileModelsForDevice failed: ${t.message}", t)
                    refreshAssetsAndFiles()
                    _compileState.value = ModelCompileState(
                        isCompiling = false,
                        completedCount = _uiState.value.cachedBinCount,
                        totalCount = MODEL_SLOTS.size,
                        progress = (_uiState.value.cachedBinCount.toFloat() / MODEL_SLOTS.size).coerceIn(0f, 1f),
                        statusText = "引擎编译中断",
                        errorMessage = t.message ?: "编译失败，可重试"
                    )
                } finally {
                    runCatching {
                        if (wakeLock?.isHeld == true) {
                            wakeLock.release()
                        }
                    }
                }
            }
        }
    }

    fun cancelModelDownload() {
        modelDownloader.cancelDownload()
    }

    fun missingDlcFileNames(): List<String> =
        MODEL_SLOTS.filter { findDlcFile(it) == null }.map { "$it.dlc" }

    fun isModelEngineReady(): Boolean {
        val state = _uiState.value
        return state.readyDlcCount >= MODEL_SLOTS.size || state.cachedBinCount >= MODEL_SLOTS.size
    }

    fun isModelEngineCompiled(): Boolean {
        val state = _uiState.value
        return state.cachedBinCount >= MODEL_SLOTS.size &&
            !_compileState.value.isCompiling
    }

    fun photosDir(): File = File(baseExternalDir(), "photos").apply { mkdirs() }

    fun outputsDir(): File = File(baseExternalDir(), "outputs").apply { mkdirs() }

    fun outputsHd1Dir(): File = File(baseExternalDir(), "outputs_hd1").apply { mkdirs() }

    fun outputsHd2Dir(): File = File(baseExternalDir(), "outputs_hd2").apply { mkdirs() }

    fun tempOutputsDir(): File = File(baseExternalDir(), "outputs_temp").apply { mkdirs() }

    fun tempPreviewPlyFile(): File = File(tempOutputsDir(), "preview_current.ply")

    private fun binDir(arch: String): File =
        File(context.filesDir, "qnn_bin/${arch.lowercase()}").apply { mkdirs() }

    fun bundledSampleNames(): Set<String> {
        val photoExts = setOf("jpg", "jpeg", "png", "webp", "bmp")
        return runCatching {
            (context.assets.list("samples") ?: emptyArray())
                .filter { it.substringAfterLast('.', "").lowercase() in photoExts }
                .toSet()
        }.getOrDefault(emptySet())
    }

    fun ensureSamplePhotosExtracted() {
        if (samplesExtracted) return
        synchronized(fileLock) {
            if (samplesExtracted) return
            val prefs = context.getSharedPreferences("spatial_snap_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("samples_extracted_v3", false)) {
                samplesExtracted = true
                return
            }
            runCatching {
                val targetDir = photosDir()
                // Clean up only legacy v1 bundled sample photos & their cached PLYs; preserve user photos/models.
                for (legacyName in LEGACY_SAMPLE_NAMES_V1) {
                    val legacyFile = File(targetDir, legacyName)
                    if (legacyFile.exists()) {
                        val base = legacyFile.nameWithoutExtension
                        listOf(
                            File(outputsDir(), "${base}_opt.ply"),
                            File(outputsDir(), "$base.ply")
                        ).forEach { ply ->
                            if (ply.exists()) ply.delete()
                        }
                        if (legacyFile.delete()) {
                            Log.i(TAG, "Removed legacy bundled sample photo: $legacyName")
                        }
                    }
                }
                val sampleNames = context.assets.list("samples") ?: emptyArray()
                val photoExts = setOf("jpg", "jpeg", "png", "webp", "bmp")
                for (name in sampleNames) {
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext !in photoExts) continue
                    val out = File(targetDir, name)
                    if (!out.exists() || out.length() == 0L) {
                        context.assets.open("samples/$name").use { input ->
                            out.outputStream().use { output -> input.copyTo(output) }
                        }
                        Log.i(TAG, "Extracted bundled sample photo: ${out.name}")
                    }
                }
                prefs.edit().putBoolean("samples_extracted_v3", true).apply()
            }.onFailure {
                Log.w(TAG, "ensureSamplePhotosExtracted warning: ${it.message}")
            }
            samplesExtracted = true
        }
    }

    fun refreshAssetsAndFiles() {
        ensureSamplePhotosExtracted()
        runCatching { userModelsDir() }

        val dlcCount = MODEL_SLOTS.count { slot ->
            findDlcFile(slot) != null
        }
        var cachedArchLabel = ""
        val binCount = if (detectedArch.isNotBlank()) {
            val bDir = binDir(detectedArch)
            MODEL_SLOTS.count { slot ->
                val f = File(bDir, "$slot.bin")
                f.exists() && f.length() > 1024L
            }
        } else {
            val binRoot = File(context.filesDir, "qnn_bin")
            val subDirs = binRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()
            var bestCount = 0
            var bestArch = ""
            for (dir in subDirs) {
                val count = MODEL_SLOTS.count { slot ->
                    val f = File(dir, "$slot.bin")
                    f.exists() && f.length() > 1024L
                }
                if (count > bestCount) {
                    bestCount = count
                    bestArch = dir.name.uppercase()
                }
            }
            if (bestArch.isNotBlank()) {
                cachedArchLabel = "$bestArch(缓存)"
            }
            bestCount
        }

        val discoveredPhotos = mutableListOf<File>()
        val photoExts = setOf("jpg", "jpeg", "png", "webp", "bmp")
        photosDir().listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in photoExts && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?.let { discoveredPhotos.addAll(it) }

        val systemPics = File("/sdcard/Pictures")
        if (systemPics.exists() && systemPics.isDirectory && systemPics.canRead()) {
            systemPics.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in photoExts && it.length() > 0L }
                ?.sortedByDescending { it.lastModified() }
                ?.take(30)
                ?.let { discoveredPhotos.addAll(it) }
        }

        val discoveredPlys = outputsDir().listFiles()
            ?.filter { it.isFile && it.extension.lowercase() == "ply" && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        val totalCacheBytes = discoveredPlys.sumOf { it.length() }

        val activeTempPly = pendingPlyRef?.takeIf { it.exists() && it.length() > 1024L }
        val activeTempPhoto = if (activeTempPly != null) pendingPhotoRef?.takeIf { it.exists() } else null
        if (activeTempPly == null) {
            pendingPlyRef = null
            pendingPhotoRef = null
        }

        val prefs = context.getSharedPreferences("spatial_snap_prefs", Context.MODE_PRIVATE)
        val hasAllDlcs = dlcCount >= MODEL_SLOTS.size
        val wasRemoved = if (hasAllDlcs) {
            if (!prefs.getBoolean("had_sharp_models_before", false)) {
                prefs.edit().putBoolean("had_sharp_models_before", true).apply()
            }
            false
        } else {
            prefs.getBoolean("had_sharp_models_before", false)
        }

        _uiState.update {
            it.copy(
                htpArch = when {
                    detectedArch.isNotBlank() -> detectedArch
                    cachedArchLabel.isNotBlank() -> cachedArchLabel
                    else -> it.htpArch
                },
                readyDlcCount = dlcCount,
                cachedBinCount = binCount,
                photos = discoveredPhotos.distinctBy { f -> f.absolutePath },
                plyFiles = discoveredPlys,
                pendingPreviewPhoto = activeTempPhoto,
                pendingPreviewPly = activeTempPly,
                savedCacheTotalBytes = totalCacheBytes,
                modelWasRemoved = wasRemoved
            )
        }
    }

    fun findSavedPlyForPhoto(photo: File): File? {
        val base = photo.nameWithoutExtension
        val outDir = outputsDir()
        return listOf(File(outDir, "${base}_opt.ply"), File(outDir, "$base.ply"))
            .firstOrNull { it.exists() && it.length() > 1024L }
    }

    fun projectiveMeshGlbFile(plyFile: File): File {
        val dir = plyFile.parentFile ?: outputsDir()
        val base = plyFile.nameWithoutExtension.removeSuffix("_opt")
        return File(dir, "${base}_pmesh_v4.glb")
    }

    fun projectiveMeshAlphaFile(plyFile: File): File {
        val dir = plyFile.parentFile ?: outputsDir()
        val base = plyFile.nameWithoutExtension.removeSuffix("_opt")
        return File(dir, "${base}_pmesh_v4.alpha")
    }

    fun volumetricMeshGlbFile(plyFile: File, suffix: String = ""): File {
        val dir = plyFile.parentFile ?: outputsDir()
        val base = plyFile.nameWithoutExtension.removeSuffix("_opt")
        return File(dir, "${base}_vmesh_v7${suffix}.glb")
    }

    fun volumetricMeshAlphaFile(plyFile: File, suffix: String = ""): File {
        val dir = plyFile.parentFile ?: outputsDir()
        val base = plyFile.nameWithoutExtension.removeSuffix("_opt")
        return File(dir, "${base}_vmesh_v7${suffix}.alpha")
    }

    private fun encodeGuideRgb(photoFile: File, maxSide: Int): Triple<ByteArray, Int, Int>? {
        val rawBmp = BitmapFactory.decodeFile(photoFile.absolutePath) ?: return null
        val orientation = runCatching {
            ExifInterface(photoFile.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
        }
        val orientedBmp = if (!matrix.isIdentity) {
            Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
                .also { if (it !== rawBmp) rawBmp.recycle() }
        } else {
            rawBmp
        }
        val srcW = orientedBmp.width
        val srcH = orientedBmp.height
        val guideBmp = if (maxOf(srcW, srcH) > maxSide) {
            val ratio = maxSide.toFloat() / maxOf(srcW, srcH).toFloat()
            Bitmap.createScaledBitmap(
                orientedBmp,
                (srcW * ratio).toInt().coerceAtLeast(16),
                (srcH * ratio).toInt().coerceAtLeast(16),
                true
            ).also { if (it !== orientedBmp) orientedBmp.recycle() }
        } else {
            orientedBmp
        }
        val w = guideBmp.width
        val h = guideBmp.height
        val pixels = IntArray(w * h)
        guideBmp.getPixels(pixels, 0, w, 0, 0, w, h)
        guideBmp.recycle()

        val rgbBytes = ByteArray(w * h * 3)
        var outIdx = 0
        for (px in pixels) {
            rgbBytes[outIdx++] = ((px shr 16) and 0xFF).toByte()
            rgbBytes[outIdx++] = ((px shr 8) and 0xFF).toByte()
            rgbBytes[outIdx++] = (px and 0xFF).toByte()
        }
        return Triple(rgbBytes, w, h)
    }

    fun buildProjectiveMeshCacheForPly(photoFile: File, plyFile: File): Boolean {
        if (!photoFile.exists() || !plyFile.exists() || plyFile.length() <= 1024L) return false
        val glbFile = projectiveMeshGlbFile(plyFile)
        val alphaFile = projectiveMeshAlphaFile(plyFile)
        return runCatching {
            val (rgbBytes, w, h) = encodeGuideRgb(photoFile, 512)
                ?: throw IllegalStateException("decodeFile returned null")
            val ok = QnnJni.nativeBuildProjectiveMeshGlb(
                basePlyPath = plyFile.absolutePath,
                outGlbPath = glbFile.absolutePath,
                outAlphaPath = alphaFile.absolutePath,
                maxGridSide = 512,
                guideRgb = rgbBytes,
                guideW = w,
                guideH = h
            )
            if (ok && glbFile.exists() && glbFile.length() > 1024L) {
                appendLog("4K 投影网格缓存完成: ${glbFile.name} (${glbFile.length() / 1024} KB)")
            }
            ok
        }.onFailure { err ->
            Log.w(TAG, "buildProjectiveMeshCacheForPly failed for ${photoFile.name}: ${err.message}")
        }.getOrDefault(false)
    }

    suspend fun buildVolumetricMeshCacheForPly(
        photoFile: File,
        plyFile: File,
        maxTriangles: Int = 95_000,
        foregroundKeepRatio: Float = 1.0f,
        suffix: String = ""
    ): Result<File> = volumetricMutex.withLock {
        withContext(Dispatchers.Default) {
            runCatching {
                require(plyFile.exists() && plyFile.length() > 1024L) { "PLY 文件不存在" }
                val glbFile = volumetricMeshGlbFile(plyFile, suffix)
                val alphaFile = volumetricMeshAlphaFile(plyFile, suffix)
                if (glbFile.exists() && glbFile.length() > 1024L &&
                    alphaFile.exists() && alphaFile.length() >= 8L &&
                    glbFile.lastModified() >= plyFile.lastModified()
                ) {
                    return@runCatching glbFile
                }
                val guide = if (photoFile.exists()) encodeGuideRgb(photoFile, 512) else null
                val triCount = QnnJni.nativeBuildVolumetricMeshGlb(
                    basePlyPath = plyFile.absolutePath,
                    outGlbPath = glbFile.absolutePath,
                    outAlphaPath = alphaFile.absolutePath,
                    maxTriangles = maxTriangles,
                    foregroundKeepRatio = foregroundKeepRatio,
                    guideRgb = guide?.first,
                    guideW = guide?.second ?: 0,
                    guideH = guide?.third ?: 0
                )
                check(triCount > 0 && glbFile.exists() && glbFile.length() > 1024L) {
                    "低面数静态网格生成失败 (tris=$triCount)"
                }
                appendLog("体积静态网格完成: ${glbFile.name} (${triCount} tris, ${glbFile.length() / 1024} KB)")
                glbFile
            }.onFailure { err ->
                Log.w(TAG, "buildVolumetricMeshCacheForPly failed for ${plyFile.name}: ${err.message}")
            }
        }
    }

    fun findHdShellPlyForPhoto(photo: File): File? {
        val base = photo.nameWithoutExtension
        val shellFile = File(outputsHd2Dir(), "${base}_hd_shell.ply")
        return shellFile.takeIf { it.exists() && it.length() > 1024L }
    }

    suspend fun ensureHdShellPly(photoFile: File, basePly: File): File? = hd1Mutex.withLock {
        withContext(Dispatchers.IO) {
            findHdShellPlyForPhoto(photoFile)?.let { return@withContext it }
            if (!photoFile.exists() || !basePly.exists() || basePly.length() <= 1024L) {
                return@withContext null
            }

            val shellFile = File(outputsHd2Dir(), "${photoFile.nameWithoutExtension}_hd_shell.ply")
            val ok = runCatching {
                val rawBmp = BitmapFactory.decodeFile(photoFile.absolutePath)
                    ?: throw IllegalStateException("decodeFile returned null")
                val orientation = runCatching {
                    ExifInterface(photoFile.absolutePath)
                        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                val matrix = Matrix()
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                }
                val orientedBmp = if (!matrix.isIdentity) {
                    Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
                        .also { if (it !== rawBmp) rawBmp.recycle() }
                } else {
                    rawBmp
                }

                val maxSide = 2560
                val srcW = orientedBmp.width
                val srcH = orientedBmp.height
                val finalBmp = if (maxOf(srcW, srcH) > maxSide) {
                    val ratio = maxSide.toFloat() / maxOf(srcW, srcH).toFloat()
                    val dstW = (srcW * ratio).toInt().coerceAtLeast(16)
                    val dstH = (srcH * ratio).toInt().coerceAtLeast(16)
                    Bitmap.createScaledBitmap(orientedBmp, dstW, dstH, true)
                        .also { if (it !== orientedBmp) orientedBmp.recycle() }
                } else {
                    orientedBmp
                }

                val w = finalBmp.width
                val h = finalBmp.height
                val pixels = IntArray(w * h)
                finalBmp.getPixels(pixels, 0, w, 0, 0, w, h)
                finalBmp.recycle()

                val rgbBytes = ByteArray(w * h * 3)
                var outIdx = 0
                for (px in pixels) {
                    rgbBytes[outIdx++] = ((px shr 16) and 0xFF).toByte()
                    rgbBytes[outIdx++] = ((px shr 8) and 0xFF).toByte()
                    rgbBytes[outIdx++] = (px and 0xFF).toByte()
                }

                QnnJni.nativeBuildHdShellPly(
                    basePlyPath = basePly.absolutePath,
                    outShellPlyPath = shellFile.absolutePath,
                    rgbBytes = rgbBytes,
                    imgW = w,
                    imgH = h
                )
            }.onFailure { err ->
                Log.w(TAG, "ensureHdShellPly failed for ${photoFile.name}: ${err.message}")
            }.getOrDefault(false)

            if (ok && shellFile.exists() && shellFile.length() > 1024L) {
                appendLog("双高斯高清外壳完成: ${shellFile.name} (${shellFile.length() / (1024 * 1024)} MB)")
                shellFile
            } else {
                null
            }
        }
    }

    fun findHd1PlyForPhoto(photo: File): File? {
        val base = photo.nameWithoutExtension
        val hd1File = File(outputsHd1Dir(), "${base}_hd1.ply")
        return hd1File.takeIf { it.exists() && it.length() > 1024L }
    }

    suspend fun ensureHd1EnhancedPly(photoFile: File, basePly: File): File = hd1Mutex.withLock {
        withContext(Dispatchers.IO) {
            findHd1PlyForPhoto(photoFile)?.let { return@withContext it }
            if (!photoFile.exists() || !basePly.exists() || basePly.length() <= 1024L) {
                return@withContext basePly
            }

            val hd1File = File(outputsHd1Dir(), "${photoFile.nameWithoutExtension}_hd1.ply")
            val ok = runCatching {
                val rawBmp = BitmapFactory.decodeFile(photoFile.absolutePath)
                    ?: throw IllegalStateException("decodeFile returned null")
                val orientation = runCatching {
                    ExifInterface(photoFile.absolutePath)
                        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                val matrix = Matrix()
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                }
                val orientedBmp = if (!matrix.isIdentity) {
                    Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
                        .also { if (it !== rawBmp) rawBmp.recycle() }
                } else {
                    rawBmp
                }

                val maxSide = 2560
                val srcW = orientedBmp.width
                val srcH = orientedBmp.height
                val finalBmp = if (maxOf(srcW, srcH) > maxSide) {
                    val ratio = maxSide.toFloat() / maxOf(srcW, srcH).toFloat()
                    val dstW = (srcW * ratio).toInt().coerceAtLeast(16)
                    val dstH = (srcH * ratio).toInt().coerceAtLeast(16)
                    Bitmap.createScaledBitmap(orientedBmp, dstW, dstH, true)
                        .also { if (it !== orientedBmp) orientedBmp.recycle() }
                } else {
                    orientedBmp
                }

                val w = finalBmp.width
                val h = finalBmp.height
                val pixels = IntArray(w * h)
                finalBmp.getPixels(pixels, 0, w, 0, 0, w, h)
                finalBmp.recycle()

                val rgbBytes = ByteArray(w * h * 3)
                var outIdx = 0
                for (px in pixels) {
                    rgbBytes[outIdx++] = ((px shr 16) and 0xFF).toByte()
                    rgbBytes[outIdx++] = ((px shr 8) and 0xFF).toByte()
                    rgbBytes[outIdx++] = (px and 0xFF).toByte()
                }

                QnnJni.nativeEnhancePlyWithHdPhoto(
                    inPlyPath = basePly.absolutePath,
                    outPlyPath = hd1File.absolutePath,
                    rgbBytes = rgbBytes,
                    imgW = w,
                    imgH = h
                )
            }.onFailure { err ->
                Log.w(TAG, "ensureHd1EnhancedPly failed for ${photoFile.name}: ${err.message}")
            }.getOrDefault(false)

            if (ok && hd1File.exists() && hd1File.length() > 1024L) {
                appendLog("路线1高清增强完成: ${hd1File.name} (${hd1File.length() / (1024 * 1024)} MB)")
                hd1File
            } else {
                basePly
            }
        }
    }

    fun savePendingPreview(): File? = synchronized(fileLock) {
        val src = pendingPlyRef?.takeIf { it.exists() && it.length() > 1024L } ?: return@synchronized null
        val photo = pendingPhotoRef ?: return@synchronized null
        val dest = File(outputsDir(), "${photo.nameWithoutExtension}.ply")
        if (dest.exists()) dest.delete()
        val moved = src.renameTo(dest)
        if (!moved) {
            src.copyTo(dest, overwrite = true)
            src.delete()
        }
        fun moveSidecar(tempFile: File, destFile: File) {
            if (!tempFile.exists()) return
            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        }
        moveSidecar(projectiveMeshGlbFile(src), projectiveMeshGlbFile(dest))
        moveSidecar(projectiveMeshAlphaFile(src), projectiveMeshAlphaFile(dest))
        moveSidecar(volumetricMeshGlbFile(src), volumetricMeshGlbFile(dest))
        moveSidecar(volumetricMeshAlphaFile(src), volumetricMeshAlphaFile(dest))
        // Clear any legacy optimized duplicate for same photo
        File(outputsDir(), "${photo.nameWithoutExtension}_opt.ply").takeIf { it.exists() }?.delete()
        pendingPlyRef = null
        pendingPhotoRef = null
        appendLog("已确认保存 3D 缓存: ${dest.name} (${dest.length() / (1024 * 1024)} MB)")
        refreshAssetsAndFiles()
        dest
    }

    fun discardPendingPreview(): Boolean = synchronized(fileLock) {
        val hadPending = pendingPlyRef != null || tempPreviewPlyFile().exists()
        tempOutputsDir().listFiles()?.forEach { it.delete() }
        pendingPlyRef = null
        pendingPhotoRef = null
        if (hadPending) {
            appendLog("已丢弃当前临时 3D 预览")
        }
        refreshAssetsAndFiles()
        hadPending
    }

    fun deleteSavedPlyForPhoto(photo: File): List<String> = synchronized(fileLock) {
        val base = photo.nameWithoutExtension
        val removed = mutableListOf<String>()
        listOf(
            File(outputsDir(), "${base}_opt.ply"),
            File(outputsDir(), "$base.ply"),
            File(outputsDir(), "${base}_pmesh_v5.glb"),
            File(outputsDir(), "${base}_pmesh_v5.alpha"),
            File(outputsDir(), "${base}_pmesh_v4.glb"),
            File(outputsDir(), "${base}_pmesh_v4.alpha"),
            File(outputsDir(), "${base}_pmesh_v3.glb"),
            File(outputsDir(), "${base}_pmesh_v3.alpha"),
            File(outputsDir(), "${base}_pmesh_v2.glb"),
            File(outputsDir(), "${base}_pmesh_v2.alpha"),
            File(outputsDir(), "${base}_pmesh.glb"),
            File(outputsDir(), "${base}_pmesh.alpha"),
            File(outputsDir(), "${base}_vmesh_v7.glb"),
            File(outputsDir(), "${base}_vmesh_v7.alpha"),
            File(outputsDir(), "${base}_vmesh_v6.glb"),
            File(outputsDir(), "${base}_vmesh_v6.alpha"),
            File(outputsDir(), "${base}_vmesh_v5.glb"),
            File(outputsDir(), "${base}_vmesh_v5.alpha"),
            File(outputsDir(), "${base}_vmesh_v4.glb"),
            File(outputsDir(), "${base}_vmesh_v4.alpha"),
            File(outputsDir(), "${base}_vmesh_v3.glb"),
            File(outputsDir(), "${base}_vmesh_v3.alpha"),
            File(outputsDir(), "${base}_vmesh_v3_fg60.glb"),
            File(outputsDir(), "${base}_vmesh_v3_fg60.alpha"),
            File(outputsDir(), "${base}_vmesh.glb"),
            File(outputsDir(), "${base}_vmesh.alpha"),
            File(outputsDir(), "${base}_vmesh_fg60.glb"),
            File(outputsDir(), "${base}_vmesh_fg60.alpha"),
            File(outputsDir(), "${base}_vmesh_fg42.glb"),
            File(outputsDir(), "${base}_vmesh_fg42.alpha"),
            File(outputsHd1Dir(), "${base}_hd1.ply"),
            File(outputsHd2Dir(), "${base}_hd_shell.ply")
        ).forEach { f ->
            if (f.exists()) {
                val path = f.absolutePath
                if (f.delete()) removed.add(path)
            }
        }
        if (pendingPhotoRef?.absolutePath == photo.absolutePath) {
            tempOutputsDir().listFiles()?.forEach { it.delete() }
            pendingPlyRef = null
            pendingPhotoRef = null
        }
        if (removed.isNotEmpty()) {
            appendLog("已删除 ${photo.name} 的 3D 缓存")
        }
        refreshAssetsAndFiles()
        removed
    }

    fun deletePhotoAndCache(photo: File): List<String> = synchronized(fileLock) {
        val removed = deleteSavedPlyForPhoto(photo).toMutableList()
        val photosRoot = runCatching { photosDir().canonicalPath }.getOrNull()
        val targetPath = runCatching { photo.canonicalPath }.getOrNull()
        if (photosRoot != null && targetPath != null && targetPath.startsWith(photosRoot)) {
            if (photo.exists() && photo.delete()) {
                removed.add(photo.absolutePath)
                appendLog("已删除图片与缓存: ${photo.name}")
            }
        }
        refreshAssetsAndFiles()
        removed
    }

    fun deletePhoto(photo: File): Boolean = synchronized(fileLock) {
        val photosRoot = runCatching { photosDir().canonicalFile }.getOrNull() ?: return@synchronized false
        val targetFile = runCatching { photo.canonicalFile }.getOrNull() ?: return@synchronized false
        if (targetFile.parentFile != photosRoot) return@synchronized false
        deleteSavedPlyForPhoto(photo)
        val deleted = !targetFile.exists() || targetFile.delete()
        if (deleted) {
            appendLog("已安全删除照片: ${photo.name}")
            refreshAssetsAndFiles()
        }
        deleted
    }

    fun clearAllSavedPlyCaches(): Int = synchronized(fileLock) {
        var count = 0
        outputsDir().listFiles()?.forEach { f ->
            val isCache = f.extension.lowercase() == "ply" ||
                f.name.endsWith("_pmesh_v5.glb") ||
                f.name.endsWith("_pmesh_v5.alpha") ||
                f.name.endsWith("_pmesh_v4.glb") ||
                f.name.endsWith("_pmesh_v4.alpha") ||
                f.name.endsWith("_pmesh_v3.glb") ||
                f.name.endsWith("_pmesh_v3.alpha") ||
                f.name.endsWith("_pmesh_v2.glb") ||
                f.name.endsWith("_pmesh_v2.alpha") ||
                f.name.endsWith("_pmesh.glb") ||
                f.name.endsWith("_pmesh.alpha") ||
                f.name.endsWith("_vmesh_v7.glb") ||
                f.name.endsWith("_vmesh_v7.alpha") ||
                f.name.endsWith("_vmesh_v6.glb") ||
                f.name.endsWith("_vmesh_v6.alpha") ||
                f.name.endsWith("_vmesh_v5.glb") ||
                f.name.endsWith("_vmesh_v5.alpha") ||
                f.name.endsWith("_vmesh_v4.glb") ||
                f.name.endsWith("_vmesh_v4.alpha") ||
                f.name.endsWith("_vmesh_v3.glb") ||
                f.name.endsWith("_vmesh_v3.alpha") ||
                f.name.endsWith("_vmesh_v3_fg60.glb") ||
                f.name.endsWith("_vmesh_v3_fg60.alpha") ||
                f.name.endsWith("_vmesh.glb") ||
                f.name.endsWith("_vmesh.alpha") ||
                f.name.endsWith("_vmesh_fg60.glb") ||
                f.name.endsWith("_vmesh_fg60.alpha")
            if (f.isFile && isCache && f.delete()) {
                count++
            }
        }
        tempOutputsDir().listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) {
                count++
            }
        }
        pendingPlyRef = null
        pendingPhotoRef = null
        appendLog("已清空所有 3D 缓存 (共移除 $count 个文件)")
        refreshAssetsAndFiles()
        count
    }

    fun clearUnfavoritedSavedPlyCaches(favoritePhotoNames: Set<String>): Int = synchronized(fileLock) {
        val protectedBases = favoritePhotoNames.map { File(it).nameWithoutExtension }.toSet()
        var count = 0
        outputsDir().listFiles()?.forEach { f ->
            val isCache = f.extension.lowercase() == "ply" ||
                f.name.endsWith("_pmesh_v5.glb") ||
                f.name.endsWith("_pmesh_v5.alpha") ||
                f.name.endsWith("_pmesh_v4.glb") ||
                f.name.endsWith("_pmesh_v4.alpha") ||
                f.name.endsWith("_pmesh_v3.glb") ||
                f.name.endsWith("_pmesh_v3.alpha") ||
                f.name.endsWith("_pmesh_v2.glb") ||
                f.name.endsWith("_pmesh_v2.alpha") ||
                f.name.endsWith("_pmesh.glb") ||
                f.name.endsWith("_pmesh.alpha") ||
                f.name.endsWith("_vmesh_v7.glb") ||
                f.name.endsWith("_vmesh_v7.alpha") ||
                f.name.endsWith("_vmesh_v6.glb") ||
                f.name.endsWith("_vmesh_v6.alpha") ||
                f.name.endsWith("_vmesh_v5.glb") ||
                f.name.endsWith("_vmesh_v5.alpha") ||
                f.name.endsWith("_vmesh_v4.glb") ||
                f.name.endsWith("_vmesh_v4.alpha") ||
                f.name.endsWith("_vmesh_v3.glb") ||
                f.name.endsWith("_vmesh_v3.alpha") ||
                f.name.endsWith("_vmesh_v3_fg60.glb") ||
                f.name.endsWith("_vmesh_v3_fg60.alpha") ||
                f.name.endsWith("_vmesh.glb") ||
                f.name.endsWith("_vmesh.alpha") ||
                f.name.endsWith("_vmesh_fg60.glb") ||
                f.name.endsWith("_vmesh_fg60.alpha")
            if (f.isFile && isCache) {
                val base = f.nameWithoutExtension
                    .removeSuffix("_opt")
                    .removeSuffix("_pmesh_v5")
                    .removeSuffix("_pmesh_v4")
                    .removeSuffix("_pmesh_v3")
                    .removeSuffix("_pmesh_v2")
                    .removeSuffix("_pmesh")
                    .removeSuffix("_vmesh_v7")
                    .removeSuffix("_vmesh_v6")
                    .removeSuffix("_vmesh_v5")
                    .removeSuffix("_vmesh_v4")
                    .removeSuffix("_vmesh_v3_fg60")
                    .removeSuffix("_vmesh_v3")
                    .removeSuffix("_vmesh_fg60")
                    .removeSuffix("_vmesh")
                if (base !in protectedBases && f.delete()) {
                    count++
                }
            }
        }
        tempOutputsDir().listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) {
                count++
            }
        }
        pendingPlyRef = null
        pendingPhotoRef = null
        appendLog("已清理未收藏 3D 缓存 (共移除 $count 个文件)")
        refreshAssetsAndFiles()
        count
    }

    fun importPhotoFromUri(uri: Uri): File? = synchronized(fileLock) {
        val rawName = queryDisplayName(uri) ?: "album_${timestampSuffix()}.jpg"
        val target = allocateUniquePhotoFile(rawName)
        return@synchronized runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: error("无法读取相册文件流")
            if (!target.exists() || target.length() < 128L) {
                target.delete()
                error("导入的图片文件为空")
            }
            appendLog("从本地相册导入图片: ${target.name} (${target.length() / 1024} KB)")
            refreshAssetsAndFiles()
            target
        }.onFailure {
            Log.e(TAG, "importPhotoFromUri failed: ${it.message}", it)
            if (target.exists()) target.delete()
        }.getOrNull()
    }

    fun importDlcModelsFromTreeUri(treeUri: Uri): Pair<Int, Int> {
        cancelModelDownload()
        val matched = mutableListOf<Pair<String, Uri>>()

        fun scanDir(dirDocId: String, depth: Int) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            runCatching {
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                        val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < 1) scanDir(childId, depth + 1)
                            continue
                        }
                        val lower = name.lowercase()
                        val slot = MODEL_SLOTS.firstOrNull { s ->
                            lower == "$s.dlc" ||
                                (lower.startsWith(s) && lower.endsWith(".dlc") &&
                                    (lower.length == s.length + 4 || lower[s.length] in charArrayOf(' ', '(', '_', '-')))
                        } ?: continue
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        matched.add(slot to docUri)
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "scanDir failed for $dirDocId: ${err.message}")
            }
        }

        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (rootDocId != null) {
            scanDir(rootDocId, 0)
        }
        if (matched.isEmpty()) {
            return 0 to _uiState.value.readyDlcCount
        }

        val targetDir = modelsDir()
        var importedCount = 0
        val seenSlots = mutableSetOf<String>()
        synchronized(fileLock) {
            for ((slot, docUri) in matched) {
                if (!seenSlots.add(slot)) continue
                val destFile = File(targetDir, "$slot.dlc")
                val tmpFile = File(targetDir, "$slot.dlc.import.tmp")
                val partFile = File(targetDir, "$slot.dlc.part")
                runCatching {
                    context.contentResolver.openInputStream(docUri)?.use { input ->
                        tmpFile.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    } ?: error("无法读取文件流")
                    if (!tmpFile.exists() || tmpFile.length() < 1024L * 1024L) {
                        tmpFile.delete()
                        error("文件过小或损坏: $slot.dlc")
                    }
                    if (destFile.exists()) destFile.delete()
                    if (!tmpFile.renameTo(destFile)) {
                        tmpFile.copyTo(destFile, overwrite = true)
                        tmpFile.delete()
                    }
                    // Delete any partial download for this same slot so disk space isn't wasted
                    if (partFile.exists()) runCatching { partFile.delete() }
                    importedCount++
                    appendLog("从文件夹导入模型: ${destFile.name} (${destFile.length() / (1024 * 1024)} MB)")
                }.onFailure { err ->
                    runCatching { tmpFile.delete() }
                    Log.w(TAG, "importDlcModelsFromTreeUri failed for $slot: ${err.message}")
                }
            }
        }
        refreshAssetsAndFiles()
        val ready = _uiState.value.readyDlcCount
        if (isModelEngineReady() && !isModelEngineCompiled()) {
            precompileModelsForDevice()
        }
        return importedCount to ready
    }

    fun importDlcModelsFromUris(uris: List<Uri>): Pair<Int, Int> {
        if (uris.isEmpty()) return 0 to _uiState.value.readyDlcCount
        cancelModelDownload()
        val targetDir = modelsDir()
        var importedCount = 0
        synchronized(fileLock) {
            for (uri in uris) {
                val rawName = queryDisplayName(uri)?.trim().orEmpty()
                val lower = rawName.lowercase()
                val matchedSlot = MODEL_SLOTS.firstOrNull { slot ->
                    lower == "$slot.dlc" ||
                        (lower.startsWith(slot) && lower.endsWith(".dlc") &&
                            (lower.length == slot.length + 4 || lower[slot.length] in charArrayOf(' ', '(', '_', '-')))
                } ?: continue
                val destFile = File(targetDir, "$matchedSlot.dlc")
                val tmpFile = File(targetDir, "$matchedSlot.dlc.import.tmp")
                val partFile = File(targetDir, "$matchedSlot.dlc.part")
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        tmpFile.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    } ?: error("无法读取文件流")
                    if (!tmpFile.exists() || tmpFile.length() < 1024L * 1024L) {
                        tmpFile.delete()
                        error("文件过小或损坏: $rawName")
                    }
                    if (destFile.exists()) destFile.delete()
                    if (!tmpFile.renameTo(destFile)) {
                        tmpFile.copyTo(destFile, overwrite = true)
                        tmpFile.delete()
                    }
                    if (partFile.exists()) runCatching { partFile.delete() }
                    importedCount++
                    appendLog("从本地文件导入模型: ${destFile.name} (${destFile.length() / (1024 * 1024)} MB)")
                }.onFailure { err ->
                    runCatching { tmpFile.delete() }
                    Log.w(TAG, "importDlcModelsFromUris failed for $rawName: ${err.message}")
                }
            }
        }
        refreshAssetsAndFiles()
        val ready = _uiState.value.readyDlcCount
        if (isModelEngineReady() && !isModelEngineCompiled()) {
            precompileModelsForDevice()
        }
        return importedCount to ready
    }

    fun saveUploadedPhotoBytes(rawName: String?, bytes: ByteArray): File = synchronized(fileLock) {
        val target = allocateUniquePhotoFile(rawName ?: "phone_${timestampSuffix()}.jpg")
        target.writeBytes(bytes)
        appendLog("收到手机传图: ${target.name} (${bytes.size / 1024} KB)")
        refreshAssetsAndFiles()
        target
    }

    private fun allocateUniquePhotoFile(rawName: String): File {
        val allowed = setOf("jpg", "jpeg", "png", "webp", "bmp")
        val cleaned = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "photo_${timestampSuffix()}.jpg" }
        val ext = cleaned.substringAfterLast('.', "").lowercase()
        val normalizedName = if (ext in allowed) cleaned else "${cleaned.substringBeforeLast('.')}.jpg"
        var candidate = File(photosDir(), normalizedName)
        if (candidate.exists()) {
            val base = candidate.nameWithoutExtension
            val finalExt = candidate.extension.ifBlank { "jpg" }
            candidate = File(photosDir(), "${base}_${timestampSuffix()}.$finalExt")
        }
        return candidate
    }

    private fun timestampSuffix(): String =
        SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
    }.getOrNull()

    private fun findDlcFile(slot: String): File? {
        val candidates = listOf(
            File(modelsDir(), "$slot.dlc"),
            File(baseExternalDir(), "models/$slot.dlc"),
            File(baseExternalDir(), "sharp_models/dlc/$slot.dlc"),
            File("/sdcard/SpatialModels/$slot.dlc"),
            File("/sdcard/Download/SpatialModels/$slot.dlc"),
            File("/sdcard/Download/$slot.dlc")
        )
        return candidates.firstOrNull { it.exists() && it.canRead() && it.length() > 1024L }
    }

    private fun appendLog(line: String) {
        Log.i(TAG, line)
        _uiState.update { state ->
            val updated = (state.logs + line).takeLast(16)
            state.copy(logs = updated)
        }
    }

    private fun ensureQnnInitialized(): String {
        if (qnnInitialized && detectedArch.isNotBlank()) {
            return detectedArch
        }
        runCatching { QnnJni.setProgressCallback(this) }

        val libDir = context.applicationInfo.nativeLibraryDir
        appendLog("探测 HTP 架构 (libDir=$libDir)...")
        val arch = QnnJni.probeHtpArch(libDir)
        if (arch.isBlank()) {
            throw IllegalStateException("未探测到高通 HTP NPU 架构，请检查 libQnnHtp.so / libcdsprpc.so")
        }
        detectedArch = arch
        appendLog("检测到高通 Hexagon HTP 架构: $arch")

        // Locked MAX voltage corner for fastest compilation and inference
        QnnJni.setPerfConfig(
            type = 0,
            lockedCorner = 0xA0,
            minCorner = 0x60,
            targetCorner = 0xA0,
            maxCorner = 0xA0,
            dcvsMode = 0x1
        )

        val skelDir = SkelExtractor.extractSkel(context, arch)
            ?: throw IllegalStateException("提取 Skel 失败: 缺少 $arch 对应的 libQnnHtp${arch}Skel.so")
        appendLog("已提取 Skel: $skelDir")

        val ok = QnnJni.nativeInit(libDir, skelDir, arch)
        if (!ok) {
            throw IllegalStateException("QNN nativeInit($arch) 失败")
        }
        qnnInitialized = true
        _uiState.update { it.copy(htpArch = arch, qnnInitialized = true) }
        appendLog("QNN HTP $arch 运行时初始化成功")
        refreshAssetsAndFiles()
        return arch
    }

    suspend fun convertPhoto(
        photoFile: File,
        optimizePly: Boolean = true,
        saveDirectly: Boolean = true,
        onPlyGenerated: ((File) -> Unit)? = null
    ): Result<File> = runMutex.withLock {
        withContext(Dispatchers.IO) {
            val startTime = System.currentTimeMillis()
            val loadedSlots = mutableListOf<String>()
            try {
                if (!photoFile.exists()) {
                    throw IllegalArgumentException("照片文件不存在: ${photoFile.absolutePath}")
                }

                _uiState.update {
                    it.copy(
                        isRunning = true,
                        convertingPhotoPath = photoFile.absolutePath,
                        currentStage = "初始化 QNN HTP",
                        progress = 0.02f,
                        progressDetail = photoFile.name,
                        errorMessage = null
                    )
                }
                appendLog("=== 开始端侧 3D 高斯重建: ${photoFile.name} ===")

                val arch = ensureQnnInitialized()
                val bDir = binDir(arch)

                // Step 1: Ensure all 5 DLCs are compiled to .bin for this HTP arch
                val binFiles = mutableMapOf<String, File>()
                for ((idx, slot) in MODEL_SLOTS.withIndex()) {
                    val binFile = File(bDir, "$slot.bin")
                    val binValid = binFile.exists() && QnnJni.validateModelFile(binFile.absolutePath, "bin") == null
                    if (!binValid) {
                        val dlcFile = findDlcFile(slot)
                            ?: throw IllegalStateException("缺少模型 $slot.dlc，请在设置→模型管理一键下载，或放入 /sdcard/SpatialModels/")
                        if (dlcFile.length() < 1024L) {
                            throw IllegalStateException("$slot.dlc 文件过小或已损坏 (${dlcFile.length()} B)")
                        }
                        _uiState.update {
                            it.copy(
                                currentStage = "首次编译 DLC → HTP $arch (${idx + 1}/5)",
                                progress = 0.05f + 0.25f * (idx / 5f),
                                progressDetail = "正在编译 $slot.dlc（首次耗时较长，后续秒加载）..."
                            )
                        }
                        appendLog("首次编译 $slot.dlc -> ${binFile.name} ...")
                        val tComp = System.currentTimeMillis()
                        val compiled = QnnJni.compileDlc(slot, dlcFile.absolutePath, binFile.absolutePath)
                        if (!compiled) {
                            throw IllegalStateException("编译 $slot.dlc 失败")
                        }
                        appendLog("编译完成 $slot.bin (${System.currentTimeMillis() - tComp} ms, ${binFile.length() / (1024 * 1024)} MB)")
                    }
                    binFiles[slot] = binFile
                }
                refreshAssetsAndFiles()

                // Step 2: Prepare workspace
                val workDir = File(context.cacheDir, "sharp_work")
                if (workDir.exists()) workDir.deleteRecursively()
                workDir.mkdirs()

                // Step 3: Preprocess image
                _uiState.update {
                    it.copy(
                        currentStage = "图像预处理 & EXIF 解析",
                        progress = 0.32f,
                        progressDetail = photoFile.name
                    )
                }
                val ext = photoFile.extension.lowercase()
                val prepInputFile = if (ext in setOf("jpg", "jpeg", "png", "bmp")) {
                    photoFile
                } else {
                    val converted = File(workDir, "decoded_input.jpg")
                    val rawBmp = BitmapFactory.decodeFile(photoFile.absolutePath)
                        ?: throw IllegalStateException("无法解码图片格式: ${photoFile.name}")
                    val orientation = runCatching {
                        ExifInterface(photoFile.absolutePath)
                            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                    val matrix = Matrix()
                    when (orientation) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                    }
                    val finalBmp = if (!matrix.isIdentity) {
                        Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
                            .also { if (it !== rawBmp) rawBmp.recycle() }
                    } else {
                        rawBmp
                    }
                    converted.outputStream().use { fos ->
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                    }
                    finalBmp.recycle()
                    appendLog("已将 ${ext.uppercase()} 转码为 JPEG (${converted.length() / 1024} KB)")
                    converted
                }
                val imageRaw = File(workDir, "image.raw")
                val meta = QnnJni.prepImage(prepInputFile.absolutePath, imageRaw.absolutePath)
                    ?: throw IllegalStateException("prepImage 解码/预处理失败: ${photoFile.name}")
                val fpx = meta[0]
                val origW = meta[2].toInt()
                val origH = meta[3].toInt()
                appendLog("预处理完成: ${origW}x${origH}, f_px=${"%.1f".format(fpx)}")

                // Step 4: Split patches (pre)
                _uiState.update {
                    it.copy(
                        currentStage = "切分图像块 (35 Patches)",
                        progress = 0.36f,
                        progressDetail = "1536x1536 -> 35x384x384"
                    )
                }
                if (!QnnJni.runPre(imageRaw.absolutePath, workDir.absolutePath)) {
                    throw IllegalStateException("runPre 失败")
                }

                // Step 5: PE (35 patches)
                _uiState.update {
                    it.copy(
                        currentStage = "HTP 推理: Patch Encoder",
                        progress = 0.40f,
                        progressDetail = "加载 pe.bin..."
                    )
                }
                val peBin = binFiles.getValue("pe")
                if (!QnnJni.loadContextBinary("pe", peBin.absolutePath)) {
                    throw IllegalStateException("加载 pe.bin 失败")
                }
                loadedSlots.add("pe")
                if (!QnnJni.runPatchEncoder(workDir.absolutePath)) {
                    throw IllegalStateException("runPatchEncoder 失败")
                }
                QnnJni.freeModel("pe")
                loadedSlots.remove("pe")

                // Step 6: IE
                _uiState.update {
                    it.copy(
                        currentStage = "HTP 推理: Image Encoder",
                        progress = 0.65f,
                        progressDetail = "加载 ie.bin..."
                    )
                }
                val ieBin = binFiles.getValue("ie")
                if (!QnnJni.loadContextBinary("ie", ieBin.absolutePath)) {
                    throw IllegalStateException("加载 ie.bin 失败")
                }
                loadedSlots.add("ie")
                if (!QnnJni.runImageEncoder(workDir.absolutePath)) {
                    throw IllegalStateException("runImageEncoder 失败")
                }
                QnnJni.freeModel("ie")
                loadedSlots.remove("ie")

                // Step 7: Merge
                _uiState.update {
                    it.copy(
                        currentStage = "特征融合 (Merge 6 尺度)",
                        progress = 0.72f,
                        progressDetail = "合并 PE 与 IE 输出"
                    )
                }
                val peOutDir = File(workDir, "out_pe")
                val ieOutDir = File(workDir, "out_ie")
                if (!QnnJni.runMerge(workDir.absolutePath, peOutDir.absolutePath, ieOutDir.absolutePath)) {
                    throw IllegalStateException("runMerge 失败")
                }

                // Step 8: REST Seg A / B / C
                _uiState.update {
                    it.copy(
                        currentStage = "HTP 推理: REST Seg A (特征融合)",
                        progress = 0.76f,
                        progressDetail = "加载 rest_a.bin..."
                    )
                }
                if (!QnnJni.loadContextBinary("rest_a", binFiles.getValue("rest_a").absolutePath)) {
                    throw IllegalStateException("加载 rest_a.bin 失败")
                }
                loadedSlots.add("rest_a")
                if (!QnnJni.runRestSegA(workDir.absolutePath)) {
                    throw IllegalStateException("runRestSegA 失败")
                }
                QnnJni.freeModel("rest_a")
                loadedSlots.remove("rest_a")

                _uiState.update {
                    it.copy(
                        currentStage = "HTP 推理: REST Seg B (视差估计)",
                        progress = 0.82f,
                        progressDetail = "加载 rest_b.bin..."
                    )
                }
                if (!QnnJni.loadContextBinary("rest_b", binFiles.getValue("rest_b").absolutePath)) {
                    throw IllegalStateException("加载 rest_b.bin 失败")
                }
                loadedSlots.add("rest_b")
                if (!QnnJni.runRestSegB(workDir.absolutePath)) {
                    throw IllegalStateException("runRestSegB 失败")
                }
                QnnJni.freeModel("rest_b")
                loadedSlots.remove("rest_b")

                _uiState.update {
                    it.copy(
                        currentStage = "HTP 推理: REST Seg C (高斯增量)",
                        progress = 0.88f,
                        progressDetail = "加载 rest_c.bin..."
                    )
                }
                if (!QnnJni.loadContextBinary("rest_c", binFiles.getValue("rest_c").absolutePath)) {
                    throw IllegalStateException("加载 rest_c.bin 失败")
                }
                loadedSlots.add("rest_c")
                if (!QnnJni.runRestSegC(workDir.absolutePath, fpx, origW)) {
                    throw IllegalStateException("runRestSegC 失败")
                }
                QnnJni.freeModel("rest_c")
                loadedSlots.remove("rest_c")

                // Step 9: Post -> PLY (temporary preview unless saveDirectly=true)
                _uiState.update {
                    it.copy(
                        currentStage = "生成 3D 高斯点云 (.ply)",
                        progress = 0.93f,
                        progressDetail = "反投影 & 写入 PLY..."
                    )
                }
                val outPly = if (saveDirectly) {
                    val suffix = if (optimizePly) "_opt" else ""
                    File(outputsDir(), "${photoFile.nameWithoutExtension}$suffix.ply")
                } else {
                    synchronized(fileLock) {
                        tempOutputsDir().listFiles()?.forEach { it.delete() }
                    }
                    tempPreviewPlyFile()
                }
                if (!QnnJni.runPost(workDir.absolutePath, fpx, origW, origH, outPly.absolutePath)) {
                    throw IllegalStateException("runPost 生成 PLY 失败")
                }
                appendLog("原始 PLY 生成完成: ${outPly.name} (${outPly.length() / (1024 * 1024)} MB)")

                if (optimizePly) {
                    val scheme = ACTIVE_SCHEME
                    _uiState.update {
                        it.copy(
                            currentStage = when (scheme) {
                                OptimizeScheme.SCHEME_A2 -> "边缘羽化 & 方案A2 纯后景补洞保真"
                                OptimizeScheme.SCHEME_A -> "边缘羽化 & 方案A 零合并锐度保真"
                                OptimizeScheme.SCHEME_B -> "边缘裁切 & 方案B 去噪合并"
                            },
                            progress = 0.96f,
                            progressDetail = scheme.label
                        )
                    }
                    val optOk = QnnJni.nativeOptimizePly(
                        plyPath = outPly.absolutePath,
                        mergeK = scheme.mergeK,
                        mergeRatio = scheme.mergeRatio,
                        mergeCap = scheme.mergeCap,
                        pruneThreshold = scheme.pruneThreshold,
                        sorNeighbors = scheme.sorNeighbors,
                        sorStdRatio = scheme.sorStdRatio
                    )
                    if (optOk) {
                        appendLog("点云优化完成: ${outPly.name} (${outPly.length() / (1024 * 1024)} MB)")
                    } else {
                        appendLog("点云优化跳过/失败，保留原始 PLY")
                    }
                }

                _uiState.update {
                    it.copy(
                        currentStage = "生成 4K 投影网格缓存 (.glb)",
                        progress = 0.98f,
                        progressDetail = photoFile.name
                    )
                }
                runCatching { buildProjectiveMeshCacheForPly(photoFile, outPly) }
                runCatching { buildVolumetricMeshCacheForPly(photoFile, outPly) }

                if (saveDirectly) {
                    val oppositeName = if (optimizePly) {
                        "${photoFile.nameWithoutExtension}.ply"
                    } else {
                        "${photoFile.nameWithoutExtension}_opt.ply"
                    }
                    File(outputsDir(), oppositeName).takeIf { it.exists() }?.delete()
                    pendingPhotoRef = null
                    pendingPlyRef = null
                } else {
                    pendingPhotoRef = photoFile
                    pendingPlyRef = outPly
                }

                val elapsed = System.currentTimeMillis() - startTime
                appendLog("=== 重建完成! 总耗时 ${"%.2f".format(elapsed / 1000f)}s -> ${outPly.name} ===")

                refreshAssetsAndFiles()
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        convertingPhotoPath = null,
                        currentStage = if (saveDirectly) {
                            "已生成并保存 (${"%.1f".format(elapsed / 1000f)}s)"
                        } else {
                            "临时 3D 预览就绪 (${"%.1f".format(elapsed / 1000f)}s · 待确认保存)"
                        },
                        progress = 1.0f,
                        progressDetail = photoFile.name,
                        lastElapsedMs = elapsed,
                        lastPlyPath = outPly.absolutePath,
                        lastPlyPointEstimate = "${outPly.length() / (1024 * 1024)} MB"
                    )
                }
                onPlyGenerated?.invoke(outPly)
                Result.success(outPly)
            } catch (t: Throwable) {
                Log.e(TAG, "Pipeline failed", t)
                for (slot in loadedSlots) {
                    runCatching { QnnJni.freeModel(slot) }
                }
                runCatching { QnnJni.clearRestCache() }
                val msg = t.message ?: t.toString()
                appendLog("ERROR: $msg")
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        convertingPhotoPath = null,
                        currentStage = "失败",
                        errorMessage = msg
                    )
                }
                Result.failure(t)
            }
        }
    }

    override fun onStageStart(stageId: Int, stageName: String) {
        Log.i(TAG, "onStageStart[$stageId]: $stageName")
    }

    override fun onProgress(stageId: Int, current: Int, total: Int, elapsedMs: Long, detail: String) {
        if (stageId == 2 && total > 0) {
            val frac = current.toFloat() / total.toFloat()
            _uiState.update {
                it.copy(
                    progress = 0.40f + 0.25f * frac,
                    progressDetail = "$detail ($current/$total)"
                )
            }
        }
    }

    override fun onStageComplete(stageId: Int, stageName: String, elapsedMs: Long) {
        appendLog("阶段完成 [$stageName]: ${elapsedMs}ms")
    }

    override fun onLog(level: Int, message: String) {
        if (level >= 1) {
            Log.i(TAG, "[native:$level] $message")
        }
    }

    override fun onError(stageId: Int, message: String) {
        appendLog("Native错误 [$stageId]: $message")
    }
}
