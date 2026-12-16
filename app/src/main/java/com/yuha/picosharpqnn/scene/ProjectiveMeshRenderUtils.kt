package com.yuha.picosharpqnn.scene

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.sharp.qnn.pipeline.QnnJni
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

data class GlbBounds(
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float,
    val minZ: Float,
    val maxZ: Float,
    val sampledVertices: FloatArray = FloatArray(0)
) {
    val cx: Float get() = (minX + maxX) * 0.5f
    val cy: Float get() = (minY + maxY) * 0.5f
    val cz: Float get() = (minZ + maxZ) * 0.5f
    val spanX: Float get() = (maxX - minX).coerceAtLeast(0.01f)
    val spanY: Float get() = (maxY - minY).coerceAtLeast(0.01f)
    val spanZ: Float get() = (maxZ - minZ).coerceAtLeast(0.01f)
}

internal object ProjectiveMeshRenderUtils {
    private const val TAG = "ProjMeshUtils"
    private val aspectCache = java.util.concurrent.ConcurrentHashMap<String, Float>()

    fun readOrientedAspectRatio(photoFile: File?): Float {
        if (photoFile == null || !photoFile.exists()) return 1.0f
        val key = "${photoFile.absolutePath}:${photoFile.lastModified()}"
        aspectCache[key]?.let { return it }
        val aspect = runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(photoFile.absolutePath, opts)
            var w = opts.outWidth
            var h = opts.outHeight
            val ori = runCatching {
                ExifInterface(photoFile.absolutePath)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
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
            if (w > 0 && h > 0) (w.toFloat() / h.toFloat()).coerceIn(0.45f, 2.25f) else 1.0f
        }.getOrDefault(1.0f)
        if (aspectCache.size > 256) aspectCache.clear()
        aspectCache[key] = aspect
        return aspect
    }

    fun decodeOrientedBitmap(photoFile: File, maxSide: Int = 3072): Bitmap? = runCatching {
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
        Log.w(TAG, "decodeOrientedBitmap failed for ${photoFile.name}: ${err.message}")
    }.getOrNull()

    fun readAlphaMapFile(alphaFile: File): Triple<Int, Int, ByteArray>? = runCatching {
        if (!alphaFile.exists() || alphaFile.length() <= 8L) return@runCatching null
        val bytes = alphaFile.readBytes()
        if (bytes.size < 8) return@runCatching null
        val hdr = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val w = hdr.int
        val h = hdr.int
        if (w <= 0 || h <= 0 || bytes.size < 8 + w * h) return@runCatching null
        Triple(w, h, bytes.copyOfRange(8, 8 + w * h))
    }.getOrNull()

    fun buildStraightAlphaBitmap(
        srcBmp: Bitmap,
        cliffAlphaMap: ByteArray,
        alphaW: Int,
        alphaH: Int,
        cropOuterBorder: Boolean = true
    ): Bitmap {
        val mw = srcBmp.width
        val mh = srcBmp.height
        val px = IntArray(mw * mh)
        srcBmp.getPixels(px, 0, mw, 0, 0, mw, mh)

        val rgba = ByteArray(mw * mh * 4)
        QnnJni.nativeApplyStraightAlphaMask(px, mw, mh, cliffAlphaMap, alphaW, alphaH, rgba, cropOuterBorder)

        val outBmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = false
        }
        outBmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
        return outBmp
    }

    fun findModelComponents(root: Entity): List<ModelComponent> {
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

    fun applyTransform(entity: Entity, pos: Vector3, rot: Quat, scale: Vector3) {
        val tc = entity.components.get<TransformComponent>()
        if (tc != null) {
            tc.setPosition(pos)
            tc.setQuaternion(rot)
            tc.setScaleVector(scale)
        } else {
            entity.components.set(TransformComponent(pos, rot, scale))
        }
    }

    fun computePlyBounds(plyFile: File): PlyBounds {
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
                val px5 = pxs[(m * 5 / 100).coerceIn(0, m - 1)]
                val px95 = pxs[(m * 95 / 100).coerceAtMost(m - 1)]
                val py5 = pys[(m * 5 / 100).coerceIn(0, m - 1)]
                val py95 = pys[(m * 95 / 100).coerceAtMost(m - 1)]
                // Lock to ML-SHARP camera optical axis (0, 0, +Z) so opening perspective matches original shooting angle
                val frontCx = 0f
                val frontCy = 0f
                val frontW = ((px95 - px5) * 1.04f).coerceAtLeast(0.18f)
                val frontH = ((py95 - py5) * 1.04f).coerceAtLeast(0.18f)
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

    fun readGlbPositionBounds(glbFile: File): GlbBounds? {
        if (!glbFile.exists() || glbFile.length() < 28L) return null
        return runCatching {
            RandomAccessFile(glbFile, "r").use { raf ->
                val header = ByteArray(20)
                raf.readFully(header)
                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val magic = bb.int
                bb.int // version
                bb.int // totalLength
                val chunk0Len = bb.int
                val chunk0Type = bb.int
                if (magic != 0x46546C67 || chunk0Type != 0x4E4F534A) return@runCatching null
                if (chunk0Len <= 2 || chunk0Len > 4 * 1024 * 1024 || 20L + chunk0Len > raf.length()) {
                    return@runCatching null
                }
                val jsonBytes = ByteArray(chunk0Len)
                raf.readFully(jsonBytes)
                val root = JSONObject(String(jsonBytes, Charsets.UTF_8))
                val posAccIdx = root.optJSONArray("meshes")
                    ?.optJSONObject(0)
                    ?.optJSONArray("primitives")
                    ?.optJSONObject(0)
                    ?.optJSONObject("attributes")
                    ?.optInt("POSITION", 0)
                    ?: 0
                val acc = root.optJSONArray("accessors")?.optJSONObject(posAccIdx) ?: return@runCatching null
                val minArr = acc.optJSONArray("min") ?: return@runCatching null
                val maxArr = acc.optJSONArray("max") ?: return@runCatching null
                if (minArr.length() < 3 || maxArr.length() < 3) return@runCatching null
                val minX = minArr.getDouble(0).toFloat()
                val minY = minArr.getDouble(1).toFloat()
                val minZ = minArr.getDouble(2).toFloat()
                val maxX = maxArr.getDouble(0).toFloat()
                val maxY = maxArr.getDouble(1).toFloat()
                val maxZ = maxArr.getDouble(2).toFloat()
                if (!minX.isFinite() || !maxX.isFinite() ||
                    !minY.isFinite() || !maxY.isFinite() ||
                    !minZ.isFinite() || !maxZ.isFinite()
                ) {
                    return@runCatching null
                }
                val sampled = runCatching {
                    val binChunkStart = 20L + chunk0Len
                    if (binChunkStart + 8L > raf.length()) return@runCatching FloatArray(0)
                    raf.seek(binChunkStart)
                    val binHdr = ByteArray(8)
                    raf.readFully(binHdr)
                    val binBb = ByteBuffer.wrap(binHdr).order(ByteOrder.LITTLE_ENDIAN)
                    val chunk1Len = binBb.int
                    val chunk1Type = binBb.int
                    if (chunk1Type != 0x004E4942 || chunk1Len <= 0) {
                        return@runCatching FloatArray(0)
                    }
                    val count = acc.optInt("count", 0)
                    val componentType = acc.optInt("componentType", 0)
                    val accType = acc.optString("type", "")
                    val accByteOffset = acc.optInt("byteOffset", 0)
                    val bvIdx = acc.optInt("bufferView", -1)
                    if (count <= 0 || componentType != 5126 || accType != "VEC3" || bvIdx < 0) {
                        return@runCatching FloatArray(0)
                    }
                    val bv = root.optJSONArray("bufferViews")?.optJSONObject(bvIdx)
                        ?: return@runCatching FloatArray(0)
                    val bvOffset = bv.optInt("byteOffset", 0)
                    val bvStride = bv.optInt("byteStride", 0)
                    val stride = if (bvStride >= 12) bvStride else 12
                    val binDataStart = binChunkStart + 8L
                    val baseOffset = binDataStart + bvOffset.toLong() + accByteOffset.toLong()
                    val step = max(1, count / 500)
                    val outList = ArrayList<Float>(minOf(count, 512) * 3)
                    val vBuf = ByteArray(12)
                    val vBb = ByteBuffer.wrap(vBuf).order(ByteOrder.LITTLE_ENDIAN)
                    val fileLen = raf.length()
                    var idx = 0
                    while (idx < count) {
                        val pos = baseOffset + idx.toLong() * stride
                        if (pos < binDataStart || pos + 12L > fileLen) break
                        raf.seek(pos)
                        raf.readFully(vBuf)
                        vBb.rewind()
                        val vx = vBb.float
                        val vy = vBb.float
                        val vz = vBb.float
                        if (vx.isFinite() && vy.isFinite() && vz.isFinite()) {
                            outList.add(vx)
                            outList.add(vy)
                            outList.add(vz)
                        }
                        idx += step
                    }
                    outList.toFloatArray()
                }.getOrElse { FloatArray(0) }
                GlbBounds(
                    minX = minOf(minX, maxX),
                    maxX = maxOf(minX, maxX),
                    minY = minOf(minY, maxY),
                    maxY = maxOf(minY, maxY),
                    minZ = minOf(minZ, maxZ),
                    maxZ = maxOf(minZ, maxZ),
                    sampledVertices = sampled
                )
            }
        }.onFailure { err ->
            Log.w(TAG, "readGlbPositionBounds failed for ${glbFile.name}: ${err.message}")
        }.getOrNull()
    }
}
