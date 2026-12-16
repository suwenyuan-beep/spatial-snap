package com.yuha.picosharpqnn.net

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.yuha.picosharpqnn.data.MemoryAlbumRepository
import com.yuha.picosharpqnn.data.SpatialFxType
import com.yuha.picosharpqnn.platform.AlbumBatchState
import com.yuha.picosharpqnn.platform.LaunchIntentBus
import com.yuha.picosharpqnn.qnn.QnnSharpPipeline
import com.yuha.picosharpqnn.scene.SharpSceneState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.max

data class TransferServerState(
    val isRunning: Boolean = false,
    val localIp: String = "",
    val port: Int = SpatialTransferServer.PORT,
    val lastPeerEvent: String? = null,
    val receivedCount: Int = 0
)

class SpatialTransferServer(
    private val context: Context,
    private val pipeline: QnnSharpPipeline,
    private val sceneState: SharpSceneState,
    private val memoryRepo: MemoryAlbumRepository,
    private val onOpenPhoto: (File) -> Unit,
    private val onPlayAlbum: (String) -> Unit,
    private val onPregenerateAlbum: (String) -> Unit,
    private val batchStateProvider: () -> AlbumBatchState
) {

    companion object {
        private const val TAG = "SpatialTransferServer"
        const val PORT = 18686
        private const val SERVICE_TYPE = "_picosharp._tcp."
        private const val SERVICE_NAME = "PICO-Sharp-3D"
        private const val MAX_UPLOAD_BYTES = 32 * 1024 * 1024
    }

    private val _serverState = MutableStateFlow(TransferServerState())
    val serverState: StateFlow<TransferServerState> = _serverState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "PicoHttpWorker").apply { isDaemon = true }
    }

    @Volatile
    private var running = false
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start() {
        if (running) return
        running = true
        val ip = resolveLocalIpv4()
        _serverState.update { it.copy(isRunning = true, localIp = ip, port = PORT) }

        acceptThread = Thread({
            try {
                val ss = ServerSocket(PORT).apply { reuseAddress = true }
                serverSocket = ss
                Log.i(TAG, "HTTP server listening on $ip:$PORT")
                registerMdns()
                while (running && !ss.isClosed) {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                }
            } catch (t: Throwable) {
                if (running) {
                    Log.e(TAG, "Server accept loop error: ${t.message}", t)
                }
            } finally {
                _serverState.update { it.copy(isRunning = false) }
            }
        }, "PicoHttpAccept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        unregisterMdns()
        runCatching { serverSocket?.close() }
        serverSocket = null
        _serverState.update { it.copy(isRunning = false) }
    }

    private fun registerMdns() {
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val info = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                port = PORT
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                    Log.i(TAG, "mDNS registered: ${nsdServiceInfo.serviceName} (${nsdServiceInfo.serviceType})")
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS registration failed: $errorCode")
                }

                override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                    Log.i(TAG, "mDNS unregistered")
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS unregistration failed: $errorCode")
                }
            }
            registrationListener = listener
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "mDNS setup error: ${it.message}")
        }
    }

    private fun unregisterMdns() {
        val mgr = nsdManager ?: return
        val listener = registrationListener ?: return
        runCatching { mgr.unregisterService(listener) }
        registrationListener = null
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 30000
        try {
            val bis = BufferedInputStream(socket.getInputStream(), 16384)
            val out = socket.getOutputStream()

            val requestLine = readHeaderLine(bis) ?: return
            val reqParts = requestLine.split(' ')
            if (reqParts.size < 2) {
                writeJson(out, 400, JSONObject().put("error", "Bad request"))
                return
            }
            val method = reqParts[0].uppercase()
            val rawTarget = reqParts[1]
            val path = rawTarget.substringBefore('?')
            val queryParams = parseQueryParams(rawTarget.substringAfter('?', ""))

            val headers = HashMap<String, String>()
            while (true) {
                val line = readHeaderLine(bis) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (method == "OPTIONS") {
                writeEmptyOk(out)
                return
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength > MAX_UPLOAD_BYTES) {
                writeJson(out, 413, JSONObject().put("error", "Payload too large"))
                return
            }
            val body = if (contentLength > 0) readExact(bis, contentLength) else ByteArray(0)
            if (contentLength > 0 && body.size != contentLength) {
                Log.w(TAG, "Client aborted/truncated request ($path): expected=$contentLength actual=${body.size}, discarding partial payload")
                return
            }

            val freshIp = resolveLocalIpv4()
            if (freshIp.isNotBlank() && freshIp != _serverState.value.localIp) {
                _serverState.update { it.copy(localIp = freshIp) }
            }

            when {
                method == "GET" && path == "/api/status" -> handleStatus(out)
                method == "GET" && path == "/api/gallery" -> handleGallery(out)
                method == "GET" && path == "/api/memories" -> handleMemories(out)
                method == "GET" && path == "/api/thumb" -> handleThumb(out, queryParams["name"])
                method == "POST" && path == "/api/upload" -> handleUpload(out, headers, queryParams, body)
                method == "POST" && path == "/api/save" -> handleSave(out)
                method == "POST" && path == "/api/discard" -> handleDiscard(out)
                method == "POST" && path == "/api/delete" -> handleDelete(out, body)
                method == "POST" && path == "/api/select" -> handleSelect(out, body)
                method == "POST" && path == "/api/pose" -> handlePose(out, body)
                method == "POST" && path == "/api/memory/update" -> handleMemoryUpdate(out, body)
                method == "POST" && path == "/api/memory/voice" -> handleMemoryVoice(out, queryParams, body)
                method == "POST" && path == "/api/memory/voice/delete" -> handleMemoryVoiceDelete(out, body)
                method == "POST" && path == "/api/albums/create" -> handleAlbumsCreate(out, body)
                method == "POST" && path == "/api/albums/update" -> handleAlbumsUpdate(out, body)
                method == "POST" && path == "/api/albums/rename" -> handleAlbumsRename(out, body)
                method == "POST" && path == "/api/albums/delete" -> handleAlbumsDelete(out, body)
                method == "POST" && path == "/api/albums/reorder" -> handleAlbumsReorder(out, body)
                method == "POST" && path == "/api/albums/bgm" -> handleAlbumsBgm(out, body)
                method == "POST" && path == "/api/albums/bgm/upload" -> handleAlbumsBgmUpload(out, headers, queryParams, body)
                method == "POST" && path == "/api/albums/pregenerate" -> handleAlbumsPregenerate(out, body)
                method == "POST" && path == "/api/albums/play" -> handleAlbumsPlay(out, body)
                else -> writeJson(out, 404, JSONObject().put("error", "Not found: $path"))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Client error: ${t.message}")
            runCatching {
                writeJson(socket.getOutputStream(), 500, JSONObject().put("error", t.message ?: "Server error"))
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handleStatus(out: OutputStream) {
        pipeline.refreshAssetsAndFiles()
        val ui = pipeline.uiState.value
        val rp = sceneState.params.value
        val batch = batchStateProvider()
        val ip = resolveLocalIpv4().ifBlank { _serverState.value.localIp }
        val activePlyName = rp.activePlyPath?.let { File(it).name } ?: ""
        val activePhotoName = rp.activePhotoName
        val statusSummary = when {
            batch.isRunning -> "正在预生成「${batch.albumName}」(${batch.completedCount + 1}/${batch.totalCount})"
            ui.isRunning -> "端侧建模 ${(ui.progress * 100).toInt()}%"
            activePlyName.isNotBlank() -> "已在空间展开: $activePhotoName"
            else -> "就绪"
        }
        val json = JSONObject().apply {
            put("device", "PICO Space Pro")
            put("appName", "SpatialSnap")
            put("ip", ip)
            put("port", PORT)
            put("isRunning", ui.isRunning)
            put("stage", ui.currentStage)
            put("progress", ui.progress.toDouble())
            put("progressDetail", ui.progressDetail)
            put("errorMessage", ui.errorMessage ?: "")
            put("activePly", activePlyName)
            put("activePhoto", activePhotoName)
            put("renderStatus", statusSummary)
            put("hasPendingPreview", ui.pendingPreviewPly != null)
            put("pendingPhotoName", ui.pendingPreviewPhoto?.name ?: "")
            put("savedCount", ui.plyFiles.size)
            put("savedCacheMb", ui.savedCacheTotalBytes / (1024.0 * 1024.0))
            put("photoCount", ui.photos.size)
            put("heightY", rp.heightY.toDouble())
            put("scale", rp.scale.toDouble())
            put("distanceZ", rp.distanceZ.toDouble())
            put("batchRunning", batch.isRunning)
            put("batchAlbumId", batch.albumId ?: "")
            put("batchAlbumName", batch.albumName)
            put("batchCompleted", batch.completedCount)
            put("batchTotal", batch.totalCount)
            put("batchCurrentPhoto", batch.currentPhotoName)
        }
        writeJson(out, 200, json)
    }

    private fun handleGallery(out: OutputStream) {
        pipeline.refreshAssetsAndFiles()
        val ui = pipeline.uiState.value
        val rp = sceneState.params.value

        val photosArr = JSONArray()
        ui.photos.forEach { photo ->
            val saved = pipeline.findSavedPlyForPhoto(photo)
            photosArr.put(JSONObject().apply {
                put("name", photo.name)
                put("hasPly", saved != null)
                put("plyName", saved?.name ?: "")
                put("sizeKb", photo.length() / 1024L)
                put("isPending", ui.pendingPreviewPhoto?.absolutePath == photo.absolutePath)
                put("fromPhone", photo.name in sceneState.phonePhotos.value)
            })
        }

        val plysArr = JSONArray()
        ui.plyFiles.forEach { ply ->
            plysArr.put(JSONObject().apply {
                put("name", ply.name)
                put("sizeMb", ply.length() / (1024.0 * 1024.0))
            })
        }

        val json = JSONObject().apply {
            put("photos", photosArr)
            put("plys", plysArr)
            put("activePlyName", rp.activePlyPath?.let { File(it).name } ?: "")
            put("activePhotoName", rp.activePhotoName)
            put("hasPendingPreview", ui.pendingPreviewPly != null)
            put("pendingPhotoName", ui.pendingPreviewPhoto?.name ?: "")
            put("savedCacheMb", ui.savedCacheTotalBytes / (1024.0 * 1024.0))
        }
        writeJson(out, 200, json)
    }

    private fun handleThumb(out: OutputStream, name: String?) {
        if (name.isNullOrBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing name"))
            return
        }
        val photo = pipeline.uiState.value.photos.firstOrNull { it.name == name }
        if (photo == null || !photo.exists()) {
            writeJson(out, 404, JSONObject().put("error", "Photo not found"))
            return
        }
        val bytes = encodeThumbnailJpeg(photo, maxDim = 280)
        if (bytes == null) {
            writeJson(out, 500, JSONObject().put("error", "Decode failed"))
            return
        }
        writeBytes(out, 200, "image/jpeg", bytes)
    }

    private fun handleUpload(
        out: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray
    ) {
        if (body.size < 128) {
            writeJson(out, 400, JSONObject().put("error", "Empty image body"))
            return
        }
        val autoConvert = query["autoConvert"]?.lowercase() == "true"
        val targetAlbumId = query["albumId"]?.takeIf { it.isNotBlank() }

        if (autoConvert && pipeline.uiState.value.isRunning) {
            writeJson(out, 409, JSONObject().put("error", "头显 NPU 正在转换另一张照片，请稍候"))
            return
        }

        val rawName = headers["x-filename"]
            ?: query["name"]
            ?: "phone_${System.currentTimeMillis()}.jpg"
        val contentHash = (
            query["hash"]?.takeIf { it.isNotBlank() }
                ?: headers["x-content-hash"]?.takeIf { it.isNotBlank() }
                ?: sha256ShortHex(body)
            ).lowercase()
        val savedPhoto = pipeline.saveUploadedPhotoBytes(rawName, body)
        memoryRepo.recordPhotoHash(savedPhoto.name, contentHash)
        LaunchIntentBus.lastImportedPhoto.value = savedPhoto.absolutePath
        sceneState.markPhonePhoto(savedPhoto.name)
        if (targetAlbumId != null) {
            memoryRepo.setPhotoInAlbum(targetAlbumId, savedPhoto.name, true)
        }
        _serverState.update {
            it.copy(
                lastPeerEvent = savedPhoto.name,
                receivedCount = it.receivedCount + 1
            )
        }

        if (autoConvert) {
            onOpenPhoto(savedPhoto)
        }

        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("filename", savedPhoto.name)
                put("contentHash", contentHash)
                put("converting", autoConvert)
            }
        )
    }

    private fun handleSave(out: OutputStream) {
        val tempPath = pipeline.tempPreviewPlyFile().absolutePath
        val pendingPhotoName = pipeline.uiState.value.pendingPreviewPhoto?.name ?: sceneState.params.value.activePhotoName
        val saved = pipeline.savePendingPreview()
        if (saved == null) {
            writeJson(out, 404, JSONObject().put("error", "当前没有待保存的临时 3D 预览"))
            return
        }
        if (pendingPhotoName.isNotBlank()) {
            sceneState.markFavorite(pendingPhotoName)
        }
        if (sceneState.params.value.activePlyPath == tempPath) {
            sceneState.replaceSavedPlyPath(tempPath, saved.absolutePath)
        } else {
            val matchingPhoto = pipeline.uiState.value.photos.firstOrNull { it.name == pendingPhotoName }
            sceneState.openPhotoWithPly(matchingPhoto, saved)
        }
        _serverState.update { it.copy(lastPeerEvent = saved.name) }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("plyName", saved.name)
            }
        )
    }

    private fun handleDiscard(out: OutputStream) {
        val tempPath = pipeline.tempPreviewPlyFile().absolutePath
        val discarded = pipeline.discardPendingPreview()
        sceneState.closePlyByPath(tempPath)
        writeJson(out, 200, JSONObject().put("ok", true).put("discarded", discarded))
    }

    private fun handleDelete(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val action = req.optString("action", "")

        if (action == "all") {
            val removed = pipeline.clearAllSavedPlyCaches()
            sceneState.clearActivePly()
            writeJson(out, 200, JSONObject().put("ok", true).put("removedCount", removed))
            return
        }

        val photoName = req.optString("photoName", "")
        val plyName = req.optString("plyName", "")
        val deletePhoto = req.optBoolean("deletePhoto", false)

        var removedPaths: List<String> = emptyList()
        if (photoName.isNotBlank()) {
            val photo = pipeline.uiState.value.photos.firstOrNull { it.name == photoName }
            if (photo != null) {
                removedPaths = if (deletePhoto) {
                    pipeline.deletePhotoAndCache(photo)
                } else {
                    pipeline.deleteSavedPlyForPhoto(photo)
                }
            }
        } else if (plyName.isNotBlank()) {
            val ply = File(pipeline.outputsDir(), plyName)
            if (ply.exists()) {
                val p = ply.absolutePath
                if (ply.delete()) {
                    removedPaths = listOf(p)
                    pipeline.refreshAssetsAndFiles()
                }
            }
        }

        removedPaths.forEach { sceneState.closePlyByPath(it) }
        if (deletePhoto && photoName.isNotBlank() && removedPaths.isNotEmpty()) {
            memoryRepo.removePhotoReferences(photoName)
        }
        writeJson(out, 200, JSONObject().put("ok", true).put("removed", removedPaths.size))
    }

    private fun handleSelect(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val plyName = req.optString("plyName", "")
        val photoName = req.optString("photoName", "")

        if (plyName.isNotBlank()) {
            val ply = pipeline.uiState.value.plyFiles.firstOrNull { it.name == plyName }
                ?: File(pipeline.outputsDir(), plyName).takeIf { it.exists() }
            if (ply != null && ply.exists()) {
                val base = ply.nameWithoutExtension.removeSuffix("_opt")
                val matchingPhoto = pipeline.uiState.value.photos.firstOrNull { it.nameWithoutExtension == base }
                sceneState.openPhotoWithPly(matchingPhoto, ply)
                writeJson(out, 200, JSONObject().put("ok", true).put("plyName", ply.name))
                return
            }
        }

        if (photoName.isNotBlank()) {
            val photo = pipeline.uiState.value.photos.firstOrNull { it.name == photoName }
            if (photo != null) {
                LaunchIntentBus.lastImportedPhoto.value = photo.absolutePath
                val saved = pipeline.findSavedPlyForPhoto(photo)
                if (saved == null && pipeline.uiState.value.isRunning) {
                    writeJson(out, 409, JSONObject().put("error", "头显 NPU 正在转换中，请稍候"))
                    return
                }
                onOpenPhoto(photo)
                writeJson(
                    out,
                    200,
                    JSONObject().put("ok", true).apply {
                        if (saved != null) put("plyName", saved.name) else put("converting", true)
                    }
                )
                return
            }
        }

        writeJson(out, 404, JSONObject().put("error", "Target not found"))
    }

    private fun handlePose(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val action = req.optString("action", "")
        if (action == "reset") {
            sceneState.resetPose()
        }
        if (req.has("heightY")) {
            sceneState.setHeightY(req.getDouble("heightY").toFloat())
        }
        if (req.has("scale")) {
            sceneState.setScaleClamped(req.getDouble("scale").toFloat())
        }
        if (req.has("distanceZ")) {
            sceneState.setDistanceZ(req.getDouble("distanceZ").toFloat())
        }
        writeJson(out, 200, JSONObject().put("ok", true))
    }

    private fun handleMemories(out: OutputStream) {
        pipeline.refreshAssetsAndFiles()
        val ui = pipeline.uiState.value
        memoryRepo.seedIfNeeded(ui.photos)
        memoryRepo.ensurePhotoHashes(ui.photos)
        val existingNames = ui.photos.map { it.name }.toSet()
        val json = memoryRepo.toJson(existingPhotoNames = existingNames) { mem ->
            memoryRepo.voiceFileFor(mem.photoName) != null
        }
        val readyNames = ui.photos
            .filter { pipeline.findSavedPlyForPhoto(it) != null }
            .map { it.name }
        json.put("readyPhotoNames", JSONArray(readyNames))
        writeJson(out, 200, json)
    }

    private fun handleMemoryUpdate(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val photoName = req.optString("photoName", "").trim()
        if (photoName.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing photoName"))
            return
        }
        val dateLabel = if (req.has("dateLabel")) req.optString("dateLabel", "") else null
        val note = if (req.has("note")) req.optString("note", "") else null
        val fxType = if (req.has("fxType")) SpatialFxType.fromCode(req.optString("fxType", "none")) else null
        val updated = memoryRepo.updateMemory(photoName, dateLabel, note, fxType)
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("photoName", updated.photoName)
                put("dateLabel", updated.dateLabel)
                put("note", updated.note)
                put("fxType", updated.fxType.code)
            }
        )
    }

    private fun handleMemoryVoice(out: OutputStream, query: Map<String, String>, body: ByteArray) {
        val photoName = query["name"]?.trim().orEmpty()
        val durationMs = query["durationMs"]?.toLongOrNull() ?: 3000L
        if (photoName.isBlank() || body.size < 128) {
            writeJson(out, 400, JSONObject().put("error", "Invalid voice payload"))
            return
        }
        val saved = memoryRepo.saveVoiceBytes(photoName, body, durationMs)
        if (saved == null) {
            writeJson(out, 500, JSONObject().put("error", "Save voice failed"))
            return
        }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("photoName", saved.photoName)
                put("voiceDurationMs", saved.voiceDurationMs)
            }
        )
    }

    private fun handleMemoryVoiceDelete(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val photoName = req.optString("photoName", "").trim()
        if (photoName.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing photoName"))
            return
        }
        val updated = memoryRepo.deleteVoice(photoName)
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("photoName", photoName)
                put("hasVoice", updated?.hasVoice == true)
            }
        )
    }

    private fun handleAlbumsCreate(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val name = req.optString("name", "").trim()
        if (name.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing album name"))
            return
        }
        val initialPhoto = req.optString("photoName", "").takeIf { it.isNotBlank() }
        val album = memoryRepo.createAlbum(name, initialPhoto)
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put(
                    "album",
                    JSONObject().apply {
                        put("id", album.id)
                        put("name", album.name)
                        put("bgmTrack", album.bgmTrack)
                        put("bgmLabel", album.bgmLabel)
                        put("photoNames", JSONArray(album.photoNames))
                    }
                )
            }
        )
    }

    private fun handleAlbumsUpdate(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        val photoName = req.optString("photoName", "").trim()
        val add = req.optBoolean("add", true)
        if (albumId.isBlank() || photoName.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId or photoName"))
            return
        }
        val updated = memoryRepo.setPhotoInAlbum(albumId, photoName, add)
        if (updated == null) {
            writeJson(out, 404, JSONObject().put("error", "Album not found"))
            return
        }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("albumId", updated.id)
                put("photoNames", JSONArray(updated.photoNames))
            }
        )
    }

    private fun handleAlbumsPregenerate(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        if (albumId.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId"))
            return
        }
        if (batchStateProvider().isRunning || pipeline.uiState.value.isRunning) {
            writeJson(out, 409, JSONObject().put("error", "头显 NPU 正在转换中，请稍候"))
            return
        }
        onPregenerateAlbum(albumId)
        writeJson(out, 200, JSONObject().put("ok", true).put("albumId", albumId))
    }

    private fun handleAlbumsPlay(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        if (albumId.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId"))
            return
        }
        onPlayAlbum(albumId)
        writeJson(out, 200, JSONObject().put("ok", true).put("albumId", albumId))
    }

    private fun handleAlbumsReorder(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        val arr = req.optJSONArray("photoNames")
        if (albumId.isBlank() || arr == null) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId or photoNames"))
            return
        }
        val ordered = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            arr.optString(i)?.takeIf { it.isNotBlank() }?.let { ordered.add(it) }
        }
        val updated = memoryRepo.reorderAlbumPhotos(albumId, ordered)
        if (updated == null) {
            writeJson(out, 404, JSONObject().put("error", "Album not found"))
            return
        }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("albumId", updated.id)
                put("photoNames", JSONArray(updated.photoNames))
            }
        )
    }

    private fun handleAlbumsBgm(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        val bgmTrack = req.optString("bgmTrack", "").trim()
        if (albumId.isBlank() || bgmTrack.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId or bgmTrack"))
            return
        }
        val updated = memoryRepo.setAlbumBgm(albumId, bgmTrack)
        if (updated == null) {
            writeJson(out, 404, JSONObject().put("error", "Album not found"))
            return
        }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("albumId", updated.id)
                put("bgmTrack", updated.bgmTrack)
                put("bgmLabel", updated.bgmLabel)
            }
        )
    }

    private fun handleAlbumsRename(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        val newName = req.optString("name", "").trim()
        if (albumId.isBlank() || newName.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId or name"))
            return
        }
        val updated = memoryRepo.renameAlbum(albumId, newName)
        if (updated == null) {
            writeJson(out, 404, JSONObject().put("error", "Album not found"))
            return
        }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("albumId", updated.id)
                put("name", updated.name)
            }
        )
    }

    private fun handleAlbumsDelete(out: OutputStream, body: ByteArray) {
        val req = if (body.isNotEmpty()) JSONObject(String(body, StandardCharsets.UTF_8)) else JSONObject()
        val albumId = req.optString("albumId", "").trim()
        if (albumId.isBlank()) {
            writeJson(out, 400, JSONObject().put("error", "Missing albumId"))
            return
        }
        val deleted = memoryRepo.deleteAlbum(albumId)
        if (!deleted) {
            writeJson(out, 404, JSONObject().put("error", "Album not found"))
            return
        }
        writeJson(out, 200, JSONObject().put("ok", true).put("albumId", albumId))
    }

    private fun handleAlbumsBgmUpload(
        out: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray
    ) {
        val albumId = query["albumId"]?.trim().orEmpty()
        val rawName = query["name"]?.trim()?.takeIf { it.isNotBlank() }
            ?: headers["x-filename"]?.trim()?.takeIf { it.isNotBlank() }
            ?: "custom_bgm.m4a"
        if (albumId.isBlank() || body.size < 256) {
            writeJson(out, 400, JSONObject().put("error", "Invalid albumId or audio payload"))
            return
        }
        val updated = memoryRepo.saveCustomBgmBytes(albumId, rawName, body)
        if (updated == null) {
            writeJson(out, 404, JSONObject().put("error", "Album not found or invalid audio"))
            return
        }
        writeJson(
            out,
            200,
            JSONObject().apply {
                put("ok", true)
                put("albumId", updated.id)
                put("bgmTrack", updated.bgmTrack)
                put("bgmLabel", updated.bgmLabel)
            }
        )
    }

    private fun sha256ShortHex(bytes: ByteArray): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        digest.take(8).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    private fun encodeThumbnailJpeg(photo: File, maxDim: Int): ByteArray? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@runCatching null

        var sample = 1
        val maxSide = max(rawW, rawH)
        while (maxSide / sample > maxDim * 2) sample *= 2

        val decoded = BitmapFactory.decodeFile(
            photo.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return@runCatching null

        val orientation = runCatching {
            ExifInterface(photo.absolutePath)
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
        val finalBmp = if (!matrix.isIdentity) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                .also { if (it !== decoded) decoded.recycle() }
        } else {
            decoded
        }
        val baos = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 78, baos)
        finalBmp.recycle()
        baos.toByteArray()
    }.getOrNull()

    private fun readHeaderLine(bis: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = bis.read()
            if (b == -1) {
                return if (baos.size() == 0) null else String(baos.toByteArray(), StandardCharsets.UTF_8)
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return String(baos.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readExact(bis: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val read = bis.read(buf, off, len - off)
            if (read <= 0) break
            off += read
        }
        return if (off == len) buf else buf.copyOf(off)
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        query.split('&').forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun writeJson(out: OutputStream, code: Int, json: JSONObject) {
        writeBytes(out, code, "application/json; charset=utf-8", json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeEmptyOk(out: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type, X-Filename, X-Content-Hash\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun writeBytes(out: OutputStream, code: Int, contentType: String, data: ByteArray) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${data.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(data)
        out.flush()
    }

    private fun resolveLocalIpv4(): String = runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching ""
        val candidates = mutableListOf<Pair<Int, String>>()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val name = iface.name.lowercase()
            val prio = when {
                name.startsWith("wlan") -> 1
                name.startsWith("ap") || name.startsWith("softap") -> 2
                else -> 3
            }
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr: InetAddress = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    if (!host.startsWith("169.254.")) {
                        candidates.add(prio to host)
                    }
                }
            }
        }
        candidates.minByOrNull { it.first }?.second ?: ""
    }.getOrDefault("")
}
