package com.spw.fm.engine

import com.spw.fm.store.*

/** 根据曲库快照与本地反馈生成常用频道（私人电台 / 红心电台 / 最近入库）及分类频道。 */
internal object ChannelCatalog {
    const val DEFAULT_MIN_CATEGORY_TRACKS = 10
    const val DEFAULT_MIN_MOOD_TRACKS = 5
    const val RECENT_ADDED_WINDOW_MS = 30L * 86_400_000L
    const val MIN_RECENT_ADDED_TRACKS = 5
    const val FALLBACK_RECENT_ADDED_LIMIT = 30

    fun buildCatalog(
        snapshot: LibrarySnapshot,
        profile: TasteProfileSnapshot,
        minCategoryTracks: Int = DEFAULT_MIN_CATEGORY_TRACKS,
        acousticLookup: (String) -> AcousticVector? = { null },
        minMoodTracks: Int = DEFAULT_MIN_MOOD_TRACKS,
        nowMs: Long = snapshot.createdAtMs
    ): List<ChannelEntry> {
        val blocked = profile.blockedKeys
        val playable = snapshot.tracks.filter { it.trackKey !in blocked }
        val heartCount = playable.count { it.trackKey in profile.heartedKeys }
        val recentAddedCount = recentAddedTrackKeys(snapshot, profile, nowMs).size

        val moodCounts = LinkedHashMap<AcousticMood, Int>()
        val langCounts = LinkedHashMap<String, Int>()
        val genreCounts = LinkedHashMap<String, Int>()
        val decadeCounts = LinkedHashMap<String, Int>()

        val calibration = computeMoodCalibration(snapshot, profile, acousticLookup)
        for (track in playable) {
            val f = snapshot.featuresOf(track)
            val ac = acousticLookup(track.trackKey)
            if (ac != null) {
                for (mood in AcousticMood.entries) {
                    if (mood.matches(ac, calibration, f)) {
                        moodCounts[mood] = (moodCounts[mood] ?: 0) + 1
                    }
                }
            }
            if (f.language != LanguageHint.OTHER && f.language != LanguageHint.INSTRUMENTAL) {
                langCounts[f.language.displayName] = (langCounts[f.language.displayName] ?: 0) + 1
            }
            for (g in f.genres) {
                genreCounts[g] = (genreCounts[g] ?: 0) + 1
            }
            f.decade?.let { d ->
                decadeCounts[d] = (decadeCounts[d] ?: 0) + 1
            }
        }

        val entries = mutableListOf(
            ChannelEntry(FmChannel.Personal, playable.size),
            ChannelEntry(FmChannel.Heart, heartCount)
        )
        if (recentAddedCount >= MIN_RECENT_ADDED_TRACKS) {
            entries += ChannelEntry(FmChannel.RecentAdded, recentAddedCount)
        }

        for (mood in AcousticMood.entries) {
            val count = moodCounts[mood] ?: 0
            if (count >= minMoodTracks) {
                entries += ChannelEntry(FmChannel.Category("mood:${mood.key}", mood.label, ChannelDimension.MOOD), count)
            }
        }

        fun appendGroup(counts: Map<String, Int>, dim: ChannelDimension, prefix: String) {
            counts.entries
                .filter { it.value >= minCategoryTracks }
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .forEach { (name, count) ->
                    entries += ChannelEntry(FmChannel.Category("$prefix:$name", name, dim), count)
                }
        }

        appendGroup(langCounts, ChannelDimension.LANGUAGE, "lang")
        appendGroup(genreCounts, ChannelDimension.GENRE, "genre")
        decadeCounts.entries
            .filter { it.value >= minCategoryTracks }
            .sortedBy { DECADE_ORDER.indexOf(it.key).let { idx -> if (idx >= 0) idx else Int.MAX_VALUE } }
            .forEach { (name, count) ->
                entries += ChannelEntry(FmChannel.Category("decade:$name", name, ChannelDimension.DECADE), count)
            }
        return entries
    }

    fun analyzeTagCoverage(
        snapshot: LibrarySnapshot,
        profile: TasteProfileSnapshot
    ): TagCoverageReport {
        val blocked = profile.blockedKeys
        var total = 0
        var genreTagged = 0
        var decadeTagged = 0
        var languageTagged = 0
        for (track in snapshot.tracks) {
            if (track.trackKey in blocked) continue
            total++
            val f = snapshot.featuresOf(track)
            if (f.genres.isNotEmpty()) genreTagged++
            if (f.decade != null) decadeTagged++
            if (f.language != LanguageHint.OTHER && f.language != LanguageHint.INSTRUMENTAL) languageTagged++
        }
        return TagCoverageReport(
            totalPlayable = total,
            genreTagged = genreTagged,
            decadeTagged = decadeTagged,
            languageTagged = languageTagged
        )
    }

    private val DECADE_ORDER = listOf(
        "2020 年代",
        "2010 年代",
        "2000 年代",
        "1990 年代",
        "1980 年代",
        "1980 年前"
    )

    internal fun computeMoodCalibration(
        snapshot: LibrarySnapshot,
        profile: TasteProfileSnapshot,
        acousticLookup: (String) -> AcousticVector?
    ): AcousticMoodCalibration {
        val blocked = profile.blockedKeys
        val vectors = ArrayList<AcousticVector>()
        for (track in snapshot.tracks) {
            if (track.trackKey in blocked) continue
            acousticLookup(track.trackKey)?.let(vectors::add)
        }
        return AcousticMoodCalibration.fromVectors(vectors)
    }

    internal fun recentAddedTrackKeys(
        snapshot: LibrarySnapshot,
        profile: TasteProfileSnapshot,
        nowMs: Long = snapshot.createdAtMs
    ): Set<String> {
        val blocked = profile.blockedKeys
        val withAdded = ArrayList<Pair<String, Long>>()
        val inWindow = LinkedHashSet<String>()
        val cutoff = nowMs - RECENT_ADDED_WINDOW_MS
        for (track in snapshot.tracks) {
            if (track.trackKey in blocked) continue
            val addedMs = snapshot.behaviorOf(track)?.addedTimeMs ?: 0L
            if (addedMs <= 0L) continue
            withAdded.add(track.trackKey to addedMs)
            if (addedMs >= cutoff) {
                inWindow.add(track.trackKey)
            }
        }
        if (withAdded.size < MIN_RECENT_ADDED_TRACKS) return emptySet()
        if (inWindow.size >= MIN_RECENT_ADDED_TRACKS) return inWindow
        return withAdded
            .sortedByDescending { it.second }
            .take(FALLBACK_RECENT_ADDED_LIMIT)
            .mapTo(LinkedHashSet()) { it.first }
    }

    fun filterPool(
        snapshot: LibrarySnapshot,
        channel: FmChannel,
        profile: TasteProfileSnapshot,
        acousticLookup: (String) -> AcousticVector? = { null },
        nowMs: Long = snapshot.createdAtMs
    ): List<FmTrack> {
        val calibration = if (channel is FmChannel.Category && channel.dimension == ChannelDimension.MOOD) {
            computeMoodCalibration(snapshot, profile, acousticLookup)
        } else {
            AcousticMoodCalibration.DEFAULT
        }
        val recentAddedKeys = if (channel == FmChannel.RecentAdded) {
            recentAddedTrackKeys(snapshot, profile, nowMs)
        } else null
        return snapshot.tracks.filter { track ->
            matchesChannel(snapshot, track, channel, profile, acousticLookup, calibration, nowMs, recentAddedKeys)
        }
    }

    internal fun matchesChannel(
        snapshot: LibrarySnapshot,
        track: FmTrack,
        channel: FmChannel,
        profile: TasteProfileSnapshot,
        acousticLookup: (String) -> AcousticVector? = { null },
        moodCalibration: AcousticMoodCalibration = AcousticMoodCalibration.DEFAULT,
        nowMs: Long = snapshot.createdAtMs,
        recentAddedKeys: Set<String>? = null
    ): Boolean {
        if (track.trackKey in profile.blockedKeys) return false
        return when (channel) {
            FmChannel.Personal -> true
            FmChannel.Heart -> track.trackKey in profile.heartedKeys
            FmChannel.RecentAdded -> {
                val keys = recentAddedKeys ?: recentAddedTrackKeys(snapshot, profile, nowMs)
                track.trackKey in keys
            }
            is FmChannel.Category -> {
                val f = snapshot.featuresOf(track)
                when (channel.dimension) {
                    ChannelDimension.MOOD -> {
                        val moodKey = channel.id.removePrefix("mood:")
                        val mood = AcousticMood.fromKey(moodKey) ?: return false
                        val ac = acousticLookup(track.trackKey) ?: return false
                        mood.matches(ac, moodCalibration, f)
                    }
                    ChannelDimension.LANGUAGE -> f.language.displayName == channel.name
                    ChannelDimension.GENRE -> channel.name in f.genres
                    ChannelDimension.DECADE -> f.decade == channel.name
                    ChannelDimension.ALL -> true
                }
            }
        }
    }
}
