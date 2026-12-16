package com.yuha.picosharpqnn.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.AttachmentPanelComponent
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hmd.HMDPose
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTransformGesture
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.ProjectiveMeshRenderUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

private const val CAPTURE_STAGE_TAG = "CaptureStage"
private const val PHOTO_CARD_SIZE_M = 0.56f
private const val PHOTO_SPAWN_DIST_M = 1.45f

private class FloatingCapturedPhoto(
    val id: String,
    val file: File,
    val rootEntity: Entity,
    val photoEntity: Entity,
    val photoMesh: MeshResource,
    val photoTexture: TextureResource,
    val photoMaterial: UnlitMaterial,
    val hitShape: ShapeResource,
    val hitMaterial: PhysicsMaterialResource,
    var posX: Float,
    var posY: Float,
    var posZ: Float,
    var baseFacingRot: Quat,
    var yawDeg: Float = 0f,
    var pitchDeg: Float = 0f,
    var scale: Float = 1.0f
) {
    fun effectiveRotation(): Quat {
        var rot = if (baseFacingRot.isFinite()) baseFacingRot else Quat.identity()
        if (abs(yawDeg) >= 0.05f) {
            val yawQuat = EulerAngles(0f, yawDeg, 0f).toQuat()
            if (yawQuat.isFinite()) {
                rot = rot.times(yawQuat).normalize().takeIf { it.isFinite() } ?: rot
            }
        }
        if (abs(pitchDeg) >= 0.05f) {
            val pitchQuat = EulerAngles(pitchDeg, 0f, 0f).toQuat()
            if (pitchQuat.isFinite()) {
                rot = rot.times(pitchQuat).normalize().takeIf { it.isFinite() } ?: rot
            }
        }
        return rot
    }

    fun applyCurrentTransform() {
        val s = scale.coerceIn(0.35f, 3.5f)
        ProjectiveMeshRenderUtils.applyTransform(
            entity = rootEntity,
            pos = Vector3(posX, posY, posZ),
            rot = effectiveRotation(),
            scale = Vector3(s, s, s)
        )
    }

    fun dispose() {
        runCatching { photoEntity.removeFromParent() }
        runCatching { photoEntity.destroy(true) }
        runCatching { rootEntity.removeFromParent() }
        runCatching { rootEntity.destroy(true) }
        runCatching { photoMesh.close() }
        runCatching { photoTexture.close() }
        runCatching { photoMaterial.close() }
        runCatching { hitShape.close() }
        runCatching { hitMaterial.close() }
    }
}

private fun computeFacingYawQuat(dxToUser: Float, dzToUser: Float): Quat {
    val len = hypot(dxToUser, dzToUser)
    if (len < 1e-4f) return Quat.identity()
    val yawDeg = Math.toDegrees(atan2(dxToUser.toDouble(), dzToUser.toDouble())).toFloat()
    val cand = EulerAngles(0f, yawDeg, 0f).toQuat()
    val check = cand.rotateVector(Vector3(0f, 0f, 1f))
    val chosen = if (check.x * dxToUser + check.z * dzToUser < 0f) {
        EulerAngles(0f, -yawDeg, 0f).toQuat()
    } else {
        cand
    }
    return chosen.normalize().takeIf { it.isFinite() } ?: Quat.identity()
}

private fun extractHmdForward(rot: Quat): Vector3 {
    val safeRot = if (rot.isFinite()) rot else Quat.identity()
    val fwd = safeRot.rotateVector(Vector3(0f, 0f, -1f))
    val len = sqrt(fwd.x * fwd.x + fwd.y * fwd.y + fwd.z * fwd.z)
    return if (len > 1e-4f) Vector3(fwd.x / len, fwd.y / len, fwd.z / len) else Vector3(0f, 0f, -1f)
}

private fun extractHmdHorizontalRight(rot: Quat?): Pair<Float, Float> {
    val safeRot = rot?.takeIf { it.isFinite() } ?: return 1f to 0f
    val fwd = extractHmdForward(safeRot)
    val hLen = hypot(fwd.x, fwd.z)
    if (hLen < 0.05f) return 1f to 0f
    val fx = fwd.x / hLen
    val fz = fwd.z / hLen
    return (-fz) to fx
}

@Composable
fun SpatialCaptureStageScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val navigator = LocalSpatialNavigator.current
    val lengthConverter = LocalPhysicalLengthConverter.current
    val scope = rememberCoroutineScope()

    val isCapturing by app.gestureCaptureController.isCapturingFlow.collectAsState()
    val renderParams by app.sceneState.params.collectAsState()
    var capturedCount by remember { mutableIntStateOf(0) }
    var isExiting by remember { mutableStateOf(false) }

    val cards = remember { mutableListOf<FloatingCapturedPhoto>() }
    val cardsByEntity = remember { HashMap<Entity, FloatingCapturedPhoto>() }
    var stageRootEntity by remember { mutableStateOf<Entity?>(null) }
    var cardsRootEntity by remember { mutableStateOf<Entity?>(null) }
    var hudEntity by remember { mutableStateOf<Entity?>(null) }
    var sceneReady by remember { mutableStateOf(false) }
    var hudPlacedOnce by remember { mutableStateOf(false) }
    var lastHudAnchorPos by remember { mutableStateOf(Vector3(0f, 1.08f, -1.15f)) }
    var lastHudAnchorFwd by remember { mutableStateOf(Vector3(0f, 0f, -1f)) }
    var latestHmdPose by remember { mutableStateOf<HMDPose?>(null) }
    var transformTick by remember { mutableLongStateOf(0L) }

    fun findCardForEntity(target: Entity?): FloatingCapturedPhoto? {
        if (target == null) return null
        cardsByEntity[target]?.let { return it }
        // Fallback: match by entity name prefix if hit returned child mesh
        val name = runCatching { target.getName() }.getOrNull().orEmpty()
        if (name.isNotBlank()) {
            cards.firstOrNull { name.contains(it.id) }?.let { return it }
        }
        return cards.lastOrNull()
    }

    fun placeHudBelowHmd(pose: HMDPose?, force: Boolean) {
        val hud = hudEntity ?: return
        val hmdPos = pose?.position?.takeIf { it.isFinite() }
        val hmdRot = pose?.rotation?.takeIf { it.isFinite() }
        if (hmdPos == null || hmdRot == null) {
            if (force) {
                ProjectiveMeshRenderUtils.applyTransform(
                    entity = hud,
                    pos = Vector3(0f, 1.08f, -1.15f),
                    rot = Quat.identity(),
                    scale = Vector3(1f, 1f, 1f)
                )
            }
            return
        }
        val fwd = extractHmdForward(hmdRot)
        val horizLen = hypot(fwd.x, fwd.z)
        val fx = if (horizLen > 0.05f) fwd.x / horizLen else 0f
        val fz = if (horizLen > 0.05f) fwd.z / horizLen else -1f

        val curDot = fx * lastHudAnchorFwd.x + fz * lastHudAnchorFwd.z
        val moveDist = hypot(hmdPos.x - lastHudAnchorPos.x, hmdPos.z - lastHudAnchorPos.z)
        if (!force && hudPlacedOnce && curDot > 0.55f && moveDist < 1.1f) {
            return
        }

        val hudDist = 1.15f
        val hx = hmdPos.x + fx * hudDist
        val hy = (hmdPos.y - 0.36f).coerceIn(0.75f, 1.45f)
        val hz = hmdPos.z + fz * hudDist
        val yawRot = computeFacingYawQuat(hmdPos.x - hx, hmdPos.z - hz)
        val tiltedRot = yawRot.times(EulerAngles(-16f, 0f, 0f).toQuat()).normalize()
            .takeIf { it.isFinite() } ?: yawRot

        ProjectiveMeshRenderUtils.applyTransform(
            entity = hud,
            pos = Vector3(hx, hy, hz),
            rot = tiltedRot,
            scale = Vector3(1f, 1f, 1f)
        )
        lastHudAnchorPos = Vector3(hmdPos.x, hmdPos.y, hmdPos.z)
        lastHudAnchorFwd = Vector3(fx, 0f, fz)
        hudPlacedOnce = true
    }

    fun spawnPhotoCardInSpace(file: File) {
        val parent = cardsRootEntity ?: return
        val poseSnapshot = latestHmdPose
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                ProjectiveMeshRenderUtils.decodeOrientedBitmap(file, maxSide = 1024)
            } ?: return@launch

            withContext(Dispatchers.Main.immediate) {
                val hmdPos = poseSnapshot?.position?.takeIf { it.isFinite() }
                val hmdRot = poseSnapshot?.rotation?.takeIf { it.isFinite() }

                val basePos: Vector3
                val rightVec: Vector3
                val forwardVec: Vector3
                val viewerX: Float
                val viewerZ: Float

                if (hmdPos != null && hmdRot != null) {
                    val fwd = extractHmdForward(hmdRot)
                    val horizLen = hypot(fwd.x, fwd.z)
                    val fx = if (horizLen > 0.05f) fwd.x / horizLen else 0f
                    val fz = if (horizLen > 0.05f) fwd.z / horizLen else -1f
                    forwardVec = Vector3(fx, 0f, fz)
                    // Right vector in right-handed Y-up: fwd x up = (-fz, 0, fx)
                    rightVec = Vector3(-fz, 0f, fx)
                    val rawY = (hmdPos.y + fwd.y * PHOTO_SPAWN_DIST_M).coerceIn(0.75f, 2.35f)
                    basePos = Vector3(
                        hmdPos.x + fwd.x * PHOTO_SPAWN_DIST_M,
                        rawY,
                        hmdPos.z + fwd.z * PHOTO_SPAWN_DIST_M
                    )
                    viewerX = hmdPos.x
                    viewerZ = hmdPos.z
                } else {
                    forwardVec = Vector3(0f, 0f, -1f)
                    rightVec = Vector3(1f, 0f, 0f)
                    basePos = Vector3(0f, 1.50f, -PHOTO_SPAWN_DIST_M)
                    viewerX = 0f
                    viewerZ = 0f
                }

                // Avoid stacking directly on top of an already-placed card when taking multiple shots in place
                var spawnX = basePos.x
                var spawnY = basePos.y
                var spawnZ = basePos.z
                val stepOffsets = floatArrayOf(0f, 0.36f, -0.36f, 0.72f, -0.72f, 1.08f, -1.08f)
                for (step in stepOffsets) {
                    val cx = basePos.x + rightVec.x * step
                    val cz = basePos.z + rightVec.z * step
                    val collides = cards.any { existing ->
                        val ddx = existing.posX - cx
                        val ddy = existing.posY - spawnY
                        val ddz = existing.posZ - cz
                        sqrt(ddx * ddx + ddy * ddy + ddz * ddz) < 0.34f
                    }
                    if (!collides) {
                        spawnX = cx
                        spawnZ = cz
                        break
                    }
                    // If all horizontal slots are occupied, step slightly closer so new shot stays visible
                    spawnX = basePos.x + rightVec.x * ((cards.size % 5 - 2) * 0.22f)
                    spawnZ = basePos.z - forwardVec.z * (0.04f * ((cards.size % 4) + 1))
                }

                val facingRot = computeFacingYawQuat(viewerX - spawnX, viewerZ - spawnZ)
                val cardId = "CapCard_${System.currentTimeMillis()}_${cards.size}"

                runCatching {
                    val tex = TextureResource.create(bitmap)
                    if (!bitmap.isRecycled) bitmap.recycle()

                    val photoMesh = runCatching {
                        MeshResource.createVideoPanel(PHOTO_CARD_SIZE_M, PHOTO_CARD_SIZE_M, 0.024f)
                    }.getOrElse {
                        MeshResource.createPlane(PHOTO_CARD_SIZE_M, PHOTO_CARD_SIZE_M, 0f)
                    }

                    val photoMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                        setBaseColor(Color4(1f, 1f, 1f, 1f))
                        setBaseColorTexture(tex)
                        setDepthTest(true)
                        setDepthWrite(true)
                        setApplyToneMapping(false)
                        setCullingMode(MaterialCullingMode.NONE)
                    }

                    val hitShape = ShapeResource.createBox(Vector3(PHOTO_CARD_SIZE_M, PHOTO_CARD_SIZE_M, 0.05f))
                    val hitMat = PhysicsMaterialResource(0.5f, 0.5f, 0.0f)

                    val cardRoot = Entity().apply {
                        setName(cardId)
                        setParent(parent)
                        components.set(CollisionComponent(listOf(hitShape), hitMat))
                        components.set(InteractableComponent())
                    }
                    val photoEnt = Entity().apply {
                        setName("${cardId}_photo")
                        setParent(cardRoot)
                        components.set(ModelComponent(photoMesh, photoMat))
                    }

                    ProjectiveMeshRenderUtils.applyTransform(
                        entity = photoEnt,
                        pos = Vector3(0f, 0f, 0f),
                        rot = Quat.identity(),
                        scale = Vector3(1f, 1f, 1f)
                    )

                    val card = FloatingCapturedPhoto(
                        id = cardId,
                        file = file,
                        rootEntity = cardRoot,
                        photoEntity = photoEnt,
                        photoMesh = photoMesh,
                        photoTexture = tex,
                        photoMaterial = photoMat,
                        hitShape = hitShape,
                        hitMaterial = hitMat,
                        posX = spawnX,
                        posY = spawnY,
                        posZ = spawnZ,
                        baseFacingRot = facingRot
                    )
                    card.applyCurrentTransform()
                    cards.add(card)
                    cardsByEntity[cardRoot] = card
                    cardsByEntity[photoEnt] = card
                    capturedCount = cards.size
                    Log.i(CAPTURE_STAGE_TAG, "Spawned floating photo card #${cards.size} at ($spawnX, $spawnY, $spawnZ)")
                }.onFailure { err ->
                    if (!bitmap.isRecycled) bitmap.recycle()
                    Log.w(CAPTURE_STAGE_TAG, "Failed to spawn floating photo card: ${err.message}", err)
                }
            }
        }
    }

    fun exitCaptureModeToMain() {
        if (isExiting) return
        isExiting = true
        app.gestureCaptureController.yeahCaptureEnabled = false
        app.gestureCaptureController.onCaptureSessionPhotoSaved = null
        app.sceneState.exitSpatialCaptureMode()
        scope.launch {
            val restored = app.volumeManager.restoreSuspendedVolumes()
            for ((containerId, tag) in restored) {
                runCatching { navigator.restoreWindowContainer(containerId, tag) }
            }
            reopenMainGalleryFromSharedSpace(app, navigator)
            delay(120L)
            runCatching { navigator.closeStage() }
                .onFailure { Log.w(CAPTURE_STAGE_TAG, "closeStage skipped: ${it.message}") }
        }
    }

    // Activate Full-Space hand tracking (left + right Yeah) & HMD pose tracking
    DisposableEffect(Unit) {
        app.gestureCaptureController.yeahCaptureEnabled = true
        app.gestureCaptureController.onCaptureSessionPhotoSaved = { savedFile ->
            spawnPhotoCardInSpace(savedFile)
        }
        app.gestureCaptureController.ensureTrackingActive()

        val hmdProvider = runCatching { HMDTrackingProvider() }.getOrNull()
        val hmdJob = scope.launch(Dispatchers.Default) {
            if (hmdProvider != null) {
                runCatching { hmdProvider.start() }
                    .onSuccess { Log.i(CAPTURE_STAGE_TAG, "HMDTrackingProvider start=$it state=${hmdProvider.state}") }
                    .onFailure { Log.w(CAPTURE_STAGE_TAG, "HMDTrackingProvider start failed: ${it.message}") }
                runCatching {
                    hmdProvider.dataFlow.collect { data ->
                        latestHmdPose = data.hmdPose
                    }
                }
            }
        }

        val hudFollowJob = scope.launch(Dispatchers.Main) {
            delay(250L)
            placeHudBelowHmd(latestHmdPose, force = true)
            while (isActive) {
                delay(1200L)
                placeHudBelowHmd(latestHmdPose, force = false)
            }
        }

        onDispose {
            hudFollowJob.cancel()
            hmdJob.cancel()
            runCatching { hmdProvider?.stop() }
            app.gestureCaptureController.yeahCaptureEnabled = false
            app.gestureCaptureController.onCaptureSessionPhotoSaved = null
            cards.forEach { it.dispose() }
            cards.clear()
            cardsByEntity.clear()
            runCatching { cardsRootEntity?.removeFromParent() }
            runCatching { cardsRootEntity?.destroy(true) }
            runCatching { stageRootEntity?.removeFromParent() }
            runCatching { stageRootEntity?.destroy(true) }
        }
    }

    // Auto-clear toast after 2.4s
    LaunchedEffect(renderParams.toastMessage) {
        if (!renderParams.toastMessage.isNullOrBlank()) {
            delay(2400L)
            app.sceneState.showToast(null)
        }
    }

    val cardsTarget = remember(cardsRootEntity) {
        TargetEntity.any()
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(sceneReady, cardsTarget) {
                if (!sceneReady) return@pointerInput
                var activeCard: FloatingCapturedPhoto? = null
                var latchedMode = 0 // 0=unset, 1=MOVE, 2=ROTATE, 3=SCALE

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
                    targetedToEntity = cardsTarget,
                    constraintsRotationAxis = null,
                    onTransformBegin = {
                        activeCard = null
                        latchedMode = decideSingleHandMode()
                    },
                    onTransformEnd = {
                        activeCard = null
                        latchedMode = 0
                    },
                    onTransformCancel = {
                        activeCard = null
                        latchedMode = 0
                    },
                    onTransform = { transformValue ->
                        val card = activeCard ?: findCardForEntity(transformValue.targetEntity)?.also {
                            activeCard = it
                        } ?: return@detectSpatialTransformGesture

                        val d = transformValue.dragAmount
                        val factor = transformValue.scaleValue
                        val hasScaleChange = factor.isFinite() && factor != 1.0f && factor in 0.5f..2.0f &&
                            abs(factor - 1.0f) > 0.004f

                        if (hasScaleChange || (latchedMode == 3 && factor.isFinite() && factor != 1.0f && factor in 0.5f..2.0f)) {
                            latchedMode = 3
                            card.scale = (card.scale * factor).coerceIn(0.35f, 3.5f)
                            card.applyCurrentTransform()
                            transformTick += 1L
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
                                val viewerPos = latestHmdPose?.position?.takeIf { it.isFinite() }
                                val vx = viewerPos?.x ?: 0f
                                val vy = viewerPos?.y ?: card.posY
                                val vz = viewerPos?.z ?: 0f
                                val distToViewer = sqrt(
                                    (card.posX - vx) * (card.posX - vx) +
                                        (card.posY - vy) * (card.posY - vy) +
                                        (card.posZ - vz) * (card.posZ - vz)
                                ).coerceIn(0.65f, 4.5f)
                                val distNorm = 2.0f / distToViewer

                                val dx = if (d.x.isFinite()) {
                                    lengthConverter.run { dpToLength(d.x.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                } else 0f
                                val dz = if (d.z.isFinite()) {
                                    lengthConverter.run { dpToLength(d.z.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                } else 0f
                                val (rx, rz) = extractHmdHorizontalRight(latestHmdPose?.rotation)
                                val rightDelta = (dx * rx + dz * rz).coerceIn(-0.4f, 0.4f)
                                if (abs(rightDelta) > 0.0005f) {
                                    card.yawDeg += -rightDelta * 10.00f * distNorm
                                }
                                if (d.y.isFinite() && d.y != 0f) {
                                    val dy = -lengthConverter.run { dpToLength(d.y.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                    if (abs(dy) > 0.0005f) {
                                        card.pitchDeg += dy * 10.00f * distNorm
                                    }
                                }
                                card.applyCurrentTransform()
                                transformTick += 1L
                            } else if (d.x.isFinite() && d.y.isFinite() && d.z.isFinite() &&
                                (d.x != 0f || d.y != 0f || d.z != 0f)
                            ) {
                                val dx = lengthConverter.run { dpToLength(d.x.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                val dy = -lengthConverter.run { dpToLength(d.y.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                val dz = lengthConverter.run { dpToLength(d.z.toDp(), LengthUnit.Meters) }.coerceIn(-0.4f, 0.4f)
                                // dragAmount is already in Stage world space; translate directly so 360-degree carrying never reverses.
                                card.posX += dx
                                card.posY = (card.posY + dy).coerceIn(0.25f, 3.20f)
                                card.posZ += dz
                                val viewerPos = latestHmdPose?.position?.takeIf { it.isFinite() }
                                val vx = viewerPos?.x ?: 0f
                                val vz = viewerPos?.z ?: 0f
                                card.baseFacingRot = computeFacingYawQuat(vx - card.posX, vz - card.posZ)
                                card.applyCurrentTransform()
                                transformTick += 1L
                            }
                        }
                    }
                )
            },
        initial = { content, attachments ->
            val root = Entity().apply { setName("CaptureStageRoot") }
            val cardsRoot = Entity().apply {
                setName("CapturedPhotoCardsRoot")
                setParent(root)
            }
            ProjectiveMeshRenderUtils.applyTransform(root, Vector3(0f, 0f, 0f), Quat.identity(), Vector3(1f, 1f, 1f))
            ProjectiveMeshRenderUtils.applyTransform(cardsRoot, Vector3(0f, 0f, 0f), Quat.identity(), Vector3(1f, 1f, 1f))
            content.addEntity(root)

            val hud = runCatching { attachments.entity("capture_hud") }.getOrNull()
            if (hud != null) {
                hud.setParent(root)
                ProjectiveMeshRenderUtils.applyTransform(
                    entity = hud,
                    pos = Vector3(0f, 1.08f, -1.15f),
                    rot = EulerAngles(-16f, 0f, 0f).toQuat(),
                    scale = Vector3(1f, 1f, 1f)
                )
            }

            stageRootEntity = root
            cardsRootEntity = cardsRoot
            hudEntity = hud
            sceneReady = true
        },
        attachments = {
            AttachmentPanel(
                id = "capture_hud",
                size = IntSize(960, 160),
                alignment = AttachmentPanelComponent.Alignment.CENTER
            ) {
                CaptureModeFloatingHud(
                    capturedCount = capturedCount,
                    isCapturing = isCapturing,
                    toastMessage = renderParams.toastMessage,
                    onBackToMain = { exitCaptureModeToMain() },
                    onManualShutter = { app.gestureCaptureController.triggerManualCapture() }
                )
            }
        },
        update = { _, _ ->
            @Suppress("UNUSED_VARIABLE")
            val tick = transformTick
        }
    )
}

@Composable
private fun CaptureModeFloatingHud(
    capturedCount: Int,
    isCapturing: Boolean,
    toastMessage: String?,
    onBackToMain: () -> Unit,
    onManualShutter: () -> Unit
) {
    val glassBrush = rememberPhotoGlassBrush(null)
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(glassBrush)
                .border(1.dp, SpatialGlassBorderColor, RoundedCornerShape(999.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Back to main interface button (identified by back arrow icon)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .spatialHoverEffect()
                    .clip(CircleShape)
                    .background(Color(0x2EFFFFFF))
                    .border(1.dp, Color(0x55FFFFFF), CircleShape)
                    .clickable(onClick = onBackToMain),
                contentAlignment = Alignment.Center
            ) {
                BackArrowVectorIcon(
                    color = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (isCapturing) "正在拍摄..." else "✌️ 任一手比耶即可拍照",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                Text(
                    text = if (!toastMessage.isNullOrBlank()) {
                        toastMessage
                    } else if (capturedCount == 0) {
                        "照片会悬浮在前方，支持捏合移动、缩放与旋转"
                    } else {
                        "已拍 $capturedCount 张 · 右手移动 · 左手旋转 · 双手缩放"
                    },
                    fontSize = 11.sp,
                    color = Color(0xCCCBD5E1),
                    maxLines = 1
                )
            }

            // Backup manual shutter button
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .spatialHoverEffect()
                    .clip(CircleShape)
                    .background(if (isCapturing) Color(0xFF38BDF8) else Color(0xFF0284C7))
                    .border(1.5.dp, Color(0xFFBAE6FD), CircleShape)
                    .clickable(enabled = !isCapturing, onClick = onManualShutter),
                contentAlignment = Alignment.Center
            ) {
                CameraVectorIcon(
                    color = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
