package com.yuha.picosharpqnn.qnn

import android.content.Context
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

enum class ModelDownloadChannel(
    val label: String,
    val shortLabel: String,
    val resolveBaseUrl: String,
    val webPageUrl: String,
    val isPrecompiledBin: Boolean = false
) {
    MODELSCOPE_PRECOMPILED(
        label = "魔搭主力 · 免编译",
        shortLabel = "魔搭国内主力 (免编译)",
        resolveBaseUrl = "https://modelscope.cn/models/yuhacrows/sp-pkg-9f4k2m/resolve/master/bin/v81",
        webPageUrl = "",
        isPrecompiledBin = true
    ),
    DOMESTIC_MIRROR(
        label = "HF-Mirror · 备用",
        shortLabel = "国内备用 (HF-Mirror)",
        resolveBaseUrl = "https://hf-mirror.com/kjcpc/ML-Sharp-QNN/resolve/main/dlc/w8a16",
        webPageUrl = "https://hf-mirror.com/kjcpc/ML-Sharp-QNN/tree/main/dlc/w8a16",
        isPrecompiledBin = false
    ),
    HUGGINGFACE_OFFICIAL(
        label = "HuggingFace · 官方",
        shortLabel = "国外官方 (HuggingFace)",
        resolveBaseUrl = "https://huggingface.co/kjcpc/ML-Sharp-QNN/resolve/main/dlc/w8a16",
        webPageUrl = "https://huggingface.co/kjcpc/ML-Sharp-QNN/tree/main/dlc/w8a16",
        isPrecompiledBin = false
    )
}

data class ModelDownloadState(
    val isDownloading: Boolean = false,
    val channel: ModelDownloadChannel = ModelDownloadChannel.MODELSCOPE_PRECOMPILED,
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 5,
    val currentFileName: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = DEFAULT_BIN_TOTAL_BYTES,
    val speedBytesPerSec: Long = 0L,
    val progress: Float = 0f,
    val statusText: String = "",
    val errorMessage: String? = null,
    val completedSuccessfully: Boolean = false
) {
    companion object {
        const val DEFAULT_TOTAL_BYTES: Long = 658_635_400L
        const val DEFAULT_BIN_TOTAL_BYTES: Long = 738_746_464L
    }
}

class ModelDownloadManager(private val context: Context? = null) {

    companion object {
        private const val TAG = "ModelDownloadManager"
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_REDIRECTS = 8
        private const val UI_UPDATE_INTERVAL_MS = 250L

        val MODEL_SPEC_LIST = listOf(
            "rest_b.dlc" to 6_168_688L,
            "rest_c.dlc" to 7_699_320L,
            "rest_a.dlc" to 33_121_552L,
            "ie.dlc" to 305_821_072L,
            "pe.dlc" to 305_824_768L
        )

        val BIN_SPEC_LIST = listOf(
            "rest_c.bin" to 33_029_624L,
            "rest_b.bin" to 36_158_568L,
            "rest_a.bin" to 38_319_600L,
            "ie.bin" to 315_467_600L,
            "pe.bin" to 315_771_072L
        )

        fun specListFor(channel: ModelDownloadChannel): List<Pair<String, Long>> =
            if (channel.isPrecompiledBin) BIN_SPEC_LIST else MODEL_SPEC_LIST
    }

    private val _state = MutableStateFlow(ModelDownloadState())
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    private val downloadLock = Any()
    private val sessionSeq = AtomicLong(0L)

    @Volatile
    private var currentSessionId = 0L

    @Volatile
    private var cancelled = false

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    private fun isSessionCurrent(sessionId: Long): Boolean =
        !cancelled && sessionId == currentSessionId

    private fun updateStateIfCurrent(
        sessionId: Long,
        transform: (ModelDownloadState) -> ModelDownloadState
    ) {
        if (sessionId != currentSessionId) return
        _state.update { current ->
            if (sessionId != currentSessionId) current else transform(current)
        }
    }

    fun setChannel(channel: ModelDownloadChannel) {
        synchronized(downloadLock) {
            if (_state.value.isDownloading || activeJob?.isActive == true) return
            val total = specListFor(channel).sumOf { it.second }
            _state.update { it.copy(channel = channel, totalBytes = total, errorMessage = null) }
        }
    }

    fun startDownload(
        targetDir: File,
        channel: ModelDownloadChannel,
        scope: CoroutineScope,
        existingSlotResolver: (String) -> File?,
        onFinished: () -> Unit
    ) {
        val mySessionId: Long
        synchronized(downloadLock) {
            if (_state.value.isDownloading || activeJob?.isActive == true) {
                Log.i(TAG, "startDownload ignored: session #$currentSessionId already active")
                return
            }
            cancelled = false
            mySessionId = sessionSeq.incrementAndGet()
            currentSessionId = mySessionId
            val specs = specListFor(channel)
            val approxTotal = specs.sumOf { it.second }
            _state.value = ModelDownloadState(
                isDownloading = true,
                channel = channel,
                currentFileIndex = 1,
                totalFiles = specs.size,
                currentFileName = specs.first().first,
                downloadedBytes = 0L,
                totalBytes = approxTotal,
                speedBytesPerSec = 0L,
                progress = 0f,
                statusText = "正在连接 ${channel.shortLabel}...",
                errorMessage = null,
                completedSuccessfully = false
            )

            activeJob = scope.launch(Dispatchers.IO) {
                runDownloadSession(
                    sessionId = mySessionId,
                    targetDir = targetDir,
                    channel = channel,
                    existingSlotResolver = existingSlotResolver,
                    onFinished = onFinished
                )
            }
        }
    }

    private suspend fun runDownloadSession(
        sessionId: Long,
        targetDir: File,
        channel: ModelDownloadChannel,
        existingSlotResolver: (String) -> File?,
        onFinished: () -> Unit
    ) {
        var currentPartFile: File? = null
        val wakeLock = runCatching {
            val pm = context?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SpatialSnap:ModelDownload")?.apply {
                setReferenceCounted(false)
                acquire(60L * 60L * 1000L)
            }
        }.getOrNull()
        try {
            if (!targetDir.exists()) {
                targetDir.mkdirs()
            }
            // Clean up only legacy session-scoped .s<id>.part files; preserve reusable $fileName.part for HTTP Range resume
            targetDir.listFiles()?.forEach { f ->
                if (f.isFile && Regex("""\.s\d+\.part$""").containsMatchIn(f.name)) {
                    runCatching { f.delete() }
                }
            }

            val specs = specListFor(channel)
            val resolvedSizes = specs.map { it.second }.toMutableList()
            var completedBytesOffset = 0L
            var maxProgressSeen = 0f
            var emaSpeedBps = 0.0

            for ((index, spec) in specs.withIndex()) {
                if (!isSessionCurrent(sessionId)) {
                    throw CancellationException("会话已取消")
                }
                val (fileName, approxSize) = spec
                val slotName = fileName.removeSuffix(".bin").removeSuffix(".dlc")
                val targetFile = File(targetDir, fileName)
                val existing = existingSlotResolver(slotName)
                if (existing != null && existing.exists() && existing.length() > 1024L * 1024L) {
                    val size = existing.length()
                    resolvedSizes[index] = size
                    completedBytesOffset += size
                    val totalNow = resolvedSizes.sum().coerceAtLeast(completedBytesOffset)
                    val nextProgress = (completedBytesOffset.toFloat() / totalNow.coerceAtLeast(1L).toFloat())
                        .coerceIn(0f, 1f)
                        .coerceAtLeast(maxProgressSeen)
                    maxProgressSeen = nextProgress
                    updateStateIfCurrent(sessionId) {
                        it.copy(
                            currentFileIndex = index + 1,
                            currentFileName = fileName,
                            downloadedBytes = completedBytesOffset,
                            totalBytes = totalNow,
                            progress = nextProgress,
                            statusText = "已存在 $fileName，自动跳过 (${index + 1}/${specs.size})"
                        )
                    }
                    continue
                }

                val url = "${channel.resolveBaseUrl}/$fileName"
                val partFile = File(targetDir, "$fileName.part")
                currentPartFile = partFile
                var retryAttempt = 0
                val maxAutoRetries = 5
                while (true) {
                    if (!isSessionCurrent(sessionId)) {
                        throw CancellationException("会话已取消")
                    }
                    try {
                var resumeOffset = if (partFile.exists() && partFile.length() > 0L) partFile.length() else 0L

                val preTotal = resolvedSizes.sum().coerceAtLeast(completedBytesOffset + resumeOffset)
                val preProgress = ((completedBytesOffset + resumeOffset).toFloat() / preTotal.coerceAtLeast(1L).toFloat())
                    .coerceIn(0f, 0.995f)
                    .coerceAtLeast(maxProgressSeen)
                maxProgressSeen = preProgress
                updateStateIfCurrent(sessionId) {
                    it.copy(
                        currentFileIndex = index + 1,
                        currentFileName = fileName,
                        downloadedBytes = completedBytesOffset + resumeOffset,
                        totalBytes = preTotal,
                        progress = preProgress,
                        statusText = if (resumeOffset > 0L) {
                            "正在断点续传 $fileName (${index + 1}/${MODEL_SPEC_LIST.size})..."
                        } else {
                            "正在连接 $fileName (${index + 1}/${MODEL_SPEC_LIST.size})..."
                        }
                    )
                }

                var conn = openFollowingRedirects(url, sessionId, resumeOffset)
                try {
                    if (!isSessionCurrent(sessionId)) {
                        throw CancellationException("会话已取消")
                    }
                    var code = conn.responseCode
                    if (code == 416 && resumeOffset > 0L) {
                        // Existing .part is either already complete or out of range; verify or restart cleanly
                        val cr = conn.getHeaderField("Content-Range")
                        val remoteTotalFrom416 = cr?.substringAfter('/', "")?.toLongOrNull()
                        if (remoteTotalFrom416 != null && remoteTotalFrom416 > 1024L && resumeOffset == remoteTotalFrom416) {
                            resolvedSizes[index] = remoteTotalFrom416
                            code = 206
                        } else {
                            runCatching { conn.disconnect() }
                            runCatching { partFile.delete() }
                            resumeOffset = 0L
                            conn = openFollowingRedirects(url, sessionId, 0L)
                            code = conn.responseCode
                        }
                    }
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code：无法下载 $fileName")
                    }

                    val isResumed206 = (code == HttpURLConnection.HTTP_PARTIAL && resumeOffset > 0L)
                    val appendMode = isResumed206
                    val startOffset = if (isResumed206) resumeOffset else 0L
                    val contentRangeTotal = conn.getHeaderField("Content-Range")
                        ?.substringAfter('/', "")
                        ?.toLongOrNull()
                        ?.takeIf { it > 1024L }
                    val contentLen = conn.contentLengthLong.takeIf { it > 0L }
                    val remoteLen = when {
                        contentRangeTotal != null -> contentRangeTotal
                        isResumed206 && contentLen != null -> startOffset + contentLen
                        contentLen != null && contentLen > 1024L -> contentLen
                        else -> approxSize
                    }
                    resolvedSizes[index] = remoteLen
                    val totalNow = resolvedSizes.sum().coerceAtLeast(completedBytesOffset + remoteLen)

                    var fileBytes = startOffset
                    var lastUiTimeMs = System.currentTimeMillis()
                    var intervalBytes = 0L

                    val alreadyFullFrom416 = (isResumed206 && contentRangeTotal != null && startOffset >= contentRangeTotal)
                    if (!alreadyFullFrom416) {
                        conn.inputStream.use { input ->
                            FileOutputStream(partFile, appendMode).use { output ->
                                val buf = ByteArray(BUFFER_BYTES)
                                while (isSessionCurrent(sessionId)) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    fileBytes += read
                                    intervalBytes += read

                                    val nowMs = System.currentTimeMillis()
                                    val deltaMs = nowMs - lastUiTimeMs
                                    if (deltaMs >= UI_UPDATE_INTERVAL_MS) {
                                        val instantBps = (intervalBytes * 1000.0) / deltaMs.coerceAtLeast(1L)
                                        emaSpeedBps = if (emaSpeedBps <= 0.0) {
                                            instantBps
                                        } else {
                                            emaSpeedBps * 0.72 + instantBps * 0.28
                                        }
                                        intervalBytes = 0L
                                        lastUiTimeMs = nowMs

                                        val globalDownloaded = completedBytesOffset + fileBytes
                                        val safeTotal = totalNow.coerceAtLeast(globalDownloaded)
                                        val rawProgress = (globalDownloaded.toFloat() / safeTotal.coerceAtLeast(1L).toFloat())
                                            .coerceIn(0f, 0.995f)
                                        val nextProgress = rawProgress.coerceAtLeast(maxProgressSeen)
                                        maxProgressSeen = nextProgress

                                        updateStateIfCurrent(sessionId) {
                                            it.copy(
                                                currentFileIndex = index + 1,
                                                currentFileName = fileName,
                                                downloadedBytes = globalDownloaded,
                                                totalBytes = safeTotal,
                                                speedBytesPerSec = emaSpeedBps.toLong().coerceAtLeast(0L),
                                                progress = nextProgress,
                                                statusText = "正在下载 (${index + 1}/${MODEL_SPEC_LIST.size}): $fileName"
                                            )
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }
                    }

                    if (!isSessionCurrent(sessionId)) {
                        // Keep partFile on disk so next tap resumes from this exact byte offset!
                        throw CancellationException("会话已取消")
                    }
                    if (partFile.length() < 1024L || (remoteLen > 1024L && partFile.length() < remoteLen)) {
                        throw IllegalStateException("$fileName 下载中断（已保留断点，点击可继续）")
                    }
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    currentPartFile = null

                    val actualSize = targetFile.length()
                    resolvedSizes[index] = actualSize
                    completedBytesOffset += actualSize
                    val updatedTotal = resolvedSizes.sum().coerceAtLeast(completedBytesOffset)
                    val nextProgress = (completedBytesOffset.toFloat() / updatedTotal.coerceAtLeast(1L).toFloat())
                        .coerceIn(0f, 1f)
                        .coerceAtLeast(maxProgressSeen)
                    maxProgressSeen = nextProgress

                    updateStateIfCurrent(sessionId) {
                        it.copy(
                            downloadedBytes = completedBytesOffset,
                            totalBytes = updatedTotal,
                            progress = nextProgress,
                            statusText = "已完成 $fileName (${index + 1}/${specs.size})"
                        )
                    }
                } finally {
                    synchronized(downloadLock) {
                        if (activeConnection === conn) {
                            activeConnection = null
                        }
                    }
                    runCatching { conn.disconnect() }
                }
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (!isSessionCurrent(sessionId) || retryAttempt >= maxAutoRetries) {
                            throw t
                        }
                        retryAttempt++
                        val waitSec = retryAttempt * 2
                        Log.w(TAG, "Download interrupted for $fileName, auto-retrying ($retryAttempt/$maxAutoRetries) in ${waitSec}s: ${t.message}")
                        updateStateIfCurrent(sessionId) {
                            it.copy(
                                speedBytesPerSec = 0L,
                                statusText = "网络波动，${waitSec} 秒后自动断点续传重试（第 $retryAttempt/$maxAutoRetries 次）..."
                            )
                        }
                        kotlinx.coroutines.delay(waitSec * 1000L)
                    }
                }
            }

            if (!isSessionCurrent(sessionId)) return
            updateStateIfCurrent(sessionId) {
                it.copy(
                    isDownloading = false,
                    speedBytesPerSec = 0L,
                    progress = 1f,
                    statusText = if (channel.isPrecompiledBin) {
                        "全部 5 个免编译 3D 引擎模块下载完成，无需编译，立即可用！"
                    } else {
                        "全部 5 个模型文件下载完成，正在进入首次芯片编译..."
                    },
                    errorMessage = null,
                    completedSuccessfully = true
                )
            }
            synchronized(downloadLock) {
                if (sessionId == currentSessionId) {
                    activeJob = null
                }
            }
            onFinished()
        } catch (_: CancellationException) {
            // Preserve currentPartFile on disk so restarting resumes cleanly via HTTP Range
            if (sessionId == currentSessionId) {
                updateStateIfCurrent(sessionId) {
                    it.copy(
                        isDownloading = false,
                        speedBytesPerSec = 0L,
                        statusText = "已暂停下载（进度已保留，可断点续传）",
                        errorMessage = null
                    )
                }
                synchronized(downloadLock) {
                    if (sessionId == currentSessionId) {
                        activeJob = null
                    }
                }
            }
        } catch (t: Throwable) {
            // Preserve currentPartFile on disk so retrying resumes cleanly via HTTP Range
            if (sessionId != currentSessionId) {
                Log.i(TAG, "Ignoring error from superseded download session #$sessionId: ${t.message}")
                return
            }
            Log.w(TAG, "Model download failed (session #$sessionId): ${t.message}", t)
            updateStateIfCurrent(sessionId) {
                it.copy(
                    isDownloading = false,
                    speedBytesPerSec = 0L,
                    statusText = "下载已暂停",
                    errorMessage = "${t.message ?: "网络连接中断"}（已保留断点进度，点击一键下载即可续传，或切换国内/国外渠道）"
                )
            }
            synchronized(downloadLock) {
                if (sessionId == currentSessionId) {
                    activeJob = null
                }
            }
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            }
        }
    }

    fun cancelDownload() {
        val connToAbort: HttpURLConnection?
        val jobToCancel: Job?
        synchronized(downloadLock) {
            cancelled = true
            currentSessionId = sessionSeq.incrementAndGet()
            connToAbort = activeConnection
            activeConnection = null
            jobToCancel = activeJob
            activeJob = null
            _state.update {
                it.copy(
                    isDownloading = false,
                    speedBytesPerSec = 0L,
                    statusText = "已取消下载"
                )
            }
        }
        jobToCancel?.cancel()
        if (connToAbort != null) {
            Thread {
                runCatching { connToAbort.disconnect() }
            }.apply { isDaemon = true }.start()
        }
    }

    private fun openFollowingRedirects(startUrl: String, sessionId: Long, resumeOffset: Long = 0L): HttpURLConnection {
        var currentUrl = startUrl
        repeat(MAX_REDIRECTS) {
            if (!isSessionCurrent(sessionId)) {
                throw CancellationException("会话已取消")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", "SpatialSnap-PICO/1.0")
                setRequestProperty("Accept-Encoding", "identity")
                if (resumeOffset > 0L) {
                    setRequestProperty("Range", "bytes=$resumeOffset-")
                }
            }
            synchronized(downloadLock) {
                if (!isSessionCurrent(sessionId)) {
                    runCatching { conn.disconnect() }
                    throw CancellationException("会话已取消")
                }
                activeConnection = conn
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                synchronized(downloadLock) {
                    if (activeConnection === conn) {
                        activeConnection = null
                    }
                }
                runCatching { conn.disconnect() }
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("重定向缺少目标地址 (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("重定向次数过多")
    }
}
