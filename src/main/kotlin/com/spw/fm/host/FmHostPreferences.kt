@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper

/** 仅映射 SPW 宿主 preference_config.json 暴露的两项轻量开关，禁止反向覆盖 ~/.spw-fm/settings.json。 */
internal data class FmHostPreferences(
    val showSidebarEntry: Boolean = true,
    val reduceMotion: Boolean = false
)

internal object FmHostPreferencesReader {
    const val KEY_SHOW_SIDEBAR_ENTRY = "ui.show_sidebar_entry"
    const val KEY_REDUCE_MOTION = "ui.reduce_motion"

    fun read(helper: ConfigHelper): FmHostPreferences {
        val showSidebar = runCatching { helper.get(KEY_SHOW_SIDEBAR_ENTRY, true) }.getOrDefault(true)
        val reduceMotion = runCatching { helper.get(KEY_REDUCE_MOTION, false) }.getOrDefault(false)
        return FmHostPreferences(
            showSidebarEntry = showSidebar,
            reduceMotion = reduceMotion
        )
    }
}
