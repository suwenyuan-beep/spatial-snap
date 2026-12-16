package com.yuha.picosharpqnn.platform

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaActionSound
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ml.readback.readbackContentSuspend
import com.pico.spatial.ml.securemr.GlobalTensor
import com.pico.spatial.ml.securemr.Pipeline
import com.pico.spatial.ml.securemr.PipelineTensorPlaceholder
import com.pico.spatial.ml.securemr.SpatialMLInstance
import com.pico.spatial.ml.securemr.SpatialMLSession
import com.pico.spatial.ml.securemr.Tensor
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Tracks hands via PICO HandTrackingProvider.
 * When [yeahCaptureEnabled] is true (inside Spatial Capture Mode), listens to either
 * left-hand or right-hand Yeah (peace/V) gestures, captures a single 1920x1920 left-eye
 * rectified VST frame via SpatialML readback, and saves it to the headset's local photos directory.
 */
class GesturePhotoCaptureController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val photosDir: File,
    private val onToast: (String) -> Unit,
    private val onPhotoSaved: (File) -> Unit
) {
    companion object {
        private const val TAG = "GestureCapture"
        private const val HOLD_MS = 350L
        private const val RELEASE_MS = 600L
        private const val COOLDOWN_MS = 2500L
        private const val TARGET_CAPTURE_SIZE = 1920
    }

    private var handProvider: HandTrackingProvider? = null
    private var handJob: Job? = null

    private val mlMutex = Mutex()
    private val isCapturing = AtomicBoolean(false)
    private val _isCapturingFlow = MutableStateFlow(false)
    val isCapturingFlow: StateFlow<Boolean> = _isCapturingFlow.asStateFlow()
    private var mlInstance: SpatialMLInstance? = null
    private var lastCapturedFrameHash: Long = 0L

    @Volatile
    var yeahCaptureEnabled: Boolean = false

    @Volatile
    var onCaptureSessionPhotoSaved: ((File) -> Unit)? = null

    @Volatile
    var isLeftPinching: Boolean = false
        private set

    @Volatile
    var isRightPinching: Boolean = false
        private set

    @Volatile
    var leftPinchDist: Float = Float.MAX_VALUE
        private set

    @Volatile
    var rightPinchDist: Float = Float.MAX_VALUE
        private set

    @Volatile
    var rightPinchPos: Vector3? = null
        private set

    private val _twoHandPinchSpan = MutableStateFlow(0f)
    val twoHandPinchSpan: StateFlow<Float> = _twoHandPinchSpan.asStateFlow()

    private val shutterSound: MediaActionSound? by lazy {
        runCatching {
            MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
        }.getOrNull()
    }

    fun start() {
        startHandTracking(forceRestart = false)
    }

    fun ensureTrackingActive() {
        val currentState = handProvider?.state
        val needRestart = handJob?.isActive != true || currentState != DataProvider.State.STARTED
        if (needRestart) {
            Log.i(TAG, "ensureTrackingActive: restarting HandTrackingProvider (state=$currentState)")
            startHandTracking(forceRestart = true)
        }
    }

    fun triggerManualCapture() {
        if (!isCapturing.compareAndSet(false, true)) return
        _isCapturingFlow.value = true
        scope.launch(Dispatchers.IO) {
            try {
                captureLeftEyePhoto("manual")
            } finally {
                isCapturing.set(false)
                _isCapturingFlow.value = false
            }
        }
    }

    fun stop() {
        yeahCaptureEnabled = false
        handJob?.cancel()
        handJob = null
        isLeftPinching = false
        isRightPinching = false
        leftPinchDist = Float.MAX_VALUE
        rightPinchDist = Float.MAX_VALUE
        rightPinchPos = null
        _twoHandPinchSpan.value = 0f
        runCatching { handProvider?.stop() }
        handProvider = null
        runCatching { shutterSound?.release() }
    }

    private fun startHandTracking(forceRestart: Boolean = false) {
        if (!forceRestart && handJob?.isActive == true) return
        if (forceRestart) {
            handJob?.cancel()
            handJob = null
            runCatching { handProvider?.stop() }
            handProvider = null
        }
        handJob = scope.launch(Dispatchers.Default) {
            var provider: HandTrackingProvider? = null
            for (attempt in 1..6) {
                if (!isActive) return@launch
                try {
                    val p = HandTrackingProvider()
                    val res = p.start()
                    provider = p
                    handProvider = p
                    Log.i(
                        TAG,
                        "HandTrackingProvider start=$res state=${p.state} support=${p.supportState} (attempt=$attempt)"
                    )
                    if (p.state == DataProvider.State.STARTED || attempt == 6) {
                        break
                    }
                    runCatching { p.stop() }
                    delay(400L)
                } catch (t: Throwable) {
                    Log.w(TAG, "HandTrackingProvider start attempt $attempt failed: ${t.message}")
                    if (attempt < 6) delay(600L)
                }
            }
            val activeProvider = provider ?: return@launch

            var holdStartMs = 0L
            var releaseStartMs = 0L
            var latched = false
            var lastCaptureMs = 0L

            try {
                activeProvider.dataFlow.collect { data ->
                    val leftPose = data.left
                    val rightPose = data.right
                    val lDist = handPinchDistance(leftPose)
                    val rDist = handPinchDistance(rightPose)
                    leftPinchDist = lDist
                    rightPinchDist = rDist
                    isLeftPinching = lDist < 0.024f
                    isRightPinching = rDist < 0.024f
                    val rTipPos = if (rDist < 0.028f) {
                        rightPose?.joint(HandJoint.Index.INDEX_TIP)?.position
                    } else {
                        null
                    }
                    rightPinchPos = rTipPos
                    _twoHandPinchSpan.value = if (lDist < 0.028f && rDist < 0.028f) {
                        val lTip = leftPose?.joint(HandJoint.Index.INDEX_TIP)?.position
                        if (lTip != null && rTipPos != null) dist(lTip, rTipPos) else 0f
                    } else {
                        0f
                    }

                    if (!yeahCaptureEnabled) {
                        latched = false
                        holdStartMs = 0L
                        releaseStartMs = 0L
                        return@collect
                    }

                    val now = System.currentTimeMillis()
                    val isLeftYeah = leftPose != null && isYeahGesture(leftPose)
                    val isRightYeah = rightPose != null && isYeahGesture(rightPose)
                    val isYeah = isLeftYeah || isRightYeah
                    val handLabel = when {
                        isLeftYeah && isRightYeah -> "both-hands"
                        isLeftYeah -> "left-hand"
                        else -> "right-hand"
                    }

                    if (latched) {
                        if (!isYeah) {
                            if (releaseStartMs == 0L) {
                                releaseStartMs = now
                            } else if (now - releaseStartMs >= RELEASE_MS) {
                                latched = false
                                holdStartMs = 0L
                                releaseStartMs = 0L
                            }
                        } else {
                            releaseStartMs = 0L
                        }
                        return@collect
                    }

                    if (isYeah) {
                        releaseStartMs = 0L
                        if (holdStartMs == 0L) {
                            holdStartMs = now
                        } else if (
                            now - holdStartMs >= HOLD_MS &&
                            now - lastCaptureMs >= COOLDOWN_MS &&
                            isCapturing.compareAndSet(false, true)
                        ) {
                            latched = true
                            lastCaptureMs = now
                            _isCapturingFlow.value = true
                            scope.launch(Dispatchers.IO) {
                                try {
                                    captureLeftEyePhoto(handLabel)
                                } finally {
                                    isCapturing.set(false)
                                    _isCapturingFlow.value = false
                                }
                            }
                        }
                    } else {
                        holdStartMs = 0L
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "HandTrackingProvider flow stopped: ${t.message}", t)
            }
        }
    }

    private fun handPinchDistance(pose: HandPose?): Float {
        if (pose == null) return Float.MAX_VALUE
        val thumb = pose.joint(HandJoint.Index.THUMB_TIP)?.position ?: return Float.MAX_VALUE
        val index = pose.joint(HandJoint.Index.INDEX_TIP)?.position ?: return Float.MAX_VALUE
        return dist(thumb, index)
    }

    private fun isHeadsetInteractive(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isInteractive
    }

    private suspend fun ensureSpatialMlInstance(): SpatialMLInstance {
        val inst = mlInstance ?: SpatialMLInstance.create(appContext).also { mlInstance = it }
        var waitCount = 0
        while (!inst.ready && waitCount < 100) {
            delay(100L)
            waitCount++
        }
        if (!inst.ready) {
            throw IllegalStateException("SpatialML 服务未就绪，请稍候重试")
        }
        return inst
    }

    private suspend fun captureLeftEyePhoto(triggerSource: String = "gesture") {
        if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            onToast("请先授予相机权限后再使用空间拍照")
            return
        }

        if (!isHeadsetInteractive()) {
            Log.w(TAG, "Skipping VST capture because headset is not interactive")
            return
        }

        val size = TARGET_CAPTURE_SIZE
        Log.i(TAG, "Capture triggered ($triggerSource); opening on-demand ${size}x${size} Left-Eye VST session")
        runCatching { shutterSound?.play(MediaActionSound.SHUTTER_CLICK) }
        onToast("✌️ 咔嚓！正在拍摄空间照片 (${size}×${size})...")

        val savedFile = runCatching {
            val rgbBytes = mlMutex.withLock {
                val instance = ensureSpatialMlInstance()
                val sess = instance.createSession(
                    SpatialMLSession.InitInfo(
                        imageWidth = size,
                        imageHeight = size,
                        containerWidth = 0,
                        containerHeight = 0,
                        containerDepth = 0
                    )
                ) ?: throw IllegalStateException("无法创建透视相机会话")

                val leftGlobal = sess.newGlobalTensor(
                    Tensor.MultiDimensionalInitInfo(
                        Tensor.DataType.UINT8,
                        intArrayOf(size, size),
                        3
                    )
                )
                val bindings = mutableMapOf<PipelineTensorPlaceholder, GlobalTensor>()
                val pipe = sess.newPipeline().apply {
                    val leftEyePh = newPlaceholderLike(leftGlobal)
                    bindings[leftEyePh] = leftGlobal

                    val rightEyeLocal = newLocalTensor(
                        Tensor.MultiDimensionalInitInfo(
                            Tensor.DataType.UINT8,
                            intArrayOf(size, size),
                            3
                        )
                    )
                    val vstTimestamp = newLocalTensor(Tensor.TimeStampInitInfo())
                    val camMatLocal = newLocalTensor(
                        Tensor.MultiDimensionalInitInfo(
                            Tensor.DataType.FLOAT32,
                            intArrayOf(3, 3),
                            1
                        )
                    )
                    rectifiedVSTAccess(
                        rightImageResult = rightEyeLocal,
                        leftImageResult = leftEyePh,
                        timestampResult = vstTimestamp,
                        cameraMatrixResult = camMatLocal
                    )
                }

                try {
                    var prevTask: Pipeline.RunTask? = null
                    repeat(3) {
                        prevTask = pipe.submit(bindings, null, prevTask)
                        delay(100L)
                    }

                    val expected = size * size * 3
                    var bestBytes: ByteArray? = null
                    var bestHash = 0L

                    for (attempt in 0 until 6) {
                        val candidateBytes = leftGlobal.readbackContentSuspend().use { content ->
                            val buf = content.buffer
                            buf.rewind()
                            if (buf.remaining() < expected) {
                                throw IllegalStateException("VST frame buffer too small: ${buf.remaining()} < $expected")
                            }
                            ByteArray(expected).also { buf.get(it) }
                        }

                        val (meanLuma, frameHash) = computeFrameStats(candidateBytes, size)
                        Log.i(
                            TAG,
                            "VST frame attempt=${attempt + 1}: meanLuma=${"%.1f".format(meanLuma)} hash=$frameHash lastHash=$lastCapturedFrameHash"
                        )
                        bestBytes = candidateBytes
                        bestHash = frameHash

                        val isBrightEnough = meanLuma >= 2.0
                        val isFreshFrame = lastCapturedFrameHash == 0L || frameHash != lastCapturedFrameHash
                        if (isBrightEnough && isFreshFrame) {
                            break
                        }
                        if (attempt < 5) {
                            prevTask = pipe.submit(bindings, null, prevTask)
                            delay(120L)
                        }
                    }

                    lastCapturedFrameHash = bestHash
                    bestBytes ?: throw IllegalStateException("未能读取到有效的左眼透视画面")
                } finally {
                    runCatching { pipe.destructor.destroy() }
                        .onFailure { Log.w(TAG, "Failed to destroy Pipeline: ${it.message}") }
                    runCatching { leftGlobal.destructor.destroy() }
                        .onFailure { Log.w(TAG, "Failed to destroy GlobalTensor: ${it.message}") }
                    runCatching { sess.destructor.destroy() }
                        .onFailure { Log.w(TAG, "Failed to destroy SpatialMLSession: ${it.message}") }
                    Log.i(TAG, "On-demand SpatialMLSession destroyed cleanly")
                }
            }

            val totalPixels = size * size
            val argb = IntArray(totalPixels)
            var srcIdx = 0
            for (i in 0 until totalPixels) {
                val r = rgbBytes[srcIdx++].toInt() and 0xFF
                val g = rgbBytes[srcIdx++].toInt() and 0xFF
                val b = rgbBytes[srcIdx++].toInt() and 0xFF
                argb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }

            val bmp = Bitmap.createBitmap(argb, size, size, Bitmap.Config.ARGB_8888)
            photosDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(photosDir, "PICO_VST_${stamp}.jpg")
            outFile.outputStream().use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, fos)
            }
            if (!bmp.isRecycled) bmp.recycle()
            Log.i(TAG, "Captured left-eye VST photo ${size}x${size} -> ${outFile.absolutePath} (${outFile.length()} B)")
            outFile
        }.onFailure { err ->
            Log.e(TAG, "captureLeftEyePhoto failed: ${err.message}", err)
            onToast("拍照失败: ${err.message ?: "请重试"}")
        }.getOrNull() ?: return

        onPhotoSaved(savedFile)
        onCaptureSessionPhotoSaved?.invoke(savedFile)
    }

    private fun computeFrameStats(rgb: ByteArray, size: Int): Pair<Double, Long> {
        var lumaSum = 0.0
        var count = 0
        var hash = -3750763034362895579L
        val step = (size / 16).coerceAtLeast(1)
        var y = step / 2
        while (y < size) {
            val rowOff = y * size
            var x = step / 2
            while (x < size) {
                val idx = (rowOff + x) * 3
                val r = rgb[idx].toInt() and 0xFF
                val g = rgb[idx + 1].toInt() and 0xFF
                val b = rgb[idx + 2].toInt() and 0xFF
                lumaSum += 0.299 * r + 0.587 * g + 0.114 * b
                hash = (hash xor r.toLong()) * 1099511628211L
                hash = (hash xor g.toLong()) * 1099511628211L
                hash = (hash xor b.toLong()) * 1099511628211L
                count++
                x += step
            }
            y += step
        }
        val mean = if (count > 0) lumaSum / count else 0.0
        return mean to hash
    }

    private fun isYeahGesture(hand: HandPose): Boolean {
        val wrist = hand.joint(HandJoint.Index.WRIST)?.position ?: return false
        val indexProx = hand.joint(HandJoint.Index.INDEX_PROXIMAL)?.position ?: return false
        val indexInter = hand.joint(HandJoint.Index.INDEX_INTERMEDIATE)?.position ?: return false
        val indexTip = hand.joint(HandJoint.Index.INDEX_TIP)?.position ?: return false

        val middleProx = hand.joint(HandJoint.Index.MIDDLE_PROXIMAL)?.position ?: return false
        val middleInter = hand.joint(HandJoint.Index.MIDDLE_INTERMEDIATE)?.position ?: return false
        val middleTip = hand.joint(HandJoint.Index.MIDDLE_TIP)?.position ?: return false

        val ringProx = hand.joint(HandJoint.Index.RING_PROXIMAL)?.position ?: return false
        val ringTip = hand.joint(HandJoint.Index.RING_TIP)?.position ?: return false

        val littleProx = hand.joint(HandJoint.Index.LITTLE_PROXIMAL)?.position ?: return false
        val littleTip = hand.joint(HandJoint.Index.LITTLE_TIP)?.position ?: return false

        val palmSpan = dist(wrist, middleProx)
        if (palmSpan < 0.02f) return false

        val indexExtended = dist(wrist, indexTip) > dist(wrist, indexProx) * 1.60f &&
            dirDot(indexProx, indexInter, indexInter, indexTip) > 0.70f

        val middleExtended = dist(wrist, middleTip) > dist(wrist, middleProx) * 1.60f &&
            dirDot(middleProx, middleInter, middleInter, middleTip) > 0.70f

        val vSpread = dist(indexTip, middleTip) > 0.026f

        val ringCurled = dist(wrist, ringTip) < dist(wrist, ringProx) * 1.35f
        val littleCurled = dist(wrist, littleTip) < dist(wrist, littleProx) * 1.35f

        return indexExtended && middleExtended && vSpread && ringCurled && littleCurled
    }

    private fun dist(a: Vector3, b: Vector3): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun dirDot(a1: Vector3, a2: Vector3, b1: Vector3, b2: Vector3): Float {
        val ax = a2.x - a1.x
        val ay = a2.y - a1.y
        val az = a2.z - a1.z
        val al = sqrt(ax * ax + ay * ay + az * az)
        val bx = b2.x - b1.x
        val by = b2.y - b1.y
        val bz = b2.z - b1.z
        val bl = sqrt(bx * bx + by * by + bz * bz)
        if (al < 1e-5f || bl < 1e-5f) return 0f
        return (ax * bx + ay * by + az * bz) / (al * bl)
    }
}
