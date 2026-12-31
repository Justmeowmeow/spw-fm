package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Path

internal data class FmSettings(
    val defaultChannelId: String = FmChannel.Personal.id,
    val defaultMode: FmMode = FmMode.DEFAULT,
    val acousticIndexEnabled: Boolean = false,
    val acousticWeight: Double = 0.25,
    val onboardingCompleted: Boolean = false,
    val mergeSimilarGenres: Boolean = true,
    val timeOfDayEnabled: Boolean = true
) {
    fun resolveChannel(catalog: List<ChannelEntry>): FmChannel = when (defaultChannelId) {
        FmChannel.Personal.id -> FmChannel.Personal
        FmChannel.Heart.id -> FmChannel.Heart
        FmChannel.RecentAdded.id -> FmChannel.RecentAdded
        else -> catalog.firstOrNull { it.channel.id == defaultChannelId }?.channel ?: FmChannel.Personal
    }
}

/** 插件偏好单一数据源：~/.spw-fm/settings.json（v1）。 */
internal class FmSettingsStore(
    path: Path = FmLogExport.defaultDataDir().resolve("settings.json"),
    access: JsonFileAccess = NioJsonFileAccess
) {
    private val document = VersionedJsonDocument(
        path = path,
        maximumVersion = SCHEMA_VERSION,
        access = access,
        prettyPrint = false,
        validShape = { obj -> obj.optInt("schemaVersion", 1) >= 1 }
    )

    fun load(): FmSettings {
        return when (val result = document.load()) {
            JsonLoadResult.Missing -> {
                val defaults = FmSettings()
                try {
                    document.initializeIfMissing(toJson(defaults))
                } catch (error: IOException) {
                    FmLog.warnOnce("settings-init-io", "初始化设置文件失败", error)
                } catch (error: SecurityException) {
                    FmLog.warnOnce("settings-init-sec", "初始化设置文件被拒绝", error)
                }
                defaults
            }
            is JsonLoadResult.Loaded -> fromJson(result.value)
            JsonLoadResult.Corrupt, is JsonLoadResult.IoFailure, is JsonLoadResult.UnsupportedVersion -> FmSettings()
        }
    }

    fun save(settings: FmSettings): Boolean = try {
        document.write(toJson(settings))
    } catch (error: IOException) {
        FmLog.warnOnce("settings-save-io", "保存设置文件失败", error)
        false
    } catch (error: SecurityException) {
        FmLog.warnOnce("settings-save-sec", "保存设置文件被拒绝", error)
        false
    }

    fun warning(): String? = document.warning()

    private fun toJson(settings: FmSettings): JSONObject = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("defaultChannelId", settings.defaultChannelId)
        .put("defaultMode", settings.defaultMode.name)
        .put("acousticIndexEnabled", settings.acousticIndexEnabled)
        .put("acousticWeight", settings.acousticWeight.coerceIn(0.0, 0.7))
        .put("onboardingCompleted", settings.onboardingCompleted)
        .put("mergeSimilarGenres", settings.mergeSimilarGenres)
        .put("timeOfDayEnabled", settings.timeOfDayEnabled)

    private fun fromJson(obj: JSONObject): FmSettings {
        val channelId = obj.optString("defaultChannelId", FmChannel.Personal.id).trim()
            .ifEmpty { FmChannel.Personal.id }
        val modeName = obj.optString("defaultMode", FmMode.DEFAULT.name)
        val mode = FmMode.entries.firstOrNull { it.name.equals(modeName, ignoreCase = true) } ?: FmMode.DEFAULT
        val acousticEnabled = obj.optBoolean("acousticIndexEnabled", false)
        val weight = obj.optDouble("acousticWeight", 0.25)
            .let { if (it.isFinite()) it.coerceIn(0.0, 0.7) else 0.25 }
        val onboardingCompleted = obj.optBoolean("onboardingCompleted", false)
        val mergeSimilarGenres = obj.optBoolean("mergeSimilarGenres", true)
        val timeOfDayEnabled = obj.optBoolean("timeOfDayEnabled", true)
        return FmSettings(
            defaultChannelId = channelId,
            defaultMode = mode,
            acousticIndexEnabled = acousticEnabled,
            acousticWeight = weight,
            onboardingCompleted = onboardingCompleted,
            mergeSimilarGenres = mergeSimilarGenres,
            timeOfDayEnabled = timeOfDayEnabled
        )
    }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}
