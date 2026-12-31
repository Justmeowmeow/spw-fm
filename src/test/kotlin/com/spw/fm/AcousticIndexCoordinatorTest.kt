package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcousticIndexCoordinatorTest {
    private class DirectExecutor : AbstractExecutorService() {
        private var shutdown = false
        override fun shutdown() { shutdown = true }
        override fun shutdownNow(): MutableList<Runnable> { shutdown = true; return mutableListOf() }
        override fun isShutdown(): Boolean = shutdown
        override fun isTerminated(): Boolean = shutdown
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) { command.run() }
    }

    private class MemoryJsonAccess : JsonFileAccess {
        val files = HashMap<Path, String>()
        override fun read(path: Path): String? = files[path]
        override fun writeAtomic(path: Path, content: String) { files[path] = content }
    }

    private fun track(id: String, path: String) = FmTrack(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        album = "Album $id",
        albumArtist = "",
        path = path,
        year = 2022,
        genre = "Pop",
        durationMs = 200_000L
    )

    @Test
    fun `cache hit skips re-extract and changed stat triggers re-extract`() {
        val mem = MemoryJsonAccess()
        val path = Path.of("C:/fake/acoustic_index.json")
        val store = AcousticIndexStore(path, mem)
        val t1 = track("1", "C:/Music/a.flac")
        val vec1 = AcousticVector(118f, 0.52f, 0.41f, 0.38f)
        val vec2 = AcousticVector(126f, 0.70f, 0.55f, 0.44f)

        var calls = 0
        var nextVec = vec1
        val stats = mutableMapOf(t1.path to (1000L to 5000L))
        val extractor = object : AcousticStreamExtractor {
            override fun isAvailable(): Boolean = true
            override fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector {
                calls++
                return nextVec
            }
        }
        val coord = AcousticIndexCoordinator(
            extractor = extractor,
            store = store,
            fileStatProvider = { stats[it] },
            workerExecutor = DirectExecutor(),
            ioSubmit = { it() },
            initialEnabled = true
        )
        coord.loadInitialCache()
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertEquals(1, calls)
        assertEquals(vec1, coord.lookup(t1.trackKey))

        // Unchanged size/mtime -> cache hit, no re-extract
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertEquals(1, calls)

        // Changed size -> re-extract
        nextVec = vec2
        stats[t1.path] = 2048L to 5000L
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertEquals(2, calls)
        assertEquals(vec2, coord.lookup(t1.trackKey))
    }

    @Test
    fun `single track exception is isolated and batch continues`() {
        val mem = MemoryJsonAccess()
        val store = AcousticIndexStore(Path.of("C:/fake/acoustic_iso.json"), mem)
        val t1 = track("1", "C:/Music/bad.flac")
        val t2 = track("2", "C:/Music/good.flac")
        val okVec = AcousticVector(100f, 0.4f, 0.3f, 0.25f)

        val extractor = object : AcousticStreamExtractor {
            override fun isAvailable(): Boolean = true
            override fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector {
                if (filePath.contains("bad")) throw IllegalStateException("corrupt stream")
                return okVec
            }
        }
        val coord = AcousticIndexCoordinator(
            extractor = extractor,
            store = store,
            fileStatProvider = { 500L to 1000L },
            workerExecutor = DirectExecutor(),
            ioSubmit = { it() },
            initialEnabled = true
        )
        coord.loadInitialCache()
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1, t2)))

        val st = coord.currentStatus()
        assertEquals(2, st.totalCount)
        assertEquals(1, st.indexedCount)
        assertEquals(1, st.failedCount)
        assertNull(coord.lookup(t1.trackKey))
        assertEquals(okVec, coord.lookup(t2.trackKey))
    }

    @Test
    fun `unavailable extractor and pause disable transitions degrade cleanly`() {
        val mem = MemoryJsonAccess()
        val store = AcousticIndexStore(Path.of("C:/fake/acoustic_unavail.json"), mem)
        val t1 = track("1", "C:/Music/a.flac")
        var avail = false
        var calls = 0

        val extractor = object : AcousticStreamExtractor {
            override fun isAvailable(): Boolean = avail
            override fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector {
                calls++
                return AcousticVector(120f, 0.5f, 0.5f, 0.5f)
            }
        }
        val coord = AcousticIndexCoordinator(
            extractor = extractor,
            store = store,
            fileStatProvider = { 100L to 100L },
            workerExecutor = DirectExecutor(),
            ioSubmit = { it() },
            initialEnabled = true
        )
        coord.loadInitialCache()
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertFalse(coord.currentStatus().available)
        assertFalse(coord.currentStatus().running)
        assertEquals(0, calls)

        // Pause prevents scan even when extractor becomes available
        avail = true
        coord.pause()
        assertTrue(coord.currentStatus().paused)
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertEquals(0, calls)

        // Resume triggers scan
        coord.resume()
        assertEquals(1, calls)
        assertNotNull(coord.lookup(t1.trackKey))

        // Disable stops lookup
        coord.setEnabled(false)
        assertNull(coord.lookup(t1.trackKey))
    }

    @Test
    fun `AcousticIndexStore round trips and preserves corrupt files`() {
        val testRoot = Path.of(System.getProperty("spw.fm.test.workspace", ".tmp/test-data"))
        Files.createDirectories(testRoot)
        val file = testRoot.resolve("acoustic-store-test.json")
        val corruptFile = testRoot.resolve("acoustic-store-corrupt.json")

        val store = AcousticIndexStore(file)
        val vec = AcousticVector(123.45f, 0.678f, 0.432f, 0.512f)
        val snap = AcousticIndexSnapshot(
            mapOf(
                "c:/music/a.flac" to AcousticCacheEntry(4096L, 123456L, vec, failed = false),
                "c:/music/b.flac" to AcousticCacheEntry(1024L, 654321L, null, failed = true)
            )
        )
        assertTrue(store.save(snap))
        val loaded = store.load()
        assertNotNull(loaded.findFresh("c:/music/a.flac", 4096L, 123456L))
        assertNull(loaded.findFresh("c:/music/a.flac", 9999L, 123456L))
        val loadedVec = loaded.vectorFor("c:/music/a.flac")
        assertNotNull(loadedVec)
        assertEquals(123.45f, loadedVec.bpm, 0.01f)
        assertEquals(0.678f, loadedVec.energy, 0.001f)
        assertTrue(loaded.findFresh("c:/music/b.flac", 1024L, 654321L)?.failed == true)
        assertNull(loaded.vectorFor("c:/music/b.flac"))

        // Corrupt file must be preserved, not overwritten
        Files.writeString(corruptFile, "{not-valid-json")
        val corruptStore = AcousticIndexStore(corruptFile)
        val empty = corruptStore.load()
        assertTrue(empty.entries.isEmpty())
        assertNotNull(corruptStore.warning())
        assertFalse(corruptStore.save(snap))
        assertEquals("{not-valid-json", Files.readString(corruptFile))

        // Outdated algo version triggers clean empty snapshot without corrupt warning
        val oldAlgoFile = testRoot.resolve("acoustic-store-old-algo.json")
        Files.writeString(
            oldAlgoFile,
            """{"schemaVersion":1,"entries":{"c:/music/a.flac":{"sz":4096,"mt":123456,"bpm":120,"en":0.5,"br":0.4,"dr":0.3}}}"""
        )
        val oldStore = AcousticIndexStore(oldAlgoFile)
        assertTrue(oldStore.load().entries.isEmpty())
        assertNull(oldStore.warning())
    }

    @Test
    fun `incremental tracks are analyzed without emitting running for zero new tracks and missing stats converge`() {
        val mem = MemoryJsonAccess()
        val path = Path.of("C:/fake/acoustic_inc.json")
        val store = AcousticIndexStore(path, mem)
        val t1 = track("1", "C:/Music/one.flac")
        val t2 = track("2", "C:/Music/two.flac")
        val tMissing = track("3", "C:/Music/missing.flac")
        val vec1 = AcousticVector(110f, 0.5f, 0.4f, 0.35f)
        val vec2 = AcousticVector(130f, 0.7f, 0.6f, 0.45f)

        val stats = mutableMapOf(
            t1.path to (1000L to 1000L),
            t2.path to (2000L to 2000L)
        )
        var calls = 0
        val statuses = mutableListOf<AcousticIndexStatus>()
        val extractor = object : AcousticStreamExtractor {
            override fun isAvailable(): Boolean = true
            override fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector {
                calls++
                return if (filePath == t1.path) vec1 else vec2
            }
        }
        val coord = AcousticIndexCoordinator(
            extractor = extractor,
            store = store,
            fileStatProvider = { stats[it] },
            workerExecutor = DirectExecutor(),
            ioSubmit = { it() },
            onStatusChanged = { statuses += it },
            initialEnabled = true
        )
        coord.loadInitialCache()
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertEquals(1, calls)
        assertEquals(1, coord.currentStatus().indexedCount)

        // Rescan with no new tracks must never flip running = true
        statuses.clear()
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1)))
        assertEquals(1, calls)
        assertTrue(statuses.none { it.running }, "No-op rescan should not emit running = true")

        // Incremental scan with one new track and one missing file extracts only t2 and converges
        statuses.clear()
        coord.onLibraryUpdated(LibrarySnapshot(listOf(t1, t2, tMissing)))
        assertEquals(2, calls)
        assertTrue(statuses.any { it.running })
        assertEquals(vec1, coord.lookup(t1.trackKey))
        assertEquals(vec2, coord.lookup(t2.trackKey))
        assertEquals(3, coord.currentStatus().totalCount)
        assertEquals(2, coord.currentStatus().indexedCount)
        assertEquals(1, coord.currentStatus().failedCount)
        assertFalse(coord.currentStatus().running)
        // Missing file must not be persisted as permanent failure in cache
        val persisted = store.load()
        assertNotNull(persisted.vectorFor(t1.trackKey))
        assertNotNull(persisted.vectorFor(t2.trackKey))
        assertNull(persisted.entries[tMissing.trackKey])
        assertEquals(2, coord.currentStatus().sessionProcessedCount)

        // Fresh cold start with fully populated cache must keep sessionProcessedCount == 0
        val coldCoord = AcousticIndexCoordinator(
            extractor = extractor,
            store = AcousticIndexStore(path, mem),
            fileStatProvider = { stats[it] },
            workerExecutor = DirectExecutor(),
            ioSubmit = { it() },
            initialEnabled = true
        )
        coldCoord.loadInitialCache()
        coldCoord.onLibraryUpdated(LibrarySnapshot(listOf(t1, t2)))
        assertEquals(0, coldCoord.currentStatus().sessionProcessedCount)
        assertFalse(coldCoord.currentStatus().running)
    }
}
