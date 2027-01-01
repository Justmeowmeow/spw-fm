package com.spw.fm.engine

import com.spw.fm.store.*

import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 纯本地确定性推荐引擎：支持可注入 Clock、ZoneId 与 Random，无需真实 SPW 宿主即可完整单测。
 */
internal class RecommendationEngine(
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val zoneId: ZoneId = ZoneId.systemDefault()
) {
    private data class ContextProfile(
        val artistWeights: Map<String, Double>,
        val genreWeights: Map<String, Double>,
        val langWeights: Map<LanguageHint, Double>,
        val maxArtistWeight: Double,
        val maxGenreWeight: Double,
        val maxLangWeight: Double,
        val weightedYearSum: Double,
        val yearWeightTotal: Double,
        val acousticMean: AcousticVector?,
        val penaltyArtists: Map<String, Double>,
        val penaltyGenres: Map<String, Double>,
        val skipPenaltyArtists: Map<String, Double>,
        val skipPenaltyGenres: Map<String, Double>
    ) {
        val avgYear: Double? get() = if (yearWeightTotal > 0.0) weightedYearSum / yearWeightTotal else null
    }

    fun pickNext(
        snapshot: LibrarySnapshot,
        channel: FmChannel,
        mode: FmMode,
        profile: TasteProfileSnapshot,
        recentTrackKeys: List<String>,
        currentTrackKey: String?,
        acousticLookup: (String) -> AcousticVector? = { null },
        acousticWeight: Double = 0.0,
        snoozedArtists: Set<String> = emptySet(),
        snoozedAlbums: Set<String> = emptySet(),
        timeOfDayEnabled: Boolean = true
    ): FmTrack? = pickNextWithReason(
        snapshot = snapshot,
        channel = channel,
        mode = mode,
        profile = profile,
        recentTrackKeys = recentTrackKeys,
        currentTrackKey = currentTrackKey,
        acousticLookup = acousticLookup,
        acousticWeight = acousticWeight,
        snoozedArtists = snoozedArtists,
        snoozedAlbums = snoozedAlbums,
        timeOfDayEnabled = timeOfDayEnabled
    )?.track

    fun pickNextWithReason(
        snapshot: LibrarySnapshot,
        channel: FmChannel,
        mode: FmMode,
        profile: TasteProfileSnapshot,
        recentTrackKeys: List<String>,
        currentTrackKey: String?,
        acousticLookup: (String) -> AcousticVector? = { null },
        acousticWeight: Double = 0.0,
        snoozedArtists: Set<String> = emptySet(),
        snoozedAlbums: Set<String> = emptySet(),
        timeOfDayEnabled: Boolean = true
    ): RecommendationPick? {
        val allTracks = snapshot.tracks
        if (allTracks.isEmpty()) return null

        fun isSnoozed(track: FmTrack): Boolean {
            if (snoozedArtists.isEmpty() && snoozedAlbums.isEmpty()) return false
            val f = snapshot.featuresOf(track)
            if (snoozedAlbums.isNotEmpty() && f.albumKey.isNotEmpty() && f.albumKey in snoozedAlbums) return true
            if (snoozedArtists.isNotEmpty() && f.artists.any { it in snoozedArtists }) return true
            return false
        }

        val nowMs = clock()
        val moodCalibration = if (channel is FmChannel.Category && channel.dimension == ChannelDimension.MOOD) {
            ChannelCatalog.computeMoodCalibration(snapshot, profile, acousticLookup)
        } else {
            AcousticMoodCalibration.DEFAULT
        }
        val recentAddedKeys = if (channel == FmChannel.RecentAdded) {
            ChannelCatalog.recentAddedTrackKeys(snapshot, profile, nowMs)
        } else null
        var totalPoolCount = 0
        var nonCurrentCount = 0
        var unsnoozedPoolCount = 0
        var singleFallback: FmTrack? = null
        for (i in allTracks.indices) {
            val track = allTracks[i]
            if (!ChannelCatalog.matchesChannel(snapshot, track, channel, profile, acousticLookup, moodCalibration, nowMs, recentAddedKeys)) continue
            totalPoolCount++
            if (singleFallback == null) singleFallback = track
            if (track.trackKey != currentTrackKey) nonCurrentCount++
            if (!isSnoozed(track)) unsnoozedPoolCount++
        }
        if (totalPoolCount == 0) return null
        if (totalPoolCount == 1) {
            val only = singleFallback!!
            return RecommendationPick(only, defaultChannelReason(channel, mode))
        }

        val respectSnooze = unsnoozedPoolCount > 0
        val allowCurrentFallback = nonCurrentCount == 0
        val effectiveCount = if (allowCurrentFallback) totalPoolCount else nonCurrentCount
        val cooldownWindow = when {
            effectiveCount > 120 -> 25
            effectiveCount > 40 -> 15
            effectiveCount > 16 -> 8
            effectiveCount > 6 -> 3
            else -> 1
        }
        val cooldownKeys = HashSet<String>(cooldownWindow * 2)
        val coolStart = (recentTrackKeys.size - cooldownWindow).coerceAtLeast(0)
        for (i in coolStart until recentTrackKeys.size) {
            cooldownKeys.add(recentTrackKeys[i])
        }

        val timeSlot = TimeSlot.fromEpochMs(nowMs, zoneId)
        val clampedAcousticWeight = acousticWeight.coerceIn(0.0, 0.7)
        val currentAcoustic = if (clampedAcousticWeight > 0.0 && currentTrackKey != null) {
            acousticLookup(currentTrackKey)
        } else null
        val context = buildContext(snapshot, profile, recentTrackKeys, acousticLookup, clampedAcousticWeight > 0.0, nowMs)

        val recent3Artists = HashSet<String>()
        val recent5Albums = HashSet<String>()
        val recent2Genres = HashSet<String>()
        val recentStart = (recentTrackKeys.size - 5).coerceAtLeast(0)
        val artistStart = (recentTrackKeys.size - 3).coerceAtLeast(recentStart)
        val genreStart = (recentTrackKeys.size - 2).coerceAtLeast(recentStart)
        for (i in recentStart until recentTrackKeys.size) {
            val t = snapshot.byTrackKey[recentTrackKeys[i]] ?: continue
            val f = snapshot.featuresOf(t)
            if (f.albumKey.isNotEmpty()) recent5Albums.add(f.albumKey)
            if (i >= artistStart) {
                for (a in f.artists) recent3Artists.add(a)
            }
            if (i >= genreStart) {
                for (g in f.genres) recent2Genres.add(g)
            }
        }

        val totalArtistW = max(1.0, context.maxArtistWeight)
        val totalGenreW = max(1.0, context.maxGenreWeight)
        val totalLangW = max(1.0, context.maxLangWeight)
        val topK = TOP_K.coerceAtMost(effectiveCount)
        val useStratifiedPersonal = channel == FmChannel.Personal
        val heartedTop = TopKBuffer(topK)
        val nonHeartedTop = TopKBuffer(topK)

        fun collectCandidates(respectCooldown: Boolean, applySnooze: Boolean) {
            heartedTop.clear()
            nonHeartedTop.clear()
            for (i in allTracks.indices) {
                val track = allTracks[i]
                if (!ChannelCatalog.matchesChannel(snapshot, track, channel, profile, acousticLookup, moodCalibration, nowMs, recentAddedKeys)) continue
                if (applySnooze && isSnoozed(track)) continue
                val key = track.trackKey
                if (!allowCurrentFallback && key == currentTrackKey) continue
                if (respectCooldown && key in cooldownKeys) continue

                val features = snapshot.featuresOf(track)
                val fb = profile.feedbackFor(key)
                val hostBehavior = snapshot.behaviorOf(track)
                val acVec = if (clampedAcousticWeight > 0.0 || (channel == FmChannel.Personal && timeOfDayEnabled)) {
                    acousticLookup(key)
                } else null
                val scored = scoreTrackWithReason(
                    features = features,
                    fb = fb,
                    hostBehavior = hostBehavior,
                    context = context,
                    totalArtistW = totalArtistW,
                    totalGenreW = totalGenreW,
                    totalLangW = totalLangW,
                    channel = channel,
                    mode = mode,
                    nowMs = nowMs,
                    timeSlot = timeSlot,
                    timeOfDayEnabled = timeOfDayEnabled,
                    recent3Artists = recent3Artists,
                    recent5Albums = recent5Albums,
                    recent2Genres = recent2Genres,
                    acousticVector = acVec,
                    currentAcoustic = currentAcoustic,
                    acousticWeight = clampedAcousticWeight,
                    moodCalibration = moodCalibration
                )

                if (useStratifiedPersonal) {
                    val isHearted = fb.hearted || (hostBehavior?.isFavorite == true)
                    if (isHearted) {
                        heartedTop.offer(track, scored.reason, scored.score)
                    } else {
                        nonHeartedTop.offer(track, scored.reason, scored.score)
                    }
                } else {
                    nonHeartedTop.offer(track, scored.reason, scored.score)
                }
            }
        }

        collectCandidates(respectCooldown = true, applySnooze = respectSnooze)
        if (heartedTop.size == 0 && nonHeartedTop.size == 0) {
            collectCandidates(respectCooldown = false, applySnooze = respectSnooze)
        }
        if (heartedTop.size == 0 && nonHeartedTop.size == 0 && respectSnooze) {
            collectCandidates(respectCooldown = false, applySnooze = false)
        }
        if (heartedTop.size == 0 && nonHeartedTop.size == 0) {
            return RecommendationPick(singleFallback!!, defaultChannelReason(channel, mode))
        }

        val chosenBucket = if (!useStratifiedPersonal) {
            nonHeartedTop
        } else {
            when {
                heartedTop.size == 0 -> nonHeartedTop
                nonHeartedTop.size == 0 -> heartedTop
                else -> {
                    val recentTail = ArrayList<String>(4)
                    val tailStart = (recentTrackKeys.size - 3).coerceAtLeast(0)
                    for (i in tailStart until recentTrackKeys.size) {
                        recentTail.add(recentTrackKeys[i])
                    }
                    if (currentTrackKey != null && recentTail.lastOrNull() != currentTrackKey) {
                        if (recentTail.size >= 3) {
                            recentTail.removeAt(0)
                        }
                        recentTail.add(currentTrackKey)
                    }
                    var recentHeartedInLast3 = 0
                    for (key in recentTail) {
                        if (isKeyHearted(snapshot, profile, key)) {
                            recentHeartedInLast3++
                        }
                    }
                    val lastWasHearted = recentTail.lastOrNull()?.let { isKeyHearted(snapshot, profile, it) } == true
                    val pHeart = heartedBucketProbability(
                        mode = mode,
                        heartedCandidates = heartedTop.totalSeen,
                        nonHeartedCandidates = nonHeartedTop.totalSeen,
                        recentHeartedInLast3 = recentHeartedInLast3,
                        lastWasHearted = lastWasHearted
                    )
                    if (random.nextDouble() < pHeart) heartedTop else nonHeartedTop
                }
            }
        }

        val temperature = when (channel) {
            FmChannel.Personal -> mode.temperature
            FmChannel.Heart -> 0.85
            FmChannel.RecentAdded -> 0.75
            is FmChannel.Category -> 0.70
        }
        val idx = sampleSoftmaxIndex(chosenBucket.scores, chosenBucket.size, temperature)
        return RecommendationPick(chosenBucket.tracks[idx]!!, chosenBucket.reasons[idx] ?: defaultChannelReason(channel, mode))
    }

    private class TopKBuffer(capacity: Int) {
        val tracks = arrayOfNulls<FmTrack>(capacity)
        val reasons = arrayOfNulls<String>(capacity)
        val scores = DoubleArray(capacity)
        var size = 0
            private set
        var totalSeen = 0
            private set

        fun clear() {
            size = 0
            totalSeen = 0
        }

        fun offer(track: FmTrack, reason: String, score: Double) {
            totalSeen++
            val capacity = scores.size
            if (capacity == 0) return
            if (size < capacity || score > scores[size - 1]) {
                var pos = if (size < capacity) size++ else size - 1
                while (pos > 0 && score > scores[pos - 1]) {
                    scores[pos] = scores[pos - 1]
                    tracks[pos] = tracks[pos - 1]
                    reasons[pos] = reasons[pos - 1]
                    pos--
                }
                scores[pos] = score
                tracks[pos] = track
                reasons[pos] = reason
            }
        }
    }

    private fun isKeyHearted(snapshot: LibrarySnapshot, profile: TasteProfileSnapshot, key: String): Boolean {
        if (profile.feedbackFor(key).hearted) return true
        val track = snapshot.byTrackKey[key] ?: return false
        return snapshot.behaviorOf(track)?.isFavorite == true
    }

    internal fun heartedBucketProbability(
        mode: FmMode,
        heartedCandidates: Int,
        nonHeartedCandidates: Int,
        recentHeartedInLast3: Int,
        lastWasHearted: Boolean
    ): Double {
        if (heartedCandidates <= 0) return 0.0
        if (nonHeartedCandidates <= 0) return 1.0
        val total = (heartedCandidates + nonHeartedCandidates).toDouble()
        val ratio = heartedCandidates / total
        val poolReadiness = 1.0 - exp(-heartedCandidates / 12.0)
        val baseProb = when (mode) {
            FmMode.DEFAULT -> {
                val target = (0.22 + ratio * 0.40).coerceIn(0.22, 0.36)
                maxOf(ratio.coerceAtMost(0.36), target * poolReadiness)
            }
            FmMode.FAMILIAR -> {
                val target = (0.68 + ratio * 0.35).coerceIn(0.68, 0.80)
                val familiarReadiness = 1.0 - exp(-heartedCandidates / 5.0)
                maxOf(ratio.coerceAtMost(0.80), target * familiarReadiness)
            }
            FmMode.EXPLORE -> {
                val target = (0.04 + ratio * 0.10).coerceIn(0.04, 0.08)
                target * poolReadiness
            }
        }
        val streakFactor = when (mode) {
            FmMode.DEFAULT -> when {
                recentHeartedInLast3 >= 2 -> 0.25
                lastWasHearted -> 0.55
                else -> 1.0
            }
            FmMode.FAMILIAR -> if (recentHeartedInLast3 >= 3) 0.55 else 1.0
            FmMode.EXPLORE -> if (lastWasHearted) 0.20 else 1.0
        }
        return (baseProb * streakFactor).coerceIn(0.0, 0.92)
    }

    private fun buildContext(
        snapshot: LibrarySnapshot,
        profile: TasteProfileSnapshot,
        recentTrackKeys: List<String>,
        acousticLookup: (String) -> AcousticVector?,
        useAcoustic: Boolean,
        nowMs: Long
    ): ContextProfile {
        val artistW = LinkedHashMap<String, Double>()
        val genreW = LinkedHashMap<String, Double>()
        val langW = LinkedHashMap<LanguageHint, Double>()
        val penArtist = LinkedHashMap<String, Double>()
        val penGenre = LinkedHashMap<String, Double>()
        val skipPenArtist = LinkedHashMap<String, Double>()
        val skipPenGenre = LinkedHashMap<String, Double>()
        var yearSum = 0.0
        var yearTotal = 0.0
        var bpmSum = 0.0; var energySum = 0.0; var brightSum = 0.0; var dynSum = 0.0
        var pulseSum = 0.0; var percSum = 0.0; var roughSum = 0.0
        var lowSum = 0.0; var highSum = 0.0
        var t1Sum = 0.0; var t2Sum = 0.0; var t3Sum = 0.0; var t4Sum = 0.0; var t5Sum = 0.0; var t6Sum = 0.0
        var acWeight = 0.0; var timbreWeight = 0.0

        fun addPositive(track: FmTrack, weight: Double) {
            if (weight <= 0.0) return
            val f = snapshot.featuresOf(track)
            for (idx in f.artists.indices) {
                val artist = f.artists[idx]
                if (artist.isNotEmpty()) {
                    val share = if (idx == 0) 1.0 else COLLAB_ARTIST_SHARE
                    artistW[artist] = (artistW[artist] ?: 0.0) + weight * share
                }
            }
            for (g in f.genres) {
                genreW[g] = (genreW[g] ?: 0.0) + weight
            }
            if (f.language != LanguageHint.OTHER) {
                langW[f.language] = (langW[f.language] ?: 0.0) + weight
            }
            if (f.year in 1900..2100) {
                yearSum += f.year * weight
                yearTotal += weight
            }
            if (useAcoustic) {
                acousticLookup(track.trackKey)?.let { ac ->
                    bpmSum += ac.bpm * weight
                    energySum += ac.energy * weight
                    brightSum += ac.brightness * weight
                    dynSum += ac.dynamicRange * weight
                    pulseSum += ac.pulseClarity * weight
                    percSum += ac.percussiveness * weight
                    roughSum += ac.roughness * weight
                    lowSum += ac.lowBandRatio * weight
                    highSum += ac.highBandRatio * weight
                    acWeight += weight
                    if (ac.hasTimbre()) {
                        t1Sum += ac.timbre1 * weight
                        t2Sum += ac.timbre2 * weight
                        t3Sum += ac.timbre3 * weight
                        t4Sum += ac.timbre4 * weight
                        t5Sum += ac.timbre5 * weight
                        t6Sum += ac.timbre6 * weight
                        timbreWeight += weight
                    }
                }
            }
        }

        // 1. 近期播放上下文（指数衰减；跳过已拉黑或刚被跳过的曲目，避免反向强化正向权重）
        recentTrackKeys.takeLast(8).asReversed().forEachIndexed { idx, key ->
            if (key in profile.blockedKeys) return@forEachIndexed
            val fb = profile.feedbackFor(key)
            if (fb.lastSkippedAtMs > 0L && fb.lastSkippedAtMs >= fb.lastPlayedAtMs) return@forEachIndexed
            val track = snapshot.byTrackKey[key] ?: return@forEachIndexed
            addPositive(track, 0.8 * exp(-0.30 * idx))
        }

        // 2. 插件本地反馈画像
        for ((key, fb) in profile.byTrackKey) {
            val track = snapshot.byTrackKey[key] ?: continue
            val pos = if (fb.blocked) 0.0 else (if (fb.hearted) HEART_WEIGHT else 0.0) + fb.completions.coerceAtMost(10) * 0.25
            if (pos > 0.0) addPositive(track, pos)
            val blockNeg = if (fb.blocked) BLOCK_PENALTY_WEIGHT else 0.0
            if (blockNeg > 0.0) {
                val f = snapshot.featuresOf(track)
                for (idx in f.artists.indices) {
                    val artist = f.artists[idx]
                    if (artist.isNotEmpty()) {
                        val share = if (idx == 0) 1.0 else COLLAB_ARTIST_SHARE
                        penArtist[artist] = (penArtist[artist] ?: 0.0) + blockNeg * share
                    }
                }
                for (g in f.genres) {
                    penGenre[g] = (penGenre[g] ?: 0.0) + blockNeg * 0.6
                }
            }
            val skipUnits = effectiveSkipUnits(fb, nowMs)
            if (skipUnits > 0.0) {
                val skipNeg = skipUnits * GROUP_SKIP_UNIT_WEIGHT
                val f = snapshot.featuresOf(track)
                for (idx in f.artists.indices) {
                    val artist = f.artists[idx]
                    if (artist.isNotEmpty()) {
                        val share = if (idx == 0) 1.0 else COLLAB_ARTIST_SHARE
                        skipPenArtist[artist] = (skipPenArtist[artist] ?: 0.0) + skipNeg * share
                    }
                }
                for (g in f.genres) {
                    skipPenGenre[g] = (skipPenGenre[g] ?: 0.0) + skipNeg * 0.6
                }
            }
        }

        // 3. 冷启动回退宿主只读听歌记录
        if (artistW.isEmpty() && snapshot.behavior != null) {
            for (track in snapshot.tracks) {
                val b = snapshot.behaviorOf(track) ?: continue
                val w = (if (b.isFavorite) 1.5 else 0.0) + b.playCount.coerceAtMost(10) * 0.12
                if (w > 0.0) addPositive(track, w)
            }
        }

        val acousticMean = if (acWeight > 0.0) {
            AcousticVector(
                bpm = (bpmSum / acWeight).toFloat(),
                energy = (energySum / acWeight).toFloat(),
                brightness = (brightSum / acWeight).toFloat(),
                dynamicRange = (dynSum / acWeight).toFloat(),
                pulseClarity = (pulseSum / acWeight).toFloat(),
                percussiveness = (percSum / acWeight).toFloat(),
                roughness = (roughSum / acWeight).toFloat(),
                lowBandRatio = (lowSum / acWeight).toFloat(),
                highBandRatio = (highSum / acWeight).toFloat(),
                timbre1 = if (timbreWeight > 0.0) (t1Sum / timbreWeight).toFloat() else 0f,
                timbre2 = if (timbreWeight > 0.0) (t2Sum / timbreWeight).toFloat() else 0f,
                timbre3 = if (timbreWeight > 0.0) (t3Sum / timbreWeight).toFloat() else 0f,
                timbre4 = if (timbreWeight > 0.0) (t4Sum / timbreWeight).toFloat() else 0f,
                timbre5 = if (timbreWeight > 0.0) (t5Sum / timbreWeight).toFloat() else 0f,
                timbre6 = if (timbreWeight > 0.0) (t6Sum / timbreWeight).toFloat() else 0f
            )
        } else null

        return ContextProfile(
            artistWeights = artistW,
            genreWeights = genreW,
            langWeights = langW,
            maxArtistWeight = artistW.values.maxOrNull() ?: 1.0,
            maxGenreWeight = genreW.values.maxOrNull() ?: 1.0,
            maxLangWeight = langW.values.maxOrNull() ?: 1.0,
            weightedYearSum = yearSum,
            yearWeightTotal = yearTotal,
            acousticMean = acousticMean,
            penaltyArtists = penArtist,
            penaltyGenres = penGenre,
            skipPenaltyArtists = skipPenArtist,
            skipPenaltyGenres = skipPenGenre
        )
    }

    private data class ScoredCandidate(val score: Double, val reason: String)

    private fun defaultChannelReason(channel: FmChannel, mode: FmMode): String = when (channel) {
        FmChannel.Heart -> "红心收藏"
        FmChannel.RecentAdded -> "最近入库"
        is FmChannel.Category -> channel.name
        FmChannel.Personal -> when (mode) {
            FmMode.FAMILIAR -> "熟悉旋律"
            FmMode.EXPLORE -> "曲库宝藏"
            FmMode.DEFAULT -> "私人推荐"
        }
    }

    internal fun timeSlotBias(
        slot: TimeSlot,
        features: TrackFeatures,
        acoustic: AcousticVector?,
        fb: TrackFeedback
    ): Double {
        var bias = 0.0
        if (acoustic != null) {
            val (targetEnergy, targetBright) = when (slot) {
                TimeSlot.MORNING -> 0.68f to 0.56f
                TimeSlot.AFTERNOON -> 0.74f to 0.54f
                TimeSlot.EVENING -> 0.62f to 0.48f
                TimeSlot.LATE_NIGHT -> 0.54f to 0.42f
            }
            val dist = abs(acoustic.energy - targetEnergy) * 0.65 + abs(acoustic.brightness - targetBright) * 0.35
            bias += ((0.42 - dist) * 0.38).coerceIn(-0.14, 0.16)
            bias += when (slot) {
                TimeSlot.LATE_NIGHT ->
                    ((0.40 - acoustic.percussiveness) * 0.14).coerceIn(-0.08, 0.06) +
                        ((0.35 - acoustic.roughness) * 0.10).coerceIn(-0.06, 0.05)
                TimeSlot.AFTERNOON -> ((acoustic.percussiveness - 0.35) * 0.08).coerceIn(-0.04, 0.05)
                else -> 0.0
            }
        } else {
            val calm = features.genres.any { it in CALM_GENRES } || features.language == LanguageHint.INSTRUMENTAL
            val lively = features.genres.any { it in LIVELY_GENRES }
            bias += when (slot) {
                TimeSlot.LATE_NIGHT -> if (calm) 0.10 else if (lively) -0.08 else 0.0
                TimeSlot.MORNING -> if (lively) 0.05 else 0.0
                TimeSlot.AFTERNOON -> if (lively) 0.06 else 0.0
                TimeSlot.EVENING -> if (calm) 0.04 else 0.0
            }
        }
        if ((fb.timeSlotMask and slot.bit) != 0) {
            bias += 0.14
        }
        return bias
    }

    private fun scoreTrackWithReason(
        features: TrackFeatures,
        fb: TrackFeedback,
        hostBehavior: HostTrackBehavior?,
        context: ContextProfile,
        totalArtistW: Double,
        totalGenreW: Double,
        totalLangW: Double,
        channel: FmChannel,
        mode: FmMode,
        nowMs: Long,
        timeSlot: TimeSlot,
        timeOfDayEnabled: Boolean,
        recent3Artists: Set<String>,
        recent5Albums: Set<String>,
        recent2Genres: Set<String>,
        acousticVector: AcousticVector?,
        currentAcoustic: AcousticVector?,
        acousticWeight: Double,
        moodCalibration: AcousticMoodCalibration = AcousticMoodCalibration.DEFAULT
    ): ScoredCandidate {
        var artistSim = 0.0
        for (idx in features.artists.indices) {
            val artist = features.artists[idx]
            val share = if (idx == 0) 1.0 else COLLAB_ARTIST_SHARE
            val sim = ((context.artistWeights[artist] ?: 0.0) * share) / totalArtistW
            if (sim > artistSim) artistSim = sim
        }
        var genreSim = 0.15
        if (features.genres.isNotEmpty()) {
            var maxG = 0.0
            for (g in features.genres) {
                val v = (context.genreWeights[g] ?: 0.0) / totalGenreW
                if (v > maxG) maxG = v
            }
            genreSim = maxG
        }
        val langSim = (context.langWeights[features.language] ?: 0.0) / totalLangW
        val yearSim = context.avgYear?.let { avg ->
            if (features.year !in 1900..2100) 0.35
            else exp(-abs(features.year - avg) / 14.0)
        } ?: 0.35

        var metaScore = artistSim * 0.35 + genreSim * 0.35 + langSim * 0.15 + yearSim * 0.15
        if (features.durationMs in 1L..59_999L || features.durationMs > 720_000L) {
            metaScore -= 0.25
        }

        var flowMatch = 0.0
        val combinedSim = if (acousticVector != null && acousticWeight > 0.0) {
            val tasteSim = context.acousticMean?.let { acousticSimilarity(acousticVector, it) }
            val flowSim = currentAcoustic?.let { acousticSimilarity(acousticVector, it) }
            if (flowSim != null) flowMatch = flowSim
            val acSim = when {
                tasteSim != null && flowSim != null -> {
                    val flowShare = if (channel == FmChannel.Personal && mode == FmMode.EXPLORE) 0.15 else 0.35
                    tasteSim * (1.0 - flowShare) + flowSim * flowShare
                }
                tasteSim != null -> tasteSim
                flowSim != null -> flowSim
                else -> null
            }
            if (acSim != null) {
                metaScore * (1.0 - acousticWeight) + acSim * acousticWeight
            } else {
                metaScore
            }
        } else {
            metaScore
        }

        val totalPlays = fb.completions + (hostBehavior?.playCount ?: 0)
        val isHearted = fb.hearted || (hostBehavior?.isFavorite == true)
        val lastPlayed = max(fb.lastPlayedAtMs, hostBehavior?.lastPlayedAtMs ?: 0L)
        val daysSincePlayed = if (lastPlayed > 0L && nowMs > lastPlayed) {
            ((nowMs - lastPlayed) / 86_400_000.0).coerceAtMost(365.0)
        } else {
            90.0
        }

        var modeBias = 0.0
        var slotBias = 0.0
        var freshBoost = 0.0
        val addedTimeMs = hostBehavior?.addedTimeMs ?: 0L
        if (channel == FmChannel.Personal) {
            modeBias = when (mode) {
                FmMode.DEFAULT -> {
                    val staleness = (daysSincePlayed / 60.0).coerceAtMost(1.0)
                    (if (fb.hearted) 0.12 else 0.0) +
                        (if (hostBehavior?.isFavorite == true) 0.05 else 0.0) +
                        staleness * 0.15
                }
                FmMode.FAMILIAR -> (if (isHearted) 0.70 else 0.0) + (totalPlays.coerceAtMost(15) * 0.08)
                FmMode.EXPLORE -> {
                    val rarity = 1.0 / (1.0 + totalPlays * 0.65)
                    val staleness = (daysSincePlayed / 60.0).coerceAtMost(1.0)
                    freshBoost = recentAddedBoost(addedTimeMs, nowMs, totalPlays)
                    rarity * 0.95 + staleness * 0.35 + freshBoost - (if (isHearted) 0.30 else 0.0)
                }
            }
            if (timeOfDayEnabled) {
                slotBias = timeSlotBias(timeSlot, features, acousticVector, fb)
            }
        } else if (channel == FmChannel.RecentAdded && addedTimeMs > 0L && nowMs >= addedTimeMs) {
            val daysSinceAdded = ((nowMs - addedTimeMs) / 86_400_000.0).coerceAtLeast(0.0)
            modeBias = exp(-daysSinceAdded / 30.0) * 0.45
        }

        var negArtistRaw = 0.0
        var skipArtistRaw = 0.0
        for (idx in features.artists.indices) {
            val artist = features.artists[idx]
            val share = if (idx == 0) 1.0 else COLLAB_ARTIST_SHARE
            val p = (context.penaltyArtists[artist] ?: 0.0) * share
            if (p > negArtistRaw) negArtistRaw = p
            val sp = (context.skipPenaltyArtists[artist] ?: 0.0) * share
            if (sp > skipArtistRaw) skipArtistRaw = sp
        }
        val negArtist = negArtistRaw.coerceAtMost(MAX_PENALTY_RAW) * ARTIST_PENALTY_SCALE +
            softRepeatedSkipPenalty(skipArtistRaw) * ARTIST_SKIP_SCALE
        var negGenreRaw = 0.0
        var skipGenreRaw = 0.0
        if (features.genres.isNotEmpty()) {
            for (g in features.genres) {
                val p = context.penaltyGenres[g] ?: 0.0
                if (p > negGenreRaw) negGenreRaw = p
                val sp = context.skipPenaltyGenres[g] ?: 0.0
                if (sp > skipGenreRaw) skipGenreRaw = sp
            }
        }
        val negGenre = negGenreRaw.coerceAtMost(MAX_PENALTY_RAW) * GENRE_PENALTY_SCALE +
            softRepeatedSkipPenalty(skipGenreRaw) * GENRE_SKIP_SCALE
        val selfSkipPenalty = (effectiveSkipUnits(fb, nowMs) * SELF_SKIP_WEIGHT).coerceAtMost(MAX_SELF_SKIP_PENALTY)

        var diversityPenalty = 0.0
        for (a in features.artists) {
            if (a in recent3Artists) {
                diversityPenalty += 0.95
                break
            }
        }
        if (features.albumKey.isNotEmpty() && features.albumKey in recent5Albums) diversityPenalty += 0.65
        for (g in features.genres) {
            if (g in recent2Genres) {
                diversityPenalty += 0.20
                break
            }
        }

        val reason = when {
            channel == FmChannel.Heart -> "红心收藏"
            channel == FmChannel.RecentAdded -> "最近入库"
            channel is FmChannel.Category -> channel.name
            isHearted && mode != FmMode.EXPLORE -> "红心收藏"
            mode == FmMode.EXPLORE && freshBoost >= 0.15 -> "近期新歌"
            mode == FmMode.EXPLORE && totalPlays <= 1 -> "曲库宝藏"
            mode == FmMode.EXPLORE && daysSincePlayed >= 45.0 -> "久未重温"
            artistSim >= 0.55 -> "常听歌手"
            flowMatch >= 0.80 && acousticWeight > 0.0 -> "节奏衔接"
            slotBias >= 0.12 && timeOfDayEnabled -> timeSlot.shortReason
            genreSim >= 0.60 -> "同好曲风"
            mode == FmMode.FAMILIAR -> "熟悉旋律"
            else -> "随心推荐"
        }

        val moodCentrality = if (
            channel is FmChannel.Category &&
            channel.dimension == ChannelDimension.MOOD &&
            acousticVector != null
        ) {
            val mood = AcousticMood.fromKey(channel.id.removePrefix("mood:"))
            if (mood != null) mood.score(acousticVector, moodCalibration, features) * 0.45 else 0.0
        } else 0.0

        val totalScore = combinedSim + modeBias + slotBias + moodCentrality - negArtist - negGenre - selfSkipPenalty - diversityPenalty
        return ScoredCandidate(totalScore, reason)
    }

    internal fun effectiveSkipUnits(fb: TrackFeedback, nowMs: Long): Double {
        if (fb.shortSkips <= 0 && fb.midSkips <= 0) return 0.0
        val skipTime = if (fb.lastSkippedAtMs > 0L) fb.lastSkippedAtMs else fb.lastPlayedAtMs
        val daysSinceSkip = if (skipTime > 0L && nowMs > skipTime) {
            ((nowMs - skipTime) / 86_400_000.0).coerceAtLeast(0.0)
        } else {
            0.0
        }
        val skipDecay = exp(-daysSinceSkip / SKIP_DECAY_DAYS)
        val heartFactor = if (fb.hearted) 0.25 else 1.0
        val completionRelief = 1.0 / (1.0 + fb.completions * 0.45)
        val rawUnits = fb.shortSkips.coerceAtMost(6) * 1.0 + fb.midSkips.coerceAtMost(6) * 0.5
        return rawUnits * skipDecay * heartFactor * completionRelief
    }

    /** 孤立的单次跳过仅轻扣，同一歌手/曲风反复被跳过超过阈值后才明显压低。 */
    private fun softRepeatedSkipPenalty(raw: Double): Double {
        if (raw <= 0.0) return 0.0
        val shaped = if (raw <= REPEATED_SKIP_SOFT_THRESHOLD) {
            raw * 0.45
        } else {
            REPEATED_SKIP_SOFT_THRESHOLD * 0.45 + (raw - REPEATED_SKIP_SOFT_THRESHOLD) * 1.15
        }
        return shaped.coerceAtMost(MAX_SKIP_GROUP_PENALTY)
    }

    internal fun recentAddedBoost(addedTimeMs: Long, nowMs: Long, totalPlays: Int): Double {
        if (addedTimeMs <= 0L || nowMs < addedTimeMs || totalPlays > 2) return 0.0
        val daysSinceAdded = (nowMs - addedTimeMs) / 86_400_000.0
        if (daysSinceAdded > 30.0) return 0.0
        val recency = (1.0 - daysSinceAdded / 30.0).coerceIn(0.0, 1.0)
        val playFactor = when (totalPlays) {
            0 -> 1.0
            1 -> 0.75
            else -> 0.45
        }
        return 0.30 * recency * playFactor
    }

    internal fun acousticSimilarity(a: AcousticVector, b: AcousticVector): Double {
        val ratio = (a.bpm.coerceAtLeast(1f) / b.bpm.coerceAtLeast(1f)).toDouble()
        val rawLog = abs(ln(ratio))
        val halfLog = abs(ln(ratio * 2.0)) + 0.14
        val doubleLog = abs(ln(ratio * 0.5)) + 0.14
        val bpmDist = (minOf(rawLog, halfLog, doubleLog) / 0.55).coerceIn(0.0, 1.0)
        val energyDiff = abs(a.energy - b.energy).toDouble()
        val brightDiff = abs(a.brightness - b.brightness).toDouble()
        val dynDiff = abs(a.dynamicRange - b.dynamicRange).toDouble()
        val percDiff = abs(a.percussiveness - b.percussiveness).toDouble()
        val pulseDiff = abs(a.pulseClarity - b.pulseClarity).toDouble()
        val roughDiff = abs(a.roughness - b.roughness).toDouble()
        val dist = if (a.hasTimbre() || b.hasTimbre()) {
            val lowDiff = abs(a.lowBandRatio - b.lowBandRatio).toDouble()
            val highDiff = abs(a.highBandRatio - b.highBandRatio).toDouble()
            val d1 = (a.timbre1 - b.timbre1).toDouble()
            val d2 = (a.timbre2 - b.timbre2).toDouble()
            val d3 = (a.timbre3 - b.timbre3).toDouble()
            val d4 = (a.timbre4 - b.timbre4).toDouble()
            val d5 = (a.timbre5 - b.timbre5).toDouble()
            val d6 = (a.timbre6 - b.timbre6).toDouble()
            val timbreDist = (sqrt((d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4 + d5 * d5 + d6 * d6) / 6.0) / 0.85)
                .coerceIn(0.0, 1.0)
            bpmDist * 0.18 + energyDiff * 0.14 + brightDiff * 0.11 + dynDiff * 0.08 +
                percDiff * 0.12 + pulseDiff * 0.08 + roughDiff * 0.07 +
                lowDiff * 0.06 + highDiff * 0.06 + timbreDist * 0.10
        } else {
            bpmDist * 0.22 + energyDiff * 0.18 + brightDiff * 0.15 + dynDiff * 0.10 +
                percDiff * 0.15 + pulseDiff * 0.10 + roughDiff * 0.10
        }
        return (1.0 - dist).coerceIn(0.0, 1.0)
    }

    private fun sampleSoftmaxIndex(
        scores: DoubleArray,
        size: Int,
        temperature: Double
    ): Int {
        if (size <= 1) return 0
        val safeTemp = temperature.coerceAtLeast(0.05)
        val maxScore = scores[0]
        var total = 0.0
        val weights = DoubleArray(size)
        for (i in 0 until size) {
            val w = exp((scores[i] - maxScore) / safeTemp)
            weights[i] = w
            total += w
        }
        if (total <= 0.0 || !total.isFinite()) return 0
        var r = random.nextDouble() * total
        for (i in 0 until size) {
            r -= weights[i]
            if (r <= 0.0) return i
        }
        return size - 1
    }

    companion object {
        const val TOP_K = 24
        private val CALM_GENRES = setOf("民谣", "爵士", "古典", "纯音乐", "原声音乐")
        private val LIVELY_GENRES = setOf("摇滚", "电子", "说唱", "舞曲")
        private const val COLLAB_ARTIST_SHARE = 0.60
        private const val HEART_WEIGHT = 2.40
        private const val BLOCK_PENALTY_WEIGHT = 1.10
        private const val MAX_PENALTY_RAW = 2.50
        private const val ARTIST_PENALTY_SCALE = 0.45
        private const val GENRE_PENALTY_SCALE = 0.30
        private const val SKIP_DECAY_DAYS = 21.0
        private const val SELF_SKIP_WEIGHT = 0.26
        private const val MAX_SELF_SKIP_PENALTY = 1.30
        private const val GROUP_SKIP_UNIT_WEIGHT = 0.22
        private const val REPEATED_SKIP_SOFT_THRESHOLD = 0.30
        private const val MAX_SKIP_GROUP_PENALTY = 1.40
        private const val ARTIST_SKIP_SCALE = 0.90
        private const val GENRE_SKIP_SCALE = 0.55
    }
}
