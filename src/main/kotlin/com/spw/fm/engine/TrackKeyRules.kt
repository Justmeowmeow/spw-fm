package com.spw.fm.engine

import com.spw.fm.store.*

import java.util.Locale

internal enum class LanguageHint(val displayName: String) {
    CHINESE("华语"),
    JAPANESE("日语"),
    KOREAN("韩语"),
    WESTERN("欧美"),
    INSTRUMENTAL("纯音乐"),
    OTHER("其他")
}

/**
 * 纯字符串规范化与元数据解析规则：严禁依赖数据库桥、Compose 或文件系统 IO。
 */
internal object TrackKeyRules {
    private val ARTIST_SPLIT_REGEX = Regex(
        """\s*(?:,|/|&|;|、)\s*|\s+(?:feat\.?|ft\.?|with|x)\s+""",
        RegexOption.IGNORE_CASE
    )
    private val GENRE_SPLIT_REGEX = Regex("""\s*(?:,|/|;|\||、)\s*""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val INSTRUMENTAL_KEYWORDS = listOf(
        "instrumental", "ost", "soundtrack", "伴奏", "纯音乐", "钢琴", "piano solo", "bgm", "off vocal"
    )
    private val CALM_MOOD_CUES = listOf(
        "unplugged", "acoustic", "piano ver", "钢琴版", "纯音乐", "轻音乐", "lullaby", "摇篮曲", "晚安", "催眠", "ambient"
    )
    private val ENERGETIC_MOOD_CUES = listOf(
        "remix", "club mix", "dj版", "dj ", "hardstyle", "dubstep", "heavy metal", "重金属", "电音"
    )
    private val GENRE_ALIASES: Map<String, String> = mapOf(
        "mandarinpop" to "国语流行", "mandarin pop" to "国语流行", "mandopop" to "国语流行", "mando-pop" to "国语流行",
        "国语流行" to "国语流行", "华语流行" to "国语流行", "中文流行" to "国语流行",
        "cantopop" to "粤语流行", "canto-pop" to "粤语流行", "cantonese pop" to "粤语流行", "粤语流行" to "粤语流行", "港乐" to "粤语流行",
        "westernpop" to "欧美流行", "western pop" to "欧美流行", "欧美流行" to "欧美流行", "国际流行" to "欧美流行", "english pop" to "欧美流行",
        "j-pop" to "日语流行", "jpop" to "日语流行", "j pop" to "日语流行", "日语流行" to "日语流行", "日本流行" to "日语流行",
        "k-pop" to "韩语流行", "kpop" to "韩语流行", "k pop" to "韩语流行", "韩语流行" to "韩语流行", "韩国流行" to "韩语流行",
        "pop" to "流行", "流行" to "流行", "流行音乐" to "流行", "c-pop" to "流行", "cpop" to "流行",
        "rock" to "摇滚", "摇滚" to "摇滚", "alternative" to "摇滚", "alternative rock" to "摇滚",
        "alt-rock" to "摇滚", "britpop" to "摇滚", "punk" to "摇滚", "朋克" to "摇滚",
        "metal" to "摇滚", "金属" to "摇滚", "post-rock" to "摇滚", "后摇" to "摇滚",
        "folk" to "民谣", "民谣" to "民谣", "当代民谣" to "民谣", "都市民谣" to "民谣",
        "acoustic" to "民谣", "singer-songwriter" to "民谣",
        "jazz" to "爵士", "爵士" to "爵士", "blues" to "爵士", "蓝调" to "爵士", "布鲁斯" to "爵士",
        "bossa nova" to "爵士", "swing" to "爵士",
        "electronic" to "电子", "电子" to "电子", "电子音乐" to "电子", "edm" to "电子", "house" to "电子",
        "ambient" to "电子", "synthpop" to "电子", "lo-fi" to "电子", "lofi" to "电子",
        "chillout" to "电子", "trance" to "电子", "techno" to "电子",
        "classical" to "古典", "古典" to "古典", "古典音乐" to "古典", "orchestral" to "古典", "交响" to "古典", "chamber" to "古典",
        "hip-hop" to "说唱", "hip hop" to "说唱", "hiphop" to "说唱", "rap" to "说唱", "说唱" to "说唱", "嘻哈" to "说唱", "中文说唱" to "说唱",
        "r&b" to "R&B", "rnb" to "R&B", "r&b/soul" to "R&B", "soul" to "R&B", "灵魂" to "R&B", "灵魂乐" to "R&B",
        "ost" to "原声音乐", "soundtrack" to "原声音乐", "原声" to "原声音乐", "原声音乐" to "原声音乐",
        "影视原声" to "原声音乐", "电影原声" to "原声音乐", "游戏原声" to "原声音乐", "score" to "原声音乐", "bgm" to "原声音乐",
        "instrumental" to "纯音乐", "纯音乐" to "纯音乐", "轻音乐" to "纯音乐", "new age" to "纯音乐", "新世纪" to "纯音乐",
        "acg" to "ACG", "anime" to "ACG", "动漫" to "ACG", "二次元" to "ACG", "anisong" to "ACG",
        "indie" to "独立", "独立" to "独立", "独立音乐" to "独立", "indie pop" to "独立", "indie rock" to "独立",
        "country" to "乡村", "乡村" to "乡村",
        "dance" to "舞曲", "舞曲" to "舞曲",
        "国风" to "国风", "古风" to "国风", "中国风" to "国风"
    )

    fun normalizePathKey(path: String): String =
        path.trim().replace('\\', '/').lowercase(Locale.ROOT)

    fun stableTrackKey(id: String, path: String): String {
        val normPath = normalizePathKey(path)
        return if (normPath.isNotEmpty()) normPath else "id:${id.trim()}"
    }

    fun normalizeAlbumKey(album: String): String =
        album.trim().lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")

    fun splitArtists(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (part in trimmed.split(ARTIST_SPLIT_REGEX)) {
            val clean = part.trim()
            if (clean.isEmpty()) continue
            val key = clean.lowercase(Locale.ROOT)
            if (seen.add(key)) {
                result += clean
            }
        }
        return result
    }

    fun splitAndNormalizeGenres(raw: String, mergeAliases: Boolean = true): Set<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (part in trimmed.split(GENRE_SPLIT_REGEX)) {
            val clean = part.trim()
            if (clean.isEmpty()) continue
            out += if (mergeAliases) {
                GENRE_ALIASES[clean.lowercase(Locale.ROOT)] ?: clean
            } else {
                clean
            }
        }
        return out
    }

    fun inferLanguageHint(
        title: String,
        artist: String,
        album: String,
        genres: Set<String>
    ): LanguageHint {
        val combinedLower = "$title $album".lowercase(Locale.ROOT)
        if ("纯音乐" in genres || "原声音乐" in genres || INSTRUMENTAL_KEYWORDS.any { combinedLower.contains(it) }) {
            return LanguageHint.INSTRUMENTAL
        }
        val text = "$title $artist"
        var hasKana = false
        var hasHangul = false
        var hasHan = false
        var hasLatin = false
        for (ch in text) {
            val block = Character.UnicodeBlock.of(ch)
            when (block) {
                Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA -> hasKana = true
                Character.UnicodeBlock.HANGUL_SYLLABLES, Character.UnicodeBlock.HANGUL_JAMO -> hasHangul = true
                Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS, Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A -> hasHan = true
                else -> if (ch in 'A'..'Z' || ch in 'a'..'z') hasLatin = true
            }
        }
        return when {
            hasKana -> LanguageHint.JAPANESE
            hasHangul -> LanguageHint.KOREAN
            hasHan -> LanguageHint.CHINESE
            hasLatin -> LanguageHint.WESTERN
            else -> LanguageHint.OTHER
        }
    }

    fun inferMoodCue(title: String, album: String): Int {
        val text = "$title $album".lowercase(Locale.ROOT)
        if (CALM_MOOD_CUES.any { text.contains(it) }) return -1
        if (ENERGETIC_MOOD_CUES.any { text.contains(it) }) return 1
        return 0
    }

    fun decadeLabel(year: Int): String? = when (year) {
        in 2020..2029 -> "2020 年代"
        in 2010..2019 -> "2010 年代"
        in 2000..2009 -> "2000 年代"
        in 1990..1999 -> "1990 年代"
        in 1980..1989 -> "1980 年代"
        in 1900..1979 -> "1980 年前"
        else -> null
    }
}
