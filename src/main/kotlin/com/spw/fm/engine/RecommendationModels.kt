package com.spw.fm.engine

import com.spw.fm.store.*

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
    val dynHi: Float,
    val pulseLo: Float = 0.18f,
    val pulseHi: Float = 0.72f,
    val percLo: Float = 0.18f,
    val percHi: Float = 0.68f,
    val roughLo: Float = 0.08f,
    val roughHi: Float = 0.38f,
    val lowLo: Float = 0.20f,
    val lowHi: Float = 0.52f,
    val highLo: Float = 0.02f,
    val highHi: Float = 0.12f
) {
    fun normBpm(v: Float): Float = norm(v, bpmLo, bpmHi)
    fun normEnergy(v: Float): Float = norm(v, energyLo, energyHi)
    fun normBright(v: Float): Float = norm(v, brightLo, brightHi)
    fun normDyn(v: Float): Float = norm(v, dynLo, dynHi)
    fun normPulse(v: Float): Float = norm(v, pulseLo, pulseHi)
    fun normPerc(v: Float): Float = norm(v, percLo, percHi)
    fun normRough(v: Float): Float = norm(v, roughLo, roughHi)
    fun normLow(v: Float): Float = norm(v, lowLo, lowHi)
    fun normHigh(v: Float): Float = norm(v, highLo, highHi)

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
            dynLo = 0.32f, dynHi = 0.70f,
            pulseLo = 0.18f, pulseHi = 0.72f,
            percLo = 0.18f, percHi = 0.68f,
            roughLo = 0.08f, roughHi = 0.38f
        )

        fun fromVectors(vectors: List<AcousticVector>): AcousticMoodCalibration {
            if (vectors.size < MIN_ADAPTIVE_TRACKS) return DEFAULT
            val n = vectors.size
            val bpms = FloatArray(n) { vectors[it].bpm }.also { it.sort() }
            val energies = FloatArray(n) { vectors[it].energy }.also { it.sort() }
            val brights = FloatArray(n) { vectors[it].brightness }.also { it.sort() }
            val dyns = FloatArray(n) { vectors[it].dynamicRange }.also { it.sort() }
            val pulses = FloatArray(n) { vectors[it].pulseClarity }.also { it.sort() }
            val percs = FloatArray(n) { vectors[it].percussiveness }.also { it.sort() }
            val roughs = FloatArray(n) { vectors[it].roughness }.also { it.sort() }
            val lows = FloatArray(n) { vectors[it].lowBandRatio }.also { it.sort() }
            val highs = FloatArray(n) { vectors[it].highBandRatio }.also { it.sort() }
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
            val (pcLo, pcHi) = pickRange(pulses, DEFAULT.pulseLo, DEFAULT.pulseHi, 0.08f)
            val (prLo, prHi) = pickRange(percs, DEFAULT.percLo, DEFAULT.percHi, 0.06f)
            val (rgLo, rgHi) = pickRange(roughs, DEFAULT.roughLo, DEFAULT.roughHi, 0.06f)
            val (lwLo, lwHi) = pickRange(lows, DEFAULT.lowLo, DEFAULT.lowHi, 0.06f)
            val (hgLo, hgHi) = pickRange(highs, DEFAULT.highLo, DEFAULT.highHi, 0.03f)
            return AcousticMoodCalibration(
                bLo, bHi, eLo, eHi, brLo, brHi, dLo, dHi, pcLo, pcHi, prLo, prHi, rgLo, rgHi,
                lwLo, lwHi, hgLo, hgHi
            )
        }
    }
}

internal enum class AcousticMood(val key: String, val label: String) {
    CHILL("chill", "舒缓放松"),
    UPBEAT("upbeat", "轻快律动"),
    ENERGETIC("energetic", "高能活力"),
    LATE_NIGHT("late_night", "深夜静谧");

    fun score(
        v: AcousticVector,
        calibration: AcousticMoodCalibration = AcousticMoodCalibration.DEFAULT,
        features: TrackFeatures? = null
    ): Float {
        val nb = calibration.normBpm(v.bpm)
        val ne = calibration.normEnergy(v.energy)
        val nbr = calibration.normBright(v.brightness)
        val nd = calibration.normDyn(v.dynamicRange)
        val nPulse = calibration.normPulse(v.pulseClarity)
        val nPerc = calibration.normPerc(v.percussiveness)
        val nRough = calibration.normRough(v.roughness)
        val nLow = calibration.normLow(v.lowBandRatio)
        val nHigh = calibration.normHigh(v.highBandRatio)
        // 基于曲库相对分位 nPulse 计算节拍置信度，仅弱化真正无鼓曲目的假高 BPM
        val beatConf = ((nPulse - 0.05f) / 0.30f).coerceIn(0f, 1f)
        val effNb = nb * beatConf + 0.25f * (1f - beatConf)
        val prior = metadataPrior(features, this)
        val raw = when (this) {
            ENERGETIC -> 0.27f * nPerc + 0.22f * effNb + 0.18f * nRough + 0.13f * ne + 0.10f * nbr +
                0.05f * nLow + 0.05f * nHigh
            UPBEAT -> {
                val tempoBell = (1f - kotlin.math.abs(effNb - 0.56f) / 0.42f).coerceIn(0f, 1f)
                0.32f * nPulse + 0.25f * tempoBell + 0.20f * nbr + 0.11f * nPerc +
                    0.06f * (1f - nRough) + 0.06f * nHigh
            }
            CHILL -> 0.29f * (1f - nPerc) + 0.24f * (1f - effNb) + 0.20f * (1f - nRough) +
                0.19f * nd + 0.08f * (1f - nHigh)
            LATE_NIGHT -> 0.32f * (1f - nbr) + 0.20f * (1f - nRough) + 0.20f * (1f - ne) +
                0.18f * (1f - nPerc) + 0.05f * (1f - nHigh) + 0.05f * nLow
        }
        return (raw + prior).coerceIn(0f, 1f)
    }

    fun matches(
        v: AcousticVector,
        calibration: AcousticMoodCalibration = AcousticMoodCalibration.DEFAULT,
        features: TrackFeatures? = null
    ): Boolean {
        val nb = calibration.normBpm(v.bpm)
        val ne = calibration.normEnergy(v.energy)
        val nbr = calibration.normBright(v.brightness)
        val nPulse = calibration.normPulse(v.pulseClarity)
        val nPerc = calibration.normPerc(v.percussiveness)
        val nRough = calibration.normRough(v.roughness)
        val beatConf = ((nPulse - 0.05f) / 0.30f).coerceIn(0f, 1f)
        val effNb = nb * beatConf + 0.25f * (1f - beatConf)
        val sEn = ENERGETIC.score(v, calibration, features)
        val sUp = UPBEAT.score(v, calibration, features)
        val sCh = CHILL.score(v, calibration, features)
        val sLn = LATE_NIGHT.score(v, calibration, features)
        return when (this) {
            ENERGETIC -> nPerc >= 0.44f && (effNb >= 0.42f || nRough >= 0.55f) && ne >= 0.12f &&
                sEn >= 0.60f && sEn > maxOf(sCh, sLn)
            UPBEAT -> nPulse >= 0.32f && effNb in 0.28f..0.82f && nbr >= 0.32f && ne >= 0.22f &&
                sUp >= 0.54f && sUp > maxOf(sCh, sLn) && sUp >= sEn - 0.06f
            CHILL -> nPerc <= 0.48f && effNb <= 0.52f && nRough <= 0.52f &&
                sCh >= 0.58f && sCh > maxOf(sEn, sUp)
            LATE_NIGHT -> nbr <= 0.40f && nRough <= 0.46f && ne <= 0.54f && nPerc <= 0.46f &&
                effNb <= 0.54f && sLn >= 0.60f && sLn > maxOf(sEn, sUp)
        }
    }

    companion object {
        private val CALM_GENRES = setOf("民谣", "古典", "纯音乐", "爵士", "原声音乐")
        private val HIGH_ENERGY_GENRES = setOf("摇滚", "电子", "说唱", "舞曲")
        private val GROOVE_GENRES = setOf(
            "R&B", "舞曲", "电子", "流行", "国语流行", "粤语流行", "欧美流行", "日语流行", "韩语流行"
        )

        private fun metadataPrior(features: TrackFeatures?, mood: AcousticMood): Float {
            if (features == null) return 0f
            val genres = features.genres
            val isInstrumental = features.language == LanguageHint.INSTRUMENTAL
            val hasHighEnergy = genres.any { it in HIGH_ENERGY_GENRES }
            val hasCalm = isInstrumental || genres.any { it in CALM_GENRES }
            val hasGroove = genres.any { it in GROOVE_GENRES }
            val isStrictCalm = isInstrumental || "古典" in genres || "纯音乐" in genres
            val base = when (mood) {
                ENERGETIC -> when {
                    hasHighEnergy -> 0.08f
                    hasCalm -> -0.12f
                    else -> 0f
                }
                CHILL -> when {
                    hasHighEnergy -> -0.12f
                    hasCalm -> 0.08f
                    else -> 0f
                }
                LATE_NIGHT -> when {
                    hasHighEnergy -> -0.14f
                    hasCalm || "R&B" in genres -> 0.07f
                    else -> 0f
                }
                UPBEAT -> when {
                    isStrictCalm && !hasGroove -> -0.10f
                    hasGroove && !isStrictCalm -> 0.05f
                    else -> 0f
                }
            }
            val cueAdj = when (mood) {
                ENERGETIC -> features.moodCue * 0.05f
                UPBEAT -> if (features.moodCue > 0) 0.04f else if (features.moodCue < 0) -0.04f else 0f
                CHILL -> -features.moodCue * 0.05f
                LATE_NIGHT -> -features.moodCue * 0.05f
            }
            return (base + cueAdj).coerceIn(-0.14f, 0.12f)
        }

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

    data object RecentAdded : FmChannel {
        override val id: String = "recent_added"
        override val name: String = "最近入库"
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

/** 轻量声学特征数值（15 维：节奏/能量/亮度/动态/律动/打击感/粗糙度 + 高低频占比 + 6 维响度无关音色 MFCC）。 */
internal data class AcousticVector(
    val bpm: Float,
    val energy: Float,
    val brightness: Float,
    val dynamicRange: Float,
    val pulseClarity: Float = 0.42f,
    val percussiveness: Float = 0.38f,
    val roughness: Float = 0.18f,
    val lowBandRatio: Float = 0.36f,
    val highBandRatio: Float = 0.06f,
    val timbre1: Float = 0f,
    val timbre2: Float = 0f,
    val timbre3: Float = 0f,
    val timbre4: Float = 0f,
    val timbre5: Float = 0f,
    val timbre6: Float = 0f
) {
    fun hasTimbre(): Boolean =
        timbre1 != 0f || timbre2 != 0f || timbre3 != 0f ||
            timbre4 != 0f || timbre5 != 0f || timbre6 != 0f
}

internal data class TrackFeatures(
    val trackKey: String,
    val primaryArtist: String,
    val artists: List<String>,
    val albumKey: String,
    val year: Int,
    val decade: String?,
    val genres: Set<String>,
    val language: LanguageHint,
    val durationMs: Long,
    val moodCue: Int = 0
)
