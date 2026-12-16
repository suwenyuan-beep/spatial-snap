package com.yuha.picosharpqnn.scene

import android.os.Bundle
import android.util.Log
import com.yuha.picosharpqnn.qnn.QnnSharpPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ForegroundFilterMode(
    val label: String,
    val keepRatio: Float,
    val fileSuffix: String
) {
    FOREGROUND("前景", 0.60f, "_fg60"),
    FULL("全景", 1.0f, "");

    fun next(): ForegroundFilterMode = if (this == FULL) FOREGROUND else FULL

    companion object {
        fun fromPersisted(raw: String?): ForegroundFilterMode = FULL
    }
}

enum class DropDirection {
    RIGHT, LEFT, TOP, BOTTOM
}

data class DropPlacementHint(
    val direction: DropDirection = DropDirection.RIGHT,
    val offsetDp: Int = 24,
    val anchorVolumeTag: String? = null
)

enum class SlotRenderMode(val label: String) {
    MODE_3D("3D"),
    MODE_2D("2D")
}

enum class DragPayloadKind {
    GALLERY_PHOTO,
    GALLERY_ALBUM,
    VOLUME_SLOT
}

data class VolumePhotoSlot(
    val slotId: String,
    val photoPath: String,
    val photoName: String,
    val renderMode: SlotRenderMode = SlotRenderMode.MODE_3D,
    val foregroundFilter: ForegroundFilterMode = ForegroundFilterMode.FULL,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val localScale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val offsetZ: Float = 0f,
    val plyPath: String? = null,
    val vmeshPath: String? = null,
    val alphaPath: String? = null,
    val isGenerating: Boolean = false,
    val generateProgress: Float = 0f,
    val statusText: String = ""
)

data class PhotoVolumeState(
    val volumeId: String,
    val containerTag: String,
    val slots: List<VolumePhotoSlot>,
    val showWireframe: Boolean = false,
    val selectedSlotId: String? = null,
    val placementDirection: DropDirection = DropDirection.RIGHT,
    val isSuspended: Boolean = false
)

data class AlbumVolumeState(
    val volumeId: String,
    val containerTag: String,
    val albumId: String,
    val albumName: String,
    val photoPaths: List<String>,
    val currentIndex: Int = 0,
    val isAutoPlay: Boolean = true,
    val slideIntervalSec: Int = 5,
    val isShuffle: Boolean = false,
    val foregroundFilter: ForegroundFilterMode = ForegroundFilterMode.FULL,
    val showWireframe: Boolean = false,
    val renderMode: SlotRenderMode = SlotRenderMode.MODE_3D,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val localScale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val offsetZ: Float = 0f,
    val plyPath: String? = null,
    val vmeshPath: String? = null,
    val alphaPath: String? = null,
    val isGenerating: Boolean = false,
    val generateProgress: Float = 0f,
    val statusText: String = "",
    val placementDirection: DropDirection = DropDirection.RIGHT,
    val isSuspended: Boolean = false
) {
    val currentPhotoPath: String?
        get() = photoPaths.getOrNull(currentIndex)
}

class ActiveDragPayload(
    val dragId: Long,
    val kind: DragPayloadKind,
    val photoPath: String? = null,
    val albumId: String? = null,
    val albumName: String? = null,
    val albumPhotoPaths: List<String> = emptyList(),
    val sourceVolumeId: String? = null,
    val sourceSlotId: String? = null
) {
    @Volatile
    var dropConsumed: Boolean = false

    @Volatile
    var returnedToSource: Boolean = false
}

data class VolumeOpenCommand(
    val commandId: Long,
    val containerId: String,
    val tag: String,
    val volumeId: String
) {
    fun toBundle(): Bundle = Bundle().apply {
        putString("volumeId", volumeId)
    }
}

data class VolumetricManagerSnapshot(
    val photoVolumes: List<PhotoVolumeState> = emptyList(),
    val albumVolumes: List<AlbumVolumeState> = emptyList(),
    val activeDrag: ActiveDragPayload? = null,
    val reopenGalleryOnImmersiveExit: Boolean = true,
    val isSuspendedForImmersive: Boolean = false
) {
    val usedPhotoSlots: Int
        get() = photoVolumes.sumOf { it.slots.size } + albumVolumes.size

    val remainingSlots: Int
        get() = (SpatialVolumeManager.MAX_TOTAL_VOLUME_PHOTOS - usedPhotoSlots).coerceAtLeast(0)

    val hasAnyVolumes: Boolean
        get() = photoVolumes.isNotEmpty() || albumVolumes.isNotEmpty()
}

class SpatialVolumeManager(
    private val pipeline: QnnSharpPipeline,
    private val scope: CoroutineScope,
    private val storageFile: File? = null,
    private val onGenerationProgress: (photoPath: String, progress: Float) -> Unit = { _, _ -> },
    private val onPlyGenerated: (photo: File, plyFile: File) -> Unit = { _, _ -> },
    private val onGenerationFailed: (photoPath: String, message: String) -> Unit = { _, _ -> },
    private val onToast: (String) -> Unit
) {
    companion object {
        const val MAX_TOTAL_VOLUME_PHOTOS = 10
        const val VOLUMETRIC_TRIANGLE_BUDGET = 95_000
        const val CONTAINER_PHOTO_VOLUME = "PhotoVolume"
        const val CONTAINER_ALBUM_VOLUME = "AlbumVolume"
        val ALBUM_INTERVAL_OPTIONS_SEC = listOf(3, 5, 8, 12, 20)

        const val MIN_YAW_DEG = -35f
        const val MAX_YAW_DEG = 35f
        const val MIN_PITCH_DEG = -25f
        const val MAX_PITCH_DEG = 25f
        const val MIN_SLOT_SCALE = 0.15f
        const val MAX_SLOT_SCALE = 20.0f
        const val MAX_SLOT_OFFSET_M = 1.50f

        fun gridForSlotCount(count: Int): Pair<Int, Int> {
            val n = count.coerceIn(1, MAX_TOTAL_VOLUME_PHOTOS)
            return if (n <= 5) {
                n to 1
            } else {
                ((n + 1) / 2) to 2
            }
        }
    }

    private val _state = MutableStateFlow(VolumetricManagerSnapshot())
    val state: StateFlow<VolumetricManagerSnapshot> = _state.asStateFlow()

    private val _openSignal = MutableStateFlow(0L)
    val openSignal: StateFlow<Long> = _openSignal.asStateFlow()

    private val commandLock = Any()
    private val pendingOpenCommands = mutableListOf<VolumeOpenCommand>()

    private val queueLock = Any()
    private val fifoGenQueue = ArrayDeque<String>()
    private var fifoWorkerJob: Job? = null

    private val persistLock = Any()
    private var persistSaveJob: Job? = null
    private val hasRestoredPersisted = AtomicBoolean(false)

    private val idSeq = AtomicLong(0L)

    @Volatile
    private var currentDropDirection: DropDirection = DropDirection.RIGHT

    @Volatile
    private var currentDropOffsetDp: Int = 24

    private val placementHintsByTag = ConcurrentHashMap<String, DropPlacementHint>()
    private val lastTagByDirection = ConcurrentHashMap<DropDirection, String>()

    @Volatile
    private var currentOpeningTag: String? = null

    private fun nextId(prefix: String): String = "${prefix}_${idSeq.incrementAndGet()}"

    fun updateDragDropHint(direction: DropDirection, offsetDp: Int) {
        currentDropDirection = direction
        currentDropOffsetDp = offsetDp.coerceIn(16, 220)
    }

    fun prepareOpenTagForPlacement(tag: String) {
        currentOpeningTag = tag
    }

    fun currentOpeningPlacementHint(): DropPlacementHint? {
        val tag = currentOpeningTag
        return if (!tag.isNullOrBlank()) placementHintsByTag[tag] else null
    }

    private fun registerPlacementForNewTag(
        tag: String,
        preferredDirection: DropDirection = currentDropDirection,
        preferredOffsetDp: Int = currentDropOffsetDp
    ): DropDirection {
        val prevTagOnSide = lastTagByDirection[preferredDirection]?.takeIf { prev ->
            val snap = _state.value
            snap.photoVolumes.any { it.containerTag == prev } ||
                snap.albumVolumes.any { it.containerTag == prev }
        }
        placementHintsByTag[tag] = DropPlacementHint(
            direction = preferredDirection,
            offsetDp = if (prevTagOnSide != null) 20 else preferredOffsetDp,
            anchorVolumeTag = prevTagOnSide
        )
        lastTagByDirection[preferredDirection] = tag
        return preferredDirection
    }

    private fun unregisterPlacementForTag(tag: String?) {
        if (tag.isNullOrBlank()) return
        placementHintsByTag.remove(tag)
        for ((dir, mapped) in lastTagByDirection) {
            if (mapped == tag) lastTagByDirection.remove(dir, mapped)
        }
    }

    fun beginDrag(
        kind: DragPayloadKind,
        photoPath: String? = null,
        albumId: String? = null,
        albumName: String? = null,
        albumPhotoPaths: List<String> = emptyList(),
        sourceVolumeId: String? = null,
        sourceSlotId: String? = null
    ): ActiveDragPayload {
        val payload = ActiveDragPayload(
            dragId = idSeq.incrementAndGet(),
            kind = kind,
            photoPath = photoPath,
            albumId = albumId,
            albumName = albumName,
            albumPhotoPaths = albumPhotoPaths,
            sourceVolumeId = sourceVolumeId,
            sourceSlotId = sourceSlotId
        )
        currentDropDirection = DropDirection.RIGHT
        currentDropOffsetDp = 24
        _state.update { it.copy(activeDrag = payload) }
        return payload
    }

    fun endDrag(dragId: Long) {
        _state.update { cur ->
            if (cur.activeDrag?.dragId == dragId) cur.copy(activeDrag = null) else cur
        }
    }

    fun getPhotoVolume(volumeId: String): PhotoVolumeState? =
        _state.value.photoVolumes.firstOrNull { it.volumeId == volumeId }

    fun getAlbumVolume(volumeId: String): AlbumVolumeState? =
        _state.value.albumVolumes.firstOrNull { it.volumeId == volumeId }

    fun drainPendingOpenCommands(): List<VolumeOpenCommand> = synchronized(commandLock) {
        if (pendingOpenCommands.isEmpty()) {
            emptyList()
        } else {
            val copy = pendingOpenCommands.toList()
            pendingOpenCommands.clear()
            copy
        }
    }

    private fun enqueueOpenCommand(containerId: String, tag: String, volumeId: String) {
        synchronized(commandLock) {
            pendingOpenCommands.removeAll { it.volumeId == volumeId }
            pendingOpenCommands.add(
                VolumeOpenCommand(
                    commandId = idSeq.incrementAndGet(),
                    containerId = containerId,
                    tag = tag,
                    volumeId = volumeId
                )
            )
        }
        _openSignal.value = idSeq.incrementAndGet()
    }

    fun createPhotoVolume(photoFile: File): String? {
        if (!photoFile.exists()) {
            onToast("照片文件不存在")
            return null
        }
        val cur = _state.value
        if (cur.usedPhotoSlots >= MAX_TOTAL_VOLUME_PHOTOS) {
            onToast("已达 $MAX_TOTAL_VOLUME_PHOTOS 张空间照片上限，请先关闭部分体积组件")
            return null
        }
        val volumeId = nextId("pvol")
        val tag = nextId("photo_volume")
        val dir = registerPlacementForNewTag(tag)
        val initialSlot = createSlotForPhoto(photoFile)
        val volume = PhotoVolumeState(
            volumeId = volumeId,
            containerTag = tag,
            slots = listOf(initialSlot),
            selectedSlotId = initialSlot.slotId,
            placementDirection = dir
        )
        _state.update { s ->
            s.copy(photoVolumes = s.photoVolumes + volume)
        }
        savePersistedWorkspace()
        enqueueOpenCommand(CONTAINER_PHOTO_VOLUME, tag, volumeId)
        prepareMeshOrQueueGeneration(photoFile, ForegroundFilterMode.FULL)
        return volumeId
    }

    fun mergePhotoIntoVolume(
        targetVolumeId: String,
        photoFile: File,
        sourceVolumeId: String? = null,
        sourceSlotId: String? = null
    ): Boolean {
        if (!photoFile.exists()) return false
        if (sourceVolumeId == targetVolumeId) return false

        val isCrossVolumeTransfer = !sourceVolumeId.isNullOrBlank() && !sourceSlotId.isNullOrBlank()
        val cur = _state.value
        if (!isCrossVolumeTransfer && cur.usedPhotoSlots >= MAX_TOTAL_VOLUME_PHOTOS) {
            onToast("已达 $MAX_TOTAL_VOLUME_PHOTOS 张空间照片上限，无法继续合并")
            return false
        }
        val target = cur.photoVolumes.firstOrNull { it.volumeId == targetVolumeId } ?: return false
        if (target.slots.size >= MAX_TOTAL_VOLUME_PHOTOS) {
            onToast("单个体积组件最多容纳 $MAX_TOTAL_VOLUME_PHOTOS 张照片")
            return false
        }

        var movedSlot: VolumePhotoSlot? = null
        if (isCrossVolumeTransfer) {
            movedSlot = cur.photoVolumes
                .firstOrNull { it.volumeId == sourceVolumeId }
                ?.slots
                ?.firstOrNull { it.slotId == sourceSlotId }
        }

        val newSlot = movedSlot?.copy(slotId = nextId("slot")) ?: createSlotForPhoto(photoFile)

        _state.update { s ->
            val updated = s.photoVolumes.mapNotNull { vol ->
                when (vol.volumeId) {
                    targetVolumeId -> vol.copy(
                        slots = vol.slots + newSlot,
                        selectedSlotId = newSlot.slotId
                    )
                    sourceVolumeId -> {
                        val remaining = vol.slots.filterNot { it.slotId == sourceSlotId }
                        if (remaining.isEmpty()) {
                            null
                        } else {
                            vol.copy(
                                slots = remaining,
                                selectedSlotId = if (vol.selectedSlotId == sourceSlotId) {
                                    remaining.firstOrNull()?.slotId
                                } else {
                                    vol.selectedSlotId
                                }
                            )
                        }
                    }
                    else -> vol
                }
            }
            s.copy(photoVolumes = updated)
        }

        onToast("已合并至相框（${target.slots.size + 1} 张）")
        savePersistedWorkspace()
        prepareMeshOrQueueGeneration(photoFile, newSlot.foregroundFilter)
        return true
    }

    fun splitSlotToNewVolume(sourceVolumeId: String, slotId: String): String? {
        val cur = _state.value
        val source = cur.photoVolumes.firstOrNull { it.volumeId == sourceVolumeId } ?: return null
        if (source.slots.size <= 1) {
            onToast("当前仅剩 1 张照片，可直接关闭组件移除")
            return null
        }
        val slot = source.slots.firstOrNull { it.slotId == slotId } ?: return null
        val newVolumeId = nextId("pvol")
        val newTag = nextId("photo_volume")
        val dir = registerPlacementForNewTag(newTag)
        val detachedSlot = slot.copy(slotId = nextId("slot"))
        val newVolume = PhotoVolumeState(
            volumeId = newVolumeId,
            containerTag = newTag,
            slots = listOf(detachedSlot),
            showWireframe = source.showWireframe,
            selectedSlotId = detachedSlot.slotId,
            placementDirection = dir
        )

        _state.update { s ->
            val updatedSource = s.photoVolumes.map { vol ->
                if (vol.volumeId != sourceVolumeId) {
                    vol
                } else {
                    val remaining = vol.slots.filterNot { it.slotId == slotId }
                    vol.copy(
                        slots = remaining,
                        selectedSlotId = if (vol.selectedSlotId == slotId) {
                            remaining.firstOrNull()?.slotId
                        } else {
                            vol.selectedSlotId
                        }
                    )
                }
            }
            s.copy(photoVolumes = updatedSource + newVolume)
        }

        savePersistedWorkspace()
        enqueueOpenCommand(CONTAINER_PHOTO_VOLUME, newTag, newVolumeId)
        prepareMeshOrQueueGeneration(File(detachedSlot.photoPath), detachedSlot.foregroundFilter)
        onToast("已拆出为独立体积组件")
        return newVolumeId
    }

    fun createAlbumVolume(albumId: String, albumName: String, photos: List<File>): String? {
        val validPaths = photos.filter { it.exists() }.map { it.absolutePath }.distinct()
        if (validPaths.isEmpty()) {
            onToast("该相册暂无可展示的照片")
            return null
        }
        val cur = _state.value
        if (cur.usedPhotoSlots >= MAX_TOTAL_VOLUME_PHOTOS) {
            onToast("已达 $MAX_TOTAL_VOLUME_PHOTOS 张空间照片上限，请先关闭部分体积组件")
            return null
        }
        val volumeId = nextId("avol")
        val tag = nextId("album_volume")
        val dir = registerPlacementForNewTag(tag)
        val firstFile = File(validPaths.first())
        val defaultFilter = ForegroundFilterMode.FULL
        val savedPly = pipeline.findSavedPlyForPhoto(firstFile)
        val vmesh = savedPly?.let { pipeline.volumetricMeshGlbFile(it, defaultFilter.fileSuffix) }
            ?.takeIf { it.exists() && it.length() > 1024L }
        val alpha = savedPly?.let { pipeline.volumetricMeshAlphaFile(it, defaultFilter.fileSuffix) }
            ?.takeIf { it.exists() }

        val albumVolume = AlbumVolumeState(
            volumeId = volumeId,
            containerTag = tag,
            albumId = albumId,
            albumName = albumName,
            photoPaths = validPaths,
            currentIndex = 0,
            isAutoPlay = true,
            foregroundFilter = defaultFilter,
            plyPath = savedPly?.absolutePath,
            vmeshPath = vmesh?.absolutePath,
            alphaPath = alpha?.absolutePath,
            isGenerating = savedPly == null,
            statusText = if (savedPly == null) "排队生成 3D..." else if (vmesh == null) "生成轻量网格..." else "",
            placementDirection = dir
        )
        _state.update { s -> s.copy(albumVolumes = s.albumVolumes + albumVolume) }
        savePersistedWorkspace()
        enqueueOpenCommand(CONTAINER_ALBUM_VOLUME, tag, volumeId)
        prepareMeshOrQueueGeneration(firstFile, defaultFilter)
        return volumeId
    }

    fun closePhotoVolume(volumeId: String) {
        val closedTag = _state.value.photoVolumes.firstOrNull { it.volumeId == volumeId }?.containerTag
        unregisterPlacementForTag(closedTag)
        _state.update { s ->
            s.copy(photoVolumes = s.photoVolumes.filterNot { it.volumeId == volumeId })
        }
        savePersistedWorkspace()
    }

    fun closeAlbumVolume(volumeId: String) {
        val closedTag = _state.value.albumVolumes.firstOrNull { it.volumeId == volumeId }?.containerTag
        unregisterPlacementForTag(closedTag)
        _state.update { s ->
            s.copy(albumVolumes = s.albumVolumes.filterNot { it.volumeId == volumeId })
        }
        savePersistedWorkspace()
    }

    fun onWindowDisposed(volumeId: String) {
        val cur = _state.value
        val pVol = cur.photoVolumes.firstOrNull { it.volumeId == volumeId }
        if (pVol != null && !pVol.isSuspended && !cur.isSuspendedForImmersive) {
            closePhotoVolume(volumeId)
            return
        }
        val aVol = cur.albumVolumes.firstOrNull { it.volumeId == volumeId }
        if (aVol != null && !aVol.isSuspended && !cur.isSuspendedForImmersive) {
            closeAlbumVolume(volumeId)
        }
    }

    fun selectPhotoSlot(volumeId: String, slotId: String) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId == volumeId) vol.copy(selectedSlotId = slotId) else vol
                }
            )
        }
    }

    fun movePhotoSlot(volumeId: String, sourceSlotId: String, targetSlotId: String): Boolean {
        if (sourceSlotId == targetSlotId) return false
        var moved = false
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId != volumeId) {
                        vol
                    } else {
                        val fromIdx = vol.slots.indexOfFirst { it.slotId == sourceSlotId }
                        val toIdx = vol.slots.indexOfFirst { it.slotId == targetSlotId }
                        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) {
                            vol
                        } else {
                            val reordered = vol.slots.toMutableList()
                            val item = reordered.removeAt(fromIdx)
                            reordered.add(toIdx, item)
                            moved = true
                            vol.copy(slots = reordered, selectedSlotId = sourceSlotId)
                        }
                    }
                }
            )
        }
        if (moved) {
            savePersistedWorkspace()
        }
        return moved
    }

    fun cycleSlotForegroundFilter(volumeId: String, slotId: String) {
        var targetPhotoPath: String? = null
        var nextMode: ForegroundFilterMode? = null
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.slotId != slotId) slot
                            else {
                                val next = slot.foregroundFilter.next()
                                targetPhotoPath = slot.photoPath
                                nextMode = next
                                val ply = slot.plyPath?.let { File(it) }?.takeIf { it.exists() }
                                val vmesh = ply?.let { pipeline.volumetricMeshGlbFile(it, next.fileSuffix) }
                                    ?.takeIf { it.exists() && it.length() > 1024L }
                                val alpha = ply?.let { pipeline.volumetricMeshAlphaFile(it, next.fileSuffix) }
                                    ?.takeIf { it.exists() }
                                slot.copy(
                                    foregroundFilter = next,
                                    vmeshPath = vmesh?.absolutePath ?: slot.vmeshPath,
                                    alphaPath = alpha?.absolutePath ?: slot.alphaPath,
                                    statusText = if (ply != null && vmesh == null) "切换${next.label}..." else ""
                                )
                            }
                        }
                    )
                }
            )
        }
        val path = targetPhotoPath ?: return
        val mode = nextMode ?: return
        savePersistedWorkspace()
        prepareMeshOrQueueGeneration(File(path), mode)
    }

    fun cycleAlbumForegroundFilter(volumeId: String) {
        var targetPhotoPath: String? = null
        var nextMode: ForegroundFilterMode? = null
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else {
                        val next = vol.foregroundFilter.next()
                        targetPhotoPath = vol.currentPhotoPath
                        nextMode = next
                        val ply = vol.plyPath?.let { File(it) }?.takeIf { it.exists() }
                        val vmesh = ply?.let { pipeline.volumetricMeshGlbFile(it, next.fileSuffix) }
                            ?.takeIf { it.exists() && it.length() > 1024L }
                        val alpha = ply?.let { pipeline.volumetricMeshAlphaFile(it, next.fileSuffix) }
                            ?.takeIf { it.exists() }
                        vol.copy(
                            foregroundFilter = next,
                            vmeshPath = vmesh?.absolutePath ?: vol.vmeshPath,
                            alphaPath = alpha?.absolutePath ?: vol.alphaPath,
                            statusText = if (ply != null && vmesh == null) "切换${next.label}..." else ""
                        )
                    }
                }
            )
        }
        val path = targetPhotoPath ?: return
        val mode = nextMode ?: return
        savePersistedWorkspace()
        prepareMeshOrQueueGeneration(File(path), mode)
    }

    /** Toggles display mode between 3D orthographic stereo photo and 2D flat photo. */
    fun cycleSlotDisplayMode(volumeId: String, slotId: String) {
        var targetPhotoPath: String? = null
        var prepare3D = false
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.slotId != slotId) slot
                            else if (slot.renderMode == SlotRenderMode.MODE_2D) {
                                val fullMode = ForegroundFilterMode.FULL
                                targetPhotoPath = slot.photoPath
                                prepare3D = true
                                val ply = slot.plyPath?.let { File(it) }?.takeIf { it.exists() }
                                val vmesh = ply?.let { pipeline.volumetricMeshGlbFile(it, fullMode.fileSuffix) }
                                    ?.takeIf { it.exists() && it.length() > 1024L }
                                val alpha = ply?.let { pipeline.volumetricMeshAlphaFile(it, fullMode.fileSuffix) }
                                    ?.takeIf { it.exists() }
                                slot.copy(
                                    renderMode = SlotRenderMode.MODE_3D,
                                    foregroundFilter = fullMode,
                                    vmeshPath = vmesh?.absolutePath ?: slot.vmeshPath,
                                    alphaPath = alpha?.absolutePath ?: slot.alphaPath,
                                    statusText = if (ply != null && vmesh == null) "生成 3D..." else ""
                                )
                            } else {
                                slot.copy(
                                    renderMode = SlotRenderMode.MODE_2D,
                                    statusText = ""
                                )
                            }
                        }
                    )
                }
            )
        }
        savePersistedWorkspace()
        val path = targetPhotoPath
        if (path != null && prepare3D) {
            prepareMeshOrQueueGeneration(File(path), ForegroundFilterMode.FULL)
        }
    }

    /** Toggles album display mode between 3D orthographic stereo photo and 2D flat photo. */
    fun cycleAlbumDisplayMode(volumeId: String) {
        var targetPhotoPath: String? = null
        var prepare3D = false
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else if (vol.renderMode == SlotRenderMode.MODE_2D) {
                        val fullMode = ForegroundFilterMode.FULL
                        targetPhotoPath = vol.currentPhotoPath
                        prepare3D = true
                        val ply = vol.plyPath?.let { File(it) }?.takeIf { it.exists() }
                        val vmesh = ply?.let { pipeline.volumetricMeshGlbFile(it, fullMode.fileSuffix) }
                            ?.takeIf { it.exists() && it.length() > 1024L }
                        val alpha = ply?.let { pipeline.volumetricMeshAlphaFile(it, fullMode.fileSuffix) }
                            ?.takeIf { it.exists() }
                        vol.copy(
                            renderMode = SlotRenderMode.MODE_3D,
                            foregroundFilter = fullMode,
                            vmeshPath = vmesh?.absolutePath ?: vol.vmeshPath,
                            alphaPath = alpha?.absolutePath ?: vol.alphaPath,
                            statusText = if (ply != null && vmesh == null) "生成 3D..." else ""
                        )
                    } else {
                        vol.copy(
                            renderMode = SlotRenderMode.MODE_2D,
                            statusText = ""
                        )
                    }
                }
            )
        }
        savePersistedWorkspace()
        val path = targetPhotoPath
        if (path != null && prepare3D) {
            prepareMeshOrQueueGeneration(File(path), ForegroundFilterMode.FULL)
        }
    }

    fun togglePhotoVolumeWireframe(volumeId: String) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId == volumeId) vol.copy(showWireframe = !vol.showWireframe) else vol
                }
            )
        }
        savePersistedWorkspace()
    }

    fun toggleAlbumVolumeWireframe(volumeId: String) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId == volumeId) vol.copy(showWireframe = !vol.showWireframe) else vol
                }
            )
        }
        savePersistedWorkspace()
    }

    fun toggleSlotRenderMode(volumeId: String, slotId: String) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.slotId != slotId) slot
                            else slot.copy(
                                renderMode = if (slot.renderMode == SlotRenderMode.MODE_3D) {
                                    SlotRenderMode.MODE_2D
                                } else {
                                    SlotRenderMode.MODE_3D
                                }
                            )
                        }
                    )
                }
            )
        }
        savePersistedWorkspace()
    }

    fun toggleAlbumRenderMode(volumeId: String) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        renderMode = if (vol.renderMode == SlotRenderMode.MODE_3D) {
                            SlotRenderMode.MODE_2D
                        } else {
                            SlotRenderMode.MODE_3D
                        }
                    )
                }
            )
        }
        savePersistedWorkspace()
    }

    fun updateSlotTransform(
        volumeId: String,
        slotId: String,
        deltaYawDeg: Float = 0f,
        deltaPitchDeg: Float = 0f,
        scaleFactor: Float = 1f,
        deltaOffsetX: Float = 0f,
        deltaOffsetY: Float = 0f,
        deltaOffsetZ: Float = 0f
    ) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.slotId != slotId) slot
                            else slot.copy(
                                yawDeg = (slot.yawDeg + deltaYawDeg).coerceIn(MIN_YAW_DEG, MAX_YAW_DEG),
                                pitchDeg = (slot.pitchDeg + deltaPitchDeg).coerceIn(MIN_PITCH_DEG, MAX_PITCH_DEG),
                                localScale = (slot.localScale * scaleFactor).coerceIn(MIN_SLOT_SCALE, MAX_SLOT_SCALE),
                                offsetX = (slot.offsetX + deltaOffsetX).coerceIn(-MAX_SLOT_OFFSET_M, MAX_SLOT_OFFSET_M),
                                offsetY = (slot.offsetY + deltaOffsetY).coerceIn(-MAX_SLOT_OFFSET_M, MAX_SLOT_OFFSET_M),
                                offsetZ = (slot.offsetZ + deltaOffsetZ).coerceIn(-MAX_SLOT_OFFSET_M, MAX_SLOT_OFFSET_M)
                            )
                        }
                    )
                }
            )
        }
        savePersistedWorkspace(debounced = true)
    }

    fun resetSlotTransform(volumeId: String, slotId: String) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.slotId != slotId) slot
                            else slot.copy(
                                yawDeg = 0f,
                                pitchDeg = 0f,
                                localScale = 1f,
                                offsetX = 0f,
                                offsetY = 0f,
                                offsetZ = 0f
                            )
                        }
                    )
                }
            )
        }
        savePersistedWorkspace()
    }

    fun updateAlbumTransform(
        volumeId: String,
        deltaYawDeg: Float = 0f,
        deltaPitchDeg: Float = 0f,
        scaleFactor: Float = 1f,
        deltaOffsetX: Float = 0f,
        deltaOffsetY: Float = 0f,
        deltaOffsetZ: Float = 0f
    ) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        yawDeg = (vol.yawDeg + deltaYawDeg).coerceIn(MIN_YAW_DEG, MAX_YAW_DEG),
                        pitchDeg = (vol.pitchDeg + deltaPitchDeg).coerceIn(MIN_PITCH_DEG, MAX_PITCH_DEG),
                        localScale = (vol.localScale * scaleFactor).coerceIn(MIN_SLOT_SCALE, MAX_SLOT_SCALE),
                        offsetX = (vol.offsetX + deltaOffsetX).coerceIn(-MAX_SLOT_OFFSET_M, MAX_SLOT_OFFSET_M),
                        offsetY = (vol.offsetY + deltaOffsetY).coerceIn(-MAX_SLOT_OFFSET_M, MAX_SLOT_OFFSET_M),
                        offsetZ = (vol.offsetZ + deltaOffsetZ).coerceIn(-MAX_SLOT_OFFSET_M, MAX_SLOT_OFFSET_M)
                    )
                }
            )
        }
        savePersistedWorkspace(debounced = true)
    }

    fun resetAlbumTransform(volumeId: String) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId) vol
                    else vol.copy(
                        yawDeg = 0f,
                        pitchDeg = 0f,
                        localScale = 1f,
                        offsetX = 0f,
                        offsetY = 0f,
                        offsetZ = 0f
                    )
                }
            )
        }
        savePersistedWorkspace()
    }

    fun toggleAlbumAutoPlay(volumeId: String) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId == volumeId) vol.copy(isAutoPlay = !vol.isAutoPlay) else vol
                }
            )
        }
        savePersistedWorkspace()
    }

    fun cycleAlbumSlideInterval(volumeId: String) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId) {
                        vol
                    } else {
                        val curIdx = ALBUM_INTERVAL_OPTIONS_SEC.indexOf(vol.slideIntervalSec)
                        val nextSec = ALBUM_INTERVAL_OPTIONS_SEC[(curIdx + 1) % ALBUM_INTERVAL_OPTIONS_SEC.size]
                        vol.copy(slideIntervalSec = nextSec)
                    }
                }
            )
        }
        savePersistedWorkspace()
    }

    fun toggleAlbumShuffle(volumeId: String) {
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId == volumeId) vol.copy(isShuffle = !vol.isShuffle) else vol
                }
            )
        }
        savePersistedWorkspace()
    }

    fun stepAlbumSlide(volumeId: String, step: Int) {
        var nextFileToPrepare: File? = null
        _state.update { s ->
            s.copy(
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.volumeId != volumeId || vol.photoPaths.isEmpty()) {
                        vol
                    } else {
                        val size = vol.photoPaths.size
                        val nextIdx = if (vol.isShuffle && size > 1 && step > 0) {
                            val offset = kotlin.random.Random.nextInt(1, size)
                            (vol.currentIndex + offset) % size
                        } else {
                            ((vol.currentIndex + step) % size + size) % size
                        }
                        val nextPath = vol.photoPaths[nextIdx]
                        val nextFile = File(nextPath)
                        nextFileToPrepare = nextFile
                        val filter = vol.foregroundFilter
                        val savedPly = pipeline.findSavedPlyForPhoto(nextFile)
                        val vmesh = savedPly?.let { pipeline.volumetricMeshGlbFile(it, filter.fileSuffix) }?.takeIf { it.exists() }
                        val alpha = savedPly?.let { pipeline.volumetricMeshAlphaFile(it, filter.fileSuffix) }?.takeIf { it.exists() }
                        vol.copy(
                            currentIndex = nextIdx,
                            plyPath = savedPly?.absolutePath,
                            vmeshPath = vmesh?.absolutePath,
                            alphaPath = alpha?.absolutePath,
                            isGenerating = savedPly == null,
                            generateProgress = if (savedPly == null) 0f else 1f,
                            statusText = if (savedPly == null) "排队生成 3D..." else if (vmesh == null) "生成轻量网格..." else ""
                        )
                    }
                }
            )
        }
        val fileToPrep = nextFileToPrepare ?: return
        val filter = getAlbumVolume(volumeId)?.foregroundFilter ?: ForegroundFilterMode.FULL
        savePersistedWorkspace(debounced = true)
        prepareMeshOrQueueGeneration(fileToPrep, filter)
    }

    fun suspendAllVolumesForImmersive(reopenGalleryOnExit: Boolean) {
        _state.update { s ->
            s.copy(
                reopenGalleryOnImmersiveExit = reopenGalleryOnExit,
                isSuspendedForImmersive = s.hasAnyVolumes,
                photoVolumes = s.photoVolumes.map { it.copy(isSuspended = true) },
                albumVolumes = s.albumVolumes.map { it.copy(isSuspended = true) }
            )
        }
    }

    fun setReopenGalleryOnImmersiveExit(reopen: Boolean) {
        _state.update { it.copy(reopenGalleryOnImmersiveExit = reopen) }
    }

    fun restoreSuspendedVolumes(): List<Pair<String, String>> {
        val restoredContainers = mutableListOf<Pair<String, String>>()
        _state.update { s ->
            val restoredPhotos = s.photoVolumes.map { vol ->
                if (vol.isSuspended) {
                    restoredContainers.add(CONTAINER_PHOTO_VOLUME to vol.containerTag)
                    vol.copy(isSuspended = false)
                } else {
                    vol
                }
            }
            val restoredAlbums = s.albumVolumes.map { vol ->
                if (vol.isSuspended) {
                    restoredContainers.add(CONTAINER_ALBUM_VOLUME to vol.containerTag)
                    vol.copy(isSuspended = false)
                } else {
                    vol
                }
            }
            s.copy(
                isSuspendedForImmersive = false,
                photoVolumes = restoredPhotos,
                albumVolumes = restoredAlbums
            )
        }
        return restoredContainers
    }

    fun restorePersistedVolumesIfNeeded() {
        if (!hasRestoredPersisted.compareAndSet(false, true)) return
        val file = storageFile ?: return
        if (!file.exists() || file.length() <= 2L) return
        if (_state.value.hasAnyVolumes) return

        runCatching {
            val raw = synchronized(persistLock) { file.readText() }
            val root = JSONObject(raw)
            var budget = MAX_TOTAL_VOLUME_PHOTOS
            val restoredPhotos = mutableListOf<PhotoVolumeState>()
            val restoredAlbums = mutableListOf<AlbumVolumeState>()
            val prepJobs = mutableListOf<Pair<File, ForegroundFilterMode>>()

            val pArr = root.optJSONArray("photoVolumes") ?: JSONArray()
            for (i in 0 until pArr.length()) {
                if (budget <= 0) break
                val vo = pArr.optJSONObject(i) ?: continue
                val slotsArr = vo.optJSONArray("slots") ?: continue
                val slotList = mutableListOf<VolumePhotoSlot>()
                for (j in 0 until slotsArr.length()) {
                    if (budget <= 0) break
                    val so = slotsArr.optJSONObject(j) ?: continue
                    val pPath = so.optString("photoPath")
                    if (pPath.isBlank()) continue
                    val pFile = File(pPath)
                    if (!pFile.exists()) continue

                    val filter = ForegroundFilterMode.fromPersisted(so.optString("foregroundFilter", "FULL"))
                    val renderMode = runCatching {
                        SlotRenderMode.valueOf(so.optString("renderMode", "MODE_3D"))
                    }.getOrDefault(SlotRenderMode.MODE_3D)
                    val savedPly = pipeline.findSavedPlyForPhoto(pFile)
                    val vmesh = savedPly?.let { pipeline.volumetricMeshGlbFile(it, filter.fileSuffix) }
                        ?.takeIf { it.exists() && it.length() > 1024L }
                    val alpha = savedPly?.let { pipeline.volumetricMeshAlphaFile(it, filter.fileSuffix) }
                        ?.takeIf { it.exists() }

                    slotList.add(
                        VolumePhotoSlot(
                            slotId = nextId("slot"),
                            photoPath = pFile.absolutePath,
                            photoName = pFile.name,
                            renderMode = renderMode,
                            foregroundFilter = filter,
                            yawDeg = 0f,
                            pitchDeg = 0f,
                            localScale = 1f,
                            offsetX = 0f,
                            offsetY = 0f,
                            offsetZ = 0f,
                            plyPath = savedPly?.absolutePath,
                            vmeshPath = vmesh?.absolutePath,
                            alphaPath = alpha?.absolutePath,
                            isGenerating = savedPly == null,
                            statusText = if (savedPly == null) "排队生成 3D..." else if (vmesh == null) "生成轻量网格..." else ""
                        )
                    )
                    prepJobs.add(pFile to filter)
                    budget--
                }
                if (slotList.isNotEmpty()) {
                    val volumeId = nextId("pvol")
                    val tag = nextId("photo_volume")
                    val dir = runCatching {
                        DropDirection.valueOf(vo.optString("placementDirection", "RIGHT"))
                    }.getOrDefault(DropDirection.RIGHT)
                    registerPlacementForNewTag(tag, dir, 24)
                    restoredPhotos.add(
                        PhotoVolumeState(
                            volumeId = volumeId,
                            containerTag = tag,
                            slots = slotList,
                            showWireframe = vo.optBoolean("showWireframe", false),
                            selectedSlotId = slotList.first().slotId,
                            placementDirection = dir
                        )
                    )
                    enqueueOpenCommand(CONTAINER_PHOTO_VOLUME, tag, volumeId)
                }
            }

            val aArr = root.optJSONArray("albumVolumes") ?: JSONArray()
            for (i in 0 until aArr.length()) {
                if (budget <= 0) break
                val ao = aArr.optJSONObject(i) ?: continue
                val pathsArr = ao.optJSONArray("photoPaths") ?: continue
                val validPaths = mutableListOf<String>()
                for (j in 0 until pathsArr.length()) {
                    val p = pathsArr.optString(j)
                    if (p.isNotBlank() && File(p).exists()) validPaths.add(p)
                }
                if (validPaths.isEmpty()) continue
                val curIdx = ao.optInt("currentIndex", 0).coerceIn(0, validPaths.lastIndex)
                val curFile = File(validPaths[curIdx])
                val filter = ForegroundFilterMode.fromPersisted(ao.optString("foregroundFilter", "FULL"))
                val renderMode = runCatching {
                    SlotRenderMode.valueOf(ao.optString("renderMode", "MODE_3D"))
                }.getOrDefault(SlotRenderMode.MODE_3D)
                val savedPly = pipeline.findSavedPlyForPhoto(curFile)
                val vmesh = savedPly?.let { pipeline.volumetricMeshGlbFile(it, filter.fileSuffix) }
                    ?.takeIf { it.exists() && it.length() > 1024L }
                val alpha = savedPly?.let { pipeline.volumetricMeshAlphaFile(it, filter.fileSuffix) }
                    ?.takeIf { it.exists() }

                val volumeId = nextId("avol")
                val tag = nextId("album_volume")
                val dir = runCatching {
                    DropDirection.valueOf(ao.optString("placementDirection", "RIGHT"))
                }.getOrDefault(DropDirection.RIGHT)
                registerPlacementForNewTag(tag, dir, 24)
                restoredAlbums.add(
                    AlbumVolumeState(
                        volumeId = volumeId,
                        containerTag = tag,
                        albumId = ao.optString("albumId"),
                        albumName = ao.optString("albumName", "立体相册"),
                        photoPaths = validPaths,
                        currentIndex = curIdx,
                        isAutoPlay = ao.optBoolean("isAutoPlay", true),
                        slideIntervalSec = ao.optInt("slideIntervalSec", 5),
                        isShuffle = ao.optBoolean("isShuffle", false),
                        foregroundFilter = filter,
                        showWireframe = ao.optBoolean("showWireframe", false),
                        renderMode = renderMode,
                        yawDeg = 0f,
                        pitchDeg = 0f,
                        localScale = 1f,
                        offsetX = 0f,
                        offsetY = 0f,
                        offsetZ = 0f,
                        plyPath = savedPly?.absolutePath,
                        vmeshPath = vmesh?.absolutePath,
                        alphaPath = alpha?.absolutePath,
                        isGenerating = savedPly == null,
                        statusText = if (savedPly == null) "排队生成 3D..." else if (vmesh == null) "生成轻量网格..." else "",
                        placementDirection = dir
                    )
                )
                enqueueOpenCommand(CONTAINER_ALBUM_VOLUME, tag, volumeId)
                prepJobs.add(curFile to filter)
                budget--
            }

            if (restoredPhotos.isNotEmpty() || restoredAlbums.isNotEmpty()) {
                _state.update { s ->
                    s.copy(
                        photoVolumes = restoredPhotos,
                        albumVolumes = restoredAlbums
                    )
                }
                _openSignal.value = idSeq.incrementAndGet()
                prepJobs.forEach { (f, flt) -> prepareMeshOrQueueGeneration(f, flt) }
            }
        }.onFailure { err ->
            Log.w("SpatialVolumeMgr", "restorePersistedVolumesIfNeeded failed: ${err.message}")
        }
    }

    private fun savePersistedWorkspace(debounced: Boolean = false) {
        if (storageFile == null) return
        persistSaveJob?.cancel()
        persistSaveJob = scope.launch(Dispatchers.IO) {
            if (debounced) delay(280L)
            writeSnapshotToDisk()
        }
    }

    private fun writeSnapshotToDisk() {
        val file = storageFile ?: return
        val snap = _state.value
        runCatching {
            val root = JSONObject()
            val pArr = JSONArray()
            for (vol in snap.photoVolumes) {
                val vo = JSONObject().apply {
                    put("showWireframe", vol.showWireframe)
                    put("placementDirection", vol.placementDirection.name)
                }
                val sArr = JSONArray()
                for (slot in vol.slots) {
                    sArr.put(
                        JSONObject().apply {
                            put("photoPath", slot.photoPath)
                            put("renderMode", slot.renderMode.name)
                            put("foregroundFilter", slot.foregroundFilter.name)
                            put("yawDeg", slot.yawDeg.toDouble())
                            put("pitchDeg", slot.pitchDeg.toDouble())
                            put("localScale", slot.localScale.toDouble())
                            put("offsetX", slot.offsetX.toDouble())
                            put("offsetY", slot.offsetY.toDouble())
                            put("offsetZ", slot.offsetZ.toDouble())
                        }
                    )
                }
                vo.put("slots", sArr)
                pArr.put(vo)
            }
            root.put("photoVolumes", pArr)

            val aArr = JSONArray()
            for (vol in snap.albumVolumes) {
                val pathsArr = JSONArray()
                vol.photoPaths.forEach { pathsArr.put(it) }
                aArr.put(
                    JSONObject().apply {
                        put("albumId", vol.albumId)
                        put("albumName", vol.albumName)
                        put("photoPaths", pathsArr)
                        put("currentIndex", vol.currentIndex)
                        put("isAutoPlay", vol.isAutoPlay)
                        put("slideIntervalSec", vol.slideIntervalSec)
                        put("isShuffle", vol.isShuffle)
                        put("foregroundFilter", vol.foregroundFilter.name)
                        put("showWireframe", vol.showWireframe)
                        put("renderMode", vol.renderMode.name)
                        put("yawDeg", vol.yawDeg.toDouble())
                        put("pitchDeg", vol.pitchDeg.toDouble())
                        put("localScale", vol.localScale.toDouble())
                        put("offsetX", vol.offsetX.toDouble())
                        put("offsetY", vol.offsetY.toDouble())
                        put("offsetZ", vol.offsetZ.toDouble())
                        put("placementDirection", vol.placementDirection.name)
                    }
                )
            }
            root.put("albumVolumes", aArr)

            synchronized(persistLock) {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString())
                    tmp.delete()
                }
            }
        }.onFailure { err ->
            Log.w("SpatialVolumeMgr", "writeSnapshotToDisk failed: ${err.message}")
        }
    }

    fun onPhotoDeleted(photo: File) {
        val path = photo.absolutePath
        _state.update { s ->
            val updatedPhotos = s.photoVolumes.mapNotNull { vol ->
                val remaining = vol.slots.filterNot { it.photoPath == path }
                if (remaining.isEmpty()) null else vol.copy(
                    slots = remaining,
                    selectedSlotId = remaining.firstOrNull()?.slotId
                )
            }
            val updatedAlbums = s.albumVolumes.mapNotNull { vol ->
                val remaining = vol.photoPaths.filterNot { it == path }
                if (remaining.isEmpty()) null
                else {
                    val safeIdx = vol.currentIndex.coerceIn(0, remaining.lastIndex)
                    vol.copy(photoPaths = remaining, currentIndex = safeIdx)
                }
            }
            s.copy(photoVolumes = updatedPhotos, albumVolumes = updatedAlbums)
        }
        savePersistedWorkspace()
    }

    fun onPhotoGaussianCleared(photo: File) {
        val path = photo.absolutePath
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.photoPath != path) slot
                            else slot.copy(
                                plyPath = null,
                                vmeshPath = null,
                                alphaPath = null,
                                isGenerating = false,
                                statusText = "3D 缓存已清理，当前以 2D 展示"
                            )
                        }
                    )
                },
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.currentPhotoPath != path) vol
                    else vol.copy(
                        plyPath = null,
                        vmeshPath = null,
                        alphaPath = null,
                        isGenerating = false,
                        statusText = "3D 缓存已清理，当前以 2D 展示"
                    )
                }
            )
        }
    }

    private fun createSlotForPhoto(photoFile: File): VolumePhotoSlot {
        val defaultFilter = ForegroundFilterMode.FULL
        val savedPly = pipeline.findSavedPlyForPhoto(photoFile)
        val vmesh = savedPly?.let { pipeline.volumetricMeshGlbFile(it, defaultFilter.fileSuffix) }
            ?.takeIf { it.exists() && it.length() > 1024L }
        val alpha = savedPly?.let { pipeline.volumetricMeshAlphaFile(it, defaultFilter.fileSuffix) }
            ?.takeIf { it.exists() }
        return VolumePhotoSlot(
            slotId = nextId("slot"),
            photoPath = photoFile.absolutePath,
            photoName = photoFile.name,
            foregroundFilter = defaultFilter,
            plyPath = savedPly?.absolutePath,
            vmeshPath = vmesh?.absolutePath,
            alphaPath = alpha?.absolutePath,
            isGenerating = savedPly == null,
            statusText = when {
                savedPly == null -> "排队生成 3D..."
                vmesh == null -> "生成轻量静态网格..."
                else -> ""
            }
        )
    }

    private fun prepareMeshOrQueueGeneration(
        photoFile: File,
        filterMode: ForegroundFilterMode = ForegroundFilterMode.FULL
    ) {
        val path = photoFile.absolutePath
        val existingPly = pipeline.findSavedPlyForPhoto(photoFile)
        if (existingPly != null) {
            scope.launch(Dispatchers.Default) {
                val res = pipeline.buildVolumetricMeshCacheForPly(
                    photoFile = photoFile,
                    plyFile = existingPly,
                    maxTriangles = VOLUMETRIC_TRIANGLE_BUDGET,
                    foregroundKeepRatio = filterMode.keepRatio,
                    suffix = filterMode.fileSuffix
                )
                res.onSuccess { vmeshFile ->
                    val alphaFile = pipeline.volumetricMeshAlphaFile(existingPly, filterMode.fileSuffix)
                    applyMeshReady(path, existingPly, vmeshFile, alphaFile, filterMode)
                }.onFailure { err ->
                    applyPhotoError(path, err.message ?: "轻量网格生成失败")
                }
            }
            return
        }

        if (!pipeline.isModelEngineReady()) {
            applyPhotoError(path, "未配置 5 个模型文件，先以 2D 展示")
            onToast("缺少 3D 高斯组件，已先以 2D 形式放入空间")
            return
        }

        synchronized(queueLock) {
            if (!fifoGenQueue.contains(path)) {
                fifoGenQueue.addLast(path)
            }
            if (fifoWorkerJob?.isActive == true) return
            fifoWorkerJob = scope.launch {
                runFifoGenerationWorker()
            }
        }
    }

    fun currentGeneratingProgress(photoPath: String): Float? {
        val snap = _state.value
        snap.photoVolumes.forEach { vol ->
            vol.slots.firstOrNull { it.photoPath == photoPath && it.isGenerating }?.let {
                return it.generateProgress
            }
        }
        snap.albumVolumes.firstOrNull { it.currentPhotoPath == photoPath && it.isGenerating }?.let {
            return it.generateProgress
        }
        return null
    }

    private suspend fun runFifoGenerationWorker() {
        while (true) {
            val nextPath = synchronized(queueLock) {
                if (fifoGenQueue.isEmpty()) null else fifoGenQueue.removeFirst()
            } ?: break

            val file = File(nextPath)
            if (!file.exists()) continue

            val alreadyPly = pipeline.findSavedPlyForPhoto(file)
            val plyResult = if (alreadyPly != null) {
                Result.success(alreadyPly)
            } else {
                updatePhotoProgress(nextPath, isGenerating = true, progress = 0.05f, statusText = "生成 3D 高斯中...")
                onGenerationProgress(nextPath, 0.05f)
                val tickerJob = scope.launch {
                    val t0 = System.currentTimeMillis()
                    while (true) {
                        val elapsed = (System.currentTimeMillis() - t0).toFloat()
                        val p = (0.05f + 0.90f * (elapsed / 20_000f).coerceIn(0f, 1f)).coerceAtMost(0.95f)
                        updatePhotoProgress(nextPath, isGenerating = true, progress = p, statusText = "生成 3D 高斯 ${(p * 100).toInt()}%")
                        onGenerationProgress(nextPath, p)
                        delay(200L)
                    }
                }
                val conv = pipeline.convertPhoto(
                    photoFile = file,
                    optimizePly = true,
                    saveDirectly = true
                )
                tickerJob.cancel()
                conv
            }

            plyResult.onSuccess { plyFile ->
                onPlyGenerated(file, plyFile)
                updatePhotoProgress(nextPath, isGenerating = true, progress = 0.94f, statusText = "生成轻量静态网格...")
                val fgDefault = ForegroundFilterMode.FULL
                val meshRes = pipeline.buildVolumetricMeshCacheForPly(
                    file, plyFile, VOLUMETRIC_TRIANGLE_BUDGET, fgDefault.keepRatio, fgDefault.fileSuffix
                )
                meshRes.onSuccess { vmeshFile ->
                    val alphaFile = pipeline.volumetricMeshAlphaFile(plyFile, fgDefault.fileSuffix)
                    applyMeshReady(nextPath, plyFile, vmeshFile, alphaFile, fgDefault)
                }.onFailure { err ->
                    applyPhotoError(nextPath, err.message ?: "静态网格失败")
                }
            }.onFailure { err ->
                val msg = err.message ?: "3D 生成失败"
                applyPhotoError(nextPath, msg)
                onGenerationFailed(nextPath, msg)
            }
        }
    }

    private fun updatePhotoProgress(
        photoPath: String,
        isGenerating: Boolean,
        progress: Float,
        statusText: String
    ) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.photoPath != photoPath) slot
                            else slot.copy(
                                isGenerating = isGenerating,
                                generateProgress = progress,
                                statusText = statusText
                            )
                        }
                    )
                },
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.currentPhotoPath != photoPath) vol
                    else vol.copy(
                        isGenerating = isGenerating,
                        generateProgress = progress,
                        statusText = statusText
                    )
                }
            )
        }
    }

    private fun applyMeshReady(
        photoPath: String,
        plyFile: File,
        vmeshFile: File,
        alphaFile: File,
        filterMode: ForegroundFilterMode
    ) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.photoPath != photoPath || slot.foregroundFilter != filterMode) slot
                            else slot.copy(
                                plyPath = plyFile.absolutePath,
                                vmeshPath = vmeshFile.absolutePath,
                                alphaPath = alphaFile.takeIf { it.exists() }?.absolutePath,
                                isGenerating = false,
                                generateProgress = 1f,
                                statusText = ""
                            )
                        }
                    )
                },
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.currentPhotoPath != photoPath || vol.foregroundFilter != filterMode) vol
                    else vol.copy(
                        plyPath = plyFile.absolutePath,
                        vmeshPath = vmeshFile.absolutePath,
                        alphaPath = alphaFile.takeIf { it.exists() }?.absolutePath,
                        isGenerating = false,
                        generateProgress = 1f,
                        statusText = ""
                    )
                }
            )
        }
    }

    private fun applyPhotoError(photoPath: String, message: String) {
        _state.update { s ->
            s.copy(
                photoVolumes = s.photoVolumes.map { vol ->
                    vol.copy(
                        slots = vol.slots.map { slot ->
                            if (slot.photoPath != photoPath) slot
                            else slot.copy(
                                isGenerating = false,
                                statusText = message
                            )
                        }
                    )
                },
                albumVolumes = s.albumVolumes.map { vol ->
                    if (vol.currentPhotoPath != photoPath) vol
                    else vol.copy(
                        isGenerating = false,
                        statusText = message
                    )
                }
            )
        }
    }
}
