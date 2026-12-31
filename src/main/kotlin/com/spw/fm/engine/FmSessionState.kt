package com.spw.fm.engine

import com.spw.fm.store.*

internal data class TrashUndoEntry(
    val track: FmTrack,
    val wasHearted: Boolean,
    val previousReason: String? = null
)

internal enum class LibraryLoadStatus { IDLE, LOADING, READY, PERMISSION_DENIED, FAILED }

internal data class BlockedTrackItem(
    val trackKey: String,
    val title: String,
    val subtitle: String
)

internal data class FmHistoryItem(
    val track: FmTrack,
    val playedAtMs: Long,
    val reason: String? = null
)

internal data class FmSessionState(
    val loadStatus: LibraryLoadStatus = LibraryLoadStatus.IDLE,
    val activeChannel: FmChannel = FmChannel.Personal,
    val activeMode: FmMode = FmMode.DEFAULT,
    val channels: List<ChannelEntry> = listOf(
        ChannelEntry(FmChannel.Personal, 0),
        ChannelEntry(FmChannel.Heart, 0)
    ),
    val currentTrack: FmTrack? = null,
    val currentReason: String? = null,
    val recentHistory: List<FmHistoryItem> = emptyList(),
    val snoozedArtists: Map<String, String> = emptyMap(),
    val snoozedAlbums: Map<String, String> = emptyMap(),
    val sleepRemainingTracks: Int = 0,
    val hostPlaylists: List<HostPlaylistSummary> = emptyList(),
    val hostFavoriteCount: Int = 0,
    val isRadioActive: Boolean = false,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackUnavailable: Boolean = false,
    val profile: TasteProfileSnapshot = TasteProfileSnapshot(),
    val blockedTracks: List<BlockedTrackItem> = emptyList(),
    val tagCoverage: TagCoverageReport = TagCoverageReport(),
    val lastTrashUndo: TrashUndoEntry? = null,
    val statusNotice: String? = null,
    val noticeSeq: Int = 0
)
