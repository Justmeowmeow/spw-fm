package com.spw.fm.engine

import com.spw.fm.store.*

import java.time.ZoneId
import kotlin.math.abs

/**
 * 电台播放同步与 EOF 自动切歌判定器（纯内存状态机，由调用方锁保护，零 IO/回调/线程操作）。
 * 保留所有防误报护栏：起播宽限期、用户暂停锁定、连续推进自愈、自然播完信号最小存活时长。
 */
internal class FmPlaybackSyncTracker {
    sealed interface PositionDecision {
        data object Ignore : PositionDecision
        data class Emit(val isPlaying: Boolean, val positionMs: Long, val clearUnavailable: Boolean) : PositionDecision
    }

    data class PollEvaluation(
        val effectivePlaying: Boolean,
        val effDur: Long,
        val reachedEnd: Boolean,
        val updatedProfile: TasteProfileSnapshot?,
        val shouldYieldForExternalQueue: Boolean = false
    )

    var advanceInFlight: Boolean = false
    private var maxObservedPositionMs = 0L
    private var completedRecordedForKey: String? = null
    private var playCommittedAtMs = 0L
    private var userRequestedPauseAtMs = 0L
    private var lastPolledPositionMs = -1L
    private var consecutivePositionAdvancePolls = 0

    fun isInStartGrace(nowMs: Long): Boolean =
        playCommittedAtMs > 0L && (nowMs - playCommittedAtMs) in 0L until PLAY_START_GRACE_MS

    fun resetForCommittedTrack(nowMs: Long) {
        advanceInFlight = false
        maxObservedPositionMs = 0L
        completedRecordedForKey = null
        playCommittedAtMs = nowMs
        userRequestedPauseAtMs = 0L
        lastPolledPositionMs = -1L
        consecutivePositionAdvancePolls = 0
    }

    fun resetForAdoptedTrack(initialPosMs: Long) {
        val safePos = initialPosMs.coerceAtLeast(0L)
        advanceInFlight = false
        maxObservedPositionMs = safePos
        completedRecordedForKey = null
        playCommittedAtMs = 0L
        userRequestedPauseAtMs = 0L
        lastPolledPositionMs = safePos
        consecutivePositionAdvancePolls = 0
    }

    fun clear() {
        advanceInFlight = false
        playCommittedAtMs = 0L
        userRequestedPauseAtMs = 0L
        lastPolledPositionMs = -1L
        consecutivePositionAdvancePolls = 0
    }

    fun onUserPlayPauseRequest(targetPlaying: Boolean, nowMs: Long) {
        userRequestedPauseAtMs = if (!targetPlaying) nowMs else 0L
    }

    fun markCompletedIfNeeded(trackKey: String): Boolean {
        if (completedRecordedForKey == trackKey) return false
        completedRecordedForKey = trackKey
        return true
    }

    fun shouldIgnoreHostPause(nowMs: Long): Boolean {
        val inStartGrace = isInStartGrace(nowMs)
        return inStartGrace && maxObservedPositionMs == 0L && userRequestedPauseAtMs < playCommittedAtMs
    }

    fun onHostPlayingResumed() {
        userRequestedPauseAtMs = 0L
    }

    fun shouldCheckEofOnPause(effDur: Long): Boolean =
        effDur > 0L && maxObservedPositionMs >= (effDur - EOF_STOP_MARGIN_MS).coerceAtLeast(effDur / 2L)

    fun shouldIgnoreEarlyEndSignal(nowMs: Long): Boolean =
        playCommittedAtMs > 0L &&
            (nowMs - playCommittedAtMs) in 0L until END_SIGNAL_MIN_AGE_MS &&
            maxObservedPositionMs < END_SIGNAL_MIN_AGE_MS

    fun evaluatePositionUpdate(
        positionMs: Long,
        currentPosMs: Long,
        currentPlaying: Boolean,
        sleepPausedAtEnd: Boolean,
        forceEmit: Boolean
    ): PositionDecision {
        val safePos = positionMs.coerceAtLeast(0L)
        if (safePos > maxObservedPositionMs) {
            maxObservedPositionMs = safePos
        }
        if (forceEmit) {
            lastPolledPositionMs = safePos
            consecutivePositionAdvancePolls = 0
        } else if (safePos > currentPosMs && !currentPlaying && !sleepPausedAtEnd) {
            return PositionDecision.Emit(isPlaying = true, positionMs = safePos, clearUnavailable = true)
        }
        if (!forceEmit && abs(safePos - currentPosMs) < POSITION_EMIT_DELTA_MS) {
            return PositionDecision.Ignore
        }
        return PositionDecision.Emit(isPlaying = currentPlaying, positionMs = safePos, clearUnavailable = false)
    }

    fun evaluatePollSnapshot(
        pb: FmPlaybackState,
        currentTrack: FmTrack,
        wasPlaying: Boolean,
        currentProfile: TasteProfileSnapshot,
        fromEofSignal: Boolean,
        nowMs: Long,
        zoneId: ZoneId
    ): PollEvaluation {
        val effDur = if (pb.durationMs > 0L) pb.durationMs else currentTrack.durationMs
        if (pb.positionMs > maxObservedPositionMs) {
            maxObservedPositionMs = pb.positionMs
        }
        val posDelta = if (lastPolledPositionMs >= 0L) pb.positionMs - lastPolledPositionMs else 0L
        val posAdvancing = posDelta in POSITION_ADVANCE_MIN_DELTA_MS..POSITION_ADVANCE_MAX_DELTA_MS
        lastPolledPositionMs = pb.positionMs
        consecutivePositionAdvancePolls = if (posAdvancing) consecutivePositionAdvancePolls + 1 else 0

        val inStartGrace = isInStartGrace(nowMs)
        val suppressStartupPause = inStartGrace && !pb.isPlaying && pb.positionMs == 0L &&
            maxObservedPositionMs == 0L && userRequestedPauseAtMs < playCommittedAtMs && wasPlaying
        val effectivePlaying = pb.isPlaying ||
            consecutivePositionAdvancePolls >= SELF_HEAL_ADVANCE_POLLS ||
            suppressStartupPause

        val ratio = if (effDur > 0L) maxObservedPositionMs.toDouble() / effDur.toDouble() else 0.0
        val updatedProfile = if (ratio >= COMPLETION_RATIO && completedRecordedForKey != currentTrack.trackKey) {
            completedRecordedForKey = currentTrack.trackKey
            val slotBit = TimeSlot.fromEpochMs(nowMs, zoneId).bit
            currentProfile.withUpdated(currentTrack.trackKey) { fb ->
                fb.copy(
                    completions = fb.completions + 1,
                    lastPlayedAtMs = nowMs,
                    timeSlotMask = fb.timeSlotMask or slotBit
                )
            }
        } else null

        val reachedEnd = if (!advanceInFlight && effDur > 0L) {
            val nearEndThreshold = (effDur - EOF_STOP_MARGIN_MS).coerceAtLeast(effDur / 2L)
            val approachingEnd = effectivePlaying && pb.positionMs >= effDur - END_MARGIN_MS
            val stoppedAtEnd = !effectivePlaying && (wasPlaying || fromEofSignal) &&
                maxObservedPositionMs >= nearEndThreshold &&
                (pb.positionMs >= nearEndThreshold || pb.positionMs <= END_MARGIN_MS)
            val endedBySignal = fromEofSignal && !effectivePlaying &&
                (maxObservedPositionMs >= effDur / 2L ||
                    pb.positionMs >= nearEndThreshold ||
                    pb.positionMs <= END_MARGIN_MS)
            val loopedBackToStart = effectivePlaying && effDur > 10_000L &&
                maxObservedPositionMs >= nearEndThreshold &&
                pb.positionMs <= 2_000L
            approachingEnd || stoppedAtEnd || endedBySignal || loopedBackToStart
        } else false

        return PollEvaluation(
            effectivePlaying = effectivePlaying,
            effDur = effDur,
            reachedEnd = reachedEnd,
            updatedProfile = updatedProfile
        )
    }

    companion object {
        const val COMPLETION_RATIO = 0.75
        const val END_MARGIN_MS = 1_500L
        const val EOF_STOP_MARGIN_MS = 3_500L
        const val PLAY_START_GRACE_MS = 2_500L
        const val END_SIGNAL_MIN_AGE_MS = 2_000L
        const val POSITION_EMIT_DELTA_MS = 250L
        const val POSITION_ADVANCE_MIN_DELTA_MS = 100L
        const val POSITION_ADVANCE_MAX_DELTA_MS = 2_500L
        const val SELF_HEAL_ADVANCE_POLLS = 2
    }
}
