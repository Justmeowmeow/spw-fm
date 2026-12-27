package com.spw.fm

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Path

internal data class AcousticCacheEntry(
    val fileSizeBytes: Long,
    val lastModifiedMs: Long,
    val vector: AcousticVector?,
    val failed: Boolean = false
)

internal data class AcousticIndexSnapshot(
    val entries: Map<String, AcousticCacheEntry> = emptyMap()
) {
    fun findFresh(
        normalizedPathKey: String,
        fileSize: Long,
        lastModifiedMs: Long
    ): AcousticCacheEntry? {
        val entry = entries[normalizedPathKey] ?: return null
        return if (entry.fileSizeBytes == fileSize && entry.lastModifiedMs == lastModifiedMs) entry else null
    }

    fun vectorFor(normalizedPathKey: String): AcousticVector? =
        entries[normalizedPathKey]?.takeIf { !it.failed }?.vector
}

/** 可选声学特征缓存：~/.spw-fm/acoustic_index.json（v1，紧凑键名）。 */
internal class AcousticIndexStore(
    path: Path = FmLogExport.defaultDataDir().resolve("acoustic_index.json"),
    access: JsonFileAccess = NioJsonFileAccess
) {
    private val document = VersionedJsonDocument(
        path = path,
        maximumVersion = SCHEMA_VERSION,
        access = access,
        prettyPrint = false,
        validShape = { obj -> !obj.has("entries") || obj.optJSONObject("entries") != null }
    )

    fun load(): AcousticIndexSnapshot {
        return when (val result = document.load()) {
            JsonLoadResult.Missing -> AcousticIndexSnapshot()
            is JsonLoadResult.Loaded -> fromJson(result.value)
            JsonLoadResult.Corrupt, is JsonLoadResult.IoFailure, is JsonLoadResult.UnsupportedVersion ->
                AcousticIndexSnapshot()
        }
    }

    fun save(snapshot: AcousticIndexSnapshot): Boolean = try {
        document.write(toJson(snapshot))
    } catch (error: IOException) {
        FmLog.warnOnce("acoustic-save-io", "保存声学缓存失败", error)
        false
    } catch (error: SecurityException) {
        FmLog.warnOnce("acoustic-save-sec", "保存声学缓存被拒绝", error)
        false
    }

    fun warning(): String? = document.warning()

    private fun toJson(snapshot: AcousticIndexSnapshot): JSONObject {
        val entriesObj = JSONObject()
        for ((key, entry) in snapshot.entries) {
            if (key.isBlank()) continue
            val obj = JSONObject()
                .put("sz", entry.fileSizeBytes)
                .put("mt", entry.lastModifiedMs)
            if (entry.failed || entry.vector == null) {
                obj.put("fail", true)
            } else {
                val v = entry.vector
                if (!v.bpm.isFinite() || !v.energy.isFinite() || !v.brightness.isFinite() ||
                    !v.dynamicRange.isFinite() || !v.pulseClarity.isFinite() ||
                    !v.percussiveness.isFinite() || !v.roughness.isFinite()
                ) {
                    continue
                }
                obj.put("bpm", round2(v.bpm))
                    .put("en", round3(v.energy))
                    .put("br", round3(v.brightness))
                    .put("dr", round3(v.dynamicRange))
                    .put("pc", round3(v.pulseClarity))
                    .put("pr", round3(v.percussiveness))
                    .put("rg", round3(v.roughness))
            }
            entriesObj.put(key, obj)
        }
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("algo", ALGO_VERSION)
            .put("entries", entriesObj)
    }

    private fun fromJson(obj: JSONObject): AcousticIndexSnapshot {
        if (obj.optInt("algo", 1) != ALGO_VERSION) {
            return AcousticIndexSnapshot()
        }
        val entriesObj = obj.optJSONObject("entries") ?: return AcousticIndexSnapshot()
        val map = LinkedHashMap<String, AcousticCacheEntry>(entriesObj.length())
        for (key in entriesObj.keys()) {
            if (key.isBlank()) continue
            val item = entriesObj.optJSONObject(key) ?: continue
            val sz = item.optLong("sz", -1L)
            val mt = item.optLong("mt", -1L)
            if (sz < 0L || mt < 0L) continue
            val failed = item.optBoolean("fail", false)
            if (failed) {
                map[key] = AcousticCacheEntry(sz, mt, vector = null, failed = true)
                continue
            }
            val bpm = item.optDouble("bpm", Double.NaN).toFloat()
            val en = item.optDouble("en", Double.NaN).toFloat()
            val br = item.optDouble("br", Double.NaN).toFloat()
            val dr = item.optDouble("dr", Double.NaN).toFloat()
            val pc = item.optDouble("pc", 0.42).toFloat()
            val pr = item.optDouble("pr", 0.38).toFloat()
            val rg = item.optDouble("rg", 0.18).toFloat()
            if (!bpm.isFinite() || !en.isFinite() || !br.isFinite() || !dr.isFinite() ||
                !pc.isFinite() || !pr.isFinite() || !rg.isFinite()
            ) continue
            map[key] = AcousticCacheEntry(
                fileSizeBytes = sz,
                lastModifiedMs = mt,
                vector = AcousticVector(
                    bpm = bpm.coerceIn(StreamingAcousticAnalyzer.MIN_BPM, StreamingAcousticAnalyzer.MAX_BPM),
                    energy = en.coerceIn(0f, 1f),
                    brightness = br.coerceIn(0f, 1f),
                    dynamicRange = dr.coerceIn(0f, 1f),
                    pulseClarity = pc.coerceIn(0f, 1f),
                    percussiveness = pr.coerceIn(0f, 1f),
                    roughness = rg.coerceIn(0f, 1f)
                ),
                failed = false
            )
        }
        return AcousticIndexSnapshot(map)
    }

    private fun round2(value: Float): Double = Math.round(value * 100.0) / 100.0
    private fun round3(value: Float): Double = Math.round(value * 1000.0) / 1000.0

    companion object {
        const val SCHEMA_VERSION = 1
        const val ALGO_VERSION = 5
    }
}
