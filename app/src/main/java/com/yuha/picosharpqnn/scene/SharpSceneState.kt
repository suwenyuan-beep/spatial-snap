package com.yuha.picosharpqnn.scene

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.yuha.picosharpqnn.qnn.QnnSharpPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

data class StageRenderParams(
    val hasShownSplash: Boolean = false,
    val isWaitingForDockPose: Boolean = false,
    val isGalleryOpen: Boolean = true,
    val isGalleryMinimized: Boolean = false,
    val isGalleryWindowVisible: Boolean = true,
    val galleryBringToFrontToken: Long = 0L,
    val isPhotoPreviewPlanarOpen: Boolean = false,
    val isPhotoPreviewTransparentAnchor: Boolean = false,
    val pendingInstantPlyPath: String? = null,
    val pendingInstantPhotoPath: String? = null,
    val pendingInstantAlbumId: String? = null,
    val pendingInstantScale: Float = 1.90f,
    val secondaryPreviewPhotoPath: String? = null,
    val isSecondaryPreviewPlanarOpen: Boolean = false,
    val inspectedPhotoPath: String? = null,
    val inspectedAlbumId: String? = null,
    val galleryFilterTab: Int = 0, // 0=全部, 1=收藏, 2=相册功能, 3=头盔本地, 4=手机传输, 5=设置
    val gallerySortMode: Int = 0, // 0=最新(时间倒序), 1=最早(时间正序)
    val galleryOnly3D: Boolean = false,
    val openedAlbumId: String? = null,
    val activePhotoPath: String? = null,
    val activePlyPath: String? = null,
    val reloadToken: Long = 0L,
    val revealToken: Long = 0L,
    val poseResetToken: Long = 0L,
    val is2DMode: Boolean = false,
    val darkImmersionLevel: Float = 0f,
    val showNoteCard: Boolean = false,
    val isEditingNote: Boolean = false,
    val isControlCapsuleVisible: Boolean = false,
    val activeAlbumId: String? = null,
    val isSlideshowPlaying: Boolean = false,
    val scale: Float = 1.0f,
    val offsetX: Float = 0f,
    val heightY: Float = 1.55f,
    val baseSpawnHeightY: Float = 1.50f,
    val distanceZ: Float = -2.0f,
    val pitchDeg: Float = 0f,
    val yawDeg: Float = 0f,
    val spawnRotation: Quat = Quat.identity(),
    val queuedPhotoPath: String? = null,
    val isLoadingScene: Boolean = false,
    val isSpatialCaptureMode: Boolean = false,
    val toastMessage: String? = null
) {
    val activePhotoName: String
        get() = activePhotoPath?.let { File(it).name } ?: ""

    val inspectedPhotoName: String
        get() = inspectedPhotoPath?.let { File(it).name } ?: ""

    val memoryTargetPhotoName: String
        get() = if (isEditingNote && inspectedPhotoName.isNotBlank() && isGalleryOpen && inspectedPhotoPath != null) {
            inspectedPhotoName
        } else {
            activePhotoName.ifBlank { inspectedPhotoName }
        }

    val darkImmersion: Boolean
        get() = darkImmersionLevel > 0.02f
}

data class PhotoPreviewResult(
    val bitmap: Bitmap?,
    val origWidth: Int,
    val origHeight: Int
)

data class StagePose(
    val position: Vector3,
    val rotation: Quat
)

data class SavedPhotoViewAdjust(
    val deltaY: Float = 0f,
    val scale: Float = 1.90f,
    val pitchDeg: Float = 0f,
    val yawDeg: Float = 0f
)

data class GeneratingProgressState(
    val photoPath: String? = null,
    val progress: Float = 0f,
    val percent: Int = 0
)

data class DirectionalDropResult(
    val dropOffsetX: Float,
    val dropHeightY: Float,
    val hintLabel: String
)

fun resolveDirectionalDrop(
    pointerInRoot: Offset,
    totalDrag: Offset,
    windowSize: IntSize,
    dragThresholdPx: Float,
    rightDropX: Float = 0.82f,
    leftDropX: Float = -0.78f
): DirectionalDropResult? {
    val outsideWindow = windowSize.width > 0 && windowSize.height > 0 && (
        pointerInRoot.x < 12f ||
            pointerInRoot.x > windowSize.width - 12f ||
            pointerInRoot.y < 12f ||
            pointerInRoot.y > windowSize.height - 12f
        )
    if (!outsideWindow && totalDrag.getDistance() < dragThresholdPx) {
        return null
    }

    val dx = if (outsideWindow && windowSize.width > 0) {
        when {
            pointerInRoot.x < 12f -> -1f
            pointerInRoot.x > windowSize.width - 12f -> 1f
            else -> totalDrag.x / windowSize.width.toFloat()
        }
    } else {
        totalDrag.x
    }
    val dy = if (outsideWindow && windowSize.height > 0) {
        when {
            pointerInRoot.y < 12f -> -1f
            pointerInRoot.y > windowSize.height - 12f -> 1f
            else -> totalDrag.y / windowSize.height.toFloat()
        }
    } else {
        totalDrag.y
    }

    return if (abs(dx) >= abs(dy)) {
        if (dx >= 0f) {
            DirectionalDropResult(rightDropX, 1.52f, "松手投放至右侧空间 → 3D")
        } else {
            DirectionalDropResult(leftDropX, 1.52f, "松手投放至左侧空间 → 3D")
        }
    } else {
        if (dy <= 0f) {
            DirectionalDropResult(0.15f, 1.90f, "松手投放至上方空间 → 3D")
        } else {
            DirectionalDropResult(0.15f, 1.18f, "松手投放至下方空间 → 3D")
        }
    }
}

class SharpSceneState(private val context: Context) {

    private val prefs = context.getSharedPreferences("spatial_snap_prefs", Context.MODE_PRIVATE)

    private val _params = MutableStateFlow(StageRenderParams())
    val params: StateFlow<StageRenderParams> = _params.asStateFlow()

    private val _generatingProgress = MutableStateFlow(GeneratingProgressState())
    val generatingProgress: StateFlow<GeneratingProgressState> = _generatingProgress.asStateFlow()

    fun updateGeneratingProgress(photoPath: String, progress: Float) {
        val clamped = progress.coerceIn(0.01f, 0.99f)
        val pct = (clamped * 100f).toInt().coerceIn(1, 99)
        val cur = _generatingProgress.value
        if (cur.photoPath != photoPath || cur.percent != pct || kotlin.math.abs(cur.progress - clamped) >= 0.005f) {
            _generatingProgress.value = GeneratingProgressState(
                photoPath = photoPath,
                progress = clamped,
                percent = pct
            )
        }
    }

    fun clearGeneratingProgress(photoPath: String? = null) {
        val cur = _generatingProgress.value
        if (photoPath == null || cur.photoPath == photoPath) {
            if (cur.photoPath != null || cur.percent != 0) {
                _generatingProgress.value = GeneratingProgressState()
            }
        }
    }

    fun setQueuedPhoto(photo: File?) {
        _params.update { it.copy(queuedPhotoPath = photo?.absolutePath) }
    }

    fun reopenGeneratingPhotoPreview(photo: File) {
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                is2DMode = true,
                isPhotoPreviewPlanarOpen = true,
                isPhotoPreviewTransparentAnchor = false,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible
            )
        }
    }

    private val _favoritePhotos = MutableStateFlow(
        prefs.getStringSet("favorite_photos", emptySet())?.toSet() ?: emptySet()
    )
    val favoritePhotos: StateFlow<Set<String>> = _favoritePhotos.asStateFlow()

    private val _phonePhotos = MutableStateFlow(
        prefs.getStringSet("phone_photos", emptySet())?.toSet() ?: emptySet()
    )
    val phonePhotos: StateFlow<Set<String>> = _phonePhotos.asStateFlow()

    private val thumbCache = LruCache<String, PhotoPreviewResult>(160)

    fun getCachedThumbnail(photo: File, maxDim: Int = 360): PhotoPreviewResult? {
        val key = "${photo.absolutePath}:${photo.lastModified()}:$maxDim"
        val cached = thumbCache.get(key) ?: return null
        return if (cached.bitmap == null || !cached.bitmap.isRecycled) cached else null
    }

    fun hasSeenOnboardingGuide(): Boolean = prefs.getBoolean("onboarding_guide_v1_seen", false)

    fun markOnboardingGuideSeen() {
        prefs.edit().putBoolean("onboarding_guide_v1_seen", true).apply()
    }

    @Volatile
    private var liveEyeHeightY: Float? = null

    fun updateLiveEyeHeightY(y: Float) {
        if (y.isFinite() && y in 0.6f..2.3f) {
            liveEyeHeightY = y
        }
    }

    fun getLiveEyeHeightY(): Float? = liveEyeHeightY

    fun getSavedPhotoViewAdjust(photoName: String): SavedPhotoViewAdjust? {
        if (photoName.isBlank()) return null
        val raw = prefs.getString("photo_view_adj_v3_$photoName", null) ?: return null
        val parts = raw.split(',')
        if (parts.size < 4) return null
        val dy = parts[0].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(-1.2f, 1.2f) ?: 0f
        val s = parts[1].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0.30f, 8.0f) ?: 1.90f
        val p = parts[2].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(-45f, 45f) ?: 0f
        val y = parts[3].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(-45f, 45f) ?: 0f
        return SavedPhotoViewAdjust(deltaY = dy, scale = s, pitchDeg = p, yawDeg = y)
    }

    fun saveCurrentPhotoViewAdjust() {
        val cur = _params.value
        val name = cur.activePhotoName
        if (name.isBlank() || cur.activePlyPath.isNullOrBlank()) return
        val deltaY = (cur.heightY - cur.baseSpawnHeightY).coerceIn(-1.2f, 1.2f)
        val scale = cur.scale.coerceIn(0.30f, 8.0f)
        val pitch = cur.pitchDeg.coerceIn(-45f, 45f)
        val yaw = cur.yawDeg.coerceIn(-45f, 45f)
        val encoded = "$deltaY,$scale,$pitch,$yaw"
        val key = "photo_view_adj_v3_$name"
        if (prefs.getString(key, null) != encoded) {
            prefs.edit().putString(key, encoded).apply()
        }
    }

    fun clearSavedPhotoViewAdjust(photoName: String) {
        if (photoName.isBlank()) return
        prefs.edit()
            .remove("photo_view_adj_v3_$photoName")
            .remove("photo_view_adj_$photoName")
            .apply()
    }

    private val galleryInstanceCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val _activeGalleryInstanceToken = MutableStateFlow<Int?>(null)
    val activeGalleryInstanceToken: StateFlow<Int?> = _activeGalleryInstanceToken.asStateFlow()

    private val galleryTagSeq = java.util.concurrent.atomic.AtomicLong(1L)
    @Volatile
    var activeGalleryTag: String = "main_gallery_1"
        private set

    fun allocateGalleryTag(): String {
        val next = "main_gallery_${galleryTagSeq.incrementAndGet()}"
        activeGalleryTag = next
        return next
    }

    private val dockTagSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    var activeDockTag: String? = null

    fun allocateDockTag(): String {
        val next = "gallery_dock_${dockTagSeq.incrementAndGet()}"
        activeDockTag = next
        return next
    }

    fun claimPrimaryGalleryInstance(): Int {
        val token = galleryInstanceCounter.incrementAndGet()
        if (_activeGalleryInstanceToken.value == null) {
            _activeGalleryInstanceToken.value = token
        }
        return token
    }

    fun isPrimaryGalleryInstance(token: Int): Boolean =
        _activeGalleryInstanceToken.value == token

    fun releaseGalleryInstance(token: Int) {
        if (_activeGalleryInstanceToken.value == token) {
            _activeGalleryInstanceToken.value = null
            _params.update { it.copy(isGalleryWindowVisible = false) }
        }
    }

    fun clearGalleryInstance() {
        _activeGalleryInstanceToken.value = null
        _params.update { it.copy(isGalleryWindowVisible = false) }
    }

    fun hasMountedGalleryInstance(): Boolean = _activeGalleryInstanceToken.value != null

    private val dockInstanceCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val _activeDockInstanceToken = MutableStateFlow<Int?>(null)

    fun claimPrimaryDockInstance(): Int {
        val token = dockInstanceCounter.incrementAndGet()
        if (_activeDockInstanceToken.value == null) {
            _activeDockInstanceToken.value = token
        }
        return token
    }

    fun isPrimaryDockInstance(token: Int): Boolean =
        _activeDockInstanceToken.value == token

    fun releaseDockInstance(token: Int) {
        if (_activeDockInstanceToken.value == token) {
            _activeDockInstanceToken.value = null
        }
    }

    fun clearDockInstance() {
        _activeDockInstanceToken.value = null
    }

    fun hasMountedDockInstance(): Boolean = _activeDockInstanceToken.value != null

    private val stageOpenInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    fun tryBeginStageOpen(): Boolean = stageOpenInFlight.compareAndSet(false, true)

    fun clearStageOpenInFlight() {
        stageOpenInFlight.set(false)
    }

    private val photoPreviewCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val _activePhotoPreviewToken = MutableStateFlow<Int?>(null)

    fun claimPrimaryPhotoPreviewInstance(): Int {
        val token = photoPreviewCounter.incrementAndGet()
        if (_activePhotoPreviewToken.value == null) {
            _activePhotoPreviewToken.value = token
        }
        return token
    }

    fun isPrimaryPhotoPreviewInstance(token: Int): Boolean =
        _activePhotoPreviewToken.value == token

    fun releasePhotoPreviewInstance(token: Int) {
        if (_activePhotoPreviewToken.value == token) {
            _activePhotoPreviewToken.value = null
        }
    }

    fun hasMountedPhotoPreviewInstance(): Boolean = _activePhotoPreviewToken.value != null

    private val secondaryPreviewCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val _activeSecondaryPreviewToken = MutableStateFlow<Int?>(null)

    fun claimPrimarySecondaryPreviewInstance(): Int {
        val token = secondaryPreviewCounter.incrementAndGet()
        if (_activeSecondaryPreviewToken.value == null) {
            _activeSecondaryPreviewToken.value = token
        }
        return token
    }

    fun isPrimarySecondaryPreviewInstance(token: Int): Boolean =
        _activeSecondaryPreviewToken.value == token

    fun releaseSecondaryPreviewInstance(token: Int) {
        if (_activeSecondaryPreviewToken.value == token) {
            _activeSecondaryPreviewToken.value = null
        }
    }

    fun hasMountedSecondaryPreviewInstance(): Boolean = _activeSecondaryPreviewToken.value != null

    fun toggleFavorite(photoName: String) {
        if (photoName.isBlank()) return
        val next = _favoritePhotos.value.toHashSet()
        if (!next.add(photoName)) {
            next.remove(photoName)
        }
        prefs.edit().putStringSet("favorite_photos", HashSet(next)).apply()
        _favoritePhotos.value = next.toSet()
    }

    fun markFavorite(photoName: String) {
        if (photoName.isBlank()) return
        val next = _favoritePhotos.value.toHashSet()
        if (next.add(photoName)) {
            prefs.edit().putStringSet("favorite_photos", HashSet(next)).apply()
            _favoritePhotos.value = next.toSet()
        }
    }

    fun markPhonePhoto(photoName: String) {
        if (photoName.isBlank()) return
        val next = _phonePhotos.value.toHashSet()
        if (next.add(photoName)) {
            prefs.edit().putStringSet("phone_photos", HashSet(next)).apply()
            _phonePhotos.value = next.toSet()
        }
    }

    @Volatile
    private var stageOriginEntity: Entity? = null

    @Volatile
    private var headAnchorEntity: Entity? = null

    @Volatile
    private var galleryOriginEntity: Entity? = null

    @Volatile
    private var dockOriginEntity: Entity? = null

    @Volatile
    private var lastEyeHeightY: Float = 1.48f

    @Volatile
    private var closingGalleryForDock: Boolean = false

    @Volatile
    private var closingDockForGallery: Boolean = false

    @Volatile
    var isDockScrolling: Boolean = false
        private set

    @Volatile
    var isDockOnstage: Boolean = false
        private set

    fun setDockScrolling(active: Boolean) {
        isDockScrolling = active
    }

    fun setDockOnstage(onstage: Boolean) {
        isDockOnstage = onstage
        Log.i("SharpSceneState", "setDockOnstage: $onstage")
    }

    fun markClosingGalleryForDock() { closingGalleryForDock = true }
    fun isClosingGalleryForDockPending(): Boolean = closingGalleryForDock
    fun consumeClosingGalleryForDock(): Boolean {
        val v = closingGalleryForDock
        closingGalleryForDock = false
        return v
    }
    fun clearClosingGalleryForDock() { closingGalleryForDock = false }

    fun markClosingDockForGallery() { closingDockForGallery = true }
    fun consumeClosingDockForGallery(): Boolean {
        val v = closingDockForGallery
        closingDockForGallery = false
        return v
    }
    fun clearClosingDockForGallery() { closingDockForGallery = false }

    @Volatile
    private var primaryPreviewOriginEntity: Entity? = null

    @Volatile
    private var secondaryPreviewOriginEntity: Entity? = null

    @Volatile
    private var lastValidGalleryPose: StagePose? = null

    fun registerStageOrigin(entity: Entity?) {
        stageOriginEntity = entity
    }

    fun registerHeadAnchor(entity: Entity?) {
        headAnchorEntity = entity
    }

    fun resolveLiveHeadFrontPoseInStage(targetMeters: Float = 2.0f): StagePose? {
        val targetOrigin = stageOriginEntity ?: return null
        val cameraAnchor = headAnchorEntity ?: return null
        return runCatching {
            val headPos = cameraAnchor.convertPositionTo(Vector3(0f, 0f, 0f), targetOrigin)
            val headRot = cameraAnchor.convertRotationTo(Quat.identity(), targetOrigin).normalize()
            if (!headPos.isFinite() || !headRot.isFinite() || headRot.length() < 0.5f) {
                Log.w("SharpSceneState", "Invalid live head pose: pos=$headPos rot=$headRot")
                return@runCatching null
            }
            // In OpenXR/camera space, forward gaze is -Z.
            val gaze = headRot.rotateVector(Vector3(0f, 0f, -1f))
            val len = hypot(gaze.x, gaze.z)
            val gx: Float
            val gz: Float
            if (len > 1e-3f) {
                gx = gaze.x / len
                gz = gaze.z / len
            } else {
                gx = 0f
                gz = -1f
            }
            val posX = headPos.x + gx * targetMeters
            val posZ = headPos.z + gz * targetMeters
            val eyeY = 1.50f
            val dxToUser = -gx
            val dzToUser = -gz
            val yawDeg = Math.toDegrees(atan2(dxToUser.toDouble(), dzToUser.toDouble())).toFloat()
            val candidate = EulerAngles(0f, yawDeg, 0f).toQuat()
            val check = candidate.rotateVector(Vector3(0f, 0f, 1f))
            val facingRot = (if (check.x * dxToUser + check.z * dzToUser < 0f) {
                EulerAngles(0f, -yawDeg, 0f).toQuat()
            } else {
                candidate
            }).normalize().takeIf { it.isFinite() } ?: Quat.identity()

            Log.i(
                "SharpSceneState",
                "Live head pose -> head=(${headPos.x}, ${headPos.y}, ${headPos.z}), gazeXZ=($gx, $gz) => spawn=($posX, $eyeY, $posZ)"
            )
            StagePose(Vector3(posX, eyeY, posZ), facingRot)
        }.onFailure { err ->
            Log.w("SharpSceneState", "resolveLiveHeadFrontPoseInStage failed: ${err.message}")
        }.getOrNull()
    }

    fun resolveLiveHeadYInStage(): Float? {
        return resolveLiveHeadPosInStage()?.y
    }

    fun resolveLiveHeadPosInStage(): Vector3? {
        val targetOrigin = stageOriginEntity ?: return null
        val cameraAnchor = headAnchorEntity ?: return null
        return runCatching {
            val headPos = cameraAnchor.convertPositionTo(Vector3(0f, 0f, 0f), targetOrigin)
            if (headPos.isFinite() &&
                headPos.x in -12f..12f &&
                headPos.y in -1.5f..3.0f &&
                headPos.z in -12f..12f &&
                (hypot(headPos.x, headPos.z) > 0.01f || kotlin.math.abs(headPos.y) > 0.05f)
            ) {
                lastEyeHeightY = headPos.y
                headPos
            } else {
                Log.d("SharpSceneState", "resolveLiveHeadPosInStage raw=$headPos")
                null
            }
        }.onFailure { err ->
            Log.w("SharpSceneState", "resolveLiveHeadPosInStage failed: ${err.message}")
        }.getOrNull()
    }

    fun registerGalleryOrigin(entity: Entity?) {
        galleryOriginEntity = entity
    }

    fun registerDockOrigin(entity: Entity?) {
        dockOriginEntity = entity
        Log.i("SharpSceneState", "registerDockOrigin: nonNull=${entity != null}")
    }

    fun resolveDockPoseInStage(): StagePose? {
        if (!isDockOnstage) return null
        val targetOrigin = stageOriginEntity ?: return null
        val sourceOrigin = dockOriginEntity ?: return null
        return runCatching {
            val pos = sourceOrigin.convertPositionTo(Vector3(0f, 0f, 0f), targetOrigin)
            val rot = sourceOrigin.convertRotationTo(Quat.identity(), targetOrigin).normalize()
            val xzDist = hypot(pos.x, pos.z)
            val isUnresolvedLocalOrigin = xzDist < 0.08f &&
                kotlin.math.abs(pos.y) < 0.20f &&
                kotlin.math.abs(rot.w) > 0.999f
            if (!pos.isFinite() || !rot.isFinite() ||
                isUnresolvedLocalOrigin ||
                pos.x !in -12f..12f || pos.y !in 0.25f..3.0f || pos.z !in -12f..12f ||
                rot.length() < 0.5f
            ) {
                Log.w("SharpSceneState", "resolveDockPoseInStage rejected: pos=$pos rot=$rot")
                return@runCatching null
            }
            val fwd = rot.rotateVector(Vector3(0f, 0f, 1f))
            val uprightRot = if (hypot(fwd.x, fwd.z) > 1e-3f) {
                val yawDeg = Math.toDegrees(atan2(fwd.x.toDouble(), fwd.z.toDouble())).toFloat()
                val candidate = EulerAngles(0f, yawDeg, 0f).toQuat()
                val check = candidate.rotateVector(Vector3(0f, 0f, 1f))
                val aligned = if (check.x * fwd.x + check.z * fwd.z < 0f) {
                    EulerAngles(0f, -yawDeg, 0f).toQuat()
                } else {
                    candidate
                }
                aligned.normalize().takeIf { it.isFinite() } ?: Quat.identity()
            } else {
                Quat.identity()
            }
            Log.i(
                "SharpSceneState",
                "Resolved Dock pose: pos=(${pos.x}, ${pos.y}, ${pos.z}) rot=(${uprightRot.x}, ${uprightRot.y}, ${uprightRot.z}, ${uprightRot.w})"
            )
            StagePose(pos, uprightRot)
        }.onFailure { err ->
            Log.w("SharpSceneState", "resolveDockPoseInStage failed: ${err.message}")
        }.getOrNull()
    }

    fun resolveActivePanelPoseInStage(): StagePose? {
        val targetOrigin = stageOriginEntity ?: return lastValidGalleryPose
        val fromGallery = galleryOriginEntity
        val sourceOrigin = fromGallery ?: dockOriginEntity ?: return lastValidGalleryPose
        return runCatching {
            val pos = sourceOrigin.convertPositionTo(Vector3(0f, 0f, 0f), targetOrigin)
            val rot = sourceOrigin.convertRotationTo(Quat.identity(), targetOrigin).normalize()
            val posSq = pos.x * pos.x + pos.y * pos.y + pos.z * pos.z
            val isUnresolvedZero = posSq <= 1e-4f && kotlin.math.abs(rot.w) > 0.9999f
            if (!pos.isFinite() || !rot.isFinite() ||
                isUnresolvedZero ||
                pos.x !in -12f..12f || pos.y !in 0.25f..3.0f || pos.z !in -12f..12f ||
                rot.length() < 0.5f
            ) {
                Log.w(
                    "SharpSceneState",
                    "resolveActivePanelPoseInStage rejected (fromGallery=${fromGallery != null}): pos=$pos rot=$rot"
                )
                return@runCatching lastValidGalleryPose
            }
            val eyeY = if (fromGallery != null) {
                pos.y.coerceIn(1.15f, 1.95f).also { lastEyeHeightY = it }
            } else {
                lastEyeHeightY
            }
            val fwd = rot.rotateVector(Vector3(0f, 0f, 1f))
            val uprightRot = if (hypot(fwd.x, fwd.z) > 1e-3f) {
                val yawDeg = Math.toDegrees(atan2(fwd.x.toDouble(), fwd.z.toDouble())).toFloat()
                val candidate = EulerAngles(0f, yawDeg, 0f).toQuat()
                val check = candidate.rotateVector(Vector3(0f, 0f, 1f))
                val aligned = if (check.x * fwd.x + check.z * fwd.z < 0f) {
                    EulerAngles(0f, -yawDeg, 0f).toQuat()
                } else {
                    candidate
                }
                aligned.normalize().takeIf { it.isFinite() } ?: Quat.identity()
            } else {
                Quat.identity()
            }
            Log.i(
                "SharpSceneState",
                "Resolved active panel pose (fromGallery=${fromGallery != null}): pos=(${pos.x}, $eyeY, ${pos.z}) rot=(${uprightRot.x}, ${uprightRot.y}, ${uprightRot.z}, ${uprightRot.w})"
            )
            val resolved = StagePose(Vector3(pos.x, eyeY, pos.z), uprightRot)
            if (fromGallery != null) {
                lastValidGalleryPose = resolved
            }
            resolved
        }.getOrNull() ?: lastValidGalleryPose
    }

    fun registerPreviewOrigin(isSecondary: Boolean, entity: Entity?) {
        if (isSecondary) {
            secondaryPreviewOriginEntity = entity
        } else {
            primaryPreviewOriginEntity = entity
        }
    }

    fun resolvePlanarPoseInStage(fromSecondary: Boolean): StagePose? {
        val sourceOrigin = if (fromSecondary) {
            secondaryPreviewOriginEntity
        } else {
            primaryPreviewOriginEntity
        } ?: return null
        val targetOrigin = stageOriginEntity ?: return null
        return runCatching {
            val pos = sourceOrigin.convertPositionTo(Vector3(0f, 0f, 0f), targetOrigin)
            val rot = sourceOrigin.convertRotationTo(Quat.identity(), targetOrigin).normalize()
            val posSq = pos.x * pos.x + pos.y * pos.y + pos.z * pos.z
            if (!pos.isFinite() || !rot.isFinite() ||
                posSq <= 0.0025f ||
                pos.x !in -12f..12f || pos.y !in 0.35f..4.0f || pos.z !in -12f..12f ||
                rot.length() < 0.5f
            ) {
                Log.w("SharpSceneState", "Invalid planar pose resolved (secondary=$fromSecondary): pos=$pos rot=$rot")
                return@runCatching null
            }
            val fwd = rot.rotateVector(Vector3(0f, 0f, 1f))
            val uprightRot = if (hypot(fwd.x, fwd.z) > 1e-3f) {
                val yawDeg = Math.toDegrees(atan2(fwd.x.toDouble(), fwd.z.toDouble())).toFloat()
                val candidate = EulerAngles(0f, yawDeg, 0f).toQuat()
                val check = candidate.rotateVector(Vector3(0f, 0f, 1f))
                val aligned = if (check.x * fwd.x + check.z * fwd.z < 0f) {
                    EulerAngles(0f, -yawDeg, 0f).toQuat()
                } else {
                    candidate
                }
                aligned.normalize().takeIf { it.isFinite() } ?: Quat.identity()
            } else {
                Quat.identity()
            }
            Log.i(
                "SharpSceneState",
                "Resolved planar pose (secondary=$fromSecondary): pos=(${pos.x}, ${pos.y}, ${pos.z}) rot=(${uprightRot.x}, ${uprightRot.y}, ${uprightRot.z}, ${uprightRot.w})"
            )
            StagePose(pos, uprightRot)
        }.onFailure { err ->
            Log.w("SharpSceneState", "Failed to resolve planar pose (secondary=$fromSecondary): ${err.message}")
        }.getOrNull()
    }

    fun ensureSamplesInPhoneTab(sampleNames: Set<String>) {
        if (sampleNames.isEmpty()) return
        if (prefs.getBoolean("samples_assigned_phone_v2", false)) return
        val nextPhone = _phonePhotos.value.toHashSet().apply {
            removeAll(QnnSharpPipeline.LEGACY_SAMPLE_NAMES_V1)
            addAll(sampleNames)
        }
        val nextFav = _favoritePhotos.value.toHashSet().apply {
            removeAll(QnnSharpPipeline.LEGACY_SAMPLE_NAMES_V1)
        }
        prefs.edit()
            .putStringSet("phone_photos", HashSet(nextPhone))
            .putStringSet("favorite_photos", HashSet(nextFav))
            .putBoolean("samples_assigned_phone_v2", true)
            .apply()
        _phonePhotos.value = nextPhone.toSet()
        _favoritePhotos.value = nextFav.toSet()
    }

    fun unmarkPhonePhoto(photoName: String) {
        if (photoName.isBlank()) return
        val nextPhone = _phonePhotos.value.toHashSet()
        val phoneChanged = nextPhone.remove(photoName)
        val nextFav = _favoritePhotos.value.toHashSet()
        val favChanged = nextFav.remove(photoName)
        if (phoneChanged || favChanged) {
            prefs.edit().apply {
                if (phoneChanged) putStringSet("phone_photos", HashSet(nextPhone))
                if (favChanged) putStringSet("favorite_photos", HashSet(nextFav))
            }.apply()
            if (phoneChanged) _phonePhotos.value = nextPhone.toSet()
            if (favChanged) _favoritePhotos.value = nextFav.toSet()
        }
    }

    fun setGalleryOpen(open: Boolean) {
        _params.update { cur ->
            cur.copy(isGalleryOpen = true, isGalleryMinimized = if (open) false else cur.isGalleryMinimized)
        }
    }

    fun toggleGalleryOpen() {
        _params.update { cur ->
            cur.copy(isGalleryOpen = true, isGalleryMinimized = !cur.isGalleryMinimized)
        }
    }

    fun setGalleryMinimized(minimized: Boolean) {
        _params.update { it.copy(isGalleryOpen = true, isGalleryMinimized = minimized) }
    }

    fun toggleGalleryMinimized() {
        _params.update { it.copy(isGalleryOpen = true, isGalleryMinimized = !it.isGalleryMinimized) }
    }

    fun setGalleryWindowVisible(visible: Boolean) {
        _params.update { it.copy(isGalleryWindowVisible = visible) }
    }

    fun markSplashFinished() {
        _params.update { it.copy(hasShownSplash = true) }
    }

    fun summonMainGallery() {
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isGalleryMinimized = false,
                galleryBringToFrontToken = cur.galleryBringToFrontToken + 1L
            )
        }
    }

    fun setGalleryFilterTab(tab: Int) {
        _params.update { cur ->
            cur.copy(
                galleryFilterTab = tab.coerceIn(0, 5),
                openedAlbumId = if (tab == 2) cur.openedAlbumId else null
            )
        }
    }

    fun setGallerySortMode(mode: Int) {
        _params.update { it.copy(gallerySortMode = mode.coerceIn(0, 1)) }
    }

    fun cycleGallerySortMode() {
        _params.update { cur -> cur.copy(gallerySortMode = (cur.gallerySortMode + 1) % 2) }
    }

    fun toggleGalleryOnly3D() {
        _params.update { cur -> cur.copy(galleryOnly3D = !cur.galleryOnly3D) }
    }

    fun setOpenedAlbumId(albumId: String?) {
        _params.update { it.copy(openedAlbumId = albumId) }
    }

    fun inspectPhoto(photo: File, albumId: String? = null) {
        _params.update { cur ->
            cur.copy(
                inspectedPhotoPath = photo.absolutePath,
                inspectedAlbumId = albumId
            )
        }
    }

    fun closePhotoDetail() {
        _params.update { cur ->
            cur.copy(
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                isEditingNote = if (cur.activePhotoPath.isNullOrBlank()) false else cur.isEditingNote
            )
        }
    }

    fun setControlCapsuleVisible(visible: Boolean) {
        _params.update { it.copy(isControlCapsuleVisible = visible) }
    }

    fun toggleControlCapsule() {
        _params.update { it.copy(isControlCapsuleVisible = !it.isControlCapsuleVisible) }
    }

    fun openPhoto2DPreview(
        photo: File,
        albumId: String? = null,
        dropOffsetX: Float = 0.65f,
        dropHeightY: Float = 1.48f,
        dropDistanceZ: Float = -1.75f,
        initialScale: Float = 0.85f
    ) {
        val clampedX = dropOffsetX.coerceIn(-2.5f, 2.5f)
        val clampedY = dropHeightY.coerceIn(0.60f, 2.40f)
        val clampedZ = dropDistanceZ.coerceIn(-4.5f, -0.80f)
        val clampedS = initialScale.coerceIn(0.30f, 8.0f)
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                poseResetToken = cur.poseResetToken + 1L,
                is2DMode = true,
                isPhotoPreviewPlanarOpen = true,
                isPhotoPreviewTransparentAnchor = false,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible,
                activeAlbumId = albumId,
                isSlideshowPlaying = false,
                scale = clampedS,
                offsetX = clampedX,
                heightY = clampedY,
                distanceZ = clampedZ,
                spawnRotation = Quat.identity(),
                isLoadingScene = false
            )
        }
    }

    fun markGeneratingInPlace(photo: File) {
        _params.update { cur ->
            cur.copy(
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                is2DMode = true,
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible
            )
        }
    }

    fun reopenGeneratingStage2D(photo: File) {
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                is2DMode = true,
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible
            )
        }
    }

    fun beginWaitingForDockPose(photo: File, albumId: String? = null) {
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = true,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                activeAlbumId = albumId ?: cur.activeAlbumId,
                is2DMode = false,
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible,
                isLoadingScene = false
            )
        }
    }

    fun alignStagePoseTo(photoPath: String, pose: StagePose) {
        val clampedX = pose.position.x.coerceIn(-8.0f, 8.0f)
        val clampedY = pose.position.y.coerceIn(-2.0f, 4.0f)
        val clampedZ = pose.position.z.coerceIn(-8.0f, 8.0f)
        val safeRot = pose.rotation.takeIf { it.isFinite() } ?: Quat.identity()
        _params.update { cur ->
            if (cur.activePhotoPath != photoPath) {
                cur
            } else {
                cur.copy(
                    offsetX = clampedX,
                    heightY = clampedY,
                    distanceZ = clampedZ,
                    spawnRotation = safeRot
                )
            }
        }
    }

    fun openTransparentAnchorForStage2D(
        photo: File,
        albumId: String? = null,
        initialScale: Float = 0.95f
    ) {
        val clampedS = initialScale.coerceIn(0.30f, 8.0f)
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                is2DMode = true,
                isPhotoPreviewPlanarOpen = true,
                isPhotoPreviewTransparentAnchor = true,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = photo.absolutePath,
                pendingInstantAlbumId = albumId,
                pendingInstantScale = clampedS,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible
            )
        }
    }

    fun openStage2DPhotoAtPose(
        photo: File,
        pose: StagePose,
        albumId: String? = null,
        initialScale: Float = 0.95f
    ) {
        val clampedS = initialScale.coerceIn(0.30f, 8.0f)
        val clampedX = pose.position.x.coerceIn(-8.0f, 8.0f)
        val clampedY = pose.position.y.coerceIn(-2.0f, 4.0f)
        val clampedZ = pose.position.z.coerceIn(-8.0f, 8.0f)
        val safeRot = pose.rotation.takeIf { it.isFinite() } ?: Quat.identity()
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                poseResetToken = cur.poseResetToken + 1L,
                is2DMode = true,
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible,
                activeAlbumId = albumId ?: cur.activeAlbumId,
                isSlideshowPlaying = false,
                scale = clampedS,
                offsetX = clampedX,
                heightY = clampedY,
                baseSpawnHeightY = clampedY,
                distanceZ = clampedZ,
                spawnRotation = safeRot,
                isLoadingScene = false
            )
        }
    }

    fun openPhotoImmersive(
        photo: File,
        albumId: String? = null,
        slideshowPlaying: Boolean = false,
        keepGalleryOpen: Boolean = true,
        dropOffsetX: Float = 0f,
        dropHeightY: Float = 1.55f,
        dropDistanceZ: Float = -2.0f,
        hasMemoryContent: Boolean = false,
        initialScale: Float = 1.0f,
        startIn2D: Boolean = false
    ) {
        @Suppress("UNUSED_PARAMETER")
        val unusedMem = hasMemoryContent
        val clampedX = dropOffsetX.coerceIn(-2.5f, 2.5f)
        val clampedY = dropHeightY.coerceIn(0.60f, 2.40f)
        val clampedZ = dropDistanceZ.coerceIn(-4.5f, -0.80f)
        val clampedS = initialScale.coerceIn(0.30f, 8.0f)
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isGalleryMinimized = if (slideshowPlaying || !keepGalleryOpen) true else cur.isGalleryMinimized,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                poseResetToken = cur.poseResetToken + 1L,
                is2DMode = startIn2D,
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                queuedPhotoPath = if (photo?.absolutePath == cur.queuedPhotoPath) null else cur.queuedPhotoPath,
                isEditingNote = false,
                showNoteCard = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible,
                activeAlbumId = albumId,
                isSlideshowPlaying = slideshowPlaying,
                scale = clampedS,
                offsetX = clampedX,
                heightY = clampedY,
                distanceZ = clampedZ,
                spawnRotation = Quat.identity(),
                isLoadingScene = false
            )
        }
    }

    fun openPhotoWithPly(
        photo: File?,
        plyFile: File,
        albumId: String? = null,
        slideshowPlaying: Boolean = false,
        keepGalleryOpen: Boolean = true,
        dropOffsetX: Float = 0f,
        dropHeightY: Float = 1.55f,
        dropDistanceZ: Float = -2.0f,
        hasMemoryContent: Boolean = false,
        initialScale: Float = 1.0f,
        spawnRotation: Quat? = null,
        baseSpawnHeightY: Float = dropHeightY,
        initialPitchDeg: Float = 0f,
        initialYawDeg: Float = 0f
    ) {
        @Suppress("UNUSED_PARAMETER")
        val unusedMem = hasMemoryContent
        val hasExplicitPose = spawnRotation != null
        val clampedX = if (hasExplicitPose) dropOffsetX.coerceIn(-8.0f, 8.0f) else dropOffsetX.coerceIn(-2.5f, 2.5f)
        val clampedY = if (hasExplicitPose) dropHeightY.coerceIn(-2.0f, 4.0f) else dropHeightY.coerceIn(0.60f, 2.40f)
        val clampedBaseY = if (hasExplicitPose) baseSpawnHeightY.coerceIn(-2.0f, 4.0f) else baseSpawnHeightY.coerceIn(0.60f, 2.40f)
        val clampedZ = if (hasExplicitPose) dropDistanceZ.coerceIn(-8.0f, 8.0f) else dropDistanceZ.coerceIn(-4.5f, -0.80f)
        val clampedS = initialScale.coerceIn(0.30f, 8.0f)
        val clampedPitch = initialPitchDeg.coerceIn(-45f, 45f)
        val clampedYaw = initialYawDeg.coerceIn(-45f, 45f)
        val resolvedRot = spawnRotation?.takeIf { it.isFinite() } ?: Quat.identity()
        _params.update { cur ->
            val samePly = cur.activePlyPath == plyFile.absolutePath
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                isGalleryMinimized = if (slideshowPlaying || !keepGalleryOpen) true else cur.isGalleryMinimized,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo?.absolutePath ?: cur.activePhotoPath,
                activePlyPath = plyFile.absolutePath,
                isLoadingScene = if (samePly) cur.isLoadingScene else true,
                reloadToken = if (samePly) cur.reloadToken else cur.reloadToken + 1L,
                revealToken = cur.revealToken + 1L,
                poseResetToken = cur.poseResetToken + 1L,
                is2DMode = false,
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                queuedPhotoPath = if (photo?.absolutePath == cur.queuedPhotoPath) null else cur.queuedPhotoPath,
                isEditingNote = false,
                showNoteCard = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible,
                activeAlbumId = albumId,
                isSlideshowPlaying = slideshowPlaying,
                scale = clampedS,
                offsetX = clampedX,
                heightY = clampedY,
                baseSpawnHeightY = clampedBaseY,
                distanceZ = clampedZ,
                pitchDeg = clampedPitch,
                yawDeg = clampedYaw,
                spawnRotation = resolvedRot
            )
        }
    }

    fun openSecondaryPhotoPreview(photo: File) {
        _params.update { cur ->
            cur.copy(
                secondaryPreviewPhotoPath = photo.absolutePath,
                isSecondaryPreviewPlanarOpen = true
            )
        }
    }

    fun closeSecondaryPhotoPreview() {
        _params.update { cur ->
            cur.copy(
                secondaryPreviewPhotoPath = null,
                isSecondaryPreviewPlanarOpen = false
            )
        }
    }

    fun startGeneratingFromSecondaryPreview(photo: File) {
        _params.update { cur ->
            cur.copy(
                activePhotoPath = photo.absolutePath,
                activePlyPath = null,
                secondaryPreviewPhotoPath = photo.absolutePath,
                isSecondaryPreviewPlanarOpen = true,
                isPhotoPreviewPlanarOpen = false,
                is2DMode = true,
                isLoadingScene = false,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible
            )
        }
    }

    fun onPlyReadyForPhoto(photo: File, plyFile: File, spawnPose: StagePose? = null) {
        _params.update { cur ->
            val closePrimary = cur.isPhotoPreviewPlanarOpen && cur.activePhotoPath == photo.absolutePath
            val closeSecondary = cur.isSecondaryPreviewPlanarOpen && cur.secondaryPreviewPhotoPath == photo.absolutePath
            val validPose = spawnPose?.takeIf { it.position.isFinite() && it.rotation.isFinite() }
            val nextHeightY = validPose?.position?.y?.coerceIn(-2.0f, 4.0f) ?: cur.heightY
            cur.copy(
                activePhotoPath = photo.absolutePath,
                activePlyPath = plyFile.absolutePath,
                reloadToken = cur.reloadToken + 1L,
                revealToken = cur.revealToken + 1L,
                poseResetToken = if (validPose != null) cur.poseResetToken + 1L else cur.poseResetToken,
                offsetX = validPose?.position?.x?.coerceIn(-8.0f, 8.0f) ?: cur.offsetX,
                heightY = nextHeightY,
                baseSpawnHeightY = if (validPose != null) nextHeightY else cur.baseSpawnHeightY,
                distanceZ = validPose?.position?.z?.coerceIn(-8.0f, 8.0f) ?: cur.distanceZ,
                spawnRotation = validPose?.rotation ?: cur.spawnRotation,
                is2DMode = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible,
                isPhotoPreviewPlanarOpen = if (closePrimary) false else cur.isPhotoPreviewPlanarOpen,
                isSecondaryPreviewPlanarOpen = if (closeSecondary) false else cur.isSecondaryPreviewPlanarOpen,
                secondaryPreviewPhotoPath = if (closeSecondary) null else cur.secondaryPreviewPhotoPath
            )
        }
    }

    fun openTransparentPreviewForInstantPly(
        photo: File,
        plyFile: File,
        albumId: String? = null,
        initialScale: Float = 0.95f
    ) {
        val clampedS = initialScale.coerceIn(0.30f, 8.0f)
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                inspectedPhotoPath = null,
                inspectedAlbumId = null,
                activePhotoPath = photo.absolutePath,
                is2DMode = false,
                isPhotoPreviewPlanarOpen = true,
                isPhotoPreviewTransparentAnchor = true,
                isSecondaryPreviewPlanarOpen = false,
                secondaryPreviewPhotoPath = null,
                pendingInstantPlyPath = plyFile.absolutePath,
                pendingInstantPhotoPath = photo.absolutePath,
                pendingInstantAlbumId = albumId,
                pendingInstantScale = clampedS,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = cur.isControlCapsuleVisible
            )
        }
    }

    fun closePhotoPreviewPlanar() {
        _params.update { cur ->
            cur.copy(
                isPhotoPreviewPlanarOpen = false,
                isPhotoPreviewTransparentAnchor = false,
                pendingInstantPlyPath = null,
                pendingInstantPhotoPath = null,
                pendingInstantAlbumId = null
            )
        }
    }

    fun replaceSavedPlyPath(oldPath: String, newPath: String) {
        _params.update { cur ->
            if (cur.activePlyPath == oldPath) {
                cur.copy(activePlyPath = newPath)
            } else {
                cur
            }
        }
    }

    fun toggle2DMode() {
        _params.update { cur ->
            val next2D = !cur.is2DMode
            cur.copy(
                is2DMode = next2D,
                revealToken = if (!next2D && !cur.activePlyPath.isNullOrBlank()) cur.revealToken + 1L else cur.revealToken
            )
        }
    }

    fun toggleDarkImmersion() {
        _params.update { cur ->
            val nextLevel = if (cur.darkImmersion) 0f else 0.50f
            cur.copy(darkImmersionLevel = nextLevel)
        }
    }

    fun setDarkImmersion(enabled: Boolean) {
        _params.update { it.copy(darkImmersionLevel = if (enabled) 0.50f else 0f) }
    }

    fun setDarkImmersionLevel(level: Float) {
        val clamped = if (level.isFinite()) level.coerceIn(0f, 1.0f) else 0f
        _params.update { it.copy(darkImmersionLevel = clamped) }
    }

    fun setEditingNote(editing: Boolean) {
        _params.update { it.copy(isEditingNote = editing) }
    }

    fun toggleNoteCard() {
        _params.update { it.copy(showNoteCard = !it.showNoteCard) }
    }

    fun setShowNoteCard(show: Boolean) {
        _params.update { it.copy(showNoteCard = show) }
    }

    fun toggleSlideshowPlaying() {
        _params.update { it.copy(isSlideshowPlaying = !it.isSlideshowPlaying) }
    }

    fun setSlideshowPlaying(playing: Boolean) {
        _params.update { it.copy(isSlideshowPlaying = playing) }
    }

    fun closeViewer() {
        clearStageOpenInFlight()
        _params.update { cur ->
            cur.copy(
                isGalleryOpen = true,
                isWaitingForDockPose = false,
                isGalleryMinimized = false,
                activePhotoPath = null,
                activePlyPath = null,
                poseResetToken = cur.poseResetToken + 1L,
                is2DMode = false,
                isPhotoPreviewPlanarOpen = false,
                darkImmersionLevel = 0f,
                showNoteCard = false,
                isEditingNote = false,
                isControlCapsuleVisible = false,
                isLoadingScene = false,
                activeAlbumId = null,
                isSlideshowPlaying = false,
                scale = 1.0f,
                offsetX = 0f,
                heightY = 1.55f,
                distanceZ = -2.0f,
                pitchDeg = 0f,
                yawDeg = 0f,
                spawnRotation = Quat.identity()
            )
        }
    }

    fun closePlyByPath(plyPath: String?) {
        if (plyPath.isNullOrBlank()) return
        _params.update { cur ->
            if (cur.activePlyPath == plyPath) {
                cur.copy(activePlyPath = null, isLoadingScene = false)
            } else {
                cur
            }
        }
    }

    fun clearActivePly() {
        _params.update { it.copy(activePlyPath = null, isLoadingScene = false) }
    }

    fun clearActivePlyIfPhoto(photo: File) {
        _params.update { cur ->
            if (cur.activePhotoPath == photo.absolutePath) {
                cur.copy(activePlyPath = null, is2DMode = true, isLoadingScene = false)
            } else {
                cur
            }
        }
    }

    fun setSceneLoading(loading: Boolean) {
        _params.update { it.copy(isLoadingScene = loading) }
    }

    private val toastHandler = Handler(Looper.getMainLooper())
    private var toastClearRunnable: Runnable? = null

    fun showToast(message: String?, durationMs: Long = 3200L) {
        toastClearRunnable?.let { toastHandler.removeCallbacks(it) }
        toastClearRunnable = null
        val normalized = message?.takeIf { it.isNotBlank() }
        _params.update { it.copy(toastMessage = normalized) }
        if (normalized != null && durationMs > 0L) {
            val clearTask = Runnable {
                _params.update { cur ->
                    if (cur.toastMessage == normalized) cur.copy(toastMessage = null) else cur
                }
            }
            toastClearRunnable = clearTask
            toastHandler.postDelayed(clearTask, durationMs)
        }
    }

    fun enterSpatialCaptureMode() {
        _params.update {
            it.copy(
                isSpatialCaptureMode = true,
                activePhotoPath = null,
                activePlyPath = null,
                isPhotoPreviewPlanarOpen = false,
                isSecondaryPreviewPlanarOpen = false
            )
        }
    }

    fun exitSpatialCaptureMode() {
        _params.update {
            it.copy(
                isSpatialCaptureMode = false,
                isGalleryOpen = true,
                isGalleryMinimized = false
            )
        }
    }

    fun setScaleClamped(newScale: Float) {
        if (!newScale.isFinite()) return
        _params.update { it.copy(scale = newScale.coerceIn(0.30f, 8.0f)) }
    }

    fun scaleBy(factor: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        _params.update { cur ->
            cur.copy(scale = (cur.scale * factor).coerceIn(0.30f, 8.0f))
        }
    }

    fun translateBy(dx: Float, dy: Float, dz: Float) {
        if (!dx.isFinite() || !dy.isFinite() || !dz.isFinite()) return
        val damping = 0.72f
        _params.update { cur ->
            cur.copy(
                offsetX = (cur.offsetX + dx * damping).coerceIn(-8.0f, 8.0f),
                heightY = (cur.heightY + dy * damping).coerceIn(-2.0f, 4.0f),
                distanceZ = (cur.distanceZ + dz * damping).coerceIn(-8.0f, 8.0f)
            )
        }
    }

    fun setHeightY(heightY: Float) {
        if (!heightY.isFinite()) return
        _params.update { it.copy(heightY = heightY.coerceIn(0.45f, 2.55f)) }
    }

    fun setDistanceZ(distanceZ: Float) {
        if (!distanceZ.isFinite()) return
        _params.update { it.copy(distanceZ = distanceZ.coerceIn(-5.0f, -0.8f)) }
    }

    fun adjustPitchBy(deltaDeg: Float) {
        if (!deltaDeg.isFinite()) return
        _params.update { cur ->
            cur.copy(pitchDeg = (cur.pitchDeg + deltaDeg).coerceIn(-45f, 45f))
        }
    }

    fun adjustYawBy(deltaDeg: Float) {
        if (!deltaDeg.isFinite()) return
        _params.update { cur ->
            cur.copy(yawDeg = (cur.yawDeg + deltaDeg).coerceIn(-45f, 45f))
        }
    }

    fun resetPose() {
        val activeName = _params.value.activePhotoName
        clearSavedPhotoViewAdjust(activeName)
        _params.update { cur ->
            cur.copy(
                poseResetToken = cur.poseResetToken + 1L,
                scale = 1.90f,
                heightY = cur.baseSpawnHeightY,
                pitchDeg = 0f,
                yawDeg = 0f
            )
        }
    }

    suspend fun loadThumbnail(photo: File, maxDim: Int = 420): PhotoPreviewResult {
        val key = "${photo.absolutePath}:${photo.lastModified()}:$maxDim"
        thumbCache.get(key)?.let { cached ->
            if (cached.bitmap == null || !cached.bitmap.isRecycled) {
                return cached
            }
        }
        val decoded = decodeOrientedBitmap(photo, maxDim)
        if (decoded.bitmap != null) {
            thumbCache.put(key, decoded)
        }
        return decoded
    }

    suspend fun loadPreviewBitmap(photo: File, maxDim: Int = 1080): PhotoPreviewResult =
        decodeOrientedBitmap(photo, maxDim)

    private suspend fun decodeOrientedBitmap(photo: File, maxDim: Int): PhotoPreviewResult =
        withContext(Dispatchers.IO) {
            if (!photo.exists()) return@withContext PhotoPreviewResult(null, 0, 0)
            try {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(photo.absolutePath, boundsOpts)
                val rawW = boundsOpts.outWidth
                val rawH = boundsOpts.outHeight
                if (rawW <= 0 || rawH <= 0) {
                    return@withContext PhotoPreviewResult(null, 0, 0)
                }

                var sampleSize = 1
                val maxSide = max(rawW, rawH)
                while (maxSide / sampleSize > maxDim * 2) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = BitmapFactory.decodeFile(photo.absolutePath, decodeOpts)
                    ?: return@withContext PhotoPreviewResult(null, rawW, rawH)

                val orientation = runCatching {
                    ExifInterface(photo.absolutePath)
                        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

                val matrix = Matrix()
                var rotatedW = rawW
                var rotatedH = rawH
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> {
                        matrix.postRotate(90f)
                        rotatedW = rawH
                        rotatedH = rawW
                    }
                    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> {
                        matrix.postRotate(270f)
                        rotatedW = rawH
                        rotatedH = rawW
                    }
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                }

                val finalBitmap = if (!matrix.isIdentity) {
                    val rotated = Bitmap.createBitmap(
                        decoded, 0, 0, decoded.width, decoded.height, matrix, true
                    )
                    if (rotated !== decoded) decoded.recycle()
                    rotated
                } else {
                    decoded
                }
                PhotoPreviewResult(finalBitmap, rotatedW, rotatedH)
            } catch (_: Throwable) {
                PhotoPreviewResult(null, 0, 0)
            }
        }
}
