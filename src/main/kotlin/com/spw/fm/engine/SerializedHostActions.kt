package com.spw.fm.engine

import com.spw.fm.store.*

import java.util.concurrent.CompletionStage

/**
 * 显式实现 [FmHostPort]：所有宿主写操作严格串行，只读操作可并发；
 * 禁止使用 Kotlin 接口委托（by），确保新增写方法必须显式决定是否串行化。
 */
internal class SerializedHostActions(
    private val delegate: FmHostPort
) : FmHostPort {
    private val writeLock = Any()

    override fun hasLibraryPermission(): Boolean = delegate.hasLibraryPermission()

    override fun loadAllTracks(): HostReadResult<List<FmTrack>> = delegate.loadAllTracks()

    override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> = delegate.readListeningBehavior()

    override fun readPlaybackState(): HostReadResult<FmPlaybackState> = delegate.readPlaybackState()

    override fun readCoverBytes(trackId: String): ByteArray? = delegate.readCoverBytes(trackId)

    override fun readCoverBytesAsync(trackId: String): CompletionStage<ByteArray?> =
        delegate.readCoverBytesAsync(trackId)

    override fun playTrack(track: FmTrack): Result<Unit> = synchronized(writeLock) {
        delegate.playTrack(track)
    }

    override fun controlPlayback(action: String): Result<Unit> = synchronized(writeLock) {
        delegate.controlPlayback(action)
    }
}
