package com.spw.fm

/** 纯内存 UI 状态快照（不依赖 Compose 或宿主类型）。 */
internal data class FmUiState(
    val isOpen: Boolean = false,
    val openTriggerSeq: Int = 0,
    val showSettingsOverlay: Boolean = false,
    val showHistoryOverlay: Boolean = false,
    val showSleepTimerOverlay: Boolean = false,
    val showChannelDrawer: Boolean = false,
    val showOnboarding: Boolean = false,
    val acousticStripDismissed: Boolean = false,
    val tagHintDismissed: Boolean = false,
    val hostPreferences: FmHostPreferences = FmHostPreferences(),
    val selectedDimension: ChannelDimension = ChannelDimension.ALL,
    val settings: FmSettings = FmSettings(),
    val acousticStatus: AcousticIndexStatus = AcousticIndexStatus(),
    val storageWarnings: List<String> = emptyList(),
    val session: FmSessionState = FmSessionState()
)
