package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FmLifecycleTest {
    private fun workspace(): Path {
        val raw = System.getProperty("spw.fm.test.workspace") ?: ".tmp/test-data"
        return Path.of(raw).also { Files.createDirectories(it) }
    }

    @Test
    fun `HookLifetime releases in reverse order and auto-unhooks late registrations`() {
        val order = mutableListOf<String>()
        val lifetime = HookLifetime()
        assertTrue(lifetime.add({ order += "first" }))
        assertTrue(lifetime.add({ order += "second" }))
        lifetime.close()
        assertEquals(listOf("second", "first"), order)

        assertFalse(lifetime.add({ order += "late" }))
        assertEquals(listOf("second", "first", "late"), order)
    }

    @Test
    fun `HookLifetime prioritizes JVM Error and runs all releases`() {
        val order = mutableListOf<String>()
        val lifetime = HookLifetime()
        lifetime.add({
            order += "first"
            throw IllegalStateException("secret")
        })
        lifetime.add({
            order += "second"
            throw AssertionError("fatal")
        })
        val err = assertFailsWith<AssertionError> { lifetime.close() }
        assertEquals(listOf("second", "first"), order)
        assertEquals(1, err.suppressed.size)
        assertTrue(err.suppressed[0] is IllegalStateException)
    }

    @Test
    fun `releasePluginResources attempts all closures and prioritizes Error`() {
        val ran = mutableListOf<String>()
        val err = assertFailsWith<AssertionError> {
            releasePluginResources(
                "r1" to { ran += "r1"; throw IllegalStateException("one") },
                "r2" to { ran += "r2"; throw AssertionError("two") },
                "r3" to { ran += "r3" }
            )
        }
        assertEquals(listOf("r1", "r2", "r3"), ran)
        assertEquals(1, err.suppressed.size)
    }

    @Test
    fun `optionalHostCall degrades known states and rethrows unexpected errors`() {
        optionalHostCall("state") { throw IllegalStateException("not ready") }
        optionalHostCall("unsupported") { throw UnsupportedOperationException("nope") }
        optionalHostCall("security") { throw SecurityException("denied") }
        optionalHostCall("linkage") { throw NoSuchMethodError("missing") }
        assertFailsWith<IllegalArgumentException> {
            optionalHostCall("bug") { throw IllegalArgumentException("real bug") }
        }
    }

    @Test
    fun `FmLogBuffer enforces maxEntries and maxBytes eviction`() {
        val buf = FmLogBuffer(maxEntries = 3, maxBytes = 200, now = { Instant.parse("2026-01-01T00:00:00Z") })
        buf.append("a")
        buf.append("b")
        buf.append("c")
        buf.append("d")
        val snap = buf.snapshot()
        assertEquals(3, snap.entries.size)
        assertEquals(1L, snap.discarded)
        assertTrue(snap.entries.first().endsWith(" b"))
    }

    @Test
    fun `FmLog hides exception messages and deduplicates warnOnce`() {
        FmLog.resetOnceKeysForTest()
        val secretMsg = "TOP_SECRET_TRACK_PATH_XYZ"
        val secretCause = "TOP_SECRET_CAUSE_ABC"
        val err = IllegalStateException(secretMsg, IOException(secretCause))
        assertTrue(FmLog.warnOnce("k1", "模拟异常", err))
        assertFalse(FmLog.warnOnce("k1", "重复告警", err))
        val joined = FmLog.snapshot().entries.joinToString("\n")
        assertTrue(joined.contains("IllegalStateException <- IOException"))
        assertFalse(joined.contains(secretMsg))
        assertFalse(joined.contains(secretCause))
    }

    @Test
    fun `FmLogExport avoids overwriting and separates reveal failure`() {
        val dir = Files.createTempDirectory(workspace(), "log-export-")
        val now = Instant.parse("2026-12-26T10:00:00Z")
        val snap = FmLogSnapshot(listOf("2026-12-26T10:00:00Z [SaltFM] ok"), 0)
        val first = FmLogExport.export(dir, snap, now) { /* ok */ }
        val second = FmLogExport.export(dir, snap, now) { throw IOException("no explorer") }
        assertTrue(Files.isRegularFile(first.file))
        assertTrue(Files.isRegularFile(second.file))
        assertTrue(first.file != second.file)
        assertNull(first.revealFailure)
        assertNotNull(second.revealFailure)
        assertTrue(Files.readString(first.file).contains("Salt FM: ${BuildInfo.VERSION}"))
    }

    @Test
    fun `update check parses release location and compares SemVer`() {
        assertEquals("v1.2.3", SaltFmPlugin.extractTagFromReleaseLocation("https://github.com/Justmeowmeow/spw-fm/releases/tag/v1.2.3?ref=1"))
        assertEquals("", SaltFmPlugin.extractTagFromReleaseLocation("https://github.com/Justmeowmeow/spw-fm/releases"))
        assertTrue(SaltFmPlugin.isRemoteNewer("v0.2.0", "0.1.0"))
        assertTrue(SaltFmPlugin.isRemoteNewer("v0.1.0", "0.1.0-beta.1"))
        assertFalse(SaltFmPlugin.isRemoteNewer("v0.1.0", "0.1.0"))
        assertFalse(SaltFmPlugin.isRemoteNewer("v0.0.9", "0.1.0"))
    }

    @Test
    fun `fmStatusMessage distinguishes all four install states`() {
        assertTrue(fmStatusMessage(null).contains("尚未启动"))
        assertTrue(fmStatusMessage(FmHooks.InstallState.INACTIVE).contains("尚未启动"))
        assertTrue(fmStatusMessage(FmHooks.InstallState.PERMISSION_DENIED).contains("权限"))
        assertTrue(fmStatusMessage(FmHooks.InstallState.HOOK_FAILED).contains("兼容"))
        assertTrue(fmStatusMessage(FmHooks.InstallState.ACTIVE).contains("已启用"))
    }

    @Test
    fun `safeHookBefore and safeHookCall isolate exceptions and LinkageError while rethrowing JVM Error`() {
        FmLog.resetOnceKeysForTest()
        safeHookBefore("rt") { throw IllegalStateException("boom") }
        safeHookBefore("link") { throw NoSuchMethodError("gone") }
        assertEquals(42, safeHookCall("rt-val", 42) { throw RuntimeException("fail") })
        assertEquals("fallback", safeHookCall("link-val", "fallback") { throw NoClassDefFoundError("missing") })
        assertEquals("ok", safeHookCall("ok-val", "fallback") { "ok" })
        assertFailsWith<AssertionError> {
            safeHookBefore("fatal") { throw AssertionError("must propagate") }
        }
        assertFailsWith<AssertionError> {
            safeHookCall("fatal-val", 0) { throw AssertionError("must propagate") }
        }
    }
}
