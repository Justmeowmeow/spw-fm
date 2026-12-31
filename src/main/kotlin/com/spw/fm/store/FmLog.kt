package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

internal data class FmLogSnapshot(val entries: List<String>, val discarded: Long)

/** 只保留近期诊断记录；普通记录不做文件 IO，导出时再落盘。 */
internal class FmLogBuffer(
    private val maxEntries: Int = 2000,
    private val maxBytes: Int = 1024 * 1024,
    private val now: () -> Instant = Instant::now
) {
    private data class Entry(val text: String, val bytes: Int)

    private val entries = ArrayDeque<Entry>()
    private var bytes = 0
    private var discarded = 0L

    init {
        require(maxEntries > 0 && maxBytes > 0)
    }

    @Synchronized
    fun append(line: String) {
        val text = "${now()} ${line.take(8192)}"
        val size = text.toByteArray(Charsets.UTF_8).size + 1
        if (size > maxBytes) {
            discarded++
            return
        }
        while (entries.size >= maxEntries || bytes + size > maxBytes) {
            bytes -= entries.removeFirst().bytes
            discarded++
        }
        entries.addLast(Entry(text, size))
        bytes += size
    }

    @Synchronized
    fun snapshot(): FmLogSnapshot = FmLogSnapshot(entries.map { it.text }, discarded)
}

/**
 * 统一的轻量诊断日志工具。
 * - 所有输出均带有 `[SaltFM]` 前缀，便于在 SPW 日志中快速定位。
 * - `warnOnce` 针对高频 Compose 重组或宿主反射降级仅打印一次，避免日志刷屏。
 * - 严禁输出异常 message、堆栈正文、曲名、歌手、专辑、文件路径或用户信息。
 */
internal object FmLog {
    private val loggedOnceKeys = ConcurrentHashMap.newKeySet<String>()
    private val buffer = FmLogBuffer()

    fun info(message: String) {
        write("[SaltFM] $message")
    }

    fun warn(message: String, error: Throwable? = null) {
        val suffix = formatError(error)
        write("[SaltFM][WARN] $message$suffix")
    }

    fun warnOnce(key: String, message: String, error: Throwable? = null): Boolean {
        if (!loggedOnceKeys.add(key)) return false
        warn(message, error)
        return true
    }

    internal fun resetOnceKeysForTest() {
        loggedOnceKeys.clear()
    }

    fun snapshot(): FmLogSnapshot = buffer.snapshot()

    private fun write(line: String) {
        buffer.append(line)
        println(line)
    }

    private fun formatError(error: Throwable?): String {
        if (error == null) return ""
        return " (${listOfNotNull(error, error.cause).map { it.javaClass.simpleName }.distinct().joinToString(" <- ")})"
    }
}
