package com.yuha.picosharpqnn.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.yuha.picosharpqnn.platform.SpatialApplication
import com.yuha.picosharpqnn.scene.ProjectiveMeshRenderUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

private class PlanarSplash3DController {
    companion object {
        private const val TAG = "PlanarSplash3D"
    }

    private var rootEntity: Entity? = null
    private var cardEntity: Entity? = null
    private var cardModel: ModelComponent? = null
    private var cardMesh: MeshResource? = null
    private var cardMaterial: UnlitMaterial? = null
    private var cardTexture: TextureResource? = null

    private var scanEntity: Entity? = null
    private var scanModel: ModelComponent? = null
    private var scanMesh: MeshResource? = null
    private var scanMaterial: UnlitMaterial? = null

    private var mountainEntity: Entity? = null
    private val mountainUnlitMaterials = mutableListOf<UnlitMaterial>()
    private var anchorCenter: Vector3 = Vector3(0f, 0f, 0f)
    private var anchorScale: Float = 1f
    private var isDisposed = false

    fun initializeRoot(): Entity {
        val root = Entity().apply {
            setName("PlanarSplash3DRoot")
        }
        ProjectiveMeshRenderUtils.applyTransform(
            entity = root,
            pos = anchorCenter,
            rot = Quat.identity(),
            scale = Vector3(anchorScale, anchorScale, anchorScale)
        )
        rootEntity = root
        return root
    }

    fun updateSpatialAnchor(center: Vector3, size: Vector3) {
        if (isDisposed) return
        if (center.isFinite()) {
            anchorCenter = center
        }
        if (size.isFinite() && abs(size.x) > 0.05f && abs(size.y) > 0.05f) {
            anchorScale = minOf(
                abs(size.x) * 0.96f / 0.40f,
                abs(size.y) * 0.96f / 0.30f
            ).coerceIn(0.5f, 2.2f)
        }
        rootEntity?.let { root ->
            ProjectiveMeshRenderUtils.applyTransform(
                entity = root,
                pos = anchorCenter,
                rot = Quat.identity(),
                scale = Vector3(anchorScale, anchorScale, anchorScale)
            )
        }
    }

    suspend fun loadAssets(context: Context): Boolean {
        val root = rootEntity ?: return false
        if (isDisposed) return false
        return try {
            val (loadedModel, photoBmp) = withContext(Dispatchers.IO) {
                val glbCache = File(context.cacheDir, "splash_mountain.glb")
                if (!glbCache.exists() || glbCache.length() < 1024L) {
                    context.assets.open("splash_mountain.glb").use { input ->
                        glbCache.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val modelEnt = runCatching { Entity.loadSuspend(glbCache) }
                    .onFailure { Log.w(TAG, "Splash GLB load failed: ${it.message}", it) }
                    .getOrNull()
                val bmp = runCatching {
                    context.assets.open("splash_mountain_2d.jpg").use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
                modelEnt to bmp
            }
            if (loadedModel == null || photoBmp == null) {
                runCatching { loadedModel?.destroy(true) }
                if (photoBmp != null && !photoBmp.isRecycled) photoBmp.recycle()
                return false
            }

            withContext(Dispatchers.Main.immediate) {
                if (isDisposed || rootEntity == null) {
                    runCatching { loadedModel.destroy(true) }
                    if (!photoBmp.isRecycled) photoBmp.recycle()
                    return@withContext false
                }

                clearChildrenOnly()

                val cardW = 0.40f
                val cardH = 0.30f
                val cMesh = runCatching { MeshResource.createVideoPanel(cardW, cardH, 0.016f) }
                    .getOrElse { MeshResource.createPlane(cardW, cardH, 0f) }
                val cTex = TextureResource.create(photoBmp)
                if (!photoBmp.isRecycled) photoBmp.recycle()

                val cMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setBaseColorTexture(cTex)
                    setDepthWrite(false)
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                    setOpacity(0f)
                }
                val cModel = ModelComponent(cMesh, cMat).apply {
                    isVisible = true
                }
                val cEntity = Entity().apply {
                    setName("PlanarSplash2DCard")
                    setParent(root)
                    components.set(cModel)
                }
                ProjectiveMeshRenderUtils.applyTransform(
                    cEntity,
                    Vector3(0f, 0f, 0.001f),
                    Quat.identity(),
                    Vector3(1f, 1f, 1f)
                )

                val sMesh = MeshResource.createPlane(0.38f, 0.006f, 0f)
                val sMat = runCatching { UnlitMaterial.create(BlendingMode.ADD) }
                    .getOrElse { UnlitMaterial.create(BlendingMode.TRANSPARENT) }
                    .apply {
                        setBaseColor(Color4(0.38f, 0.90f, 1.0f, 0.88f))
                        setDepthWrite(false)
                        setCullingMode(MaterialCullingMode.NONE)
                        setApplyToneMapping(false)
                    }
                val sModel = ModelComponent(sMesh, sMat).apply {
                    isVisible = false
                }
                val sEntity = Entity().apply {
                    setName("PlanarSplashScanBar")
                    setParent(root)
                    components.set(sModel)
                }
                ProjectiveMeshRenderUtils.applyTransform(
                    sEntity,
                    Vector3(0f, -0.14f, 0.004f),
                    Quat.identity(),
                    Vector3(1f, 1f, 1f)
                )

                loadedModel.setName("PlanarSplashMountain3D")
                ProjectiveMeshRenderUtils.findModelComponents(loadedModel).forEach { mc ->
                    for (i in 0 until mc.materials.size) {
                        when (val origMat = mc.materials[i]) {
                            is UnlitMaterial -> {
                                runCatching {
                                    origMat.setApplyToneMapping(false)
                                    origMat.setBaseColor(Color4(1.05f, 1.05f, 1.05f, 1f))
                                }
                            }
                            is PhysicallyBasedMaterial -> {
                                runCatching {
                                    val baseTex = origMat.getBaseColorTexture()
                                    val unlit = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
                                        setBaseColor(Color4(1.05f, 1.05f, 1.05f, 1f))
                                        setBaseColorTexture(baseTex)
                                        setDepthTest(true)
                                        setDepthWrite(true)
                                        setApplyToneMapping(false)
                                    }
                                    mc.materials[i] = unlit
                                    mountainUnlitMaterials.add(unlit)
                                }
                            }
                        }
                    }
                }
                loadedModel.setParent(root)
                ProjectiveMeshRenderUtils.applyTransform(
                    entity = loadedModel,
                    pos = Vector3(0f, -0.01f, 0.003f),
                    rot = Quat.identity(),
                    scale = Vector3(0.0001f, 0.0001f, 0.0001f)
                )

                cardEntity = cEntity
                cardModel = cModel
                cardMesh = cMesh
                cardMaterial = cMat
                cardTexture = cTex
                scanEntity = sEntity
                scanModel = sModel
                scanMesh = sMesh
                scanMaterial = sMat
                mountainEntity = loadedModel
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "loadAssets failed: ${t.message}", t)
            false
        }
    }

    fun updateFrame(cardAlpha: Float, scanT: Float, popT: Float) {
        if (isDisposed || rootEntity == null) return
        val alpha = cardAlpha.coerceIn(0f, 1f)
        val p = popT.coerceIn(0f, 1f)

        cardMaterial?.setOpacity(alpha)
        cardModel?.isVisible = alpha > 0.01f

        val showScan = scanT in 0.01f..0.99f && alpha > 0.05f
        scanModel?.isVisible = showScan
        scanEntity?.let { bar ->
            if (showScan) {
                ProjectiveMeshRenderUtils.applyTransform(
                    bar,
                    Vector3(0f, -0.14f + 0.28f * scanT, 0.004f),
                    Quat.identity(),
                    Vector3(1f, 1f, 1f)
                )
            }
        }

        mountainEntity?.let { mountain ->
            if (p <= 0.005f || alpha <= 0.01f) {
                ProjectiveMeshRenderUtils.applyTransform(
                    entity = mountain,
                    pos = Vector3(0f, -0.01f, 0.003f),
                    rot = Quat.identity(),
                    scale = Vector3(0.0001f, 0.0001f, 0.0001f)
                )
            } else {
                val xyScale = 0.36f
                val zScale = 0.010f + 0.20f * p
                ProjectiveMeshRenderUtils.applyTransform(
                    entity = mountain,
                    pos = Vector3(0f, -0.01f, 0.003f + 0.008f * p),
                    rot = Quat.identity(),
                    scale = Vector3(xyScale, xyScale, zScale)
                )
            }
        }
    }

    private fun clearChildrenOnly() {
        mountainEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        mountainEntity = null
        mountainUnlitMaterials.forEach { runCatching { it.close() } }
        mountainUnlitMaterials.clear()

        scanEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        scanEntity = null
        scanModel = null
        scanMesh?.let { runCatching { it.close() } }
        scanMesh = null
        scanMaterial?.let { runCatching { it.close() } }
        scanMaterial = null

        cardEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        cardEntity = null
        cardModel = null
        cardMesh?.let { runCatching { it.close() } }
        cardMesh = null
        cardMaterial?.let { runCatching { it.close() } }
        cardMaterial = null
        cardTexture?.let { runCatching { it.close() } }
        cardTexture = null
    }

    fun dispose() {
        isDisposed = true
        clearChildrenOnly()
        rootEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        rootEntity = null
    }
}

@Composable
fun SpatialSplashScreen(
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val scope = rememberCoroutineScope()
    val splashController = remember { PlanarSplash3DController() }

    val fallback2DBitmap = remember(context) {
        runCatching {
            context.assets.open("splash_mountain_2d.jpg").use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
    }

    var sceneInitialized by remember { mutableStateOf(false) }
    var use3DModel by remember { mutableStateOf(true) }
    var dismissed by remember { mutableStateOf(false) }
    var splashViewSizePx by remember { mutableStateOf(IntSize.Zero) }
    var assetsLoadedTick by remember { mutableIntStateOf(0) }

    val cardAlpha = remember { Animatable(0f) }
    val scanProgress = remember { Animatable(0f) }
    val pop3D = remember { Animatable(0f) }
    val titleAlpha = remember { Animatable(0f) }
    val progressBar = remember { Animatable(0f) }
    val exitAlpha = remember { Animatable(1f) }

    DisposableEffect(splashController) {
        onDispose {
            splashController.dispose()
        }
    }

    fun finishSplashNow() {
        if (dismissed) return
        dismissed = true
        scope.launch {
            exitAlpha.animateTo(0f, tween(durationMillis = 220, easing = FastOutSlowInEasing))
            splashController.dispose()
            onFinished()
        }
    }

    LaunchedEffect(sceneInitialized) {
        if (!sceneInitialized) return@LaunchedEffect

        launch {
            app.pipeline.refreshAssetsAndFiles()
            val photos = app.pipeline.uiState.value.photos
            app.memoryRepo.seedIfNeeded(photos)
            photos.sortedByDescending { it.lastModified() }.take(15).forEach { photo ->
                launch { app.sceneState.loadThumbnail(photo, maxDim = 360) }
            }
        }

        val ok3D = splashController.loadAssets(context)
        use3DModel = ok3D
        if (ok3D) {
            assetsLoadedTick += 1
        }

        // Phase 1: Fade in 2D mountain card + title
        coroutineScope {
            launch { cardAlpha.animateTo(1f, tween(durationMillis = 420, easing = FastOutSlowInEasing)) }
            launch { titleAlpha.animateTo(1f, tween(durationMillis = 420, easing = FastOutSlowInEasing)) }
        }
        if (dismissed) return@LaunchedEffect

        // Phase 2: Cyan depth scan beam across the mountain card
        coroutineScope {
            launch { scanProgress.animateTo(1f, tween(durationMillis = 620, easing = FastOutSlowInEasing)) }
            launch { progressBar.animateTo(0.45f, tween(durationMillis = 620, easing = LinearEasing)) }
        }
        if (dismissed) return@LaunchedEffect

        // Phase 3: 3D mountain GLB emerges toward the user (+Z) out of the 2D card
        coroutineScope {
            launch {
                pop3D.animateTo(
                    1f,
                    tween(durationMillis = 920, easing = CubicBezierEasing(0.16f, 1.0f, 0.30f, 1.0f))
                )
            }
            launch { progressBar.animateTo(1f, tween(durationMillis = 920, easing = LinearEasing)) }
        }
        if (dismissed) return@LaunchedEffect

        // Phase 4: Brief settle then smooth cross-fade into main gallery
        delay(320L)
        if (!dismissed) {
            dismissed = true
            coroutineScope {
                launch { cardAlpha.animateTo(0f, tween(durationMillis = 260, easing = FastOutSlowInEasing)) }
                launch { exitAlpha.animateTo(0f, tween(durationMillis = 280, easing = FastOutSlowInEasing)) }
            }
            splashController.dispose()
            onFinished()
        }
    }

    PicoTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .alpha(exitAlpha.value)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { finishSplashNow() },
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(560.dp)
                        .height(370.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (!use3DModel && fallback2DBitmap != null && !fallback2DBitmap.isRecycled) {
                        Image(
                            bitmap = fallback2DBitmap.asImageBitmap(),
                            contentDescription = "Spatial Snap Splash",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .width(520.dp)
                                .height(350.dp)
                                .alpha(cardAlpha.value)
                                .clip(RoundedCornerShape(22.dp))
                                .border(1.dp, Color.White.copy(alpha = 0.45f), RoundedCornerShape(22.dp))
                        )
                    }

                    SpatialView(
                        modifier = Modifier
                            .fillMaxSize()
                            .onSizeChanged { splashViewSizePx = it },
                        initial = { content, _ ->
                            val root = splashController.initializeRoot()
                            content.addEntity(root)
                            if (splashViewSizePx.width > 0 && splashViewSizePx.height > 0) {
                                val centerInSpatial = content.convertPosition(
                                    Vector3(splashViewSizePx.width * 0.5f, splashViewSizePx.height * 0.5f, 0f),
                                    ViewCoordinateSpace.Local,
                                    content.localSpatialCoordinateSpace
                                )
                                val sizeInSpatial = content.convertSize(
                                    Vector3(splashViewSizePx.width.toFloat(), splashViewSizePx.height.toFloat(), 0f),
                                    ViewCoordinateSpace.Local,
                                    content.localSpatialCoordinateSpace
                                )
                                splashController.updateSpatialAnchor(centerInSpatial, sizeInSpatial)
                            }
                            sceneInitialized = true
                            splashController.updateFrame(
                                cardAlpha = cardAlpha.value,
                                scanT = scanProgress.value,
                                popT = pop3D.value
                            )
                        },
                        update = { content, _ ->
                            @Suppress("UNUSED_VARIABLE")
                            val trigger = assetsLoadedTick
                            if (splashViewSizePx.width > 0 && splashViewSizePx.height > 0) {
                                val centerInSpatial = content.convertPosition(
                                    Vector3(splashViewSizePx.width * 0.5f, splashViewSizePx.height * 0.5f, 0f),
                                    ViewCoordinateSpace.Local,
                                    content.localSpatialCoordinateSpace
                                )
                                val sizeInSpatial = content.convertSize(
                                    Vector3(splashViewSizePx.width.toFloat(), splashViewSizePx.height.toFloat(), 0f),
                                    ViewCoordinateSpace.Local,
                                    content.localSpatialCoordinateSpace
                                )
                                splashController.updateSpatialAnchor(centerInSpatial, sizeInSpatial)
                            }
                            splashController.updateFrame(
                                cardAlpha = cardAlpha.value,
                                scanT = scanProgress.value,
                                popT = pop3D.value
                            )
                        }
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Bottom brand title & luminous progress bar aligned below the 3D stage box
                Column(
                    modifier = Modifier.alpha(titleAlpha.value),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = "瞬影空间",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        letterSpacing = 3.2.sp
                    )
                    Text(
                        text = "让每一张照片，跃然立体",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFD6E3F3),
                        letterSpacing = 0.8.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .width(168.dp)
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x2EFFFFFF))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(progressBar.value.coerceIn(0.05f, 1f))
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    Brush.horizontalGradient(
                                        colors = listOf(
                                            Color(0xFF38BDF8),
                                            Color(0xFF818CF8),
                                            Color(0xFFE0F2FE)
                                        )
                                    )
                                )
                        )
                    }
                }
            }
        }
    }
}
