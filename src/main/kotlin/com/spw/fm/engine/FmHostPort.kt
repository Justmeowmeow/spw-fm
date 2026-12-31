package com.spw.fm.engine

import com.spw.fm.store.*

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** 宿主读取结果严格区分可用与不可用，严禁把读取故障伪装为空队列或暂停态。 */
internal sealed interface HostReadResult<out T> {
    data class Available<T>(val value: T) : HostReadResult<T>
    data class Unavailable(val diagnostic: String) : HostReadResult<Nothing>
}

internal data class FmPlaybackState(
    val isPlaying: Boolean,
    val currentTrackId: String,
    val currentTrackPath: String,
    val positionMs: Long,
    val durationMs: Long,
    val modeName: String,
    val queueSize: Int,
    val currentIndex: Int
)

/** 宿主能力端口：领域与会话层仅依赖此接口，离线测试可注入纯内存假实现。 */
internal interface FmHostPort {
    fun hasLibraryPermission(): Boolean
    fun loadAllTracks(): HostReadResult<List<FmTrack>>
    fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot>
    fun readHostPlaylists(): HostReadResult<List<HostPlaylistSummary>> = HostReadResult.Available(emptyList())
    fun readPlaybackState(): HostReadResult<FmPlaybackState>
    fun playTrack(track: FmTrack): Result<Unit>
    fun controlPlayback(action: String): Result<Unit>
    fun readCoverBytes(trackId: String): ByteArray?
    fun readCoverBytesAsync(trackId: String): CompletionStage<ByteArray?> =
        CompletableFuture.completedFuture(readCoverBytes(trackId))
}
