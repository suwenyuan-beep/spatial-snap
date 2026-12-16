package com.yuha.picosharpqnn.scene

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

data class VolumetricRenderSlot(
    val slotId: String,
    val photoPath: String,
    val plyPath: String?,
    val vmeshPath: String?,
    val alphaPath: String?,
    val show3D: Boolean,
    val yawDeg: Float,
    val pitchDeg: Float,
    val localScale: Float,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val offsetZ: Float = 0f,
    val cellCenterXM: Float = Float.NaN,
    val cellCenterYM: Float = Float.NaN,
    val cellWidthM: Float = Float.NaN,
    val cellHeightM: Float = Float.NaN
)

private class VolumetricSlotHolder(
    val slotId: String,
    var photoPath: String,
    var vmeshPath: String?,
    val pivotEntity: Entity,
    val flipEntity: Entity
) {
    var meshEntity: Entity? = null
    var meshMaterial: UnlitMaterial? = null
    var meshTexture: TextureResource? = null
    var bounds: PlyBounds? = null
    var glbBounds: GlbBounds? = null
    var loadKey: String = ""
    var loadJob: Job? = null

    fun destroyMeshOnly() {
        runCatching { meshEntity?.removeFromParent() }
        runCatching { meshEntity?.destroy(true) }
        meshEntity = null
        runCatching { meshMaterial?.close() }
        meshMaterial = null
        runCatching { meshTexture?.close() }
        meshTexture = null
        glbBounds = null
        bounds = null
    }

    fun dispose() {
        loadJob?.cancel()
        loadJob = null
        destroyMeshOnly()
        runCatching { flipEntity.removeFromParent() }
        runCatching { flipEntity.destroy(true) }
        runCatching { pivotEntity.removeFromParent() }
        runCatching { pivotEntity.destroy(true) }
    }
}

class VolumetricPhotoSceneController(
    private val scope: CoroutineScope,
    private val onMeshLoaded: () -> Unit = {}
) {
    companion object {
        private const val TAG = "VolumetricScene"
    }

    private var rootEntity: Entity? = null
    private val slotHolders = LinkedHashMap<String, VolumetricSlotHolder>()
    private var wireframeRootEntity: Entity? = null
    private val wireframeModels = mutableListOf<ModelComponent>()
    private val wireframeMeshes = mutableListOf<MeshResource>()
    private var wireframeMaterial: UnlitMaterial? = null
    private var lastWireW: Float = -1f
    private var lastWireH: Float = -1f
    private var lastWireD: Float = -1f
    private var lastWireCols: Int = -1
    private var lastWireRows: Int = -1
    private var lastSlots: List<VolumetricRenderSlot> = emptyList()
    private var lastShowWireframe: Boolean = false
    private var lastCellW: Float = 0.35f
    private var lastCellH: Float = 0.35f
    private var lastCellD: Float = 0.35f
    private var isDisposed = false

    fun initializeScene(): Entity {
        val root = Entity().apply {
            setName("VolumetricPhotoRoot")
        }
        ProjectiveMeshRenderUtils.applyTransform(
            entity = root,
            pos = Vector3(0f, 0f, 0f),
            rot = Quat.identity(),
            scale = Vector3(1f, 1f, 1f)
        )
        rootEntity = root
        return root
    }

    fun setAllVisible(visible: Boolean) {
        if (isDisposed) return
        slotHolders.values.forEach { holder ->
            holder.meshEntity?.let { entity ->
                ProjectiveMeshRenderUtils.findModelComponents(entity).forEach { mc ->
                    mc.isVisible = visible
                }
            }
        }
        if (!visible) {
            wireframeModels.forEach { it.isVisible = false }
        }
    }

    fun syncSlots(
        slots: List<VolumetricRenderSlot>,
        showWireframe: Boolean,
        cellWidthM: Float,
        cellHeightM: Float,
        cellDepthM: Float
    ) {
        lastSlots = slots
        lastShowWireframe = showWireframe
        lastCellW = cellWidthM
        lastCellH = cellHeightM
        lastCellD = cellDepthM

        val root = rootEntity ?: return
        if (isDisposed) return

        val desiredIds = slots.map { it.slotId }.toSet()
        val staleIds = slotHolders.keys.filter { it !in desiredIds }
        for (id in staleIds) {
            slotHolders.remove(id)?.dispose()
        }

        val (cols, rows) = SpatialVolumeManager.gridForSlotCount(slots.size.coerceAtLeast(1))

        val safeCellW = cellWidthM.coerceIn(0.10f, 8.0f)
        val safeCellH = cellHeightM.coerceIn(0.10f, 8.0f)
        val safeCellD = cellDepthM.coerceIn(0.10f, 6.0f)

        val usableD = safeCellD * 0.90f

        var wireTotalW = safeCellW * cols * 0.96f
        val hasCustomCellBounds = slots.any { it.cellWidthM.isFinite() && it.cellWidthM > 0.05f }
        if (hasCustomCellBounds) {
            var maxRowSum = 0f
            for (r in 0 until rows) {
                var rowSum = 0f
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val s = slots.getOrNull(idx) ?: continue
                    rowSum += if (s.cellWidthM.isFinite() && s.cellWidthM > 0.05f) s.cellWidthM else safeCellW
                }
                if (rowSum > maxRowSum) maxRowSum = rowSum
            }
            if (maxRowSum > 0.05f) {
                wireTotalW = maxRowSum * 0.96f
            }
        }

        syncContainerWireframe(
            root = root,
            totalW = wireTotalW,
            totalH = safeCellH * rows * 0.96f,
            totalD = safeCellD * 0.94f,
            cols = cols,
            rows = rows,
            showWireframe = showWireframe
        )

        slots.forEachIndexed { index, slot ->
            val col = index % cols
            val row = index / cols
            val slotCellW = if (slot.cellWidthM.isFinite() && slot.cellWidthM > 0.05f) slot.cellWidthM else safeCellW
            val slotCellH = if (slot.cellHeightM.isFinite() && slot.cellHeightM > 0.05f) slot.cellHeightM else safeCellH
            val centerX = if (slot.cellCenterXM.isFinite()) slot.cellCenterXM else (col - (cols - 1) * 0.5f) * safeCellW
            val centerY = if (slot.cellCenterYM.isFinite()) slot.cellCenterYM else ((rows - 1) * 0.5f - row) * safeCellH
            val slotUsableW = slotCellW * 0.94f
            val slotUsableH = slotCellH * 0.94f

            val holder = slotHolders.getOrPut(slot.slotId) {
                val pivot = Entity().apply {
                    setName("SlotPivot_${slot.slotId}")
                    setParent(root)
                }
                val flip = Entity().apply {
                    setName("SlotFlip_${slot.slotId}")
                    setParent(pivot)
                }
                VolumetricSlotHolder(
                    slotId = slot.slotId,
                    photoPath = slot.photoPath,
                    vmeshPath = slot.vmeshPath,
                    pivotEntity = pivot,
                    flipEntity = flip
                )
            }

            val rot = Quat.identity()

            // Reload GLB when photo or filter variant changes
            val desiredKey = "${slot.photoPath}|${slot.vmeshPath.orEmpty()}"
            if (!slot.vmeshPath.isNullOrBlank() && !slot.plyPath.isNullOrBlank() && holder.loadKey != desiredKey) {
                holder.loadKey = desiredKey
                holder.photoPath = slot.photoPath
                holder.vmeshPath = slot.vmeshPath
                holder.loadJob?.cancel()
                holder.loadJob = scope.launch {
                    loadMeshForSlot(holder, slot, desiredKey)
                }
            } else if (slot.vmeshPath.isNullOrBlank()) {
                holder.loadKey = desiredKey
                holder.destroyMeshOnly()
            }

            val effectiveScale = 1f
            val pivotPosX = centerX
            var pivotPosY = centerY
            var pivotPosZ = 0f
            val entity = holder.meshEntity
            if (entity != null) {
                val gb = holder.glbBounds
                val pb = holder.bounds

                val cx = gb?.let { (it.minX + it.maxX) * 0.5f } ?: pb?.frontCx ?: 0f
                val cy = gb?.let { (it.minY + it.maxY) * 0.5f } ?: pb?.frontCy ?: 0f
                val zNear = gb?.minZ ?: pb?.zNear ?: 0f
                val zFar = gb?.maxZ ?: pb?.zFar ?: 0.55f
                val robustSpanZ = (zFar - zNear).coerceAtLeast(0.01f)
                val anchorZ = zNear
                val spanW = gb?.spanX?.coerceAtLeast(0.10f) ?: pb?.frontW?.coerceAtLeast(0.18f) ?: 1f
                val spanH = gb?.spanY?.coerceAtLeast(0.10f) ?: pb?.frontH?.coerceAtLeast(0.18f) ?: 1f

                val normScale = minOf(slotUsableW / spanW, slotUsableH / spanH).coerceIn(0.05f, 4.0f)
                val worldH = spanH * normScale
                val cellBottomY = centerY - slotCellH * 0.5f
                pivotPosY = cellBottomY + worldH * 0.5f + slotCellH * 0.02f

                val zSpanAtBase = robustSpanZ * normScale
                val zCompress = if (zSpanAtBase > usableD * 0.88f) {
                    ((usableD * 0.88f) / zSpanAtBase).coerceIn(0.35f, 1.0f)
                } else {
                    1.0f
                }

                // Anchor frontmost foreground plane flush with NormalizedPoint3D.Front (same plane as 2D overlay);
                // depth naturally extends backward inside the container.
                val basePivotPosZ = safeCellD * 0.498f
                val halfVisW = slotCellW * 0.52f
                val halfVisH = slotCellH * 0.52f
                val frontLimitZ = safeCellD * 0.498f
                var hasVisible = false
                var maxVisibleZ = Float.NEGATIVE_INFINITY
                var maxAllZ = Float.NEGATIVE_INFINITY

                val verts = gb?.sampledVertices
                if (verts != null && verts.size >= 3) {
                    var i = 0
                    while (i + 2 < verts.size) {
                        val lx = (verts[i] - cx) * normScale
                        val ly = -(verts[i + 1] - cy) * normScale
                        val lz = -(verts[i + 2] - anchorZ) * normScale * zCompress
                        val wx = pivotPosX + lx
                        val wy = pivotPosY + ly
                        val wz = basePivotPosZ + lz
                        if (wz.isFinite()) {
                            if (wz > maxAllZ) maxAllZ = wz
                            if (abs(wx - centerX) <= halfVisW && abs(wy - centerY) <= halfVisH) {
                                hasVisible = true
                                if (wz > maxVisibleZ) maxVisibleZ = wz
                            }
                        }
                        i += 3
                    }
                } else {
                    val zFrontLocal = (anchorZ - zNear) * normScale * zCompress
                    maxAllZ = basePivotPosZ + zFrontLocal
                    maxVisibleZ = maxAllZ
                    hasVisible = true
                }

                val activeFrontZ = if (hasVisible) maxVisibleZ else maxAllZ
                pivotPosZ = if (activeFrontZ.isFinite() && activeFrontZ > frontLimitZ) {
                    basePivotPosZ - (activeFrontZ - frontLimitZ)
                } else {
                    basePivotPosZ
                }

                ProjectiveMeshRenderUtils.applyTransform(
                    entity = holder.flipEntity,
                    pos = Vector3(0f, 0f, 0f),
                    rot = EulerAngles(180f, 0f, 0f).toQuat(),
                    scale = Vector3(normScale, normScale, normScale * zCompress)
                )
                ProjectiveMeshRenderUtils.applyTransform(
                    entity = entity,
                    pos = Vector3(-cx, -cy, -anchorZ),
                    rot = Quat.identity(),
                    scale = Vector3(1f, 1f, 1f)
                )
                ProjectiveMeshRenderUtils.findModelComponents(entity).forEach { mc ->
                    mc.isVisible = slot.show3D
                }
            }

            ProjectiveMeshRenderUtils.applyTransform(
                entity = holder.pivotEntity,
                pos = Vector3(pivotPosX, pivotPosY, pivotPosZ),
                rot = rot,
                scale = Vector3(effectiveScale, effectiveScale, effectiveScale)
            )
        }
    }

    private suspend fun loadMeshForSlot(
        holder: VolumetricSlotHolder,
        slot: VolumetricRenderSlot,
        expectedKey: String
    ) {
        val vmeshFile = slot.vmeshPath?.let { File(it) } ?: return
        val plyFile = slot.plyPath?.let { File(it) } ?: return
        val photoFile = File(slot.photoPath)
        val alphaFile = slot.alphaPath?.let { File(it) } ?: return
        if (!vmeshFile.exists() || !plyFile.exists() || !photoFile.exists() || !alphaFile.exists()) return

        val loadedBundle = withContext(Dispatchers.IO) {
            val glbBounds = ProjectiveMeshRenderUtils.readGlbPositionBounds(vmeshFile)
            val bounds = if (glbBounds == null) ProjectiveMeshRenderUtils.computePlyBounds(plyFile) else null
            val alphaMap = ProjectiveMeshRenderUtils.readAlphaMapFile(alphaFile) ?: return@withContext null
            val rawBmp = ProjectiveMeshRenderUtils.decodeOrientedBitmap(photoFile, maxSide = 1536)
                ?: return@withContext null
            val hdBmp = ProjectiveMeshRenderUtils.buildStraightAlphaBitmap(
                srcBmp = rawBmp,
                cliffAlphaMap = alphaMap.third,
                alphaW = alphaMap.first,
                alphaH = alphaMap.second,
                cropOuterBorder = false
            )
            if (!rawBmp.isRecycled) rawBmp.recycle()

            val glbEntity = runCatching {
                Entity.loadSuspend(vmeshFile)
            }.onFailure { err ->
                Log.w(TAG, "Entity.loadSuspend failed for ${vmeshFile.name}: ${err.message}")
            }.getOrNull() ?: run {
                if (!hdBmp.isRecycled) hdBmp.recycle()
                return@withContext null
            }
            Triple(glbBounds to bounds, hdBmp, glbEntity)
        } ?: return

        val (boundsPair, hdBmp, glbEntity) = loadedBundle
        val (glbBounds, plyBounds) = boundsPair
        withContext(Dispatchers.Main.immediate) {
            if (isDisposed || holder.loadKey != expectedKey) {
                runCatching { glbEntity.destroy(true) }
                if (!hdBmp.isRecycled) hdBmp.recycle()
                return@withContext
            }

            holder.destroyMeshOnly()
            holder.glbBounds = glbBounds
            holder.bounds = plyBounds

            val models = ProjectiveMeshRenderUtils.findModelComponents(glbEntity)
            if (models.isEmpty()) {
                runCatching { glbEntity.destroy(true) }
                if (!hdBmp.isRecycled) hdBmp.recycle()
                return@withContext
            }

            val texRes = TextureResource.create(hdBmp)
            if (!hdBmp.isRecycled) hdBmp.recycle()

            val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(1f, 1f, 1f, 1f))
                setBaseColorTexture(texRes)
                setDepthTest(true)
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
                mc.isVisible = slot.show3D
            }
            glbEntity.setName("VolMesh_${holder.slotId}")
            glbEntity.setParent(holder.flipEntity)
            holder.meshEntity = glbEntity
            holder.meshMaterial = mat
            holder.meshTexture = texRes
            if (lastSlots.isNotEmpty()) {
                syncSlots(lastSlots, lastShowWireframe, lastCellW, lastCellH, lastCellD)
            }
            onMeshLoaded()
        }
    }

    private fun destroyContainerWireframe() {
        runCatching { wireframeRootEntity?.removeFromParent() }
        runCatching { wireframeRootEntity?.destroy(true) }
        wireframeRootEntity = null
        wireframeModels.clear()
        wireframeMeshes.forEach { runCatching { it.close() } }
        wireframeMeshes.clear()
        runCatching { wireframeMaterial?.close() }
        wireframeMaterial = null
        lastWireW = -1f
        lastWireH = -1f
        lastWireD = -1f
        lastWireCols = -1
        lastWireRows = -1
    }

    private fun syncContainerWireframe(
        root: Entity,
        totalW: Float,
        totalH: Float,
        totalD: Float,
        cols: Int,
        rows: Int,
        showWireframe: Boolean
    ) {
        val dimChanged = kotlin.math.abs(lastWireW - totalW) > 0.008f ||
            kotlin.math.abs(lastWireH - totalH) > 0.008f ||
            kotlin.math.abs(lastWireD - totalD) > 0.008f ||
            lastWireCols != cols ||
            lastWireRows != rows

        if (!showWireframe && wireframeRootEntity == null) {
            return
        }

        if (dimChanged || wireframeRootEntity == null) {
            destroyContainerWireframe()
            lastWireW = totalW
            lastWireH = totalH
            lastWireD = totalD
            lastWireCols = cols
            lastWireRows = rows

            val wireGroup = Entity().apply {
                setName("VolumeBoundsWireframe")
                setParent(root)
            }
            ProjectiveMeshRenderUtils.applyTransform(wireGroup, Vector3(0f, 0f, 0f), Quat.identity(), Vector3(1f, 1f, 1f))

            val mat = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(0.22f, 0.78f, 1.0f, 0.85f))
                setDepthTest(true)
                setDepthWrite(false)
                setCullingMode(MaterialCullingMode.NONE)
                setApplyToneMapping(false)
            }
            wireframeMaterial = mat

            val t = 0.0045f
            val meshX = MeshResource.createBox(Vector3(totalW, t, t), 0f)
            val meshY = MeshResource.createBox(Vector3(t, totalH, t), 0f)
            val meshZ = MeshResource.createBox(Vector3(t, t, totalD), 0f)
            wireframeMeshes.add(meshX)
            wireframeMeshes.add(meshY)
            wireframeMeshes.add(meshZ)

            fun addEdge(name: String, mesh: MeshResource, pos: Vector3) {
                val mc = ModelComponent(mesh, mat).apply { isVisible = showWireframe }
                wireframeModels.add(mc)
                val edge = Entity().apply {
                    setName(name)
                    setParent(wireGroup)
                    components.set(mc)
                }
                ProjectiveMeshRenderUtils.applyTransform(edge, pos, Quat.identity(), Vector3(1f, 1f, 1f))
            }

            val hx = totalW * 0.5f
            val hy = totalH * 0.5f
            val hz = totalD * 0.5f
            val signs = floatArrayOf(-1f, 1f)
            var idx = 0
            for (sy in signs) {
                for (sz in signs) addEdge("WireX_${idx++}", meshX, Vector3(0f, sy * hy, sz * hz))
            }
            for (sx in signs) {
                for (sz in signs) addEdge("WireY_${idx++}", meshY, Vector3(sx * hx, 0f, sz * hz))
            }
            for (sx in signs) {
                for (sy in signs) addEdge("WireZ_${idx++}", meshZ, Vector3(sx * hx, sy * hy, 0f))
            }

            // Internal cell dividers for multi-photo isolation clarity
            val cellW = totalW / cols.coerceAtLeast(1)
            val cellH = totalH / rows.coerceAtLeast(1)
            for (c in 1 until cols) {
                val divX = -hx + c * cellW
                for (sz in signs) addEdge("WireDivVY_${idx++}", meshY, Vector3(divX, 0f, sz * hz))
                for (sy in signs) addEdge("WireDivVZ_${idx++}", meshZ, Vector3(divX, sy * hy, 0f))
            }
            for (r in 1 until rows) {
                val divY = hy - r * cellH
                for (sz in signs) addEdge("WireDivHX_${idx++}", meshX, Vector3(0f, divY, sz * hz))
                for (sx in signs) addEdge("WireDivHZ_${idx++}", meshZ, Vector3(sx * hx, divY, 0f))
            }

            wireframeRootEntity = wireGroup
        } else {
            wireframeModels.forEach { it.isVisible = showWireframe }
        }
    }

    fun dispose() {
        isDisposed = true
        destroyContainerWireframe()
        slotHolders.values.forEach { it.dispose() }
        slotHolders.clear()
        runCatching { rootEntity?.destroy(true) }
        rootEntity = null
    }
}
