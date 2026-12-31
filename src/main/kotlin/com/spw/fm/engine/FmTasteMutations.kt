package com.spw.fm.engine

import com.spw.fm.store.*

/**
 * 本地口味画像与历史记录纯函数变换集合（零 IO / 零锁 / 零宿主依赖）。
 */
internal object FmTasteMutations {
    data class SkipOutcome(
        val updatedProfile: TasteProfileSnapshot?,
        val markCompleted: Boolean = false
    )

    data class HeartToggleOutcome(
        val profile: TasteProfileSnapshot,
        val heartedNow: Boolean,
        val unblocking: Boolean
    )

    data class BatchRestoreOutcome(
        val profile: TasteProfileSnapshot,
        val restoredCount: Int
    )

    data class HeartImportOutcome(
        val profile: TasteProfileSnapshot,
        val addedCount: Int
    )

    fun applySkipFeedback(
        profile: TasteProfileSnapshot,
        trackKey: String,
        posMs: Long,
        effDur: Long,
        nowMs: Long,
        isRapidSkipBurst: Boolean,
        alreadyMarkedCompleted: Boolean
    ): SkipOutcome {
        val ratio = if (effDur > 0L) posMs.toDouble() / effDur.toDouble() else 0.0
        val prevFb = profile.feedbackFor(trackKey)
        val firstSkipOnTrack = prevFb.shortSkips == 0 && prevFb.midSkips == 0
        return when {
            // 第 1 档：30 秒内或不足 15% —— 明确不想听；连切保护期首次误伤降级为轻度跳过
            posMs < SHORT_SKIP_THRESHOLD_MS || (effDur > 0L && ratio < SHORT_SKIP_RATIO) -> {
                val next = if (isRapidSkipBurst && firstSkipOnTrack) {
                    profile.withUpdated(trackKey) { fb -> fb.copy(midSkips = fb.midSkips + 1, lastSkippedAtMs = nowMs) }
                } else {
                    profile.withUpdated(trackKey) { fb -> fb.copy(shortSkips = fb.shortSkips + 1, lastSkippedAtMs = nowMs) }
                }
                SkipOutcome(next)
            }
            // 第 2 档：30 秒 ~ 50% —— 听了一会儿觉得一般；连切保护期首次跳过按中性处理
            effDur > 0L && ratio < MID_SKIP_RATIO -> {
                val next = if (isRapidSkipBurst && firstSkipOnTrack) {
                    profile.withUpdated(trackKey) { fb -> fb.copy(lastPlayedAtMs = nowMs) }
                } else {
                    profile.withUpdated(trackKey) { fb -> fb.copy(midSkips = fb.midSkips + 1, lastSkippedAtMs = nowMs) }
                }
                SkipOutcome(next)
            }
            // 第 3 档：50% ~ 75% —— 中性换口味，不扣分
            effDur > 0L && ratio < FmPlaybackSyncTracker.COMPLETION_RATIO -> {
                SkipOutcome(profile.withUpdated(trackKey) { fb -> fb.copy(lastPlayedAtMs = nowMs) })
            }
            // 第 4 档：超过 75% —— 基本听完，补记一次完播加分
            !alreadyMarkedCompleted -> {
                SkipOutcome(
                    updatedProfile = profile.withUpdated(trackKey) { fb ->
                        fb.copy(completions = fb.completions + 1, lastPlayedAtMs = nowMs)
                    },
                    markCompleted = true
                )
            }
            else -> SkipOutcome(null)
        }
    }

    fun toggleHeart(profile: TasteProfileSnapshot, trackKey: String, slotBit: Int): HeartToggleOutcome {
        val prevFb = profile.feedbackFor(trackKey)
        val heartedNow = !prevFb.hearted
        val unblocking = heartedNow && prevFb.blocked
        val next = profile.withUpdated(trackKey) { fb ->
            fb.copy(
                hearted = heartedNow,
                blocked = if (unblocking) false else fb.blocked,
                timeSlotMask = if (heartedNow) fb.timeSlotMask or slotBit else fb.timeSlotMask
            )
        }
        return HeartToggleOutcome(next, heartedNow, unblocking)
    }

    fun blockTrack(profile: TasteProfileSnapshot, trackKey: String, nowMs: Long): TasteProfileSnapshot =
        profile.withUpdated(trackKey) { fb ->
            fb.copy(blocked = true, hearted = false, lastPlayedAtMs = nowMs)
        }

    fun restoreBlocked(profile: TasteProfileSnapshot, trackKey: String): TasteProfileSnapshot =
        profile.withUpdated(trackKey) { fb -> fb.copy(blocked = false) }

    fun restoreBlockedBatch(profile: TasteProfileSnapshot, trackKeys: Collection<String>): BatchRestoreOutcome {
        var restored = 0
        val map = LinkedHashMap(profile.byTrackKey)
        for (key in trackKeys) {
            val fb = map[key] ?: continue
            if (fb.blocked) {
                val nextFb = fb.copy(blocked = false)
                if (nextFb == TrackFeedback()) map.remove(key) else map[key] = nextFb
                restored++
            }
        }
        return BatchRestoreOutcome(TasteProfileSnapshot(map), restored)
    }

    fun restoreAllBlocked(profile: TasteProfileSnapshot): BatchRestoreOutcome {
        val count = profile.blockedKeys.size
        if (count == 0) return BatchRestoreOutcome(profile, 0)
        val cleaned = LinkedHashMap<String, TrackFeedback>(profile.byTrackKey.size)
        for ((key, fb) in profile.byTrackKey) {
            val nextFb = if (fb.blocked) fb.copy(blocked = false) else fb
            if (nextFb != TrackFeedback()) cleaned[key] = nextFb
        }
        return BatchRestoreOutcome(TasteProfileSnapshot(cleaned), count)
    }

    fun resetKeepingBlocked(profile: TasteProfileSnapshot): TasteProfileSnapshot {
        val keptBlocked = LinkedHashMap<String, TrackFeedback>()
        for ((key, fb) in profile.byTrackKey) {
            if (fb.blocked) keptBlocked[key] = TrackFeedback(blocked = true)
        }
        return TasteProfileSnapshot(keptBlocked)
    }

    fun importHeartsFromTracks(
        profile: TasteProfileSnapshot,
        candidateTracks: Iterable<FmTrack>
    ): HeartImportOutcome {
        var added = 0
        val map = LinkedHashMap(profile.byTrackKey)
        val blocked = profile.blockedKeys
        for (track in candidateTracks) {
            if (track.trackKey in blocked) continue
            val existing = map[track.trackKey] ?: TrackFeedback()
            if (!existing.hearted) {
                map[track.trackKey] = existing.copy(hearted = true)
                added++
            }
        }
        return HeartImportOutcome(TasteProfileSnapshot(map), added)
    }

    fun buildBlockedTracks(snap: LibrarySnapshot, profile: TasteProfileSnapshot): List<BlockedTrackItem> =
        profile.blockedKeys.map { key ->
            val track = snap.byTrackKey[key]
            if (track != null) {
                val subtitle = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ")
                BlockedTrackItem(key, track.title.ifBlank { "未知曲目" }, subtitle.ifBlank { "本地曲目" })
            } else {
                BlockedTrackItem(key, "已移除曲目", "当前曲库中未找到此文件")
            }
        }

    fun pushHistory(
        current: List<FmHistoryItem>,
        track: FmTrack,
        playedAtMs: Long,
        reason: String?
    ): List<FmHistoryItem> {
        val next = ArrayList<FmHistoryItem>(MAX_HISTORY_ITEMS)
        next += FmHistoryItem(track = track, playedAtMs = playedAtMs, reason = reason)
        for (item in current) {
            if (item.track.trackKey == track.trackKey) continue
            next += item
            if (next.size >= MAX_HISTORY_ITEMS) break
        }
        return next
    }

    const val SHORT_SKIP_THRESHOLD_MS = 30_000L
    const val SHORT_SKIP_RATIO = 0.15
    const val MID_SKIP_RATIO = 0.50
    const val RAPID_SKIP_WINDOW_MS = 25_000L
    const val RAPID_SKIP_BURST_COUNT = 3
    const val MAX_HISTORY_ITEMS = 20
}
