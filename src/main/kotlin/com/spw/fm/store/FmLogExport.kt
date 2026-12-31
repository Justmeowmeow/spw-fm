package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class FmLogExportResult(val file: Path, val revealFailure: Exception? = null)

internal object FmLogExport {
    fun defaultDataDir(): Path = Path.of(System.getProperty("user.home"), ".spw-fm")

    fun export(
        directory: Path = defaultDataDir().resolve("logs"),
        snapshot: FmLogSnapshot = FmLog.snapshot(),
        now: Instant = Instant.now(),
        reveal: (Path) -> Unit = ::revealInFileManager
    ): FmLogExportResult {
        val content = buildString {
            appendLine("Salt FM 诊断日志")
            appendLine("Salt FM: ${BuildInfo.VERSION}")
            appendLine("Java: ${System.getProperty("java.version")}")
            appendLine("OS: ${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})")
            appendLine("导出时间 (UTC): $now")
            appendLine("范围: 本次播放器运行期间的近期 Salt FM 诊断；最多保留 2000 条 / 1 MiB。")
            appendLine("已淘汰记录: ${snapshot.discarded}")
            appendLine()
            if (snapshot.entries.isEmpty()) appendLine("暂无 Salt FM 运行记录；请复现问题后再次导出。")
            snapshot.entries.forEach { appendLine(it) }
        }
        Files.createDirectories(directory)
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault()).format(now)
        val target = writeNewLog(directory, "SaltFM-${BuildInfo.VERSION}-$stamp", content)
        val revealFailure = try {
            reveal(target)
            null
        } catch (error: IOException) {
            error
        } catch (error: UnsupportedOperationException) {
            error
        } catch (error: SecurityException) {
            error
        }
        return FmLogExportResult(target, revealFailure)
    }

    private fun writeNewLog(directory: Path, stem: String, content: String): Path {
        var sequence = 0
        while (true) {
            val suffix = if (sequence == 0) "" else "-$sequence"
            val target = directory.resolve("$stem$suffix.log").toAbsolutePath().normalize()
            try {
                Files.writeString(target, content, Charsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                return target
            } catch (_: FileAlreadyExistsException) {
                sequence++
            }
        }
    }

    private fun revealInFileManager(file: Path) {
        ProcessBuilder("explorer.exe", "/select,", file.toString()).start()
    }
}
