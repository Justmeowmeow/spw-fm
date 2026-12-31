package com.spw.fm.engine

import com.spw.fm.store.*

/**
 * 定时停播纯内存状态机（由调用方锁保护，零 IO 与线程操作）。
 */
internal class FmSleepTimer {
    sealed interface EndAction {
        data class PauseNow(val notice: String) : EndAction
        data class DecrementAndAdvance(val remainingTracks: Int) : EndAction
        data object Advance : EndAction
    }

    data class UpdateResult(
        val remainingTracks: Int,
        val notice: String
    )

    var pausedAtEnd: Boolean = false
        private set

    fun setTracks(count: Int): UpdateResult {
        val safe = count.coerceAtLeast(0)
        pausedAtEnd = false
        val msg = if (safe > 0) "已设定：再播 $safe 首后自动暂停" else "已取消定时停播"
        return UpdateResult(remainingTracks = safe, notice = msg)
    }

    fun clearPausedAtEnd() {
        pausedAtEnd = false
    }

    fun reset() {
        pausedAtEnd = false
    }

    fun onTrackEnded(currentRemaining: Int): EndAction = when {
        currentRemaining == 1 -> {
            pausedAtEnd = true
            EndAction.PauseNow("定时停播已生效，已暂停播放")
        }
        currentRemaining > 1 -> EndAction.DecrementAndAdvance(currentRemaining - 1)
        else -> EndAction.Advance
    }
}
