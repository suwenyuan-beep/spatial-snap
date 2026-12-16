package com.yuha.picosharpqnn

import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.Immersion
import com.pico.spatial.ui.foundation.dsl.Placement
import com.pico.spatial.ui.foundation.dsl.PlacementContext
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.VolumeAlignment
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.LocalSpatialContainerStateManager
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import com.pico.spatial.ui.platform.resize.CaptionBarType
import com.pico.spatial.ui.platform.resize.ContainerResizeRestriction
import com.pico.spatial.ui.platform.resize.ContainerResizeType
import com.pico.spatial.ui.platform.resize.VolumeBasePanelType
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.DropDirection
import com.yuha.picosharpqnn.ui.AlbumVolumeWindowScreen
import com.yuha.picosharpqnn.ui.GaussianStageScreen
import com.yuha.picosharpqnn.ui.MemoryCardWindowScreen
import com.yuha.picosharpqnn.ui.PhotoPreviewPlanarScreen
import com.yuha.picosharpqnn.ui.PhotoVolumeWindowScreen
import com.yuha.picosharpqnn.ui.SpatialCaptureStageScreen
import com.yuha.picosharpqnn.ui.SpatialGalleryDockBar
import com.yuha.picosharpqnn.ui.SpatialGalleryWallScreen
import com.yuha.picosharpqnn.ui.SpatialSplashScreen
import com.yuha.picosharpqnn.ui.executePendingVolumeOpenCommands
import kotlinx.coroutines.delay

private fun measureOrientedPhotoWindowSize(path: String?, maxSideDp: Dp = 1790.dp): Pair<Dp, Dp> {
    if (path.isNullOrBlank()) return maxSideDp to maxSideDp
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, opts)
    var w = opts.outWidth
    var h = opts.outHeight
    if (w <= 0 || h <= 0) return maxSideDp to maxSideDp

    val orientation = runCatching {
        ExifInterface(path).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
        orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
        orientation == ExifInterface.ORIENTATION_TRANSVERSE
    ) {
        val tmp = w
        w = h
        h = tmp
    }

    val aspect = (w.toFloat() / h.toFloat()).coerceIn(0.45f, 2.2f)
    val maxVal = maxSideDp.value
    return if (aspect >= 1f) {
        maxSideDp to (maxVal / aspect).coerceAtLeast(320f).dp
    } else {
        (maxVal * aspect).coerceAtLeast(320f).dp to maxSideDp
    }
}

private fun PlacementContext.resolveVolumePlacement(app: SpatialApplication?): Placement {
    val hint = app?.volumeManager?.currentOpeningPlacementHint()
    val liveGallery = containers.lastOrNull {
        it.id == "GalleryWall" && (app == null || it.tag == app.sceneState.activeGalleryTag)
    } ?: containers.lastOrNull { it.id == "GalleryWall" }

    val chainedAnchor = hint?.anchorVolumeTag?.let { anchorTag ->
        containers.lastOrNull { it.tag == anchorTag }
    }
    val anchor = chainedAnchor ?: liveGallery
    if (anchor == null) {
        return Placement.none()
    }
    val offsetDp = (hint?.offsetDp ?: 24).dp
    return when (hint?.direction ?: DropDirection.RIGHT) {
        DropDirection.LEFT -> Placement.left(anchor, offset = offsetDp)
        DropDirection.RIGHT -> Placement.right(anchor, offset = offsetDp)
        DropDirection.TOP -> Placement.top(anchor, offset = offsetDp)
        DropDirection.BOTTOM -> Placement.bottom(anchor, offset = offsetDp)
    }
}

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        val appRef = scope.context.applicationContext as? SpatialApplication
        Stage(
            id = "PhotoStage",
            immersion = Immersion(0, 0, 100)
        ) {
            PicoTheme {
                GaussianStageScreen()
            }
        }
        Stage(
            id = "CaptureStage",
            immersion = Immersion(0, 0, 0)
        ) {
            PicoTheme {
                SpatialCaptureStageScreen()
            }
        }
        WindowContainer(
            id = "GalleryWall",
            form = Form.Planar,
            defaultSize = WindowContainerSize(0.72f, 0.48f, 0f, LengthUnit.Meters),
            resizeType = ContainerResizeType.ContentSize,
            enableMaterialBackground = false,
            defaultCaptionBarType = CaptionBarType.Default,
            placement = { Placement.none() }
        ) {
            PicoTheme {
                val app = LocalContext.current.applicationContext as SpatialApplication
                val galleryNavigator = LocalSpatialNavigator.current
                val instanceToken = remember { app.sceneState.claimPrimaryGalleryInstance() }
                val isPrimary = app.sceneState.isPrimaryGalleryInstance(instanceToken)

                if (!isPrimary) {
                    LaunchedEffect(Unit) {
                        runCatching { galleryNavigator.closeWindowContainer() }
                    }
                    return@PicoTheme
                }

                val renderParams by app.sceneState.params.collectAsState()
                val volumeOpenSignal by app.volumeManager.openSignal.collectAsState()
                LaunchedEffect(volumeOpenSignal) {
                    executePendingVolumeOpenCommands(app, galleryNavigator)
                }
                LaunchedEffect(renderParams.hasShownSplash) {
                    if (renderParams.hasShownSplash) {
                        delay(300L)
                        app.volumeManager.restorePersistedVolumesIfNeeded()
                    }
                }
                val isViewingPhoto = !renderParams.activePhotoPath.isNullOrBlank()
                val isSpatialCapture = renderParams.isSpatialCaptureMode
                LaunchedEffect(isViewingPhoto, isSpatialCapture) {
                    if (isSpatialCapture) {
                        app.volumeManager.suspendAllVolumesForImmersive(reopenGalleryOnExit = true)
                        runCatching { galleryNavigator.openStage("CaptureStage", StageStyle.Mixed) }
                        delay(150L)
                        if (app.sceneState.params.value.isSpatialCaptureMode &&
                            app.sceneState.isPrimaryGalleryInstance(instanceToken)
                        ) {
                            app.sceneState.markClosingGalleryForDock()
                            app.sceneState.clearGalleryInstance()
                            runCatching { galleryNavigator.closeWindowContainer() }
                        }
                    } else if (isViewingPhoto) {
                        app.volumeManager.suspendAllVolumesForImmersive(reopenGalleryOnExit = true)
                        if (app.sceneState.tryBeginStageOpen()) {
                            val style = if (app.sceneState.params.value.darkImmersionLevel >= 0.95f) {
                                StageStyle.Full
                            } else {
                                StageStyle.Mixed
                            }
                            runCatching { galleryNavigator.openStage("PhotoStage", style) }
                        }
                        delay(150L)
                        if (!app.sceneState.params.value.activePhotoPath.isNullOrBlank() &&
                            app.sceneState.isPrimaryGalleryInstance(instanceToken)
                        ) {
                            app.sceneState.markClosingGalleryForDock()
                            app.sceneState.clearGalleryInstance()
                            runCatching { galleryNavigator.closeWindowContainer() }
                        }
                    }
                }

                val containerStateManager = LocalSpatialContainerStateManager.current
                val isOnstage by containerStateManager.isOnstage
                var hasBeenOnstage by remember { mutableStateOf(false) }
                LaunchedEffect(isOnstage) {
                    if (isOnstage) {
                        hasBeenOnstage = true
                        app.sceneState.clearClosingGalleryForDock()
                        app.sceneState.setGalleryWindowVisible(true)
                    } else if (hasBeenOnstage) {
                        app.sceneState.setGalleryWindowVisible(false)
                    }
                }
                DisposableEffect(Unit) {
                    onDispose {
                        val wasPrimary = app.sceneState.isPrimaryGalleryInstance(instanceToken)
                        app.sceneState.releaseGalleryInstance(instanceToken)
                        app.sceneState.registerGalleryOrigin(null)
                        if (wasPrimary) {
                            val closedForDock = app.sceneState.consumeClosingGalleryForDock()
                            if (!closedForDock &&
                                hasBeenOnstage &&
                                app.sceneState.params.value.activePhotoPath.isNullOrBlank() &&
                                !app.sceneState.params.value.isSpatialCaptureMode &&
                                !app.volumeManager.state.value.hasAnyVolumes
                            ) {
                                app.voiceManager.stopPlayback()
                                app.bgmPlayer.stop()
                                android.os.Process.killProcess(android.os.Process.myPid())
                            }
                        }
                    }
                }

                val containerScope = this
                Box(
                    modifier = with(containerScope) {
                        Modifier.windowConstraints(width = 860.dp, height = 560.dp)
                    }.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    SpatialView(
                        modifier = Modifier
                            .size(1.dp)
                            .align(Alignment.Center),
                        initial = { content, _ ->
                            app.sceneState.registerGalleryOrigin(content.localSpatialCoordinateSpace.origin)
                        }
                    )
                    if (!renderParams.hasShownSplash) {
                        SpatialSplashScreen(
                            onFinished = { app.sceneState.markSplashFinished() }
                        )
                    } else {
                        SpatialGalleryWallScreen(
                            onSelectPhoto = { photo, albumId ->
                                app.openPhotoOnStageRight(
                                    photo = photo,
                                    albumId = albumId,
                                    spawnX = 0.0f,
                                    spawnY = 1.48f,
                                    spawnZ = -2.0f,
                                    initialScale = 1.90f
                                )
                            }
                        )
                    }
                }
            }
        }
        WindowContainer(
            id = "GalleryDock",
            form = Form.Planar,
            defaultSize = WindowContainerSize(0.75f, 0.12f, 0f, LengthUnit.Meters),
            resizeType = ContainerResizeType.ContentSize,
            enableMaterialBackground = false,
            defaultCaptionBarType = CaptionBarType.Default,
            placement = {
                val gallery = containers.firstOrNull { it.id == "GalleryWall" }
                if (gallery != null) {
                    Placement.bottom(gallery, offset = 20.dp)
                } else {
                    Placement.none()
                }
            }
        ) {
            PicoTheme {
                val app = LocalContext.current.applicationContext as SpatialApplication
                val dockNavigator = LocalSpatialNavigator.current
                val dockToken = remember { app.sceneState.claimPrimaryDockInstance() }
                val isPrimary = app.sceneState.isPrimaryDockInstance(dockToken)

                if (!isPrimary) {
                    LaunchedEffect(Unit) {
                        runCatching { dockNavigator.closeWindowContainer() }
                    }
                    return@PicoTheme
                }

                val containerStateManager = LocalSpatialContainerStateManager.current
                val isOnstage by containerStateManager.isOnstage
                var hasBeenOnstage by remember { mutableStateOf(false) }
                LaunchedEffect(isOnstage) {
                    app.sceneState.setDockOnstage(isOnstage)
                    if (isOnstage) {
                        hasBeenOnstage = true
                        app.sceneState.clearClosingDockForGallery()
                    }
                }
                DisposableEffect(Unit) {
                    onDispose {
                        val wasPrimary = app.sceneState.isPrimaryDockInstance(dockToken)
                        app.sceneState.setDockOnstage(false)
                        app.sceneState.releaseDockInstance(dockToken)
                        app.sceneState.registerDockOrigin(null)
                        if (wasPrimary) {
                            val closedForGallery = app.sceneState.consumeClosingDockForGallery()
                            if (!closedForGallery && hasBeenOnstage && !app.sceneState.params.value.activePhotoPath.isNullOrBlank()) {
                                app.exitImmersiveToGallery()
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .windowConstraints(width = 836.dp, height = 240.dp)
                        .fillMaxSize(),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    SpatialView(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 44.dp)
                            .size(4.dp),
                        initial = { content, _ ->
                            app.sceneState.registerDockOrigin(content.localSpatialCoordinateSpace.origin)
                        }
                    )
                    SpatialGalleryDockBar(
                        onSelectPhoto = { photo, albumId ->
                            app.openPhotoOnStageRight(
                                photo = photo,
                                albumId = albumId,
                                spawnX = 0.0f,
                                spawnY = 1.48f,
                                spawnZ = -2.0f,
                                initialScale = 1.90f
                            )
                        }
                    )
                }
            }
        }
        WindowContainer(
            id = "PhotoPreview",
            form = Form.Planar,
            defaultSize = WindowContainerSize(0.01f, 0.01f, 0f, LengthUnit.Meters),
            resizeType = ContainerResizeType.ContentSize,
            enableMaterialBackground = false,
            defaultCaptionBarType = CaptionBarType.AutomaticHide,
            placement = { Placement.none() }
        ) {
            PicoTheme {
                val app = LocalContext.current.applicationContext as SpatialApplication
                val lengthConverter = LocalPhysicalLengthConverter.current
                val previewNavigator = LocalSpatialNavigator.current
                val previewToken = remember { app.sceneState.claimPrimaryPhotoPreviewInstance() }
                val isPrimary = app.sceneState.isPrimaryPhotoPreviewInstance(previewToken)

                if (!isPrimary) {
                    LaunchedEffect(Unit) {
                        runCatching { previewNavigator.closeWindowContainer() }
                    }
                    return@PicoTheme
                }

                val maxSideDp = remember(lengthConverter) {
                    val metersPer1000Dp = lengthConverter.run { dpToLength(1000.dp, LengthUnit.Meters) }
                    if (metersPer1000Dp > 0.01f) {
                        ((1.5f / metersPer1000Dp) * 1000f).coerceIn(900f, 2200f).dp
                    } else {
                        1790.dp
                    }
                }
                val renderParams by app.sceneState.params.collectAsState()
                val activePath = renderParams.activePhotoPath
                val (targetW, targetH) = remember(activePath, maxSideDp) {
                    measureOrientedPhotoWindowSize(activePath, maxSideDp)
                }

                DisposableEffect(Unit) {
                    onDispose {
                        app.sceneState.releasePhotoPreviewInstance(previewToken)
                        app.sceneState.closePhotoPreviewPlanar()
                    }
                }

                val (probeW, probeH) = if (renderParams.isPhotoPreviewTransparentAnchor) {
                    1.dp to 1.dp
                } else {
                    targetW to targetH
                }
                Box(
                    modifier = Modifier
                        .windowConstraints(width = probeW, height = probeH)
                        .fillMaxSize()
                ) {
                    PhotoPreviewPlanarScreen()
                }
            }
        }
        WindowContainer(
            id = "SecondaryPhotoPreview",
            form = Form.Planar,
            defaultSize = WindowContainerSize(0.50f, 0.50f, 0f, LengthUnit.Meters),
            resizeType = ContainerResizeType.ContentSize,
            enableMaterialBackground = false,
            defaultCaptionBarType = CaptionBarType.Default,
            placement = {
                val primary = containers.firstOrNull { it.id == "PhotoPreview" }
                val gallery = containers.firstOrNull { it.id == "GalleryWall" }
                when {
                    primary != null -> Placement.right(primary, offset = 40.dp)
                    gallery != null -> Placement.right(gallery, offset = 136.dp)
                    else -> Placement.none()
                }
            }
        ) {
            PicoTheme {
                val app = LocalContext.current.applicationContext as SpatialApplication
                val secondaryNavigator = LocalSpatialNavigator.current
                val secondaryToken = remember { app.sceneState.claimPrimarySecondaryPreviewInstance() }
                val isPrimary = app.sceneState.isPrimarySecondaryPreviewInstance(secondaryToken)

                if (!isPrimary) {
                    LaunchedEffect(Unit) {
                        runCatching { secondaryNavigator.closeWindowContainer() }
                    }
                    return@PicoTheme
                }

                val renderParams by app.sceneState.params.collectAsState()
                val secPath = renderParams.secondaryPreviewPhotoPath
                val (targetW, targetH) = remember(secPath) {
                    measureOrientedPhotoWindowSize(secPath)
                }

                DisposableEffect(Unit) {
                    onDispose {
                        app.sceneState.releaseSecondaryPreviewInstance(secondaryToken)
                        if (app.pipeline.uiState.value.convertingPhotoPath !=
                            app.sceneState.params.value.secondaryPreviewPhotoPath
                        ) {
                            app.sceneState.closeSecondaryPhotoPreview()
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .windowConstraints(width = targetW, height = targetH)
                        .fillMaxSize()
                ) {
                    PhotoPreviewPlanarScreen(isSecondary = true)
                }
            }
        }
        WindowContainer(
            id = "MemoryCard",
            form = Form.Planar,
            defaultSize = WindowContainerSize(0.36f, 0.34f, 0f, LengthUnit.Meters),
            enableMaterialBackground = true,
            defaultCaptionBarType = CaptionBarType.Default,
            placement = { Placement.none() }
        ) {
            PicoTheme {
                MemoryCardWindowScreen()
            }
        }
        WindowContainer(
            id = "PhotoVolume",
            form = Form.Volumetric,
            properties = {
                defaultSize = WindowContainerSize(420.dp, 420.dp, 260.dp)
                resizeType = ContainerResizeType.Automatic
                defaultResizeRestriction = ContainerResizeRestriction.UniformResizable
                enableMaterialBackground = false
                volumeAlignment = VolumeAlignment.Gravity
                defaultVolumeBasePanelType = VolumeBasePanelType.Default
                defaultCaptionBarType = CaptionBarType.Default
                placement = { resolveVolumePlacement(appRef) }
            }
        ) {
            PicoTheme {
                val app = LocalContext.current.applicationContext as SpatialApplication
                val volumeId = remember(bundle) { bundle?.getString("volumeId").orEmpty() }
                PhotoVolumeWindowScreen(app = app, volumeId = volumeId, scope = this)
            }
        }
        WindowContainer(
            id = "AlbumVolume",
            form = Form.Volumetric,
            properties = {
                defaultSize = WindowContainerSize(420.dp, 420.dp, 260.dp)
                resizeType = ContainerResizeType.Automatic
                defaultResizeRestriction = ContainerResizeRestriction.UniformResizable
                enableMaterialBackground = false
                volumeAlignment = VolumeAlignment.Gravity
                defaultVolumeBasePanelType = VolumeBasePanelType.Default
                defaultCaptionBarType = CaptionBarType.Default
                placement = { resolveVolumePlacement(appRef) }
            }
        ) {
            PicoTheme {
                val app = LocalContext.current.applicationContext as SpatialApplication
                val volumeId = remember(bundle) { bundle?.getString("volumeId").orEmpty() }
                AlbumVolumeWindowScreen(app = app, volumeId = volumeId, scope = this)
            }
        }
    }
