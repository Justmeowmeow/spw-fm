package com.spw.fm

import java.time.Instant
import java.time.ZoneId

internal enum class FmMode(val label: String, val temperature: Double) {
    DEFAULT("默认", 0.70),
    FAMILIAR("熟悉", 0.35),
    EXPLORE("探索", 1.15)
}

internal enum class ChannelDimension(val label: String) {
    ALL("全部"),
    MOOD("氛围"),
    LANGUAGE("语种"),
    GENRE("曲风"),
    DECADE("年代")
}

internal data class AcousticMoodCalibration(
    val bpmLo: Float,
    val bpmHi: Float,
    val energyLo: Float,
    val energyHi: Float,
    val brightLo: Float,
    val brightHi: Float,
    val dynLo: Float,
    val dynHi: Float
) {
    fun normBpm(v: Float): Float = norm(v, bpmLo, bpmHi)
    fun normEnergy(v: Float): Float = norm(v, energyLo, energyHi)
    fun normBright(v: Float): Float = norm(v, brightLo, brightHi)
    fun normDyn(v: Float): Float = norm(v, dynLo, dynHi)

    private fun norm(v: Float, lo: Float, hi: Float): Float {
        val span = (hi - lo).coerceAtLeast(1e-4f)
        return ((v - lo) / span).coerceIn(0f, 1f)
    }

    companion object {
        const val MIN_ADAPTIVE_TRACKS = 20
        val DEFAULT = AcousticMoodCalibration(
            bpmLo = 72f, bpmHi = 148f,
            energyLo = 0.48f, energyHi = 0.82f,
            brightLo = 0.38f, brightHi = 0.66f,
            dynLo = 0.32f, dynHi = 0.70f
        )

        fun fromVectors(vectors: List<AcousticVector>): AcousticMoodCalibration {
            if (vectors.size < MIN_ADAPTIVE_TRACKS) return DEFAULT
            val n = vectors.size
            val bpms = FloatArray(n) { vectors[it].bpm }.also { it.sort() }
            val energies = FloatArray(n) { vectors[it].energy }.also { it.sort() }
            val brights = FloatArray(n) { vectors[it].brightness }.also { it.sort() }
            val dyns = FloatArray(n) { vectors[it].dynamicRange }.also { it.sort() }
            val loIdx = ((n - 1) * 0.15).toInt()
            val hiIdx = ((n - 1) * 0.85).toInt()
            fun pickRange(arr: FloatArray, defLo: Float, defHi: Float, minSpread: Float): Pair<Float, Float> {
                val lo = arr[loIdx]
                val hi = arr[hiIdx]
                return if (hi - lo >= minSpread) lo to hi else defLo to defHi
            }
            val (bLo, bHi) = pickRange(bpms, DEFAULT.bpmLo, DEFAULT.bpmHi, 12f)
            val (eLo, eHi) = pickRange(energies, DEFAULT.energyLo, DEFAULT.energyHi, 0.08f)
            val (brLo, brHi) = pickRange(brights, DEFAULT.brightLo, DEFAULT.brightHi, 0.06f)
            val (dLo, dHi) = pickRange(dyns, DEFAULT.dynLo, DEFAULT.dynHi, 0.08f)
            return AcousticMoodCalibration(bLo, bHi, eLo, eHi, brLo, brHi, dLo, dHi)
        }
    }
}

internal enum class AcousticMood(val key: String, val label: String) {
    CHILL("chill", "舒缓放松"),
    UPBEAT("upbeat", "轻快律动"),
    ENERGETIC("energetic", "高能活力"),
    LATE_NIGHT("late_night", "深夜静谧");

    fun matches(
        v: AcousticVector,
        calibration: AcousticMoodCalibration = AcousticMoodCalibration.DEFAULT
    ): Boolean {
        val nb = calibration.normBpm(v.bpm)
        val ne = calibration.normEnergy(v.energy)
        val nbr = calibration.normBright(v.brightness)
        val nd = calibration.normDyn(v.dynamicRange)
        val calm = 0.35f * (1f - nb) + 0.30f * (1f - ne) + 0.20f * (1f - nbr) + 0.15f * nd
        val arousal = 0.35f * ne + 0.30f * nb + 0.25f * nbr + 0.10f * (1f - nd)
        val night = 0.40f * (1f - nbr) + 0.30f * (1f - ne) + 0.20f * (1f - nb) + 0.10f * nd
        return when (this) {
            CHILL -> calm >= 0.60f && nb <= 0.55f && ne <= 0.65f
            LATE_NIGHT -> night >= 0.62f && nbr <= 0.45f && ne <= 0.58f
            ENERGETIC -> arousal >= 0.72f && (ne >= 0.55f || nb >= 0.65f)
            UPBEAT -> nb in 0.28f..0.85f && nbr >= 0.35f && ne in 0.25f..0.84f &&
                calm < 0.60f && arousal < 0.76f
        }
    }

    companion object {
        fun fromKey(key: String): AcousticMood? = entries.firstOrNull { it.key == key }
    }
}

internal enum class TimeSlot(val bit: Int, val shortReason: String) {
    MORNING(1, "清晨轻快"),
    AFTERNOON(2, "午后节奏"),
    EVENING(4, "傍晚暖调"),
    LATE_NIGHT(8, "深夜舒缓");

    companion object {
        fun fromEpochMs(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): TimeSlot {
            val hour = Instant.ofEpochMilli(epochMs).atZone(zoneId).hour
            return when (hour) {
                in 6..11 -> MORNING
                in 12..17 -> AFTERNOON
                in 18..22 -> EVENING
                else -> LATE_NIGHT
            }
        }
    }
}

internal data class RecommendationPick(
    val track: FmTrack,
    val reason: String
)

internal sealed interface FmChannel {
    val id: String
    val name: String

    data object Personal : FmChannel {
        override val id: String = "personal"
        override val name: String = "私人电台"
    }

    data object Heart : FmChannel {
        override val id: String = "heart"
        override val name: String = "红心电台"
    }

    data class Category(
        override val id: String,
        override val name: String,
        val dimension: ChannelDimension
    ) : FmChannel
}

internal data class ChannelEntry(
    val channel: FmChannel,
    val playableCount: Int
)

internal data class TagCoverageReport(
    val totalPlayable: Int = 0,
    val genreTagged: Int = 0,
    val decadeTagged: Int = 0,
    val languageTagged: Int = 0
) {
    val genrePercent: Int get() = if (totalPlayable > 0) (genreTagged * 100) / totalPlayable else 100
    val decadePercent: Int get() = if (totalPlayable > 0) (decadeTagged * 100) / totalPlayable else 100
    val languagePercent: Int get() = if (totalPlayable > 0) (languageTagged * 100) / totalPlayable else 100

    fun hintFor(dimension: ChannelDimension): String? {
        if (totalPlayable < MIN_LIBRARY_FOR_HINT) return null
        return when (dimension) {
            ChannelDimension.MOOD -> null
            ChannelDimension.GENRE -> if (genrePercent < LOW_COVERAGE_THRESHOLD) {
                "曲库中仅 ${genrePercent}% 的歌曲带有曲风标签，补充后分类会更齐全"
            } else null
            ChannelDimension.DECADE -> if (decadePercent < LOW_COVERAGE_THRESHOLD) {
                "曲库中仅 ${decadePercent}% 的歌曲带有发行年份，补充后年代分类会更准确"
            } else null
            ChannelDimension.LANGUAGE -> if (languagePercent < LOW_COVERAGE_THRESHOLD) {
                "曲库中仅 ${languagePercent}% 的歌曲可识别语种，检查标题或歌手信息可改善归类"
            } else null
            ChannelDimension.ALL -> when {
                genrePercent < LOW_COVERAGE_THRESHOLD && decadePercent < LOW_COVERAGE_THRESHOLD ->
                    "曲库曲风（${genrePercent}%）和年份（${decadePercent}%）标签较少，补充后分类频道会更丰富"
                genrePercent < LOW_COVERAGE_THRESHOLD ->
                    "曲库中仅 ${genrePercent}% 的歌曲带有曲风标签，补充后分类会更齐全"
                decadePercent < LOW_COVERAGE_THRESHOLD ->
                    "曲库中仅 ${decadePercent}% 的歌曲带有发行年份，补充后年代分类会更准确"
                else -> null
            }
        }
    }

    companion object {
        const val MIN_LIBRARY_FOR_HINT = 20
        const val LOW_COVERAGE_THRESHOLD = 30
    }
}

internal data class TrackFeedback(
    val hearted: Boolean = false,
    val blocked: Boolean = false,
    val completions: Int = 0,
    val shortSkips: Int = 0,
    val midSkips: Int = 0,
    val lastPlayedAtMs: Long = 0L,
    val lastSkippedAtMs: Long = 0L,
    val timeSlotMask: Int = 0
)

internal data class TasteProfileSnapshot(
    val byTrackKey: Map<String, TrackFeedback> = emptyMap()
) {
    val heartedKeys: Set<String> by lazy {
        byTrackKey.filterValues { it.hearted && !it.blocked }.keys
    }

    val blockedKeys: Set<String> by lazy {
        byTrackKey.filterValues { it.blocked }.keys
    }

    fun feedbackFor(trackKey: String): TrackFeedback =
        byTrackKey[trackKey] ?: TrackFeedback()

    fun withUpdated(trackKey: String, transform: (TrackFeedback) -> TrackFeedback): TasteProfileSnapshot {
        val next = transform(feedbackFor(trackKey))
        val updated = LinkedHashMap(byTrackKey)
        if (next == TrackFeedback()) {
            updated.remove(trackKey)
        } else {
            updated[trackKey] = next
        }
        return TasteProfileSnapshot(updated)
    }
}

/** 轻量声学特征数值（供进阶声学层接入；纯元数据模式下为 null）。 */
internal data class AcousticVector(
    val bpm: Float,
    val energy: Float,
    val brightness: Float,
    val dynamicRange: Float
)

internal data class TrackFeatures(
    val trackKey: String,
    val primaryArtist: String,
    val artists: List<String>,
    val albumKey: String,
    val year: Int,
    val decade: String?,
    val genres: Set<String>,
    val language: LanguageHint,
    val durationMs: Long
)
