package com.yuha.picosharpqnn.ui

import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.AttachmentPanelComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hmd.HMDPose
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTransformGesture
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.LocalSpatialContainerStateManager
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import com.yuha.picosharpqnn.audio.BgmTrack
import com.yuha.picosharpqnn.data.SpatialFxType
import com.yuha.picosharpqnn.platform.LaunchIntentBus
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.GaussianSceneController
import com.yuha.picosharpqnn.scene.PhotoPreviewResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private const val GALLERY_INSTANCE_ID = "main_gallery"
private const val GALLERY_DOCK_INSTANCE_ID = "gallery_dock"
private const val PHOTO_PREVIEW_INSTANCE_ID = "photo_preview"
private const val SECONDARY_PREVIEW_INSTANCE_ID = "secondary_photo_preview"
private const val GAUSSIAN_HEIGHT_OFFSET_M = 0.0f

private class InspectionRotationState {
    var currentRotation: Quat = Quat.identity()
    var pendingGlobalDelta: Quat = Quat.identity()
    var viewerAnchorX: Float = 0f
    var viewerAnchorZ: Float = 0f
}

private fun computeViewerAnchor(posX: Float, posZ: Float, rot: Quat): Pair<Float, Float> {
    val safeRot = if (rot.isFinite()) rot else Quat.identity()
    val fwd = safeRot.rotateVector(Vector3(0f, 0f, 1f))
    val len = hypot(fwd.x, fwd.z)
    return if (len > 0.01f) {
        val fx = fwd.x / len
        val fz = fwd.z / len
        val tToOrigin = (-posX) * fx + (-posZ) * fz
        val dist = if (tToOrigin in 0.8f..3.5f) tToOrigin else 1.75f
        (posX + fx * dist) to (posZ + fz * dist)
    } else {
        0f to 0f
    }
}

private fun computeFacingUserYawQuat(posX: Float, posZ: Float, viewerX: Float, viewerZ: Float): Quat? {
    val dx = viewerX - posX
    val dz = viewerZ - posZ
    if (!dx.isFinite() || !dz.isFinite() || hypot(dx, dz) < 0.15f) return null
    val yawRad = atan2(dx.toDouble(), dz.toDouble())
    val yawDeg = Math.toDegrees(yawRad).toFloat()
    val candidate = EulerAngles(0f, yawDeg, 0f).toQuat()
    val testFwd = candidate.rotateVector(Vector3(0f, 0f, 1f))
    val aligned = if (testFwd.x * dx + testFwd.z * dz < 0f) {
        EulerAngles(0f, -yawDeg, 0f).toQuat()
    } else {
        candidate
    }
    return aligned.normalize().takeIf { it.isFinite() }
}

private fun extractValidQuat(raw: Quat): Quat? {
    if (!raw.isFinite()) return null
    val len = raw.length()
    if (!len.isFinite() || len < 1e-4f) return null
    val norm = raw.normalize()
    return if (norm.isFinite()) norm else null
}

private fun extractStageHmdHorizontalRight(rot: Quat?): Pair<Float, Float> {
    val safeRot = rot?.takeIf { it.isFinite() } ?: return 1f to 0f
    val fwd = safeRot.rotateVector(Vector3(0f, 0f, -1f))
    val hLen = hypot(fwd.x, fwd.z)
    if (hLen < 0.05f) return 1f to 0f
    val fx = fwd.x / hLen
    val fz = fwd.z / hLen
    return (-fz) to fx
}

private fun applyLocalTilt(baseYawRot: Quat, yawDeg: Float, pitchDeg: Float): Quat {
    val safeBase = if (baseYawRot.isFinite()) baseYawRot else Quat.identity()
    val hasYaw = kotlin.math.abs(yawDeg) >= 0.05f
    val hasPitch = kotlin.math.abs(pitchDeg) >= 0.05f
    if (!hasYaw && !hasPitch) return safeBase
    var rot = safeBase
    if (hasYaw) {
        val yawQuat = EulerAngles(0f, yawDeg.coerceIn(-45f, 45f), 0f).toQuat()
        if (yawQuat.isFinite()) {
            rot = rot.times(yawQuat).normalize().takeIf { it.isFinite() } ?: rot
        }
    }
    if (hasPitch) {
        val pitchQuat = EulerAngles(pitchDeg.coerceIn(-45f, 45f), 0f, 0f).toQuat()
        if (pitchQuat.isFinite()) {
            rot = rot.times(pitchQuat).normalize().takeIf { it.isFinite() } ?: rot
        }
    }
    return rot
}

@Composable
fun GaussianStageScreen() {
    val context = LocalContext.current
    val gestureScope = rememberCoroutineScope()
    val lengthConverter = LocalPhysicalLengthConverter.current
    val app = context.applicationContext as SpatialApplication
    val pipeline = app.pipeline
    val sceneState = app.sceneState
    val memoryRepo = app.memoryRepo
    val voiceManager = app.voiceManager
    val bgmPlayer = app.bgmPlayer

    val uiState by pipeline.uiState.collectAsState()
    val renderParams by sceneState.params.collectAsState()
    val genProgress by sceneState.generatingProgress.collectAsState()
    val memories by memoryRepo.memories.collectAsState()
    val albums by memoryRepo.albums.collectAsState()
    val voiceState by voiceManager.state.collectAsState()
    val bgmState by bgmPlayer.state.collectAsState()
    val autoPhotoArg by LaunchIntentBus.autoConvertPhoto.collectAsState()
    val navigator = LocalSpatialNavigator.current
    val wantFullVrImmersion = renderParams.darkImmersionLevel >= 0.95f
    var lastAppliedFullVr by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(wantFullVrImmersion) {
        if (lastAppliedFullVr == null) {
            lastAppliedFullVr = wantFullVrImmersion
            return@LaunchedEffect
        }
        if (lastAppliedFullVr != wantFullVrImmersion) {
            lastAppliedFullVr = wantFullVrImmersion
            val targetStyle = if (wantFullVrImmersion) StageStyle.Full else StageStyle.Mixed
            runCatching {
                val res = navigator.openStage("PhotoStage", targetStyle)
                Log.i("GaussianStage", "Switched PhotoStage style to $targetStyle -> $res")
            }.onFailure { err ->
                Log.w("GaussianStage", "Switch StageStyle($targetStyle) warning: ${err.message}")
            }
        }
    }

    val sceneController = remember { GaussianSceneController() }
    var sceneReady by remember { mutableStateOf(false) }
    var loadedToken by remember { mutableLongStateOf(-1L) }
    var splatRevealReady by remember { mutableStateOf(false) }

    var activeHitEntity by remember { mutableStateOf<Entity?>(null) }
    var cardHitEntity by remember { mutableStateOf<Entity?>(null) }

    val rotationState = remember { InspectionRotationState() }
    var rotationTick by remember { mutableLongStateOf(0L) }
    var pendingSpawnRotation by remember { mutableStateOf<Quat?>(null) }

    val bloomAnim = remember { Animatable(1.0f) }
    val photoCardAlpha = remember { Animatable(1.0f) }
    var allow2DCrossfade by remember { mutableStateOf(false) }
    val bloomEaseOut = remember { CubicBezierEasing(0.12f, 0.90f, 0.20f, 1.0f) }
    var manualInteractionTick by remember { mutableLongStateOf(0L) }

    var progressHudEntity by remember { mutableStateOf<Entity?>(null) }
    var introCardEntity by remember { mutableStateOf<Entity?>(null) }
    var introBannerAlbum by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var latestHmdPose by remember { mutableStateOf<HMDPose?>(null) }

    DisposableEffect(Unit) {
        val hmdProvider = runCatching { HMDTrackingProvider() }.getOrNull()
        val hmdJob = gestureScope.launch(Dispatchers.Default) {
            if (hmdProvider != null) {
                runCatching { hmdProvider.start() }
                    .onFailure { Log.w("GaussianStage", "HMDTrackingProvider start failed: ${it.message}") }
                runCatching {
                    hmdProvider.dataFlow.collect { data ->
                        latestHmdPose = data.hmdPose
                        data.hmdPose.position.y.takeIf { it.isFinite() }?.let { eyeY ->
                            sceneState.updateLiveEyeHeightY(eyeY)
                        }
                    }
                }
            }
        }
        onDispose {
            hmdJob.cancel()
            runCatching { hmdProvider?.stop() }
        }
    }

    LaunchedEffect(sceneReady) {
        if (sceneReady) {
            delay(500L)
            app.gestureCaptureController.yeahCaptureEnabled = false
            app.gestureCaptureController.ensureTrackingActive()
        }
    }

    LaunchedEffect(
        sceneReady,
        renderParams.activePhotoPath,
        renderParams.is2DMode,
        renderParams.isWaitingForDockPose,
        renderParams.activePlyPath == null
    ) {
        if (!sceneReady) return@LaunchedEffect
        val path = renderParams.activePhotoPath
        val ui = pipeline.uiState.value
        val needsPhotoPlane = !path.isNullOrBlank() &&
            !renderParams.isWaitingForDockPose &&
            (renderParams.is2DMode ||
                renderParams.activePlyPath.isNullOrBlank() ||
                (ui.isRunning && ui.convertingPhotoPath == path))
        if (!needsPhotoPlane) {
            sceneController.clearPhotoPlane()
            return@LaunchedEffect
        }
        val file = File(path!!)
        val cached = sceneState.getCachedThumbnail(file, maxDim = 360)
        val cachedBmp = cached?.bitmap
        if (cached != null && cachedBmp != null && !cachedBmp.isRecycled) {
            sceneController.setPhotoPlane(path, cachedBmp, cached.origWidth, cached.origHeight)
        } else {
            sceneController.clearPhotoPlane()
        }
        val preview = sceneState.loadPreviewBitmap(file, maxDim = 2560)
        val bmp = preview.bitmap
        if (bmp != null && !bmp.isRecycled && sceneState.params.value.activePhotoPath == path) {
            sceneController.setPhotoPlane(path, bmp, preview.origWidth, preview.origHeight)
        }
    }

    val activePhotoName = renderParams.activePhotoName
    val memoryTargetName = renderParams.memoryTargetPhotoName
    val currentMemory = memories[activePhotoName]
    val targetMemory = memories[memoryTargetName]
    val activeFx = currentMemory?.fxType ?: SpatialFxType.NONE

    val shouldOpenMemoryWindow = (renderParams.showNoteCard || renderParams.isEditingNote) &&
        memoryTargetName.isNotBlank()

    LaunchedEffect(shouldOpenMemoryWindow) {
        runCatching {
            if (shouldOpenMemoryWindow) {
                navigator.openWindowContainer("MemoryCard")
            } else {
                navigator.closeWindowContainer("MemoryCard")
            }
        }.onFailure {
            Log.e("GaussianStage", "MemoryCard container switch failed: ${it.message}", it)
        }
    }

    val isDockMode = !renderParams.activePhotoPath.isNullOrBlank()
    LaunchedEffect(sceneReady, isDockMode, renderParams.hasShownSplash, renderParams.galleryBringToFrontToken) {
        if (!renderParams.hasShownSplash && !isDockMode) return@LaunchedEffect
        if (isDockMode) {
            if (!sceneReady) return@LaunchedEffect
            if (sceneState.activeDockTag == null || !sceneState.hasMountedDockInstance()) {
                val nextDockTag = sceneState.allocateDockTag()
                runCatching { navigator.openWindowContainer("GalleryDock", nextDockTag) }
                    .onFailure { Log.e("GaussianStage", "GalleryDock open failed: ${it.message}", it) }
            }
            // Allow Placement.bottom(GalleryWall) to resolve before closing GalleryWall
            delay(150L)
            if (!sceneState.params.value.activePhotoPath.isNullOrBlank() &&
                sceneState.hasMountedGalleryInstance()
            ) {
                sceneState.markClosingGalleryForDock()
                sceneState.clearGalleryInstance()
                runCatching { navigator.closeWindowContainer("GalleryWall", sceneState.activeGalleryTag) }
                    .onFailure { Log.e("GaussianStage", "GalleryWall close failed: ${it.message}", it) }
            }
        } else {
            val dockToClose = sceneState.activeDockTag
            if (dockToClose != null || sceneState.hasMountedDockInstance()) {
                sceneState.markClosingDockForGallery()
                sceneState.clearDockInstance()
                if (dockToClose != null) {
                    runCatching { navigator.closeWindowContainer("GalleryDock", dockToClose) }
                        .onFailure { Log.e("GaussianStage", "GalleryDock close failed: ${it.message}", it) }
                }
                sceneState.activeDockTag = null
            }
            runCatching { navigator.closeWindowContainer("MemoryCard") }

            val restoredContainers = app.volumeManager.restoreSuspendedVolumes()
            for ((containerId, tag) in restoredContainers) {
                runCatching { navigator.restoreWindowContainer(containerId, tag) }
                    .onFailure { Log.e("GaussianStage", "Restore volume $tag failed: ${it.message}", it) }
            }

            val shouldOpenGallery = app.volumeManager.state.value.reopenGalleryOnImmersiveExit ||
                restoredContainers.isEmpty()

            if (shouldOpenGallery) {
                if (!sceneState.hasMountedGalleryInstance()) {
                    val nextGalleryTag = sceneState.allocateGalleryTag()
                    runCatching { navigator.openWindowContainer("GalleryWall", nextGalleryTag) }
                        .onFailure { Log.e("GaussianStage", "GalleryWall open failed: ${it.message}", it) }
                } else if (!sceneState.params.value.isGalleryWindowVisible) {
                    runCatching { navigator.restoreWindowContainer("GalleryWall", sceneState.activeGalleryTag) }
                        .onFailure { Log.e("GaussianStage", "GalleryWall restore failed: ${it.message}", it) }
                }
                var waitAttempt = 0
                while (!sceneState.hasMountedGalleryInstance() && waitAttempt < 24) {
                    if (!sceneState.params.value.activePhotoPath.isNullOrBlank()) return@LaunchedEffect
                    delay(25L)
                    waitAttempt++
                }
            }
            delay(100L)
            if (sceneState.params.value.activePhotoPath.isNullOrBlank()) {
                runCatching { navigator.closeStage() }
                    .onFailure { Log.w("GaussianStage", "closeStage skipped: ${it.message}") }
            }
        }
    }

    LaunchedEffect(renderParams.isPhotoPreviewPlanarOpen) {
        if (renderParams.isPhotoPreviewPlanarOpen) {
            if (!sceneState.hasMountedPhotoPreviewInstance()) {
                val restored = runCatching {
                    navigator.restoreWindowContainer("PhotoPreview", PHOTO_PREVIEW_INSTANCE_ID)
                }.getOrDefault(false)
                if (!restored) {
                    runCatching { navigator.openWindowContainer("PhotoPreview", PHOTO_PREVIEW_INSTANCE_ID) }
                        .onFailure { Log.e("GaussianStage", "PhotoPreview open failed: ${it.message}", it) }
                }
            }
        } else {
            if (sceneState.hasMountedPhotoPreviewInstance()) {
                runCatching { navigator.closeWindowContainer("PhotoPreview", PHOTO_PREVIEW_INSTANCE_ID) }
                    .onFailure { Log.e("GaussianStage", "PhotoPreview close failed: ${it.message}", it) }
            }
        }
    }

    LaunchedEffect(renderParams.isSecondaryPreviewPlanarOpen) {
        if (renderParams.isSecondaryPreviewPlanarOpen) {
            if (!sceneState.hasMountedSecondaryPreviewInstance()) {
                val restored = runCatching {
                    navigator.restoreWindowContainer("SecondaryPhotoPreview", SECONDARY_PREVIEW_INSTANCE_ID)
                }.getOrDefault(false)
                if (!restored) {
                    runCatching {
                        navigator.openWindowContainer("SecondaryPhotoPreview", SECONDARY_PREVIEW_INSTANCE_ID)
                    }.onFailure {
                        Log.e("GaussianStage", "SecondaryPhotoPreview open failed: ${it.message}", it)
                    }
                }
            }
        } else {
            if (sceneState.hasMountedSecondaryPreviewInstance()) {
                runCatching {
                    navigator.closeWindowContainer("SecondaryPhotoPreview", SECONDARY_PREVIEW_INSTANCE_ID)
                }.onFailure {
                    Log.e("GaussianStage", "SecondaryPhotoPreview close failed: ${it.message}", it)
                }
            }
        }
    }

    LaunchedEffect(renderParams.toastMessage) {
        if (!renderParams.toastMessage.isNullOrBlank()) {
            delay(3600L)
            sceneState.showToast(null)
        }
    }

    LaunchedEffect(autoPhotoArg, sceneReady) {
        val arg = autoPhotoArg
        if (sceneReady && !arg.isNullOrBlank()) {
            LaunchIntentBus.autoConvertPhoto.value = null
            pipeline.refreshAssetsAndFiles()
            val candidate = File(arg).takeIf { it.exists() }
                ?: File(pipeline.photosDir(), arg).takeIf { it.exists() }
                ?: pipeline.uiState.value.photos.firstOrNull { it.name == arg }
            if (candidate != null) {
                app.openOrGeneratePhoto(candidate)
            }
        }
    }

    LaunchedEffect(renderParams.poseResetToken, renderParams.reloadToken) {
        val spawnRot = pendingSpawnRotation ?: renderParams.spawnRotation
        pendingSpawnRotation = null
        val nextRot = spawnRot.takeIf { it.isFinite() } ?: Quat.identity()
        rotationState.currentRotation = nextRot
        rotationState.pendingGlobalDelta = Quat.identity()
        val latest = sceneState.params.value
        val (vx, vz) = computeViewerAnchor(latest.offsetX, latest.distanceZ, nextRot)
        rotationState.viewerAnchorX = vx
        rotationState.viewerAnchorZ = vz
        rotationTick += 1L
    }

    var pendingFirstGenPhotoPath by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(uiState.isRunning, uiState.convertingPhotoPath, renderParams.activePhotoPath) {
        if (uiState.isRunning &&
            !uiState.convertingPhotoPath.isNullOrBlank() &&
            uiState.convertingPhotoPath == renderParams.activePhotoPath
        ) {
            pendingFirstGenPhotoPath = renderParams.activePhotoPath
        } else if (pendingFirstGenPhotoPath != null && renderParams.activePhotoPath != pendingFirstGenPhotoPath) {
            pendingFirstGenPhotoPath = null
        }
    }

    // Load / unload single Gaussian PLY with exact 2D <-> 3D front-plane coincidence
    LaunchedEffect(
        sceneReady,
        renderParams.activePlyPath != null,
        renderParams.isPhotoPreviewPlanarOpen,
        renderParams.reloadToken
    ) {
        if (!sceneReady) return@LaunchedEffect
        val plyPath = renderParams.activePlyPath
        if (plyPath.isNullOrBlank()) {
            splatRevealReady = false
            if (loadedToken != -1L) {
                loadedToken = -1L
                activeHitEntity = null
                sceneController.clearActive()
            }
            val planarAnchor = sceneState.params.value.isPhotoPreviewPlanarOpen
            allow2DCrossfade = false
            photoCardAlpha.snapTo(if (planarAnchor) 0.0f else 1.0f)
            return@LaunchedEffect
        }
        if (loadedToken == renderParams.reloadToken) return@LaunchedEffect
        val file = File(plyPath)
        if (!file.exists()) return@LaunchedEffect

        val loadStartMs = System.currentTimeMillis()
        loadedToken = renderParams.reloadToken
        val latest = sceneState.params.value
        splatRevealReady = false
        bloomAnim.snapTo(0.0f)
        val genSnapshot = sceneState.generatingProgress.value
        val isPostGenLoad = (pendingFirstGenPhotoPath == latest.activePhotoPath) ||
            (pipeline.uiState.value.isRunning && pipeline.uiState.value.convertingPhotoPath == latest.activePhotoPath) ||
            (genSnapshot.photoPath == latest.activePhotoPath && genSnapshot.percent > 0)
        allow2DCrossfade = isPostGenLoad
        if (latest.is2DMode || isPostGenLoad) {
            photoCardAlpha.snapTo(1.0f)
        } else {
            photoCardAlpha.snapTo(0.0f)
        }
        sceneState.setSceneLoading(true)
        val spawnRot = latest.spawnRotation.takeIf { it.isFinite() } ?: rotationState.currentRotation
        rotationState.currentRotation = spawnRot
        rotationState.pendingGlobalDelta = Quat.identity()
        val (vx, vz) = computeViewerAnchor(latest.offsetX, latest.distanceZ, spawnRot)
        rotationState.viewerAnchorX = vx
        rotationState.viewerAnchorZ = vz
        val res = sceneController.loadPly(
            plyFile = file,
            scale = latest.scale * 0.72f,
            offsetX = latest.offsetX,
            heightY = latest.heightY + GAUSSIAN_HEIGHT_OFFSET_M,
            distanceZ = latest.distanceZ,
            rotation = applyLocalTilt(spawnRot, latest.yawDeg, latest.pitchDeg),
            photoFile = latest.activePhotoPath?.let { File(it) }
        )
        sceneState.setSceneLoading(false)
        if (res.isSuccess) {
            if (pendingFirstGenPhotoPath == latest.activePhotoPath) {
                pendingFirstGenPhotoPath = null
            }
            activeHitEntity = sceneController.activeHitProxyEntity()
            if (!sceneState.params.value.is2DMode) {
                splatRevealReady = true
                if (allow2DCrossfade && photoCardAlpha.value > 0.01f) {
                    launch {
                        photoCardAlpha.animateTo(
                            targetValue = 0.0f,
                            animationSpec = tween(durationMillis = 320, easing = LinearEasing)
                        )
                        allow2DCrossfade = false
                    }
                } else {
                    allow2DCrossfade = false
                    photoCardAlpha.snapTo(0.0f)
                }
                delay(80L)
                bloomAnim.animateTo(
                    targetValue = 1.0f,
                    animationSpec = tween(durationMillis = 760, easing = bloomEaseOut)
                )
            } else {
                splatRevealReady = true
                allow2DCrossfade = false
                bloomAnim.snapTo(1.0f)
                photoCardAlpha.snapTo(1.0f)
            }
        } else {
            if (pendingFirstGenPhotoPath == latest.activePhotoPath) {
                pendingFirstGenPhotoPath = null
            }
            splatRevealReady = false
            allow2DCrossfade = false
            activeHitEntity = null
            bloomAnim.snapTo(1.0f)
            photoCardAlpha.snapTo(1.0f)
            res.exceptionOrNull()?.let { err ->
                if (err !is CancellationException) {
                    Log.e("GaussianStage", "loadPly failed: ${err.message}", err)
                    sceneState.showToast("加载失败: ${err.message}")
                }
            }
        }
    }

    var was2DMode by remember { mutableStateOf(renderParams.is2DMode) }
    LaunchedEffect(sceneReady, renderParams.is2DMode) {
        val prev2D = was2DMode
        was2DMode = renderParams.is2DMode
        if (!sceneReady || renderParams.isLoadingScene || renderParams.activePlyPath.isNullOrBlank()) {
            return@LaunchedEffect
        }
        if (prev2D && !renderParams.is2DMode) {
            splatRevealReady = true
            allow2DCrossfade = true
            bloomAnim.snapTo(0.0f)
            photoCardAlpha.snapTo(1.0f)
            launch {
                photoCardAlpha.animateTo(0.0f, tween(durationMillis = 420, easing = LinearEasing))
                allow2DCrossfade = false
            }
            bloomAnim.animateTo(
                targetValue = 1.0f,
                animationSpec = tween(durationMillis = 960, easing = bloomEaseOut)
            )
        } else if (!prev2D && renderParams.is2DMode) {
            allow2DCrossfade = false
            photoCardAlpha.snapTo(1.0f)
        }
    }

    val isSplatVisible = splatRevealReady &&
        !renderParams.isWaitingForDockPose &&
        !renderParams.is2DMode &&
        !renderParams.isLoadingScene &&
        !renderParams.activePlyPath.isNullOrBlank()

    val isGeneratingInPlanar = renderParams.isPhotoPreviewPlanarOpen ||
        (renderParams.isSecondaryPreviewPlanarOpen &&
            (uiState.convertingPhotoPath == renderParams.secondaryPreviewPhotoPath ||
                renderParams.activePhotoPath == renderParams.secondaryPreviewPhotoPath))

    val isCardInteractive2D = !isGeneratingInPlanar &&
        !renderParams.isWaitingForDockPose &&
        !renderParams.activePhotoPath.isNullOrBlank() &&
        !(uiState.isRunning && uiState.convertingPhotoPath == renderParams.activePhotoPath) &&
        !renderParams.isLoadingScene &&
        (renderParams.is2DMode || renderParams.activePlyPath.isNullOrBlank())

    val isFirstGenHold = !isGeneratingInPlanar &&
        !renderParams.isWaitingForDockPose &&
        !renderParams.activePhotoPath.isNullOrBlank() &&
        pendingFirstGenPhotoPath == renderParams.activePhotoPath &&
        !splatRevealReady

    val isGeneratingThis = !isGeneratingInPlanar &&
        !renderParams.isWaitingForDockPose &&
        !renderParams.activePhotoPath.isNullOrBlank() &&
        (isFirstGenHold ||
            (uiState.isRunning && uiState.convertingPhotoPath == renderParams.activePhotoPath) ||
            (renderParams.isLoadingScene && genProgress.photoPath == renderParams.activePhotoPath && genProgress.percent > 0))

    val isPhotoCardVisible = !isGeneratingInPlanar &&
        !renderParams.isWaitingForDockPose &&
        !renderParams.activePhotoPath.isNullOrBlank() &&
        (renderParams.is2DMode || renderParams.activePlyPath.isNullOrBlank() || isGeneratingThis || (allow2DCrossfade && photoCardAlpha.value > 0.01f))

    val isProgressVisible = isGeneratingThis

    // Update active 3D FX pool whenever active photo's FX changes
    LaunchedEffect(sceneReady, activeFx) {
        if (!sceneReady) return@LaunchedEffect
        sceneController.setSpatialFx(activeFx)
    }

    // Minimalist corner plaque (bottom-left: note, bottom-right: dateLabel) attached to the Gaussian model
    LaunchedEffect(
        sceneReady,
        isSplatVisible,
        loadedToken,
        currentMemory?.dateLabel,
        currentMemory?.note
    ) {
        if (!sceneReady) return@LaunchedEffect
        sceneController.updateMemoryPlaque(
            visible = isSplatVisible,
            dateLabel = currentMemory?.dateLabel,
            note = currentMemory?.note
        )
    }

    // 30fps 3D spatial FX animation ticker
    LaunchedEffect(
        sceneReady,
        isSplatVisible,
        activeFx,
        renderParams.offsetX,
        renderParams.heightY,
        renderParams.distanceZ,
        renderParams.scale
    ) {
        if (!sceneReady) return@LaunchedEffect
        val showFx = isSplatVisible && activeFx != SpatialFxType.NONE
        if (!showFx) {
            sceneController.stepSpatialFx(0f, false, renderParams.offsetX, renderParams.heightY + GAUSSIAN_HEIGHT_OFFSET_M, renderParams.distanceZ, renderParams.scale)
            return@LaunchedEffect
        }
        var lastNs = System.nanoTime()
        while (true) {
            val now = System.nanoTime()
            val dt = ((now - lastNs) / 1_000_000_000f).coerceIn(0.005f, 0.08f)
            lastNs = now
            val rp = sceneState.params.value
            val effScale = rp.scale * (0.72f + 0.28f * bloomAnim.value)
            val fxRot = applyLocalTilt(rotationState.currentRotation, rp.yawDeg, rp.pitchDeg)
            sceneController.stepSpatialFx(
                dtSec = dt,
                visible = true,
                offsetX = rp.offsetX,
                heightY = rp.heightY + GAUSSIAN_HEIGHT_OFFSET_M,
                distanceZ = rp.distanceZ,
                scale = effScale,
                rotation = fxRot
            )
            delay(33L)
        }
    }

    // Ordered Album Slideshow auto-playback & smart advance
    LaunchedEffect(
        renderParams.isSlideshowPlaying,
        renderParams.isEditingNote,
        renderParams.activeAlbumId,
        renderParams.activePhotoPath,
        renderParams.activePlyPath,
        renderParams.is2DMode,
        renderParams.isLoadingScene,
        uiState.isRunning
    ) {
        if (!renderParams.isSlideshowPlaying ||
            renderParams.isEditingNote ||
            renderParams.isLoadingScene ||
            uiState.isRunning ||
            (!renderParams.is2DMode && renderParams.activePlyPath.isNullOrBlank()) ||
            renderParams.activePhotoPath.isNullOrBlank()
        ) {
            return@LaunchedEffect
        }

        val albumId = renderParams.activeAlbumId ?: return@LaunchedEffect
        val album = albums.firstOrNull { it.id == albumId } ?: return@LaunchedEffect
        val photoMap = uiState.photos.associateBy { it.name }
        val albumPhotos = album.photoNames.mapNotNull { photoMap[it] }
        if (albumPhotos.isEmpty()) return@LaunchedEffect

        val currentPhotoName = renderParams.activePhotoName
        val voiceFile = memoryRepo.voiceFileFor(currentPhotoName)

        delay(2000L)

        if (voiceFile != null && !voiceManager.state.value.isRecording) {
            val finished = CompletableDeferred<Unit>()
            val started = voiceManager.play(currentPhotoName, voiceFile) {
                finished.complete(Unit)
            }
            if (started) {
                finished.await()
            }
            delay(2200L)
        } else {
            delay(7000L)
        }

        val latest = sceneState.params.value
        if (!latest.isSlideshowPlaying || latest.isEditingNote || albumPhotos.size <= 1) {
            if (albumPhotos.size <= 1) {
                sceneState.setSlideshowPlaying(false)
            }
            return@LaunchedEffect
        }
        val idx = albumPhotos.indexOfFirst { it.name == currentPhotoName }
        val nextPhoto = albumPhotos[(if (idx < 0) 0 else idx + 1) % albumPhotos.size]
        app.openOrGeneratePhoto(
            photo = nextPhoto,
            albumId = album.id,
            slideshowPlaying = true,
            keepGalleryOpen = false,
            dropOffsetX = latest.offsetX,
            dropHeightY = latest.heightY,
            dropDistanceZ = latest.distanceZ
        )
    }

    // Auto-play photo voice memo 2 seconds after opening a photo (standalone view)
    LaunchedEffect(
        sceneReady,
        isSplatVisible,
        renderParams.activePhotoPath,
        renderParams.isSlideshowPlaying,
        renderParams.isLoadingScene
    ) {
        if (!sceneReady ||
            !isSplatVisible ||
            renderParams.isSlideshowPlaying ||
            renderParams.isLoadingScene ||
            renderParams.activePhotoPath.isNullOrBlank()
        ) {
            return@LaunchedEffect
        }
        val photoName = renderParams.activePhotoName
        if (photoName.isBlank()) return@LaunchedEffect
        val voiceFile = memoryRepo.voiceFileFor(photoName) ?: return@LaunchedEffect
        delay(2000L)
        val latest = sceneState.params.value
        val vs = voiceManager.state.value
        if (latest.activePhotoName == photoName &&
            !latest.isSlideshowPlaying &&
            !latest.isLoadingScene &&
            !vs.isRecording &&
            !(vs.isPlaying && vs.playingPhotoName == photoName)
        ) {
            voiceManager.play(photoName, voiceFile)
        }
    }

    // Spatial intro title card briefly displayed when slideshow starts for an album
    LaunchedEffect(renderParams.isSlideshowPlaying, renderParams.activeAlbumId) {
        if (renderParams.isSlideshowPlaying && !renderParams.activeAlbumId.isNullOrBlank()) {
            manualInteractionTick = 0L
            val alb = albums.firstOrNull { it.id == renderParams.activeAlbumId }
            if (alb != null) {
                introBannerAlbum = alb.name to alb.photoNames.size
                delay(1800L)
                introBannerAlbum = null
            }
        } else {
            introBannerAlbum = null
        }
    }

    // Global looping BGM whenever any photo is open; stops cleanly when returning to main gallery
    LaunchedEffect(isDockMode, renderParams.isSlideshowPlaying, renderParams.activeAlbumId, albums) {
        if (!isDockMode) {
            bgmPlayer.stop()
        } else {
            val alb = renderParams.activeAlbumId?.let { id -> albums.firstOrNull { it.id == id } }
            val code = alb?.bgmTrack.orEmpty()
            val customFile = if (code.startsWith("custom:")) memoryRepo.bgmFileFor(code) else null
            bgmPlayer.playPreferredOrDefault(
                albumTrackCode = code.takeIf { it.isNotBlank() },
                albumCustomFile = customFile,
                albumCustomLabel = alb?.bgmLabel?.ifBlank { "自定义音乐" } ?: "自定义音乐"
            )
        }
    }

    LaunchedEffect(voiceState.isPlaying, voiceState.isRecording) {
        bgmPlayer.setDucked(voiceState.isPlaying || voiceState.isRecording)
    }

    val bloomT = bloomAnim.value
    val cardAlphaT = photoCardAlpha.value

    LaunchedEffect(
        sceneReady,
        splatRevealReady,
        renderParams,
        uiState.isRunning,
        genProgress.percent,
        introBannerAlbum,
        bloomT,
        cardAlphaT,
        progressHudEntity,
        introCardEntity,
        rotationTick
    ) {
        if (!sceneReady) return@LaunchedEffect
        sceneController.setDarkImmersion(
            level = renderParams.darkImmersionLevel,
            anchorX = renderParams.offsetX,
            anchorY = renderParams.heightY,
            anchorZ = renderParams.distanceZ,
            facingRot = rotationState.currentRotation
        )

        val t = if (isSplatVisible) bloomT else 1.0f
        val effScale = renderParams.scale * (0.72f + 0.28f * t)
        val stageRot = applyLocalTilt(rotationState.currentRotation, renderParams.yawDeg, renderParams.pitchDeg)
        sceneController.updateTransform(
            visible = isSplatVisible,
            scale = effScale,
            offsetX = renderParams.offsetX,
            heightY = renderParams.heightY + GAUSSIAN_HEIGHT_OFFSET_M,
            distanceZ = renderParams.distanceZ,
            rotation = if (isSplatVisible) stageRot else Quat.identity()
        )
        sceneController.updatePhotoPlaneTransform(
            visible = isPhotoCardVisible,
            offsetX = renderParams.offsetX,
            heightY = renderParams.heightY,
            distanceZ = renderParams.distanceZ,
            scale = renderParams.scale,
            rotation = stageRot,
            alpha = cardAlphaT,
            interactive2D = isCardInteractive2D
        )
        sceneController.positionProgress3DHud(
            hudEntity = progressHudEntity,
            visible = false,
            offsetX = renderParams.offsetX,
            heightY = renderParams.heightY,
            distanceZ = renderParams.distanceZ,
            scale = renderParams.scale,
            rotation = stageRot
        )
        sceneController.updateProgressOrb3D(
            visible = isProgressVisible,
            percent = genProgress.percent.coerceIn(1, 99),
            offsetX = renderParams.offsetX,
            heightY = renderParams.heightY,
            distanceZ = renderParams.distanceZ,
            scale = renderParams.scale,
            rotation = stageRot,
            loadingOnly = false
        )
        sceneController.positionIntroCardHud(
            hudEntity = introCardEntity,
            visible = introBannerAlbum != null,
            offsetX = renderParams.offsetX,
            heightY = renderParams.heightY,
            distanceZ = renderParams.distanceZ
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            sceneState.registerHeadAnchor(null)
            sceneState.registerStageOrigin(null)
            voiceManager.stopPlayback()
            bgmPlayer.stop()
            sceneController.release()
        }
    }

    val activeStageTargetEntity = when {
        isSplatVisible -> activeHitEntity
        isCardInteractive2D -> cardHitEntity
        else -> null
    }
    val stageTarget = activeStageTargetEntity?.let { TargetEntity.hit(it) } ?: TargetEntity.any()

    fun isStageObjectInteractable(): Boolean {
        if (sceneState.isDockScrolling) return false
        val rp = sceneState.params.value
        val ui = pipeline.uiState.value
        val isGeneratingCurrent = ui.isRunning &&
            ui.convertingPhotoPath == rp.activePhotoPath &&
            rp.activePlyPath.isNullOrBlank()
        return !rp.activePhotoPath.isNullOrBlank() && !isGeneratingCurrent && !rp.isLoadingScene
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(sceneReady, activeStageTargetEntity) {
                if (!sceneReady || activeStageTargetEntity == null) return@pointerInput
                var tapStartMs = 0L
                var tapMovedMeters = 0f
                var tapScaled = false
                var tapTilted = false
                var latchedMode = 0 // 0=unset, 1=MOVE, 2=ROTATE, 3=SCALE
                var pendingTapJob: Job? = null

                fun decideSingleHandMode(): Int {
                    val lDist = app.gestureCaptureController.leftPinchDist
                    val rDist = app.gestureCaptureController.rightPinchDist
                    val leftPinching = lDist.isFinite() && lDist < 0.052f
                    val rightPinching = rDist.isFinite() && rDist < 0.052f
                    return when {
                        leftPinching && (!rightPinching || lDist + 0.004f < rDist) -> 2
                        rightPinching -> 1
                        else -> 0
                    }
                }

                detectSpatialTransformGesture(
                    context = context,
                    targetedToEntity = stageTarget,
                    constraintsRotationAxis = null,
                    onTransformBegin = {
                        pendingTapJob?.cancel()
                        pendingTapJob = null
                        val now = System.currentTimeMillis()
                        tapStartMs = now
                        tapMovedMeters = 0f
                        tapScaled = false
                        tapTilted = false
                        latchedMode = decideSingleHandMode()
                        if (!isStageObjectInteractable()) return@detectSpatialTransformGesture
                        manualInteractionTick = now
                    },
                    onTransformEnd = {
                        val elapsed = System.currentTimeMillis() - tapStartMs
                        latchedMode = 0
                        if (elapsed in 1L..260L && tapMovedMeters < 0.012f && !tapScaled && !tapTilted) {
                            pendingTapJob?.cancel()
                            pendingTapJob = gestureScope.launch {
                                delay(300L)
                                val rp = sceneState.params.value
                                val photoPath = rp.activePhotoPath
                                manualInteractionTick = System.currentTimeMillis()
                                if (!rp.activePlyPath.isNullOrBlank() && rp.is2DMode) {
                                    sceneState.toggle2DMode()
                                } else if (rp.activePlyPath.isNullOrBlank() && !rp.isLoadingScene && !photoPath.isNullOrBlank()) {
                                    if (!pipeline.isModelEngineReady()) {
                                        sceneState.showToast("尚未安装 3D 高斯组件，请点击下方「去获取」下载模型")
                                    } else if (pipeline.uiState.value.isRunning) {
                                        app.queuePhotoForGeneration(File(photoPath))
                                    } else {
                                        app.generateActivePhotoInPlace(File(photoPath), followPreviewPosition = true)
                                    }
                                }
                            }
                        }
                    },
                    onTransformCancel = {
                        latchedMode = 0
                        pendingTapJob?.cancel()
                        pendingTapJob = null
                    },
                    onTransform = { transformValue ->
                        if (!isStageObjectInteractable()) return@detectSpatialTransformGesture
                        manualInteractionTick = System.currentTimeMillis()

                        val d = transformValue.dragAmount
                        val factor = transformValue.scaleValue
                        val hasScaleChange = factor.isFinite() && factor != 1.0f && factor in 0.5f..2.0f &&
                            kotlin.math.abs(factor - 1.0f) > 0.004f

                        if (hasScaleChange || (latchedMode == 3 && factor.isFinite() && factor != 1.0f && factor in 0.5f..2.0f)) {
                            latchedMode = 3
                            if (kotlin.math.abs(factor - 1.0f) > 0.015f) {
                                tapScaled = true
                            }
                            sceneState.scaleBy(factor)
                        } else if (latchedMode != 3) {
                            if (latchedMode == 0) {
                                val decided = decideSingleHandMode()
                                latchedMode = if (decided != 0) {
                                    decided
                                } else {
                                    val lDist = app.gestureCaptureController.leftPinchDist
                                    val rDist = app.gestureCaptureController.rightPinchDist
                                    if (lDist.isFinite() && (!rDist.isFinite() || lDist + 0.008f < rDist)) 2 else 1
                                }
                            }
                            if (latchedMode == 2) {
                                val curParams = sceneState.params.value
                                val livePos = latestHmdPose?.position?.takeIf { it.isFinite() }
                                val vx = livePos?.x ?: rotationState.viewerAnchorX
                                val vy = livePos?.y ?: curParams.heightY
                                val vz = livePos?.z ?: rotationState.viewerAnchorZ
                                val distToViewer = kotlin.math.sqrt(
                                    (curParams.offsetX - vx) * (curParams.offsetX - vx) +
                                        (curParams.heightY - vy) * (curParams.heightY - vy) +
                                        (curParams.distanceZ - vz) * (curParams.distanceZ - vz)
                                ).coerceIn(0.65f, 4.5f)
                                val distNorm = 2.0f / distToViewer

                                val dx = if (d.x.isFinite()) {
                                    lengthConverter.run { dpToLength(d.x.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                } else 0f
                                val dz = if (d.z.isFinite()) {
                                    lengthConverter.run { dpToLength(d.z.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                } else 0f
                                val (rx, rz) = extractStageHmdHorizontalRight(latestHmdPose?.rotation)
                                val rightDelta = (dx * rx + dz * rz).coerceIn(-0.4f, 0.4f)
                                if (kotlin.math.abs(rightDelta) > 0.0005f) {
                                    sceneState.adjustYawBy(-rightDelta * 10.00f * distNorm)
                                    tapTilted = true
                                    rotationTick += 1L
                                }
                                if (d.y.isFinite() && d.y != 0f) {
                                    val dy = -lengthConverter.run { dpToLength(d.y.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                    if (kotlin.math.abs(dy) > 0.0005f) {
                                        sceneState.adjustPitchBy(dy * 10.00f * distNorm)
                                        tapTilted = true
                                        rotationTick += 1L
                                    }
                                }
                            } else if (d.x.isFinite() && d.y.isFinite() && d.z.isFinite() &&
                                (d.x != 0f || d.y != 0f || d.z != 0f)
                            ) {
                                val dx = lengthConverter.run { dpToLength(d.x.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                val dy = -lengthConverter.run { dpToLength(d.y.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                val dz = lengthConverter.run { dpToLength(d.z.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                tapMovedMeters += kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
                                // dragAmount is already in Stage world space; translate directly so 360-degree carrying never reverses.
                                sceneState.translateBy(dx, dy, dz)
                                val updated = sceneState.params.value
                                val livePos = latestHmdPose?.position?.takeIf { it.isFinite() }
                                val viewerX = livePos?.x ?: rotationState.viewerAnchorX
                                val viewerZ = livePos?.z ?: rotationState.viewerAnchorZ
                                val facingQuat = computeFacingUserYawQuat(
                                    posX = updated.offsetX,
                                    posZ = updated.distanceZ,
                                    viewerX = viewerX,
                                    viewerZ = viewerZ
                                )
                                if (facingQuat != null) {
                                    rotationState.currentRotation = facingQuat
                                    rotationTick += 1L
                                }
                            }
                        }

                        if (tapMovedMeters >= 0.012f || tapScaled || tapTilted) {
                            pendingTapJob?.cancel()
                            pendingTapJob = null
                            if (!sceneState.params.value.activePlyPath.isNullOrBlank()) {
                                sceneState.saveCurrentPhotoViewAdjust()
                            }
                        }
                    }
                )
            },
        initial = { content, attachments ->
            sceneState.registerStageOrigin(content.localSpatialCoordinateSpace.origin)
            val root = sceneController.initializeScene()
            content.addEntity(root)
            val headAnchor = sceneController.headAnchor()
            if (headAnchor != null) {
                runCatching { content.addEntity(headAnchor) }
                    .onFailure { Log.w("GaussianStage", "addEntity(headAnchor) failed: ${it.message}") }
            }
            sceneState.registerHeadAnchor(headAnchor)

            val prog = runCatching { attachments.entity("progress_3d_hud") }.getOrNull()
            val intro = runCatching { attachments.entity("slideshow_intro_card") }.getOrNull()

            sceneController.attachHudEntity(prog)
            sceneController.attachHudEntity(intro)

            progressHudEntity = prog
            introCardEntity = intro

            cardHitEntity = sceneController.cardHitProxyEntity()
            sceneReady = true
        },
        attachments = {
            AttachmentPanel(
                id = "progress_3d_hud",
                size = IntSize(240, 240),
                alignment = AttachmentPanelComponent.Alignment.CENTER
            ) {
                Spatial3DProgressOrb(isVisible = isProgressVisible)
            }
            AttachmentPanel(
                id = "slideshow_intro_card",
                size = IntSize(460, 118),
                alignment = AttachmentPanelComponent.Alignment.CENTER
            ) {
                SlideshowIntroTitleCard(introBannerAlbum)
            }
        },
        update = { content, _ ->
            @Suppress("UNUSED_VARIABLE")
            val rotTick = rotationTick
            @Suppress("UNUSED_VARIABLE")
            val revealReady = splatRevealReady

            val rp = sceneState.params.value
            val running = pipeline.uiState.value.isRunning
            val waitingDock = rp.isWaitingForDockPose
            val splatShown = !waitingDock && splatRevealReady && !rp.is2DMode && !rp.isLoadingScene && !rp.activePlyPath.isNullOrBlank()
            val convPath = pipeline.uiState.value.convertingPhotoPath
            val cardInPlanar = rp.isPhotoPreviewPlanarOpen ||
                (rp.isSecondaryPreviewPlanarOpen &&
                    (convPath == rp.secondaryPreviewPhotoPath || rp.activePhotoPath == rp.secondaryPreviewPhotoPath))
            val cardInteractive = !waitingDock &&
                !cardInPlanar &&
                !rp.activePhotoPath.isNullOrBlank() &&
                !(running && convPath == rp.activePhotoPath) &&
                !rp.isLoadingScene &&
                (rp.is2DMode || rp.activePlyPath.isNullOrBlank())
            val genState = sceneState.generatingProgress.value
            val isGeneratingThis = !waitingDock &&
                !cardInPlanar &&
                !rp.activePhotoPath.isNullOrBlank() &&
                ((running && convPath == rp.activePhotoPath) ||
                    (rp.isLoadingScene && genState.photoPath == rp.activePhotoPath && genState.percent > 0))
            val cardShown = !waitingDock &&
                !cardInPlanar &&
                !rp.activePhotoPath.isNullOrBlank() &&
                (rp.is2DMode || rp.activePlyPath.isNullOrBlank() || isGeneratingThis || (allow2DCrossfade && photoCardAlpha.value > 0.01f))
            val progressShown = isGeneratingThis
            val introShown = introBannerAlbum != null

            val finalRot = applyLocalTilt(rotationState.currentRotation, rp.yawDeg, rp.pitchDeg)
            sceneController.setDarkImmersion(
                level = rp.darkImmersionLevel,
                anchorX = rp.offsetX,
                anchorY = rp.heightY,
                anchorZ = rp.distanceZ,
                facingRot = rotationState.currentRotation
            )

            val t = if (splatShown) bloomAnim.value else 1.0f
            val effScale = rp.scale * (0.72f + 0.28f * t)
            sceneController.updateTransform(
                visible = splatShown,
                scale = effScale,
                offsetX = rp.offsetX,
                heightY = rp.heightY + GAUSSIAN_HEIGHT_OFFSET_M,
                distanceZ = rp.distanceZ,
                rotation = if (splatShown) finalRot else Quat.identity()
            )
            sceneController.updatePhotoPlaneTransform(
                visible = cardShown,
                offsetX = rp.offsetX,
                heightY = rp.heightY,
                distanceZ = rp.distanceZ,
                scale = rp.scale,
                rotation = finalRot,
                alpha = photoCardAlpha.value,
                interactive2D = cardInteractive
            )
            sceneController.positionProgress3DHud(
                hudEntity = progressHudEntity,
                visible = false,
                offsetX = rp.offsetX,
                heightY = rp.heightY,
                distanceZ = rp.distanceZ,
                scale = rp.scale,
                rotation = finalRot
            )
            sceneController.updateProgressOrb3D(
                visible = progressShown,
                percent = genState.percent.coerceIn(1, 99),
                offsetX = rp.offsetX,
                heightY = rp.heightY,
                distanceZ = rp.distanceZ,
                scale = rp.scale,
                rotation = finalRot,
                loadingOnly = false
            )
            sceneController.positionIntroCardHud(introCardEntity, introShown, rp.offsetX, rp.heightY, rp.distanceZ)
        }
    )
}

@Composable
private fun Spatial3DProgressOrb(isVisible: Boolean) {
    if (!isVisible) {
        Box(modifier = Modifier.size(1.dp))
        return
    }
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val uiState by app.pipeline.uiState.collectAsState()
    val renderParams by app.sceneState.params.collectAsState()
    val genProgress by app.sceneState.generatingProgress.collectAsState()

    var timedProgress by remember(uiState.convertingPhotoPath, renderParams.activePhotoPath) {
        mutableFloatStateOf(0.01f)
    }
    LaunchedEffect(isVisible, uiState.convertingPhotoPath) {
        if (!isVisible) return@LaunchedEffect
        val startMs = System.currentTimeMillis()
        var current = 0.01f
        timedProgress = current
        while (true) {
            val st = app.pipeline.uiState.value
            val rp = app.sceneState.params.value
            val isCompiling = st.currentStage.contains("编译")
            val expectedMs = if (isCompiling) 90000f else 15000f
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L).toFloat()
            val t = (elapsed / expectedMs).coerceIn(0f, 1f)
            val eased = 0.65f * t + 0.35f * (1f - (1f - t) * (1f - t))
            val target = if (rp.isLoadingScene && !st.isRunning) {
                0.99f
            } else {
                0.01f + 0.98f * eased
            }
            if (target > current) {
                current = target.coerceAtMost(0.99f)
                timedProgress = current
            }
            delay(33L)
        }
    }
    val pct = if (genProgress.photoPath == renderParams.activePhotoPath && genProgress.percent > 0) {
        genProgress.percent.coerceIn(1, 99)
    } else {
        (timedProgress * 100f).toInt().coerceIn(1, 99)
    }

    val infiniteTransition = rememberInfiniteTransition(label = "orbSpin")
    val spinDeg by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "spinDeg"
    )
    val glowAlpha by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowAlpha"
    )

    PicoTheme {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(188.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xEC0B1220),
                                Color(0xDC111827),
                                Color(0xCC090D16)
                            )
                        )
                    )
                    .border(1.2.dp, Color(0x557DD3FC), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                    val strokeOuter = 8.dp.toPx()
                    val strokeInner = 2.5.dp.toPx()
                    val diameter = size.minDimension
                    val cx = size.width * 0.5f
                    val cy = size.height * 0.5f
                    val radius = (diameter - strokeOuter) * 0.5f

                    // Ambient inner subtle orbit ring
                    drawCircle(
                        color = Color(0x2E7DD3FC),
                        radius = radius - strokeOuter * 1.4f,
                        center = Offset(cx, cy),
                        style = Stroke(width = strokeInner)
                    )

                    // Base track
                    drawCircle(
                        color = Color(0x28FFFFFF),
                        radius = radius,
                        center = Offset(cx, cy),
                        style = Stroke(width = strokeOuter)
                    )

                    // Slow shimmering ambient arc
                    drawArc(
                        color = Color(0x44A5B4FC).copy(alpha = glowAlpha * 0.45f),
                        startAngle = spinDeg,
                        sweepAngle = 110f,
                        useCenter = false,
                        topLeft = Offset(cx - radius, cy - radius),
                        size = Size(radius * 2f, radius * 2f),
                        style = Stroke(width = strokeOuter * 0.55f, cap = StrokeCap.Round)
                    )

                    // Main progress arc
                    val sweep = (timedProgress * 360f).coerceIn(8f, 360f)
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(
                                Color(0xFF38BDF8),
                                Color(0xFF818CF8),
                                Color(0xFFBAE6FD),
                                Color(0xFF38BDF8)
                            )
                        ),
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = Offset(cx - radius, cy - radius),
                        size = Size(radius * 2f, radius * 2f),
                        style = Stroke(width = strokeOuter, cap = StrokeCap.Round)
                    )

                    // Glowing tip particle
                    val tipRad = (-90f + sweep) * (PI / 180.0)
                    val tipX = cx + (radius * cos(tipRad)).toFloat()
                    val tipY = cy + (radius * sin(tipRad)).toFloat()
                    drawCircle(
                        color = Color(0x8838BDF8).copy(alpha = glowAlpha),
                        radius = strokeOuter * 1.15f,
                        center = Offset(tipX, tipY)
                    )
                    drawCircle(
                        color = Color.White,
                        radius = strokeOuter * 0.52f,
                        center = Offset(tipX, tipY)
                    )
                }

                Text(
                    text = "$pct%",
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }
        }
    }
}

@Composable
private fun SlideshowIntroTitleCard(albumInfo: Pair<String, Int>?) {
    if (albumInfo == null) {
        Box(modifier = Modifier.size(1.dp))
        return
    }
    PicoTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(26.dp))
                .background(Color(0xC8181512))
                .border(1.2.dp, Color(0x557DD3FC), RoundedCornerShape(26.dp))
                .padding(horizontal = 24.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "《${albumInfo.first}》",
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "${albumInfo.second} 段立体空间回忆 · 顺序放映中",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Color(0xFFBAE6FD),
                textAlign = TextAlign.Center
            )
        }
    }
}
