package com.yuha.picosharpqnn.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import com.yuha.picosharpqnn.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

enum class BgmTrack(val code: String, val label: String, val rawResId: Int) {
    NONE("none", "静音", 0),
    JP_01("jp_01", "林间飞雪", R.raw.bgm_jp_01),
    JP_02("jp_02", "峡湾清风", R.raw.bgm_jp_02),
    JP_03("jp_03", "双弦私语", R.raw.bgm_jp_03),
    JP_04("jp_04", "静谧星空", R.raw.bgm_jp_04),
    JP_05("jp_05", "静夜星光", R.raw.bgm_jp_05),
    JP_06("jp_06", "和煦微风", R.raw.bgm_jp_06),
    JP_07("jp_07", "温柔时光", R.raw.bgm_jp_07),
    JP_08("jp_08", "午后微光", R.raw.bgm_jp_08),
    JP_09("jp_09", "昔日追忆", R.raw.bgm_jp_09),
    JP_10("jp_10", "流年记忆", R.raw.bgm_jp_10),
    JP_11("jp_11", "轻舟旧梦", R.raw.bgm_jp_11),
    JP_12("jp_12", "微风往事", R.raw.bgm_jp_12),
    JP_13("jp_13", "暖阳回忆", R.raw.bgm_jp_13),
    JP_14("jp_14", "怀旧时光", R.raw.bgm_jp_14),
    JP_15("jp_15", "远方故里", R.raw.bgm_jp_15),
    JP_16("jp_16", "静寂之森", R.raw.bgm_jp_16),
    JP_17("jp_17", "静寂之夜", R.raw.bgm_jp_17),
    JP_18("jp_18", "大正浪漫", R.raw.bgm_jp_18),
    JP_19("jp_19", "微雨心事", R.raw.bgm_jp_19),
    JP_20("jp_20", "星愿轻吟", R.raw.bgm_jp_20),
    JP_21("jp_21", "浅秋微凉", R.raw.bgm_jp_21),
    JP_22("jp_22", "暮色琴音", R.raw.bgm_jp_22),
    JP_23("jp_23", "晚风轻叹", R.raw.bgm_jp_23),
    JP_24("jp_24", "古都幽韵", R.raw.bgm_jp_24);

    fun next(): BgmTrack {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    fun nextBuiltInMusic(): BgmTrack {
        val music = builtInMusicTracks
        val idx = music.indexOf(this)
        return if (idx < 0) music.first() else music[(idx + 1) % music.size]
    }

    companion object {
        val builtInMusicTracks: List<BgmTrack> = listOf(
            JP_07, JP_08, JP_09, JP_10, JP_11, JP_12, JP_13, JP_14,
            JP_15, JP_16, JP_17, JP_18, JP_19, JP_20, JP_21, JP_22,
            JP_23, JP_24, JP_01, JP_02, JP_03, JP_04, JP_05, JP_06
        )

        fun fromCode(code: String?): BgmTrack {
            val normalized = code?.trim()?.lowercase().orEmpty()
            return when (normalized) {
                "starlight", "piano_moonlight", "pd_clair_de_lune" -> JP_07
                "warm_time", "piano_morning_mist", "pd_gymnopedie" -> JP_08
                "music_box", "piano_autumn_waltz", "pd_traumerei" -> JP_09
                "rain_whisper", "piano_starry_nocturne", "pd_nocturne" -> JP_16
                "pd_arabesque" -> JP_13
                "pd_moonlight_sonata" -> JP_17
                "pd_consolation" -> JP_04
                "pd_reverie" -> JP_01
                else -> entries.firstOrNull { it.code.equals(normalized, ignoreCase = true) } ?: NONE
            }
        }
    }
}

data class BgmChoice(
    val code: String,
    val label: String,
    val builtIn: BgmTrack? = null,
    val file: File? = null
)

data class BgmState(
    val currentTrack: BgmTrack = BgmTrack.NONE,
    val isPlaying: Boolean = false,
    val isDucked: Boolean = false,
    val customTrackCode: String = "",
    val customLabel: String = ""
) {
    val displayLabel: String
        get() = if (customLabel.isNotBlank()) customLabel else currentTrack.label
}

class AmbientBgmPlayer(private val context: Context) {

    companion object {
        private const val TAG = "AmbientBgmPlayer"
        private const val BASE_VOLUME = 0.42f
        private const val DUCKED_VOLUME = 0.10f
    }

    private val lock = Any()
    private var mediaPlayer: MediaPlayer? = null
    private var ducked = false
    private val prefs = context.getSharedPreferences("sharp_bgm_prefs", Context.MODE_PRIVATE)
    private val audioExts = setOf("mp3", "m4a", "aac", "wav", "ogg", "flac")
    private val sessionStartTrack: BgmTrack = BgmTrack.builtInMusicTracks.random()
    private var sessionActiveTrack: BgmTrack = sessionStartTrack
    private var hasUserSelectedTrack = false

    private val _state = MutableStateFlow(BgmState())
    val state: StateFlow<BgmState> = _state.asStateFlow()

    fun userMusicDir(): File = File("/sdcard/SpatialMusic").apply {
        runCatching { if (!exists()) mkdirs() }
    }

    fun listAvailableTracks(): List<BgmChoice> {
        val dir = userMusicDir()
        val userFiles = runCatching {
            dir.listFiles()
                ?.filter { it.isFile && it.length() >= 256L && it.extension.lowercase() in audioExts }
                ?.sortedBy { it.name.lowercase() }
                .orEmpty()
        }.getOrDefault(emptyList())

        return if (userFiles.isNotEmpty()) {
            userFiles.map { f ->
                BgmChoice(
                    code = "user:${f.name}",
                    label = f.nameWithoutExtension.trim().take(14).ifBlank { "自定义音乐" },
                    builtIn = null,
                    file = f
                )
            } + BgmChoice(code = "none", label = "静音", builtIn = BgmTrack.NONE, file = null)
        } else {
            BgmTrack.builtInMusicTracks
                .map { BgmChoice(code = it.code, label = it.label, builtIn = it, file = null) } +
                BgmChoice(code = "none", label = "静音", builtIn = BgmTrack.NONE, file = null)
        }
    }

    fun playPreferredOrDefault(
        albumTrackCode: String? = null,
        albumCustomFile: File? = null,
        albumCustomLabel: String = ""
    ) {
        val savedCode = prefs.getString("selected_bgm_code", null)
        if (savedCode == "none") {
            stop()
            return
        }
        val choices = listAvailableTracks()
        val hasUserMusic = choices.any { it.file != null }
        if (hasUserMusic) {
            val target = choices.firstOrNull { it.code == savedCode && it.file != null } ?: choices.first()
            playChoice(target)
            return
        }
        if (albumCustomFile != null && albumTrackCode?.startsWith("custom:") == true) {
            playCustomFile(albumCustomFile, albumCustomLabel, albumTrackCode)
            return
        }
        val cur = _state.value
        if (cur.isPlaying && cur.customTrackCode.isBlank() && mediaPlayer != null) {
            return
        }
        if (hasUserSelectedTrack) {
            val target = choices.firstOrNull { it.code == savedCode && it.code != "none" }
            if (target != null) {
                playChoice(target)
                return
            }
        }
        play(sessionActiveTrack)
    }

    fun cycleNextTrack(): BgmChoice {
        val choices = listAvailableTracks()
        val st = _state.value
        val currentCode = when {
            !st.isPlaying -> "none"
            st.customTrackCode.isNotBlank() -> st.customTrackCode
            else -> st.currentTrack.code
        }
        val curIdx = choices.indexOfFirst { it.code == currentCode }
        val next = choices[(if (curIdx < 0) 0 else curIdx + 1) % choices.size]
        hasUserSelectedTrack = true
        if (next.builtIn != null && next.builtIn != BgmTrack.NONE) {
            sessionActiveTrack = next.builtIn
        }
        prefs.edit().putString("selected_bgm_code", next.code).apply()
        playChoice(next)
        return next
    }

    private fun playChoice(choice: BgmChoice) {
        when {
            choice.code == "none" -> stop()
            choice.file != null -> playCustomFile(choice.file, choice.label, choice.code)
            choice.builtIn != null -> play(choice.builtIn)
        }
    }

    fun play(track: BgmTrack): Unit = synchronized(lock) {
        if (track == BgmTrack.NONE || track.rawResId == 0) {
            stopLocked()
            return@synchronized
        }
        val cur = _state.value
        if (cur.isPlaying && cur.customTrackCode.isBlank() && cur.currentTrack == track && mediaPlayer != null) {
            return@synchronized
        }

        stopPlayerOnlyLocked()
        runCatching {
            val afd = context.resources.openRawResourceFd(track.rawResId)
                ?: error("Missing raw resource for ${track.code}")
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                afd.use { fd ->
                    setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                }
                isLooping = false
                setOnCompletionListener {
                    val nextTrack = track.nextBuiltInMusic()
                    synchronized(lock) {
                        sessionActiveTrack = nextTrack
                    }
                    play(nextTrack)
                }
                prepare()
                val vol = if (ducked) DUCKED_VOLUME else BASE_VOLUME
                setVolume(vol, vol)
                start()
            }
            sessionActiveTrack = track
            mediaPlayer = mp
            _state.value = BgmState(currentTrack = track, isPlaying = true, isDucked = ducked)
            Log.i(TAG, "Playing BGM track=${track.code} (${track.label}), ducked=$ducked")
        }.onFailure { err ->
            Log.e(TAG, "Failed to play BGM ${track.code}: ${err.message}", err)
            stopPlayerOnlyLocked()
            _state.value = BgmState(currentTrack = BgmTrack.NONE, isPlaying = false, isDucked = ducked)
        }
    }

    fun playCustomFile(
        file: File,
        label: String,
        trackCode: String = "custom:${file.name}"
    ): Unit = synchronized(lock) {
        if (!file.exists() || file.length() < 256L) {
            stopLocked()
            return@synchronized
        }
        val cur = _state.value
        if (cur.isPlaying && cur.customTrackCode == trackCode && mediaPlayer != null) {
            return@synchronized
        }

        stopPlayerOnlyLocked()
        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(file.absolutePath)
                val isUserPlaylist = trackCode.startsWith("user:")
                isLooping = !isUserPlaylist
                if (isUserPlaylist) {
                    setOnCompletionListener {
                        val userChoices = listAvailableTracks().filter { it.file != null }
                        if (userChoices.isNotEmpty()) {
                            val idx = userChoices.indexOfFirst { it.code == trackCode }
                            val nextChoice = userChoices[(if (idx < 0) 0 else idx + 1) % userChoices.size]
                            playChoice(nextChoice)
                        }
                    }
                }
                prepare()
                val vol = if (ducked) DUCKED_VOLUME else BASE_VOLUME
                setVolume(vol, vol)
                start()
            }
            mediaPlayer = mp
            _state.value = BgmState(
                currentTrack = BgmTrack.NONE,
                isPlaying = true,
                isDucked = ducked,
                customTrackCode = trackCode,
                customLabel = label.ifBlank { "自定义音乐" }
            )
            Log.i(TAG, "Playing custom BGM file=${file.name} label=$label ducked=$ducked")
        }.onFailure { err ->
            Log.e(TAG, "Failed to play custom BGM ${file.name}: ${err.message}", err)
            stopPlayerOnlyLocked()
            _state.value = BgmState(currentTrack = BgmTrack.NONE, isPlaying = false, isDucked = ducked)
        }
    }

    fun stop() = synchronized(lock) {
        stopLocked()
    }

    fun setDucked(shouldDuck: Boolean) = synchronized(lock) {
        if (ducked == shouldDuck) return@synchronized
        ducked = shouldDuck
        val vol = if (ducked) DUCKED_VOLUME else BASE_VOLUME
        mediaPlayer?.let { mp ->
            runCatching { mp.setVolume(vol, vol) }
        }
        _state.value = _state.value.copy(isDucked = ducked)
        Log.d(TAG, "BGM ducked=$ducked vol=$vol")
    }

    fun release() = synchronized(lock) {
        stopLocked()
    }

    private fun stopLocked() {
        val wasPlaying = _state.value.isPlaying
        stopPlayerOnlyLocked()
        _state.value = BgmState(currentTrack = BgmTrack.NONE, isPlaying = false, isDucked = ducked)
        if (wasPlaying) {
            Log.i(TAG, "Stopped BGM")
        }
    }

    private fun stopPlayerOnlyLocked() {
        mediaPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
    }
}
