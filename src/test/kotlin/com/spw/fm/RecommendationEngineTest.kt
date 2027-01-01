package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecommendationEngineTest {
    private fun library(): LibrarySnapshot {
        val tracks = (1..25).map { i ->
            FmTrack(
                id = "t$i",
                title = "歌曲 $i",
                artist = "歌手 ${(i % 8) + 1}",
                album = "专辑 ${(i % 10) + 1}",
                albumArtist = "歌手 ${(i % 8) + 1}",
                path = "D:/Music/t$i.flac",
                year = 2000 + (i % 20),
                genre = if (i % 2 == 0) "摇滚" else "民谣",
                durationMs = 210_000L
            )
        }
        val behavior = tracks.associate { t ->
            val idx = t.id.removePrefix("t").toInt()
            t.id to HostTrackBehavior(
                trackId = t.id,
                path = t.path,
                playCount = if (idx <= 5) 20 else 0,
                addedTimeMs = 1_000L,
                lastPlayedAtMs = if (idx <= 5) 999_000_000L else 100_000L,
                totalListenDurationMs = if (idx <= 5) 200_000L else 0L,
                isFavorite = idx <= 3
            )
        }
        return LibrarySnapshot(
            tracks = tracks,
            behavior = HostBehaviorSnapshot(behavior, emptyMap(), true),
            createdAtMs = 1_000_000_000L
        )
    }

    @Test
    fun `engine is strictly deterministic with fixed clock and random seed`() {
        val snap = library()
        val profile = TasteProfileSnapshot()
        val e1 = RecommendationEngine(clock = { 1_000_000_000L }, random = Random(42))
        val e2 = RecommendationEngine(clock = { 1_000_000_000L }, random = Random(42))
        val seq1 = (1..10).map { e1.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, profile, emptyList(), null)?.id }
        val seq2 = (1..10).map { e2.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, profile, emptyList(), null)?.id }
        assertEquals(seq1, seq2)
    }

    @Test
    fun `handles empty and single-track pools gracefully`() {
        val engine = RecommendationEngine(clock = { 1_000L }, random = Random(1))
        assertNull(engine.pickNext(LibrarySnapshot(emptyList()), FmChannel.Personal, FmMode.DEFAULT, TasteProfileSnapshot(), emptyList(), null))

        val single = FmTrack("only", "独苗", "歌手", "专辑", "歌手", "D:/only.flac", 2020, "流行", 200_000L)
        val picked = engine.pickNext(LibrarySnapshot(listOf(single)), FmChannel.Personal, FmMode.DEFAULT, TasteProfileSnapshot(), listOf(single.trackKey), single.trackKey)
        assertEquals(single, picked)
    }

    @Test
    fun `never selects blocked or currently playing tracks when alternatives exist`() {
        val snap = library()
        val blockedKey = snap.tracks[0].trackKey
        val currentKey = snap.tracks[1].trackKey
        val profile = TasteProfileSnapshot().withUpdated(blockedKey) { it.copy(blocked = true) }
        val engine = RecommendationEngine(clock = { 1_000_000_000L }, random = Random(7))
        repeat(30) {
            val picked = assertNotNull(engine.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, profile, listOf(currentKey), currentKey))
            assertNotEquals(blockedKey, picked.trackKey)
            assertNotEquals(currentKey, picked.trackKey)
        }
    }

    @Test
    fun `familiar mode favors hearted and heavily played tracks over explore mode`() {
        val snap = library()
        val profile = TasteProfileSnapshot()
            .withUpdated(snap.tracks[0].trackKey) { it.copy(hearted = true, completions = 8) }
            .withUpdated(snap.tracks[1].trackKey) { it.copy(hearted = true, completions = 8) }
        val familiarEngine = RecommendationEngine(clock = { 1_000_000_000L }, random = Random(123))
        val exploreEngine = RecommendationEngine(clock = { 1_000_000_000L }, random = Random(123))

        val familiarFavHits = (1..40).count {
            val p = familiarEngine.pickNext(snap, FmChannel.Personal, FmMode.FAMILIAR, profile, emptyList(), null)!!
            p.id.removePrefix("t").toInt() <= 5
        }
        val exploreFavHits = (1..40).count {
            val p = exploreEngine.pickNext(snap, FmChannel.Personal, FmMode.EXPLORE, profile, emptyList(), null)!!
            p.id.removePrefix("t").toInt() <= 5
        }
        assertTrue(familiarFavHits > exploreFavHits, "familiar=$familiarFavHits should exceed explore=$exploreFavHits")
    }

    @Test
    fun `acoustic similarity handles octave tempo and cold-start continuity`() {
        val engine = RecommendationEngine(clock = { 1_000L }, random = Random(99))
        val base = AcousticVector(120f, 0.6f, 0.5f, 0.4f)
        val halfTempo = AcousticVector(60f, 0.6f, 0.5f, 0.4f)
        val unrelated = AcousticVector(95f, 0.6f, 0.5f, 0.4f)
        assertTrue(engine.acousticSimilarity(base, halfTempo) > engine.acousticSimilarity(base, unrelated))

        val curr = FmTrack("c", "Curr", "A", "Alb1", "A", "D:/c.flac", 2020, "Pop", 200_000L)
        val near = FmTrack("n", "Near", "B", "Alb2", "B", "D:/n.flac", 2020, "Pop", 200_000L)
        val far = FmTrack("f", "Far", "C", "Alb3", "C", "D:/f.flac", 2020, "Pop", 200_000L)
        val snap = LibrarySnapshot(listOf(curr, near, far))
        val vectors = mapOf(
            curr.trackKey to AcousticVector(120f, 0.8f, 0.7f, 0.5f),
            near.trackKey to AcousticVector(122f, 0.78f, 0.68f, 0.48f),
            far.trackKey to AcousticVector(78f, 0.15f, 0.12f, 0.10f)
        )
        val nearHits = (1..100).count {
            val p = engine.pickNext(
                snapshot = snap,
                channel = FmChannel.Personal,
                mode = FmMode.DEFAULT,
                profile = TasteProfileSnapshot(),
                recentTrackKeys = emptyList(),
                currentTrackKey = curr.trackKey,
                acousticLookup = { vectors[it] },
                acousticWeight = 0.6
            )
            p?.id == "n"
        }
        assertTrue(nearHits >= 58, "Expected cold-start acoustic continuity to favor 'near', got $nearHits/100")
    }

    @Test
    fun `heart boosts similar artist and genre while trash suppresses them even when recent`() {
        val targetArtist = "目标歌手"
        val otherArtist = "对照歌手"
        val tracks = (1..4).map { i ->
            FmTrack("fav$i", "曲目A$i", targetArtist, "AlbA$i", targetArtist, "D:/a$i.flac", 2020, "摇滚", 200_000L)
        } + (1..4).map { i ->
            FmTrack("oth$i", "曲目B$i", otherArtist, "AlbB$i", otherArtist, "D:/b$i.flac", 2020, "民谣", 200_000L)
        }
        val snap = LibrarySnapshot(tracks)
        val engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(55))

        val heartedProfile = TasteProfileSnapshot()
            .withUpdated(tracks[0].trackKey) { it.copy(hearted = true) }
        val heartHits = (1..100).count {
            engine.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, heartedProfile, emptyList(), null)?.artist == targetArtist
        }
        assertTrue(heartHits >= 65, "Expected hearted artist/genre boost >= 65/100, got $heartHits")

        // Trash 2 tracks from targetArtist and put them inside recentTrackKeys to ensure blocked never boosts positives
        val trashedProfile = TasteProfileSnapshot()
            .withUpdated(tracks[0].trackKey) { it.copy(blocked = true) }
            .withUpdated(tracks[1].trackKey) { it.copy(blocked = true) }
        val recentWithBlocked = listOf(tracks[0].trackKey, tracks[1].trackKey)
        val trashedArtistHits = (1..100).count {
            val picked = assertNotNull(engine.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, trashedProfile, recentWithBlocked, null))
            assertNotEquals(tracks[0].trackKey, picked.trackKey)
            assertNotEquals(tracks[1].trackKey, picked.trackKey)
            picked.artist == targetArtist
        }
        assertTrue(trashedArtistHits <= 25, "Expected trashed artist suppression <= 25/100, got $trashedArtistHits")
    }

    @Test
    fun `skip weighting enforces tiers time decay heart relief and repeated artist suppression`() {
        val nowMs = 100L * 86_400_000L
        val engine = RecommendationEngine(clock = { nowMs }, random = Random(17))

        val strong = engine.effectiveSkipUnits(TrackFeedback(shortSkips = 1, lastSkippedAtMs = nowMs), nowMs)
        val mild = engine.effectiveSkipUnits(TrackFeedback(midSkips = 1, lastSkippedAtMs = nowMs), nowMs)
        val neutral = engine.effectiveSkipUnits(TrackFeedback(completions = 1, lastPlayedAtMs = nowMs), nowMs)
        assertTrue(strong > mild && mild > neutral && neutral == 0.0)
        assertEquals(strong / 2.0, mild, 1e-6)

        val decayed = engine.effectiveSkipUnits(
            TrackFeedback(shortSkips = 1, lastSkippedAtMs = nowMs - 21L * 86_400_000L),
            nowMs
        )
        assertTrue(decayed < strong * 0.45, "Expected 21-day decay to reduce penalty strongly: $decayed vs $strong")

        val heartedRelief = engine.effectiveSkipUnits(
            TrackFeedback(hearted = true, shortSkips = 1, lastSkippedAtMs = nowMs),
            nowMs
        )
        assertEquals(strong * 0.25, heartedRelief, 1e-6)

        val completionRelief = engine.effectiveSkipUnits(
            TrackFeedback(completions = 3, shortSkips = 1, lastSkippedAtMs = nowMs),
            nowMs
        )
        assertTrue(completionRelief < strong * 0.5)

        // Repeated skips on targetArtist suppress its other unskipped tracks cleanly
        val targetArtist = "常跳歌手"
        val otherArtist = "正常歌手"
        val tracks = (1..4).map { i ->
            FmTrack("s$i", "曲A$i", targetArtist, "AlbA$i", targetArtist, "D:/s$i.flac", 2020, "流行", 200_000L)
        } + (1..4).map { i ->
            FmTrack("o$i", "曲B$i", otherArtist, "AlbB$i", otherArtist, "D:/o$i.flac", 2020, "流行", 200_000L)
        }
        val snap = LibrarySnapshot(tracks)
        val repeatedSkipProfile = TasteProfileSnapshot()
            .withUpdated(tracks[0].trackKey) { it.copy(shortSkips = 2, lastSkippedAtMs = nowMs) }
            .withUpdated(tracks[1].trackKey) { it.copy(shortSkips = 2, lastSkippedAtMs = nowMs) }
        val targetHits = (1..120).count {
            engine.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, repeatedSkipProfile, listOf(tracks[0].trackKey), null)?.artist == targetArtist
        }
        assertTrue(targetHits <= 36, "Expected repeated skips to suppress artist <= 36/120, got $targetHits")
    }

    @Test
    fun `snoozed artist and album are excluded with safe fallback and reasons are populated`() {
        val a = FmTrack("a1", "歌A", "歌手甲", "专辑X", "歌手甲", "D:/a1.flac", 2020, "流行", 200_000L)
        val b = FmTrack("b1", "歌B", "歌手乙", "专辑Y", "歌手乙", "D:/b1.flac", 2021, "民谣", 200_000L)
        val snap = LibrarySnapshot(listOf(a, b))
        val engine = RecommendationEngine(
            clock = { java.time.ZonedDateTime.of(2026, 12, 27, 23, 30, 0, 0, java.time.ZoneId.of("UTC")).toInstant().toEpochMilli() },
            random = Random(3),
            zoneId = java.time.ZoneId.of("UTC")
        )
        val onlyB = engine.pickNextWithReason(
            snapshot = snap,
            channel = FmChannel.Personal,
            mode = FmMode.DEFAULT,
            profile = TasteProfileSnapshot(),
            recentTrackKeys = emptyList(),
            currentTrackKey = null,
            snoozedArtists = setOf("歌手甲")
        )
        assertNotNull(onlyB)
        assertEquals("b1", onlyB.track.id)
        assertTrue(onlyB.reason.isNotBlank())

        // Snoozing all candidates falls back instead of returning null
        val fallback = engine.pickNextWithReason(
            snapshot = snap,
            channel = FmChannel.Personal,
            mode = FmMode.DEFAULT,
            profile = TasteProfileSnapshot(),
            recentTrackKeys = emptyList(),
            currentTrackKey = null,
            snoozedArtists = setOf("歌手甲", "歌手乙")
        )
        assertNotNull(fallback)

        val nightCalm = engine.timeSlotBias(
            TimeSlot.LATE_NIGHT,
            snap.featuresOf(b),
            AcousticVector(75f, 0.28f, 0.32f, 0.4f),
            TrackFeedback(timeSlotMask = TimeSlot.LATE_NIGHT.bit)
        )
        val nightLoud = engine.timeSlotBias(
            TimeSlot.LATE_NIGHT,
            snap.featuresOf(a),
            AcousticVector(145f, 0.90f, 0.85f, 0.3f),
            TrackFeedback()
        )
        assertTrue(nightCalm > nightLoud)
    }

    @Test
    fun `mood channel prioritizes quintessential tracks over borderline ones`() {
        val core = FmTrack("core", "夜曲", "歌手甲", "专辑A", "歌手甲", "D:/core.flac", 2019, "纯音乐", 210_000L)
        val edge = FmTrack("edge", "边缘曲", "歌手乙", "专辑B", "歌手乙", "D:/edge.flac", 2019, "流行", 210_000L)
        val snap = LibrarySnapshot(listOf(core, edge))
        val vectors = mapOf(
            core.trackKey to AcousticVector(bpm = 70f, energy = 0.25f, brightness = 0.28f, dynamicRange = 0.65f, pulseClarity = 0.14f, percussiveness = 0.10f, roughness = 0.08f),
            edge.trackKey to AcousticVector(bpm = 108f, energy = 0.64f, brightness = 0.49f, dynamicRange = 0.45f, pulseClarity = 0.40f, percussiveness = 0.40f, roughness = 0.20f)
        )
        val engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(21))
        val lateNight = FmChannel.Category("mood:late_night", "深夜静谧", ChannelDimension.MOOD)
        val coreHits = (1..100).count {
            engine.pickNext(
                snapshot = snap,
                channel = lateNight,
                mode = FmMode.DEFAULT,
                profile = TasteProfileSnapshot(),
                recentTrackKeys = emptyList(),
                currentTrackKey = null,
                acousticLookup = { vectors[it] }
            )?.id == "core"
        }
        assertTrue(coreHits >= 60, "Expected quintessential late-night track to dominate, got $coreHits/100")
    }

    @Test
    fun `explore mode boosts recently added unplayed tracks and reports reason`() {
        val nowMs = 100L * 86_400_000L
        val fresh = FmTrack("fresh", "刚入库", "歌手A", "专辑A", "歌手A", "D:/fresh.flac", 2025, "流行", 210_000L)
        val old = FmTrack("old", "老歌", "歌手B", "专辑B", "歌手B", "D:/old.flac", 2015, "流行", 210_000L)
        val behaviors = mapOf(
            fresh.id to HostTrackBehavior(fresh.id, fresh.path, playCount = 0, addedTimeMs = nowMs - 2L * 86_400_000L, lastPlayedAtMs = 0L, totalListenDurationMs = 0L, isFavorite = false),
            old.id to HostTrackBehavior(old.id, old.path, playCount = 0, addedTimeMs = nowMs - 200L * 86_400_000L, lastPlayedAtMs = 0L, totalListenDurationMs = 0L, isFavorite = false)
        )
        val snap = LibrarySnapshot(listOf(fresh, old), HostBehaviorSnapshot(behaviors, emptyMap(), true))
        val engine = RecommendationEngine(clock = { nowMs }, random = Random(99))
        assertTrue(engine.recentAddedBoost(nowMs - 2L * 86_400_000L, nowMs, 0) > 0.25)
        assertEquals(0.0, engine.recentAddedBoost(nowMs - 2L * 86_400_000L, nowMs, 3))
        val picks = (1..100).mapNotNull {
            engine.pickNextWithReason(snap, FmChannel.Personal, FmMode.EXPLORE, TasteProfileSnapshot(), emptyList(), null)
        }
        val freshHits = picks.count { it.track.id == "fresh" }
        assertTrue(freshHits >= 55, "Expected fresh track boost in Explore mode, got $freshHits/100")
        assertTrue(picks.any { it.track.id == "fresh" && it.reason == "近期新歌" })
    }

    @Test
    fun `acousticSimilarity incorporates 15-dim timbre when present`() {
        val engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(1))
        val base = AcousticVector(110f, 0.65f, 0.50f, 0.45f, 0.5f, 0.4f, 0.2f, 0.30f, 0.20f, 0.4f, -0.3f, 0.2f, -0.1f, 0.1f, -0.2f)
        val similar = AcousticVector(110f, 0.65f, 0.50f, 0.45f, 0.5f, 0.4f, 0.2f, 0.30f, 0.20f, 0.42f, -0.28f, 0.18f, -0.09f, 0.11f, -0.19f)
        val diffTimbre = AcousticVector(110f, 0.65f, 0.50f, 0.45f, 0.5f, 0.4f, 0.2f, 0.08f, 0.48f, -0.6f, 0.5f, -0.5f, 0.4f, -0.4f, 0.5f)
        assertTrue(engine.acousticSimilarity(base, similar) > engine.acousticSimilarity(base, diffTimbre) + 0.08)
    }

    @Test
    fun `large hearted pool preserves clear separation across default familiar and explore modes`() {
        val nowMs = 200L * 86_400_000L
        val tracks = (0 until 1_000).map { i ->
            val artist = "歌手 ${(i % 80) + 1}"
            val genre = when (i % 5) {
                0 -> "流行"
                1 -> "摇滚"
                2 -> "民谣"
                3 -> "电子"
                else -> "爵士"
            }
            FmTrack("lib$i", "曲目 $i", artist, "专辑 ${(i / 8) + 1}", artist, "D:/Lib/lib$i.flac", 2000 + (i % 25), genre, 210_000L)
        }
        val heartedIds = (0 until 210).map { "lib$it" }.toSet()
        val behaviors = tracks.associate { t ->
            val isFav = t.id in heartedIds
            t.id to HostTrackBehavior(
                trackId = t.id,
                path = t.path,
                playCount = if (isFav) 10 else 1,
                addedTimeMs = nowMs - 100L * 86_400_000L,
                lastPlayedAtMs = if (isFav) nowMs - 3L * 86_400_000L else nowMs - 40L * 86_400_000L,
                totalListenDurationMs = if (isFav) 200_000L else 0L,
                isFavorite = isFav
            )
        }
        val profileMap = tracks.filter { it.id in heartedIds }.associate { t ->
            t.trackKey to TrackFeedback(hearted = true, completions = 6, lastPlayedAtMs = nowMs - 3L * 86_400_000L)
        }
        val snap = LibrarySnapshot(tracks, HostBehaviorSnapshot(behaviors, emptyMap(), true), createdAtMs = nowMs)
        val profile = TasteProfileSnapshot(profileMap)

        fun simulate(mode: FmMode, seed: Int): Pair<Int, Int> {
            val engine = RecommendationEngine(clock = { nowMs }, random = Random(seed))
            val recent = ArrayDeque<String>()
            var currentKey: String? = null
            var heartedCount = 0
            var streak = 0
            var maxStreak = 0
            repeat(60) {
                val picked = assertNotNull(
                    engine.pickNext(snap, FmChannel.Personal, mode, profile, recent.toList(), currentKey)
                )
                if (picked.id in heartedIds) {
                    heartedCount++
                    streak++
                    if (streak > maxStreak) maxStreak = streak
                } else {
                    streak = 0
                }
                currentKey = picked.trackKey
                recent.addLast(picked.trackKey)
                if (recent.size > 32) recent.removeFirst()
            }
            return heartedCount to maxStreak
        }

        val (defaultHearted, defaultMaxStreak) = simulate(FmMode.DEFAULT, 101)
        val (familiarHearted, _) = simulate(FmMode.FAMILIAR, 101)
        val (exploreHearted, _) = simulate(FmMode.EXPLORE, 101)

        assertTrue(defaultHearted in 5..26, "Expected DEFAULT to mix hearted & non-hearted cleanly, got $defaultHearted/60")
        assertTrue(defaultMaxStreak <= 4, "Expected DEFAULT max consecutive hearted streak <= 4, got $defaultMaxStreak")
        assertTrue(familiarHearted >= defaultHearted + 12, "Expected FAMILIAR ($familiarHearted) clearly above DEFAULT ($defaultHearted)")
        assertTrue(familiarHearted < 60, "Expected FAMILIAR to still mix in some non-hearted tracks, got $familiarHearted/60")
        assertTrue(exploreHearted <= 8 && exploreHearted < defaultHearted, "Expected EXPLORE ($exploreHearted) well below DEFAULT ($defaultHearted)")
    }

    @Test
    fun `small hearted pool in large library scales gracefully without spamming`() {
        val nowMs = 200L * 86_400_000L
        val tracks = (0 until 500).map { i ->
            val artist = "歌手 ${(i % 50) + 1}"
            FmTrack("s$i", "曲目 $i", artist, "专辑 ${(i / 6) + 1}", artist, "D:/Small/s$i.flac", 2010 + (i % 15), "流行", 200_000L)
        }
        val heartedIds = setOf("s0", "s1", "s2")
        val profile = TasteProfileSnapshot(
            tracks.filter { it.id in heartedIds }.associate { t ->
                t.trackKey to TrackFeedback(hearted = true, completions = 5, lastPlayedAtMs = nowMs - 2L * 86_400_000L)
            }
        )
        val snap = LibrarySnapshot(tracks, createdAtMs = nowMs)
        val engine = RecommendationEngine(clock = { nowMs }, random = Random(202))
        val recent = ArrayDeque<String>()
        var currentKey: String? = null
        var heartedCount = 0
        repeat(60) {
            val picked = assertNotNull(
                engine.pickNext(snap, FmChannel.Personal, FmMode.DEFAULT, profile, recent.toList(), currentKey)
            )
            if (picked.id in heartedIds) heartedCount++
            currentKey = picked.trackKey
            recent.addLast(picked.trackKey)
            if (recent.size > 32) recent.removeFirst()
        }
        assertTrue(heartedCount <= 12, "Expected small hearted pool (3/500) not to spam in DEFAULT, got $heartedCount/60")
    }
}
