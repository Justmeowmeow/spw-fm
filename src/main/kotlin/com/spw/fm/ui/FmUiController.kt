package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot

/** UI 状态投影控制器；持有私有锁保护状态演进，绝不持锁做 IO 或宿主调用。 */
internal class FmUiController(
    private val onFirstOpen: () -> Unit = {},
    private val sessionProvider: () -> FmSessionCoordinator? = { null },
    private val onAcousticToggle: (Boolean) -> Unit = {},
    private val onAcousticPauseToggle: () -> Unit = {},
    private val onMergeGenresToggle: (Boolean) -> Unit = {},
    private val onTimeOfDayToggle: (Boolean) -> Unit = {},
    private val onExportBackup: () -> Unit = {},
    private val onImportBackup: () -> Unit = {},
    private val onOnboardingCompleted: () -> Unit = {},
    private val onExportLogs: () -> Unit = {},
    internal val artworkLoader: FmArtworkLoader? = null
) {
    private val lock = Any()
    private var disposed = false

    var uiState by mutableStateOf(FmUiState())
        private set

    val isOpen: Boolean get() = uiState.isOpen
    val isRadioActive: Boolean get() = uiState.session.isRadioActive
    val openTriggerSeq: Int get() = uiState.openTriggerSeq
    val showSettingsOverlay: Boolean get() = uiState.showSettingsOverlay
    val showHistoryOverlay: Boolean get() = uiState.showHistoryOverlay
    val showSleepTimerOverlay: Boolean get() = uiState.showSleepTimerOverlay
    val showChannelDrawer: Boolean get() = uiState.showChannelDrawer
    val showOnboarding: Boolean get() = uiState.showOnboarding
    val hasAnyOpenLayer: Boolean
        get() = uiState.isOpen ||
            uiState.showSettingsOverlay ||
            uiState.showHistoryOverlay ||
            uiState.showSleepTimerOverlay ||
            uiState.showChannelDrawer ||
            uiState.showOnboarding
    val hostPreferences: FmHostPreferences get() = uiState.hostPreferences
    val showSidebarEntry: Boolean get() = uiState.hostPreferences.showSidebarEntry

    fun open() {
        val triggerLoad = synchronized(lock) {
            if (disposed) return
            val autoGuide = !uiState.settings.onboardingCompleted && !uiState.showOnboarding && uiState.openTriggerSeq == 0
            uiState = uiState.copy(
                isOpen = true,
                openTriggerSeq = uiState.openTriggerSeq + 1,
                showOnboarding = uiState.showOnboarding || autoGuide
            )
            true
        }
        if (triggerLoad) {
            Snapshot.sendApplyNotifications()
            onFirstOpen()
        }
    }

    fun close() {
        val closed = synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(
                isOpen = false,
                showSettingsOverlay = false,
                showHistoryOverlay = false,
                showSleepTimerOverlay = false,
                showChannelDrawer = false,
                showOnboarding = false
            )
            true
        }
        if (closed) Snapshot.sendApplyNotifications()
    }

    fun openOnboarding() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(
                showOnboarding = true,
                showSettingsOverlay = false,
                showHistoryOverlay = false,
                showSleepTimerOverlay = false,
                showChannelDrawer = false
            )
        }
    }

    fun dismissOnboarding(markCompleted: Boolean) {
        val notify = synchronized(lock) {
            if (disposed) return
            val shouldMark = markCompleted && !uiState.settings.onboardingCompleted
            uiState = uiState.copy(
                showOnboarding = false,
                settings = if (shouldMark) uiState.settings.copy(onboardingCompleted = true) else uiState.settings
            )
            shouldMark
        }
        if (notify) onOnboardingCompleted()
    }

    fun openSettingsOverlay() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(
                showSettingsOverlay = true,
                showHistoryOverlay = false,
                showSleepTimerOverlay = false,
                showChannelDrawer = false,
                showOnboarding = false
            )
        }
    }

    fun closeSettingsOverlay() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(showSettingsOverlay = false)
        }
    }

    fun openHistoryOverlay() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(
                showHistoryOverlay = true,
                showSettingsOverlay = false,
                showSleepTimerOverlay = false,
                showChannelDrawer = false,
                showOnboarding = false
            )
        }
    }

    fun closeHistoryOverlay() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(showHistoryOverlay = false)
        }
    }

    fun openSleepTimerOverlay() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(
                showSleepTimerOverlay = true,
                showSettingsOverlay = false,
                showHistoryOverlay = false,
                showChannelDrawer = false,
                showOnboarding = false
            )
        }
    }

    fun closeSleepTimerOverlay() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(showSleepTimerOverlay = false)
        }
    }

    fun openChannelDrawer() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(
                showChannelDrawer = true,
                showSettingsOverlay = false,
                showHistoryOverlay = false,
                showSleepTimerOverlay = false,
                showOnboarding = false
            )
        }
    }

    fun closeChannelDrawer() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(showChannelDrawer = false)
        }
    }

    fun updateHostPreferences(prefs: FmHostPreferences) {
        val updated = synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(hostPreferences = prefs)
            true
        }
        if (updated) Snapshot.sendApplyNotifications()
    }

    fun updateSettings(settings: FmSettings) {
        val updated = synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(settings = settings)
            true
        }
        if (updated) Snapshot.sendApplyNotifications()
    }

    fun updateStorageWarnings(warnings: List<String>) {
        val updated = synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(storageWarnings = warnings)
            true
        }
        if (updated) Snapshot.sendApplyNotifications()
    }

    fun updateAcousticStatus(status: AcousticIndexStatus) {
        val updated = synchronized(lock) {
            if (disposed) return
            val resetDismiss = status.running && !uiState.acousticStatus.running
            uiState = uiState.copy(
                acousticStatus = status,
                acousticStripDismissed = if (resetDismiss) false else uiState.acousticStripDismissed
            )
            true
        }
        if (updated) Snapshot.sendApplyNotifications()
    }

    fun dismissAcousticStrip() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(acousticStripDismissed = true)
        }
    }

    fun dismissTagHint() {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(tagHintDismissed = true)
        }
    }

    fun applySessionState(sessionState: FmSessionState) {
        val updated = synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(session = sessionState)
            true
        }
        if (updated) {
            Snapshot.sendApplyNotifications()
        }
    }

    fun selectDimension(dim: ChannelDimension) {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(selectedDimension = dim)
        }
    }

    fun tuneChannel(channel: FmChannel) { sessionProvider()?.tuneChannel(channel) }
    fun selectMode(mode: FmMode) { sessionProvider()?.selectMode(mode) }
    fun togglePlayPause() { sessionProvider()?.togglePlayPause() }
    fun skipNext() { sessionProvider()?.skipNext() }
    fun toggleHeart() { sessionProvider()?.toggleHeart() }
    fun trashCurrent() { sessionProvider()?.trashCurrent() }
    fun undoLastTrash() { sessionProvider()?.undoLastTrash() }
    fun restoreBlocked(trackKey: String) { sessionProvider()?.restoreBlocked(trackKey) }
    fun restoreBlockedBatch(trackKeys: Collection<String>) { sessionProvider()?.restoreBlockedBatch(trackKeys) }
    fun restoreAllBlocked() { sessionProvider()?.restoreAllBlocked() }
    fun resetTasteProfile() { sessionProvider()?.resetTasteProfile() }
    fun playFromHistory(trackKey: String) { sessionProvider()?.playFromHistory(trackKey) }
    fun toggleHeartForTrack(trackKey: String) { sessionProvider()?.toggleHeartForTrack(trackKey) }
    fun blockTrack(trackKey: String) { sessionProvider()?.blockTrack(trackKey) }
    fun snoozeCurrentArtist() { sessionProvider()?.snoozeCurrentArtist() }
    fun snoozeCurrentAlbum() { sessionProvider()?.snoozeCurrentAlbum() }
    fun clearSnoozedArtist(key: String) { sessionProvider()?.clearSnoozedArtist(key) }
    fun clearSnoozedAlbum(key: String) { sessionProvider()?.clearSnoozedAlbum(key) }
    fun clearAllSnoozed() { sessionProvider()?.clearAllSnoozed() }
    fun setSleepTimerTracks(count: Int) { sessionProvider()?.setSleepTimerTracks(count) }
    fun importHeartsFromHostFavorites() { sessionProvider()?.importHeartsFromHostFavorites() }
    fun importHeartsFromPlaylist(playlistId: String) { sessionProvider()?.importHeartsFromPlaylist(playlistId) }
    fun refreshLibrary() { sessionProvider()?.refreshLibrary(autoStart = true) }
    fun syncLibraryNow() { sessionProvider()?.refreshLibrarySilent(notifyUser = true) }

    fun setMergeSimilarGenres(enabled: Boolean) {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(settings = uiState.settings.copy(mergeSimilarGenres = enabled))
        }
        onMergeGenresToggle(enabled)
    }

    fun setTimeOfDayEnabled(enabled: Boolean) {
        synchronized(lock) {
            if (disposed) return
            uiState = uiState.copy(settings = uiState.settings.copy(timeOfDayEnabled = enabled))
        }
        onTimeOfDayToggle(enabled)
    }

    fun exportProfileBackup() { onExportBackup() }
    fun importProfileBackup() { onImportBackup() }

    fun setAcousticIndexEnabled(enabled: Boolean) {
        val changed = synchronized(lock) {
            if (disposed) return
            val next = uiState.settings.copy(acousticIndexEnabled = enabled)
            uiState = uiState.copy(
                settings = next,
                acousticStatus = uiState.acousticStatus.copy(enabled = enabled)
            )
            enabled
        }
        onAcousticToggle(changed)
    }

    fun toggleAcousticPause() {
        onAcousticPauseToggle()
    }

    fun exportLogs() {
        onExportLogs()
    }

    fun dispose() {
        synchronized(lock) {
            disposed = true
            uiState = FmUiState()
        }
    }
}
