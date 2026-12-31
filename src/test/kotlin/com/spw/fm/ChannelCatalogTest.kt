package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChannelCatalogTest {
    private fun sampleTracks(count: Int, langPrefix: String, genre: String, year: Int): List<FmTrack> =
        (1..count).map { i ->
            FmTrack(
                id = "${langPrefix}_${genre}_$i",
                title = "$langPrefix 曲目 $i",
                artist = "歌手 $i",
                album = "专辑 $i",
                albumArtist = "歌手 $i",
                path = "D:/Music/$langPrefix/$genre/$i.flac",
                year = year,
                genre = genre,
                durationMs = 240_000L
            )
        }

    @Test
    fun `buildCatalog enforces minCategoryTracks and excludes blocked tracks`() {
        val tracks = sampleTracks(12, "中文", "摇滚", 2016) + sampleTracks(4, "English", "Jazz", 1995)
        val snap = LibrarySnapshot(tracks)
        val profile = TasteProfileSnapshot()
            .withUpdated(tracks[0].trackKey) { it.copy(hearted = true) }
            .withUpdated(tracks[1].trackKey) { it.copy(blocked = true) }

        val catalog = ChannelCatalog.buildCatalog(snap, profile, minCategoryTracks = 10)
        assertEquals(FmChannel.Personal, catalog[0].channel)
        assertEquals(15, catalog[0].playableCount)
        assertEquals(FmChannel.Heart, catalog[1].channel)
        assertEquals(1, catalog[1].playableCount)

        val categoryNames = catalog.drop(2).map { it.channel.name }.toSet()
        assertTrue("摇滚" in categoryNames)
        assertTrue("华语" in categoryNames)
        assertTrue("2010 年代" in categoryNames)
        assertTrue("Jazz" !in categoryNames && "爵士" !in categoryNames)
    }

    @Test
    fun `decade channels are sorted reverse chronologically and tag coverage reports low percentage`() {
        val tracks = sampleTracks(10, "中文90", "", 1995) +
            sampleTracks(10, "中文20", "", 2022) +
            sampleTracks(10, "中文70", "", 1970)
        val snap = LibrarySnapshot(tracks)
        val profile = TasteProfileSnapshot()
        val catalog = ChannelCatalog.buildCatalog(snap, profile, minCategoryTracks = 10)
        val decades = catalog.mapNotNull { it.channel as? FmChannel.Category }
            .filter { it.dimension == ChannelDimension.DECADE }
            .map { it.name }
        assertEquals(listOf("2020 年代", "1990 年代", "1980 年前"), decades)

        val coverage = ChannelCatalog.analyzeTagCoverage(snap, profile)
        assertEquals(30, coverage.totalPlayable)
        assertEquals(0, coverage.genrePercent)
        assertEquals(100, coverage.decadePercent)
        assertTrue(coverage.hintFor(ChannelDimension.GENRE)?.contains("曲风") == true)
    }

    @Test
    fun `filterPool honors channel type and never returns blocked tracks`() {
        val tracks = sampleTracks(3, "中文", "民谣", 2013) + listOf(
            FmTrack("en1", "Fix You", "Coldplay", "X&Y", "Coldplay", "D:/Music/en1.flac", 2005, "Rock", 295_000L)
        )
        val snap = LibrarySnapshot(tracks)
        val profile = TasteProfileSnapshot()
            .withUpdated(tracks[0].trackKey) { it.copy(hearted = true) }
            .withUpdated(tracks[1].trackKey) { it.copy(blocked = true) }

        assertEquals(listOf(tracks[0]), ChannelCatalog.filterPool(snap, FmChannel.Heart, profile))
        assertEquals(
            listOf(tracks[3]),
            ChannelCatalog.filterPool(snap, FmChannel.Category("genre:摇滚", "摇滚", ChannelDimension.GENRE), profile)
        )
        assertEquals(3, ChannelCatalog.filterPool(snap, FmChannel.Personal, profile).size)
    }

    @Test
    fun `buildCatalog emits acoustic mood channels when enough vectors match`() {
        val chillTracks = sampleTracks(6, "舒缓", "民谣", 2020)
        val snap = LibrarySnapshot(chillTracks)
        val chillVec = AcousticVector(bpm = 78f, energy = 0.30f, brightness = 0.35f, dynamicRange = 0.5f)
        val catalog = ChannelCatalog.buildCatalog(
            snapshot = snap,
            profile = TasteProfileSnapshot(),
            minCategoryTracks = 10,
            acousticLookup = { chillVec },
            minMoodTracks = 5
        )
        val moods = catalog.mapNotNull { it.channel as? FmChannel.Category }
            .filter { it.dimension == ChannelDimension.MOOD }
        assertTrue(moods.any { it.id == "mood:chill" && it.name == "舒缓放松" })
        assertTrue(moods.any { it.id == "mood:late_night" && it.name == "深夜静谧" })
        assertEquals(6, ChannelCatalog.filterPool(snap, moods.first { it.id == "mood:chill" }, TasteProfileSnapshot(), acousticLookup = { chillVec }).size)
    }

    @Test
    fun `mood classifier avoids loudness-war ballad, quiet rock, and drumless piano misclassifications`() {
        val ballad = FmTrack("bal", "慢情歌", "A", "Alb", "A", "D:/bal.flac", 2020, "国语流行", 240_000L)
        val loudBrightBallad = FmTrack("lbb", "高音慢歌", "A2", "Alb", "A2", "D:/lbb.flac", 2021, "国语流行", 245_000L)
        val quietRock = FmTrack("rock", "老摇滚", "B", "Alb", "B", "D:/rock.flac", 1994, "摇滚", 210_000L)
        val piano = FmTrack("pno", "钢琴独奏", "C", "Alb", "C", "D:/piano.flac", 2018, "纯音乐", 200_000L)
        val groove = FmTrack("pop", "轻快流行", "D", "Alb", "D", "D:/pop.flac", 2022, "欧美流行", 190_000L)
        val snap = LibrarySnapshot(listOf(ballad, loudBrightBallad, quietRock, piano, groove))

        val vBallad = AcousticVector(bpm = 76f, energy = 0.82f, brightness = 0.58f, dynamicRange = 0.42f, pulseClarity = 0.30f, percussiveness = 0.16f, roughness = 0.08f)
        val vLoudBrightBallad = AcousticVector(bpm = 82f, energy = 0.84f, brightness = 0.60f, dynamicRange = 0.40f, pulseClarity = 0.32f, percussiveness = 0.22f, roughness = 0.07f)
        val vRock = AcousticVector(bpm = 142f, energy = 0.56f, brightness = 0.62f, dynamicRange = 0.36f, pulseClarity = 0.78f, percussiveness = 0.80f, roughness = 0.46f)
        val vPiano = AcousticVector(bpm = 134f, energy = 0.45f, brightness = 0.40f, dynamicRange = 0.75f, pulseClarity = 0.08f, percussiveness = 0.12f, roughness = 0.06f)
        val vGroove = AcousticVector(bpm = 116f, energy = 0.68f, brightness = 0.58f, dynamicRange = 0.50f, pulseClarity = 0.82f, percussiveness = 0.52f, roughness = 0.18f)

        val cal = AcousticMoodCalibration.DEFAULT
        assertTrue(AcousticMood.CHILL.matches(vBallad, cal, snap.featuresOf(ballad)))
        assertTrue(!AcousticMood.ENERGETIC.matches(vBallad, cal, snap.featuresOf(ballad)))
        assertTrue(AcousticMood.CHILL.matches(vLoudBrightBallad, cal, snap.featuresOf(loudBrightBallad)))
        assertTrue(!AcousticMood.ENERGETIC.matches(vLoudBrightBallad, cal, snap.featuresOf(loudBrightBallad)))

        assertTrue(AcousticMood.ENERGETIC.matches(vRock, cal, snap.featuresOf(quietRock)))
        assertTrue(!AcousticMood.CHILL.matches(vRock, cal, snap.featuresOf(quietRock)))
        assertTrue(!AcousticMood.LATE_NIGHT.matches(vRock, cal, snap.featuresOf(quietRock)))

        assertTrue(AcousticMood.CHILL.matches(vPiano, cal, snap.featuresOf(piano)))
        assertTrue(AcousticMood.LATE_NIGHT.matches(vPiano, cal, snap.featuresOf(piano)))
        assertTrue(!AcousticMood.ENERGETIC.matches(vPiano, cal, snap.featuresOf(piano)))
        assertTrue(!AcousticMood.UPBEAT.matches(vPiano, cal, snap.featuresOf(piano)))

        assertTrue(AcousticMood.UPBEAT.matches(vGroove, cal, snap.featuresOf(groove)))
        assertTrue(!AcousticMood.CHILL.matches(vGroove, cal, snap.featuresOf(groove)))
        assertTrue(!AcousticMood.LATE_NIGHT.matches(vGroove, cal, snap.featuresOf(groove)))
    }

    @Test
    fun `adaptive mood calibration balances commercial loudness libraries across all four moods`() {
        val tracks = (1..120).map { i ->
            FmTrack("m$i", "曲目 $i", "歌手 $i", "专辑 $i", "歌手 $i", "D:/Music/m$i.flac", 2020, "Pop", 220_000L)
        }
        val snap = LibrarySnapshot(tracks)
        val vectors = LinkedHashMap<String, AcousticVector>()
        for (i in 0 until 120) {
            val t = i / 119.0
            val bpm = (68.0 + t * 97.0).toFloat()
            val energy = (0.54 + t * 0.32).toFloat()
            val bright = (0.35 + (((i * 37) % 120) / 119.0) * 0.33).toFloat()
            val dyn = (0.72 - t * 0.42).toFloat()
            val pulse = (0.14 + (((i * 53) % 120) / 119.0) * 0.66).toFloat()
            val perc = (0.12 + t * 0.68).toFloat()
            val rough = (0.05 + t * 0.43).toFloat()
            vectors[tracks[i].trackKey] = AcousticVector(bpm, energy, bright, dyn, pulse, perc, rough)
        }
        val catalog = ChannelCatalog.buildCatalog(
            snapshot = snap,
            profile = TasteProfileSnapshot(),
            minCategoryTracks = 10,
            acousticLookup = { vectors[it] },
            minMoodTracks = 5
        )
        val moods = catalog.filter { (it.channel as? FmChannel.Category)?.dimension == ChannelDimension.MOOD }
        assertEquals(4, moods.size, "Expected all 4 moods to be generated: ${moods.map { it.channel.name to it.playableCount }}")
        for (entry in moods) {
            assertTrue(
                entry.playableCount in 10..60,
                "Expected balanced mood '${entry.channel.name}' count in 10..60, got ${entry.playableCount}"
            )
        }
    }

    @Test
    fun `recent added channel uses 30-day window and falls back to newest 30 tracks`() {
        val nowMs = 100L * 86_400_000L
        val tracks = (1..35).map { i ->
            FmTrack("r$i", "新歌 $i", "歌手 $i", "专辑 $i", "歌手 $i", "D:/Music/r$i.flac", 2024, "流行", 210_000L)
        }
        val byId = tracks.mapIndexed { idx, t ->
            val daysAgo = if (idx < 6) (idx + 1).toLong() else (40 + idx).toLong()
            t.id to HostTrackBehavior(
                trackId = t.id,
                path = t.path,
                playCount = 0,
                addedTimeMs = nowMs - daysAgo * 86_400_000L,
                lastPlayedAtMs = 0L,
                totalListenDurationMs = 0L,
                isFavorite = false
            )
        }.toMap()
        val snap = LibrarySnapshot(tracks, HostBehaviorSnapshot(byId, emptyMap(), true))
        val catalog = ChannelCatalog.buildCatalog(snap, TasteProfileSnapshot(), nowMs = nowMs)
        val recentEntry = catalog.firstOrNull { it.channel == FmChannel.RecentAdded }
        assertEquals(6, recentEntry?.playableCount)
        assertEquals(6, ChannelCatalog.filterPool(snap, FmChannel.RecentAdded, TasteProfileSnapshot(), nowMs = nowMs).size)

        // All older than 30 days -> fall back to newest 30 tracks
        val oldById = tracks.mapIndexed { idx, t ->
            t.id to HostTrackBehavior(
                trackId = t.id,
                path = t.path,
                playCount = 0,
                addedTimeMs = nowMs - (60L + idx) * 86_400_000L,
                lastPlayedAtMs = 0L,
                totalListenDurationMs = 0L,
                isFavorite = false
            )
        }.toMap()
        val oldSnap = LibrarySnapshot(tracks, HostBehaviorSnapshot(oldById, emptyMap(), true))
        assertEquals(
            30,
            ChannelCatalog.filterPool(oldSnap, FmChannel.RecentAdded, TasteProfileSnapshot(), nowMs = nowMs).size
        )

        // No addedTime data -> hide channel
        val emptySnap = LibrarySnapshot(tracks)
        assertTrue(ChannelCatalog.buildCatalog(emptySnap, TasteProfileSnapshot(), nowMs = nowMs).none { it.channel == FmChannel.RecentAdded })
    }
}
