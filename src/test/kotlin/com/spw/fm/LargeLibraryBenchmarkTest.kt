package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LargeLibraryBenchmarkTest {
    @Test
    fun `5000 track catalog and 100 consecutive recommendations complete quickly`() {
        val genres = listOf("Pop", "Rock", "Jazz", "Electronic", "Folk", "Classical", "R&B", "Indie")
        val artists = (1..250).map { "Artist $it" }
        val years = (1980..2025).toList()

        val tracks = (0 until 5_000).map { i ->
            val artist = artists[i % artists.size]
            val genre = genres[i % genres.size]
            val year = years[i % years.size]
            FmTrack(
                id = "t-$i",
                title = "Song $i",
                artist = artist,
                album = "Album ${i / 10}",
                albumArtist = artist,
                path = "D:/Music/$genre/$artist/song_$i.flac",
                year = year,
                genre = genre,
                durationMs = 180_000L + (i % 120) * 1000L
            )
        }

        val blockedKeys = tracks.take(50).map { it.trackKey }.toSet()
        val profileMap = LinkedHashMap<String, TrackFeedback>()
        blockedKeys.forEach { profileMap[it] = TrackFeedback(blocked = true) }
        tracks.slice(50 until 150).forEach { profileMap[it.trackKey] = TrackFeedback(hearted = true, completions = 3) }
        val profile = TasteProfileSnapshot(profileMap)

        val runtime = Runtime.getRuntime()
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()
        val startNs = System.nanoTime()

        val snapshot = LibrarySnapshot(tracks)
        val catalog = ChannelCatalog.buildCatalog(snapshot, profile)
        assertTrue(catalog.size >= 3)

        val engine = RecommendationEngine(clock = { 1_750_000_000_000L }, random = Random(42))
        val recent = ArrayDeque<String>()
        var currentKey: String? = null
        repeat(100) {
            val picked = engine.pickNext(
                snapshot = snapshot,
                channel = FmChannel.Personal,
                mode = FmMode.DEFAULT,
                profile = profile,
                recentTrackKeys = recent.toList(),
                currentTrackKey = currentKey
            )
            assertNotNull(picked)
            assertFalse(picked.trackKey in blockedKeys, "Blocked track must never be picked")
            if (currentKey != null) {
                assertNotEquals(currentKey, picked.trackKey, "Immediate repeat forbidden")
            }
            currentKey = picked.trackKey
            recent.addLast(picked.trackKey)
            if (recent.size > 32) recent.removeFirst()
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val heapAfter = runtime.totalMemory() - runtime.freeMemory()
        val heapDeltaMb = (heapAfter - heapBefore) / (1024.0 * 1024.0)
        println("[SaltFM Benchmark] 5000 tracks, catalog=${catalog.size}, 100 picks: ${elapsedMs}ms, heapDelta=%.2f MB".format(heapDeltaMb))
        assertTrue(elapsedMs < 5_000L, "Expected < 5000ms for 5000-track benchmark, took ${elapsedMs}ms")
    }
}
