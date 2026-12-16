package com.yuha.picosharpqnn.scene

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.ExifInterface
import android.util.Log
import com.pico.spatial.core.ecs.AnchorEntity
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import com.sharp.qnn.pipeline.QnnJni
import com.yuha.picosharpqnn.data.SpatialFxType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

data class PlyBounds(
    val mx: Float,
    val my: Float,
    val mz: Float,
    val zNear: Float,
    val zFar: Float,
    val xySpan: Float,
    val xSpan: Float,
    val ySpan: Float,
    val frontCx: Float,
    val frontCy: Float,
    val frontW: Float,
    val frontH: Float,
    val frontMaxSpan: Float,
    val vertexCount: Int
)

private data class ProjectiveMeshData(
    val preloadedMeshEntity: Entity?,
    val meshModel: MeshModel?,
    val vertCount: Int,
    val triCount: Int,
    val hdBitmap: Bitmap?
)

private data class QuadLoadResult(
    val resource: GaussianSplattingResource,
    val bounds: PlyBounds,
    val preloadedMeshEntity: Entity?,
    val meshModel: MeshModel?,
    val vertCount: Int,
    val triCount: Int,
    val hdBitmap: Bitmap?
)

private class ActiveSceneHolder {
    var pivotEntity: Entity? = null
    var splatFlipEntity: Entity? = null
    var splatEntity: Entity? = null
    var hdMeshEntity: Entity? = null
    var hitProxyEntity: Entity? = null
    var activeResource: GaussianSplattingResource? = null
    var hdMeshResource: MeshResource? = null
    var hdMeshMaterial: UnlitMaterial? = null
    var hdMeshTexture: TextureResource? = null
    var activeHitShape: ShapeResource? = null
    var activeHitMaterial: PhysicsMaterialResource? = null
    val wireframeMeshes = mutableListOf<MeshResource>()
    var wireframeMaterial: UnlitMaterial? = null
    var plaqueEntity: Entity? = null
    var plaqueModel: ModelComponent? = null
    var plaqueMesh: MeshResource? = null
    var plaqueMaterial: UnlitMaterial? = null
    var plaqueTexture: TextureResource? = null
    var plaqueKey: String = ""
    var frontHalfW: Float = 0.75f
    var frontHalfH: Float = 0.60f
    var loadedPlyPath: String? = null
}

private class FxParticleState(
    val entity: Entity,
    val model: ModelComponent,
    var x: Float,
    var y: Float,
    var z: Float,
    val speed: Float,
    val phase: Float,
    val swayAmp: Float,
    val baseScale: Float
)

class GaussianSceneController {

    companion object {
        private const val TAG = "GaussianScene"
        private const val FX_PARTICLE_COUNT = 140
        private const val ENABLE_IMMERSIVE_HD_MESH_OVERLAY = true
        const val SMART_FRAME_MAX_WIDTH_M = 1.60f
        const val SMART_FRAME_MAX_HEIGHT_M = 1.06f
    }

    private var rootEntity: Entity? = null
    private var headAnchorEntity: Entity? = null
    private var activeHolder: ActiveSceneHolder? = null
    private var dimBackdropEntity: Entity? = null
    private var dimBackdropModel: ModelComponent? = null
    private var dimBackdropMesh: MeshResource? = null
    private var dimBackdropMaterial: UnlitMaterial? = null
    private var vrBlackBackdropEntity: Entity? = null
    private var vrBlackBackdropModel: ModelComponent? = null
    private var vrBlackBackdropMesh: MeshResource? = null
    private var vrBlackBackdropMaterial: UnlitMaterial? = null

    private var cardHitEntity: Entity? = null
    private var cardHitShape: ShapeResource? = null
    private var cardHitMaterial: PhysicsMaterialResource? = null

    // Native 3D textured 2D photo plane (unrestricted up to 3.0m+ without ViewAttachment clipping)
    private var photoPlaneEntity: Entity? = null
    private var photoPlaneModel: ModelComponent? = null
    private var photoPlaneMesh: MeshResource? = null
    private var photoPlaneMaterial: UnlitMaterial? = null
    private var photoPlaneTexture: TextureResource? = null
    private var photoPlanePath: String? = null
    private var photoPlaneTexMaxDim: Int = 0
    private var photoPlaneWidthMeters: Float = 3.0f
    private var photoPlaneHeightMeters: Float = 2.0f

    // Native 3D floating % progress orb (renders cleanly on top of 3.0m Photo2DPlane)
    private var progressOrbEntity: Entity? = null
    private var progressOrbModel: ModelComponent? = null
    private var progressOrbMesh: MeshResource? = null
    private var progressOrbMaterial: UnlitMaterial? = null
    private var progressOrbTexture: TextureResource? = null
    private var progressOrbLastPct: Int = -1

    // Reusable 3D spatial FX pool
    private var fxRootEntity: Entity? = null
    private var fxCurrentType: SpatialFxType = SpatialFxType.NONE
    private var fxPoolMesh: MeshResource? = null
    private var fxPoolTexture: TextureResource? = null
    private val fxPoolMaterials = mutableListOf<UnlitMaterial>()
    private val fxParticles = mutableListOf<FxParticleState>()
    private var fxClock = 0f
    private var fxHalfW = 1.04f
    private var fxHalfH = 0.78f

    // Native 3D Splash entities (2D mountain photo -> Tripo 3D mountain GLB emerge)
    private var splashRootEntity: Entity? = null
    private var splashCardEntity: Entity? = null
    private var splashCardModel: ModelComponent? = null
    private var splashCardMesh: MeshResource? = null
    private var splashCardMaterial: UnlitMaterial? = null
    private var splashCardTexture: TextureResource? = null
    private var splashScanEntity: Entity? = null
    private var splashScanModel: ModelComponent? = null
    private var splashScanMesh: MeshResource? = null
    private var splashScanMaterial: UnlitMaterial? = null
    private var splashTitleEntity: Entity? = null
    private var splashTitleModel: ModelComponent? = null
    private var splashTitleMesh: MeshResource? = null
    private var splashTitleMaterial: UnlitMaterial? = null
    private var splashTitleTexture: TextureResource? = null
    private var splashModelEntity: Entity? = null

    fun initializeScene(): Entity {
        val root = Entity().apply {
            setName("SharpGaussianSceneRoot")
        }
        applyTransform(
            entity = root,
            pos = Vector3(0f, 0f, 0f),
            rot = EulerAngles(0f, 0f, 0f).toQuat(),
            scale = Vector3(1f, 1f, 1f)
        )
        rootEntity = root

        // Previous 360-degree surrounding darkening sphere
        runCatching {
            val mesh = MeshResource.createSphere(7.0f)
            val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(0.01f, 0.015f, 0.035f, 0.50f))
                setDepthTest(true)
                setDepthWrite(false)
                setCullingMode(MaterialCullingMode.NONE)
                setApplyToneMapping(false)
            }
            val model = ModelComponent(mesh, mat).apply {
                isVisible = false
            }
            val backdrop = Entity().apply {
                setName("DarkImmersionBackdrop")
                setParent(root)
                components.set(model)
            }
            applyTransform(
                entity = backdrop,
                pos = Vector3(0f, 1.55f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(1f, 1f, 1f)
            )
            dimBackdropMesh = mesh
            dimBackdropMaterial = mat
            dimBackdropModel = model
            dimBackdropEntity = backdrop
        }.onFailure { err ->
            Log.w(TAG, "DarkImmersionBackdrop setup skipped: ${err.message}")
        }

        // Pure opaque black 360-degree VR void sphere (no passthrough, no translucent dimming)
        runCatching {
            val mesh = MeshResource.createSphere(30.0f)
            val mat = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
                setBaseColor(Color4(0f, 0f, 0f, 1f))
                setDepthTest(true)
                setDepthWrite(false)
                setCullingMode(MaterialCullingMode.NONE)
                setApplyToneMapping(false)
            }
            val model = ModelComponent(mesh, mat).apply {
                isVisible = false
            }
            val vrBlack = Entity().apply {
                setName("VrPureBlackBackdrop")
                setParent(root)
                components.set(model)
            }
            applyTransform(
                entity = vrBlack,
                pos = Vector3(0f, 1.55f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(1f, 1f, 1f)
            )
            vrBlackBackdropMesh = mesh
            vrBlackBackdropMaterial = mat
            vrBlackBackdropModel = model
            vrBlackBackdropEntity = vrBlack
        }.onFailure { err ->
            Log.w(TAG, "VrPureBlackBackdrop setup skipped: ${err.message}")
        }

        // Hit collider for interactive 2D stage photo preview card
        runCatching {
            val shape = ShapeResource.createBox(Vector3(0.60f, 0.60f, 0.06f))
            val mat = PhysicsMaterialResource(0.5f, 0.5f, 0.0f)
            val hit = Entity().apply {
                setName("PhotoCard2DHitBox")
                setParent(root)
                components.set(CollisionComponent(listOf(shape), mat))
                components.set(InteractableComponent())
            }
            applyTransform(
                entity = hit,
                pos = Vector3(0f, -50f, 0f),
                rot = Quat.identity(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            cardHitShape = shape
            cardHitMaterial = mat
            cardHitEntity = hit
        }.onFailure { err ->
            Log.w(TAG, "PhotoCard2DHitBox setup skipped: ${err.message}")
        }

        fxRootEntity = Entity().apply {
            setName("SpatialFxRoot")
            setParent(root)
        }
        applyTransform(
            entity = fxRootEntity!!,
            pos = Vector3(0f, -50f, 0f),
            rot = EulerAngles(0f, 0f, 0f).toQuat(),
            scale = Vector3(0.0001f, 0.0001f, 0.0001f)
        )

        runCatching {
            val cameraAnchor = AnchorEntity(AnchorTarget.createCameraTarget()).apply {
                setName("LiveHeadCameraAnchor")
            }
            headAnchorEntity = cameraAnchor
        }.onFailure { err ->
            Log.w(TAG, "Live head camera anchor setup skipped: ${err.message}")
        }

        return root
    }

    fun headAnchor(): Entity? = headAnchorEntity

    fun cardHitProxyEntity(): Entity? = cardHitEntity

    fun setSpatialFx(fxType: SpatialFxType) {
        if (fxCurrentType == fxType) return
        clearFxPool()
        fxCurrentType = fxType
        if (fxType == SpatialFxType.NONE) return
        val fxRoot = fxRootEntity ?: return

        runCatching {
            val (planeW, planeH) = when (fxType) {
                SpatialFxType.SNOW -> 0.036f to 0.036f
                SpatialFxType.FIREFLIES -> 0.068f to 0.068f
                SpatialFxType.PETALS -> 0.046f to 0.046f
                SpatialFxType.RAIN -> 0.016f to 0.20f
                SpatialFxType.AUTUMN_LEAVES -> 0.068f to 0.068f
                SpatialFxType.BOKEH -> 0.135f to 0.135f
                SpatialFxType.STARDUST -> 0.056f to 0.056f
                SpatialFxType.SUN_DUST -> 0.032f to 0.032f
                SpatialFxType.CONFETTI -> 0.030f to 0.056f
                SpatialFxType.BUBBLES -> 0.072f to 0.072f
                SpatialFxType.EMBERS -> 0.040f to 0.040f
                SpatialFxType.NONE -> return
            }
            val mesh = MeshResource.createPlane(planeW, planeH, 0f)
            fxPoolMesh = mesh

            val fxBmp = createFxParticleBitmap(fxType)
            val tex = TextureResource.create(fxBmp)
            fxPoolTexture = tex
            if (!fxBmp.isRecycled) fxBmp.recycle()

            val palette = when (fxType) {
                SpatialFxType.SNOW -> listOf(
                    Color4(0.98f, 0.99f, 1.0f, 0.92f),
                    Color4(0.86f, 0.94f, 1.0f, 0.80f),
                    Color4(0.92f, 0.97f, 1.0f, 0.86f)
                )
                SpatialFxType.FIREFLIES -> listOf(
                    Color4(1.0f, 0.90f, 0.42f, 0.96f),
                    Color4(0.84f, 1.0f, 0.48f, 0.90f),
                    Color4(1.0f, 0.78f, 0.28f, 0.92f)
                )
                SpatialFxType.PETALS -> listOf(
                    Color4(1.0f, 0.78f, 0.88f, 0.92f),
                    Color4(1.0f, 0.90f, 0.94f, 0.90f),
                    Color4(0.99f, 0.68f, 0.80f, 0.88f)
                )
                SpatialFxType.RAIN -> listOf(
                    Color4(0.76f, 0.92f, 1.0f, 0.74f),
                    Color4(0.62f, 0.84f, 0.98f, 0.56f)
                )
                SpatialFxType.AUTUMN_LEAVES -> listOf(
                    Color4(0.98f, 0.52f, 0.16f, 0.94f),
                    Color4(0.98f, 0.76f, 0.20f, 0.92f),
                    Color4(0.88f, 0.28f, 0.16f, 0.90f)
                )
                SpatialFxType.BOKEH -> listOf(
                    Color4(1.0f, 0.84f, 0.52f, 0.44f),
                    Color4(0.58f, 0.86f, 1.0f, 0.38f),
                    Color4(0.96f, 0.72f, 0.94f, 0.38f)
                )
                SpatialFxType.STARDUST -> listOf(
                    Color4(0.98f, 0.96f, 1.0f, 0.96f),
                    Color4(0.72f, 0.90f, 1.0f, 0.92f),
                    Color4(1.0f, 0.88f, 0.64f, 0.92f)
                )
                SpatialFxType.SUN_DUST -> listOf(
                    Color4(1.0f, 0.93f, 0.74f, 0.72f),
                    Color4(1.0f, 0.86f, 0.58f, 0.58f)
                )
                SpatialFxType.CONFETTI -> listOf(
                    Color4(1.0f, 0.36f, 0.44f, 0.94f),
                    Color4(1.0f, 0.80f, 0.22f, 0.94f),
                    Color4(0.28f, 0.76f, 1.0f, 0.94f),
                    Color4(0.32f, 0.88f, 0.62f, 0.94f),
                    Color4(0.76f, 0.52f, 1.0f, 0.94f)
                )
                SpatialFxType.BUBBLES -> listOf(
                    Color4(0.84f, 0.96f, 1.0f, 0.76f),
                    Color4(0.96f, 0.86f, 1.0f, 0.72f),
                    Color4(0.80f, 1.0f, 0.94f, 0.72f)
                )
                SpatialFxType.EMBERS -> listOf(
                    Color4(1.0f, 0.56f, 0.16f, 0.96f),
                    Color4(1.0f, 0.34f, 0.12f, 0.92f),
                    Color4(1.0f, 0.82f, 0.34f, 0.94f)
                )
                SpatialFxType.NONE -> emptyList()
            }

            val useAdditive = fxType in setOf(
                SpatialFxType.FIREFLIES,
                SpatialFxType.BOKEH,
                SpatialFxType.STARDUST,
                SpatialFxType.SUN_DUST,
                SpatialFxType.EMBERS
            )
            palette.forEach { col ->
                val mat = if (useAdditive) {
                    runCatching { UnlitMaterial.create(BlendingMode.ADD) }
                        .getOrElse { UnlitMaterial.create(BlendingMode.TRANSPARENT) }
                } else {
                    UnlitMaterial.create(BlendingMode.TRANSPARENT)
                }.apply {
                    setBaseColor(col)
                    setBaseColorTexture(tex)
                    setDepthWrite(false)
                    setDepthTest(true)
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                }
                fxPoolMaterials.add(mat)
            }

            val rng = Random(42)
            for (i in 0 until FX_PARTICLE_COUNT) {
                val mat = fxPoolMaterials[i % fxPoolMaterials.size]
                val model = ModelComponent(mesh, mat).apply {
                    isVisible = true
                }
                val x = rng.nextFloat() * 2f - 1f
                val y = rng.nextFloat() * 2f - 1f
                val z = rng.nextFloat() * 1.105f - 0.715f
                val speed = when (fxType) {
                    SpatialFxType.SNOW -> 0.16f + rng.nextFloat() * 0.18f
                    SpatialFxType.FIREFLIES -> 0.08f + rng.nextFloat() * 0.12f
                    SpatialFxType.PETALS -> 0.18f + rng.nextFloat() * 0.18f
                    SpatialFxType.RAIN -> 1.55f + rng.nextFloat() * 0.75f
                    SpatialFxType.AUTUMN_LEAVES -> 0.20f + rng.nextFloat() * 0.18f
                    SpatialFxType.BOKEH -> 0.04f + rng.nextFloat() * 0.06f
                    SpatialFxType.STARDUST -> 0.08f + rng.nextFloat() * 0.12f
                    SpatialFxType.SUN_DUST -> 0.03f + rng.nextFloat() * 0.05f
                    SpatialFxType.CONFETTI -> 0.22f + rng.nextFloat() * 0.20f
                    SpatialFxType.BUBBLES -> 0.14f + rng.nextFloat() * 0.14f
                    SpatialFxType.EMBERS -> 0.26f + rng.nextFloat() * 0.24f
                    SpatialFxType.NONE -> 0f
                }
                val depthBias = ((z + 0.715f) / 1.105f).coerceIn(0f, 1f)
                val baseScale = (0.60f + rng.nextFloat() * 0.58f) * (0.80f + 0.42f * depthBias)
                val entity = Entity().apply {
                    setName("FxParticle_$i")
                    setParent(fxRoot)
                    components.set(model)
                }
                applyTransform(
                    entity = entity,
                    pos = Vector3(x * fxHalfW, y * fxHalfH, z),
                    rot = EulerAngles(0f, 0f, if (fxType == SpatialFxType.RAIN) -9f else 0f).toQuat(),
                    scale = Vector3(baseScale, baseScale, baseScale)
                )
                fxParticles.add(
                    FxParticleState(
                        entity = entity,
                        model = model,
                        x = x,
                        y = y,
                        z = z,
                        speed = speed,
                        phase = rng.nextFloat() * (2f * PI.toFloat()),
                        swayAmp = 0.05f + rng.nextFloat() * 0.10f,
                        baseScale = baseScale
                    )
                )
            }
            Log.i(TAG, "SpatialFX pool ready: $fxType ($FX_PARTICLE_COUNT particles, textured)")
        }.onFailure { err ->
            Log.w(TAG, "setSpatialFx($fxType) skipped: ${err.message}")
            clearFxPool()
        }
    }

    private fun createFxParticleBitmap(fxType: SpatialFxType): Bitmap {
        val sz = 128
        val cx = sz * 0.5f
        val cy = sz * 0.5f
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        when (fxType) {
            SpatialFxType.SNOW -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.46f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xCCFFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.46f, paint)
                paint.shader = null
                paint.color = 0xEEFFFFFF.toInt()
                paint.strokeWidth = 4.5f
                paint.strokeCap = Paint.Cap.ROUND
                for (k in 0 until 3) {
                    val ang = (k * 60.0) * PI / 180.0
                    val dx = (cos(ang) * sz * 0.34f).toFloat()
                    val dy = (sin(ang) * sz * 0.34f).toFloat()
                    canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, paint)
                }
            }
            SpatialFxType.FIREFLIES -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.48f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xE6FFF4B8.toInt(), 0x55FFD85A, 0x00FFD85A),
                    floatArrayOf(0f, 0.18f, 0.50f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.48f, paint)
            }
            SpatialFxType.PETALS -> {
                val path = Path().apply {
                    moveTo(cx, cy - 46f)
                    cubicTo(cx + 38f, cy - 28f, cx + 36f, cy + 28f, cx, cy + 44f)
                    cubicTo(cx - 36f, cy + 28f, cx - 38f, cy - 28f, cx, cy - 46f)
                    close()
                }
                paint.shader = RadialGradient(
                    cx, cy - 8f, 52f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xEEFFE4EE.toInt(), 0xAAFFD1E2.toInt()),
                    floatArrayOf(0f, 0.65f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawPath(path, paint)
            }
            SpatialFxType.RAIN -> {
                paint.shader = android.graphics.LinearGradient(
                    cx, 4f, cx, sz - 4f,
                    intArrayOf(0x00FFFFFF, 0xAAFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.30f, 0.78f, 1f),
                    Shader.TileMode.CLAMP
                )
                paint.strokeWidth = 10f
                paint.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(cx, 6f, cx, sz - 6f, paint)
            }
            SpatialFxType.AUTUMN_LEAVES -> {
                val leaf = Path().apply {
                    moveTo(cx, cy - 48f)
                    lineTo(cx + 12f, cy - 18f)
                    lineTo(cx + 42f, cy - 22f)
                    lineTo(cx + 22f, cy + 2f)
                    lineTo(cx + 38f, cy + 22f)
                    lineTo(cx + 10f, cy + 20f)
                    lineTo(cx + 3f, cy + 44f)
                    lineTo(cx - 3f, cy + 44f)
                    lineTo(cx - 10f, cy + 20f)
                    lineTo(cx - 38f, cy + 22f)
                    lineTo(cx - 22f, cy + 2f)
                    lineTo(cx - 42f, cy - 22f)
                    lineTo(cx - 12f, cy - 18f)
                    close()
                }
                paint.shader = RadialGradient(
                    cx, cy, 52f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xF0FFF0D8.toInt(), 0xCCFFD7A8.toInt()),
                    floatArrayOf(0f, 0.70f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawPath(leaf, paint)
            }
            SpatialFxType.BOKEH -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.46f,
                    intArrayOf(0x38FFFFFF, 0x48FFFFFF, 0x99FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.72f, 0.88f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.46f, paint)
            }
            SpatialFxType.STARDUST -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.44f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0x99FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.38f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.44f, paint)
                paint.shader = null
                paint.color = 0xFFFFFFFF.toInt()
                val star = Path().apply {
                    moveTo(cx, cy - 52f)
                    quadTo(cx + 4f, cy - 4f, cx + 52f, cy)
                    quadTo(cx + 4f, cy + 4f, cx, cy + 52f)
                    quadTo(cx - 4f, cy + 4f, cx - 52f, cy)
                    quadTo(cx - 4f, cy - 4f, cx, cy - 52f)
                    close()
                }
                canvas.drawPath(star, paint)
            }
            SpatialFxType.CONFETTI -> {
                paint.shader = android.graphics.LinearGradient(
                    24f, 10f, sz - 24f, sz - 10f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xF2FFFFFF.toInt(), 0xCCFFFFFF.toInt()),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(24f, 10f, sz - 24f, sz - 10f, 12f, 12f, paint)
            }
            SpatialFxType.BUBBLES -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.46f,
                    intArrayOf(0x0AFFFFFF, 0x18FFFFFF, 0x66FFFFFF, 0xE6FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.58f, 0.80f, 0.92f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.46f, paint)
                paint.shader = RadialGradient(
                    cx - sz * 0.16f, cy - sz * 0.16f, sz * 0.16f,
                    intArrayOf(0xF5FFFFFF.toInt(), 0x88FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx - sz * 0.16f, cy - sz * 0.16f, sz * 0.16f, paint)
            }
            SpatialFxType.EMBERS -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.46f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xF0FFE0A8.toInt(), 0x77FF7A28, 0x00FF4500),
                    floatArrayOf(0f, 0.22f, 0.56f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.46f, paint)
            }
            SpatialFxType.SUN_DUST, SpatialFxType.NONE -> {
                paint.shader = RadialGradient(
                    cx, cy, sz * 0.44f,
                    intArrayOf(0xEEFFFFFF.toInt(), 0x88FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.40f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, sz * 0.44f, paint)
            }
        }
        return bmp
    }

    fun stepSpatialFx(
        dtSec: Float,
        visible: Boolean,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        scale: Float,
        rotation: Quat = Quat.identity()
    ) {
        val fxRoot = fxRootEntity ?: return
        if (!visible || fxCurrentType == SpatialFxType.NONE || fxParticles.isEmpty()) {
            applyTransform(
                entity = fxRoot,
                pos = Vector3(0f, -50f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            return
        }

        val dt = dtSec.coerceIn(0.001f, 0.1f)
        fxClock += dt
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        applyTransform(
            entity = fxRoot,
            pos = Vector3(offsetX, heightY, distanceZ),
            rot = safeRot,
            scale = Vector3(scale, scale, scale)
        )

        val hw = fxHalfW.coerceAtLeast(0.40f)
        val hh = fxHalfH.coerceAtLeast(0.40f)
        fxParticles.forEach { p ->
            val edgeFade = (1f - ((kotlin.math.abs(p.y) - 0.74f).coerceAtLeast(0f) / 0.26f)).coerceIn(0.05f, 1f)
            val vy = p.speed * dt / hh
            val vx = p.speed * dt / hw
            when (fxCurrentType) {
                SpatialFxType.SNOW -> {
                    p.y -= vy
                    if (p.y < -1f) p.y = 1f
                    val px = p.x * hw + sin(fxClock * 1.1f + p.phase) * p.swayAmp * 1.4f
                    val py = p.y * hh
                    val pz = p.z + cos(fxClock * 0.8f + p.phase) * 0.06f
                    val spin = (fxClock * 28f + p.phase * 57f) % 360f
                    val s = p.baseScale * edgeFade
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, pz),
                        rot = EulerAngles(0f, 0f, spin).toQuat(),
                        scale = Vector3(s, s, s)
                    )
                }
                SpatialFxType.FIREFLIES -> {
                    val px = p.x * hw + sin(fxClock * 0.55f + p.phase) * 0.24f
                    val py = p.y * hh + sin(fxClock * 0.80f + p.phase * 1.3f) * 0.20f
                    val pz = p.z + cos(fxClock * 0.50f + p.phase) * 0.16f
                    val pulse = p.baseScale * (0.45f + 0.75f * (0.5f + 0.5f * sin(fxClock * 2.1f + p.phase)))
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, pz),
                        rot = EulerAngles(0f, 0f, 0f).toQuat(),
                        scale = Vector3(pulse, pulse, pulse)
                    )
                }
                SpatialFxType.PETALS -> {
                    p.y -= vy
                    p.x += vx * 0.28f
                    if (p.y < -1f) {
                        p.y = 1f
                        if (p.x > 1.05f) p.x = -1.0f
                    }
                    val sway = sin(fxClock * 1.6f + p.phase) * 0.14f
                    val spin = (fxClock * 65f + p.phase * 57f) % 360f
                    val s = p.baseScale * edgeFade
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(p.x * hw + sway, p.y * hh, p.z),
                        rot = EulerAngles(spin * 0.55f, spin, spin * 0.35f).toQuat(),
                        scale = Vector3(s, s, s)
                    )
                }
                SpatialFxType.RAIN -> {
                    p.y -= vy
                    p.x -= vx * 0.15f
                    if (p.y < -1.05f) {
                        p.y = 1.05f
                        if (p.x < -1.05f) p.x = 1.0f
                    }
                    val s = p.baseScale * edgeFade
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(p.x * hw, p.y * hh, p.z),
                        rot = EulerAngles(0f, 0f, -9f).toQuat(),
                        scale = Vector3(s, s, s)
                    )
                }
                SpatialFxType.AUTUMN_LEAVES -> {
                    p.y -= vy
                    p.x += sin(fxClock * 1.2f + p.phase) * 0.08f * dt
                    if (p.y < -1f) p.y = 1f
                    val sway = sin(fxClock * 1.35f + p.phase) * 0.18f
                    val spin = (fxClock * 50f + p.phase * 57f) % 360f
                    val s = p.baseScale * edgeFade
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(p.x * hw + sway, p.y * hh, p.z),
                        rot = EulerAngles(spin * 0.4f, spin * 0.7f, spin).toQuat(),
                        scale = Vector3(s, s, s)
                    )
                }
                SpatialFxType.BOKEH -> {
                    p.y += vy * 0.55f
                    if (p.y > 1f) p.y = -1f
                    val px = p.x * hw + sin(fxClock * 0.35f + p.phase) * 0.14f
                    val py = p.y * hh
                    val breath = p.baseScale * edgeFade * (0.80f + 0.30f * sin(fxClock * 1.1f + p.phase))
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, p.z),
                        rot = EulerAngles(0f, 0f, 0f).toQuat(),
                        scale = Vector3(breath, breath, breath)
                    )
                }
                SpatialFxType.STARDUST -> {
                    p.y += vy * 0.70f
                    if (p.y > 1f) p.y = -1f
                    val px = p.x * hw + sin(fxClock * 0.6f + p.phase) * 0.12f
                    val py = p.y * hh
                    val twinkle = p.baseScale * edgeFade * (0.35f + 0.85f * (0.5f + 0.5f * sin(fxClock * 3.2f + p.phase)))
                    val spin = (fxClock * 20f + p.phase * 40f) % 360f
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, p.z),
                        rot = EulerAngles(0f, 0f, spin).toQuat(),
                        scale = Vector3(twinkle, twinkle, twinkle)
                    )
                }
                SpatialFxType.SUN_DUST -> {
                    val px = p.x * hw + sin(fxClock * 0.42f + p.phase) * 0.16f
                    val py = p.y * hh + cos(fxClock * 0.35f + p.phase * 1.2f) * 0.14f
                    val pz = p.z + sin(fxClock * 0.30f + p.phase) * 0.10f
                    val shimmer = p.baseScale * (0.55f + 0.50f * (0.5f + 0.5f * sin(fxClock * 1.4f + p.phase)))
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, pz),
                        rot = EulerAngles(0f, 0f, 0f).toQuat(),
                        scale = Vector3(shimmer, shimmer, shimmer)
                    )
                }
                SpatialFxType.CONFETTI -> {
                    p.y -= vy
                    p.x += sin(fxClock * 1.5f + p.phase) * 0.09f * dt
                    if (p.y < -1f) {
                        p.y = 1f
                        if (p.x > 1.05f) p.x = -1.0f
                        if (p.x < -1.05f) p.x = 1.0f
                    }
                    val sway = sin(fxClock * 1.8f + p.phase) * 0.16f
                    val spin = (fxClock * 115f + p.phase * 57f) % 360f
                    val s = p.baseScale * edgeFade
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(p.x * hw + sway, p.y * hh, p.z + cos(fxClock * 1.2f + p.phase) * 0.05f),
                        rot = EulerAngles(spin * 0.85f, spin * 1.2f, spin * 0.65f).toQuat(),
                        scale = Vector3(s, s, s)
                    )
                }
                SpatialFxType.BUBBLES -> {
                    p.y += vy
                    if (p.y > 1f) p.y = -1f
                    val px = p.x * hw + sin(fxClock * 0.95f + p.phase) * 0.18f
                    val py = p.y * hh
                    val pz = p.z + cos(fxClock * 0.75f + p.phase) * 0.10f
                    val wobble = p.baseScale * edgeFade * (0.86f + 0.16f * sin(fxClock * 2.2f + p.phase))
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, pz),
                        rot = EulerAngles(0f, 0f, 0f).toQuat(),
                        scale = Vector3(wobble, wobble, wobble)
                    )
                }
                SpatialFxType.EMBERS -> {
                    p.y += vy
                    p.x += sin(fxClock * 2.1f + p.phase) * 0.12f * dt
                    if (p.y > 1f) {
                        p.y = -1f
                        if (p.x > 1.05f) p.x = -1.0f
                        if (p.x < -1.05f) p.x = 1.0f
                    }
                    val px = p.x * hw + sin(fxClock * 1.6f + p.phase) * 0.15f
                    val py = p.y * hh
                    val pz = p.z + cos(fxClock * 1.3f + p.phase) * 0.12f
                    val flicker = p.baseScale * edgeFade * (0.42f + 0.78f * (0.5f + 0.5f * sin(fxClock * 5.2f + p.phase)))
                    applyTransform(
                        entity = p.entity,
                        pos = Vector3(px, py, pz),
                        rot = EulerAngles(0f, 0f, 0f).toQuat(),
                        scale = Vector3(flicker, flicker, flicker)
                    )
                }
                SpatialFxType.NONE -> Unit
            }
        }
    }

    private fun clearFxPool() {
        fxParticles.forEach { p ->
            runCatching { p.entity.removeFromParent() }
            runCatching { p.entity.destroy(true) }
        }
        fxParticles.clear()
        fxPoolMaterials.forEach { runCatching { it.close() } }
        fxPoolMaterials.clear()
        fxPoolTexture?.let { runCatching { it.close() } }
        fxPoolTexture = null
        fxPoolMesh?.let { runCatching { it.close() } }
        fxPoolMesh = null
    }

    fun setDarkImmersion(
        level: Float,
        @Suppress("UNUSED_PARAMETER") anchorX: Float = 0f,
        @Suppress("UNUSED_PARAMETER") anchorY: Float = 1.55f,
        @Suppress("UNUSED_PARAMETER") anchorZ: Float = -2.0f,
        @Suppress("UNUSED_PARAMETER") facingRot: Quat = Quat.identity()
    ) {
        val clamped = if (level.isFinite()) level.coerceIn(0f, 1.0f) else 0f
        val isPureVrBlack = clamped >= 0.95f
        val isTranslucentDim = !isPureVrBlack && clamped > 0.02f

        dimBackdropModel?.let { model ->
            if (model.isVisible != isTranslucentDim) {
                model.isVisible = isTranslucentDim
            }
        }
        val backdrop = dimBackdropEntity
        if (isTranslucentDim && backdrop != null) {
            dimBackdropMaterial?.setBaseColor(Color4(0.01f, 0.015f, 0.035f, clamped))
            applyTransform(
                entity = backdrop,
                pos = Vector3(0f, 1.55f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(1f, 1f, 1f)
            )
        }

        vrBlackBackdropModel?.let { model ->
            if (model.isVisible != isPureVrBlack) {
                model.isVisible = isPureVrBlack
            }
        }
        val vrBlack = vrBlackBackdropEntity
        if (isPureVrBlack && vrBlack != null) {
            applyTransform(
                entity = vrBlack,
                pos = Vector3(0f, 1.55f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(1f, 1f, 1f)
            )
        }
    }

    fun attachHudEntity(hudEntity: Entity?) {
        val root = rootEntity ?: return
        val hud = hudEntity ?: return
        runCatching { hud.setParent(root) }
    }

    fun clearPhotoPlane() {
        photoPlanePath = null
        photoPlaneTexMaxDim = 0
        photoPlaneEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        photoPlaneEntity = null
        photoPlaneModel = null
        photoPlaneMesh?.let { runCatching { it.close() } }
        photoPlaneMesh = null
        photoPlaneMaterial?.let { runCatching { it.close() } }
        photoPlaneMaterial = null
        photoPlaneTexture?.let { runCatching { it.close() } }
        photoPlaneTexture = null
    }

    fun setPhotoPlane(photoPath: String, bitmap: Bitmap, origWidth: Int, origHeight: Int) {
        val root = rootEntity ?: return
        if (bitmap.isRecycled) return
        val incomingMaxDim = max(bitmap.width, bitmap.height)
        if (photoPlanePath == photoPath && photoPlaneEntity != null) {
            if (incomingMaxDim <= photoPlaneTexMaxDim) return
            runCatching {
                val newTex = TextureResource.create(bitmap)
                val oldTex = photoPlaneTexture
                photoPlaneMaterial?.setBaseColorTexture(newTex)
                photoPlaneTexture = newTex
                photoPlaneTexMaxDim = incomingMaxDim
                oldTex?.let { runCatching { it.close() } }
                Log.i(TAG, "Photo2DPlane texture upgraded in-place to ${bitmap.width}x${bitmap.height} for $photoPath")
            }.onFailure { err ->
                Log.w(TAG, "Photo2DPlane texture upgrade failed: ${err.message}")
            }
            return
        }
        clearPhotoPlane()
        runCatching {
            val wSrc = if (origWidth > 0) origWidth else bitmap.width
            val hSrc = if (origHeight > 0) origHeight else bitmap.height
            val aspect = if (wSrc > 0 && hSrc > 0) (wSrc.toFloat() / hSrc.toFloat()).coerceIn(0.45f, 2.2f) else 1f
            val boxAspect = SMART_FRAME_MAX_WIDTH_M / SMART_FRAME_MAX_HEIGHT_M
            val w: Float
            val h: Float
            if (aspect >= boxAspect) {
                w = SMART_FRAME_MAX_WIDTH_M
                h = SMART_FRAME_MAX_WIDTH_M / aspect
            } else {
                h = SMART_FRAME_MAX_HEIGHT_M
                w = SMART_FRAME_MAX_HEIGHT_M * aspect
            }
            val mesh = runCatching { MeshResource.createVideoPanel(w, h, 0.06f) }
                .getOrElse { MeshResource.createBox(Vector3(w, h, 0.004f), 0.04f) }
            val tex = TextureResource.create(bitmap)
            val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(1f, 1f, 1f, 1f))
                setBaseColorTexture(tex)
                setDepthWrite(false)
                setCullingMode(MaterialCullingMode.NONE)
                setApplyToneMapping(false)
                setOpacity(1f)
            }
            val model = ModelComponent(mesh, mat).apply {
                isVisible = false
            }
            val entity = Entity().apply {
                setName("Photo2DPlane")
                setParent(root)
                components.set(model)
            }
            applyTransform(
                entity = entity,
                pos = Vector3(0f, -50f, 0f),
                rot = Quat.identity(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            photoPlaneMesh = mesh
            photoPlaneTexture = tex
            photoPlaneMaterial = mat
            photoPlaneModel = model
            photoPlaneEntity = entity
            photoPlaneWidthMeters = w
            photoPlaneHeightMeters = h
            photoPlanePath = photoPath
            photoPlaneTexMaxDim = incomingMaxDim
            Log.i(TAG, "Photo2DPlane created: ${w}x${h}m (${bitmap.width}x${bitmap.height}) for $photoPath")
        }.onFailure { err ->
            Log.e(TAG, "setPhotoPlane failed: ${err.message}", err)
            clearPhotoPlane()
        }
    }

    fun updatePhotoPlaneTransform(
        visible: Boolean,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        scale: Float,
        rotation: Quat = Quat.identity(),
        alpha: Float = 1.0f,
        interactive2D: Boolean = false
    ) {
        val plane = photoPlaneEntity
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        val clampedAlpha = if (alpha.isFinite()) alpha.coerceIn(0f, 1f) else 1f
        if (!visible || clampedAlpha <= 0.01f || plane == null) {
            photoPlaneModel?.let { if (it.isVisible) it.isVisible = false }
            plane?.let {
                applyTransform(
                    entity = it,
                    pos = Vector3(0f, -50f, 0f),
                    rot = Quat.identity(),
                    scale = Vector3(0.0001f, 0.0001f, 0.0001f)
                )
            }
            cardHitEntity?.let { hit ->
                applyTransform(hit, Vector3(0f, -50f, 0f), Quat.identity(), Vector3(0.0001f, 0.0001f, 0.0001f))
            }
            return
        }
        photoPlaneModel?.let { if (!it.isVisible) it.isVisible = true }
        photoPlaneMaterial?.setOpacity(clampedAlpha)
        val safeScale = if (scale.isFinite()) scale.coerceIn(0.30f, 8.0f) else 1.0f
        applyTransform(
            entity = plane,
            pos = Vector3(offsetX, heightY, distanceZ),
            rot = safeRot,
            scale = Vector3(safeScale, safeScale, safeScale)
        )
        cardHitEntity?.let { hit ->
            if (interactive2D) {
                val hitScaleX = (photoPlaneWidthMeters * safeScale / 0.60f).coerceIn(0.5f, 8.0f)
                val hitScaleY = (photoPlaneHeightMeters * safeScale / 0.60f).coerceIn(0.5f, 8.0f)
                applyTransform(
                    entity = hit,
                    pos = Vector3(offsetX, heightY, distanceZ),
                    rot = safeRot,
                    scale = Vector3(hitScaleX, hitScaleY, safeScale.coerceIn(0.5f, 2.0f))
                )
            } else {
                applyTransform(hit, Vector3(0f, -50f, 0f), Quat.identity(), Vector3(0.0001f, 0.0001f, 0.0001f))
            }
        }
    }

    fun positionPhotoCardHud(
        hudEntity: Entity?,
        visible: Boolean,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        scale: Float,
        rotation: Quat = Quat.identity(),
        interactive2D: Boolean = false,
        cardWidthMeters: Float = 0.60f
    ) {
        val hud = hudEntity ?: return
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        if (!visible) {
            applyTransform(
                entity = hud,
                pos = Vector3(0f, -50f, 0f),
                rot = Quat.identity(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            cardHitEntity?.let { hit ->
                applyTransform(hit, Vector3(0f, -50f, 0f), Quat.identity(), Vector3(0.0001f, 0.0001f, 0.0001f))
            }
            return
        }
        val safeScale = if (scale.isFinite()) scale.coerceIn(0.35f, 3.40f) else 1.0f
        applyTransform(
            entity = hud,
            pos = Vector3(offsetX, heightY, distanceZ),
            rot = safeRot,
            scale = Vector3(safeScale, safeScale, safeScale)
        )
        cardHitEntity?.let { hit ->
            if (interactive2D) {
                val boxScale = (safeScale * 0.42f).coerceIn(0.45f, 1.60f)
                applyTransform(
                    entity = hit,
                    pos = Vector3(offsetX, heightY, distanceZ),
                    rot = safeRot,
                    scale = Vector3(boxScale, boxScale, safeScale.coerceIn(0.5f, 2.0f))
                )
            } else {
                applyTransform(hit, Vector3(0f, -50f, 0f), Quat.identity(), Vector3(0.0001f, 0.0001f, 0.0001f))
            }
        }
    }

    fun positionProgress3DHud(
        hudEntity: Entity?,
        visible: Boolean,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        scale: Float,
        rotation: Quat = Quat.identity()
    ) {
        val hud = hudEntity ?: return
        if (!visible) {
            applyTransform(
                entity = hud,
                pos = Vector3(0f, -50f, 0f),
                rot = Quat.identity(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            return
        }
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        val safeScale = if (scale.isFinite()) scale.coerceIn(0.30f, 8.0f) else 1.0f
        val orbScale = (safeScale * 1.55f).coerceIn(1.1f, 2.2f)
        val fwd = safeRot.rotateVector(Vector3(0f, 0f, 0.18f * safeScale))
        applyTransform(
            entity = hud,
            pos = Vector3(offsetX + fwd.x, heightY + fwd.y, distanceZ + fwd.z),
            rot = safeRot,
            scale = Vector3(orbScale, orbScale, orbScale)
        )
    }

    private fun renderProgressOrbBitmap(percent: Int, loadingOnly: Boolean = false): Bitmap {
        val size = 1024
        val s = size / 256f
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size * 0.5f
        val cy = size * 0.5f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(224, 10, 18, 34)
        }
        canvas.drawCircle(cx, cy, 120f * s, bgPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * s
            color = Color.argb(120, 255, 255, 255)
        }
        canvas.drawCircle(cx, cy, 118.5f * s, borderPaint)

        val ringRect = RectF(cx - 98f * s, cy - 98f * s, cx + 98f * s, cy + 98f * s)
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f * s
            color = Color.argb(56, 255, 255, 255)
        }
        canvas.drawArc(ringRect, 0f, 360f, false, trackPaint)

        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 18f * s
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(72, 56, 189, 248)
        }
        val sweep = if (loadingOnly) 280f else (360f * percent.coerceIn(1, 99) / 100f).coerceAtLeast(10f)
        canvas.drawArc(ringRect, -90f, sweep, false, glowPaint)

        val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 11f * s
            strokeCap = Paint.Cap.ROUND
            color = Color.rgb(56, 189, 248)
        }
        canvas.drawArc(ringRect, -90f, sweep, false, arcPaint)

        if (loadingOnly) {
            val loadingPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = 40f * s
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText("Loading", cx, cy + 14f * s, loadingPaint)
        } else {
            val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = 62f * s
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText("${percent.coerceIn(1, 99)}%", cx, cy + 12f * s, pctPaint)

            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = Color.rgb(203, 213, 225)
                textAlign = Paint.Align.CENTER
                textSize = 22f * s
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            }
            canvas.drawText("3D 生成中", cx, cy + 50f * s, subPaint)
        }
        return bmp
    }

    fun updateProgressOrb3D(
        visible: Boolean,
        percent: Int,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        scale: Float,
        rotation: Quat = Quat.identity(),
        loadingOnly: Boolean = false
    ) {
        if (!visible) {
            progressOrbModel?.let { if (it.isVisible) it.isVisible = false }
            progressOrbEntity?.let {
                applyTransform(
                    entity = it,
                    pos = Vector3(0f, -50f, 0f),
                    rot = Quat.identity(),
                    scale = Vector3(0.0001f, 0.0001f, 0.0001f)
                )
            }
            return
        }
        val root = rootEntity ?: return
        val clampedPct = percent.coerceIn(1, 99)
        val cacheKey = if (loadingOnly) -1 else clampedPct
        if (progressOrbEntity == null) {
            runCatching {
                val bmp = renderProgressOrbBitmap(clampedPct, loadingOnly)
                val mesh = MeshResource.createVideoPanel(0.48f, 0.48f, 0.24f)
                val tex = TextureResource.create(bmp)
                if (!bmp.isRecycled) bmp.recycle()
                val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setBaseColorTexture(tex)
                    setDepthTest(false)
                    setDepthWrite(false)
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                    setOpacity(1f)
                }
                val model = ModelComponent(mesh, mat).apply {
                    isVisible = true
                }
                val ent = Entity().apply {
                    setName("Progress3DOrb")
                    setParent(root)
                    components.set(model)
                }
                progressOrbMesh = mesh
                progressOrbTexture = tex
                progressOrbMaterial = mat
                progressOrbModel = model
                progressOrbEntity = ent
                progressOrbLastPct = cacheKey
            }.onFailure { err ->
                Log.w(TAG, "updateProgressOrb3D create failed: ${err.message}")
            }
        } else if (cacheKey != progressOrbLastPct) {
            runCatching {
                val bmp = renderProgressOrbBitmap(clampedPct, loadingOnly)
                val newTex = TextureResource.create(bmp)
                if (!bmp.isRecycled) bmp.recycle()
                val oldTex = progressOrbTexture
                progressOrbMaterial?.setBaseColorTexture(newTex)
                progressOrbTexture = newTex
                progressOrbLastPct = cacheKey
                oldTex?.let { runCatching { it.close() } }
            }.onFailure { err ->
                Log.w(TAG, "updateProgressOrb3D update failed: ${err.message}")
            }
        }
        val ent = progressOrbEntity ?: return
        progressOrbModel?.let { if (!it.isVisible) it.isVisible = true }
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        val safeScale = if (scale.isFinite()) scale.coerceIn(0.30f, 8.0f) else 1.0f
        val orbScale = (safeScale * 1.15f).coerceIn(0.85f, 1.80f)
        val fwd = safeRot.rotateVector(Vector3(0f, 0f, 0.25f * safeScale))
        applyTransform(
            entity = ent,
            pos = Vector3(offsetX + fwd.x, heightY + fwd.y, distanceZ + fwd.z),
            rot = safeRot,
            scale = Vector3(orbScale, orbScale, orbScale)
        )
    }

    fun positionCapsuleHud(
        hudEntity: Entity?,
        visible: Boolean,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        scale: Float,
        rotation: Quat = Quat.identity(),
        cardHalfHeightMeters: Float = 0.30f
    ) {
        val hud = hudEntity ?: return
        if (!visible) {
            applyTransform(
                entity = hud,
                pos = Vector3(0f, -50f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            return
        }
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        val fixedY = 1.12f
        val fwd = safeRot.rotateVector(Vector3(0f, 0f, 0.22f))
        applyTransform(
            entity = hud,
            pos = Vector3(offsetX + fwd.x, fixedY, distanceZ + fwd.z),
            rot = safeRot,
            scale = Vector3(1f, 1f, 1f)
        )
    }

    fun positionIntroCardHud(
        hudEntity: Entity?,
        visible: Boolean,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float
    ) {
        val hud = hudEntity ?: return
        if (!visible) {
            applyTransform(
                entity = hud,
                pos = Vector3(0f, -50f, 0f),
                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            return
        }
        applyTransform(
            entity = hud,
            pos = Vector3(offsetX, heightY + 0.08f, distanceZ + 0.48f),
            rot = EulerAngles(0f, 0f, 0f).toQuat(),
            scale = Vector3(1f, 1f, 1f)
        )
    }

    private fun decodeHdPhotoBitmap(photoFile: File, maxSide: Int = 3072): Bitmap? = runCatching {
        val rawBmp = BitmapFactory.decodeFile(photoFile.absolutePath) ?: return@runCatching null
        val orientation = runCatching {
            ExifInterface(photoFile.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
        }
        val oriented = if (!matrix.isIdentity) {
            Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
                .also { if (it !== rawBmp) rawBmp.recycle() }
        } else {
            rawBmp
        }
        val w = oriented.width
        val h = oriented.height
        if (max(w, h) > maxSide) {
            val ratio = maxSide.toFloat() / max(w, h).toFloat()
            val dstW = (w * ratio).toInt().coerceAtLeast(16)
            val dstH = (h * ratio).toInt().coerceAtLeast(16)
            Bitmap.createScaledBitmap(oriented, dstW, dstH, true)
                .also { if (it !== oriented) oriented.recycle() }
        } else {
            oriented
        }
    }.onFailure { err ->
        Log.w(TAG, "decodeHdPhotoBitmap failed for ${photoFile.name}: ${err.message}")
    }.getOrNull()

    private fun bitmapToRgbBytes(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h * 3)
        var j = 0
        for (c in px) {
            out[j++] = ((c ushr 16) and 0xFF).toByte()
            out[j++] = ((c ushr 8) and 0xFF).toByte()
            out[j++] = (c and 0xFF).toByte()
        }
        return out
    }

    private fun projectiveMeshCacheFiles(plyFile: File): Pair<File, File> {
        val dir = plyFile.parentFile ?: plyFile.absoluteFile.parentFile
        val base = plyFile.nameWithoutExtension.removeSuffix("_opt")
        return File(dir, "${base}_pmesh_v4.glb") to File(dir, "${base}_pmesh_v4.alpha")
    }

    private fun readAlphaMapFile(alphaFile: File): Triple<Int, Int, ByteArray>? = runCatching {
        if (!alphaFile.exists() || alphaFile.length() <= 8L) return@runCatching null
        val bytes = alphaFile.readBytes()
        if (bytes.size < 8) return@runCatching null
        val hdr = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val w = hdr.int
        val h = hdr.int
        if (w <= 0 || h <= 0 || bytes.size < 8 + w * h) return@runCatching null
        Triple(w, h, bytes.copyOfRange(8, 8 + w * h))
    }.getOrNull()

    private fun buildGuideRgbBytes(frontRawBmp: Bitmap, guideMax: Int = 512): Triple<ByteArray, Int, Int> {
        val fw = frontRawBmp.width
        val fh = frontRawBmp.height
        val guideBmp = if (max(fw, fh) > guideMax) {
            val ratio = guideMax.toFloat() / max(fw, fh).toFloat()
            Bitmap.createScaledBitmap(
                frontRawBmp,
                (fw * ratio).toInt().coerceAtLeast(16),
                (fh * ratio).toInt().coerceAtLeast(16),
                true
            )
        } else {
            frontRawBmp
        }
        val guideW = guideBmp.width
        val guideH = guideBmp.height
        val guideRgb = bitmapToRgbBytes(guideBmp)
        if (guideBmp !== frontRawBmp && !guideBmp.isRecycled) {
            guideBmp.recycle()
        }
        return Triple(guideRgb, guideW, guideH)
    }

    private fun findModelComponents(root: Entity): List<ModelComponent> {
        val out = mutableListOf<ModelComponent>()
        fun visit(e: Entity) {
            e.components.get<ModelComponent>()?.let { out.add(it) }
            for (child in e.getChildren()) {
                visit(child)
            }
        }
        visit(root)
        return out
    }

    private fun buildStraightAlphaBitmap(
        srcBmp: Bitmap,
        cliffAlphaMap: ByteArray,
        alphaW: Int,
        alphaH: Int
    ): Bitmap {
        val mw = srcBmp.width
        val mh = srcBmp.height
        val px = IntArray(mw * mh)
        srcBmp.getPixels(px, 0, mw, 0, 0, mw, mh)

        val rgba = ByteArray(mw * mh * 4)
        QnnJni.nativeApplyStraightAlphaMask(px, mw, mh, cliffAlphaMap, alphaW, alphaH, rgba, true)

        val outBmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = false
        }
        outBmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
        return outBmp
    }

    suspend fun loadPly(
        plyFile: File,
        scale: Float,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        rotation: Quat = Quat.identity(),
        targetFrontMeters: Float = 0.60f,
        photoFile: File? = null
    ): Result<PlyBounds> {
        if (!plyFile.exists() || plyFile.length() == 0L) {
            return Result.failure(IllegalArgumentException("PLY 文件不存在: ${plyFile.name}"))
        }

        return try {
            withContext(Dispatchers.Main) {
                clearActiveEntities()
            }

            val (resource, bounds, preloadedMeshEntity, builtMeshModel, vertCount, triCount, hdBitmap) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val boundsDeferred = async { computePlyBounds(plyFile) }
                    val resDeferred = async {
                        try {
                            Log.i(TAG, "Loading full PLY via FROM_STORAGE: ${plyFile.absolutePath}")
                            GaussianSplattingResource.load(plyFile.absolutePath, LoadType.FROM_STORAGE)
                        } catch (e: Throwable) {
                            Log.w(TAG, "FROM_STORAGE failed (${e.message}), retrying loadFromMemory...", e)
                            val bytes = plyFile.readBytes()
                            val direct = ByteBuffer.allocateDirect(bytes.size)
                            direct.put(bytes)
                            direct.flip()
                            GaussianSplattingResource.loadFromMemory(direct, "ply")
                        }
                    }
                    val meshDeferred = async {
                        var preloadedEntity: Entity? = null
                        var builtModel: MeshModel? = null
                        var vCount = 0
                        var tCount = 0
                        var decodedBmp: Bitmap? = null
                        if (ENABLE_IMMERSIVE_HD_MESH_OVERLAY && photoFile != null && photoFile.exists()) {
                            val frontRawBmp = decodeHdPhotoBitmap(photoFile, maxSide = 3072)
                            if (frontRawBmp != null) {
                                val (glbFile, alphaFile) = projectiveMeshCacheFiles(plyFile)
                                var cachedGuide: Triple<ByteArray, Int, Int>? = null
                                val hasCache = glbFile.exists() && glbFile.length() > 1024L &&
                                    alphaFile.exists() && alphaFile.length() > 8L
                                if (!hasCache) {
                                    val guide = buildGuideRgbBytes(frontRawBmp, guideMax = 512)
                                    cachedGuide = guide
                                    runCatching {
                                        QnnJni.nativeBuildProjectiveMeshGlb(
                                            basePlyPath = plyFile.absolutePath,
                                            outGlbPath = glbFile.absolutePath,
                                            outAlphaPath = alphaFile.absolutePath,
                                            maxGridSide = 512,
                                            guideRgb = guide.first,
                                            guideW = guide.second,
                                            guideH = guide.third
                                        )
                                    }.onFailure { err ->
                                        Log.w(TAG, "nativeBuildProjectiveMeshGlb failed: ${err.message}")
                                    }
                                }

                                if (glbFile.exists() && glbFile.length() > 1024L &&
                                    alphaFile.exists() && alphaFile.length() > 8L
                                ) {
                                    val alphaTriple = readAlphaMapFile(alphaFile)
                                    if (alphaTriple != null) {
                                        val tMesh0 = System.currentTimeMillis()
                                        val loaded = runCatching {
                                            Entity.loadSuspend(glbFile)
                                        }.onFailure { err ->
                                            Log.w(TAG, "Entity.loadSuspend(.glb) failed (${glbFile.name}): ${err.message}", err)
                                        }.getOrNull()
                                        val meshLoadMs = System.currentTimeMillis() - tMesh0
                                        if (loaded != null) {
                                            preloadedEntity = loaded
                                            Log.i(
                                                TAG,
                                                "Entity.loadSuspend(.glb) took ${meshLoadMs} ms for ${glbFile.name}"
                                            )
                                            decodedBmp = buildStraightAlphaBitmap(
                                                srcBmp = frontRawBmp,
                                                cliffAlphaMap = alphaTriple.third,
                                                alphaW = alphaTriple.first,
                                                alphaH = alphaTriple.second
                                            )
                                        }
                                    }
                                }

                                if (preloadedEntity == null) {
                                    val guide = cachedGuide ?: buildGuideRgbBytes(frontRawBmp, guideMax = 512)
                                    val meshTuple = runCatching {
                                        val arr = QnnJni.nativeBuildProjectiveMeshFromPly(
                                            plyFile.absolutePath,
                                            512,
                                            guide.first,
                                            guide.second,
                                            guide.third
                                        )
                                        val verts = arr?.getOrNull(0) as? FloatArray
                                        val idx = arr?.getOrNull(1) as? IntArray
                                        val alphaBytes = arr?.getOrNull(2) as? ByteArray
                                        val dims = arr?.getOrNull(3) as? IntArray
                                        if (verts != null && idx != null && verts.size >= 15 && idx.size >= 3 && alphaBytes != null) {
                                            Triple(verts to idx, alphaBytes, dims)
                                        } else {
                                            null
                                        }
                                    }.onFailure { err ->
                                        Log.w(TAG, "nativeBuildProjectiveMeshFromPly failed: ${err.message}")
                                    }.getOrNull()

                                    if (meshTuple != null) {
                                        val (meshPair, alphaBytes, dims) = meshTuple
                                        val (vertData, indices) = meshPair
                                        vCount = vertData.size / 5
                                        tCount = indices.size / 3
                                        val positions = ArrayList<Vector3>(vCount)
                                        val uvs = ArrayList<Vector2>(vCount)
                                        for (i in 0 until vCount) {
                                            val base = i * 5
                                            positions.add(Vector3(vertData[base], vertData[base + 1], vertData[base + 2]))
                                            uvs.add(Vector2(vertData[base + 3], 1f - vertData[base + 4]))
                                        }
                                        val idxList = ArrayList<Int>(indices.size)
                                        for (idxVal in indices) {
                                            idxList.add(idxVal)
                                        }
                                        builtModel = MeshModel(positions, idxList, null, null, uvs)
                                        decodedBmp = buildStraightAlphaBitmap(
                                            srcBmp = frontRawBmp,
                                            cliffAlphaMap = alphaBytes,
                                            alphaW = dims?.getOrNull(0) ?: 0,
                                            alphaH = dims?.getOrNull(1) ?: 0
                                        )
                                    }
                                }
                                if (!frontRawBmp.isRecycled) frontRawBmp.recycle()
                            }
                        }
                        ProjectiveMeshData(preloadedEntity, builtModel, vCount, tCount, decodedBmp)
                    }

                    val computedBounds = boundsDeferred.await()
                    val res = resDeferred.await()
                    val pm = meshDeferred.await()
                    QuadLoadResult(res, computedBounds, pm.preloadedMeshEntity, pm.meshModel, pm.vertCount, pm.triCount, pm.hdBitmap)
                }
            }

            val normScale = minOf(
                SMART_FRAME_MAX_WIDTH_M / bounds.frontW,
                SMART_FRAME_MAX_HEIGHT_M / bounds.frontH
            ).coerceIn(0.02f, 6.0f)
            Log.i(
                TAG,
                "PLY bounds: frontCenter=(${"%.3f".format(bounds.frontCx)}, ${"%.3f".format(bounds.frontCy)}), " +
                    "frontSize=${"%.3f".format(bounds.frontW)}x${"%.3f".format(bounds.frontH)}, normScale=${"%.3f".format(normScale)}, " +
                    "worldSize=${"%.2f".format(bounds.frontW * normScale)}x${"%.2f".format(bounds.frontH * normScale)}m, " +
                    "zNear=${"%.3f".format(bounds.zNear)}, zFar=${"%.3f".format(bounds.zFar)}, points=${bounds.vertexCount}"
            )

            withContext(Dispatchers.Main) {
                val tMain0 = System.currentTimeMillis()
                val root = rootEntity ?: error("Scene root not initialized")
                clearActiveEntities()

                fxHalfW = (bounds.frontW * normScale * 0.702f).coerceIn(0.55f, 1.76f)
                fxHalfH = (bounds.frontH * normScale * 0.702f).coerceIn(0.55f, 1.76f)
                Log.i(TAG, "Foreground-adaptive FX halfExtents=${"%.2f".format(fxHalfW)}x${"%.2f".format(fxHalfH)}m")

                val holder = ActiveSceneHolder().apply {
                    activeResource = resource
                    loadedPlyPath = plyFile.absolutePath
                }

                val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
                val pivot = Entity().apply {
                    setName("GaussianPivot_${plyFile.nameWithoutExtension}")
                    setParent(root)
                }
                applyTransform(
                    entity = pivot,
                    pos = Vector3(offsetX, heightY, distanceZ),
                    rot = safeRot,
                    scale = Vector3(scale, scale, scale)
                )

                val splatFlip = Entity().apply {
                    setName("GaussianFlip_${plyFile.nameWithoutExtension}")
                    setParent(pivot)
                }
                applyTransform(
                    entity = splatFlip,
                    pos = Vector3(0f, 0f, 0f),
                    rot = EulerAngles(180f, 0f, 0f).toQuat(),
                    scale = Vector3(normScale, normScale, normScale)
                )
                holder.splatFlipEntity = splatFlip

                val component = GaussianSplattingComponent().apply {
                    gaussianSplattingResource = resource
                    enablePerformanceMode = false
                }
                val splatEntity = Entity().apply {
                    setName("GaussianSplat_${plyFile.nameWithoutExtension}")
                    setParent(splatFlip)
                    components.set(component)
                }
                applyTransform(
                    entity = splatEntity,
                    pos = Vector3(-bounds.frontCx, -bounds.frontCy, -bounds.zNear),
                    rot = EulerAngles(0f, 0f, 0f).toQuat(),
                    scale = Vector3(1f, 1f, 1f)
                )

                if (preloadedMeshEntity != null && hdBitmap != null && !hdBitmap.isRecycled) {
                    val texW = hdBitmap.width
                    val texH = hdBitmap.height
                    runCatching {
                        val models = findModelComponents(preloadedMeshEntity)
                        if (models.isEmpty()) {
                            Log.w(TAG, "Entity.loadSuspend(.glb) returned no ModelComponent on Main for ${plyFile.name}")
                            runCatching { preloadedMeshEntity.destroy(true) }
                        } else {
                            val tTex0 = System.currentTimeMillis()
                            val texRes = TextureResource.create(hdBitmap)
                            val texCreateMs = System.currentTimeMillis() - tTex0

                            val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                                setBaseColor(Color4(1f, 1f, 1f, 1f))
                                setBaseColorTexture(texRes)
                                setDepthTest(false)
                                setDepthWrite(false)
                                setCullingMode(MaterialCullingMode.BACK)
                                setApplyToneMapping(false)
                            }
                            for (mc in models) {
                                if (mc.materials.size > 0) {
                                    mc.materials[0] = mat
                                } else {
                                    mc.materials.add(mat)
                                }
                            }
                            preloadedMeshEntity.setName("HdDepthMesh_${plyFile.nameWithoutExtension}")
                            preloadedMeshEntity.setParent(splatFlip)
                            applyTransform(
                                entity = preloadedMeshEntity,
                                pos = Vector3(-bounds.frontCx, -bounds.frontCy, -bounds.zNear),
                                rot = EulerAngles(0f, 0f, 0f).toQuat(),
                                scale = Vector3(1f, 1f, 1f)
                            )
                            holder.hdMeshEntity = preloadedMeshEntity
                            holder.hdMeshMaterial = mat
                            holder.hdMeshTexture = texRes
                            Log.i(
                                TAG,
                                "4K ProjectiveMesh attached cleanly (glb-entity): models=${models.size} tex=${texW}x${texH} " +
                                    "texCreate=${texCreateMs}ms totalMain=${System.currentTimeMillis() - tMain0}ms"
                            )
                        }
                    }.onFailure { err ->
                        runCatching { preloadedMeshEntity.destroy(true) }
                        Log.w(TAG, "4K ProjectiveMesh (glb-entity) attach failed, keeping backing 3DGS only: ${err.message}", err)
                    }
                    if (!hdBitmap.isRecycled) hdBitmap.recycle()
                } else if (builtMeshModel != null && hdBitmap != null && !hdBitmap.isRecycled) {
                    runCatching { preloadedMeshEntity?.destroy(true) }
                    val texW = hdBitmap.width
                    val texH = hdBitmap.height
                    runCatching {
                        val tMeshCreate0 = System.currentTimeMillis()
                        val meshRes = MeshResource.createWithMeshModel(
                            builtMeshModel,
                            name = "HdDepthMesh_${plyFile.nameWithoutExtension}"
                        )
                        val meshCreateMs = System.currentTimeMillis() - tMeshCreate0

                        val tTex0 = System.currentTimeMillis()
                        val texRes = TextureResource.create(hdBitmap)
                        val texCreateMs = System.currentTimeMillis() - tTex0

                        val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                            setBaseColor(Color4(1f, 1f, 1f, 1f))
                            setBaseColorTexture(texRes)
                            setDepthTest(false)
                            setDepthWrite(false)
                            setCullingMode(MaterialCullingMode.BACK)
                            setApplyToneMapping(false)
                        }
                        val meshEntity = Entity().apply {
                            setName("HdDepthMesh_${plyFile.nameWithoutExtension}")
                            setParent(splatFlip)
                            components.set(ModelComponent(meshRes, mat))
                        }
                        applyTransform(
                            entity = meshEntity,
                            pos = Vector3(-bounds.frontCx, -bounds.frontCy, -bounds.zNear),
                            rot = EulerAngles(0f, 0f, 0f).toQuat(),
                            scale = Vector3(1f, 1f, 1f)
                        )
                        holder.hdMeshEntity = meshEntity
                        holder.hdMeshResource = meshRes
                        holder.hdMeshMaterial = mat
                        holder.hdMeshTexture = texRes
                        Log.i(
                            TAG,
                            "4K ProjectiveMesh attached cleanly (meshModel): " +
                                "verts=$vertCount tris=$triCount tex=${texW}x${texH} " +
                                "meshAttach=${meshCreateMs}ms texCreate=${texCreateMs}ms totalMain=${System.currentTimeMillis() - tMain0}ms"
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "4K ProjectiveMesh attach failed, keeping backing 3DGS only: ${err.message}", err)
                    }
                    if (!hdBitmap.isRecycled) hdBitmap.recycle()
                } else {
                    runCatching { preloadedMeshEntity?.destroy(true) }
                    if (hdBitmap != null && !hdBitmap.isRecycled) hdBitmap.recycle()
                }

                // Enlarged collision volume wrapping the foreground & mid-depth scene
                runCatching {
                    val hitW = (bounds.frontW * normScale * 1.15f).coerceIn(1.05f, 2.20f)
                    val hitH = (bounds.frontH * normScale * 1.15f).coerceIn(1.05f, 2.20f)
                    val hitD = 0.90f
                    val shape = ShapeResource.createBox(Vector3(hitW, hitH, hitD))
                    val material = PhysicsMaterialResource(0.5f, 0.5f, 0.0f)
                    val hitBox = Entity().apply {
                        setName("GaussianHitBox_${plyFile.nameWithoutExtension}")
                        setParent(pivot)
                        components.set(CollisionComponent(listOf(shape), material))
                        components.set(InteractableComponent())
                    }
                    applyTransform(
                        entity = hitBox,
                        pos = Vector3(0f, 0f, -hitD * 0.35f),
                        rot = Quat.identity(),
                        scale = Vector3(1f, 1f, 1f)
                    )
                    holder.activeHitShape = shape
                    holder.activeHitMaterial = material
                    holder.hitProxyEntity = hitBox
                    Log.i(TAG, "GaussianHitBox size=${"%.2f".format(hitW)}x${"%.2f".format(hitH)}x${"%.2f".format(hitD)}")
                }.onFailure { err ->
                    Log.w(TAG, "HitBox attachment skipped: ${err.message}")
                }

                holder.pivotEntity = pivot
                holder.splatEntity = splatEntity
                holder.frontHalfW = (bounds.frontW * normScale * 0.5f).coerceIn(0.55f, 1.05f)
                holder.frontHalfH = (bounds.frontH * normScale * 0.5f).coerceIn(0.45f, 0.85f)
                activeHolder = holder
                Log.i(TAG, "GaussianSplattingComponent attached cleanly for ${plyFile.name}")
            }
            Result.success(bounds)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load PLY: ${t.message}", t)
            Result.failure(t)
        }
    }

    fun activeHitProxyEntity(): Entity? = activeHolder?.hitProxyEntity

    fun updateMemoryPlaque(
        visible: Boolean,
        dateLabel: String?,
        note: String?
    ) {
        val holder = activeHolder ?: return
        val cleanDate = dateLabel?.trim().orEmpty()
        val cleanNote = note?.trim().orEmpty()
        if (!visible || (cleanDate.isEmpty() && cleanNote.isEmpty())) {
            holder.plaqueModel?.let { if (it.isVisible) it.isVisible = false }
            return
        }

        val key = "$cleanDate\u0000$cleanNote"
        if (holder.plaqueEntity != null && holder.plaqueKey == key) {
            holder.plaqueModel?.let { if (!it.isVisible) it.isVisible = true }
            return
        }

        val pivot = holder.pivotEntity ?: return
        runCatching {
            val bmp = renderMemoryPlaqueBitmap(note = cleanNote, dateLabel = cleanDate)
            val tex = TextureResource.create(bmp)
            if (!bmp.isRecycled) bmp.recycle()

            val existingModel = holder.plaqueModel
            val existingMat = holder.plaqueMaterial
            if (holder.plaqueEntity != null && existingModel != null && existingMat != null) {
                val oldTex = holder.plaqueTexture
                existingMat.setBaseColorTexture(tex)
                holder.plaqueTexture = tex
                holder.plaqueKey = key
                existingModel.isVisible = true
                oldTex?.let { runCatching { it.close() } }
            } else {
                val planeW = (holder.frontHalfW * 2.0f * 0.96f).coerceIn(1.15f, 1.95f)
                val planeH = planeW * (240f / 1600f)
                val mesh = runCatching { MeshResource.createVideoPanel(planeW, planeH, 0f) }
                    .getOrElse { MeshResource.createPlane(planeW, planeH, 0f) }
                val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setBaseColorTexture(tex)
                    setDepthTest(true)
                    setDepthWrite(false)
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                }
                val model = ModelComponent(mesh, mat).apply {
                    isVisible = true
                }
                val plaque = Entity().apply {
                    setName("GaussianMemoryPlaque")
                    setParent(pivot)
                    components.set(model)
                }
                applyTransform(
                    entity = plaque,
                    pos = Vector3(0f, -holder.frontHalfH - planeH * 0.55f - 0.04f, 0.22f),
                    rot = Quat.identity(),
                    scale = Vector3(1f, 1f, 1f)
                )
                holder.plaqueMesh = mesh
                holder.plaqueMaterial = mat
                holder.plaqueTexture = tex
                holder.plaqueModel = model
                holder.plaqueEntity = plaque
                holder.plaqueKey = key
            }
        }.onFailure { err ->
            Log.w(TAG, "updateMemoryPlaque skipped: ${err.message}")
        }
    }

    private fun renderMemoryPlaqueBitmap(note: String, dateLabel: String): Bitmap {
        val w = 1600
        val h = 240
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(156, 10, 14, 24)
        }
        val bottomY = h - 16f

        if (note.isNotEmpty()) {
            val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(248, 250, 252)
                textSize = 34f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                setShadowLayer(4f, 0f, 1.5f, Color.argb(200, 0, 0, 0))
            }
            val maxLinePx = 900f
            val lines = mutableListOf<String>()
            var rem = note.replace("\r", "").replace("\n", " ").trim()
            while (rem.isNotEmpty() && lines.size < 2) {
                val count = notePaint.breakText(rem, true, maxLinePx, null).coerceAtLeast(1)
                if (lines.size == 1 && count < rem.length) {
                    val trimmedCount = (count - 1).coerceAtLeast(1)
                    lines.add(rem.substring(0, trimmedCount).trimEnd() + "…")
                    rem = ""
                } else {
                    lines.add(rem.substring(0, count).trimEnd())
                    rem = rem.substring(count).trimStart()
                }
            }
            if (lines.isNotEmpty()) {
                val maxW = lines.maxOf { notePaint.measureText(it) }
                val padX = 22f
                val padY = 14f
                val lineH = 42f
                val left = 16f
                val top = bottomY - lines.size * lineH - padY * 2f
                val rect = RectF(left, top, left + maxW + padX * 2f, bottomY)
                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.5f
                    color = Color.argb(72, 255, 255, 255)
                }
                canvas.drawRoundRect(rect, 22f, 22f, pillFill)
                canvas.drawRoundRect(rect, 22f, 22f, borderPaint)
                lines.forEachIndexed { idx, line ->
                    val yBase = top + padY + 32f + idx * lineH
                    canvas.drawText(line, left + padX, yBase, notePaint)
                }
            }
        }

        if (dateLabel.isNotEmpty()) {
            val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(253, 230, 138)
                textSize = 30f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setShadowLayer(4f, 0f, 1.5f, Color.argb(200, 0, 0, 0))
            }
            val maxDatePx = 500f
            val fitCount = datePaint.breakText(dateLabel, true, maxDatePx, null).coerceAtLeast(1)
            val dateStr = if (fitCount < dateLabel.length) {
                dateLabel.substring(0, (fitCount - 1).coerceAtLeast(1)).trimEnd() + "…"
            } else {
                dateLabel
            }
            val dateW = datePaint.measureText(dateStr)
            val padX = 20f
            val pillH = 56f
            val right = w - 16f
            val left = right - dateW - padX * 2f
            val top = bottomY - pillH
            val rect = RectF(left, top, right, bottomY)
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
                color = Color.argb(90, 252, 211, 77)
            }
            canvas.drawRoundRect(rect, 28f, 28f, pillFill)
            canvas.drawRoundRect(rect, 28f, 28f, borderPaint)
            canvas.drawText(dateStr, left + padX, top + 39f, datePaint)
        }

        return bmp
    }

    fun updateTransform(
        visible: Boolean,
        scale: Float,
        offsetX: Float,
        heightY: Float,
        distanceZ: Float,
        rotation: Quat = Quat.identity()
    ) {
        val pivot = activeHolder?.pivotEntity ?: return
        if (!visible) {
            applyTransform(
                entity = pivot,
                pos = Vector3(0f, -50f, 0f),
                rot = Quat.identity(),
                scale = Vector3(0.0001f, 0.0001f, 0.0001f)
            )
            return
        }
        val safeRot = if (rotation.isFinite()) rotation else Quat.identity()
        applyTransform(
            entity = pivot,
            pos = Vector3(offsetX, heightY, distanceZ),
            rot = safeRot,
            scale = Vector3(scale, scale, scale)
        )
    }

    fun clearActive() {
        clearActiveEntities()
    }

    private fun clearActiveEntities() {
        val holder = activeHolder ?: return
        activeHolder = null
        holder.hitProxyEntity?.let { h ->
            runCatching { h.removeFromParent() }
            runCatching { h.destroy(true) }
        }
        holder.plaqueEntity?.let { pq ->
            runCatching { pq.removeFromParent() }
            runCatching { pq.destroy(true) }
        }
        holder.hdMeshEntity?.let { hm ->
            runCatching { hm.removeFromParent() }
            runCatching { hm.destroy(true) }
        }
        holder.splatEntity?.let { s ->
            runCatching { s.removeFromParent() }
            runCatching { s.destroy(true) }
        }
        holder.splatFlipEntity?.let { f ->
            runCatching { f.removeFromParent() }
            runCatching { f.destroy(true) }
        }
        holder.pivotEntity?.let { pv ->
            runCatching { pv.removeFromParent() }
            runCatching { pv.destroy(true) }
        }
        holder.activeHitShape?.let { runCatching { it.close() } }
        holder.activeHitMaterial?.let { runCatching { it.close() } }
        holder.wireframeMeshes.forEach { runCatching { it.close() } }
        holder.wireframeMeshes.clear()
        holder.wireframeMaterial?.let { runCatching { it.close() } }
        holder.plaqueMesh?.let { runCatching { it.close() } }
        holder.plaqueMaterial?.let { runCatching { it.close() } }
        holder.plaqueTexture?.let { runCatching { it.close() } }
        holder.hdMeshResource?.let { runCatching { it.close() } }
        holder.hdMeshMaterial?.let { runCatching { it.close() } }
        holder.hdMeshTexture?.let { runCatching { it.close() } }
        holder.activeResource?.let { runCatching { it.close() } }
    }

    private fun attachHitBoxWireframe(
        hitBox: Entity,
        hitW: Float,
        hitH: Float,
        hitD: Float,
        holder: ActiveSceneHolder
    ) {
        val thickness = 0.008f
        val hx = hitW * 0.5f
        val hy = hitH * 0.5f
        val hz = hitD * 0.5f
        val meshX = MeshResource.createBox(Vector3(hitW, thickness, thickness), 0f)
        val meshY = MeshResource.createBox(Vector3(thickness, hitH, thickness), 0f)
        val meshZ = MeshResource.createBox(Vector3(thickness, thickness, hitD), 0f)
        holder.wireframeMeshes.add(meshX)
        holder.wireframeMeshes.add(meshY)
        holder.wireframeMeshes.add(meshZ)

        val wireMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
            setBaseColor(Color4(0.15f, 0.92f, 1.0f, 0.72f))
            setDepthTest(true)
            setDepthWrite(false)
            setCullingMode(MaterialCullingMode.NONE)
            setApplyToneMapping(false)
        }
        holder.wireframeMaterial = wireMat

        fun spawnEdge(name: String, mesh: MeshResource, pos: Vector3) {
            val edge = Entity().apply {
                setName(name)
                setParent(hitBox)
                components.set(ModelComponent(mesh, wireMat))
            }
            applyTransform(edge, pos = pos, rot = Quat.identity(), scale = Vector3(1f, 1f, 1f))
        }

        val signs = floatArrayOf(-1f, 1f)
        var idx = 0
        for (sy in signs) {
            for (sz in signs) {
                spawnEdge("HitWireX_${idx++}", meshX, Vector3(0f, sy * hy, sz * hz))
            }
        }
        for (sx in signs) {
            for (sz in signs) {
                spawnEdge("HitWireY_${idx++}", meshY, Vector3(sx * hx, 0f, sz * hz))
            }
        }
        for (sx in signs) {
            for (sy in signs) {
                spawnEdge("HitWireZ_${idx++}", meshZ, Vector3(sx * hx, sy * hy, 0f))
            }
        }
    }

    private fun applyTransform(entity: Entity, pos: Vector3, rot: Quat, scale: Vector3) {
        val tc = entity.components.get<TransformComponent>()
        if (tc != null) {
            tc.setPosition(pos)
            tc.setQuaternion(rot)
            tc.setScaleVector(scale)
        } else {
            entity.components.set(TransformComponent(pos, rot, scale))
        }
    }

    private fun computePlyBounds(plyFile: File): PlyBounds {
        val fallback = PlyBounds(0f, 0f, 3.0f, 1.2f, 4.5f, 3.5f, 3.0f, 2.5f, 0f, 0f, 2.0f, 2.0f, 2.0f, 0)
        return try {
            RandomAccessFile(plyFile, "r").use { raf ->
                val headerMax = minOf(4096L, raf.length()).toInt()
                val headerBytes = ByteArray(headerMax)
                raf.readFully(headerBytes)
                val headerText = String(headerBytes, Charsets.US_ASCII)
                val endMarker = "end_header\n"
                val endIdx = headerText.indexOf(endMarker)
                if (endIdx < 0) return fallback
                val dataOffset = (endIdx + endMarker.length).toLong()

                var vertexCount = 0
                var strideBytes = 0
                var inVertexElem = false
                for (rawLine in headerText.substring(0, endIdx).lineSequence()) {
                    val line = rawLine.trim()
                    if (line.startsWith("element ")) {
                        inVertexElem = line.startsWith("element vertex ")
                        if (inVertexElem) {
                            vertexCount = line.removePrefix("element vertex ").trim().toIntOrNull() ?: 0
                        }
                    } else if (inVertexElem && line.startsWith("property ")) {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 3) {
                            strideBytes += when (parts[1]) {
                                "float", "float32", "int", "int32", "uint", "uint32" -> 4
                                "double", "float64" -> 8
                                "short", "int16", "ushort", "uint16" -> 2
                                "uchar", "uint8", "char", "int8" -> 1
                                else -> 4
                            }
                        }
                    }
                }
                if (strideBytes < 12) strideBytes = 56
                if (vertexCount <= 0) {
                    vertexCount = ((raf.length() - dataOffset) / strideBytes).toInt()
                }
                if (vertexCount <= 0) return fallback

                val targetSamples = 2000
                val step = max(1, vertexCount / targetSamples)
                val xs = ArrayList<Float>(targetSamples + 16)
                val ys = ArrayList<Float>(targetSamples + 16)
                val zs = ArrayList<Float>(targetSamples + 16)
                val xyzBuf = ByteArray(12)
                val bb = ByteBuffer.wrap(xyzBuf).order(ByteOrder.LITTLE_ENDIAN)

                var idx = 0
                while (idx < vertexCount) {
                    val pos = dataOffset + idx.toLong() * strideBytes
                    if (pos + 12L > raf.length()) break
                    raf.seek(pos)
                    raf.readFully(xyzBuf)
                    bb.rewind()
                    val x = bb.float
                    val y = bb.float
                    val z = bb.float
                    if (x.isFinite() && y.isFinite() && z.isFinite()) {
                        xs.add(x)
                        ys.add(y)
                        zs.add(z)
                    }
                    idx += step
                }
                if (xs.isEmpty()) return fallback

                val m = xs.size
                val xsSorted = xs.toMutableList().apply { sort() }
                val ysSorted = ys.toMutableList().apply { sort() }
                val zsSorted = zs.toMutableList().apply { sort() }
                val mx = xsSorted[m / 2]
                val my = ysSorted[m / 2]
                val mz = zsSorted[m / 2]
                val zNear = zsSorted[(m * 5 / 100).coerceIn(0, m - 1)].coerceAtLeast(0.05f)
                val zFar = zsSorted[(m * 95 / 100).coerceIn(0, m - 1)]
                val xSpan = xsSorted[(m * 95 / 100).coerceAtMost(m - 1)] - xsSorted[(m * 5 / 100)]
                val ySpan = ysSorted[(m * 95 / 100).coerceAtMost(m - 1)] - ysSorted[(m * 5 / 100)]
                val xySpan = max(xSpan, ySpan).coerceAtLeast(0.5f)

                // Full-frame projection onto zNear foreground plane keeps optical-axis centering (frontCx/frontCy ~= 0)
                val pxs = ArrayList<Float>(m)
                val pys = ArrayList<Float>(m)
                for (k in 0 until m) {
                    val zz = zs[k].coerceAtLeast(0.05f)
                    val s = zNear / zz
                    pxs.add(xs[k] * s)
                    pys.add(ys[k] * s)
                }
                pxs.sort()
                pys.sort()
                // Lock to ML-SHARP original camera optical axis (0, 0, +Z) so every photo opens at its true shooting angle
                val frontCx = 0f
                val frontCy = 0f
                val frontW = ((pxs[(m * 95 / 100).coerceAtMost(m - 1)] - pxs[m * 5 / 100]) * 1.06f).coerceAtLeast(0.18f)
                val frontH = ((pys[(m * 95 / 100).coerceAtMost(m - 1)] - pys[m * 5 / 100]) * 1.06f).coerceAtLeast(0.18f)
                val frontMaxSpan = max(frontW, frontH).coerceAtLeast(0.18f)

                PlyBounds(
                    mx = mx,
                    my = my,
                    mz = mz,
                    zNear = zNear,
                    zFar = zFar,
                    xySpan = xySpan,
                    xSpan = xSpan.coerceAtLeast(0.5f),
                    ySpan = ySpan.coerceAtLeast(0.5f),
                    frontCx = frontCx,
                    frontCy = frontCy,
                    frontW = frontW,
                    frontH = frontH,
                    frontMaxSpan = frontMaxSpan,
                    vertexCount = vertexCount
                )
            }
        } catch (e: Throwable) {
            Log.w(TAG, "computePlyBounds failed: ${e.message}")
            fallback
        }
    }

    suspend fun loadSplash3D(context: Context): Boolean {
        val root = rootEntity ?: return false
        clearSplash3D()
        return try {
            val (loadedModel, photoBmp) = withContext(Dispatchers.IO) {
                val glbCache = File(context.cacheDir, "splash_mountain.glb")
                context.assets.open("splash_mountain.glb").use { input ->
                    glbCache.outputStream().use { output -> input.copyTo(output) }
                }
                val modelEnt = runCatching { Entity.loadSuspend(glbCache) }
                    .onFailure { Log.w(TAG, "Splash GLB load failed: ${it.message}", it) }
                    .getOrNull()
                val bmp = context.assets.open("splash_mountain_2d.jpg").use { BitmapFactory.decodeStream(it) }
                modelEnt to bmp
            }
            if (loadedModel == null || photoBmp == null) {
                runCatching { loadedModel?.destroy(true) }
                if (photoBmp != null && !photoBmp.isRecycled) photoBmp.recycle()
                return false
            }

            withContext(Dispatchers.Main) {
                val splashRoot = Entity().apply {
                    setName("Splash3DRoot")
                    setParent(root)
                }
                applyTransform(
                    entity = splashRoot,
                    pos = Vector3(0f, 1.55f, -1.75f),
                    rot = Quat.identity(),
                    scale = Vector3(1f, 1f, 1f)
                )

                val cardW = 0.82f
                val cardH = 0.615f
                val cardMesh = runCatching { MeshResource.createVideoPanel(cardW, cardH, 0.032f) }
                    .getOrElse { MeshResource.createPlane(cardW, cardH, 0f) }
                val cardTex = TextureResource.create(photoBmp)
                if (!photoBmp.isRecycled) photoBmp.recycle()
                val cardMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setBaseColorTexture(cardTex)
                    setDepthWrite(false)
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                    setOpacity(0f)
                }
                val cardModel = ModelComponent(cardMesh, cardMat).apply {
                    isVisible = true
                }
                val cardEntity = Entity().apply {
                    setName("Splash2DCard")
                    setParent(splashRoot)
                    components.set(cardModel)
                }
                applyTransform(cardEntity, Vector3(0f, 0f, 0f), Quat.identity(), Vector3(1f, 1f, 1f))

                val scanMesh = MeshResource.createPlane(0.78f, 0.011f, 0f)
                val scanMat = runCatching { UnlitMaterial.create(BlendingMode.ADD) }
                    .getOrElse { UnlitMaterial.create(BlendingMode.TRANSPARENT) }
                    .apply {
                        setBaseColor(Color4(0.38f, 0.90f, 1.0f, 0.85f))
                        setDepthWrite(false)
                        setCullingMode(MaterialCullingMode.NONE)
                        setApplyToneMapping(false)
                    }
                val scanModel = ModelComponent(scanMesh, scanMat).apply {
                    isVisible = false
                }
                val scanEntity = Entity().apply {
                    setName("SplashScanBar")
                    setParent(splashRoot)
                    components.set(scanModel)
                }
                applyTransform(scanEntity, Vector3(0f, -0.295f, 0.012f), Quat.identity(), Vector3(1f, 1f, 1f))

                val titleBmp = renderSplashTitleBitmap()
                val titleMesh = runCatching { MeshResource.createVideoPanel(0.86f, 0.20f, 0f) }
                    .getOrElse { MeshResource.createPlane(0.86f, 0.20f, 0f) }
                val titleTex = TextureResource.create(titleBmp)
                if (!titleBmp.isRecycled) titleBmp.recycle()
                val titleMat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setBaseColor(Color4(1f, 1f, 1f, 1f))
                    setBaseColorTexture(titleTex)
                    setDepthWrite(false)
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                    setOpacity(0f)
                }
                val titleModel = ModelComponent(titleMesh, titleMat).apply {
                    isVisible = true
                }
                val titleEntity = Entity().apply {
                    setName("SplashTitleCard")
                    setParent(splashRoot)
                    components.set(titleModel)
                }
                applyTransform(titleEntity, Vector3(0f, -0.47f, 0.08f), Quat.identity(), Vector3(1f, 1f, 1f))

                loadedModel.setName("SplashMountain3D")
                loadedModel.setParent(splashRoot)
                applyTransform(
                    entity = loadedModel,
                    pos = Vector3(0f, -0.02f, 0.008f),
                    rot = Quat.identity(),
                    scale = Vector3(0.0001f, 0.0001f, 0.0001f)
                )

                splashRootEntity = splashRoot
                splashCardEntity = cardEntity
                splashCardModel = cardModel
                splashCardMesh = cardMesh
                splashCardMaterial = cardMat
                splashCardTexture = cardTex
                splashScanEntity = scanEntity
                splashScanModel = scanModel
                splashScanMesh = scanMesh
                splashScanMaterial = scanMat
                splashTitleEntity = titleEntity
                splashTitleModel = titleModel
                splashTitleMesh = titleMesh
                splashTitleMaterial = titleMat
                splashTitleTexture = titleTex
                splashModelEntity = loadedModel
                Log.i(TAG, "Splash3D ready cleanly (2D + Title + Tripo GLB)")
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "loadSplash3D failed: ${t.message}", t)
            clearSplash3D()
            false
        }
    }

    private fun renderSplashTitleBitmap(): Bitmap {
        val w = 1024
        val h = 240
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = w * 0.5f

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 72f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setShadowLayer(8f, 0f, 3f, Color.argb(210, 0, 0, 0))
        }
        canvas.drawText("瞬影空间", cx, 92f, titlePaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(214, 227, 243)
            textAlign = Paint.Align.CENTER
            textSize = 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            setShadowLayer(6f, 0f, 2f, Color.argb(200, 0, 0, 0))
        }
        canvas.drawText("让每一张照片，跃然立体", cx, 152f, subPaint)

        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = android.graphics.LinearGradient(
                cx - 90f, 188f, cx + 90f, 188f,
                intArrayOf(Color.rgb(56, 189, 248), Color.rgb(129, 140, 248), Color.rgb(224, 242, 254)),
                null,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(RectF(cx - 90f, 184f, cx + 90f, 190f), 3f, 3f, barPaint)
        return bmp
    }

    fun updateSplash3D(
        cardAlpha: Float,
        scanT: Float,
        popT: Float,
        @Suppress("UNUSED_PARAMETER") yawDeg: Float = 0f,
        @Suppress("UNUSED_PARAMETER") pitchDeg: Float = 0f,
        pos: Vector3 = Vector3(0f, 1.55f, -1.75f),
        rot: Quat = Quat.identity()
    ) {
        val root = splashRootEntity ?: return
        val alpha = cardAlpha.coerceIn(0f, 1f)
        val p = popT.coerceIn(0f, 1f)
        val safePos = if (pos.isFinite()) pos else Vector3(0f, 1.55f, -1.75f)
        val safeRot = if (rot.isFinite()) rot else Quat.identity()
        applyTransform(
            entity = root,
            pos = safePos,
            rot = safeRot,
            scale = Vector3(1f, 1f, 1f)
        )

        splashCardMaterial?.setOpacity(alpha)
        splashCardModel?.isVisible = alpha > 0.01f
        splashTitleMaterial?.setOpacity(alpha)
        splashTitleModel?.isVisible = alpha > 0.01f

        val showScan = scanT in 0.01f..0.99f && alpha > 0.05f
        splashScanModel?.isVisible = showScan
        splashScanEntity?.let { bar ->
            if (showScan) {
                applyTransform(bar, Vector3(0f, -0.295f + 0.59f * scanT, 0.014f), Quat.identity(), Vector3(1f, 1f, 1f))
            }
        }

        splashModelEntity?.let { mountain ->
            if (p <= 0.005f) {
                applyTransform(
                    entity = mountain,
                    pos = Vector3(0f, -0.02f, 0.008f),
                    rot = Quat.identity(),
                    scale = Vector3(0.0001f, 0.0001f, 0.0001f)
                )
            } else {
                val xyScale = 0.66f
                val zScale = 0.015f + 0.32f * p
                applyTransform(
                    entity = mountain,
                    pos = Vector3(0f, -0.02f, 0.008f + 0.012f * p),
                    rot = Quat.identity(),
                    scale = Vector3(xyScale, xyScale, zScale)
                )
            }
        }
    }

    fun clearSplash3D() {
        splashModelEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        splashModelEntity = null
        splashTitleEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        splashTitleEntity = null
        splashTitleModel = null
        splashTitleMesh?.let { runCatching { it.close() } }
        splashTitleMesh = null
        splashTitleMaterial?.let { runCatching { it.close() } }
        splashTitleMaterial = null
        splashTitleTexture?.let { runCatching { it.close() } }
        splashTitleTexture = null
        splashScanEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        splashScanEntity = null
        splashScanModel = null
        splashScanMesh?.let { runCatching { it.close() } }
        splashScanMesh = null
        splashScanMaterial?.let { runCatching { it.close() } }
        splashScanMaterial = null

        splashCardEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        splashCardEntity = null
        splashCardModel = null
        splashCardMesh?.let { runCatching { it.close() } }
        splashCardMesh = null
        splashCardMaterial?.let { runCatching { it.close() } }
        splashCardMaterial = null
        splashCardTexture?.let { runCatching { it.close() } }
        splashCardTexture = null

        splashRootEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        splashRootEntity = null
    }

    fun release() {
        clearSplash3D()
        clearPhotoPlane()
        clearFxPool()
        clearActiveEntities()
        progressOrbEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        progressOrbEntity = null
        progressOrbModel = null
        progressOrbMesh?.let { runCatching { it.close() } }
        progressOrbMesh = null
        progressOrbMaterial?.let { runCatching { it.close() } }
        progressOrbMaterial = null
        progressOrbTexture?.let { runCatching { it.close() } }
        progressOrbTexture = null
        progressOrbLastPct = -1
        cardHitEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        cardHitEntity = null
        cardHitShape?.let { runCatching { it.close() } }
        cardHitShape = null
        cardHitMaterial?.let { runCatching { it.close() } }
        cardHitMaterial = null

        fxRootEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        fxRootEntity = null
        dimBackdropEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        dimBackdropEntity = null
        dimBackdropModel = null
        dimBackdropMesh?.let { runCatching { it.close() } }
        dimBackdropMesh = null
        dimBackdropMaterial?.let { runCatching { it.close() } }
        dimBackdropMaterial = null
        vrBlackBackdropEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        vrBlackBackdropEntity = null
        vrBlackBackdropModel = null
        vrBlackBackdropMesh?.let { runCatching { it.close() } }
        vrBlackBackdropMesh = null
        vrBlackBackdropMaterial?.let { runCatching { it.close() } }
        vrBlackBackdropMaterial = null
        headAnchorEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        headAnchorEntity = null
    }
}
