package com.yuha.picosharpqnn.audio

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class VoiceState(
    val isRecording: Boolean = false,
    val recordingPhotoName: String? = null,
    val recordingElapsedMs: Long = 0L,
    val isPlaying: Boolean = false,
    val playingPhotoName: String? = null,
    val playProgress: Float = 0f,
    val playDurationMs: Long = 0L
)

class VoiceMemoManager(private val context: Context) {

    companion object {
        private const val TAG = "VoiceMemoManager"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordingStartMs: Long = 0L
    private var recordTickerJob: Job? = null

    private var player: MediaPlayer? = null
    private var playTickerJob: Job? = null
    private var completionCallback: (() -> Unit)? = null

    fun startRecording(photoName: String, outFile: File): Boolean {
        stopPlayback()
        if (_state.value.isRecording) {
            stopRecording()
        }

        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()

        val sources = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (src in sources) {
            var mr: MediaRecorder? = null
            val ok = runCatching {
                mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                mr!!.apply {
                    setAudioSource(src)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioSamplingRate(44100)
                    setAudioEncodingBitRate(96000)
                    setOutputFile(outFile.absolutePath)
                    prepare()
                    start()
                }
                true
            }.onFailure { err ->
                Log.w(TAG, "AudioSource=$src startRecording failed: ${err.message}")
                runCatching { mr?.release() }
                mr = null
            }.getOrDefault(false)

            if (ok && mr != null) {
                recorder = mr
                recordingFile = outFile
                recordingStartMs = System.currentTimeMillis()
                _state.update {
                    it.copy(
                        isRecording = true,
                        recordingPhotoName = photoName,
                        recordingElapsedMs = 0L
                    )
                }
                recordTickerJob?.cancel()
                recordTickerJob = scope.launch {
                    while (_state.value.isRecording) {
                        val elapsed = System.currentTimeMillis() - recordingStartMs
                        _state.update { it.copy(recordingElapsedMs = elapsed) }
                        if (elapsed >= 60_000L) {
                            break
                        }
                        delay(100L)
                    }
                }
                return true
            }
        }
        return false
    }

    fun stopRecording(): Triple<String, File, Long>? {
        recordTickerJob?.cancel()
        recordTickerJob = null
        val photo = _state.value.recordingPhotoName
        val file = recordingFile
        val elapsed = (System.currentTimeMillis() - recordingStartMs).coerceAtLeast(1000L)

        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        recordingFile = null
        _state.update {
            it.copy(isRecording = false, recordingPhotoName = null, recordingElapsedMs = 0L)
        }

        return if (!photo.isNullOrBlank() && file != null && file.exists() && file.length() > 128L) {
            Triple(photo, file, elapsed)
        } else {
            file?.takeIf { it.exists() }?.delete()
            null
        }
    }

    fun play(photoName: String, file: File, onComplete: (() -> Unit)? = null): Boolean {
        stopPlayback()
        if (!file.exists() || file.length() <= 128L) {
            onComplete?.invoke()
            return false
        }
        completionCallback = onComplete
        return runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                setOnCompletionListener {
                    val cb = completionCallback
                    stopPlayback()
                    cb?.invoke()
                }
                start()
            }
            player = mp
            val dur = mp.duration.toLong().coerceAtLeast(1000L)
            _state.update {
                it.copy(
                    isPlaying = true,
                    playingPhotoName = photoName,
                    playProgress = 0f,
                    playDurationMs = dur
                )
            }
            playTickerJob?.cancel()
            playTickerJob = scope.launch {
                while (_state.value.isPlaying && player != null) {
                    val pos = runCatching { player?.currentPosition?.toFloat() ?: 0f }.getOrDefault(0f)
                    val total = dur.toFloat().coerceAtLeast(1f)
                    _state.update { it.copy(playProgress = (pos / total).coerceIn(0f, 1f)) }
                    delay(80L)
                }
            }
            true
        }.onFailure { err ->
            Log.e(TAG, "play failed: ${err.message}", err)
            stopPlayback()
            onComplete?.invoke()
        }.getOrDefault(false)
    }

    fun stopPlayback() {
        playTickerJob?.cancel()
        playTickerJob = null
        completionCallback = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        _state.update {
            it.copy(isPlaying = false, playingPhotoName = null, playProgress = 0f, playDurationMs = 0L)
        }
    }

    fun release() {
        recordTickerJob?.cancel()
        playTickerJob?.cancel()
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }
}
