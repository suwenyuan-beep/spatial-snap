package com.yuha.picosharpqnn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.Log
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.Job
import kotlin.math.abs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as lazyRowItems
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.yuha.picosharpqnn.audio.BgmTrack
import com.yuha.picosharpqnn.data.PhotoAlbum
import com.yuha.picosharpqnn.data.SpatialFxType
import com.yuha.picosharpqnn.platform.LaunchIntentBus
import com.yuha.picosharpqnn.platform.PhotoPickerActivity
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.DragPayloadKind
import com.yuha.picosharpqnn.scene.DropDirection
import com.yuha.picosharpqnn.scene.PhotoPreviewResult
import com.yuha.picosharpqnn.scene.SpatialVolumeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SpatialGalleryWallScreen(
    onSelectPhoto: (photo: File, albumId: String?) -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val pipeline = app.pipeline
    val sceneState = app.sceneState
    val memoryRepo = app.memoryRepo
    val transferServer = app.transferServer

    val uiState by pipeline.uiState.collectAsState()
    val renderParams by sceneState.params.collectAsState()
    val genProgress by sceneState.generatingProgress.collectAsState()
    val favoritePhotos by sceneState.favoritePhotos.collectAsState()
    val phonePhotos by sceneState.phonePhotos.collectAsState()
    val memories by memoryRepo.memories.collectAsState()
    val albums by memoryRepo.albums.collectAsState()
    val batchState by app.batchState.collectAsState()
    val transferState by transferServer.serverState.collectAsState()
    val lastImported by LaunchIntentBus.lastImportedPhoto.collectAsState()
    val downloadState by pipeline.modelDownloader.state.collectAsState()
    val compileState by pipeline.compileState.collectAsState()
    val openModelSetupReq by app.openModelSetupRequest.collectAsState()

    val filterTab = renderParams.galleryFilterTab // 0=全部, 1=收藏, 2=相册, 3=头盔, 4=手机, 5=设置
    val only3D = renderParams.galleryOnly3D
    val openedAlbumId = renderParams.openedAlbumId

    var editingAlbumPhotos by remember { mutableStateOf(false) }
    var isReorderMode by remember { mutableStateOf(false) }
    var selectedReorderIndex by remember { mutableIntStateOf(-1) }
    var isRenamingAlbum by remember { mutableStateOf(false) }
    var renameAlbumInput by remember { mutableStateOf("") }
    var confirmDeleteAlbum by remember { mutableStateOf(false) }
    var showNewAlbumCreator by remember { mutableStateOf(false) }
    var newAlbumName by remember { mutableStateOf("") }
    var confirmClean by remember { mutableStateOf(false) }
    var longPressedPhoto by remember { mutableStateOf<File?>(null) }
    var isMultiSelectMode by remember { mutableStateOf(false) }
    var selectedPhotoPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmMultiAction by remember { mutableStateOf<String?>(null) }
    var showModelSetupDialog by remember { mutableStateOf(false) }
    var showDownloadComplianceConfirm by remember { mutableStateOf(false) }
    var notifiedModelRemoved by remember { mutableStateOf(false) }
    var showOnboardingGuide by remember { mutableStateOf(false) }
    var onboardingInitialPage by remember { mutableIntStateOf(0) }
    var hasCheckedAutoOnboarding by remember { mutableStateOf(false) }

    val thumbMap = remember { mutableStateMapOf<String, PhotoPreviewResult>() }

    val isEngineFullyCompiled = uiState.cachedBinCount >= 5 &&
        !compileState.isCompiling

    LaunchedEffect(isEngineFullyCompiled, showModelSetupDialog) {
        if (!isEngineFullyCompiled) {
            showOnboardingGuide = false
            return@LaunchedEffect
        }
        if (!hasCheckedAutoOnboarding && !showModelSetupDialog) {
            hasCheckedAutoOnboarding = true
            if (!sceneState.hasSeenOnboardingGuide()) {
                onboardingInitialPage = 0
                showOnboardingGuide = true
            }
        }
    }

    LaunchedEffect(openModelSetupReq) {
        if (openModelSetupReq) {
            showModelSetupDialog = true
            app.openModelSetupRequest.value = false
        }
    }

    LaunchedEffect(Unit) {
        pipeline.refreshAssetsAndFiles()
        memoryRepo.seedIfNeeded(pipeline.uiState.value.photos)
    }

    LaunchedEffect(uiState.modelWasRemoved, uiState.readyDlcCount) {
        if (uiState.modelWasRemoved && !pipeline.isModelEngineReady()) {
            if (!notifiedModelRemoved) {
                notifiedModelRemoved = true
                sceneState.showToast("检测到 3D 高斯模型文件已移除，已生成的 3D 照片仍可观看；如需生成新 3D 请重新下载")
            }
        } else {
            notifiedModelRemoved = false
        }
    }

    LaunchedEffect(lastImported) {
        if (!lastImported.isNullOrBlank()) {
            pipeline.refreshAssetsAndFiles()
            LaunchIntentBus.lastImportedPhoto.value = null
        }
    }

    LaunchedEffect(uiState.photos) {
        uiState.photos.forEach { photo ->
            val key = "${photo.absolutePath}:${photo.lastModified()}"
            if (!thumbMap.containsKey(key)) {
                launch {
                    thumbMap[key] = sceneState.loadThumbnail(photo, maxDim = 360)
                }
            }
        }
    }

    fun has3DGaussian(photo: File): Boolean {
        if (pipeline.findSavedPlyForPhoto(photo) != null) return true
        return uiState.pendingPreviewPhoto?.absolutePath == photo.absolutePath &&
            uiState.pendingPreviewPly?.exists() == true
    }

    val photosByName = remember(uiState.photos) { uiState.photos.associateBy { it.name } }
    val selectedAlbum: PhotoAlbum? = remember(openedAlbumId, albums) {
        openedAlbumId?.let { id -> albums.firstOrNull { it.id == id } }
    }

    val filteredPhotos = remember(
        filterTab,
        only3D,
        uiState.photos,
        uiState.plyFiles,
        uiState.pendingPreviewPhoto,
        uiState.pendingPreviewPly,
        favoritePhotos,
        phonePhotos
    ) {
        val tabFiltered = when (filterTab) {
            1 -> uiState.photos.filter { it.name in favoritePhotos }
            3 -> uiState.photos.filter { it.name !in phonePhotos }
            4 -> uiState.photos.filter { it.name in phonePhotos }
            else -> uiState.photos
        }
        val modelFiltered = if (only3D) tabFiltered.filter { has3DGaussian(it) } else tabFiltered
        modelFiltered.sortedByDescending { it.lastModified() }
    }

    val glassBrush = rememberPhotoGlassBrush(renderParams.activePhotoPath)
    val glassBorderColor = SpatialGlassBorderColor
    val volumeState by app.volumeManager.state.collectAsState()
    val density = LocalDensity.current.density.coerceAtLeast(1f)
    var gallerySizePx by remember { mutableStateOf(IntSize(1, 1)) }

    fun updateDirectionFromEvent(event: DragAndDropEvent) {
        val androidEvt = event.toAndroidDragEvent()
        val w = gallerySizePx.width.toFloat().coerceAtLeast(1f)
        val h = gallerySizePx.height.toFloat().coerceAtLeast(1f)
        val x = androidEvt.x
        val y = androidEvt.y
        if (!x.isFinite() || !y.isFinite() || (x == 0f && y == 0f)) return

        val dLeft = x / w
        val dRight = (w - x) / w
        val dTop = y / h
        val dBot = (h - y) / h
        val dir = when {
            dRight <= dLeft && dRight <= dTop && dRight <= dBot -> DropDirection.RIGHT
            dLeft <= dRight && dLeft <= dTop && dLeft <= dBot -> DropDirection.LEFT
            dTop <= dBot -> DropDirection.TOP
            else -> DropDirection.BOTTOM
        }
        val edgeOvershootPx = when (dir) {
            DropDirection.RIGHT -> (x - w).coerceAtLeast(24f * density)
            DropDirection.LEFT -> (-x).coerceAtLeast(24f * density)
            DropDirection.TOP -> (-y).coerceAtLeast(24f * density)
            DropDirection.BOTTOM -> (y - h).coerceAtLeast(24f * density)
        }
        app.volumeManager.updateDragDropHint(dir, (edgeOvershootPx / density).toInt())
    }

    val galleryDropTarget = remember {
        object : DragAndDropTarget {
            override fun onMoved(event: DragAndDropEvent) {
                updateDirectionFromEvent(event)
            }

            override fun onExited(event: DragAndDropEvent) {
                updateDirectionFromEvent(event)
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                val payload = app.volumeManager.state.value.activeDrag ?: return false
                if (payload.kind == DragPayloadKind.GALLERY_PHOTO ||
                    payload.kind == DragPayloadKind.GALLERY_ALBUM
                ) {
                    Log.i("VolDrag", "galleryDropTarget.onDrop -> canceled inside gallery (kind=${payload.kind})")
                    payload.returnedToSource = true
                    app.volumeManager.endDrag(payload.dragId)
                    return true
                }
                return false
            }

            override fun onEnded(event: DragAndDropEvent) {
                val payload = app.volumeManager.state.value.activeDrag ?: return
                if (payload.kind != DragPayloadKind.GALLERY_PHOTO &&
                    payload.kind != DragPayloadKind.GALLERY_ALBUM
                ) {
                    return
                }
                Log.i(
                    "VolDrag",
                    "galleryDropTarget.onEnded kind=${payload.kind} consumed=${payload.dropConsumed} returned=${payload.returnedToSource}"
                )
                app.volumeManager.endDrag(payload.dragId)
                if (!payload.dropConsumed && !payload.returnedToSource) {
                    when (payload.kind) {
                        DragPayloadKind.GALLERY_PHOTO -> {
                            val path = payload.photoPath
                            if (!path.isNullOrBlank()) {
                                app.volumeManager.createPhotoVolume(File(path))
                            }
                        }
                        DragPayloadKind.GALLERY_ALBUM -> {
                            val albId = payload.albumId
                            val albName = payload.albumName ?: "相册"
                            val paths = payload.albumPhotoPaths
                            if (!albId.isNullOrBlank() && paths.isNotEmpty()) {
                                app.volumeManager.createAlbumVolume(
                                    albumId = albId,
                                    albumName = albName,
                                    photos = paths.map { File(it) }
                                )
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    PicoTheme {
        if (!isEngineFullyCompiled) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { gallerySizePx = it },
                contentAlignment = Alignment.Center
            ) {
                ModelSetupDialogOverlay(
                    readyDlcCount = uiState.readyDlcCount,
                    cachedBinCount = uiState.cachedBinCount,
                    missingFiles = pipeline.missingDlcFileNames(),
                    downloadState = downloadState,
                    compileState = compileState,
                    mandatoryMode = true,
                    onSelectChannel = { ch -> pipeline.setModelDownloadChannel(ch) },
                    onRescan = {
                        runCatching {
                            val pickerIntent = Intent(context, PhotoPickerActivity::class.java).apply {
                                putExtra(PhotoPickerActivity.EXTRA_PICK_MODE, PhotoPickerActivity.MODE_DLC_MODELS)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(pickerIntent)
                        }.onFailure {
                            pipeline.refreshAssetsAndFiles()
                            sceneState.showToast("无法打开文件选择器：${it.message}")
                        }
                    },
                    onRequestOneClickDownload = {
                        showDownloadComplianceConfirm = true
                    },
                    onCancelDownload = {
                        pipeline.cancelModelDownload()
                    },
                    onStartCompile = {
                        pipeline.precompileModelsForDevice()
                    },
                    onDismiss = {
                        showDownloadComplianceConfirm = false
                        showModelSetupDialog = false
                    },
                    onShowToast = { msg -> sceneState.showToast(msg) }
                )

                if (showDownloadComplianceConfirm) {
                    ModelDownloadComplianceDialog(
                        channel = downloadState.channel,
                        onCancel = { showDownloadComplianceConfirm = false },
                        onConfirm = {
                            showDownloadComplianceConfirm = false
                            pipeline.startModelDownload(downloadState.channel)
                        }
                    )
                }

                renderParams.toastMessage?.let { toast ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xE6141416))
                            .border(0.8.dp, Color(0x44FFFFFF), RoundedCornerShape(999.dp))
                            .padding(horizontal = 18.dp, vertical = 8.dp)
                    ) {
                        Text(text = toast, fontSize = 12.sp, color = Color.White)
                    }
                }
            }
            return@PicoTheme
        }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { gallerySizePx = it }
                .dragAndDropTarget(
                    shouldStartDragAndDrop = {
                        val kind = app.volumeManager.state.value.activeDrag?.kind
                        kind == DragPayloadKind.GALLERY_PHOTO || kind == DragPayloadKind.GALLERY_ALBUM
                    },
                    target = galleryDropTarget
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left icon-only vertical navigation rail (0=全部, 1=收藏, 2=相册, 3=头盔, 4=手机, 5=设置)
            Column(
                modifier = Modifier
                    .width(62.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(glassBrush)
                    .border(1.dp, glassBorderColor, RoundedCornerShape(28.dp))
                    .padding(vertical = 12.dp, horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                for (tabIdx in 0..5) {
                    val selected = filterTab == tabIdx
                    val iconColor = if (selected) Color(0xFF141210) else Color(0xFFF1ECE6)
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (selected) Color(0xF5FFFFFF) else Color(0x18FFFFFF))
                            .border(
                                width = 0.8.dp,
                                color = if (selected) Color.White else Color(0x26FFFFFF),
                                shape = CircleShape
                            )
                            .clickable {
                                confirmClean = false
                                longPressedPhoto = null
                                isMultiSelectMode = false
                                selectedPhotoPaths = emptySet()
                                confirmMultiAction = null
                                showNewAlbumCreator = false
                                editingAlbumPhotos = false
                                isReorderMode = false
                                selectedReorderIndex = -1
                                isRenamingAlbum = false
                                confirmDeleteAlbum = false
                                sceneState.setGalleryFilterTab(tabIdx)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        when (tabIdx) {
                            0 -> GridVectorIcon(color = iconColor, modifier = Modifier.size(20.dp))
                            1 -> StarVectorIcon(filled = selected, color = if (selected) Color(0xFFD97706) else iconColor, modifier = Modifier.size(21.dp))
                            2 -> AlbumBookVectorIcon(color = iconColor, modifier = Modifier.size(21.dp))
                            3 -> HeadsetVectorIcon(color = iconColor, modifier = Modifier.size(21.dp))
                            4 -> PhoneVectorIcon(color = iconColor, modifier = Modifier.size(21.dp))
                            else -> SettingsGearVectorIcon(color = iconColor, modifier = Modifier.size(21.dp))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Right column: Main pure photo panel + floating PICO-style bottom action bar
            val isPhotoGridTab = filterTab in listOf(0, 1, 3, 4)
            val showBottomActionBar = filterTab != 5 && !(filterTab == 2 && selectedAlbum != null)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
            if (!pipeline.isModelEngineCompiled() && !showModelSetupDialog) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xD92B2110))
                        .border(1.dp, Color(0x99FBBF24), RoundedCornerShape(16.dp))
                        .clickable {
                            showModelSetupDialog = true
                            if (pipeline.isModelEngineReady() && !compileState.isCompiling) {
                                pipeline.precompileModelsForDevice()
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val bannerText = when {
                        !pipeline.isModelEngineReady() ->
                            "请先下载全部 5 个 3D 高斯组件（${uiState.readyDlcCount}/5）并完成首次编译后查看 3D 照片"
                        compileState.isCompiling ->
                            "正在首次编译 3D 引擎（${compileState.completedCount}/5，约 8~10 分钟），完成后即可查看 3D 照片"
                        else ->
                            "3D 引擎尚未完成首次编译（${uiState.cachedBinCount}/5，约 11~12 分钟），请先在主界面编译"
                    }
                    Text(
                        text = bannerText,
                        fontSize = 11.sp,
                        color = Color(0xFFFEF3C7),
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xFFF59E0B))
                            .padding(horizontal = 12.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (compileState.isCompiling) "查看进度" else if (pipeline.isModelEngineReady()) "立即编译" else "去配置",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF141210)
                        )
                    }
                }
            }
            // Main frosted glass gallery panel (100% edge-to-edge full-bleed photo wall on photo tabs)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(26.dp))
                        .background(glassBrush)
                        .then(
                            if (isPhotoGridTab) {
                                Modifier
                            } else {
                                Modifier
                                    .border(1.dp, glassBorderColor, RoundedCornerShape(26.dp))
                                    .padding(horizontal = 18.dp, vertical = 16.dp)
                            }
                        ),
                    verticalArrangement = Arrangement.spacedBy(if (isPhotoGridTab) 0.dp else 12.dp)
                ) {
                if (filterTab == 2 && selectedAlbum != null) {
                    val albumPhotos = selectedAlbum.photoNames.mapNotNull { photosByName[it] }
                    val readyCount = albumPhotos.count { has3DGaussian(it) }
                    val pendingCount = (albumPhotos.size - readyCount).coerceAtLeast(0)
                    val isThisBatchRunning = batchState.isRunning && batchState.albumId == selectedAlbum.id

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f, fill = false)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color(0x28FFFFFF))
                                        .border(0.8.dp, Color(0x32FFFFFF), RoundedCornerShape(999.dp))
                                        .clickable {
                                            sceneState.setOpenedAlbumId(null)
                                            editingAlbumPhotos = false
                                            isReorderMode = false
                                            selectedReorderIndex = -1
                                            isRenamingAlbum = false
                                            confirmDeleteAlbum = false
                                        }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    ChevronVectorIcon(left = true, color = Color.White, modifier = Modifier.size(12.dp))
                                    Text(text = "返回", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Medium)
                                }

                                Text(
                                    text = selectedAlbum.name,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "$readyCount/${albumPhotos.size}",
                                    fontSize = 11.sp,
                                    color = if (readyCount == albumPhotos.size && albumPhotos.isNotEmpty()) {
                                        Color(0xFF4ADE80)
                                    } else {
                                        Color(0xFFD6CFC7)
                                    }
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (albumPhotos.isNotEmpty()) {
                                    val batchLabel = when {
                                        isThisBatchRunning -> "${batchState.completedCount}/${batchState.totalCount}"
                                        pendingCount == 0 -> "✓ 就绪"
                                        else -> "预生成 ($pendingCount)"
                                    }
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(
                                                when {
                                                    isThisBatchRunning -> Color(0xAA0284C7)
                                                    pendingCount == 0 -> Color(0x4010B981)
                                                    else -> Color(0x3638BDF8)
                                                }
                                            )
                                            .border(0.8.dp, Color(0x777DD3FC), RoundedCornerShape(999.dp))
                                            .clickable(enabled = pendingCount > 0 && !batchState.isRunning && !uiState.isRunning) {
                                                if (!pipeline.isModelEngineReady()) {
                                                    showModelSetupDialog = true
                                                    sceneState.showToast("请先导入或下载 3D 高斯重建模型")
                                                } else {
                                                    app.pregenerateAlbum(selectedAlbum.id)
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (pendingCount > 0 || isThisBatchRunning) {
                                            BoltVectorIcon(color = Color(0xFFBAE6FD), modifier = Modifier.size(12.dp))
                                        }
                                        Text(text = batchLabel, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                    }

                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xF5FFFFFF))
                                            .clickable {
                                                editingAlbumPhotos = false
                                                isReorderMode = false
                                                selectedReorderIndex = -1
                                                app.startAlbumSlideshow(selectedAlbum.id)
                                            }
                                            .padding(horizontal = 11.dp, vertical = 5.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        PlayPauseVectorIcon(isPlaying = false, color = Color(0xFF141210), modifier = Modifier.size(11.dp))
                                        Text(text = "播放", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF141210))
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val isCustomBgm = selectedAlbum.bgmTrack.startsWith("custom:")
                                val albumBgm = BgmTrack.fromCode(selectedAlbum.bgmTrack)
                                val isBgmActive = isCustomBgm || albumBgm != BgmTrack.NONE
                                val bgmText = if (isCustomBgm) {
                                    "♪ ${selectedAlbum.bgmLabel.ifBlank { "自定义" }}"
                                } else {
                                    "♪ ${albumBgm.label}"
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (isBgmActive) Color(0x3638BDF8) else Color(0x24FFFFFF))
                                        .border(0.8.dp, Color(0x30FFFFFF), RoundedCornerShape(999.dp))
                                        .clickable {
                                            val nextTrack = if (isCustomBgm) BgmTrack.JP_07 else albumBgm.next()
                                            memoryRepo.setAlbumBgm(selectedAlbum.id, nextTrack.code)
                                        }
                                        .padding(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(text = bgmText, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                }

                                if (albumPhotos.size > 1) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (isReorderMode) Color(0xFFF59E0B) else Color(0x24FFFFFF))
                                            .border(0.8.dp, Color(0x30FFFFFF), RoundedCornerShape(999.dp))
                                            .clickable {
                                                isReorderMode = !isReorderMode
                                                if (isReorderMode) editingAlbumPhotos = false
                                                selectedReorderIndex = -1
                                            }
                                            .padding(horizontal = 9.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            text = if (isReorderMode) "完成" else "排序",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isReorderMode) Color(0xFF141210) else Color.White
                                        )
                                    }
                                }

                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (editingAlbumPhotos) Color(0xFF38BDF8) else Color(0x24FFFFFF))
                                        .border(0.8.dp, Color(0x30FFFFFF), RoundedCornerShape(999.dp))
                                        .clickable {
                                            editingAlbumPhotos = !editingAlbumPhotos
                                            if (editingAlbumPhotos) {
                                                isReorderMode = false
                                                selectedReorderIndex = -1
                                            }
                                        }
                                        .padding(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = if (editingAlbumPhotos) "完成" else "+ 选图",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (editingAlbumPhotos) Color(0xFF141210) else Color.White
                                    )
                                }
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (isRenamingAlbum) Color(0x3838BDF8) else Color(0x24FFFFFF))
                                        .border(0.8.dp, Color(0x30FFFFFF), RoundedCornerShape(999.dp))
                                        .clickable {
                                            confirmDeleteAlbum = false
                                            if (isRenamingAlbum) {
                                                isRenamingAlbum = false
                                            } else {
                                                renameAlbumInput = selectedAlbum.name
                                                isRenamingAlbum = true
                                            }
                                        }
                                        .padding(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(text = "重命名", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                }

                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (confirmDeleteAlbum) Color(0xCCDC2626) else Color(0x28EF4444))
                                        .border(0.8.dp, Color(0x55F87171), RoundedCornerShape(999.dp))
                                        .clickable {
                                            if (!confirmDeleteAlbum) {
                                                isRenamingAlbum = false
                                                confirmDeleteAlbum = true
                                            } else {
                                                val delId = selectedAlbum.id
                                                confirmDeleteAlbum = false
                                                sceneState.setOpenedAlbumId(null)
                                                editingAlbumPhotos = false
                                                isReorderMode = false
                                                selectedReorderIndex = -1
                                                memoryRepo.deleteAlbum(delId)
                                            }
                                        }
                                        .padding(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = if (confirmDeleteAlbum) "确认删?" else "删除",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (confirmDeleteAlbum) Color.White else Color(0xFFFCA5A5)
                                    )
                                }
                            }
                        }
                    }
                } else if (filterTab == 5) {
                    // Clean title-only header for Settings tab
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "设置",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }

                // Body area
                when {
                    filterTab == 5 -> {
                        // Settings tab
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SettingRowCard(
                                title = "手机无线传图服务",
                                subtitle = if (transferState.isRunning && transferState.localIp.isNotBlank()) {
                                    "http://${transferState.localIp}:${transferState.port} · 已接收 ${transferState.receivedCount} 次"
                                } else {
                                    "服务初始化中..."
                                }
                            )

                            val companionApkUrl = "https://wwbrs.lanzoub.com/igUJT4jrqzfc"
                            val companionApkPwd = "gn4s"
                            SettingRowCard(
                                title = "下载手机伴侣 App（Android APK）",
                                subtitle = "$companionApkUrl（提取码：$companionApkPwd）\n同 Wi-Fi 一键批量传图到头盔（约 10 MB）",
                                actionLabel = "复制链接",
                                onAction = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("companion_apk_url", companionApkUrl))
                                    sceneState.showToast("已复制手机伴侣链接（提取码：$companionApkPwd），在手机浏览器打开即可安装")
                                }
                            )

                            SettingRowCard(
                                title = "导入头盔本地图片",
                                subtitle = "从系统相册选取照片添加到空间图库",
                                actionLabel = "导入",
                                onAction = {
                                    runCatching {
                                        val intent = Intent(context, PhotoPickerActivity::class.java).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    }
                                }
                            )

                            SettingRowCard(
                                title = "清理未收藏 3D 缓存",
                                subtitle = "当前已保存 ${uiState.plyFiles.size} 个 3D 高斯模型，收藏项会被保留",
                                actionLabel = if (confirmClean) "确认清理?" else "清理",
                                danger = confirmClean,
                                onAction = {
                                    if (!confirmClean) {
                                        confirmClean = true
                                    } else {
                                        confirmClean = false
                                        val removed = pipeline.clearUnfavoritedSavedPlyCaches(favoritePhotos)
                                        val activePly = renderParams.activePlyPath
                                        if (!activePly.isNullOrBlank() && !File(activePly).exists()) {
                                            sceneState.clearActivePly()
                                        }
                                        sceneState.showToast("已清理 $removed 项未收藏 3D 缓存")
                                    }
                                }
                            )

                            SettingRowCard(
                                title = "端侧高斯重建引擎",
                                subtitle = when {
                                    pipeline.isModelEngineCompiled() ->
                                        "QNN HTP ${uiState.htpArch} · 引擎就绪 ${uiState.cachedBinCount}/5 · 点击管理或重新校验"
                                    uiState.modelWasRemoved ->
                                        "检测到 3D 高斯模型文件已被删除 (${uiState.readyDlcCount}/5)，当前可查看 2D 及已生成 3D 照片"
                                    else ->
                                        "未安装 3D 高斯组件 (${uiState.readyDlcCount}/5) · 当前以 2D 展示照片，获取后可实时转 3D"
                                },
                                actionLabel = if (pipeline.isModelEngineReady()) "模型管理" else "立即获取",
                                onAction = { showModelSetupDialog = true }
                            )

                            SettingRowCard(
                                title = "新手使用引导",
                                subtitle = "查看 2D 转 3D、沉浸手势与桌面立体相框的操作指南",
                                actionLabel = "重新查看",
                                onAction = {
                                    onboardingInitialPage = 0
                                    showOnboardingGuide = true
                                }
                            )

                            Text(
                                text = "内置音乐素材授权：PeriTune (CC-BY 4.0) · 甘茶の音楽工房",
                                fontSize = 10.sp,
                                color = Color(0x80FFFFFF),
                                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp, start = 4.dp)
                            )
                        }
                    }

                    filterTab == 2 && selectedAlbum == null -> {
                        if (albums.isEmpty()) {
                            GalleryEmptyStateCard(
                                title = "还没有创建空间相册",
                                subtitle = "可以将精选照片编排为相册，搭配背景音乐与语音回忆播放",
                                actionLabel = "新建相册",
                                onAction = { showNewAlbumCreator = true },
                                modifier = Modifier.weight(1f).fillMaxWidth()
                            )
                        } else {
                        val bookThemes = remember {
                            listOf(
                                Triple(Color(0xFF232120), Color(0xFF171514), Color(0xFFE7C882)),
                                Triple(Color(0xFF1D243B), Color(0xFF111626), Color(0xFFBAE6FD)),
                                Triple(Color(0xFF3A2D24), Color(0xFF261C16), Color(0xFFFDE68A)),
                                Triple(Color(0xFF352328), Color(0xFF231519), Color(0xFFFBCFE8)),
                                Triple(Color(0xFF1D2B28), Color(0xFF121C1A), Color(0xFFA7F3D0))
                            )
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            itemsIndexed(albums, key = { _, alb -> alb.id }) { albIdx, album ->
                                val albumPhotos = album.photoNames.mapNotNull { photosByName[it] }
                                val coverPhoto = albumPhotos.firstOrNull()
                                val coverKey = coverPhoto?.let { "${it.absolutePath}:${it.lastModified()}" }
                                val coverThumb = coverKey?.let { thumbMap[it] }
                                val readyCount = albumPhotos.count { has3DGaussian(it) }
                                val isBatchThis = batchState.isRunning && batchState.albumId == album.id
                                val (coverColor, spineColor, foilColor) = bookThemes[albIdx % bookThemes.size]
                                val bookShape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 10.dp, bottomEnd = 10.dp)
                                val albumThumbBmp = coverThumb?.bitmap

                                val openAlbumAction = {
                                    sceneState.setOpenedAlbumId(album.id)
                                    editingAlbumPhotos = false
                                    isReorderMode = false
                                    selectedReorderIndex = -1
                                    isRenamingAlbum = false
                                    confirmDeleteAlbum = false
                                }

                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (!isMultiSelectMode && albumPhotos.isNotEmpty()) {
                                                Modifier.dragAndDropSource(
                                                    drawDragDecoration = {
                                                        drawAspectFitDragShadow(
                                                            image = albumThumbBmp?.asImageBitmap(),
                                                            fallbackColor = coverColor
                                                        )
                                                    },
                                                    block = {
                                                        detectTapGestures(
                                                            onTap = { openAlbumAction() },
                                                            onLongPress = {
                                                                Log.i("VolDrag", "AlbumCard startTransfer: ${album.name}")
                                                                val payload = app.volumeManager.beginDrag(
                                                                    kind = DragPayloadKind.GALLERY_ALBUM,
                                                                    albumId = album.id,
                                                                    albumName = album.name,
                                                                    albumPhotoPaths = albumPhotos.map { it.absolutePath }
                                                                )
                                                                startTransfer(
                                                                    DragAndDropTransferData(
                                                                        clipData = ClipData.newPlainText("album_volume", album.name),
                                                                        localState = payload,
                                                                        flags = View.DRAG_FLAG_GLOBAL
                                                                    )
                                                                )
                                                            }
                                                        )
                                                    }
                                                )
                                            } else {
                                                Modifier.clickable { openAlbumAction() }
                                            }
                                        ),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(0.82f)
                                            .clip(bookShape)
                                            .background(coverColor)
                                            .border(1.dp, foilColor.copy(alpha = 0.42f), bookShape)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .width(11.dp)
                                                .fillMaxHeight()
                                                .background(Brush.horizontalGradient(listOf(spineColor, coverColor, Color(0x28FFFFFF))))
                                        )
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxHeight()
                                                .padding(6.dp)
                                                .clip(RoundedCornerShape(5.dp))
                                                .background(Color(0x26000000))
                                        ) {
                                            val bmp = coverThumb?.bitmap
                                            if (bmp != null && !bmp.isRecycled) {
                                                Image(
                                                    bitmap = bmp.asImageBitmap(),
                                                    contentDescription = null,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .background(
                                                        Brush.verticalGradient(
                                                            listOf(Color(0x980D0B0A), Color(0x14000000), Color(0xA80D0B0A))
                                                        )
                                                    )
                                            )
                                            Text(
                                                text = album.name,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = foilColor,
                                                textAlign = TextAlign.Center,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier
                                                    .align(Alignment.TopCenter)
                                                    .padding(6.dp)
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomEnd)
                                                    .padding(5.dp)
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(Color(0x9E141210))
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = if (isBatchThis) {
                                                        "${batchState.completedCount}/${batchState.totalCount}"
                                                    } else {
                                                        "$readyCount/${albumPhotos.size}"
                                                    },
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = if (readyCount == albumPhotos.size && albumPhotos.isNotEmpty()) {
                                                        Color(0xFF4ADE80)
                                                    } else {
                                                        Color(0xFFF5F2ED)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = album.name,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        }
                    }

                    filterTab == 2 && selectedAlbum != null -> {
                        val albumPhotos = selectedAlbum.photoNames.mapNotNull { photosByName[it] }
                        val activeReorder = isReorderMode && !editingAlbumPhotos && albumPhotos.isNotEmpty()
                        val displayPhotos = if (editingAlbumPhotos) uiState.photos else albumPhotos
                        val currentOrderNames = albumPhotos.map { it.name }

                        if (isRenamingAlbum) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0x661E293B))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color(0x33000000))
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    if (renameAlbumInput.isEmpty()) {
                                        Text(text = "输入新相册名称...", fontSize = 11.sp, color = Color(0xFF94A3B8))
                                    }
                                    BasicTextField(
                                        value = renameAlbumInput,
                                        onValueChange = { renameAlbumInput = it },
                                        singleLine = true,
                                        textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                                        cursorBrush = SolidColor(Color(0xFF38BDF8)),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                ReorderActionChip("保存", accent = true) {
                                    val nextName = renameAlbumInput.trim()
                                    if (nextName.isNotBlank()) memoryRepo.renameAlbum(selectedAlbum.id, nextName)
                                    isRenamingAlbum = false
                                }
                                ReorderActionChip("取消") { isRenamingAlbum = false }
                            }
                        }

                        if (activeReorder) {
                            val selIdx = selectedReorderIndex
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0x661E293B))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (selIdx in currentOrderNames.indices) "已选第 ${selIdx + 1} 张" else "点两张照片互换顺序",
                                    fontSize = 10.sp,
                                    color = Color(0xFFFDE68A)
                                )
                                if (selIdx in currentOrderNames.indices) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (selIdx > 0) {
                                            ReorderActionChip("←") {
                                                val nextList = currentOrderNames.toMutableList()
                                                val moved = nextList.removeAt(selIdx)
                                                nextList.add(selIdx - 1, moved)
                                                memoryRepo.reorderAlbumPhotos(selectedAlbum.id, nextList)
                                                selectedReorderIndex = selIdx - 1
                                            }
                                        }
                                        if (selIdx < currentOrderNames.lastIndex) {
                                            ReorderActionChip("→") {
                                                val nextList = currentOrderNames.toMutableList()
                                                val moved = nextList.removeAt(selIdx)
                                                nextList.add(selIdx + 1, moved)
                                                memoryRepo.reorderAlbumPhotos(selectedAlbum.id, nextList)
                                                selectedReorderIndex = selIdx + 1
                                            }
                                        }
                                        ReorderActionChip("移出", danger = true) {
                                            memoryRepo.setPhotoInAlbum(selectedAlbum.id, currentOrderNames[selIdx], false)
                                            selectedReorderIndex = -1
                                        }
                                    }
                                }
                            }
                        }

                        if (displayPhotos.isEmpty()) {
                            GalleryEmptyStateCard(
                                title = if (editingAlbumPhotos) "图库中暂无可添加的照片" else "当前相册还是空的",
                                subtitle = if (editingAlbumPhotos) {
                                    "请先从头盔本地相册导入照片，或使用手机无线传图"
                                } else {
                                    "点击下方「添加照片」挑选图片编排进此相册"
                                },
                                actionLabel = if (editingAlbumPhotos) "导入本地图片" else "添加照片",
                                onAction = {
                                    if (editingAlbumPhotos) {
                                        runCatching {
                                            val intent = Intent(context, PhotoPickerActivity::class.java).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            context.startActivity(intent)
                                        }
                                    } else {
                                        editingAlbumPhotos = true
                                    }
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth()
                            )
                        } else {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(5),
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = PaddingValues(bottom = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(1.dp),
                                verticalArrangement = Arrangement.spacedBy(1.dp)
                            ) {
                                itemsIndexed(displayPhotos, key = { _, p -> p.absolutePath }) { idx, photo ->
                                    val isInAlbum = photo.name in selectedAlbum.photoNames
                                    val isFav = photo.name in favoritePhotos
                                    val hasSaved = has3DGaussian(photo)
                                    val hasCustom = memories[photo.name]?.hasAnyCustom == true
                                    val isActive = renderParams.activePhotoPath == photo.absolutePath
                                    val isReorderSelected = activeReorder && selectedReorderIndex == idx
                                    val thumb = thumbMap["${photo.absolutePath}:${photo.lastModified()}"]

                                    GalleryPhotoTile(
                                        bitmap = thumb?.bitmap,
                                        isActive = isActive || (editingAlbumPhotos && isInAlbum),
                                        isReorderSelected = isReorderSelected,
                                        reorderIndex = if (activeReorder) idx + 1 else null,
                                        editSelected = if (editingAlbumPhotos) isInAlbum else null,
                                        isFav = isFav,
                                        has3D = hasSaved,
                                        hasCustom = hasCustom,
                                        generatingPercent = if (genProgress.photoPath == photo.absolutePath && genProgress.percent > 0) genProgress.percent else null,
                                        isQueued = renderParams.queuedPhotoPath == photo.absolutePath && uiState.isRunning,
                                        onToggleFav = { sceneState.toggleFavorite(photo.name) },
                                        onClick = {
                                            if (editingAlbumPhotos) {
                                                memoryRepo.setPhotoInAlbum(selectedAlbum.id, photo.name, !isInAlbum)
                                            } else if (activeReorder) {
                                                val curSel = selectedReorderIndex
                                                if (curSel !in currentOrderNames.indices) {
                                                    selectedReorderIndex = idx
                                                } else if (curSel == idx) {
                                                    selectedReorderIndex = -1
                                                } else {
                                                    val swapped = currentOrderNames.toMutableList()
                                                    val tmp = swapped[curSel]
                                                    swapped[curSel] = swapped[idx]
                                                    swapped[idx] = tmp
                                                    memoryRepo.reorderAlbumPhotos(selectedAlbum.id, swapped)
                                                    selectedReorderIndex = -1
                                                }
                                            } else {
                                                onSelectPhoto(photo, selectedAlbum.id)
                                            }
                                        },
                                        onLongClick = {
                                            if (!editingAlbumPhotos && !activeReorder) {
                                                val isPhone = photo.name in phonePhotos
                                                if (hasSaved || isPhone) {
                                                    longPressedPhoto = photo
                                                }
                                            }
                                        },
                                        dragPayloadProvider = if (!editingAlbumPhotos && !activeReorder && !isMultiSelectMode) {
                                            {
                                                val payload = app.volumeManager.beginDrag(
                                                    kind = DragPayloadKind.GALLERY_PHOTO,
                                                    photoPath = photo.absolutePath
                                                )
                                                DragAndDropTransferData(
                                                    clipData = ClipData.newPlainText("photo_volume", photo.name),
                                                    localState = payload,
                                                    flags = View.DRAG_FLAG_GLOBAL
                                                )
                                            }
                                        } else {
                                            null
                                        }
                                    )
                                }
                            }
                        }
                    }

                    filteredPhotos.isEmpty() -> {
                        val transferHint = if (transferState.isRunning && transferState.localIp.isNotBlank()) {
                            "http://${transferState.localIp}:${transferState.port}"
                        } else {
                            "局域网传图服务初始化中..."
                        }
                        val openLocalPicker: () -> Unit = {
                            runCatching {
                                val intent = Intent(context, PhotoPickerActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }
                        }
                        val (emptyTitle, emptySub, emptyAction, onEmptyAction) = when {
                            only3D && !pipeline.isModelEngineReady() -> Quadruple<String, String, String?, (() -> Unit)?>(
                                "暂无已生成的 3D 照片",
                                if (uiState.modelWasRemoved) {
                                    "检测到 3D 高斯模型文件已移除，重新下载后可继续生成新 3D 照片"
                                } else {
                                    "当前未安装 3D 高斯组件（仍可切换至全部照片浏览 2D）"
                                },
                                "获取 3D 组件",
                                { showModelSetupDialog = true }
                            )
                            only3D -> Quadruple<String, String, String?, (() -> Unit)?>(
                                "暂无已生成的 3D 照片",
                                "点击任意 2D 照片即可实时生成并保存为 3D 高斯",
                                "查看全部照片",
                                { sceneState.toggleGalleryOnly3D() }
                            )
                            filterTab == 1 -> Quadruple<String, String, String?, (() -> Unit)?>(
                                "暂无收藏照片",
                                "观看照片时展开底部控制条，点击星标即可收藏到这里",
                                null,
                                null
                            )
                            filterTab == 3 -> Quadruple<String, String, String?, (() -> Unit)?>(
                                "头盔图库暂无照片",
                                "可点击右上角或下方按钮，从头盔系统相册导入本地照片",
                                "导入本地图片",
                                openLocalPicker
                            )
                            filterTab == 4 -> Quadruple<String, String, String?, (() -> Unit)?>(
                                "暂未收到手机传图",
                                "同一 Wi-Fi 下打开手机端伴侣应用或浏览器访问：$transferHint",
                                null,
                                null
                            )
                            else -> Quadruple<String, String, String?, (() -> Unit)?>(
                                "空间图库还是空的",
                                "可从头盔本地相册导入照片，或用手机无线传图到：$transferHint",
                                "导入头盔图片",
                                openLocalPicker
                            )
                        }
                        GalleryEmptyStateCard(
                            title = emptyTitle,
                            subtitle = emptySub,
                            actionLabel = emptyAction,
                            onAction = onEmptyAction,
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        )
                    }

                    else -> {
                        // Full-bleed main photo grid (multi-select actions live in the bottom action bar)
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(5),
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(0.dp),
                            horizontalArrangement = Arrangement.spacedBy(1.dp),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            items(filteredPhotos, key = { it.absolutePath }) { photo ->
                                val isFav = photo.name in favoritePhotos
                                val hasSaved = has3DGaussian(photo)
                                val hasCustom = memories[photo.name]?.hasAnyCustom == true
                                val isActive = renderParams.activePhotoPath == photo.absolutePath
                                val isSelectedMulti = isMultiSelectMode && (photo.absolutePath in selectedPhotoPaths)
                                val thumb = thumbMap["${photo.absolutePath}:${photo.lastModified()}"]

                                GalleryPhotoTile(
                                    bitmap = thumb?.bitmap,
                                    isActive = isActive || isSelectedMulti,
                                    isReorderSelected = false,
                                    reorderIndex = null,
                                    editSelected = if (isMultiSelectMode) isSelectedMulti else null,
                                    isFav = isFav,
                                    has3D = hasSaved,
                                    hasCustom = hasCustom,
                                    generatingPercent = if (genProgress.photoPath == photo.absolutePath && genProgress.percent > 0) genProgress.percent else null,
                                    isQueued = renderParams.queuedPhotoPath == photo.absolutePath && uiState.isRunning,
                                    onToggleFav = { sceneState.toggleFavorite(photo.name) },
                                    onClick = {
                                        if (isMultiSelectMode) {
                                            confirmMultiAction = null
                                            selectedPhotoPaths = if (isSelectedMulti) {
                                                selectedPhotoPaths - photo.absolutePath
                                            } else {
                                                selectedPhotoPaths + photo.absolutePath
                                            }
                                        } else {
                                            onSelectPhoto(photo, null)
                                        }
                                    },
                                    dragPayloadProvider = if (!isMultiSelectMode) {
                                        {
                                            val payload = app.volumeManager.beginDrag(
                                                kind = DragPayloadKind.GALLERY_PHOTO,
                                                photoPath = photo.absolutePath
                                            )
                                            DragAndDropTransferData(
                                                clipData = ClipData.newPlainText("photo_volume", photo.name),
                                                localState = payload,
                                                flags = View.DRAG_FLAG_GLOBAL
                                            )
                                        }
                                    } else {
                                        null
                                    }
                                )
                            }
                        }
                    }
                }
                }

                // Centered confirmation dialog for long-press: clear 3D Gaussian (keep photo) or delete phone-tab photo
                longPressedPhoto?.let { target ->
                    val targetHas3D = has3DGaussian(target)
                    val targetIsPhone = target.name in phonePhotos
                    val dialogTitle = if (targetHas3D) "清理 3D 高斯" else "删除手机图片"
                    val dialogMessage = when {
                        targetHas3D && targetIsPhone ->
                            "清理「${target.name}」的 3D 高斯数据将保留原图；此图位于手机栏，也可选择删除图片。"
                        targetHas3D ->
                            "确定清理「${target.name}」的 3D 高斯数据吗？原图将保留，不会删除图片。"
                        else ->
                            "确定删除手机栏中的「${target.name}」吗？此操作不可撤销。"
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(26.dp))
                            .background(Color(0x99090807))
                            .clickable { longPressedPhoto = null },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .width(340.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(Color(0xF01C1917))
                                .border(1.dp, Color(0x48FFFFFF), RoundedCornerShape(22.dp))
                                .clickable { /* consume backdrop click */ }
                                .padding(horizontal = 20.dp, vertical = 18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text(
                                text = dialogTitle,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = dialogMessage,
                                fontSize = 12.sp,
                                color = Color(0xFFD6CFC7),
                                textAlign = TextAlign.Center
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color(0x28FFFFFF))
                                        .border(0.8.dp, Color(0x38FFFFFF), RoundedCornerShape(999.dp))
                                        .clickable { longPressedPhoto = null }
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "取消",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White
                                    )
                                }

                                if (targetHas3D) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xFF0284C7))
                                            .border(0.8.dp, Color(0xFF7DD3FC), RoundedCornerShape(999.dp))
                                            .clickable {
                                                app.clearPhotoGaussian(target)
                                                longPressedPhoto = null
                                            }
                                            .padding(horizontal = 16.dp, vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "清除立体数据",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                }

                                if (targetIsPhone) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xCCDC2626))
                                            .border(0.8.dp, Color(0x88FCA5A5), RoundedCornerShape(999.dp))
                                            .clickable {
                                                app.deleteUserPhoto(target)
                                                longPressedPhoto = null
                                            }
                                            .padding(horizontal = 14.dp, vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "删除照片",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (showOnboardingGuide) {
                    OnboardingGuideOverlay(
                        initialPage = onboardingInitialPage,
                        readyDlcCount = uiState.readyDlcCount,
                        isModelReady = pipeline.isModelEngineReady(),
                        onOpenModelDownload = {
                            sceneState.markOnboardingGuideSeen()
                            showOnboardingGuide = false
                            showModelSetupDialog = true
                        },
                        onFinish = {
                            sceneState.markOnboardingGuideSeen()
                            showOnboardingGuide = false
                        }
                    )
                }

                if (showModelSetupDialog) {
                    ModelSetupDialogOverlay(
                        readyDlcCount = uiState.readyDlcCount,
                        cachedBinCount = uiState.cachedBinCount,
                        missingFiles = pipeline.missingDlcFileNames(),
                        downloadState = downloadState,
                        compileState = compileState,
                        onSelectChannel = { ch -> pipeline.setModelDownloadChannel(ch) },
                        onRescan = {
                            runCatching {
                                val pickerIntent = Intent(context, PhotoPickerActivity::class.java).apply {
                                    putExtra(PhotoPickerActivity.EXTRA_PICK_MODE, PhotoPickerActivity.MODE_DLC_MODELS)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(pickerIntent)
                            }.onFailure {
                                pipeline.refreshAssetsAndFiles()
                                sceneState.showToast("无法打开文件选择器：${it.message}")
                            }
                        },
                        onRequestOneClickDownload = {
                            showDownloadComplianceConfirm = true
                        },
                        onCancelDownload = {
                            pipeline.cancelModelDownload()
                        },
                        onStartCompile = {
                            pipeline.precompileModelsForDevice()
                        },
                        onDismiss = {
                            showDownloadComplianceConfirm = false
                            showModelSetupDialog = false
                        },
                        onShowToast = { msg -> sceneState.showToast(msg) }
                    )
                }

                if (showDownloadComplianceConfirm) {
                    ModelDownloadComplianceDialog(
                        channel = downloadState.channel,
                        onCancel = { showDownloadComplianceConfirm = false },
                        onConfirm = {
                            showDownloadComplianceConfirm = false
                            pipeline.startModelDownload(downloadState.channel)
                        }
                    )
                }

                renderParams.toastMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp, start = 24.dp, end = 24.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xE8141210))
                            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(999.dp))
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = msg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            if (showBottomActionBar) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(glassBrush)
                        .border(1.dp, glassBorderColor, RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isPhotoGridTab && isMultiSelectMode) {
                        // Multi-select editing toolbar in bottom action bar
                        val selectedFiles = filteredPhotos.filter { it.absolutePath in selectedPhotoPaths }
                        val allSelected = filteredPhotos.isNotEmpty() && selectedFiles.size == filteredPhotos.size
                        val pendingCount = selectedFiles.count { !has3DGaussian(it) }
                        val selectedHas3D = selectedFiles.any { has3DGaussian(it) }

                        Text(
                            text = "已选 ${selectedFiles.size} 张",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            modifier = Modifier.padding(start = 4.dp)
                        )

                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x30FFFFFF))
                                .border(0.8.dp, Color(0x44FFFFFF), RoundedCornerShape(999.dp))
                                .clickable {
                                    confirmMultiAction = null
                                    selectedPhotoPaths = if (allSelected) {
                                        emptySet()
                                    } else {
                                        filteredPhotos.map { it.absolutePath }.toSet()
                                    }
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (allSelected) "清空" else "全选",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White
                            )
                        }

                        if (!only3D && pendingCount > 0) {
                            val canGen = !batchState.isRunning && !uiState.isRunning
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (canGen) Color(0xFF0284C7) else Color(0x2EFFFFFF))
                                    .border(
                                        0.8.dp,
                                        if (canGen) Color(0xFF7DD3FC) else Color(0x38FFFFFF),
                                        RoundedCornerShape(999.dp)
                                    )
                                    .clickable(enabled = canGen) {
                                        if (!pipeline.isModelEngineReady()) {
                                            showModelSetupDialog = true
                                            sceneState.showToast("请先获取 3D 高斯组件后再批量生成")
                                        } else {
                                            app.batchGeneratePhotos(selectedFiles)
                                            confirmMultiAction = null
                                            isMultiSelectMode = false
                                            selectedPhotoPaths = emptySet()
                                        }
                                    }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "生成 3D ($pendingCount)",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (canGen) Color.White else Color(0x80FFFFFF)
                                )
                            }
                        }

                        val isConfirmClear = confirmMultiAction == "clear_3d"
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    when {
                                        !selectedHas3D -> Color(0x28FFFFFF)
                                        isConfirmClear -> Color(0xFFB45309)
                                        else -> Color(0xFFD97706)
                                    }
                                )
                                .border(
                                    0.8.dp,
                                    when {
                                        !selectedHas3D -> Color(0x33FFFFFF)
                                        isConfirmClear -> Color(0xFFFDE68A)
                                        else -> Color(0xFFFBBF24)
                                    },
                                    RoundedCornerShape(999.dp)
                                )
                                .clickable(enabled = selectedHas3D) {
                                    if (!isConfirmClear) {
                                        confirmMultiAction = "clear_3d"
                                    } else {
                                        app.batchClearPhotoGaussians(selectedFiles)
                                        confirmMultiAction = null
                                        isMultiSelectMode = false
                                        selectedPhotoPaths = emptySet()
                                    }
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (isConfirmClear) "确认清除?" else "清除立体数据",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (!selectedHas3D) Color(0x70FFFFFF) else Color.White
                            )
                        }

                        val isConfirmDel = confirmMultiAction == "delete"
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    when {
                                        selectedFiles.isEmpty() -> Color(0x28FFFFFF)
                                        isConfirmDel -> Color(0xFF991B1B)
                                        else -> Color(0xFFDC2626)
                                    }
                                )
                                .border(
                                    0.8.dp,
                                    if (selectedFiles.isEmpty()) Color(0x33FFFFFF) else Color(0xFFFCA5A5),
                                    RoundedCornerShape(999.dp)
                                )
                                .clickable(enabled = selectedFiles.isNotEmpty()) {
                                    if (!isConfirmDel) {
                                        confirmMultiAction = "delete"
                                    } else {
                                        app.batchDeletePhotos(selectedFiles)
                                        confirmMultiAction = null
                                        isMultiSelectMode = false
                                        selectedPhotoPaths = emptySet()
                                    }
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (isConfirmDel) "确认删除?" else "删除照片",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selectedFiles.isEmpty()) Color(0x70FFFFFF) else Color.White
                            )
                        }

                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xF5FFFFFF))
                                .border(0.8.dp, Color.White, RoundedCornerShape(999.dp))
                                .clickable {
                                    longPressedPhoto = null
                                    confirmMultiAction = null
                                    isMultiSelectMode = false
                                    selectedPhotoPaths = emptySet()
                                }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "取消",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF141210)
                            )
                        }
                    } else if (filterTab == 2 && selectedAlbum == null && showNewAlbumCreator) {
                        // New album creator in bottom action bar with Cancel button
                        Box(
                            modifier = Modifier
                                .width(180.dp)
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x44000000))
                                .border(0.9.dp, Color(0x44FFFFFF), RoundedCornerShape(999.dp))
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (newAlbumName.isEmpty()) {
                                Text(text = "相册名称", fontSize = 12.sp, color = Color(0xFF94A3B8))
                            }
                            BasicTextField(
                                value = newAlbumName,
                                onValueChange = { newAlbumName = it },
                                singleLine = true,
                                textStyle = TextStyle(color = Color.White, fontSize = 12.sp),
                                cursorBrush = SolidColor(Color(0xFF38BDF8)),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        listOf("宝宝", "家庭", "纪念").forEach { preset ->
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x2CFFFFFF))
                                    .border(0.8.dp, Color(0x3CFFFFFF), RoundedCornerShape(999.dp))
                                    .clickable {
                                        val created = memoryRepo.createAlbum(preset)
                                        sceneState.setOpenedAlbumId(created.id)
                                        editingAlbumPhotos = true
                                        showNewAlbumCreator = false
                                        newAlbumName = ""
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(text = preset, fontSize = 11.sp, color = Color(0xFFF1F5F9))
                            }
                        }

                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x2CFFFFFF))
                                .border(0.8.dp, Color(0x44FFFFFF), RoundedCornerShape(999.dp))
                                .clickable {
                                    showNewAlbumCreator = false
                                    newAlbumName = ""
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(text = "取消", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        }

                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xF5FFFFFF))
                                .clickable {
                                    val targetName = newAlbumName.trim().ifBlank { "我的相册" }
                                    val created = memoryRepo.createAlbum(targetName)
                                    sceneState.setOpenedAlbumId(created.id)
                                    editingAlbumPhotos = true
                                    showNewAlbumCreator = false
                                    newAlbumName = ""
                                }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(text = "创建", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                        }
                    } else {
                        val bottomCountLabel = if (filterTab == 2) "${albums.size} 本" else "${filteredPhotos.size} 张"
                        Text(
                            text = bottomCountLabel,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFFD6CFC7),
                            modifier = Modifier.padding(start = 4.dp, end = 2.dp)
                        )

                        Row(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x2EFFFFFF))
                                .border(0.8.dp, Color(0x40FFFFFF), RoundedCornerShape(999.dp))
                                .clickable {
                                    sceneState.enterSpatialCaptureMode()
                                }
                                .padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CameraVectorIcon(color = Color.White, modifier = Modifier.size(14.dp))
                            Text(text = "空间拍照", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        }

                        if (filterTab == 0 || filterTab == 3) {
                            Row(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x2EFFFFFF))
                                    .border(0.8.dp, Color(0x40FFFFFF), RoundedCornerShape(999.dp))
                                    .clickable {
                                        runCatching {
                                            val intent = Intent(context, PhotoPickerActivity::class.java).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            context.startActivity(intent)
                                        }
                                    }
                                    .padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                PlusVectorIcon(color = Color.White, modifier = Modifier.size(13.dp))
                                Text(text = "导入照片", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            }
                        }

                        if (filterTab == 2 && selectedAlbum == null) {
                            Row(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x2EFFFFFF))
                                    .border(0.8.dp, Color(0x40FFFFFF), RoundedCornerShape(999.dp))
                                    .clickable { showNewAlbumCreator = true }
                                    .padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                PlusVectorIcon(color = Color.White, modifier = Modifier.size(13.dp))
                                Text(text = "新建相册", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            }
                        }

                        if (isPhotoGridTab) {
                            Row(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (only3D) Color(0xAA0284C7) else Color(0x26FFFFFF))
                                    .border(
                                        width = 0.8.dp,
                                        color = if (only3D) Color(0xFF7DD3FC) else Color(0x32FFFFFF),
                                        shape = RoundedCornerShape(999.dp)
                                    )
                                    .clickable {
                                        isMultiSelectMode = false
                                        selectedPhotoPaths = emptySet()
                                        confirmMultiAction = null
                                        sceneState.toggleGalleryOnly3D()
                                    }
                                    .padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Cube3DVectorIcon(
                                    color = if (only3D) Color.White else Color(0xFF7DD3FC),
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "仅看 3D",
                                    fontSize = 12.sp,
                                    fontWeight = if (only3D) FontWeight.Bold else FontWeight.SemiBold,
                                    color = Color.White
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x26FFFFFF))
                                    .border(
                                        width = 0.8.dp,
                                        color = Color(0x32FFFFFF),
                                        shape = RoundedCornerShape(999.dp)
                                    )
                                    .clickable {
                                        longPressedPhoto = null
                                        confirmMultiAction = null
                                        isMultiSelectMode = true
                                        selectedPhotoPaths = emptySet()
                                    }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "选择",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White
                                )
                            }

                            if (volumeState.usedPhotoSlots > 0) {
                                Box(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color(0x360284C7))
                                        .border(
                                            width = 0.8.dp,
                                            color = Color(0x8838BDF8),
                                            shape = RoundedCornerShape(999.dp)
                                        )
                                        .padding(horizontal = 10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "桌面 ${volumeState.usedPhotoSlots}/${SpatialVolumeManager.MAX_TOTAL_VOLUME_PHOTOS}",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFE0F2FE)
                                    )
                                }
                            }
                        }

                        if (!pipeline.isModelEngineReady()) {
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (uiState.modelWasRemoved) Color(0x44EF4444) else Color(0x36F59E0B))
                                    .border(
                                        width = 0.8.dp,
                                        color = if (uiState.modelWasRemoved) Color(0x88FCA5A5) else Color(0x88FBBF24),
                                        shape = RoundedCornerShape(999.dp)
                                    )
                                    .clickable { showModelSetupDialog = true }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (uiState.modelWasRemoved) {
                                        "引擎缺失 · 去获取"
                                    } else {
                                        "获取立体引擎 (${uiState.readyDlcCount}/5)"
                                    },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (uiState.modelWasRemoved) Color(0xFFFECACA) else Color(0xFFFDE68A)
                                )
                            }
                        }

                        if (batchState.isRunning) {
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0xAA0284C7))
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${batchState.completedCount}/${batchState.totalCount}",
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryPhotoTile(
    bitmap: android.graphics.Bitmap?,
    isActive: Boolean,
    isReorderSelected: Boolean,
    reorderIndex: Int?,
    editSelected: Boolean?,
    isFav: Boolean,
    has3D: Boolean,
    hasCustom: Boolean,
    generatingPercent: Int? = null,
    isQueued: Boolean = false,
    onToggleFav: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    dragPayloadProvider: (() -> DragAndDropTransferData)? = null
) {
    val gestureModifier = if (dragPayloadProvider != null) {
        Modifier.dragAndDropSource(
            drawDragDecoration = {
                drawAspectFitDragShadow(
                    image = bitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
                )
            },
            block = {
                detectTapGestures(
                    onTap = { onClick() },
                    onLongPress = {
                        Log.i("VolDrag", "GalleryPhotoTile startTransfer")
                        startTransfer(dragPayloadProvider())
                    }
                )
            }
        )
    } else {
        Modifier.combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick
        )
    }

    val highlightBorder = isReorderSelected || isActive || editSelected == true
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(androidx.compose.ui.graphics.RectangleShape)
            .background(Color(0x26FFFFFF))
            .then(
                if (highlightBorder) {
                    Modifier.border(
                        width = 2.dp,
                        color = when {
                            isReorderSelected -> Color(0xFFFBBF24)
                            editSelected == true -> Color(0xFF38BDF8)
                            else -> Color(0xF5FFFFFF)
                        },
                        shape = androidx.compose.ui.graphics.RectangleShape
                    )
                } else {
                    Modifier
                }
            )
            .then(gestureModifier)
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Top-left slot: reorder index or multi-select checkbox
        if (reorderIndex != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (isReorderSelected) Color(0xFFF59E0B) else Color(0xAA141210))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "$reorderIndex",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isReorderSelected) Color(0xFF141210) else Color.White
                )
            }
        } else if (editSelected != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(if (editSelected) Color(0xFF0284C7) else Color(0x881C1917))
                    .border(1.2.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (editSelected) {
                    Text("✓", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
        }

        // Top-right slot: always keep 3D Gaussian and Favorite badges visible (including during multi-select)
        if (reorderIndex == null && (has3D || isFav)) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (has3D) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color(0xD80284C7))
                            .border(
                                width = 0.8.dp,
                                color = Color(0xFFBAE6FD),
                                shape = CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Cube3DVectorIcon(
                            color = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }

                if (isFav) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color(0xAA1C1917))
                            .border(
                                width = 0.8.dp,
                                color = Color(0x99FBBF24),
                                shape = CircleShape
                            )
                            .clickable(enabled = editSelected == null) { onToggleFav() },
                        contentAlignment = Alignment.Center
                    ) {
                        StarVectorIcon(
                            filled = true,
                            color = Color(0xFFFBBF24),
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
            }
        }

        if (hasCustom) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(7.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF7DD3FC))
            )
        }

        if (generatingPercent != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x8C080B12)),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(Color(0xE80F172A))
                        .border(1.6.dp, Color(0xFF38BDF8), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "$generatingPercent%",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        } else if (isQueued) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xD80F172A))
                    .border(0.8.dp, Color(0x887DD3FC), RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "排队中",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFBAE6FD)
                )
            }
        }
    }
}

@Composable
fun SpatialGalleryDockBar(
    onSelectPhoto: (photo: File, albumId: String?) -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val pipeline = app.pipeline
    val sceneState = app.sceneState
    val memoryRepo = app.memoryRepo
    val voiceManager = app.voiceManager
    val bgmPlayer = app.bgmPlayer

    val uiState by pipeline.uiState.collectAsState()
    val renderParams by sceneState.params.collectAsState()
    val genProgress by sceneState.generatingProgress.collectAsState()
    val favoritePhotos by sceneState.favoritePhotos.collectAsState()
    val phonePhotos by sceneState.phonePhotos.collectAsState()
    val memories by memoryRepo.memories.collectAsState()
    val albums by memoryRepo.albums.collectAsState()
    val voiceState by voiceManager.state.collectAsState()
    val bgmState by bgmPlayer.state.collectAsState()

    var showFxPicker by remember { mutableStateOf(false) }

    LaunchedEffect(renderParams.activePhotoPath) {
        showFxPicker = false
    }

    fun has3DGaussian(photo: File): Boolean {
        if (pipeline.findSavedPlyForPhoto(photo) != null) return true
        return uiState.pendingPreviewPhoto?.absolutePath == photo.absolutePath &&
            uiState.pendingPreviewPly?.exists() == true
    }

    val photosByName = remember(uiState.photos) { uiState.photos.associateBy { it.name } }
    val activeAlbum = remember(renderParams.galleryFilterTab, renderParams.activeAlbumId, renderParams.openedAlbumId, albums) {
        val targetId = renderParams.activeAlbumId
            ?: if (renderParams.galleryFilterTab == 2) renderParams.openedAlbumId else null
        targetId?.let { id -> albums.firstOrNull { it.id == id } }
    }

    val only3D = renderParams.galleryOnly3D
    val stripPhotos = remember(
        activeAlbum,
        renderParams.galleryFilterTab,
        only3D,
        uiState.photos,
        uiState.plyFiles,
        uiState.pendingPreviewPhoto,
        uiState.pendingPreviewPly,
        favoritePhotos,
        phonePhotos,
        photosByName
    ) {
        val baseList = if (activeAlbum != null) {
            activeAlbum.photoNames.mapNotNull { photosByName[it] }
        } else {
            val tabFiltered = when (renderParams.galleryFilterTab) {
                1 -> uiState.photos.filter { it.name in favoritePhotos }
                3 -> uiState.photos.filter { it.name !in phonePhotos }
                4 -> uiState.photos.filter { it.name in phonePhotos }
                else -> uiState.photos
            }
            tabFiltered.sortedByDescending { it.lastModified() }
        }
        if (only3D) baseList.filter { has3DGaussian(it) } else baseList
    }

    val listState = rememberLazyListState()
    val dockScrollScope = rememberCoroutineScope()
    var dockFlingJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            dockFlingJob?.cancel()
            sceneState.setDockScrolling(false)
        }
    }
    var hasInitializedDockScroll by remember { mutableStateOf(false) }
    LaunchedEffect(stripPhotos) {
        if (!hasInitializedDockScroll && stripPhotos.isNotEmpty()) {
            val idx = stripPhotos.indexOfFirst { it.absolutePath == renderParams.activePhotoPath }
            if (idx >= 0) {
                val maxFirstIdx = (stripPhotos.size - 9).coerceAtLeast(0)
                val targetFirstIdx = (idx - 4).coerceIn(0, maxFirstIdx)
                listState.scrollToItem(targetFirstIdx)
            }
            hasInitializedDockScroll = true
        }
    }

    val activePhotoName = renderParams.activePhotoName
    val currentMemory = memories[activePhotoName]
    val activeFx = currentMemory?.fxType ?: SpatialFxType.NONE
    val hasMemoryContent = activePhotoName.isNotBlank() && (
        currentMemory?.dateLabel?.isNotBlank() == true ||
            currentMemory?.note?.isNotBlank() == true ||
            memoryRepo.voiceFileFor(activePhotoName) != null
        )
    val isFav = activePhotoName.isNotBlank() && activePhotoName in favoritePhotos
    val isConvertingCurrent = uiState.isRunning && uiState.convertingPhotoPath == renderParams.activePhotoPath
    val hasReady3D = !renderParams.activePlyPath.isNullOrBlank() && !isConvertingCurrent
    val isPending = hasReady3D && uiState.pendingPreviewPly?.absolutePath == renderParams.activePlyPath

    val glassBrush = rememberPhotoGlassBrush(renderParams.activePhotoPath)
    val glassBorderColor = SpatialGlassBorderColor

    PicoTheme {
        Column(
            modifier = Modifier
                .wrapContentSize()
                .padding(bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Sub-strip (voice recording indicator, FX picker, or toast)
            if (hasReady3D && (voiceState.isRecording || showFxPicker || !renderParams.toastMessage.isNullOrBlank())) {
                if (voiceState.isRecording) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xD8991B1B))
                            .border(1.dp, Color(0x88FCA5A5), RoundedCornerShape(999.dp))
                            .clickable {
                                val recorded = voiceManager.stopRecording()
                                if (recorded != null) {
                                    memoryRepo.setVoiceFile(recorded.first, recorded.second, recorded.third)
                                    sceneState.setShowNoteCard(true)
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFFCA5A5))
                        )
                        Text(
                            text = "录音中 ${formatDockDurationMs(voiceState.recordingElapsedMs)} · 点击停止",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                    }
                } else if (showFxPicker) {
                    LazyRow(
                        modifier = Modifier
                            .widthIn(max = 580.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(glassBrush)
                            .border(1.dp, glassBorderColor, RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        lazyRowItems(SpatialFxType.entries, key = { it.code }) { fx ->
                            val selected = activeFx == fx
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) Color(0xF5FFFFFF) else Color(0x1EFFFFFF))
                                    .clickable {
                                        if (activePhotoName.isNotBlank()) {
                                            memoryRepo.updateMemory(activePhotoName, null, null, fx)
                                        }
                                        showFxPicker = false
                                    }
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = fx.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) Color(0xFF141210) else Color(0xFFF5F2ED)
                                )
                            }
                        }
                    }
                } else if (!renderParams.toastMessage.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(glassBrush)
                            .border(1.dp, glassBorderColor, RoundedCornerShape(999.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = renderParams.toastMessage!!,
                            fontSize = 12.sp,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else if (!hasReady3D && !renderParams.toastMessage.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(glassBrush)
                        .border(1.dp, glassBorderColor, RoundedCornerShape(999.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = renderParams.toastMessage!!,
                        fontSize = 12.sp,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else if (!hasReady3D && !isConvertingCurrent && !renderParams.activePhotoPath.isNullOrBlank() && !pipeline.isModelEngineReady()) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(glassBrush)
                        .border(
                            1.dp,
                            if (uiState.modelWasRemoved) Color(0x88FCA5A5) else Color(0x88FBBF24),
                            RoundedCornerShape(999.dp)
                        )
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (uiState.modelWasRemoved) {
                            "3D 高斯文件已缺失 · 当前为 2D 预览"
                        } else {
                            "当前为 2D 预览 · 获取 3D 高斯组件可实时转 3D"
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (uiState.modelWasRemoved) Color(0xFFFECACA) else Color(0xFFFEF3C7)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xF5FFFFFF))
                            .clickable { app.requestOpenModelSetupFromDock() }
                            .padding(horizontal = 11.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (uiState.modelWasRemoved) "重新下载" else "去获取",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF141210)
                        )
                    }
                }
            }

            // Streamlined 3D Gaussian control bar always visible above the Dock bar when 3D is ready
            if (hasReady3D) {
                Row(
                    modifier = Modifier
                        .height(54.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(glassBrush)
                        .border(1.dp, glassBorderColor, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (activeAlbum != null && renderParams.isSlideshowPlaying) {
                        DockCircleButton(
                            active = renderParams.isSlideshowPlaying,
                            activeColor = Color(0x5538BDF8),
                            onClick = { sceneState.toggleSlideshowPlaying() }
                        ) {
                            PlayPauseVectorIcon(
                                isPlaying = renderParams.isSlideshowPlaying,
                                color = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }

                    // Unified Memory Card button (text + voice memo) with content dot / recording pulse
                    Box(
                        modifier = Modifier.size(40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        DockCircleButton(
                            active = voiceState.isRecording || renderParams.showNoteCard || renderParams.isEditingNote,
                            activeColor = if (voiceState.isRecording) Color(0xCCE11D48) else Color(0x5538BDF8),
                            onClick = {
                                showFxPicker = false
                                val nextShow = !renderParams.showNoteCard
                                sceneState.setShowNoteCard(nextShow)
                                if (!nextShow) {
                                    sceneState.setEditingNote(false)
                                }
                            }
                        ) {
                            NotePencilVectorIcon(
                                color = if (voiceState.isRecording || renderParams.showNoteCard || renderParams.isEditingNote) {
                                    Color(0xFFBAE6FD)
                                } else {
                                    Color.White
                                },
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        if (hasMemoryContent || voiceState.isRecording) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 3.dp, end = 3.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (voiceState.isRecording) Color(0xFFFCA5A5) else Color(0xFFFBBF24))
                            )
                        }
                    }

                    // 3D FX selector toggle
                    DockCircleButton(
                        active = showFxPicker || activeFx != SpatialFxType.NONE,
                        activeColor = Color(0x550EA5E9),
                        onClick = {
                            showFxPicker = !showFxPicker
                        }
                    ) {
                        SparkleFxVectorIcon(
                            color = if (activeFx != SpatialFxType.NONE || showFxPicker) Color(0xFF7DD3FC) else Color.White,
                            modifier = Modifier.size(17.dp)
                        )
                    }

                    // Favorite / save pending PLY
                    DockCircleButton(
                        active = isFav,
                        activeColor = if (isFav) Color(0x48FBBF24) else Color(0x2EFFFFFF),
                        onClick = {
                            if (isPending) {
                                val tempPath = pipeline.tempPreviewPlyFile().absolutePath
                                val saved = pipeline.savePendingPreview()
                                if (saved != null) {
                                    sceneState.replaceSavedPlyPath(tempPath, saved.absolutePath)
                                }
                                if (activePhotoName.isNotBlank()) {
                                    sceneState.markFavorite(activePhotoName)
                                }
                            } else if (activePhotoName.isNotBlank()) {
                                sceneState.toggleFavorite(activePhotoName)
                            }
                        }
                    ) {
                        StarVectorIcon(
                            filled = isFav,
                            color = if (isFav) Color(0xFFFBBF24) else Color.White,
                            modifier = Modifier.size(17.dp)
                        )
                    }

                    // Direct one-click environment cycle (透视 -> 微暗 -> 纯黑 VR -> 透视)
                    DockCircleButton(
                        active = renderParams.darkImmersion,
                        activeColor = Color(0x666366F1),
                        onClick = {
                            showFxPicker = false
                            val cur = renderParams.darkImmersionLevel
                            val (nextLevel, nextLabel) = when {
                                cur < 0.20f -> 0.50f to "环境：微暗"
                                cur < 0.75f -> 1.0f to "环境：纯黑 VR"
                                else -> 0.0f to "环境：透视"
                            }
                            sceneState.setDarkImmersionLevel(nextLevel)
                            sceneState.showToast(nextLabel)
                        }
                    ) {
                        MoonVectorIcon(
                            filled = renderParams.darkImmersion,
                            color = if (renderParams.darkImmersion) Color(0xFFE0E7FF) else Color.White,
                            modifier = Modifier.size(17.dp)
                        )
                    }

                    // Global BGM cycle chip (内置 4 首 / /sdcard/SpatialMusic 自定义音乐 / 静音)
                    val isBgmPlaying = bgmState.isPlaying && (bgmState.currentTrack != BgmTrack.NONE || bgmState.customLabel.isNotBlank())
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isBgmPlaying) Color(0x4838BDF8) else Color(0x24FFFFFF))
                            .border(
                                width = 1.dp,
                                color = if (isBgmPlaying) Color(0x777DD3FC) else Color(0x30FFFFFF),
                                shape = RoundedCornerShape(999.dp)
                            )
                            .clickable {
                                showFxPicker = false
                                val next = bgmPlayer.cycleNextTrack()
                                activeAlbum?.let { alb ->
                                    if (next.builtIn != null) {
                                        memoryRepo.setAlbumBgm(alb.id, next.code)
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isBgmPlaying) "♪ ${bgmState.displayLabel}" else "♪ 静音",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isBgmPlaying) Color(0xFFBAE6FD) else Color(0xFFF5F2ED),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Bottom long frosted-glass dock capsule: Back | 9.5-photo draggable strip | 仅看 3D switch
            Row(
                modifier = Modifier
                    .wrapContentWidth()
                    .height(76.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(glassBrush)
                    .border(1.dp, glassBorderColor, RoundedCornerShape(26.dp))
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Leftmost: Back to 5x3 main gallery (closes stage & re-summons GalleryWall + restores volumes)
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(Color(0x2EFFFFFF))
                        .border(0.8.dp, Color(0x40FFFFFF), CircleShape)
                        .clickable {
                            showFxPicker = false
                            app.exitImmersiveToGallery()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    ChevronVectorIcon(left = true, color = Color.White, modifier = Modifier.size(16.dp))
                }

                Spacer(modifier = Modifier.width(10.dp))

                // Center: horizontal photo strip sized for exact 9.5 small photos (9 * 66 + 29 = 623.dp)
                if (stripPhotos.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .width(623.dp)
                            .height(72.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (only3D) "当前分类暂无已生成 3D 高斯的图片" else "当前分类暂无照片",
                            fontSize = 12.sp,
                            color = Color(0xFFE2E8F0)
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .width(623.dp)
                            .height(72.dp)
                            .pointerInput(stripPhotos.size) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(
                                        requireUnconsumed = false,
                                        pass = PointerEventPass.Initial
                                    )
                                    dockFlingJob?.cancel()
                                    val velocityTracker = VelocityTracker()
                                    velocityTracker.addPosition(down.uptimeMillis, down.position)
                                    val slop = (viewConfiguration.touchSlop * 0.65f).coerceAtLeast(3f)
                                    var totalDx = 0f
                                    var totalDy = 0f
                                    var isDragging = false
                                    val pointerId = down.id
                                    try {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == pointerId }
                                                ?: event.changes.firstOrNull()
                                                ?: break
                                            if (!change.pressed) {
                                                if (isDragging) {
                                                    change.consume()
                                                    val vx = (velocityTracker.calculateVelocity().x * 1.40f)
                                                        .coerceIn(-4800f, 4800f)
                                                    if (abs(vx) > 60f) {
                                                        val decay = exponentialDecay<Float>(frictionMultiplier = 1.5f)
                                                        dockFlingJob = dockScrollScope.launch {
                                                            listState.scroll {
                                                                var prev = 0f
                                                                AnimationState(
                                                                    initialValue = 0f,
                                                                    initialVelocity = -vx
                                                                ).animateDecay(decay) {
                                                                    val delta = value - prev
                                                                    prev = value
                                                                    val consumed = scrollBy(delta)
                                                                    if (abs(delta) > 0.5f && consumed == 0f) {
                                                                        cancelAnimation()
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                break
                                            }
                                            val delta = change.positionChange()
                                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                                            if (!isDragging) {
                                                totalDx += delta.x
                                                totalDy += delta.y
                                                if (abs(totalDx) > slop && abs(totalDx) >= abs(totalDy)) {
                                                    isDragging = true
                                                    sceneState.setDockScrolling(true)
                                                    change.consume()
                                                    val initialMove = -totalDx * 1.65f
                                                    dockScrollScope.launch {
                                                        listState.scrollBy(initialMove)
                                                    }
                                                }
                                            } else {
                                                change.consume()
                                                if (delta.x != 0f) {
                                                    val step = -delta.x * 1.65f
                                                    dockScrollScope.launch {
                                                        listState.scrollBy(step)
                                                    }
                                                }
                                            }
                                        }
                                    } finally {
                                        sceneState.setDockScrolling(false)
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        LazyRow(
                            state = listState,
                            userScrollEnabled = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(72.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                        lazyRowItems(stripPhotos, key = { it.absolutePath }) { photo ->
                            val isActive = renderParams.activePhotoPath == photo.absolutePath
                            val hasSaved = has3DGaussian(photo)
                            val pct = if (genProgress.photoPath == photo.absolutePath && genProgress.percent > 0) {
                                genProgress.percent
                            } else {
                                null
                            }
                            val isQueued = renderParams.queuedPhotoPath == photo.absolutePath && uiState.isRunning
                            val thumbKey = "${photo.absolutePath}:${photo.lastModified()}"
                            var thumb by remember(thumbKey) {
                                mutableStateOf(sceneState.getCachedThumbnail(photo, maxDim = 360))
                            }
                            LaunchedEffect(thumbKey) {
                                if (thumb == null) {
                                    thumb = sceneState.loadThumbnail(photo, maxDim = 360)
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .size(58.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0x28FFFFFF))
                                    .border(
                                        width = if (isActive) 2.2.dp else 0.8.dp,
                                        color = if (isActive) Color.White else Color(0x32FFFFFF),
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        onSelectPhoto(photo, activeAlbum?.id)
                                    }
                            ) {
                                val bmp = thumb?.bitmap
                                if (bmp != null && !bmp.isRecycled) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }

                                if (hasSaved) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(4.dp)
                                            .size(16.dp)
                                            .clip(CircleShape)
                                            .background(Color(0xD80284C7))
                                            .border(0.7.dp, Color(0xFFBAE6FD), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Cube3DVectorIcon(color = Color.White, modifier = Modifier.size(9.dp))
                                    }
                                }

                                if (pct != null) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(Color(0x8C080B12)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "$pct%",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                } else if (isQueued) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .padding(bottom = 3.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xD80F172A))
                                            .padding(horizontal = 5.dp, vertical = 1.dp)
                                    ) {
                                        Text(
                                            text = "排队",
                                            fontSize = 8.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFFBAE6FD)
                                        )
                                    }
                                }
                            }
                        }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(10.dp))

                // Rightmost: Only-3D filter switch
                Row(
                    modifier = Modifier
                        .wrapContentWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (only3D) Color(0xAA0284C7) else Color(0x28FFFFFF))
                        .border(
                            width = 0.8.dp,
                            color = if (only3D) Color(0xFF7DD3FC) else Color(0x36FFFFFF),
                            shape = RoundedCornerShape(999.dp)
                        )
                        .clickable { sceneState.toggleGalleryOnly3D() }
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Cube3DVectorIcon(
                        color = if (only3D) Color.White else Color(0xFF7DD3FC),
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "仅看 3D",
                        fontSize = 12.sp,
                        fontWeight = if (only3D) FontWeight.Bold else FontWeight.SemiBold,
                        color = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun DockCircleButton(
    active: Boolean,
    activeColor: Color = Color(0x44FFFFFF),
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (active) activeColor else Color(0x24FFFFFF))
            .border(
                width = 0.8.dp,
                color = if (active) Color(0x66FFFFFF) else Color(0x26FFFFFF),
                shape = CircleShape
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

private fun formatDockDurationMs(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L)
}

internal val SpatialGlassBorderColor = Color.White.copy(alpha = 0.34f)

@Composable
internal fun rememberPhotoGlassBrush(photoPath: String?): Brush {
    var themePair by remember { mutableStateOf<Pair<Color, Color>?>(null) }
    LaunchedEffect(photoPath) {
        themePair = extractFrostedGlassThemeColorsFromFile(photoPath)
    }
    val topColor by animateColorAsState(
        targetValue = themePair?.first ?: Color(0x4AD4DCE8),
        animationSpec = tween(durationMillis = 650),
        label = "GalleryTopGlassColor"
    )
    val bottomColor by animateColorAsState(
        targetValue = themePair?.second ?: Color(0x36BAC4D4),
        animationSpec = tween(durationMillis = 650),
        label = "GalleryBottomGlassColor"
    )
    return Brush.verticalGradient(listOf(topColor, bottomColor))
}

/**
 * Extracts a NetEase-style dominant frosted-glass color pair from the selected photo file,
 * keeping translucent alpha so MR passthrough remains preserved.
 */
private suspend fun extractFrostedGlassThemeColorsFromFile(photoPath: String?): Pair<Color, Color>? =
    withContext(Dispatchers.IO) {
        val path = photoPath?.takeIf { it.isNotBlank() } ?: return@withContext null
        val file = File(path)
        if (!file.exists()) return@withContext null

        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawMax = kotlin.math.max(bounds.outWidth, bounds.outHeight)
        if (rawMax <= 0) return@withContext null

        var sampleSize = 1
        while (rawMax / sampleSize > 96) {
            sampleSize *= 2
        }
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bmp = runCatching {
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull() ?: return@withContext null

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0L
        var fallbackR = 0L
        var fallbackG = 0L
        var fallbackB = 0L
        var fallbackCount = 0L

        val hsv = FloatArray(3)
        for (y in 0 until bmp.height step 2) {
            for (x in 0 until bmp.width step 2) {
                val px = bmp.getPixel(x, y)
                val r = android.graphics.Color.red(px)
                val g = android.graphics.Color.green(px)
                val b = android.graphics.Color.blue(px)
                fallbackR += r
                fallbackG += g
                fallbackB += b
                fallbackCount++

                android.graphics.Color.RGBToHSV(r, g, b, hsv)
                if (hsv[1] >= 0.18f && hsv[2] in 0.15f..0.88f) {
                    sumR += r
                    sumG += g
                    sumB += b
                    count++
                }
            }
        }
        bmp.recycle()

        val avgR: Int
        val avgG: Int
        val avgB: Int
        if (count > 0L) {
            avgR = (sumR / count).toInt()
            avgG = (sumG / count).toInt()
            avgB = (sumB / count).toInt()
        } else if (fallbackCount > 0L) {
            avgR = (fallbackR / fallbackCount).toInt()
            avgG = (fallbackG / fallbackCount).toInt()
            avgB = (fallbackB / fallbackCount).toInt()
        } else {
            return@withContext null
        }

        android.graphics.Color.RGBToHSV(avgR, avgG, avgB, hsv)
        val topHsv = floatArrayOf(hsv[0], hsv[1].coerceIn(0.26f, 0.68f), 0.56f)
        val botHsv = floatArrayOf(hsv[0], hsv[1].coerceIn(0.26f, 0.70f), 0.42f)
        val topInt = android.graphics.Color.HSVToColor(0x52, topHsv)
        val botInt = android.graphics.Color.HSVToColor(0x3C, botHsv)
        Color(topInt) to Color(botInt)
    }

@Composable
private fun HeaderCircleButton(
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Color(0x28FFFFFF))
            .border(0.8.dp, Color(0x36FFFFFF), CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun SettingRowCard(
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    danger: Boolean = false,
    onAction: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x22FFFFFF))
            .border(0.8.dp, Color(0x28FFFFFF), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(text = title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(text = subtitle, fontSize = 10.sp, color = Color(0xFFD6CFC7), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (actionLabel != null && onAction != null) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (danger) Color(0xCCDC2626) else Color(0xF5FFFFFF))
                    .clickable { onAction() }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = actionLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (danger) Color.White else Color(0xFF141210)
                )
            }
        }
    }
}

@Composable
private fun ReorderActionChip(
    label: String,
    accent: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    accent -> Color(0xFFF59E0B)
                    danger -> Color(0x55EF4444)
                    else -> Color(0x2EFFFFFF)
                }
            )
            .border(0.8.dp, if (danger) Color(0x88FCA5A5) else Color(0x44FFFFFF), RoundedCornerShape(999.dp))
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (accent) Color(0xFF090A0F) else Color.White
        )
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)

@Composable
private fun GalleryEmptyStateCard(
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0x26FFFFFF))
                .border(0.8.dp, Color(0x36FFFFFF), RoundedCornerShape(20.dp))
                .padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                textAlign = TextAlign.Center
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = Color(0xFFD6CFC7),
                textAlign = TextAlign.Center
            )
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xF5FFFFFF))
                        .clickable { onAction() }
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = actionLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF141210)
                    )
                }
            }
        }
    }
}
