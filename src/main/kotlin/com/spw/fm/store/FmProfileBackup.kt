package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import org.json.JSONException
import org.json.JSONObject
import java.awt.FileDialog
import java.awt.Frame
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Instant

/**
 * 纯本地喜好数据备份与恢复工具（包含设置与红心/屏蔽/听歌画像）。
 * 严禁依赖 Compose 或宿主数据库；写盘经原子替换确保不破坏现有文件。
 */
internal object FmProfileBackup {
    const val BACKUP_VERSION = 1

    fun serialize(
        settings: FmSettings,
        profile: TasteProfileSnapshot,
        nowUtc: Instant = Instant.now()
    ): String {
        val settingsObj = JSONObject()
            .put("defaultChannelId", settings.defaultChannelId)
            .put("defaultMode", settings.defaultMode.name)
            .put("acousticIndexEnabled", settings.acousticIndexEnabled)
            .put("acousticWeight", settings.acousticWeight.coerceIn(0.0, 0.7))
            .put("onboardingCompleted", settings.onboardingCompleted)
            .put("mergeSimilarGenres", settings.mergeSimilarGenres)
            .put("timeOfDayEnabled", settings.timeOfDayEnabled)

        val tracksObj = JSONObject()
        for ((key, fb) in profile.byTrackKey) {
            if (key.isBlank() || fb == TrackFeedback()) continue
            val entry = JSONObject()
            if (fb.hearted) entry.put("h", true)
            if (fb.blocked) entry.put("b", true)
            if (fb.completions > 0) entry.put("c", fb.completions)
            if (fb.shortSkips > 0) entry.put("s", fb.shortSkips)
            if (fb.midSkips > 0) entry.put("m", fb.midSkips)
            if (fb.lastPlayedAtMs > 0L) entry.put("t", fb.lastPlayedAtMs)
            if (fb.lastSkippedAtMs > 0L) entry.put("sk", fb.lastSkippedAtMs)
            if (fb.timeSlotMask != 0) entry.put("ts", fb.timeSlotMask)
            tracksObj.put(key, entry)
        }

        return JSONObject()
            .put("backupVersion", BACKUP_VERSION)
            .put("exportedAtUtc", nowUtc.toString())
            .put("settings", settingsObj)
            .put("tracks", tracksObj)
            .toString()
    }

    fun deserialize(rawJson: String): Result<Pair<FmSettings, TasteProfileSnapshot>> = try {
        val root = JSONObject(rawJson)
        val version = root.optInt("backupVersion", 1)
        if (version !in 1..BACKUP_VERSION) {
            Result.failure(IllegalArgumentException("不支持的备份版本：$version"))
        } else {
            val sObj = root.optJSONObject("settings")
            val settings = if (sObj != null) {
                val modeName = sObj.optString("defaultMode", FmMode.DEFAULT.name)
                FmSettings(
                    defaultChannelId = sObj.optString("defaultChannelId", FmChannel.Personal.id).trim()
                        .ifEmpty { FmChannel.Personal.id },
                    defaultMode = FmMode.entries.firstOrNull { it.name.equals(modeName, ignoreCase = true) } ?: FmMode.DEFAULT,
                    acousticIndexEnabled = sObj.optBoolean("acousticIndexEnabled", false),
                    acousticWeight = sObj.optDouble("acousticWeight", 0.25)
                        .let { if (it.isFinite()) it.coerceIn(0.0, 0.7) else 0.25 },
                    onboardingCompleted = sObj.optBoolean("onboardingCompleted", false),
                    mergeSimilarGenres = sObj.optBoolean("mergeSimilarGenres", true),
                    timeOfDayEnabled = sObj.optBoolean("timeOfDayEnabled", true)
                )
            } else {
                FmSettings()
            }

            val tracksObj = root.optJSONObject("tracks")
                ?: return Result.failure(IllegalArgumentException("备份文件缺少曲目记录"))
            val map = LinkedHashMap<String, TrackFeedback>(tracksObj.length())
            for (key in tracksObj.keys()) {
                val e = tracksObj.optJSONObject(key) ?: continue
                val blocked = e.optBoolean("b", false)
                val fb = TrackFeedback(
                    hearted = !blocked && e.optBoolean("h", false),
                    blocked = blocked,
                    completions = e.optInt("c", 0).coerceAtLeast(0),
                    shortSkips = e.optInt("s", 0).coerceAtLeast(0),
                    midSkips = e.optInt("m", 0).coerceAtLeast(0),
                    lastPlayedAtMs = e.optLong("t", 0L).coerceAtLeast(0L),
                    lastSkippedAtMs = e.optLong("sk", 0L).coerceAtLeast(0L),
                    timeSlotMask = e.optInt("ts", 0)
                )
                if (fb != TrackFeedback()) map[key] = fb
            }
            Result.success(settings to TasteProfileSnapshot(map))
        }
    } catch (error: JSONException) {
        Result.failure(error)
    }

    fun exportToFile(
        file: Path,
        settings: FmSettings,
        profile: TasteProfileSnapshot,
        access: JsonFileAccess = NioJsonFileAccess
    ): Result<Unit> = try {
        access.writeAtomic(file, serialize(settings, profile))
        Result.success(Unit)
    } catch (error: IOException) {
        Result.failure(error)
    } catch (error: SecurityException) {
        Result.failure(error)
    }

    fun importFromFile(
        file: Path,
        access: JsonFileAccess = NioJsonFileAccess
    ): Result<Pair<FmSettings, TasteProfileSnapshot>> {
        val text = try {
            access.read(file) ?: return Result.failure(IOException("备份文件不存在或无法读取"))
        } catch (error: IOException) {
            return Result.failure(error)
        } catch (error: SecurityException) {
            return Result.failure(error)
        }
        return deserialize(text)
    }

    fun chooseSavePath(defaultFileName: String = "salt-fm-backup.json"): Path? = try {
        val dialog = FileDialog(null as Frame?, "导出 Salt FM 喜好备份", FileDialog.SAVE).apply {
            file = defaultFileName
            isMultipleMode = false
        }
        val (dir, name) = try {
            dialog.isVisible = true
            dialog.directory to dialog.file
        } finally {
            dialog.dispose()
        }
        if (dir.isNullOrBlank() || name.isNullOrBlank()) null
        else {
            val finalName = if (name.endsWith(".json", ignoreCase = true)) name else "$name.json"
            Path.of(dir, finalName)
        }
    } catch (_: InvalidPathException) {
        null
    } catch (_: Exception) {
        null
    }

    fun chooseOpenPath(): Path? = try {
        val dialog = FileDialog(null as Frame?, "导入 Salt FM 喜好备份", FileDialog.LOAD).apply {
            file = "*.json"
            isMultipleMode = false
        }
        val (dir, name) = try {
            dialog.isVisible = true
            dialog.directory to dialog.file
        } finally {
            dialog.dispose()
        }
        if (dir.isNullOrBlank() || name.isNullOrBlank()) null else Path.of(dir, name)
    } catch (_: InvalidPathException) {
        null
    } catch (_: Exception) {
        null
    }
}
