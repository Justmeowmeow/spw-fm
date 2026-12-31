package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

private fun MediaItem.toFmTrack(): FmTrack = FmTrack(
    id = id,
    title = title,
    artist = artist,
    album = album,
    albumArtist = albumArtist,
    path = path,
    year = year,
    genre = genre,
    durationMs = duration.coerceAtLeast(0L)
)

/** 根装配侧宿主端口实现；写操作经 [SerializedHostActions] 严格串行化。 */
internal fun createSpwHostPort(): FmHostPort {
    val raw = object : FmHostPort {
        override fun hasLibraryPermission(): Boolean =
            WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)

        override fun loadAllTracks(): HostReadResult<List<FmTrack>> {
            if (!hasLibraryPermission()) {
                return HostReadResult.Unavailable("PluginPermissionDenied")
            }
            return try {
                val items = WorkshopApi.library.getAllTracks()
                    .toCompletableFuture()
                    .get(30, TimeUnit.SECONDS)
                HostReadResult.Available(items.map { it.toFmTrack() })
            } catch (error: Exception) {
                val cause = (error as? CompletionException)?.cause ?: error.cause ?: error
                if (error is InterruptedException || cause is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                FmLog.warn("读取曲库失败", cause)
                HostReadResult.Unavailable(cause.javaClass.simpleName)
            } catch (error: LinkageError) {
                FmLog.warn("读取曲库接口不兼容", error)
                HostReadResult.Unavailable(error.javaClass.simpleName)
            }
        }

        override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
            SpwHostDataBridge.readListeningBehavior()

        override fun readHostPlaylists(): HostReadResult<List<HostPlaylistSummary>> =
            SpwHostDataBridge.readPlaylists()

        override fun readPlaybackState(): HostReadResult<FmPlaybackState> =
            SpwPlaybackQueueBridge.readPlaybackState(
                isPlayingProvider = { WorkshopApi.playback.isPlaying() },
                durationMsProvider = { WorkshopApi.playback.getCurrentMediaItem()?.duration ?: 0L },
                fallbackTrackProvider = {
                    WorkshopApi.playback.getCurrentMediaItem()?.let { it.id to it.path }
                }
            )

        override fun playTrack(track: FmTrack): Result<Unit> =
            SpwPlaybackQueueBridge.playSingleTrack(track)

        override fun controlPlayback(action: String): Result<Unit> =
            SpwPlaybackQueueBridge.controlPlayback(action)

        override fun readCoverBytes(trackId: String): ByteArray? =
            try {
                readCoverBytesAsync(trackId)
                    .toCompletableFuture()
                    .get(8, TimeUnit.SECONDS)
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                FmLog.warnOnce("fm-cover-read", "读取宿主封面失败", error)
                null
            }

        override fun readCoverBytesAsync(trackId: String): CompletionStage<ByteArray?> =
            try {
                WorkshopApi.library.getCoverById(trackId)
            } catch (error: Exception) {
                FmLog.warnOnce("fm-cover-read-async", "发起宿主封面读取失败", error)
                CompletableFuture.completedFuture(null)
            } catch (error: LinkageError) {
                FmLog.warnOnce("fm-cover-link", "宿主封面接口不兼容", error)
                CompletableFuture.completedFuture(null)
            }
    }
    return SerializedHostActions(raw)
}
