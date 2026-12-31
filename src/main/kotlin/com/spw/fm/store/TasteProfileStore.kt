package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Path

/** 本地行为画像存储：~/.spw-fm/taste_profile.json（v1）。 */
internal class TasteProfileStore(
    path: Path = FmLogExport.defaultDataDir().resolve("taste_profile.json"),
    access: JsonFileAccess = NioJsonFileAccess
) {
    private val document = VersionedJsonDocument(
        path = path,
        maximumVersion = SCHEMA_VERSION,
        access = access,
        prettyPrint = false,
        validShape = { obj -> !obj.has("tracks") || obj.optJSONObject("tracks") != null }
    )

    fun load(): TasteProfileSnapshot {
        return when (val result = document.load()) {
            JsonLoadResult.Missing -> {
                val empty = TasteProfileSnapshot()
                try {
                    document.initializeIfMissing(toJson(empty))
                } catch (error: IOException) {
                    FmLog.warnOnce("taste-init-io", "初始化行为画像失败", error)
                } catch (error: SecurityException) {
                    FmLog.warnOnce("taste-init-sec", "初始化行为画像被拒绝", error)
                }
                empty
            }
            is JsonLoadResult.Loaded -> fromJson(result.value)
            JsonLoadResult.Corrupt, is JsonLoadResult.IoFailure, is JsonLoadResult.UnsupportedVersion -> TasteProfileSnapshot()
        }
    }

    fun save(profile: TasteProfileSnapshot): Boolean = try {
        document.write(toJson(profile))
    } catch (error: IOException) {
        FmLog.warnOnce("taste-save-io", "保存行为画像失败", error)
        false
    } catch (error: SecurityException) {
        FmLog.warnOnce("taste-save-sec", "保存行为画像被拒绝", error)
        false
    }

    fun warning(): String? = document.warning()

    private fun toJson(profile: TasteProfileSnapshot): JSONObject {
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
            .put("schemaVersion", SCHEMA_VERSION)
            .put("tracks", tracksObj)
    }

    private fun fromJson(obj: JSONObject): TasteProfileSnapshot {
        val tracksObj = obj.optJSONObject("tracks") ?: return TasteProfileSnapshot()
        val map = LinkedHashMap<String, TrackFeedback>(tracksObj.length())
        for (key in tracksObj.keys()) {
            val entry = tracksObj.optJSONObject(key) ?: continue
            val fb = TrackFeedback(
                hearted = entry.optBoolean("h", false),
                blocked = entry.optBoolean("b", false),
                completions = entry.optInt("c", 0).coerceAtLeast(0),
                shortSkips = entry.optInt("s", 0).coerceAtLeast(0),
                midSkips = entry.optInt("m", 0).coerceAtLeast(0),
                lastPlayedAtMs = entry.optLong("t", 0L).coerceAtLeast(0L),
                lastSkippedAtMs = entry.optLong("sk", 0L).coerceAtLeast(0L),
                timeSlotMask = entry.optInt("ts", 0)
            )
            if (fb != TrackFeedback()) {
                map[key] = fb
            }
        }
        return TasteProfileSnapshot(map)
    }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}
