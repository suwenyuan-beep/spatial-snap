package com.yuha.picosharpqnn.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

enum class SpatialFxType(val code: String, val label: String) {
    NONE("none", "无"),
    SNOW("snow", "微雪"),
    FIREFLIES("fireflies", "萤火"),
    PETALS("petals", "樱花"),
    RAIN("rain", "细雨"),
    AUTUMN_LEAVES("autumn_leaves", "秋叶"),
    BOKEH("bokeh", "光斑"),
    STARDUST("stardust", "星尘"),
    SUN_DUST("sun_dust", "日光"),
    CONFETTI("confetti", "彩带"),
    BUBBLES("bubbles", "气泡"),
    EMBERS("embers", "余烬");

    companion object {
        fun fromCode(code: String?): SpatialFxType =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: NONE
    }
}

data class PhotoMemory(
    val photoName: String,
    val dateLabel: String = "",
    val note: String = "",
    val fxType: SpatialFxType = SpatialFxType.NONE,
    val voiceFileName: String = "",
    val voiceDurationMs: Long = 0L,
    val updatedAt: Long = 0L
) {
    val hasVoice: Boolean
        get() = voiceFileName.isNotBlank()

    val hasAnyCustom: Boolean
        get() = dateLabel.isNotBlank() || note.isNotBlank() || fxType != SpatialFxType.NONE || hasVoice
}

data class PhotoAlbum(
    val id: String,
    val name: String,
    val photoNames: List<String> = emptyList(),
    val bgmTrack: String = "jp_07",
    val bgmLabel: String = "",
    val createdAt: Long = 0L
)

class MemoryAlbumRepository(private val context: Context) {

    companion object {
        private const val TAG = "MemoryAlbumRepo"
    }

    private val lock = Any()

    private fun baseDir(): File {
        val root = context.getExternalFilesDir(null) ?: context.filesDir
        return File(root, "memories").apply { mkdirs() }
    }

    private fun voiceDir(): File = File(baseDir(), "voice").apply { mkdirs() }

    private fun bgmDir(): File = File(baseDir(), "bgm").apply { mkdirs() }

    private fun dbFile(): File = File(baseDir(), "memories.json")

    private val _memories = MutableStateFlow<Map<String, PhotoMemory>>(emptyMap())
    val memories: StateFlow<Map<String, PhotoMemory>> = _memories.asStateFlow()

    private val _albums = MutableStateFlow<List<PhotoAlbum>>(emptyList())
    val albums: StateFlow<List<PhotoAlbum>> = _albums.asStateFlow()

    private val _photoHashes = MutableStateFlow<Map<String, String>>(emptyMap())
    val photoHashes: StateFlow<Map<String, String>> = _photoHashes.asStateFlow()

    init {
        loadFromDisk()
    }

    fun voiceFileFor(photoName: String): File? {
        if (photoName.isBlank()) return null
        val mem = _memories.value[photoName] ?: return null
        if (mem.voiceFileName.isBlank()) return null
        return File(voiceDir(), mem.voiceFileName).takeIf { it.exists() && it.length() > 128L }
    }

    fun allocateVoiceFile(photoName: String): File {
        val safeBase = photoName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "memo" }
        return File(voiceDir(), "${safeBase}_${System.currentTimeMillis()}.m4a")
    }

    fun seedIfNeeded(availablePhotos: List<File>) = synchronized(lock) {
        if (availablePhotos.isEmpty()) return@synchronized
        val names = availablePhotos.map { it.name }.toSet()
        var dirty = false

        if (_albums.value.isEmpty() && !dbFile().exists()) {
            val travelCandidates = listOf(
                "pexels-diana-2910042-4445241.jpg",
                "pexels-zhangkaiyv-27514718.jpg",
                "12_arch.jpg",
                "12_street_kyoto_alley.jpg",
                "35_landscape.jpg",
                "pexels-jorischlr-19168467.jpg",
                "18_castle.jpg"
            ).filter { it in names }.ifEmpty { availablePhotos.take(4).map { it.name } }

            val kidGrowthCandidates = listOf(
                "kid_growth_02_autumn.jpg",
                "kid_growth_03_beach.jpg",
                "kid_growth_04_birthday.jpg",
                "pexels-kindelmedia-7105871.jpg",
                "pexels-polesietoys-31136700.jpg",
                "pexels-polesietoys-31196663.jpg"
            ).filter { it in names }.ifEmpty { availablePhotos.take(4).map { it.name } }

            val portraitBookCandidates = listOf(
                "fg_10_goddess_silk.jpg",
                "fg_11_goddess_roses.jpg",
                "pexels-dang-vu-hai-683750211-35637625.jpg",
                "pexels-chupanhchandung-13119637.jpg",
                "pexels-cesar-o-neill-26650613-38513230.jpg",
                "pexels-vanngo-ng-105653827-19833629.jpg"
            ).filter { it in names }.ifEmpty { availablePhotos.take(4).map { it.name } }

            val cityLifeCandidates = listOf(
                "11_street_tokyo_neon.jpg",
                "44_city.jpg",
                "39_city.jpg",
                "42_city.jpg",
                "love_story_05_cafe.jpg",
                "19_interior_cafe.jpg",
                "06_pet_dog_golden.jpg"
            ).filter { it in names }.ifEmpty { availablePhotos.take(4).map { it.name } }

            val architectureCandidates = listOf(
                "20_castle.jpg",
                "46_palace.jpg",
                "07_interior.jpg",
                "02_interior.jpg"
            ).filter { it in names }.ifEmpty { availablePhotos.take(4).map { it.name } }

            val now = System.currentTimeMillis()
            _albums.value = listOf(
                PhotoAlbum(
                    id = "album_travel",
                    name = "旅游风景",
                    photoNames = travelCandidates,
                    bgmTrack = "jp_07",
                    createdAt = now
                ),
                PhotoAlbum(
                    id = "album_child_growth",
                    name = "孩子成长",
                    photoNames = kidGrowthCandidates,
                    bgmTrack = "jp_09",
                    createdAt = now + 1
                ),
                PhotoAlbum(
                    id = "album_portrait_book",
                    name = "人像写真",
                    photoNames = portraitBookCandidates,
                    bgmTrack = "jp_16",
                    createdAt = now + 2
                ),
                PhotoAlbum(
                    id = "album_city_life",
                    name = "都市与生活",
                    photoNames = cityLifeCandidates,
                    bgmTrack = "jp_08",
                    createdAt = now + 3
                ),
                PhotoAlbum(
                    id = "album_architecture",
                    name = "古建与空间",
                    photoNames = architectureCandidates,
                    bgmTrack = "jp_24",
                    createdAt = now + 4
                )
            )
            dirty = true
        }

        val currentMem = _memories.value.toMutableMap()
        if (currentMem.isEmpty() && !dbFile().exists()) {
            val now = System.currentTimeMillis()
            val presetSeeds = listOf(
                // 旅游风景
                PhotoMemory("pexels-diana-2910042-4445241.jpg", "2025.10 · 北京慕田峪长城", "秋阳洒满蜿蜒山脊，红叶与古老城砖在暮色薄雾中绵延向远方。", SpatialFxType.AUTUMN_LEAVES, updatedAt = now),
                PhotoMemory("pexels-zhangkaiyv-27514718.jpg", "2025.09 · 北京天坛祈年殿", "流云掠过三重琉璃蓝瓦，仰望祈年殿飞檐，晴空格外辽阔。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("12_arch.jpg", "2025.05 · 首尔景福宫", "朱红宫门宛如天然画框，门内石阶宽广静谧，一步跨入旧日时光。", SpatialFxType.PETALS, updatedAt = now),
                PhotoMemory("12_street_kyoto_alley.jpg", "2025.10 · 京都二年坂", "暮色染暖古木屋檐，远处的八坂塔在晚风与灯火中静静伫立。", SpatialFxType.PETALS, updatedAt = now),
                PhotoMemory("35_landscape.jpg", "2025.07 · 巴厘岛丛林瀑布", "银白飞瀑自青翠峭壁直落深谷，水雾随山风扑面而来，清凉透彻。", SpatialFxType.RAIN, updatedAt = now),
                PhotoMemory("pexels-jorischlr-19168467.jpg", "2025.12 · 瑞士少女峰雪岭", "皑皑雪峰刺破澄澈晴空，山脚云海翻涌，天地之间一片纯净静谧。", SpatialFxType.SNOW, updatedAt = now),
                PhotoMemory("18_castle.jpg", "2025.06 · 德国勃兰登堡林湖", "碧湖绕过林间半岛，木桥轻卧水面，满眼苍翠与白云相映成画。", SpatialFxType.SUN_DUST, updatedAt = now),

                // 孩子成长
                PhotoMemory("kid_growth_02_autumn.jpg", "2024.11 · 公园秋叶长椅", "把整把金黄枫叶抛向半空，那双亮晶晶的眼睛装满了整个秋天。", SpatialFxType.AUTUMN_LEAVES, updatedAt = now),
                PhotoMemory("kid_growth_03_beach.jpg", "2025.07 · 阳光海岸沙滩", "认真堆起第一座海岸沙堡，海浪一次次涌来也挡不住小小的骄傲。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("kid_growth_04_birthday.jpg", "2025.10 · 五岁生日许愿", "摇曳烛光映亮合十的小手，许下一个关于长大和冒险的小小心愿。", SpatialFxType.FIREFLIES, updatedAt = now),
                PhotoMemory("pexels-kindelmedia-7105871.jpg", "2025.05 · 草坪小小飞行员", "戴上复古护目镜就准备起飞，眼里闪着对蓝天和世界的好奇光芒。", SpatialFxType.CONFETTI, updatedAt = now),
                PhotoMemory("pexels-polesietoys-31136700.jpg", "2025.06 · 木屋台阶积木", "午后树影落在木屋门廊，专注搭起心中的小小城堡，安静又认真。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("pexels-polesietoys-31196663.jpg", "2025.10 · 林间落叶小径", "拉着彩色小推车慢悠悠穿过金黄林荫，每一步都是柔软的童年时光。", SpatialFxType.AUTUMN_LEAVES, updatedAt = now),

                // 人像写真
                PhotoMemory("fg_10_goddess_silk.jpg", "2025.08 · 晨光白昼画室", "柔和晨光漫过洁白枕畔，微风与丝绸轻拂，定格慵懒温柔的清晨。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("fg_11_goddess_roses.jpg", "2025.04 · 玫瑰花墙影棚", "浅粉玫瑰悄然环绕身侧，指尖轻拈一片花瓣，连空气都变得浪漫起来。", SpatialFxType.PETALS, updatedAt = now),
                PhotoMemory("pexels-dang-vu-hai-683750211-35637625.jpg", "2025.02 · 古宅朱门新岁", "素雅长衫映衬古朴黑漆木门，红联“国泰民安”寄托静好岁月的祝愿。", SpatialFxType.PETALS, updatedAt = now),
                PhotoMemory("pexels-chupanhchandung-13119637.jpg", "2025.05 · 翠林花篮游园", "一袭青翠织锦与满园绿意相融，手提花篮回眸浅笑，宛若林间仙子。", SpatialFxType.FIREFLIES, updatedAt = now),
                PhotoMemory("pexels-cesar-o-neill-26650613-38513230.jpg", "2025.08 · 落日橘海露台", "晚霞把海面染成温柔橘金色，海风轻扬发梢，定格盛夏最灿烂的黄昏。", SpatialFxType.BOKEH, updatedAt = now),
                PhotoMemory("pexels-vanngo-ng-105653827-19833629.jpg", "2025.07 · 蔚蓝海岸踏浪", "清澈浪花轻拍海岸，回眸的灿烂笑容里藏着一整个夏天的自由与海风。", SpatialFxType.BUBBLES, updatedAt = now),

                // 都市与生活
                PhotoMemory("11_street_tokyo_neon.jpg", "2025.10 · 东京涩谷霓虹", "青蓝与霓虹粉倒映在微湿街面，人潮与光影交织出赛博般的夜色。", SpatialFxType.RAIN, updatedAt = now),
                PhotoMemory("44_city.jpg", "2025.11 · 东京新宿不夜街", "林立的巨幅灯箱点亮深蓝夜空，十字路口川流不息，城市脉搏在此跳动。", SpatialFxType.STARDUST, updatedAt = now),
                PhotoMemory("39_city.jpg", "2025.06 · 欧洲现代城际航拍", "高空俯瞰几何建筑群与放射状广场，午后长影勾勒出利落的城市韵律。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("42_city.jpg", "2025.06 · 柏林马蹄形花园社区", "弧形白色建筑环抱静谧绿地与池塘，百年现代主义人居美学尽收眼底。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("love_story_05_cafe.jpg", "2026.03 · 街角暖阳咖啡馆", "斜阳穿过窗前花影落在木桌上，碰杯的瞬间连空气里的咖啡香都在发光。", SpatialFxType.BOKEH, updatedAt = now),
                PhotoMemory("19_interior_cafe.jpg", "2025.11 · 绿植工业风咖啡馆", "温暖吊灯伴着满室绿意，挑一张藤编椅坐下，享受不被打扰的慢午后。", SpatialFxType.SUN_DUST, updatedAt = now),
                PhotoMemory("06_pet_dog_golden.jpg", "2025.04 · 庭院衔花金毛", "叼着一枝嫩黄郁金香乖乖坐好，毛茸茸的眼神仿佛在说“这朵花送给你”。", SpatialFxType.PETALS, updatedAt = now),

                // 古建与空间
                PhotoMemory("20_castle.jpg", "2025.09 · 欧式穹顶宫殿大厅", "浅绿廊柱托起繁复雕花穹顶，落地窗引来柔和天光，尽显优雅对称之美。", SpatialFxType.STARDUST, updatedAt = now),
                PhotoMemory("46_palace.jpg", "2025.10 · 宫廷镜面藻井穹顶", "层叠金箔与细密镜片拼出璀璨几何星阵，仰望瞬间令人屏息惊叹。", SpatialFxType.STARDUST, updatedAt = now),
                PhotoMemory("07_interior.jpg", "2025.08 · 维多利亚红壁画厅", "深红暗纹壁纸映衬青花瓷盘与壁炉，古典吊灯把岁月沉淀成浓郁油画。", SpatialFxType.EMBERS, updatedAt = now),
                PhotoMemory("02_interior.jpg", "2025.09 · 古堡石砌拱廊", "斑驳石砖层层延伸向远方微光，每一步回响都像穿越数百年的低语。", SpatialFxType.EMBERS, updatedAt = now)
            )
            presetSeeds.filter { it.photoName in names }.forEach { seed ->
                currentMem[seed.photoName] = seed
            }
            if (currentMem.isNotEmpty()) {
                _memories.value = currentMem.toMap()
                dirty = true
            }
        }

        if (dirty) {
            saveToDiskLocked()
        }
    }

    fun getMemory(photoName: String): PhotoMemory? = _memories.value[photoName]

    fun updateMemory(
        photoName: String,
        dateLabel: String?,
        note: String?,
        fxType: SpatialFxType?
    ): PhotoMemory = synchronized(lock) {
        val prev = _memories.value[photoName] ?: PhotoMemory(photoName = photoName)
        val next = prev.copy(
            dateLabel = dateLabel?.trim() ?: prev.dateLabel,
            note = note?.trim() ?: prev.note,
            fxType = fxType ?: prev.fxType,
            updatedAt = System.currentTimeMillis()
        )
        val map = _memories.value.toMutableMap()
        map[photoName] = next
        _memories.value = map.toMap()
        saveToDiskLocked()
        next
    }

    fun setVoiceFile(photoName: String, file: File, durationMs: Long): PhotoMemory = synchronized(lock) {
        val prev = _memories.value[photoName] ?: PhotoMemory(photoName = photoName)
        if (prev.voiceFileName.isNotBlank() && prev.voiceFileName != file.name) {
            File(voiceDir(), prev.voiceFileName).takeIf { it.exists() }?.delete()
        }
        val next = prev.copy(
            voiceFileName = file.name,
            voiceDurationMs = durationMs.coerceAtLeast(1000L),
            updatedAt = System.currentTimeMillis()
        )
        val map = _memories.value.toMutableMap()
        map[photoName] = next
        _memories.value = map.toMap()
        saveToDiskLocked()
        next
    }

    fun saveVoiceBytes(photoName: String, bytes: ByteArray, durationMs: Long): PhotoMemory? = synchronized(lock) {
        if (photoName.isBlank() || bytes.size < 128) return@synchronized null
        val target = allocateVoiceFile(photoName)
        target.writeBytes(bytes)
        setVoiceFile(photoName, target, durationMs)
    }

    fun deleteVoice(photoName: String): PhotoMemory? = synchronized(lock) {
        if (photoName.isBlank()) return@synchronized null
        val prev = _memories.value[photoName] ?: return@synchronized null
        if (prev.voiceFileName.isNotBlank()) {
            File(voiceDir(), prev.voiceFileName).takeIf { it.exists() }?.delete()
        }
        val next = prev.copy(
            voiceFileName = "",
            voiceDurationMs = 0L,
            updatedAt = System.currentTimeMillis()
        )
        val map = _memories.value.toMutableMap()
        map[photoName] = next
        _memories.value = map.toMap()
        saveToDiskLocked()
        next
    }

    fun renameAlbum(albumId: String, newName: String): PhotoAlbum? = synchronized(lock) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return@synchronized null
        var updatedAlbum: PhotoAlbum? = null
        val next = _albums.value.map { alb ->
            if (alb.id != albumId) alb
            else alb.copy(name = trimmed).also { updatedAlbum = it }
        }
        if (updatedAlbum != null) {
            _albums.value = next
            saveToDiskLocked()
        }
        updatedAlbum
    }

    fun bgmFileFor(bgmTrack: String): File? {
        if (!bgmTrack.startsWith("custom:")) return null
        val name = bgmTrack.removePrefix("custom:").trim()
        if (name.isBlank()) return null
        return File(bgmDir(), name).takeIf { it.exists() && it.length() >= 256L }
    }

    fun saveCustomBgmBytes(albumId: String, originalName: String, bytes: ByteArray): PhotoAlbum? = synchronized(lock) {
        if (albumId.isBlank() || bytes.size < 256) return@synchronized null
        val targetAlb = _albums.value.firstOrNull { it.id == albumId } ?: return@synchronized null
        val ext = originalName.substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac") } ?: "m4a"
        val label = originalName.substringBeforeLast('.').trim().take(20).ifBlank { "自定义音乐" }
        val safeAlbId = albumId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val fileName = "${safeAlbId}_${System.currentTimeMillis()}.$ext"
        val targetFile = File(bgmDir(), fileName)
        targetFile.writeBytes(bytes)

        // Clean previous custom audio file owned by this album if unreferenced by others
        if (targetAlb.bgmTrack.startsWith("custom:")) {
            val oldName = targetAlb.bgmTrack.removePrefix("custom:")
            val usedElsewhere = _albums.value.any { it.id != albumId && it.bgmTrack == targetAlb.bgmTrack }
            if (!usedElsewhere && oldName != fileName) {
                File(bgmDir(), oldName).takeIf { it.exists() }?.delete()
            }
        }

        val trackCode = "custom:$fileName"
        var updatedAlbum: PhotoAlbum? = null
        val next = _albums.value.map { alb ->
            if (alb.id != albumId) alb
            else alb.copy(bgmTrack = trackCode, bgmLabel = label).also { updatedAlbum = it }
        }
        _albums.value = next
        saveToDiskLocked()
        updatedAlbum
    }

    fun createAlbum(name: String, initialPhotoName: String? = null): PhotoAlbum = synchronized(lock) {
        val trimmed = name.trim().ifBlank { "新建相册" }
        val existing = _albums.value.firstOrNull { it.name == trimmed }
        if (existing != null) {
            if (!initialPhotoName.isNullOrBlank() && initialPhotoName !in existing.photoNames) {
                return@synchronized setPhotoInAlbum(existing.id, initialPhotoName, true) ?: existing
            }
            return@synchronized existing
        }
        val created = PhotoAlbum(
            id = "alb_${UUID.randomUUID().toString().take(8)}",
            name = trimmed,
            photoNames = initialPhotoName?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList(),
            createdAt = System.currentTimeMillis()
        )
        _albums.value = listOf(created) + _albums.value
        saveToDiskLocked()
        created
    }

    fun deleteAlbum(albumId: String): Boolean = synchronized(lock) {
        val next = _albums.value.filterNot { it.id == albumId }
        if (next.size == _albums.value.size) return@synchronized false
        _albums.value = next
        saveToDiskLocked()
        true
    }

    fun setPhotoInAlbum(albumId: String, photoName: String, included: Boolean): PhotoAlbum? = synchronized(lock) {
        if (photoName.isBlank()) return@synchronized null
        var updatedAlbum: PhotoAlbum? = null
        val next = _albums.value.map { alb ->
            if (alb.id != albumId) {
                alb
            } else {
                val list = alb.photoNames.toMutableList()
                if (included) {
                    if (photoName !in list) list.add(photoName)
                } else {
                    list.removeAll { it == photoName }
                }
                alb.copy(photoNames = list).also { updatedAlbum = it }
            }
        }
        _albums.value = next
        saveToDiskLocked()
        updatedAlbum
    }

    fun reorderAlbumPhotos(albumId: String, orderedPhotoNames: List<String>): PhotoAlbum? = synchronized(lock) {
        val deduped = orderedPhotoNames.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        var updatedAlbum: PhotoAlbum? = null
        val next = _albums.value.map { alb ->
            if (alb.id != albumId) {
                alb
            } else {
                alb.copy(photoNames = deduped).also { updatedAlbum = it }
            }
        }
        if (updatedAlbum != null) {
            _albums.value = next
            saveToDiskLocked()
        }
        updatedAlbum
    }

    fun setAlbumBgm(albumId: String, bgmTrack: String): PhotoAlbum? = synchronized(lock) {
        val normalized = bgmTrack.trim().ifBlank { "none" }
        var updatedAlbum: PhotoAlbum? = null
        val next = _albums.value.map { alb ->
            if (alb.id != albumId) alb
            else {
                val nextLabel = if (normalized.startsWith("custom:")) alb.bgmLabel else ""
                alb.copy(bgmTrack = normalized, bgmLabel = nextLabel).also { updatedAlbum = it }
            }
        }
        if (updatedAlbum != null) {
            _albums.value = next
            saveToDiskLocked()
        }
        updatedAlbum
    }

    fun recordPhotoHash(photoName: String, contentHash: String) = synchronized(lock) {
        if (photoName.isBlank() || contentHash.isBlank()) return@synchronized
        val norm = contentHash.trim().lowercase()
        if (_photoHashes.value[photoName] == norm) return@synchronized
        val next = _photoHashes.value.toMutableMap()
        next[photoName] = norm
        _photoHashes.value = next.toMap()
        saveToDiskLocked()
    }

    fun removePhotoReferences(photoName: String) = synchronized(lock) {
        if (photoName.isBlank()) return@synchronized
        var changed = false
        val nextAlbums = _albums.value.map { alb ->
            if (photoName in alb.photoNames) {
                changed = true
                alb.copy(photoNames = alb.photoNames.filterNot { it == photoName })
            } else {
                alb
            }
        }
        val nextHashes = _photoHashes.value.toMutableMap()
        if (nextHashes.remove(photoName) != null) {
            changed = true
        }
        if (changed) {
            _albums.value = nextAlbums
            _photoHashes.value = nextHashes.toMap()
            saveToDiskLocked()
        }
    }

    fun deletePhotoMemoryAndVoice(photoName: String) = synchronized(lock) {
        if (photoName.isBlank()) return@synchronized
        val prev = _memories.value[photoName]
        if (prev?.voiceFileName?.isNotBlank() == true) {
            File(voiceDir(), prev.voiceFileName).takeIf { it.exists() }?.delete()
        }
        if (prev != null) {
            val map = _memories.value.toMutableMap()
            map.remove(photoName)
            _memories.value = map.toMap()
            saveToDiskLocked()
        }
        removePhotoReferences(photoName)
    }

    fun ensurePhotoHashes(photoFiles: List<File>) = synchronized(lock) {
        val existingSet = photoFiles.map { it.name }.toSet()
        val next = _photoHashes.value.toMutableMap()
        var changed = false

        // Prune hashes for files deleted on headset so mobile detects deletion reliably
        val staleKeys = next.keys.filter { it !in existingSet }
        if (staleKeys.isNotEmpty()) {
            staleKeys.forEach { next.remove(it) }
            changed = true
        }

        for (file in photoFiles) {
            if (!file.exists()) continue
            if (next[file.name].isNullOrBlank()) {
                val hash = computeFileShortHash(file)
                if (hash.isNotBlank()) {
                    next[file.name] = hash
                    changed = true
                }
            }
        }

        if (changed) {
            _photoHashes.value = next.toMap()
            saveToDiskLocked()
        }
    }

    private fun computeFileShortHash(file: File): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().take(8).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    fun toJson(
        existingPhotoNames: Set<String> = emptySet(),
        voiceExistsChecker: (PhotoMemory) -> Boolean = { m ->
            m.voiceFileName.isNotBlank() && File(voiceDir(), m.voiceFileName).exists()
        }
    ): JSONObject {
        val memObj = JSONObject()
        _memories.value.values.forEach { m ->
            memObj.put(
                m.photoName,
                JSONObject().apply {
                    put("photoName", m.photoName)
                    put("dateLabel", m.dateLabel)
                    put("note", m.note)
                    put("fxType", m.fxType.code)
                    put("hasVoice", voiceExistsChecker(m))
                    put("voiceDurationMs", m.voiceDurationMs)
                    put("updatedAt", m.updatedAt)
                }
            )
        }
        val albArr = JSONArray()
        _albums.value.forEach { a ->
            albArr.put(
                JSONObject().apply {
                    put("id", a.id)
                    put("name", a.name)
                    put("bgmTrack", a.bgmTrack)
                    put("bgmLabel", a.bgmLabel)
                    put("createdAt", a.createdAt)
                    put("photoNames", JSONArray(a.photoNames))
                }
            )
        }
        val hashObj = JSONObject()
        _photoHashes.value.forEach { (name, hash) ->
            if (existingPhotoNames.isEmpty() || name in existingPhotoNames) {
                hashObj.put(name, hash)
            }
        }
        return JSONObject().apply {
            put("memories", memObj)
            put("albums", albArr)
            put("existingPhotoNames", JSONArray(existingPhotoNames.toList().sorted()))
            put("photoHashes", hashObj)
        }
    }

    private fun loadFromDisk() = synchronized(lock) {
        val f = dbFile()
        if (!f.exists() || f.length() == 0L) return@synchronized
        runCatching {
            val root = JSONObject(f.readText())
            val memObj = root.optJSONObject("memories")
            val memMap = LinkedHashMap<String, PhotoMemory>()
            if (memObj != null) {
                val keys = memObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val o = memObj.optJSONObject(key) ?: continue
                    val vName = o.optString("voiceFileName", "")
                    val validVoice = if (vName.isNotBlank() && File(voiceDir(), vName).exists()) vName else ""
                    memMap[key] = PhotoMemory(
                        photoName = o.optString("photoName", key),
                        dateLabel = o.optString("dateLabel", ""),
                        note = o.optString("note", ""),
                        fxType = SpatialFxType.fromCode(o.optString("fxType", "none")),
                        voiceFileName = validVoice,
                        voiceDurationMs = if (validVoice.isNotBlank()) o.optLong("voiceDurationMs", 0L) else 0L,
                        updatedAt = o.optLong("updatedAt", 0L)
                    )
                }
            }
            val albArr = root.optJSONArray("albums")
            val albList = mutableListOf<PhotoAlbum>()
            if (albArr != null) {
                for (i in 0 until albArr.length()) {
                    val o = albArr.optJSONObject(i) ?: continue
                    val pArr = o.optJSONArray("photoNames")
                    val pList = mutableListOf<String>()
                    if (pArr != null) {
                        for (j in 0 until pArr.length()) {
                            pArr.optString(j)?.takeIf { it.isNotBlank() }?.let { pList.add(it) }
                        }
                    }
                    albList.add(
                        PhotoAlbum(
                            id = o.optString("id"),
                            name = o.optString("name", "未命名相册"),
                            photoNames = pList,
                            bgmTrack = o.optString("bgmTrack", "jp_07").ifBlank { "jp_07" },
                            bgmLabel = o.optString("bgmLabel", ""),
                            createdAt = o.optLong("createdAt", 0L)
                        )
                    )
                }
            }
            val hashObj = root.optJSONObject("photoHashes")
            val hashMap = LinkedHashMap<String, String>()
            if (hashObj != null) {
                val keys = hashObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hashObj.optString(k, "")
                    if (k.isNotBlank() && v.isNotBlank()) {
                        hashMap[k] = v
                    }
                }
            }
            _memories.value = memMap
            _albums.value = albList
            _photoHashes.value = hashMap
        }.onFailure { err ->
            Log.w(TAG, "loadFromDisk warning: ${err.message}")
        }
    }

    private fun saveToDiskLocked() {
        runCatching {
            val root = JSONObject()
            val memObj = JSONObject()
            _memories.value.values.forEach { m ->
                memObj.put(
                    m.photoName,
                    JSONObject().apply {
                        put("photoName", m.photoName)
                        put("dateLabel", m.dateLabel)
                        put("note", m.note)
                        put("fxType", m.fxType.code)
                        put("voiceFileName", m.voiceFileName)
                        put("voiceDurationMs", m.voiceDurationMs)
                        put("updatedAt", m.updatedAt)
                    }
                )
            }
            val albArr = JSONArray()
            _albums.value.forEach { a ->
                albArr.put(
                    JSONObject().apply {
                        put("id", a.id)
                        put("name", a.name)
                        put("bgmTrack", a.bgmTrack)
                        put("bgmLabel", a.bgmLabel)
                        put("createdAt", a.createdAt)
                        put("photoNames", JSONArray(a.photoNames))
                    }
                )
            }
            val hashObj = JSONObject()
            _photoHashes.value.forEach { (k, v) -> hashObj.put(k, v) }
            root.put("memories", memObj)
            root.put("albums", albArr)
            root.put("photoHashes", hashObj)
            val tmp = File(baseDir(), "memories.json.tmp")
            tmp.writeText(root.toString(2))
            if (!tmp.renameTo(dbFile())) {
                dbFile().writeText(root.toString(2))
                tmp.delete()
            }
        }.onFailure { err ->
            Log.e(TAG, "saveToDisk failed: ${err.message}", err)
        }
    }
}
