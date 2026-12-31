package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PersistenceStoreTest {
    private fun workspace(): Path {
        val raw = System.getProperty("spw.fm.test.workspace") ?: ".tmp/test-data"
        return Path.of(raw).also { Files.createDirectories(it) }
    }

    private class MemoryFileAccess : JsonFileAccess {
        var content: String? = null
        var failRead: Exception? = null
        var writeCount = 0

        override fun read(path: Path): String? {
            failRead?.let { throw it }
            return content
        }

        override fun writeAtomic(path: Path, content: String) {
            writeCount++
            this.content = content
        }
    }

    @Test
    fun `VersionedJsonDocument distinguishes all 5 load states and never overwrites bad files`() {
        val mem = MemoryFileAccess()
        val path = workspace().resolve("doc-test.json")
        val doc = VersionedJsonDocument(path, maximumVersion = 1, access = mem)

        // 1. Missing
        assertEquals(JsonLoadResult.Missing, doc.load())
        assertNull(doc.warning())

        // 2. Loaded (compact JSON by default)
        assertTrue(doc.write(JSONObject().put("schemaVersion", 1).put("k", "v")))
        assertFalse(mem.content!!.contains("\n"))
        assertTrue(doc.load() is JsonLoadResult.Loaded)

        // 3. Corrupt preserved
        mem.content = "{broken json"
        val writesBeforeCorrupt = mem.writeCount
        assertEquals(JsonLoadResult.Corrupt, doc.load())
        assertNotNull(doc.warning())
        assertFalse(doc.write(JSONObject().put("schemaVersion", 1)))
        assertEquals(JsonLoadResult.Corrupt, doc.initializeIfMissing(JSONObject().put("schemaVersion", 1)))
        assertEquals(writesBeforeCorrupt, mem.writeCount)
        assertEquals("{broken json", mem.content)

        // 4. UnsupportedVersion preserved
        mem.content = """{"schemaVersion":99,"future":true}"""
        val writesBeforeFuture = mem.writeCount
        assertEquals(JsonLoadResult.UnsupportedVersion(99), doc.load())
        assertNotNull(doc.warning())
        assertFalse(doc.write(JSONObject().put("schemaVersion", 1)))
        assertEquals(writesBeforeFuture, mem.writeCount)
        assertEquals("""{"schemaVersion":99,"future":true}""", mem.content)

        // 5. IoFailure preserved
        mem.failRead = IOException("disk locked")
        val writesBeforeIo = mem.writeCount
        assertTrue(doc.load() is JsonLoadResult.IoFailure)
        assertNotNull(doc.warning())
        assertFalse(doc.write(JSONObject().put("schemaVersion", 1)))
        assertEquals(writesBeforeIo, mem.writeCount)
    }

    @Test
    fun `FmSettingsStore round-trips tolerates missing fields and preserves corrupt file`() {
        val dir = Files.createTempDirectory(workspace(), "settings-store-")
        val file = dir.resolve("settings.json")
        val store = FmSettingsStore(path = file)

        val initial = store.load()
        assertEquals(FmSettings(), initial)
        assertTrue(Files.isRegularFile(file))

        val saved = FmSettings(
            defaultChannelId = FmChannel.Heart.id,
            defaultMode = FmMode.EXPLORE,
            acousticIndexEnabled = true,
            acousticWeight = 0.4,
            onboardingCompleted = true
        )
        assertTrue(store.save(saved))
        assertEquals(saved, FmSettingsStore(path = file).load())

        // Missing fields fall back cleanly
        Files.writeString(file, """{"schemaVersion":1,"defaultMode":"FAMILIAR"}""")
        val partial = FmSettingsStore(path = file).load()
        assertEquals(FmMode.FAMILIAR, partial.defaultMode)
        assertEquals(FmChannel.Personal.id, partial.defaultChannelId)

        // Corrupt file is kept untouched
        Files.writeString(file, "not-json!!!")
        val corruptStore = FmSettingsStore(path = file)
        assertEquals(FmSettings(), corruptStore.load())
        assertNotNull(corruptStore.warning())
        assertFalse(corruptStore.save(saved))
        assertEquals("not-json!!!", Files.readString(file))
    }

    @Test
    fun `TasteProfileStore round-trips and drains FIFO writes cleanly on shutdown`() {
        val dir = Files.createTempDirectory(workspace(), "taste-store-")
        val file = dir.resolve("taste_profile.json")
        val store = TasteProfileStore(path = file)
        store.load()

        val ioExec = Executors.newSingleThreadExecutor()
        repeat(20) { i ->
            val snap = TasteProfileSnapshot(
                mapOf(
                    "d:/music/track1.flac" to TrackFeedback(
                        hearted = true,
                        completions = i + 1,
                        shortSkips = if (i == 19) 2 else 0,
                        midSkips = if (i == 19) 3 else 0,
                        lastPlayedAtMs = 1000L + i,
                        lastSkippedAtMs = if (i == 19) 5000L else 0L
                    ),
                    "d:/music/blocked.flac" to TrackFeedback(blocked = true)
                )
            )
            ioExec.execute { store.save(snap) }
        }
        ioExec.shutdown()
        assertTrue(ioExec.awaitTermination(5, TimeUnit.SECONDS))

        val reloaded = TasteProfileStore(path = file).load()
        val fb = reloaded.feedbackFor("d:/music/track1.flac")
        assertTrue(fb.hearted)
        assertEquals(20, fb.completions)
        assertEquals(2, fb.shortSkips)
        assertEquals(3, fb.midSkips)
        assertEquals(1019L, fb.lastPlayedAtMs)
        assertEquals(5000L, fb.lastSkippedAtMs)
        assertTrue(reloaded.feedbackFor("d:/music/blocked.flac").blocked)

        // Legacy v1 JSON without "m" / "sk" remains fully compatible
        Files.writeString(file, """{"schemaVersion":1,"tracks":{"d:/music/legacy.flac":{"s":1,"t":2000}}}""")
        val legacyFb = TasteProfileStore(path = file).load().feedbackFor("d:/music/legacy.flac")
        assertEquals(1, legacyFb.shortSkips)
        assertEquals(0, legacyFb.midSkips)
        assertEquals(2000L, legacyFb.lastPlayedAtMs)
        assertEquals(0L, legacyFb.lastSkippedAtMs)
        assertEquals(0, legacyFb.timeSlotMask)

        // Backup export & import round-trips settings, feedback, and timeSlotMask
        val backupFile = dir.resolve("backup.json")
        val settings = FmSettings(
            defaultChannelId = FmChannel.Heart.id,
            defaultMode = FmMode.EXPLORE,
            acousticIndexEnabled = true,
            mergeSimilarGenres = false,
            timeOfDayEnabled = false
        )
        val profile = TasteProfileSnapshot(
            mapOf("d:/music/a.flac" to TrackFeedback(hearted = true, completions = 4, midSkips = 1, timeSlotMask = TimeSlot.LATE_NIGHT.bit))
        )
        assertTrue(FmProfileBackup.exportToFile(backupFile, settings, profile).isSuccess)
        val restored = FmProfileBackup.importFromFile(backupFile).getOrThrow()
        assertEquals(settings, restored.first)
        assertEquals(TimeSlot.LATE_NIGHT.bit, restored.second.feedbackFor("d:/music/a.flac").timeSlotMask)
        assertEquals(1, restored.second.feedbackFor("d:/music/a.flac").midSkips)

        // Contradictory backup entry (blocked + hearted) must clear hearted on deserialize
        val parsed = FmProfileBackup.deserialize(
            """{"backupVersion":1,"tracks":{"d:/music/conflict.flac":{"h":true,"b":true}}}"""
        ).getOrThrow()
        val conflictFb = parsed.second.feedbackFor("d:/music/conflict.flac")
        assertTrue(conflictFb.blocked)
        assertFalse(conflictFb.hearted)

        // importFromFile works with injected in-memory JsonFileAccess even when path doesn't exist on disk
        val mem = MemoryFileAccess().apply {
            content = FmProfileBackup.serialize(settings, profile)
        }
        val fakePath = dir.resolve("virtual-only-backup.json")
        val memImported = FmProfileBackup.importFromFile(fakePath, mem).getOrThrow()
        assertEquals(settings, memImported.first)
        assertEquals(4, memImported.second.feedbackFor("d:/music/a.flac").completions)
    }

    @Test
    fun `AcousticIndexStore round-trips 15-dim vector and invalidates old algo version`() {
        val dir = Files.createTempDirectory(workspace(), "acoustic-store-")
        val file = dir.resolve("acoustic_index.json")
        val store = AcousticIndexStore(path = file)
        val original = AcousticVector(
            bpm = 118.5f,
            energy = 0.72f,
            brightness = 0.54f,
            dynamicRange = 0.48f,
            pulseClarity = 0.66f,
            percussiveness = 0.51f,
            roughness = 0.22f,
            lowBandRatio = 0.31f,
            highBandRatio = 0.19f,
            timbre1 = 0.412f,
            timbre2 = -0.256f,
            timbre3 = 0.105f,
            timbre4 = -0.088f,
            timbre5 = 0.044f,
            timbre6 = -0.173f
        )
        assertTrue(store.save(AcousticIndexSnapshot(mapOf("d:/a.flac" to AcousticCacheEntry(1024L, 2000L, original)))))
        val loaded = AcousticIndexStore(path = file).load().vectorFor("d:/a.flac")
        assertNotNull(loaded)
        assertEquals(original.lowBandRatio, loaded.lowBandRatio)
        assertEquals(original.highBandRatio, loaded.highBandRatio)
        assertEquals(original.timbre1, loaded.timbre1)
        assertEquals(original.timbre6, loaded.timbre6)

        // Old algo version (v6) must be cleanly invalidated
        Files.writeString(file, """{"schemaVersion":1,"algo":6,"entries":{"d:/a.flac":{"sz":1024,"mt":2000,"bpm":118,"en":0.7,"br":0.5,"dr":0.5}}}""")
        assertTrue(AcousticIndexStore(path = file).load().entries.isEmpty())
    }
}
