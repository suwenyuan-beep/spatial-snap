package com.yuha.picosharpqnn.platform

import android.app.Application
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.util.Log
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.dsl.launch
import com.yuha.picosharpqnn.audio.AmbientBgmPlayer
import com.yuha.picosharpqnn.audio.VoiceMemoManager
import com.yuha.picosharpqnn.data.MemoryAlbumRepository
import com.yuha.picosharpqnn.mainApp
import com.yuha.picosharpqnn.net.SpatialTransferServer
import com.yuha.picosharpqnn.qnn.QnnSharpPipeline
import com.yuha.picosharpqnn.scene.GaussianSceneController
import com.yuha.picosharpqnn.scene.SharpSceneState
import com.yuha.picosharpqnn.scene.SpatialVolumeManager
import com.yuha.picosharpqnn.scene.StagePose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

object LaunchIntentBus {
    val autoConvertPhoto = MutableStateFlow<String?>(null)
    val lastImportedPhoto = MutableStateFlow<String?>(null)
}

data class AlbumBatchState(
    val isRunning: Boolean = false,
    val albumId: String? = null,
    val albumName: String = "",
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val currentPhotoName: String = ""
)

class SpatialApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val pipeline: QnnSharpPipeline by lazy { QnnSharpPipeline(this) }
    val sceneState: SharpSceneState by lazy { SharpSceneState(this) }
    val volumeManager: SpatialVolumeManager by lazy {
        SpatialVolumeManager(
            pipeline = pipeline,
            scope = appScope,
            storageFile = File(filesDir, "volumetric_workspace_state.json"),
            onGenerationProgress = { photoPath, progress ->
                sceneState.updateGeneratingProgress(photoPath, progress)
            },
            onPlyGenerated = { photo, plyFile ->
                handleVolumePlyGenerated(photo, plyFile)
            },
            onGenerationFailed = { photoPath, msg ->
                sceneState.clearGeneratingProgress(photoPath)
                if (sceneState.params.value.activePhotoPath == photoPath) {
                    sceneState.showToast("建模失败: $msg")
                }
            }
        ) { msg ->
            sceneState.showToast(msg)
        }
    }

    private fun handleVolumePlyGenerated(photo: File, plyFile: File) {
        pipeline.refreshAssetsAndFiles()
        val rp = sceneState.params.value
        val viewingThisInImmersive = !rp.isWaitingForDockPose &&
            !rp.isPhotoPreviewPlanarOpen &&
            rp.activePhotoPath == photo.absolutePath &&
            rp.activePlyPath.isNullOrBlank()
        if (viewingThisInImmersive) {
            val finalPose = sceneState.resolveDockPoseInStage()
                ?.let { placePoseAtDockFront2m(it, 0.90f, photo, rp.scale) }
            sceneState.updateGeneratingProgress(photo.absolutePath, 0.98f)
            sceneState.onPlyReadyForPhoto(photo, plyFile, spawnPose = finalPose)
            sceneState.showToast("3D 高斯已生成并默认保存")
            appScope.launch {
                delay(250L)
                var wait = 0
                while (wait < 60) {
                    val cur = sceneState.params.value
                    if (cur.activePhotoPath != photo.absolutePath ||
                        (cur.activePlyPath == plyFile.absolutePath && !cur.isLoadingScene)
                    ) {
                        break
                    }
                    delay(80L)
                    wait++
                }
                sceneState.clearGeneratingProgress(photo.absolutePath)
            }
        } else if (!rp.isWaitingForDockPose || rp.activePhotoPath != photo.absolutePath) {
            sceneState.clearGeneratingProgress(photo.absolutePath)
        }
    }
    val memoryRepo: MemoryAlbumRepository by lazy { MemoryAlbumRepository(this) }
    val voiceManager: VoiceMemoManager by lazy { VoiceMemoManager(this) }
    val bgmPlayer: AmbientBgmPlayer by lazy { AmbientBgmPlayer(this) }

    private val _batchState = MutableStateFlow(AlbumBatchState())
    val batchState: StateFlow<AlbumBatchState> = _batchState.asStateFlow()

    val openModelSetupRequest = MutableStateFlow(false)

    fun requestOpenModelSetupFromDock() {
        openModelSetupRequest.value = true
        exitImmersiveToGallery()
    }

    private fun requireCompiledEngineOrPrompt(): Boolean {
        if (pipeline.isModelEngineCompiled()) return true
        pipeline.refreshAssetsAndFiles()
        if (pipeline.isModelEngineCompiled()) return true
        openModelSetupRequest.value = true
        val cState = pipeline.compileState.value
        val msg = when {
            !pipeline.isModelEngineReady() ->
                "请先在主界面下载全部 5 个 3D 高斯组件并完成首次编译"
            cState.isCompiling ->
                "正在主界面首次编译 3D 引擎（${cState.completedCount}/5，约 8~10 分钟），完成后即可查看 3D 照片"
            else ->
                "请先在主界面完成 3D 引擎首次编译（约 8~10 分钟，仅首次需要）"
        }
        sceneState.showToast(msg)
        return false
    }

    fun openPhotoImmersiveFromVolume(photoPath: String, albumId: String? = null) {
        if (!requireCompiledEngineOrPrompt()) return
        val photo = File(photoPath)
        if (!photo.exists()) {
            sceneState.showToast("照片文件不存在")
            return
        }
        volumeManager.suspendAllVolumesForImmersive(reopenGalleryOnExit = false)
        openPhotoOnStageRight(
            photo = photo,
            albumId = albumId,
            spawnX = 0.0f,
            spawnY = 1.48f,
            spawnZ = -2.0f,
            initialScale = 1.90f
        )
    }

    fun exitImmersiveToSharedSpaceOnly() {
        voiceManager.stopPlayback()
        bgmPlayer.stop()
        volumeManager.setReopenGalleryOnImmersiveExit(false)
        sceneState.closeViewer()
    }

    fun exitImmersiveToGallery() {
        voiceManager.stopPlayback()
        bgmPlayer.stop()
        volumeManager.setReopenGalleryOnImmersiveExit(true)
        sceneState.closeViewer()
        sceneState.summonMainGallery()
    }

    private var progressTickerJob: Job? = null
    private var pendingDockSpawnJob: Job? = null

    private fun startGeneratingProgressTicker(photoPath: String) {
        progressTickerJob?.cancel()
        progressTickerJob = appScope.launch {
            val startMs = System.currentTimeMillis()
            var lastActiveMs = startMs
            var current = 0.01f
            var sawActive = false
            var sawPlyLoad = false
            sceneState.updateGeneratingProgress(photoPath, current)
            try {
                while (true) {
                    val st = pipeline.uiState.value
                    val rp = sceneState.params.value
                    val isConvertingThis = st.isRunning && st.convertingPhotoPath == photoPath
                    val isLoadingThis = rp.isLoadingScene && rp.activePhotoPath == photoPath
                    if (isLoadingThis) {
                        sawPlyLoad = true
                    }
                    if (isConvertingThis || isLoadingThis) {
                        sawActive = true
                        lastActiveMs = System.currentTimeMillis()
                    } else {
                        val now = System.currentTimeMillis()
                        if (sawPlyLoad) {
                            break
                        }
                        if ((!sawActive && now - startMs > 1200L) ||
                            (sawActive && now - lastActiveMs > 1000L)
                        ) {
                            break
                        }
                    }
                    val isCompiling = st.currentStage.contains("编译")
                    val expectedMs = if (isCompiling) 90000f else 20000f
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L).toFloat()
                    val t = (elapsed / expectedMs).coerceIn(0f, 1f)
                    val eased = 0.65f * t + 0.35f * (1f - (1f - t) * (1f - t))
                    val target = 0.01f + 0.98f * eased
                    if (target > current) {
                        current = target.coerceAtMost(0.99f)
                        sceneState.updateGeneratingProgress(photoPath, current)
                    }
                    delay(50L)
                }
            } finally {
                sceneState.clearGeneratingProgress(photoPath)
            }
        }
    }

    fun queuePhotoForGeneration(photo: File) {
        val ui = pipeline.uiState.value
        val rp = sceneState.params.value
        val savedPly = pipeline.findSavedPlyForPhoto(photo)
        if (savedPly != null) {
            val isSec = rp.isSecondaryPreviewPlanarOpen && rp.secondaryPreviewPhotoPath == photo.absolutePath
            val pose = sceneState.resolvePlanarPoseInStage(fromSecondary = isSec)
            if (isSec) {
                sceneState.closeSecondaryPhotoPreview()
            }
            openPhotoWithHdShell(
                photo = photo,
                basePly = savedPly,
                keepGalleryOpen = true,
                dropOffsetX = pose?.position?.x ?: 0.56f,
                dropHeightY = pose?.position?.y ?: 1.48f,
                dropDistanceZ = pose?.position?.z ?: -1.75f,
                initialScale = 1.90f,
                spawnRotation = pose?.rotation
            )
            return
        }
        if (!ui.isRunning && !_batchState.value.isRunning) {
            if (rp.isSecondaryPreviewPlanarOpen && rp.secondaryPreviewPhotoPath == photo.absolutePath) {
                generateSecondaryPhotoInPlace(photo)
            } else {
                generateActivePhotoInPlace(photo)
            }
            return
        }
        if (ui.convertingPhotoPath == photo.absolutePath) return
        sceneState.setQueuedPhoto(photo)
    }

    fun cancelQueuedPhoto() {
        sceneState.setQueuedPhoto(null)
    }

    val transferServer: SpatialTransferServer by lazy {
        SpatialTransferServer(
            context = this,
            pipeline = pipeline,
            sceneState = sceneState,
            memoryRepo = memoryRepo,
            onOpenPhoto = { photo -> openOrGeneratePhoto(photo) },
            onPlayAlbum = { albumId -> startAlbumSlideshow(albumId) },
            onPregenerateAlbum = { albumId -> pregenerateAlbum(albumId) },
            batchStateProvider = { _batchState.value }
        )
    }

    val gestureCaptureController: GesturePhotoCaptureController by lazy {
        GesturePhotoCaptureController(
            appContext = this,
            scope = appScope,
            photosDir = pipeline.photosDir(),
            onToast = { msg -> sceneState.showToast(msg) },
            onPhotoSaved = { file ->
                pipeline.refreshAssetsAndFiles()
                sceneState.showToast("📸 已保存透视照片: ${file.name}")
            }
        )
    }

    override fun onCreate() {
        super.onCreate()
        System.loadLibrary("sharp_qnn")
        pipeline.refreshAssetsAndFiles()
        sceneState.ensureSamplesInPhoneTab(pipeline.bundledSampleNames())
        memoryRepo.seedIfNeeded(pipeline.uiState.value.photos)
        transferServer.start()
        launch(::mainApp)
    }

    fun startAlbumSlideshow(albumId: String) {
        if (!requireCompiledEngineOrPrompt()) return
        pipeline.refreshAssetsAndFiles()
        val album = memoryRepo.albums.value.firstOrNull { it.id == albumId } ?: return
        val photosMap = pipeline.uiState.value.photos.associateBy { it.name }
        val firstPhoto = album.photoNames.mapNotNull { photosMap[it] }.firstOrNull() ?: return
        sceneState.setDarkImmersionLevel(0.50f)
        openOrGeneratePhoto(
            photo = firstPhoto,
            albumId = album.id,
            slideshowPlaying = true,
            keepGalleryOpen = false,
            dropOffsetX = 0f,
            dropHeightY = 1.55f,
            dropDistanceZ = -2.0f
        )
    }

    fun deleteUserPhoto(photo: File): Boolean {
        if (photo.name !in sceneState.phonePhotos.value) {
            sceneState.showToast("仅支持删除手机导入的图片")
            return false
        }
        val wasActive = sceneState.params.value.activePhotoPath == photo.absolutePath
        val wasInspected = sceneState.params.value.inspectedPhotoPath == photo.absolutePath
        if (voiceManager.state.value.playingPhotoName == photo.name) {
            voiceManager.stopPlayback()
        }
        val deleted = pipeline.deletePhoto(photo)
        if (!deleted) {
            sceneState.showToast("系统或受保护图片暂不支持删除")
            return false
        }
        sceneState.unmarkPhonePhoto(photo.name)
        memoryRepo.deletePhotoMemoryAndVoice(photo.name)
        memoryRepo.removePhotoReferences(photo.name)
        volumeManager.onPhotoDeleted(photo)
        if (wasInspected) {
            sceneState.closePhotoDetail()
        }
        if (wasActive) {
            sceneState.closeViewer()
        }
        sceneState.showToast("已删除 ${photo.name}")
        return true
    }

    fun clearPhotoGaussian(photo: File): Boolean {
        val removed = pipeline.deleteSavedPlyForPhoto(photo)
        sceneState.clearActivePlyIfPhoto(photo)
        volumeManager.onPhotoGaussianCleared(photo)
        return if (removed.isNotEmpty()) {
            sceneState.showToast("已清理 ${photo.name} 的 3D 高斯数据")
            true
        } else {
            sceneState.showToast("该图片暂无已生成的 3D 高斯")
            false
        }
    }

    fun pregenerateAlbum(albumId: String) {
        if (_batchState.value.isRunning || pipeline.uiState.value.isRunning) {
            sceneState.showToast("当前正在进行 3D 建模，请稍候...")
            return
        }
        pipeline.refreshAssetsAndFiles()
        if (!requireCompiledEngineOrPrompt()) {
            return
        }
        val album = memoryRepo.albums.value.firstOrNull { it.id == albumId } ?: return
        val photosMap = pipeline.uiState.value.photos.associateBy { it.name }
        val pendingPhotos = album.photoNames
            .mapNotNull { photosMap[it] }
            .filter { pipeline.findSavedPlyForPhoto(it) == null }

        if (pendingPhotos.isEmpty()) {
            sceneState.showToast("相册「${album.name}」所有照片 3D 已就绪")
            return
        }

        demoteActive3DTo2DForInference()
        _batchState.value = AlbumBatchState(
            isRunning = true,
            albumId = album.id,
            albumName = album.name,
            completedCount = 0,
            totalCount = pendingPhotos.size,
            currentPhotoName = pendingPhotos.first().name
        )

        appScope.launch {
            var done = 0
            try {
                for ((idx, photo) in pendingPhotos.withIndex()) {
                    _batchState.value = _batchState.value.copy(
                        completedCount = idx,
                        currentPhotoName = photo.name
                    )
                    startGeneratingProgressTicker(photo.absolutePath)
                    val res = pipeline.convertPhoto(
                        photoFile = photo,
                        optimizePly = true,
                        saveDirectly = true
                    )
                    if (res.isSuccess) {
                        done++
                    }
                    _batchState.value = _batchState.value.copy(
                        completedCount = idx + 1
                    )
                }
                pipeline.refreshAssetsAndFiles()
                sceneState.showToast("相册「${album.name}」已预生成 $done/${pendingPhotos.size} 张 3D，可顺畅放映")
            } finally {
                _batchState.value = AlbumBatchState()
                maybeRestoreDeferred3DPreview()
            }
        }
    }

    fun batchGeneratePhotos(photos: List<File>) {
        if (_batchState.value.isRunning || pipeline.uiState.value.isRunning) {
            sceneState.showToast("当前正在进行 3D 建模，请稍候...")
            return
        }
        pipeline.refreshAssetsAndFiles()
        if (!requireCompiledEngineOrPrompt()) {
            return
        }
        val unique = photos.distinctBy { it.absolutePath }
        val pending = unique.filter { pipeline.findSavedPlyForPhoto(it) == null }
        val skipped = unique.size - pending.size
        if (pending.isEmpty()) {
            sceneState.showToast("所选照片均已生成 3D 高斯，已跳过")
            return
        }
        demoteActive3DTo2DForInference()
        _batchState.value = AlbumBatchState(
            isRunning = true,
            albumId = null,
            albumName = "批量生成",
            completedCount = 0,
            totalCount = pending.size,
            currentPhotoName = pending.first().name
        )
        appScope.launch {
            var done = 0
            try {
                for ((idx, photo) in pending.withIndex()) {
                    _batchState.value = _batchState.value.copy(
                        completedCount = idx,
                        currentPhotoName = photo.name
                    )
                    startGeneratingProgressTicker(photo.absolutePath)
                    val res = pipeline.convertPhoto(
                        photoFile = photo,
                        optimizePly = true,
                        saveDirectly = true
                    )
                    if (res.isSuccess) {
                        done++
                    }
                    _batchState.value = _batchState.value.copy(
                        completedCount = idx + 1
                    )
                }
                pipeline.refreshAssetsAndFiles()
                val skippedSuffix = if (skipped > 0) "（跳过 $skipped 张已生成）" else ""
                sceneState.showToast("批量生成完成 $done/${pending.size} 张 3D$skippedSuffix")
            } finally {
                _batchState.value = AlbumBatchState()
                maybeRestoreDeferred3DPreview()
            }
        }
    }

    fun batchDeletePhotos(photos: List<File>): Int {
        val unique = photos.distinctBy { it.absolutePath }
        var deleted = 0
        var skippedProtected = 0
        for (photo in unique) {
            val wasActive = sceneState.params.value.activePhotoPath == photo.absolutePath
            val wasInspected = sceneState.params.value.inspectedPhotoPath == photo.absolutePath
            if (voiceManager.state.value.playingPhotoName == photo.name) {
                voiceManager.stopPlayback()
            }
            if (pipeline.deletePhoto(photo)) {
                sceneState.unmarkPhonePhoto(photo.name)
                sceneState.clearSavedPhotoViewAdjust(photo.name)
                memoryRepo.deletePhotoMemoryAndVoice(photo.name)
                memoryRepo.removePhotoReferences(photo.name)
                volumeManager.onPhotoDeleted(photo)
                if (wasInspected) sceneState.closePhotoDetail()
                if (wasActive) sceneState.closeViewer()
                deleted++
            } else {
                skippedProtected++
            }
        }
        when {
            deleted > 0 && skippedProtected > 0 ->
                sceneState.showToast("已删除 $deleted 张照片及缓存（跳过 $skippedProtected 张系统受保护图）")
            deleted > 0 ->
                sceneState.showToast("已删除 $deleted 张照片及缓存")
            else ->
                sceneState.showToast("所选图片为系统受保护图片，暂不支持删除")
        }
        return deleted
    }

    fun batchClearPhotoGaussians(photos: List<File>): Int {
        val unique = photos.distinctBy { it.absolutePath }
        var cleared = 0
        for (photo in unique) {
            val removed = pipeline.deleteSavedPlyForPhoto(photo)
            sceneState.clearActivePlyIfPhoto(photo)
            volumeManager.onPhotoGaussianCleared(photo)
            if (removed.isNotEmpty()) {
                cleared++
            }
        }
        if (cleared > 0) {
            sceneState.showToast("已清理 $cleared 项 3D 高斯数据（原图已保留）")
        } else {
            sceneState.showToast("所选照片暂无已生成的 3D 高斯")
        }
        return cleared
    }

    fun openPhotoOnStageRight(
        photo: File,
        albumId: String? = null,
        spawnX: Float,
        spawnY: Float,
        spawnZ: Float,
        initialScale: Float = 1.90f
    ) {
        if (!requireCompiledEngineOrPrompt()) return
        voiceManager.stopPlayback()
        pipeline.refreshAssetsAndFiles()
        memoryRepo.seedIfNeeded(pipeline.uiState.value.photos)

        val rp = sceneState.params.value
        val ui = pipeline.uiState.value
        val convPath = ui.convertingPhotoPath
        val isAlreadyConvertingThis = ui.isRunning && photo.absolutePath == convPath

        val savedPly = pipeline.findSavedPlyForPhoto(photo)
        val pendingPly = if (savedPly == null &&
            ui.pendingPreviewPhoto?.absolutePath == photo.absolutePath &&
            ui.pendingPreviewPly?.exists() == true
        ) {
            ui.pendingPreviewPly
        } else {
            null
        }
        val readyPly = savedPly ?: pendingPly

        val isViewingSamePhotoOnStage = !rp.isPhotoPreviewPlanarOpen &&
            !rp.isWaitingForDockPose &&
            rp.activePhotoPath == photo.absolutePath
        if (isViewingSamePhotoOnStage) {
            if (!rp.activePlyPath.isNullOrBlank()) {
                sceneState.toggle2DMode()
                return
            } else if (isAlreadyConvertingThis || !pipeline.isModelEngineReady()) {
                return
            }
        }

        pendingDockSpawnJob?.cancel()
        pendingDockSpawnJob = null
        sceneState.closeSecondaryPhotoPreview()

        fun launchAtDockPose(dockPose: StagePose?) {
            val liveReadyPly = readyPly ?: pipeline.findSavedPlyForPhoto(photo)
            val finalPose = placePoseAtDockFront2m(dockPose, 0.90f, photo, initialScale)
            if (liveReadyPly != null) {
                openPhotoWithHdShell(
                    photo = photo,
                    basePly = liveReadyPly,
                    albumId = albumId,
                    slideshowPlaying = false,
                    keepGalleryOpen = true,
                    dropOffsetX = finalPose.position.x,
                    dropHeightY = finalPose.position.y,
                    dropDistanceZ = finalPose.position.z,
                    initialScale = initialScale,
                    spawnRotation = finalPose.rotation,
                    baseSpawnHeightY = finalPose.position.y,
                    initialPitchDeg = 0f,
                    initialYawDeg = 0f
                )
            } else if (isAlreadyConvertingThis ||
                (pipeline.uiState.value.isRunning && pipeline.uiState.value.convertingPhotoPath == photo.absolutePath)
            ) {
                sceneState.openStage2DPhotoAtPose(
                    photo = photo,
                    pose = finalPose,
                    albumId = albumId,
                    initialScale = initialScale
                )
                val seedProgress = volumeManager.currentGeneratingProgress(photo.absolutePath)
                    ?: sceneState.generatingProgress.value.takeIf { it.photoPath == photo.absolutePath }?.progress
                    ?: 0.05f
                sceneState.updateGeneratingProgress(photo.absolutePath, seedProgress)
            } else if (!pipeline.isModelEngineReady()) {
                sceneState.openStage2DPhotoAtPose(
                    photo = photo,
                    pose = finalPose,
                    albumId = albumId,
                    initialScale = initialScale
                )
            } else {
                sceneState.openStage2DPhotoAtPose(
                    photo = photo,
                    pose = finalPose,
                    albumId = albumId,
                    initialScale = initialScale
                )
                if (pipeline.uiState.value.isRunning || _batchState.value.isRunning) {
                    sceneState.setQueuedPhoto(photo)
                } else {
                    generateActivePhotoInPlace(photo, followPreviewPosition = true)
                }
            }
        }

        val immediateDockPose = sceneState.resolveDockPoseInStage()
        if (immediateDockPose != null) {
            launchAtDockPose(immediateDockPose)
            return
        }

        // First open from main gallery or side volume: capture valid GalleryWall pose before closing, then wait for stable Dock pose
        sceneState.resolveActivePanelPoseInStage()
        sceneState.beginWaitingForDockPose(photo, albumId)
        pendingDockSpawnJob = appScope.launch {
            delay(80L)
            var sample1 = sceneState.resolveDockPoseInStage()
            var frame = 0
            while (sample1 == null && frame < 80) {
                if (sceneState.params.value.activePhotoPath != photo.absolutePath) return@launch
                delay(25L)
                sample1 = sceneState.resolveDockPoseInStage()
                frame++
            }
            var resolvedDock = sample1
            val firstValid = sample1
            if (firstValid != null) {
                var anchorPose: StagePose = firstValid
                var stabilityChecks = 0
                while (stabilityChecks < 15) {
                    if (sceneState.params.value.activePhotoPath != photo.absolutePath) return@launch
                    delay(80L)
                    val sample2 = sceneState.resolveDockPoseInStage()
                    if (sample2 != null && isStableDockPose(anchorPose, sample2)) {
                        resolvedDock = sample2
                        break
                    }
                    if (sample2 != null) {
                        anchorPose = sample2
                        resolvedDock = sample2
                    }
                    stabilityChecks++
                }
            }
            if (sceneState.params.value.activePhotoPath != photo.absolutePath) return@launch
            val panelOrDock = resolvedDock ?: sceneState.resolveActivePanelPoseInStage()
            if (panelOrDock != null) {
                launchAtDockPose(panelOrDock)
            } else {
                val headFront = sceneState.resolveLiveHeadFrontPoseInStage(1.55f)
                if (headFront != null) {
                    val liveReadyPly = readyPly ?: pipeline.findSavedPlyForPhoto(photo)
                    if (liveReadyPly != null) {
                        openPhotoWithHdShell(
                            photo = photo,
                            basePly = liveReadyPly,
                            albumId = albumId,
                            slideshowPlaying = false,
                            keepGalleryOpen = true,
                            dropOffsetX = headFront.position.x,
                            dropHeightY = headFront.position.y,
                            dropDistanceZ = headFront.position.z,
                            initialScale = initialScale,
                            spawnRotation = headFront.rotation,
                            baseSpawnHeightY = headFront.position.y,
                            initialPitchDeg = 0f,
                            initialYawDeg = 0f
                        )
                    } else if (isAlreadyConvertingThis ||
                        (pipeline.uiState.value.isRunning && pipeline.uiState.value.convertingPhotoPath == photo.absolutePath)
                    ) {
                        sceneState.openStage2DPhotoAtPose(
                            photo = photo,
                            pose = headFront,
                            albumId = albumId,
                            initialScale = initialScale
                        )
                        val seedProgress = volumeManager.currentGeneratingProgress(photo.absolutePath)
                            ?: sceneState.generatingProgress.value.takeIf { it.photoPath == photo.absolutePath }?.progress
                            ?: 0.05f
                        sceneState.updateGeneratingProgress(photo.absolutePath, seedProgress)
                    } else if (!pipeline.isModelEngineReady()) {
                        sceneState.openStage2DPhotoAtPose(
                            photo = photo,
                            pose = headFront,
                            albumId = albumId,
                            initialScale = initialScale
                        )
                    } else {
                        sceneState.openStage2DPhotoAtPose(
                            photo = photo,
                            pose = headFront,
                            albumId = albumId,
                            initialScale = initialScale
                        )
                        if (pipeline.uiState.value.isRunning || _batchState.value.isRunning) {
                            sceneState.setQueuedPhoto(photo)
                        } else {
                            generateActivePhotoInPlace(photo, followPreviewPosition = true)
                        }
                    }
                } else {
                    launchAtDockPose(null)
                }
            }
        }
    }

    private fun isStableDockPose(a: StagePose, b: StagePose): Boolean {
        val dx = a.position.x - b.position.x
        val dy = a.position.y - b.position.y
        val dz = a.position.z - b.position.z
        val distSq = dx * dx + dy * dy + dz * dz
        if (distSq >= 0.02f * 0.02f) return false
        val fwdA = a.rotation.rotateVector(Vector3(0f, 0f, 1f))
        val fwdB = b.rotation.rotateVector(Vector3(0f, 0f, 1f))
        val dot = fwdA.x * fwdB.x + fwdA.y * fwdB.y + fwdA.z * fwdB.z
        return dot > 0.995f
    }

    private fun estimateFittedHalfHeightMeters(photo: File?, scale: Float = 0.95f): Float {
        var aspect = 1.33f
        if (photo != null && photo.exists()) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(photo.absolutePath, opts)
                var w = opts.outWidth
                var h = opts.outHeight
                val ori = runCatching {
                    ExifInterface(photo.absolutePath).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                if (ori == ExifInterface.ORIENTATION_ROTATE_90 ||
                    ori == ExifInterface.ORIENTATION_ROTATE_270 ||
                    ori == ExifInterface.ORIENTATION_TRANSPOSE ||
                    ori == ExifInterface.ORIENTATION_TRANSVERSE
                ) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                if (w > 0 && h > 0) {
                    aspect = (w.toFloat() / h.toFloat()).coerceIn(0.45f, 2.2f)
                }
            }
        }
        val boxAspect = GaussianSceneController.SMART_FRAME_MAX_WIDTH_M /
            GaussianSceneController.SMART_FRAME_MAX_HEIGHT_M
        val fittedH = if (aspect >= boxAspect) {
            GaussianSceneController.SMART_FRAME_MAX_WIDTH_M / aspect
        } else {
            GaussianSceneController.SMART_FRAME_MAX_HEIGHT_M
        }
        return (fittedH * scale.coerceIn(0.5f, 1.5f) * 0.5f).coerceIn(0.28f, 0.65f)
    }

    private fun placePoseAtDockFront2m(
        dockPose: StagePose?,
        targetMeters: Float = 0.90f,
        photo: File? = null,
        initialScale: Float = 1.90f
    ): StagePose {
        if (dockPose == null) {
            val fallbackY = sceneState.getLiveEyeHeightY() ?: 1.25f
            return StagePose(Vector3(0f, fallbackY, -targetMeters), Quat.identity())
        }
        val fwd = dockPose.rotation.rotateVector(Vector3(0f, 0f, 1f))
        val len = kotlin.math.hypot(fwd.x, fwd.z)
        if (len <= 1e-3f) {
            return placePoseAtDockFront2m(null, targetMeters, photo, initialScale)
        }
        val fx = fwd.x / len
        val fz = fwd.z / len

        // Dock's +Z faces the user; place photo 0.90m in front of Dock at live HMD eye height, strictly 0 deg pitch.
        val posX = dockPose.position.x - fx * targetMeters
        val posZ = dockPose.position.z - fz * targetMeters
        val targetCenterY = sceneState.getLiveEyeHeightY()
            ?: (dockPose.position.y + 0.35f).coerceIn(1.05f, 1.85f)

        val dxToUser = fx * targetMeters
        val dzToUser = fz * targetMeters

        val yawDeg = Math.toDegrees(kotlin.math.atan2(dxToUser.toDouble(), dzToUser.toDouble())).toFloat()
        val candidate = EulerAngles(0f, yawDeg, 0f).toQuat()
        val check = candidate.rotateVector(Vector3(0f, 0f, 1f))
        val yawRot = (if (check.x * dxToUser + check.z * dzToUser < 0f) {
            EulerAngles(0f, -yawDeg, 0f).toQuat()
        } else {
            candidate
        }).normalize().takeIf { it.isFinite() } ?: Quat.identity()

        Log.i(
            "SpatialApplication",
            "placePoseAtDockFront2m: dock=${dockPose.position} -> spawn=($posX, $targetCenterY, $posZ) dist=$targetMeters pitchDeg=0.0"
        )

        return StagePose(
            position = Vector3(posX, targetCenterY, posZ),
            rotation = yawRot
        )
    }

    @Volatile
    private var deferred3DPhotoPath: String? = null

    private fun isInferenceBusy(): Boolean =
        pipeline.uiState.value.isRunning || _batchState.value.isRunning

    private fun demoteActive3DTo2DForInference() {
        val rp = sceneState.params.value
        val activePhoto = rp.activePhotoPath
        if (!activePhoto.isNullOrBlank() && !rp.activePlyPath.isNullOrBlank()) {
            deferred3DPhotoPath = activePhoto
            sceneState.clearActivePlyIfPhoto(File(activePhoto))
            sceneState.showToast("后台正在生成 3D 高斯，为防止内存溢出暂以 2D 预览，完成后将自动切换")
        }
    }

    private fun maybeRestoreDeferred3DPreview() {
        if (isInferenceBusy()) return
        val deferredPath = deferred3DPhotoPath ?: return
        deferred3DPhotoPath = null
        val rp = sceneState.params.value
        if (rp.activePhotoPath != deferredPath || !rp.activePlyPath.isNullOrBlank()) return
        val photoFile = File(deferredPath).takeIf { it.exists() } ?: return
        val readyPly = pipeline.findSavedPlyForPhoto(photoFile) ?: return
        sceneState.onPlyReadyForPhoto(photoFile, readyPly)
    }

    private fun openPhotoWithHdShell(
        photo: File,
        basePly: File,
        albumId: String? = null,
        slideshowPlaying: Boolean = false,
        keepGalleryOpen: Boolean = true,
        dropOffsetX: Float,
        dropHeightY: Float,
        dropDistanceZ: Float,
        initialScale: Float = 1.90f,
        spawnRotation: Quat? = null,
        baseSpawnHeightY: Float = dropHeightY,
        initialPitchDeg: Float = 0f,
        initialYawDeg: Float = 0f
    ) {
        if (isInferenceBusy()) {
            deferred3DPhotoPath = photo.absolutePath
            sceneState.openStage2DPhotoAtPose(
                photo = photo,
                pose = StagePose(
                    position = Vector3(dropOffsetX, dropHeightY, dropDistanceZ),
                    rotation = spawnRotation ?: Quat.identity()
                ),
                albumId = albumId,
                initialScale = initialScale
            )
            sceneState.showToast("后台正在生成 3D 高斯，为防止内存溢出暂以 2D 预览，完成后将自动切换")
            return
        }
        deferred3DPhotoPath = null
        val savedAdj = sceneState.getSavedPhotoViewAdjust(photo.name)
        val resolvedScale = savedAdj?.scale ?: initialScale
        val resolvedHeightY = dropHeightY + (savedAdj?.deltaY ?: 0f)
        val resolvedPitchDeg = if (initialPitchDeg != 0f) initialPitchDeg else (savedAdj?.pitchDeg ?: 0f)
        val resolvedYawDeg = if (initialYawDeg != 0f) initialYawDeg else (savedAdj?.yawDeg ?: 0f)
        sceneState.openPhotoWithPly(
            photo = photo,
            plyFile = basePly,
            albumId = albumId,
            slideshowPlaying = slideshowPlaying,
            keepGalleryOpen = keepGalleryOpen,
            dropOffsetX = dropOffsetX,
            dropHeightY = resolvedHeightY,
            dropDistanceZ = dropDistanceZ,
            hasMemoryContent = false,
            initialScale = resolvedScale,
            spawnRotation = spawnRotation,
            baseSpawnHeightY = baseSpawnHeightY,
            initialPitchDeg = resolvedPitchDeg,
            initialYawDeg = resolvedYawDeg
        )
    }

    fun completeInstantPlyFromTransparentPreview(pose: StagePose?) {
        val rp = sceneState.params.value
        val photoPath = rp.pendingInstantPhotoPath ?: return
        val photoFile = File(photoPath)
        val finalPose = placePoseAtDockFront2m(
            dockPose = pose ?: sceneState.resolveDockPoseInStage() ?: sceneState.resolveActivePanelPoseInStage(),
            targetMeters = 0.90f,
            photo = photoFile,
            initialScale = rp.pendingInstantScale
        )
        val plyPath = rp.pendingInstantPlyPath
        if (!plyPath.isNullOrBlank()) {
            val plyFile = File(plyPath).takeIf { it.exists() } ?: return
            openPhotoWithHdShell(
                photo = photoFile,
                basePly = plyFile,
                albumId = rp.pendingInstantAlbumId,
                slideshowPlaying = false,
                keepGalleryOpen = true,
                dropOffsetX = finalPose.position.x,
                dropHeightY = finalPose.position.y,
                dropDistanceZ = finalPose.position.z,
                initialScale = rp.pendingInstantScale,
                spawnRotation = finalPose.rotation
            )
            return
        }

        sceneState.openStage2DPhotoAtPose(
            photo = photoFile,
            pose = finalPose,
            albumId = rp.pendingInstantAlbumId,
            initialScale = rp.pendingInstantScale
        )
        if (pipeline.uiState.value.isRunning || _batchState.value.isRunning) {
            sceneState.setQueuedPhoto(photoFile)
        } else {
            generateActivePhotoInPlace(photoFile, followPreviewPosition = true)
        }
    }

    private fun handleGenerationFinished(
        photo: File,
        fromSecondary: Boolean,
        tapPose: StagePose?,
        followPreviewPosition: Boolean = false,
        res: Result<File>
    ) {
        pipeline.refreshAssetsAndFiles()
        val rp = sceneState.params.value
        val viewingThisPreview =
            (!rp.isPhotoPreviewPlanarOpen && rp.activePhotoPath == photo.absolutePath && rp.activePlyPath.isNullOrBlank()) ||
                (rp.isPhotoPreviewPlanarOpen && rp.activePhotoPath == photo.absolutePath) ||
                (rp.isSecondaryPreviewPlanarOpen && rp.secondaryPreviewPhotoPath == photo.absolutePath)
        val nextQueuedPath = rp.queuedPhotoPath
        val nextQueuedFile = nextQueuedPath?.let { File(it) }?.takeIf { it.exists() }

        res.onSuccess { plyFile ->
            if (viewingThisPreview) {
                val finalPose = if (!rp.isPhotoPreviewPlanarOpen) {
                    sceneState.resolveDockPoseInStage()?.let { placePoseAtDockFront2m(it, 0.90f, photo, rp.scale) }
                } else {
                    val rawPose = sceneState.resolvePlanarPoseInStage(fromSecondary = fromSecondary) ?: tapPose
                    if (followPreviewPosition || rawPose == null) rawPose else placePoseAtDockFront2m(rawPose, 0.90f, photo, rp.scale)
                }
                sceneState.onPlyReadyForPhoto(photo, plyFile, spawnPose = finalPose)
            } else {
                sceneState.clearGeneratingProgress(photo.absolutePath)
            }

            if (nextQueuedFile != null) {
                sceneState.setQueuedPhoto(null)
                sceneState.showToast(
                    if (viewingThisPreview) "3D 高斯已生成，后台开始生成排队图片"
                    else "「${photo.name}」3D 已生成，开始生成排队图片"
                )
                startQueuedPhotoGeneration(nextQueuedFile)
            } else {
                sceneState.showToast(
                    if (viewingThisPreview) "3D 高斯已生成并默认保存"
                    else "「${photo.name}」3D 高斯已生成并保存"
                )
                maybeRestoreDeferred3DPreview()
            }
        }.onFailure { err ->
            sceneState.clearGeneratingProgress(photo.absolutePath)
            sceneState.showToast("建模失败: ${err.message ?: "请重试"}")
            if (nextQueuedFile != null) {
                sceneState.setQueuedPhoto(null)
                startQueuedPhotoGeneration(nextQueuedFile)
            } else {
                maybeRestoreDeferred3DPreview()
            }
        }
    }

    private fun startQueuedPhotoGeneration(nextPhoto: File) {
        val rp = sceneState.params.value
        if (!rp.isPhotoPreviewPlanarOpen && rp.activePhotoPath == nextPhoto.absolutePath && rp.activePlyPath.isNullOrBlank()) {
            generateActivePhotoInPlace(nextPhoto, followPreviewPosition = true)
        } else {
            // Avoid holding a 1M-point 3D Gaussian on Stage while QNN inference runs in background.
            demoteActive3DTo2DForInference()
            startGeneratingProgressTicker(nextPhoto.absolutePath)
            appScope.launch {
                val res = pipeline.convertPhoto(
                    photoFile = nextPhoto,
                    optimizePly = true,
                    saveDirectly = true
                )
                handleGenerationFinished(
                    photo = nextPhoto,
                    fromSecondary = false,
                    tapPose = null,
                    res = res
                )
            }
        }
    }

    fun generateSecondaryPhotoInPlace(photo: File) {
        if (!requireCompiledEngineOrPrompt()) return
        val ui = pipeline.uiState.value
        if (ui.isRunning || _batchState.value.isRunning) {
            queuePhotoForGeneration(photo)
            return
        }
        val tapPose = sceneState.resolvePlanarPoseInStage(fromSecondary = true)
        voiceManager.stopPlayback()
        pipeline.refreshAssetsAndFiles()
        val savedPly = pipeline.findSavedPlyForPhoto(photo)
        if (savedPly != null) {
            val latestPose = sceneState.resolvePlanarPoseInStage(fromSecondary = true) ?: tapPose
            sceneState.closeSecondaryPhotoPreview()
            openPhotoWithHdShell(
                photo = photo,
                basePly = savedPly,
                slideshowPlaying = false,
                keepGalleryOpen = true,
                dropOffsetX = latestPose?.position?.x ?: 0.56f,
                dropHeightY = latestPose?.position?.y ?: 1.48f,
                dropDistanceZ = latestPose?.position?.z ?: -1.75f,
                initialScale = 1.90f,
                spawnRotation = latestPose?.rotation
            )
            return
        }
        if (!pipeline.isModelEngineReady()) {
            sceneState.showToast("请先获取 3D 高斯组件（5 个模型文件）")
            return
        }
        sceneState.startGeneratingFromSecondaryPreview(photo)
        startGeneratingProgressTicker(photo.absolutePath)
        appScope.launch {
            val res = pipeline.convertPhoto(
                photoFile = photo,
                optimizePly = true,
                saveDirectly = true
            )
            handleGenerationFinished(
                photo = photo,
                fromSecondary = true,
                tapPose = tapPose,
                res = res
            )
        }
    }

    fun generateActivePhotoInPlace(photo: File, followPreviewPosition: Boolean = false) {
        if (!requireCompiledEngineOrPrompt()) return
        val ui = pipeline.uiState.value
        if (ui.isRunning || _batchState.value.isRunning) {
            queuePhotoForGeneration(photo)
            return
        }
        val tapPose = sceneState.resolvePlanarPoseInStage(fromSecondary = false)
        voiceManager.stopPlayback()
        pipeline.refreshAssetsAndFiles()
        val savedPly = pipeline.findSavedPlyForPhoto(photo)
        if (savedPly != null) {
            val rawPose = if (!sceneState.params.value.isPhotoPreviewPlanarOpen) null else sceneState.resolvePlanarPoseInStage(fromSecondary = false) ?: tapPose
            val finalPose = if (followPreviewPosition || rawPose == null) rawPose else placePoseAtDockFront2m(rawPose, 0.90f, photo, sceneState.params.value.scale)
            sceneState.onPlyReadyForPhoto(photo, savedPly, spawnPose = finalPose)
            return
        }
        if (ui.pendingPreviewPhoto?.absolutePath == photo.absolutePath &&
            ui.pendingPreviewPly?.exists() == true
        ) {
            val rawPose = if (!sceneState.params.value.isPhotoPreviewPlanarOpen) null else sceneState.resolvePlanarPoseInStage(fromSecondary = false) ?: tapPose
            val finalPose = if (followPreviewPosition || rawPose == null) rawPose else placePoseAtDockFront2m(rawPose, 0.90f, photo, sceneState.params.value.scale)
            sceneState.onPlyReadyForPhoto(photo, ui.pendingPreviewPly!!, spawnPose = finalPose)
            return
        }
        if (!pipeline.isModelEngineReady()) {
            sceneState.showToast("请先获取 3D 高斯组件（5 个模型文件）")
            return
        }
        sceneState.markGeneratingInPlace(photo)
        startGeneratingProgressTicker(photo.absolutePath)
        appScope.launch {
            val res = pipeline.convertPhoto(
                photoFile = photo,
                optimizePly = true,
                saveDirectly = true
            )
            handleGenerationFinished(
                photo = photo,
                fromSecondary = false,
                tapPose = tapPose,
                followPreviewPosition = followPreviewPosition,
                res = res
            )
        }
    }

    fun openOrGeneratePhoto(
        photo: File,
        albumId: String? = null,
        slideshowPlaying: Boolean = false,
        keepGalleryOpen: Boolean = !slideshowPlaying,
        dropOffsetX: Float = if (!slideshowPlaying) 0.72f else 0f,
        dropHeightY: Float = 1.55f,
        dropDistanceZ: Float = -2.0f
    ) {
        if (!requireCompiledEngineOrPrompt()) return
        voiceManager.stopPlayback()
        pipeline.refreshAssetsAndFiles()
        memoryRepo.seedIfNeeded(pipeline.uiState.value.photos)

        val savedPly = pipeline.findSavedPlyForPhoto(photo)
        if (savedPly != null) {
            openPhotoWithHdShell(
                photo = photo,
                basePly = savedPly,
                albumId = albumId,
                slideshowPlaying = slideshowPlaying,
                keepGalleryOpen = keepGalleryOpen,
                dropOffsetX = dropOffsetX,
                dropHeightY = dropHeightY,
                dropDistanceZ = dropDistanceZ
            )
            return
        }
        val ui = pipeline.uiState.value
        if (ui.pendingPreviewPhoto?.absolutePath == photo.absolutePath &&
            ui.pendingPreviewPly?.exists() == true
        ) {
            sceneState.openPhotoWithPly(
                photo = photo,
                plyFile = ui.pendingPreviewPly!!,
                albumId = albumId,
                slideshowPlaying = slideshowPlaying,
                keepGalleryOpen = keepGalleryOpen,
                dropOffsetX = dropOffsetX,
                dropHeightY = dropHeightY,
                dropDistanceZ = dropDistanceZ,
                hasMemoryContent = false
            )
            return
        }
        if (ui.isRunning || _batchState.value.isRunning) {
            sceneState.showToast("正在执行端侧 3D 建模，请稍候...")
            return
        }
        if (!pipeline.isModelEngineReady()) {
            sceneState.openPhotoImmersive(
                photo = photo,
                albumId = albumId,
                slideshowPlaying = slideshowPlaying,
                keepGalleryOpen = keepGalleryOpen,
                dropOffsetX = dropOffsetX,
                dropHeightY = dropHeightY,
                dropDistanceZ = dropDistanceZ,
                hasMemoryContent = false,
                startIn2D = true
            )
            return
        }
        sceneState.openPhotoImmersive(
            photo = photo,
            albumId = albumId,
            slideshowPlaying = slideshowPlaying,
            keepGalleryOpen = keepGalleryOpen,
            dropOffsetX = dropOffsetX,
            dropHeightY = dropHeightY,
            dropDistanceZ = dropDistanceZ,
            hasMemoryContent = false
        )
        startGeneratingProgressTicker(photo.absolutePath)
        appScope.launch {
            val res = pipeline.convertPhoto(
                photoFile = photo,
                optimizePly = true,
                saveDirectly = true
            )
            res.onSuccess { plyFile ->
                sceneState.onPlyReadyForPhoto(photo, plyFile)
                sceneState.showToast("3D 高斯已生成并默认保存")
            }.onFailure { err ->
                sceneState.showToast("建模失败: ${err.message ?: "请重试"}")
            }
        }
    }
}
