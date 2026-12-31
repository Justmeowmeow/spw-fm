package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal sealed interface JsonLoadResult {
    data object Missing : JsonLoadResult
    data class Loaded(val value: JSONObject) : JsonLoadResult
    data object Corrupt : JsonLoadResult
    data class IoFailure(val cause: Exception) : JsonLoadResult
    data class UnsupportedVersion(val version: Int) : JsonLoadResult
}

/**
 * 版本化原子 JSON 文档：严格区分五态，默认紧凑输出（prettyPrint = false）。
 * 损坏、不可读或来自更高版本的文件一律保留原件，严禁以默认值静默覆盖。
 */
internal class VersionedJsonDocument(
    val path: Path,
    private val maximumVersion: Int,
    private val access: JsonFileAccess = NioJsonFileAccess,
    private val prettyPrint: Boolean = false,
    private val validShape: (JSONObject) -> Boolean = { true }
) {
    private val lock = locks.computeIfAbsent(path.toAbsolutePath().normalize()) { Any() }

    @Volatile
    private var lastLoad: JsonLoadResult = JsonLoadResult.Missing

    fun load(): JsonLoadResult = synchronized(lock) { readLocked().also { lastLoad = it } }

    fun warning(): String? = when (val result = lastLoad) {
        JsonLoadResult.Corrupt -> "${path.fileName} 内容损坏，原文件已保留；修复或移出后重新打开。"
        is JsonLoadResult.IoFailure -> "${path.fileName} 无法读取，原文件已保留；请检查权限与磁盘状态。"
        is JsonLoadResult.UnsupportedVersion -> "${path.fileName} 来自较新数据版本 ${result.version}，原文件已保留。"
        else -> null
    }

    fun write(value: JSONObject): Boolean = synchronized(lock) {
        val current = readLocked()
        lastLoad = current
        if (current !is JsonLoadResult.Missing && current !is JsonLoadResult.Loaded) {
            FmLog.warnOnce("json-skip-write:${path.fileName}", "拒绝覆盖异常或更高版本的数据文件：${path.fileName}")
            return false
        }
        writeLocked(value)
        true
    }

    fun initializeIfMissing(value: JSONObject): JsonLoadResult = synchronized(lock) {
        val current = readLocked()
        lastLoad = current
        if (current == JsonLoadResult.Missing) writeLocked(value) else current
    }

    private fun writeLocked(value: JSONObject): JsonLoadResult.Loaded {
        check(validShape(value)) { "${path.fileName} 的待保存数据结构无效。" }
        access.writeAtomic(path, if (prettyPrint) value.toString(2) else value.toString())
        return JsonLoadResult.Loaded(value).also { lastLoad = it }
    }

    private fun readLocked(): JsonLoadResult {
        val text = try {
            access.read(path)
        } catch (error: Exception) {
            if (error !is IOException && error !is SecurityException) throw error
            FmLog.warnOnce("json-read:${path.fileName}:${error.javaClass.name}", "读取 ${path.fileName} 失败", error)
            return JsonLoadResult.IoFailure(error)
        } ?: return JsonLoadResult.Missing

        val obj = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return JsonLoadResult.Corrupt
        }
        val version = if (obj.has("schemaVersion")) obj.optInt("schemaVersion", -1) else 1
        if (version > maximumVersion) return JsonLoadResult.UnsupportedVersion(version)
        if (version < 1 || !validShape(obj)) return JsonLoadResult.Corrupt
        return JsonLoadResult.Loaded(obj)
    }

    companion object {
        private val locks = ConcurrentHashMap<Path, Any>()
    }
}
