package com.yuha.picosharpqnn.ui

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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.PhotoPreviewResult
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun PhotoDetailWindowScreen() {
    PhotoPreviewPlanarScreen()
}

@Composable
fun PhotoPreviewPlanarScreen(isSecondary: Boolean = false) {
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val navigator = LocalSpatialNavigator.current
    val uiState by app.pipeline.uiState.collectAsState()
    val renderParams by app.sceneState.params.collectAsState()
    val genProgress by app.sceneState.generatingProgress.collectAsState()

    val isWindowOpen = if (isSecondary) {
        renderParams.isSecondaryPreviewPlanarOpen
    } else {
        renderParams.isPhotoPreviewPlanarOpen
    }
    LaunchedEffect(isWindowOpen) {
        if (!isWindowOpen) {
            runCatching { navigator.closeWindowContainer() }
        }
    }
    if (!isWindowOpen) {
        Box(modifier = Modifier.size(1.dp))
        return
    }

    DisposableEffect(isSecondary) {
        onDispose {
            app.sceneState.registerPreviewOrigin(isSecondary, null)
        }
    }

    val photoPath = if (isSecondary) {
        renderParams.secondaryPreviewPhotoPath
    } else {
        renderParams.activePhotoPath ?: uiState.convertingPhotoPath
    }
    if (photoPath.isNullOrBlank()) {
        Box(modifier = Modifier.size(1.dp))
        return
    }

    if (!isSecondary && renderParams.isPhotoPreviewTransparentAnchor) {
        LaunchedEffect(
            renderParams.isPhotoPreviewTransparentAnchor,
            renderParams.pendingInstantPhotoPath,
            renderParams.pendingInstantPlyPath
        ) {
            delay(48L)
            var resolved = app.sceneState.resolvePlanarPoseInStage(fromSecondary = false)
            var frame = 0
            while (resolved == null && frame < 15) {
                delay(16L)
                resolved = app.sceneState.resolvePlanarPoseInStage(fromSecondary = false)
                frame++
            }
            app.completeInstantPlyFromTransparentPreview(resolved)
        }
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            SpatialView(
                modifier = Modifier.size(1.dp),
                initial = { content, _ ->
                    app.sceneState.registerPreviewOrigin(false, content.localSpatialCoordinateSpace.origin)
                }
            )
        }
        return
    }

    val activeFile = remember(photoPath) { File(photoPath) }
    var preview by remember(photoPath) { mutableStateOf<PhotoPreviewResult?>(null) }
    LaunchedEffect(photoPath) {
        preview = app.sceneState.loadPreviewBitmap(activeFile, maxDim = 1080)
    }

    val isGenerating = (uiState.isRunning && uiState.convertingPhotoPath == photoPath) ||
        (renderParams.isLoadingScene && renderParams.activePhotoPath == photoPath)
    val isOtherGenerating = uiState.isRunning &&
        !uiState.convertingPhotoPath.isNullOrBlank() &&
        uiState.convertingPhotoPath != photoPath
    val isQueued = isOtherGenerating && renderParams.queuedPhotoPath == photoPath

    val progressFraction = if (genProgress.photoPath == photoPath && genProgress.progress > 0f) {
        genProgress.progress
    } else {
        0.01f
    }
    val pct = if (genProgress.photoPath == photoPath && genProgress.percent > 0) {
        genProgress.percent
    } else {
        1
    }
    val prevPct = genProgress.percent.coerceIn(1, 99)

    val infiniteTransition = rememberInfiniteTransition(label = "planarOrb")
    val spinDeg by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "planarSpin"
    )
    val glowAlpha by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "planarGlow"
    )

    val borderBrush = Brush.linearGradient(
        colors = if (isGenerating) {
            listOf(
                Color(0xFF7DD3FC).copy(alpha = glowAlpha),
                Color.White.copy(alpha = glowAlpha)
            )
        } else {
            listOf(
                Color.White.copy(alpha = 0.48f),
                Color(0xFF7DD3FC).copy(alpha = 0.42f)
            )
        }
    )

    PicoTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(32.dp))
                .border(1.2.dp, borderBrush, RoundedCornerShape(32.dp))
                .clickable(enabled = !isGenerating && activeFile.exists()) {
                    if (isOtherGenerating) {
                        app.queuePhotoForGeneration(activeFile)
                    } else if (isSecondary) {
                        app.generateSecondaryPhotoInPlace(activeFile)
                    } else {
                        app.generateActivePhotoInPlace(activeFile, followPreviewPosition = true)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            SpatialView(
                modifier = Modifier.size(1.dp),
                initial = { content, _ ->
                    app.sceneState.registerPreviewOrigin(isSecondary, content.localSpatialCoordinateSpace.origin)
                }
            )
            val bmp = preview?.bitmap
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }

                if (isGenerating) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0x90080B12)),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(180.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.radialGradient(
                                        colors = listOf(
                                            Color(0xEA0B1220),
                                            Color(0xDC111827),
                                            Color(0xCC090D16)
                                        )
                                    )
                                )
                                .border(1.2.dp, Color(0x667DD3FC), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                                val strokeOuter = 8.dp.toPx()
                                val strokeInner = 2.5.dp.toPx()
                                val diameter = size.minDimension
                                val cx = size.width * 0.5f
                                val cy = size.height * 0.5f
                                val radius = (diameter - strokeOuter) * 0.5f

                                drawCircle(
                                    color = Color(0x2E7DD3FC),
                                    radius = radius - strokeOuter * 1.4f,
                                    center = Offset(cx, cy),
                                    style = Stroke(width = strokeInner)
                                )
                                drawCircle(
                                    color = Color(0x28FFFFFF),
                                    radius = radius,
                                    center = Offset(cx, cy),
                                    style = Stroke(width = strokeOuter)
                                )
                                drawArc(
                                    color = Color(0x44A5B4FC).copy(alpha = glowAlpha * 0.45f),
                                    startAngle = spinDeg,
                                    sweepAngle = 110f,
                                    useCenter = false,
                                    topLeft = Offset(cx - radius, cy - radius),
                                    size = Size(radius * 2f, radius * 2f),
                                    style = Stroke(width = strokeOuter * 0.55f, cap = StrokeCap.Round)
                                )

                                val sweep = (progressFraction * 360f).coerceIn(8f, 360f)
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
                                fontSize = 42.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                } else if (isQueued) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0x8C080B12)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(min = 240.dp, max = 340.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color(0xEA0F172A))
                                .border(1.dp, Color(0x707DD3FC), RoundedCornerShape(20.dp))
                                .padding(horizontal = 20.dp, vertical = 18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "等待生成中",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = "上一张完成后将自动开始",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0),
                                textAlign = TextAlign.Center
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x2838BDF8))
                                    .border(0.8.dp, Color(0x557DD3FC), RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = "前一张当前进度 $prevPct%",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFF7DD3FC)
                                )
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x2EFFFFFF))
                                    .border(0.8.dp, Color(0x48FFFFFF), RoundedCornerShape(999.dp))
                                    .clickable { app.cancelQueuedPhoto() }
                                    .padding(horizontal = 16.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = "取消排队",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White
                                )
                            }
                        }
                    }
                }
        }
    }
}
