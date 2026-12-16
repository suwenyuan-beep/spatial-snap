package com.yuha.picosharpqnn.ui

import android.content.ClipData
import android.graphics.Bitmap
import android.util.Log
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.LocalSpatialContainerStateManager
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.LocalWindowContainerParamsUpdater
import com.pico.spatial.ui.platform.containers.SpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import com.pico.spatial.ui.platform.containers.WindowContainerScope
import com.pico.spatial.ui.platform.resize.SpatialContainerUtils
import com.pico.spatial.ui.platform.resize.VolumeBasePanelType
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.ActiveDragPayload
import com.yuha.picosharpqnn.scene.DragPayloadKind
import com.yuha.picosharpqnn.scene.ProjectiveMeshRenderUtils
import com.yuha.picosharpqnn.scene.SlotRenderMode
import com.yuha.picosharpqnn.scene.SpatialVolumeManager
import com.yuha.picosharpqnn.scene.VolumePhotoSlot
import com.yuha.picosharpqnn.scene.VolumetricPhotoSceneController
import com.yuha.picosharpqnn.scene.VolumetricRenderSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private val SLOT_UNIT_W = 420.dp
private val SLOT_UNIT_H = 420.dp
private val SLOT_UNIT_D = 260.dp

private fun computeFrontAugmentSize(
    maxWidth: Dp,
    maxHeight: Dp,
    is3DOnly: Boolean
): Pair<Dp, Dp> {
    val ratio = if (is3DOnly) 0.14f else 0.08f
    val minInset = if (is3DOnly) 36.dp else 24.dp
    val maxInset = if (is3DOnly) 56.dp else 40.dp
    val insetX = (maxWidth * ratio).coerceIn(minInset, maxInset)
    val insetY = (maxHeight * ratio).coerceIn(minInset, maxInset)
    val minW = (maxWidth * 0.58f).coerceAtMost(maxWidth)
    val minH = (maxHeight * 0.58f).coerceAtMost(maxHeight)
    val innerW = (maxWidth - insetX * 2).coerceIn(minW, maxWidth)
    val innerH = (maxHeight - insetY * 2).coerceIn(minH, maxHeight)
    return innerW to innerH
}

internal fun DrawScope.drawAspectFitDragShadow(
    image: ImageBitmap?,
    fallbackColor: Color = Color(0xE60F172A)
) {
    val canvasW = size.width.coerceAtLeast(1f)
    val canvasH = size.height.coerceAtLeast(1f)
    if (image == null || image.width <= 0 || image.height <= 0) {
        drawRect(color = fallbackColor)
        return
    }
    val imgAspect = image.width.toFloat() / image.height.toFloat()
    val boxAspect = canvasW / canvasH
    val srcW: Int
    val srcH: Int
    val srcX: Int
    val srcY: Int
    if (imgAspect >= boxAspect) {
        srcH = image.height
        srcW = (image.height * boxAspect).toInt().coerceIn(1, image.width)
        srcX = (image.width - srcW) / 2
        srcY = 0
    } else {
        srcW = image.width
        srcH = (image.width / boxAspect).toInt().coerceIn(1, image.height)
        srcX = 0
        srcY = (image.height - srcH) / 2
    }
    drawImage(
        image = image,
        srcOffset = IntOffset(srcX, srcY),
        srcSize = IntSize(srcW, srcH),
        dstOffset = IntOffset.Zero,
        dstSize = IntSize(canvasW.toInt().coerceAtLeast(1), canvasH.toInt().coerceAtLeast(1))
    )
}

@Composable
private fun rememberVolumeThumbnail(photoPath: String?, maxSide: Int = 512): ImageBitmap? {
    val bmp by produceState<ImageBitmap?>(initialValue = null, key1 = photoPath, key2 = maxSide) {
        value = if (photoPath.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                ProjectiveMeshRenderUtils.decodeOrientedBitmap(File(photoPath), maxSide)?.asImageBitmap()
            }
        }
    }
    return bmp
}

internal fun executePendingVolumeOpenCommands(
    app: SpatialApplication,
    navigator: SpatialNavigator
) {
    val cmds = app.volumeManager.drainPendingOpenCommands()
    for (cmd in cmds) {
        app.volumeManager.prepareOpenTagForPlacement(cmd.tag)
        runCatching {
            navigator.openWindowContainer(cmd.containerId, cmd.tag, cmd.toBundle())
        }
    }
}

internal fun reopenMainGalleryFromSharedSpace(
    app: SpatialApplication,
    navigator: SpatialNavigator
) {
    if (!app.sceneState.hasMountedGalleryInstance()) {
        val nextTag = app.sceneState.allocateGalleryTag()
        runCatching { navigator.openWindowContainer("GalleryWall", nextTag) }
    } else if (!app.sceneState.params.value.isGalleryWindowVisible) {
        runCatching { navigator.restoreWindowContainer("GalleryWall", app.sceneState.activeGalleryTag) }
    }
    app.sceneState.summonMainGallery()
}

@Composable
private fun VolumetricWindowLifecycleEffects(
    app: SpatialApplication,
    volumeId: String,
    isVolumeMissing: Boolean,
    isSuspended: Boolean,
    isViewingPhoto: Boolean
) {
    val navigator = LocalSpatialNavigator.current
    val paramsUpdater = LocalWindowContainerParamsUpdater.current
    val openSignal by app.volumeManager.openSignal.collectAsState()
    var wasSuspended by remember { mutableStateOf(false) }

    DisposableEffect(volumeId) {
        onDispose {
            app.volumeManager.onWindowDisposed(volumeId)
        }
    }

    LaunchedEffect(openSignal) {
        executePendingVolumeOpenCommands(app, navigator)
    }

    LaunchedEffect(isVolumeMissing, isSuspended, isViewingPhoto) {
        if (isVolumeMissing) {
            runCatching { navigator.closeWindowContainer() }
            return@LaunchedEffect
        }
        if (isSuspended) {
            wasSuspended = true
            if (isViewingPhoto && app.sceneState.tryBeginStageOpen()) {
                runCatching { navigator.openStage("PhotoStage", StageStyle.Mixed) }
            }
            runCatching { paramsUpdater.setVolumeBasePanelType(VolumeBasePanelType.None) }
            delay(80L)
            runCatching { navigator.minimizeWindowContainer() }
        } else if (wasSuspended) {
            wasSuspended = false
            runCatching { navigator.restoreWindowContainer() }
            runCatching { paramsUpdater.setVolumeBasePanelType(VolumeBasePanelType.Default) }
        }
    }
}

@Composable
private fun VolumeAugmentToolbar(
    content: @Composable ColumnScope.() -> Unit
) {
    Augment(
        anchor = NormalizedPoint3D.BottomFront,
        alignment = AugmentContentAlignment.TopCenter,
        offset = DpOffset3D.Zero,
        enableMaterialBackground = false,
        focusable = false
    ) {
        val glassBrush = rememberPhotoGlassBrush(null)
        Column(
            modifier = Modifier
                .padding(top = 42.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(glassBrush)
                .border(1.dp, SpatialGlassBorderColor, RoundedCornerShape(22.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
            content = content
        )
    }
}

@Composable
private fun VolumeBarPill(
    label: String,
    accent: Color = Color(0x26FFFFFF),
    textColor: Color = Color.White,
    borderColor: Color = Color(0x38FFFFFF),
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .spatialHoverEffect()
            .clip(RoundedCornerShape(16.dp))
            .background(accent)
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            maxLines = 1
        )
    }
}

@Composable
private fun TwoDOrProgressOverlay(
    photoPath: String?,
    show2DImage: Boolean,
    isGenerating: Boolean,
    progress: Float,
    statusText: String
) {
    val thumb = rememberVolumeThumbnail(photoPath, maxSide = 2048)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 4.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        if (show2DImage && thumb != null) {
            Image(
                bitmap = thumb,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                alignment = Alignment.BottomCenter,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High
            )
        }
        if (isGenerating || statusText.isNotBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xCC0F172A))
                    .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                val msg = when {
                    isGenerating && progress > 0.01f -> "3D 重建 ${(progress * 100).toInt()}%"
                    statusText.isNotBlank() -> statusText
                    else -> "正在准备..."
                }
                Text(
                    text = msg,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFFE0F2FE)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotoVolumeWindowScreen(
    app: SpatialApplication,
    volumeId: String,
    scope: WindowContainerScope
) {
    val lengthConverter = LocalPhysicalLengthConverter.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val managerState by app.volumeManager.state.collectAsState()
    val renderParams by app.sceneState.params.collectAsState()
    val volume = managerState.photoVolumes.firstOrNull { it.volumeId == volumeId }

    VolumetricWindowLifecycleEffects(
        app = app,
        volumeId = volumeId,
        isVolumeMissing = (volume == null && !managerState.isSuspendedForImmersive),
        isSuspended = volume?.isSuspended == true,
        isViewingPhoto = !renderParams.activePhotoPath.isNullOrBlank()
    )

    if (volume == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    val isSuspended = volume.isSuspended
    val slotCount = volume.slots.size.coerceAtLeast(1)
    val (cols, rows) = SpatialVolumeManager.gridForSlotCount(slotCount)
    val slotNomWidthsDp = remember(volume.slots) {
        volume.slots.map { s ->
            val aspect = ProjectiveMeshRenderUtils.readOrientedAspectRatio(File(s.photoPath))
            (SLOT_UNIT_H.value * aspect).coerceIn(200f, 880f)
        }
    }
    val rowNomWidthsDp = remember(slotNomWidthsDp, cols, rows) {
        List(rows) { r ->
            var sum = 0f
            for (c in 0 until cols) {
                val idx = r * cols + c
                if (idx < slotNomWidthsDp.size) {
                    sum += slotNomWidthsDp[idx]
                }
            }
            sum.coerceAtLeast(200f)
        }
    }
    val nomW = (rowNomWidthsDp.maxOrNull() ?: SLOT_UNIT_W.value).coerceAtLeast(200f).dp
    val nomH = SLOT_UNIT_H * rows
    val nomD = SLOT_UNIT_D
    val slotOrderKey = remember(volume.slots) {
        volume.slots.joinToString(",") { it.slotId }
    }

    var isSnappingSize by remember(volumeId) { mutableStateOf(false) }
    var measuredWidthDp by remember(volumeId) {
        mutableStateOf(configuration.screenWidthDp.takeIf { it > 0 }?.dp ?: Dp.Unspecified)
    }
    var measuredHeightDp by remember(volumeId) {
        mutableStateOf(configuration.screenHeightDp.takeIf { it > 0 }?.dp ?: Dp.Unspecified)
    }
    LaunchedEffect(volumeId, nomW.value.toInt(), nomH.value.toInt(), slotOrderKey) {
        val alreadyWOk = measuredWidthDp != Dp.Unspecified &&
            kotlin.math.abs(measuredWidthDp.value - nomW.value) <= 6f
        val alreadyHOk = measuredHeightDp != Dp.Unspecified &&
            kotlin.math.abs(measuredHeightDp.value - nomH.value) <= 6f
        if (alreadyWOk && alreadyHOk) {
            isSnappingSize = false
            return@LaunchedEffect
        }
        isSnappingSize = true
        val targetWPx = with(density) { nomW.roundToPx() }
        val targetHPx = with(density) { nomH.roundToPx() }
        delay(50L)
        val startMs = System.currentTimeMillis()
        var lastResizeAttemptMs = 0L
        var attempts = 0
        while (System.currentTimeMillis() - startMs < 1200L) {
            val now = System.currentTimeMillis()
            val wOk = measuredWidthDp != Dp.Unspecified &&
                kotlin.math.abs(measuredWidthDp.value - nomW.value) <= 6f
            val hOk = measuredHeightDp != Dp.Unspecified &&
                kotlin.math.abs(measuredHeightDp.value - nomH.value) <= 6f
            if (wOk && hOk && now - startMs >= 80L) {
                break
            }
            if ((!wOk || !hOk) &&
                (lastResizeAttemptMs == 0L || now - lastResizeAttemptMs >= 180L) &&
                attempts < 4
            ) {
                val ok = SpatialContainerUtils.resizeCurrentWindowContainer(context, targetWPx, targetHPx)
                Log.i(
                    "VolResize",
                    "PhotoVolume($volumeId) slots=${volume.slots.size} target=${nomW.value.toInt()}x${nomH.value.toInt()}dp (${targetWPx}x${targetHPx}px) measured=${measuredWidthDp.value}x${measuredHeightDp.value}dp attempt=${attempts + 1} ok=$ok"
                )
                lastResizeAttemptMs = now
                attempts += 1
            }
            delay(40L)
        }
        delay(40L)
        isSnappingSize = false
        Log.i("VolResize", "PhotoVolume($volumeId) snap released -> free resizable")
    }

    val controllerScope = rememberCoroutineScope()
    var meshLoadedTick by remember(volumeId) { mutableIntStateOf(0) }
    val sceneController = remember(volumeId) {
        VolumetricPhotoSceneController(controllerScope, onMeshLoaded = { meshLoadedTick += 1 })
    }
    DisposableEffect(sceneController) {
        onDispose { sceneController.dispose() }
    }

    var isDropHovering by remember { mutableStateOf(false) }

    val constraintsModifier = with(scope) {
        if (isSnappingSize) {
            Modifier.windowConstraints(width = nomW, height = nomH, depth = nomD)
        } else {
            Modifier.windowConstraints(
                minWidth = 120.dp,
                minHeight = 120.dp,
                minDepth = 120.dp,
                maxWidth = Dp.Infinity,
                maxHeight = Dp.Infinity,
                maxDepth = Dp.Infinity
            )
        }
    }

    val dropTarget = remember(volumeId, slotCount) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                val payload = app.volumeManager.state.value.activeDrag ?: return
                val validIncoming = payload.kind == DragPayloadKind.GALLERY_PHOTO ||
                    (payload.kind == DragPayloadKind.VOLUME_SLOT && payload.sourceVolumeId != volumeId)
                Log.i("VolDrag", "PhotoVolume($volumeId).onEntered kind=${payload.kind} valid=$validIncoming")
                if (validIncoming) {
                    isDropHovering = true
                }
            }

            override fun onExited(event: DragAndDropEvent) {
                isDropHovering = false
            }

            override fun onEnded(event: DragAndDropEvent) {
                isDropHovering = false
                val payload = app.volumeManager.state.value.activeDrag ?: return
                if (payload.kind == DragPayloadKind.VOLUME_SLOT &&
                    payload.sourceVolumeId == volumeId &&
                    !payload.dropConsumed &&
                    !payload.returnedToSource
                ) {
                    val slotId = payload.sourceSlotId
                    Log.i("VolDrag", "PhotoVolume($volumeId).onEnded -> split slot=$slotId")
                    app.volumeManager.endDrag(payload.dragId)
                    if (!slotId.isNullOrBlank()) {
                        app.volumeManager.splitSlotToNewVolume(volumeId, slotId)
                    }
                }
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                isDropHovering = false
                val payload = app.volumeManager.state.value.activeDrag ?: return false
                if (payload.kind == DragPayloadKind.VOLUME_SLOT && payload.sourceVolumeId == volumeId) {
                    Log.i("VolDrag", "PhotoVolume($volumeId).onDrop -> returned to same volume")
                    payload.returnedToSource = true
                    app.volumeManager.endDrag(payload.dragId)
                    return true
                }
                val photoPath = payload.photoPath ?: return false
                if (payload.kind != DragPayloadKind.GALLERY_PHOTO &&
                    payload.kind != DragPayloadKind.VOLUME_SLOT
                ) {
                    return false
                }
                Log.i("VolDrag", "PhotoVolume($volumeId).onDrop -> merge photo=$photoPath")
                payload.dropConsumed = true
                app.volumeManager.endDrag(payload.dragId)
                app.volumeManager.mergePhotoIntoVolume(
                    targetVolumeId = volumeId,
                    photoFile = File(photoPath),
                    sourceVolumeId = payload.sourceVolumeId,
                    sourceSlotId = payload.sourceSlotId
                )
                return true
            }
        }
    }

    BoxWithConstraints(
        modifier = constraintsModifier
            .fillMaxSize()
            .clip(RoundedCornerShape(24.dp))
            .dragAndDropTarget(
                shouldStartDragAndDrop = {
                    val kind = app.volumeManager.state.value.activeDrag?.kind
                    kind == DragPayloadKind.GALLERY_PHOTO || kind == DragPayloadKind.VOLUME_SLOT
                },
                target = dropTarget
            )
    ) {
        LaunchedEffect(maxWidth, maxHeight) {
            measuredWidthDp = maxWidth
            measuredHeightDp = maxHeight
        }
        val totalWidthM = remember(maxWidth, lengthConverter) {
            lengthConverter.run { dpToLength(maxWidth, LengthUnit.Meters) }.coerceAtLeast(0.14f)
        }
        val totalHeightM = remember(maxHeight, lengthConverter) {
            lengthConverter.run { dpToLength(maxHeight, LengthUnit.Meters) }.coerceAtLeast(0.14f)
        }
        val cellWidthM = (totalWidthM / cols).coerceAtLeast(0.14f)
        val cellHeightM = (totalHeightM / rows).coerceAtLeast(0.14f)
        val resizeRatio = minOf(maxWidth.value / nomW.value, maxHeight.value / nomH.value).coerceIn(0.25f, 12.0f)
        val actualCellD = nomD * resizeRatio
        val cellDepthM = remember(actualCellD, lengthConverter) {
            lengthConverter.run { dpToLength(actualCellD, LengthUnit.Meters) }.coerceAtLeast(0.14f)
        }

        val renderSlots = remember(volume.slots, isSuspended, totalWidthM, totalHeightM, nomW.value, cols, rows, slotNomWidthsDp, rowNomWidthsDp) {
            val rowHM = totalHeightM / rows
            val result = ArrayList<VolumetricRenderSlot>(volume.slots.size)
            for (r in 0 until rows) {
                val rowNom = rowNomWidthsDp[r].coerceAtLeast(1f)
                val rowFraction = (rowNom / nomW.value.coerceAtLeast(1f)).coerceIn(0.1f, 1.0f)
                val actualRowWM = totalWidthM * rowFraction
                val rowCenterYM = ((rows - 1) * 0.5f - r) * rowHM
                var cursorX = -actualRowWM * 0.5f
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val s = volume.slots.getOrNull(idx) ?: continue
                    val slotWeight = (slotNomWidthsDp.getOrElse(idx) { SLOT_UNIT_W.value } / rowNom).coerceIn(0.05f, 1f)
                    val slotWM = actualRowWM * slotWeight
                    val slotCenterXM = cursorX + slotWM * 0.5f
                    cursorX += slotWM
                    val ready3D = !isSuspended && s.renderMode == SlotRenderMode.MODE_3D && !s.vmeshPath.isNullOrBlank() && !s.isGenerating
                    result.add(
                        VolumetricRenderSlot(
                            slotId = s.slotId,
                            photoPath = s.photoPath,
                            plyPath = s.plyPath,
                            vmeshPath = s.vmeshPath,
                            alphaPath = s.alphaPath,
                            show3D = ready3D,
                            yawDeg = s.yawDeg,
                            pitchDeg = s.pitchDeg,
                            localScale = s.localScale,
                            offsetX = s.offsetX,
                            offsetY = s.offsetY,
                            offsetZ = s.offsetZ,
                            cellCenterXM = slotCenterXM,
                            cellCenterYM = rowCenterYM,
                            cellWidthM = slotWM,
                            cellHeightM = rowHM
                        )
                    )
                }
            }
            result
        }
        val effectiveShowWireframe = !isSuspended && volume.showWireframe

        LaunchedEffect(isSuspended) {
            if (isSuspended) {
                sceneController.setAllVisible(false)
            }
        }

        LaunchedEffect(renderSlots, effectiveShowWireframe, cellWidthM, cellHeightM, cellDepthM, meshLoadedTick) {
            sceneController.syncSlots(
                slots = renderSlots,
                showWireframe = effectiveShowWireframe,
                cellWidthM = cellWidthM,
                cellHeightM = cellHeightM,
                cellDepthM = cellDepthM
            )
        }

        SpatialView(
            modifier = Modifier.fillMaxSize(),
            initial = { content, _ ->
                val root = sceneController.initializeScene()
                content.addEntity(root)
                sceneController.syncSlots(
                    slots = renderSlots,
                    showWireframe = effectiveShowWireframe,
                    cellWidthM = cellWidthM,
                    cellHeightM = cellHeightM,
                    cellDepthM = cellDepthM
                )
            },
            update = { _, _ ->
                @Suppress("UNUSED_VARIABLE")
                val trigger = meshLoadedTick
                sceneController.syncSlots(
                    slots = renderSlots,
                    showWireframe = effectiveShowWireframe,
                    cellWidthM = cellWidthM,
                    cellHeightM = cellHeightM,
                    cellDepthM = cellDepthM
                )
            }
        )

        if (!isSuspended) {
            val allSlotsReady3D = renderSlots.isNotEmpty() && renderSlots.all { it.show3D } && !isDropHovering
            val (frontAugW, frontAugH) = computeFrontAugmentSize(maxWidth, maxHeight, is3DOnly = allSlotsReady3D)
            // Front-face Augment: anchors 2D slot interaction, 2D mode overlay, and drag shadow on the front of the volume
            Augment(
                anchor = NormalizedPoint3D.Front,
                alignment = AugmentContentAlignment.Center,
                offset = DpOffset3D(0.dp, 0.dp, 0.dp),
                enableMaterialBackground = false,
                focusable = false
            ) {
                Box(
                    modifier = Modifier
                        .size(width = frontAugW, height = frontAugH)
                        .clip(RoundedCornerShape(24.dp))
                        .then(
                            if (isDropHovering) {
                                Modifier
                                    .border(3.dp, Color(0xFF38BDF8), RoundedCornerShape(24.dp))
                                    .background(Color(0x2238BDF8))
                            } else {
                                Modifier
                            }
                        )
                        .dragAndDropTarget(
                            shouldStartDragAndDrop = {
                                val kind = app.volumeManager.state.value.activeDrag?.kind
                                kind == DragPayloadKind.GALLERY_PHOTO || kind == DragPayloadKind.VOLUME_SLOT
                            },
                            target = dropTarget
                        )
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        for (r in 0 until rows) {
                            val rowFraction = (rowNomWidthsDp[r] / nomW.value.coerceAtLeast(1f)).coerceIn(0.1f, 1.0f)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(rowFraction)
                                ) {
                                    for (c in 0 until cols) {
                                        val idx = r * cols + c
                                        val slot = volume.slots.getOrNull(idx)
                                        if (slot != null) {
                                            key(slot.slotId) {
                                                val slotWeight = slotNomWidthsDp.getOrElse(idx) { SLOT_UNIT_W.value }.coerceAtLeast(1f)
                                                Box(
                                                    modifier = Modifier
                                                        .weight(slotWeight)
                                                        .fillMaxHeight()
                                                ) {
                                                    PhotoVolumeSlotCell(
                                                        app = app,
                                                        volumeId = volumeId,
                                                        slot = slot
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isDropHovering) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 12.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xE60284C7))
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "松手合并为拼图（${volume.slots.size} → ${volume.slots.size + 1}）",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoVolumeSlotCell(
    app: SpatialApplication,
    volumeId: String,
    slot: VolumePhotoSlot
) {
    val thumb = rememberVolumeThumbnail(slot.photoPath, maxSide = 480)
    val latestSlot by rememberUpdatedState(slot)
    val latestThumb by rememberUpdatedState(thumb)
    val show2DOverlay = slot.renderMode == SlotRenderMode.MODE_2D || slot.vmeshPath.isNullOrBlank() || slot.isGenerating
    var isReorderHovering by remember(volumeId, slot.slotId) { mutableStateOf(false) }

    val reorderDropTarget = remember(volumeId, slot.slotId) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                val p = app.volumeManager.state.value.activeDrag ?: return
                if (p.kind == DragPayloadKind.VOLUME_SLOT &&
                    p.sourceVolumeId == volumeId &&
                    p.sourceSlotId != slot.slotId
                ) {
                    isReorderHovering = true
                }
            }

            override fun onExited(event: DragAndDropEvent) {
                isReorderHovering = false
            }

            override fun onEnded(event: DragAndDropEvent) {
                isReorderHovering = false
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                isReorderHovering = false
                val payload = app.volumeManager.state.value.activeDrag ?: return false
                val srcSlot = payload.sourceSlotId
                if (payload.kind != DragPayloadKind.VOLUME_SLOT ||
                    payload.sourceVolumeId != volumeId ||
                    srcSlot.isNullOrBlank() ||
                    srcSlot == slot.slotId
                ) {
                    return false
                }
                Log.i("VolDrag", "VolumeSlot($volumeId/${slot.slotId}).onDrop -> insert move from $srcSlot")
                payload.dropConsumed = true
                app.volumeManager.endDrag(payload.dragId)
                app.volumeManager.movePhotoSlot(
                    volumeId = volumeId,
                    sourceSlotId = srcSlot,
                    targetSlotId = slot.slotId
                )
                return true
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 10.dp)
            .then(
                when {
                    isReorderHovering -> Modifier
                        .border(2.5.dp, Color(0xFF38BDF8), RoundedCornerShape(18.dp))
                        .background(Color(0x2838BDF8), RoundedCornerShape(18.dp))
                    else -> Modifier.background(Color(0x01000000), RoundedCornerShape(18.dp))
                }
            )
            .dragAndDropTarget(
                shouldStartDragAndDrop = {
                    val p = app.volumeManager.state.value.activeDrag
                    p != null &&
                        p.kind == DragPayloadKind.VOLUME_SLOT &&
                        p.sourceVolumeId == volumeId &&
                        p.sourceSlotId != slot.slotId
                },
                target = reorderDropTarget
            )
            .dragAndDropSource(
                drawDragDecoration = {
                    drawAspectFitDragShadow(latestThumb)
                },
                block = {
                    detectTapGestures(
                        onTap = {
                            val current = latestSlot
                            app.volumeManager.selectPhotoSlot(volumeId, current.slotId)
                            app.volumeManager.cycleSlotDisplayMode(volumeId, current.slotId)
                        },
                        onDoubleTap = {
                            val current = latestSlot
                            app.volumeManager.selectPhotoSlot(volumeId, current.slotId)
                            app.openPhotoImmersiveFromVolume(current.photoPath)
                        },
                        onLongPress = {
                            val current = latestSlot
                            Log.i("VolDrag", "VolumeSlot($volumeId/${current.slotId}) startTransfer: ${current.photoName}")
                            val payload = app.volumeManager.beginDrag(
                                kind = DragPayloadKind.VOLUME_SLOT,
                                photoPath = current.photoPath,
                                sourceVolumeId = volumeId,
                                sourceSlotId = current.slotId
                            )
                            startTransfer(
                                DragAndDropTransferData(
                                    clipData = ClipData.newPlainText("vol_slot", current.photoName),
                                    localState = payload,
                                    flags = View.DRAG_FLAG_GLOBAL
                                )
                            )
                        }
                    )
                }
            )
    ) {
        if (show2DOverlay) {
            TwoDOrProgressOverlay(
                photoPath = slot.photoPath,
                show2DImage = true,
                isGenerating = slot.isGenerating,
                progress = slot.generateProgress,
                statusText = slot.statusText
            )
        }
        if (isReorderHovering) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xE60284C7))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "松手调整位置",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }
        }
    }
}

@Composable
fun AlbumVolumeWindowScreen(
    app: SpatialApplication,
    volumeId: String,
    scope: WindowContainerScope
) {
    val lengthConverter = LocalPhysicalLengthConverter.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val managerState by app.volumeManager.state.collectAsState()
    val renderParams by app.sceneState.params.collectAsState()
    val album = managerState.albumVolumes.firstOrNull { it.volumeId == volumeId }

    VolumetricWindowLifecycleEffects(
        app = app,
        volumeId = volumeId,
        isVolumeMissing = (album == null && !managerState.isSuspendedForImmersive),
        isSuspended = album?.isSuspended == true,
        isViewingPhoto = !renderParams.activePhotoPath.isNullOrBlank()
    )

    if (album == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    val isSuspended = album.isSuspended
    LaunchedEffect(album.isAutoPlay, album.slideIntervalSec, album.photoPaths.size, isSuspended) {
        if (album.isAutoPlay && album.photoPaths.size > 1 && !isSuspended) {
            while (true) {
                delay(album.slideIntervalSec * 1000L)
                app.volumeManager.stepAlbumSlide(volumeId, +1)
            }
        }
    }

    val controllerScope = rememberCoroutineScope()
    var meshLoadedTick by remember(volumeId) { mutableIntStateOf(0) }
    val sceneController = remember(volumeId) {
        VolumetricPhotoSceneController(controllerScope, onMeshLoaded = { meshLoadedTick += 1 })
    }
    DisposableEffect(sceneController) {
        onDispose { sceneController.dispose() }
    }

    val activePath = album.currentPhotoPath ?: return
    val currentAspect = remember(activePath) {
        ProjectiveMeshRenderUtils.readOrientedAspectRatio(File(activePath))
    }
    val nomW = (SLOT_UNIT_H.value * currentAspect).coerceIn(200f, 880f).dp
    val nomH = SLOT_UNIT_H
    val nomD = SLOT_UNIT_D

    var isSnappingSize by remember(volumeId) { mutableStateOf(false) }
    var measuredWidthDp by remember(volumeId) {
        mutableStateOf(configuration.screenWidthDp.takeIf { it > 0 }?.dp ?: Dp.Unspecified)
    }
    var measuredHeightDp by remember(volumeId) {
        mutableStateOf(configuration.screenHeightDp.takeIf { it > 0 }?.dp ?: Dp.Unspecified)
    }
    LaunchedEffect(volumeId, nomW.value.toInt(), nomH.value.toInt()) {
        val alreadyWOk = measuredWidthDp != Dp.Unspecified &&
            kotlin.math.abs(measuredWidthDp.value - nomW.value) <= 6f
        val alreadyHOk = measuredHeightDp != Dp.Unspecified &&
            kotlin.math.abs(measuredHeightDp.value - nomH.value) <= 6f
        if (alreadyWOk && alreadyHOk) {
            isSnappingSize = false
            return@LaunchedEffect
        }
        isSnappingSize = true
        val targetWPx = with(density) { nomW.roundToPx() }
        val targetHPx = with(density) { nomH.roundToPx() }
        delay(50L)
        val startMs = System.currentTimeMillis()
        var lastResizeAttemptMs = 0L
        var attempts = 0
        while (System.currentTimeMillis() - startMs < 1200L) {
            val now = System.currentTimeMillis()
            val wOk = measuredWidthDp != Dp.Unspecified &&
                kotlin.math.abs(measuredWidthDp.value - nomW.value) <= 6f
            val hOk = measuredHeightDp != Dp.Unspecified &&
                kotlin.math.abs(measuredHeightDp.value - nomH.value) <= 6f
            if (wOk && hOk && now - startMs >= 80L) {
                break
            }
            if ((!wOk || !hOk) &&
                (lastResizeAttemptMs == 0L || now - lastResizeAttemptMs >= 180L) &&
                attempts < 4
            ) {
                val ok = SpatialContainerUtils.resizeCurrentWindowContainer(context, targetWPx, targetHPx)
                Log.i(
                    "VolResize",
                    "AlbumVolume($volumeId) target=${nomW.value.toInt()}x${nomH.value.toInt()}dp (${targetWPx}x${targetHPx}px) measured=${measuredWidthDp.value}x${measuredHeightDp.value}dp attempt=${attempts + 1} ok=$ok"
                )
                lastResizeAttemptMs = now
                attempts += 1
            }
            delay(40L)
        }
        delay(40L)
        isSnappingSize = false
        Log.i("VolResize", "AlbumVolume($volumeId) snap released -> free resizable")
    }

    val constraintsModifier = with(scope) {
        if (isSnappingSize) {
            Modifier.windowConstraints(width = nomW, height = nomH, depth = nomD)
        } else {
            Modifier.windowConstraints(
                minWidth = 120.dp,
                minHeight = 120.dp,
                minDepth = 120.dp,
                maxWidth = Dp.Infinity,
                maxHeight = Dp.Infinity,
                maxDepth = Dp.Infinity
            )
        }
    }

    BoxWithConstraints(
        modifier = constraintsModifier
            .fillMaxSize()
            .clip(RoundedCornerShape(24.dp))
    ) {
        LaunchedEffect(maxWidth, maxHeight) {
            measuredWidthDp = maxWidth
            measuredHeightDp = maxHeight
        }
        val resizeRatio = minOf(maxWidth.value / nomW.value, maxHeight.value / nomH.value).coerceIn(0.25f, 12.0f)
        val cellWidthM = remember(maxWidth, lengthConverter) {
            lengthConverter.run { dpToLength(maxWidth, LengthUnit.Meters) }.coerceAtLeast(0.14f)
        }
        val cellHeightM = remember(maxHeight, lengthConverter) {
            lengthConverter.run { dpToLength(maxHeight, LengthUnit.Meters) }.coerceAtLeast(0.14f)
        }
        val cellDepthM = remember(resizeRatio, lengthConverter) {
            lengthConverter.run { dpToLength(nomD * resizeRatio, LengthUnit.Meters) }.coerceAtLeast(0.14f)
        }

        val show3D = !isSuspended && album.renderMode == SlotRenderMode.MODE_3D && !album.vmeshPath.isNullOrBlank() && !album.isGenerating
        val effectiveShowWireframe = !isSuspended && album.showWireframe
        val renderSlots = remember(
            activePath, album.plyPath, album.vmeshPath, album.alphaPath,
            show3D, album.yawDeg, album.pitchDeg, album.localScale,
            album.offsetX, album.offsetY, album.offsetZ, cellWidthM, cellHeightM
        ) {
            listOf(
                VolumetricRenderSlot(
                    slotId = "album_slide",
                    photoPath = activePath,
                    plyPath = album.plyPath,
                    vmeshPath = album.vmeshPath,
                    alphaPath = album.alphaPath,
                    show3D = show3D,
                    yawDeg = album.yawDeg,
                    pitchDeg = album.pitchDeg,
                    localScale = album.localScale,
                    offsetX = album.offsetX,
                    offsetY = album.offsetY,
                    offsetZ = album.offsetZ,
                    cellCenterXM = 0f,
                    cellCenterYM = 0f,
                    cellWidthM = cellWidthM,
                    cellHeightM = cellHeightM
                )
            )
        }

        LaunchedEffect(isSuspended) {
            if (isSuspended) {
                sceneController.setAllVisible(false)
            }
        }

        LaunchedEffect(renderSlots, effectiveShowWireframe, cellWidthM, cellHeightM, cellDepthM, meshLoadedTick) {
            sceneController.syncSlots(
                slots = renderSlots,
                showWireframe = effectiveShowWireframe,
                cellWidthM = cellWidthM,
                cellHeightM = cellHeightM,
                cellDepthM = cellDepthM
            )
        }

        SpatialView(
            modifier = Modifier.fillMaxSize(),
            initial = { content, _ ->
                val root = sceneController.initializeScene()
                content.addEntity(root)
                sceneController.syncSlots(
                    renderSlots, effectiveShowWireframe, cellWidthM, cellHeightM, cellDepthM
                )
            },
            update = { _, _ ->
                @Suppress("UNUSED_VARIABLE")
                val trigger = meshLoadedTick
                sceneController.syncSlots(
                    renderSlots, effectiveShowWireframe, cellWidthM, cellHeightM, cellDepthM
                )
            }
        )

        if (!isSuspended) {
            val (frontAugW, frontAugH) = computeFrontAugmentSize(maxWidth, maxHeight, is3DOnly = show3D)
            // Front-face Augment: puts Album 2D/Progress on exact same plane as 3D frontmost surface
            Augment(
                anchor = NormalizedPoint3D.Front,
                alignment = AugmentContentAlignment.Center,
                offset = DpOffset3D(0.dp, 0.dp, 0.dp),
                enableMaterialBackground = false,
                focusable = false
            ) {
                Box(
                    modifier = Modifier.size(width = frontAugW, height = frontAugH)
                ) {
                    // Header badge with album title + slide index
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp, start = 12.dp, end = 12.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xC80F172A))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "${album.albumName} · ${album.currentIndex + 1}/${album.photoPaths.size}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFF1F5F9),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Tap / double-tap + 2D/Progress layer
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 38.dp)
                            .background(Color(0x01000000), RoundedCornerShape(18.dp))
                            .pointerInput(volumeId, activePath, album.albumId) {
                                detectTapGestures(
                                    onTap = { app.volumeManager.cycleAlbumDisplayMode(volumeId) },
                                    onDoubleTap = {
                                        if (activePath.isNotBlank()) {
                                            app.openPhotoImmersiveFromVolume(activePath, album.albumId)
                                        }
                                    }
                                )
                            }
                    ) {
                        if (!show3D) {
                            TwoDOrProgressOverlay(
                                photoPath = activePath,
                                show2DImage = true,
                                isGenerating = album.isGenerating,
                                progress = album.generateProgress,
                                statusText = album.statusText
                            )
                        }
                    }
                }
            }

            // Minimal playback control bar anchored below BottomFront of the album volume
            VolumeAugmentToolbar {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    VolumeBarPill(label = "‹", onClick = { app.volumeManager.stepAlbumSlide(volumeId, -1) })
                    VolumeBarPill(
                        label = if (album.isAutoPlay) "暂停" else "播放",
                        accent = if (album.isAutoPlay) Color(0x5538BDF8) else Color(0x26FFFFFF),
                        borderColor = if (album.isAutoPlay) Color(0xCC38BDF8) else Color(0x38FFFFFF),
                        onClick = { app.volumeManager.toggleAlbumAutoPlay(volumeId) }
                    )
                    VolumeBarPill(label = "›", onClick = { app.volumeManager.stepAlbumSlide(volumeId, +1) })
                    VolumeBarPill(
                        label = "${album.slideIntervalSec}s",
                        onClick = { app.volumeManager.cycleAlbumSlideInterval(volumeId) }
                    )
                    VolumeBarPill(
                        label = if (album.isShuffle) "随机" else "顺序",
                        accent = if (album.isShuffle) Color(0x5538BDF8) else Color(0x26FFFFFF),
                        borderColor = if (album.isShuffle) Color(0xCC38BDF8) else Color(0x38FFFFFF),
                        onClick = { app.volumeManager.toggleAlbumShuffle(volumeId) }
                    )
                }
            }
        }
    }
}
