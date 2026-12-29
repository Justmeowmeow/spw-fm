package com.spw.fm

import kotlin.math.abs
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 纯领域电台会话协调器（零 Compose / 零具体宿主桥接引用）。
 * - 私有锁仅保护内存状态与单调 epoch；所有回调与 IO/宿主调用一律在锁外执行。
 * - 播放状态读取故障（Unavailable）立即暂停推进，绝不猜测默认值或盲目写队列。
 * - 用户切到非电台曲目时自动退出电台会话（isRadioActive = false），绝不干预专辑/歌单播放。
 */
internal class FmSessionCoordinator(
    private val hostPort: FmHostPort,
    private val engine: RecommendationEngine,
    private val engineExecutor: ExecutorService,
    private val auxExecutor: ExecutorService,
    private val scheduler: ScheduledExecutorService? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    initialChannel: FmChannel = FmChannel.Personal,
    initialMode: FmMode = FmMode.DEFAULT,
    initialProfile: TasteProfileSnapshot = TasteProfileSnapshot(),
    private val acousticLookup: (String) -> AcousticVector? = { null },
    private val acousticWeightProvider: () -> Double = { 0.0 },
    private val mergeSimilarGenresProvider: () -> Boolean = { true },
    private val timeOfDayEnabledProvider: () -> Boolean = { true },
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val onStateChanged: (FmSessionState) -> Unit = {},
    private val onProfileChanged: (TasteProfileSnapshot) -> Unit = {},
    private val onChannelOrModeChanged: (FmChannel, FmMode) -> Unit = { _, _ -> },
    private val onSnapshotLoaded: (LibrarySnapshot) -> Unit = {},
    private val onPrefetchTrack: (FmTrack) -> Unit = {}
) {
    private data class PrefetchedNext(
        val channelId: String,
        val mode: FmMode,
        val snapshotRef: LibrarySnapshot,
        val track: FmTrack,
        val reason: String
    )

    private val lock = Any()
    private var closed = false
    private var epoch = 0L
    private var refreshEpoch = 0L
    private var snapshot: LibrarySnapshot = LibrarySnapshot(emptyList())
    private var prefetchedNext: PrefetchedNext? = null
    private var recentTrackKeys = ArrayDeque<String>()
    private var recentSkipTimestamps = ArrayDeque<Long>()
    private var maxObservedPositionMs = 0L
    private var completedRecordedForKey: String? = null
    private var playCommittedAtMs = 0L
    private var userRequestedPauseAtMs = 0L
    private var lastPolledPositionMs = -1L
    private var consecutivePositionAdvancePolls = 0
    private var pollTask: ScheduledFuture<*>? = null
    private var advanceInFlight = false
    private var sleepPausedAtEnd = false
    private var noticeSeq = 0

    private var state = FmSessionState(
        activeChannel = initialChannel,
        activeMode = initialMode,
        profile = initialProfile,
        blockedTracks = buildBlockedTracks(LibrarySnapshot(emptyList()), initialProfile)
    )

    fun currentState(): FmSessionState = synchronized(lock) { state }

    fun ensureLoadedAndStart() {
        val mode = synchronized(lock) {
            if (closed) return
            when (state.loadStatus) {
                LibraryLoadStatus.IDLE, LibraryLoadStatus.PERMISSION_DENIED, LibraryLoadStatus.FAILED -> 1
                LibraryLoadStatus.LOADING -> 0
                LibraryLoadStatus.READY -> {
                    if (!state.isRadioActive && state.currentTrack == null) {
                        1
                    } else if (clock() - snapshot.createdAtMs >= LIBRARY_RESYNC_COOLDOWN_MS) {
                        2
                    } else {
                        0
                    }
                }
            }
        }
        when (mode) {
            1 -> refreshLibrary(autoStart = true, silent = false)
            2 -> refreshLibrary(autoStart = false, silent = true)
        }
    }

    fun refreshLibrarySilent(notifyUser: Boolean = false) {
        refreshLibrary(autoStart = false, silent = true, notifyUser = notifyUser)
    }

    fun refreshLibrary(autoStart: Boolean = false, silent: Boolean = false, notifyUser: Boolean = false) {
        val myRefreshEpoch: Long
        var loadingState: FmSessionState? = null
        synchronized(lock) {
            if (closed) return
            myRefreshEpoch = ++refreshEpoch
            if (!silent) {
                state = state.copy(loadStatus = LibraryLoadStatus.LOADING, statusNotice = null)
                loadingState = state
            }
        }
        loadingState?.let(::emitState)

        submit(engineExecutor, onReject = { if (!silent) emitNotice("任务队列已满，请稍后再试") }) {
            if (!hostPort.hasLibraryPermission()) {
                val next = updateIfRefreshEpoch(myRefreshEpoch) {
                    it.copy(loadStatus = LibraryLoadStatus.PERMISSION_DENIED, isRadioActive = false, isPlaying = false)
                } ?: return@submit
                stopPolling()
                emitState(next)
                return@submit
            }

            val tracksResult = hostPort.loadAllTracks()
            if (tracksResult is HostReadResult.Unavailable) {
                if (!silent) {
                    val next = updateIfRefreshEpoch(myRefreshEpoch) {
                        it.copy(loadStatus = LibraryLoadStatus.FAILED, statusNotice = "无法读取曲库，请稍后重试")
                    } ?: return@submit
                    emitState(next)
                }
                return@submit
            }
            val tracks = (tracksResult as HostReadResult.Available).value
            val behavior = when (val b = hostPort.readListeningBehavior()) {
                is HostReadResult.Available -> b.value
                is HostReadResult.Unavailable -> null
            }
            val playlists = when (val p = hostPort.readHostPlaylists()) {
                is HostReadResult.Available -> p.value
                is HostReadResult.Unavailable -> emptyList()
            }
            val newSnapshot = LibrarySnapshot(
                tracks = tracks,
                behavior = behavior,
                createdAtMs = clock(),
                mergeSimilarGenres = mergeSimilarGenresProvider()
            )
            val favCount = newSnapshot.tracks.count { newSnapshot.behaviorOf(it)?.isFavorite == true }

            var currentRemoved = false
            val readyState = synchronized(lock) {
                if (closed || refreshEpoch != myRefreshEpoch) return@submit
                val oldKeys = snapshot.byTrackKey.keys
                val newAdded = newSnapshot.tracks.count { it.trackKey !in oldKeys }
                snapshot = newSnapshot
                prefetchedNext = null
                val verifiedCurrent = state.currentTrack?.let { newSnapshot.resolveVerified(it.id, it.path) }
                currentRemoved = state.currentTrack != null && verifiedCurrent == null
                if (currentRemoved) {
                    advanceInFlight = false
                }
                val channels = buildCatalog(newSnapshot, state.profile)
                val validChannel = resolveValidChannel(state.activeChannel, channels)
                val notice = if (notifyUser) {
                    if (newAdded > 0) "曲库已刷新，发现 $newAdded 首新歌曲"
                    else "曲库已是最新（共 ${newSnapshot.tracks.size} 首）"
                } else null
                state = state.copy(
                    loadStatus = LibraryLoadStatus.READY,
                    activeChannel = validChannel,
                    channels = channels,
                    currentTrack = verifiedCurrent,
                    currentReason = if (currentRemoved) null else state.currentReason,
                    isRadioActive = if (currentRemoved) false else state.isRadioActive,
                    isPlaying = if (currentRemoved) false else state.isPlaying,
                    hostPlaylists = playlists,
                    hostFavoriteCount = favCount,
                    blockedTracks = buildBlockedTracks(newSnapshot, state.profile),
                    tagCoverage = ChannelCatalog.analyzeTagCoverage(newSnapshot, state.profile),
                    playbackUnavailable = false,
                    statusNotice = notice ?: state.statusNotice,
                    noticeSeq = if (notice != null) ++noticeSeq else state.noticeSeq
                )
                state
            }
            if (currentRemoved) {
                stopPolling()
            }
            emitState(readyState)
            onSnapshotLoaded(newSnapshot)

            if (autoStart && readyState.currentTrack == null) {
                val startEpoch = synchronized(lock) {
                    if (closed) return@submit
                    epoch
                }
                startOrAdoptOnColdOpen(startEpoch, newSnapshot, readyState.activeChannel)
            }
        }
    }

    /**
     * 冷启动打开插件时不盲目抢写宿主歌单：
     * - 宿主已有单曲且属于当前频道 → 无缝接管播放状态，不重新 setPlaybackQueue；
     * - 宿主已有其他歌单或非本频道曲目 → 仅挑选待播预览曲目，保留原歌单；
     * - 宿主队列为空或状态不可用 → 自动选曲起播。
     */
    private fun startOrAdoptOnColdOpen(
        myEpoch: Long,
        snap: LibrarySnapshot,
        channel: FmChannel
    ) {
        val pbResult = hostPort.readPlaybackState()
        if (pbResult is HostReadResult.Available) {
            val pb = pbResult.value
            val hasHostItem = pb.queueSize > 0 && (pb.currentTrackId.isNotBlank() || pb.currentTrackPath.isNotBlank())
            if (hasHostItem) {
                if (pb.queueSize == 1) {
                    val profileSnap = synchronized(lock) { state.profile }
                    val restored = snap.resolveVerified(pb.currentTrackId, pb.currentTrackPath)
                    val moodCalibration = if (channel is FmChannel.Category && channel.dimension == ChannelDimension.MOOD) {
                        ChannelCatalog.computeMoodCalibration(snap, profileSnap, acousticLookup)
                    } else {
                        AcousticMoodCalibration.DEFAULT
                    }
                    if (restored != null && ChannelCatalog.matchesChannel(snap, restored, channel, profileSnap, acousticLookup, moodCalibration)) {
                        val adopted = synchronized(lock) {
                            if (closed || epoch != myEpoch) return
                            advanceInFlight = false
                            prefetchedNext = null
                            val effDur = maxOf(pb.durationMs, restored.durationMs)
                            maxObservedPositionMs = pb.positionMs.coerceAtLeast(0L)
                            completedRecordedForKey = null
                            playCommittedAtMs = 0L
                            userRequestedPauseAtMs = 0L
                            lastPolledPositionMs = pb.positionMs.coerceAtLeast(0L)
                            consecutivePositionAdvancePolls = 0
                            if (recentTrackKeys.lastOrNull() != restored.trackKey) {
                                recentTrackKeys.addLast(restored.trackKey)
                                while (recentTrackKeys.size > MAX_RECENT_KEYS) recentTrackKeys.removeFirst()
                            }
                            val nextHistory = pushHistory(state.recentHistory, restored, clock(), null)
                            state = state.copy(
                                currentTrack = restored,
                                currentReason = null,
                                recentHistory = nextHistory,
                                isRadioActive = true,
                                isPlaying = pb.isPlaying,
                                positionMs = pb.positionMs.coerceAtLeast(0L),
                                durationMs = effDur,
                                playbackUnavailable = false
                            )
                            state
                        }
                        startPollingIfNeeded()
                        emitState(adopted)
                        schedulePrefetch(myEpoch)
                        return
                    }
                }

                // 宿主已有歌单或非当前频道曲目：展示待播预览，绝不覆盖用户正在听的歌单
                val previewPick = synchronized(lock) {
                    if (closed || epoch != myEpoch) return
                    engine.pickNextWithReason(
                        snapshot = snap,
                        channel = channel,
                        mode = state.activeMode,
                        profile = state.profile,
                        recentTrackKeys = recentTrackKeys.toList(),
                        currentTrackKey = null,
                        acousticLookup = acousticLookup,
                        acousticWeight = acousticWeightProvider(),
                        snoozedArtists = state.snoozedArtists.keys,
                        snoozedAlbums = state.snoozedAlbums.keys,
                        timeOfDayEnabled = timeOfDayEnabledProvider()
                    )
                }
                val preview = previewPick?.track
                val previewState = updateIfEpoch(myEpoch) {
                    advanceInFlight = false
                    it.copy(
                        currentTrack = preview,
                        currentReason = previewPick?.reason,
                        isRadioActive = false,
                        isPlaying = false,
                        positionMs = 0L,
                        durationMs = preview?.durationMs ?: 0L,
                        playbackUnavailable = false
                    )
                } ?: return
                emitState(previewState)
                if (preview != null) onPrefetchTrack(preview)
                return
            }
        }
        selectAndPlayNext(myEpoch, reason = null)
    }

    fun tuneChannel(channel: FmChannel) {
        val myEpoch: Long
        val modeSnapshot: FmMode
        val updatedState: FmSessionState
        synchronized(lock) {
            if (closed) return
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            prefetchedNext = null
            modeSnapshot = state.activeMode
            state = state.copy(
                activeChannel = channel,
                playbackUnavailable = false,
                lastTrashUndo = null
            )
            updatedState = state
        }
        onChannelOrModeChanged(channel, modeSnapshot)
        emitState(updatedState)

        submit(engineExecutor, onReject = { emitNotice("切台繁忙，请稍后再试") }) {
            selectAndPlayNext(myEpoch, reason = "已切换至${channel.name}")
        }
    }

    fun selectMode(mode: FmMode) {
        val myEpoch: Long
        val shouldSwitch: Boolean
        val channelSnapshot: FmChannel
        val updatedState: FmSessionState
        synchronized(lock) {
            if (closed) return
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            prefetchedNext = null
            channelSnapshot = state.activeChannel
            shouldSwitch = channelSnapshot == FmChannel.Personal
            state = state.copy(activeMode = mode, playbackUnavailable = false)
            updatedState = state
        }
        onChannelOrModeChanged(channelSnapshot, mode)
        emitState(updatedState)

        if (shouldSwitch) {
            submit(engineExecutor, onReject = { emitNotice("切换模式繁忙，请稍后再试") }) {
                selectAndPlayNext(myEpoch, reason = "已切换为「${mode.label}」模式")
            }
        }
    }

    fun togglePlayPause() {
        val currentTrack: FmTrack?
        val previewReason: String?
        val radioActive: Boolean
        val pausedBySleep: Boolean
        val targetPlaying: Boolean
        val myEpoch: Long
        synchronized(lock) {
            if (closed) return
            currentTrack = state.currentTrack
            previewReason = state.currentReason
            radioActive = state.isRadioActive
            pausedBySleep = sleepPausedAtEnd
            targetPlaying = !state.isPlaying
            myEpoch = epoch
            if (currentTrack != null && radioActive && !pausedBySleep) {
                userRequestedPauseAtMs = if (!targetPlaying) clock() else 0L
            }
        }

        if (pausedBySleep) {
            val nextEpoch = synchronized(lock) {
                if (closed) return
                sleepPausedAtEnd = false
                ++epoch
            }
            submit(engineExecutor, onReject = { emitNotice("任务队列已满") }) {
                selectAndPlayNext(nextEpoch, reason = null)
            }
            return
        }

        if (currentTrack == null || !radioActive) {
            val nextEpoch = synchronized(lock) {
                if (closed) return
                ++epoch
            }
            submit(engineExecutor, onReject = { emitNotice("任务队列已满") }) {
                if (currentTrack != null && !isBlocked(currentTrack.trackKey)) {
                    playAndCommit(nextEpoch, currentTrack, notice = null, reasonLabel = previewReason)
                } else {
                    selectAndPlayNext(nextEpoch, reason = null)
                }
            }
            return
        }

        submit(auxExecutor, onReject = { emitNotice("播控请求过于频繁") }) {
            val result = hostPort.controlPlayback(if (targetPlaying) "play" else "pause")
            if (result.isFailure) {
                FmLog.warn("切换播放状态失败", result.exceptionOrNull())
                emitNotice("播控失败，请检查播放器状态")
                return@submit
            }
            val toggled = updateIfEpoch(myEpoch) { it.copy(isPlaying = targetPlaying) } ?: return@submit
            if (targetPlaying) {
                startPollingIfNeeded()
            }
            emitState(toggled)
        }
    }

    fun skipNext() {
        val myEpoch: Long
        var updatedProfile: TasteProfileSnapshot? = null
        synchronized(lock) {
            if (closed) return
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            val now = clock()
            while (recentSkipTimestamps.isNotEmpty() && now - recentSkipTimestamps.first() > RAPID_SKIP_WINDOW_MS) {
                recentSkipTimestamps.removeFirst()
            }
            val isRapidSkipBurst = recentSkipTimestamps.size >= RAPID_SKIP_BURST_COUNT
            recentSkipTimestamps.addLast(now)

            val prevTrack = state.currentTrack
            if (prevTrack != null) {
                val prevPosMs = state.positionMs.coerceAtLeast(0L)
                val effDur = maxOf(state.durationMs, prevTrack.durationMs)
                val ratio = if (effDur > 0L) prevPosMs.toDouble() / effDur.toDouble() else 0.0
                val prevFb = state.profile.feedbackFor(prevTrack.trackKey)
                val firstSkipOnTrack = prevFb.shortSkips == 0 && prevFb.midSkips == 0

                val nextProfile = when {
                    // 第 1 档：30 秒内或不足 15% —— 明确不想听；连切保护期首次误伤降级为轻度跳过
                    prevPosMs < SHORT_SKIP_THRESHOLD_MS || (effDur > 0L && ratio < SHORT_SKIP_RATIO) -> {
                        if (isRapidSkipBurst && firstSkipOnTrack) {
                            state.profile.withUpdated(prevTrack.trackKey) { fb ->
                                fb.copy(midSkips = fb.midSkips + 1, lastSkippedAtMs = now)
                            }
                        } else {
                            state.profile.withUpdated(prevTrack.trackKey) { fb ->
                                fb.copy(shortSkips = fb.shortSkips + 1, lastSkippedAtMs = now)
                            }
                        }
                    }
                    // 第 2 档：30 秒 ~ 50% —— 听了一会儿觉得一般；连切保护期首次跳过按中性处理
                    effDur > 0L && ratio < MID_SKIP_RATIO -> {
                        if (isRapidSkipBurst && firstSkipOnTrack) {
                            state.profile.withUpdated(prevTrack.trackKey) { fb ->
                                fb.copy(lastPlayedAtMs = now)
                            }
                        } else {
                            state.profile.withUpdated(prevTrack.trackKey) { fb ->
                                fb.copy(midSkips = fb.midSkips + 1, lastSkippedAtMs = now)
                            }
                        }
                    }
                    // 第 3 档：50% ~ 75% —— 中性换口味，不扣分
                    effDur > 0L && ratio < COMPLETION_RATIO -> {
                        state.profile.withUpdated(prevTrack.trackKey) { fb ->
                            fb.copy(lastPlayedAtMs = now)
                        }
                    }
                    // 第 4 档：超过 75% —— 基本听完，补记一次完播加分
                    completedRecordedForKey != prevTrack.trackKey -> {
                        completedRecordedForKey = prevTrack.trackKey
                        state.profile.withUpdated(prevTrack.trackKey) { fb ->
                            fb.copy(completions = fb.completions + 1, lastPlayedAtMs = now)
                        }
                    }
                    else -> null
                }
                if (nextProfile != null) {
                    state = state.copy(profile = nextProfile)
                    updatedProfile = nextProfile
                }
            }
        }
        updatedProfile?.let(onProfileChanged)

        submit(engineExecutor, onReject = { emitNotice("切歌繁忙，请稍后再试") }) {
            selectAndPlayNext(myEpoch, reason = null, fromSkip = true)
        }
    }

    fun toggleHeart() {
        val currentKey = synchronized(lock) { state.currentTrack?.trackKey } ?: return
        toggleHeartForTrack(currentKey)
    }

    fun toggleHeartForTrack(trackKey: String) {
        val newProfile: TasteProfileSnapshot
        val heartedNow: Boolean
        val nextState: FmSessionState
        var needAdvanceEpoch: Long? = null
        var prefetchEpoch: Long? = null

        synchronized(lock) {
            if (closed) return
            val prevFb = state.profile.feedbackFor(trackKey)
            val currentlyHearted = prevFb.hearted
            val wasBlocked = prevFb.blocked
            heartedNow = !currentlyHearted
            val unblocking = heartedNow && wasBlocked
            val slotBit = TimeSlot.fromEpochMs(clock(), zoneId).bit
            newProfile = state.profile.withUpdated(trackKey) { fb ->
                fb.copy(
                    hearted = heartedNow,
                    blocked = if (unblocking) false else fb.blocked,
                    timeSlotMask = if (heartedNow) fb.timeSlotMask or slotBit else fb.timeSlotMask
                )
            }
            val channels = buildCatalog(snapshot, newProfile)
            val leavingHeartChannel = !heartedNow &&
                state.activeChannel == FmChannel.Heart &&
                state.currentTrack?.trackKey == trackKey
            prefetchedNext = null
            if (leavingHeartChannel) {
                needAdvanceEpoch = ++epoch
                advanceInFlight = false
            } else {
                prefetchEpoch = epoch
            }
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = if (unblocking) buildBlockedTracks(snapshot, newProfile) else state.blockedTracks,
                tagCoverage = if (unblocking) ChannelCatalog.analyzeTagCoverage(snapshot, newProfile) else state.tagCoverage,
                lastTrashUndo = if (unblocking) state.lastTrashUndo?.takeIf { it.track.trackKey != trackKey } else state.lastTrashUndo,
                statusNotice = when {
                    unblocking -> "已取消屏蔽并加入红心电台"
                    heartedNow -> "已加入红心电台"
                    else -> "已移出红心电台"
                },
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }

        onProfileChanged(newProfile)
        emitState(nextState)

        val advEpoch = needAdvanceEpoch
        if (advEpoch != null) {
            submit(engineExecutor, onReject = {}) {
                selectAndPlayNext(advEpoch, reason = null)
            }
        } else if (prefetchEpoch != null) {
            schedulePrefetch(prefetchEpoch)
        }
    }

    fun playFromHistory(trackKey: String) {
        val target: FmTrack
        val targetReason: String?
        val myEpoch: Long
        var isBlocked = false
        synchronized(lock) {
            if (closed) return
            val item = state.recentHistory.firstOrNull { it.track.trackKey == trackKey }
            target = item?.track ?: snapshot.byTrackKey[trackKey] ?: return
            if (target.trackKey in state.profile.blockedKeys) {
                isBlocked = true
                targetReason = null
                myEpoch = 0L
            } else {
                targetReason = item?.reason ?: "最近听过"
                myEpoch = ++epoch
                advanceInFlight = false
                sleepPausedAtEnd = false
                prefetchedNext = null
            }
        }
        if (isBlocked) {
            emitNotice("这首歌已在不再播放列表中")
            return
        }
        submit(auxExecutor, onReject = { emitNotice("播控繁忙，请稍后再试") }) {
            playAndCommit(myEpoch, target, notice = null, reasonLabel = targetReason)
        }
    }

    fun blockTrack(trackKey: String) {
        val target = synchronized(lock) {
            if (closed) return
            if (state.currentTrack?.trackKey == trackKey) {
                null
            } else {
                snapshot.byTrackKey[trackKey] ?: state.recentHistory.firstOrNull { it.track.trackKey == trackKey }?.track
            }
        }
        if (target == null) {
            if (synchronized(lock) { state.currentTrack?.trackKey == trackKey }) {
                trashCurrent()
            }
            return
        }
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            if (trackKey in state.profile.blockedKeys) return
            newProfile = state.profile.withUpdated(trackKey) { fb ->
                fb.copy(blocked = true, hearted = false, lastPlayedAtMs = clock())
            }
            if (prefetchedNext?.track?.trackKey == trackKey) prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = buildBlockedTracks(snapshot, newProfile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                statusNotice = "不再播放《${target.title}》",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(newProfile)
        emitState(nextState)
    }

    fun snoozeCurrentArtist() {
        val myEpoch: Long
        val label: String
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            val track = state.currentTrack ?: return
            val artistDisplay = TrackKeyRules.splitArtists(track.artist).firstOrNull()
                ?: TrackKeyRules.splitArtists(track.albumArtist).firstOrNull()
                ?: return
            val key = artistDisplay.lowercase(java.util.Locale.ROOT)
            val updated = LinkedHashMap(state.snoozedArtists).apply { put(key, artistDisplay) }
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            prefetchedNext = null
            label = artistDisplay
            state = state.copy(
                snoozedArtists = updated,
                statusNotice = "今天先不听「$label」",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        emitState(nextState)
        submit(engineExecutor, onReject = {}) {
            selectAndPlayNext(myEpoch, reason = null)
        }
    }

    fun snoozeCurrentAlbum() {
        val myEpoch: Long
        val label: String
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            val track = state.currentTrack ?: return
            val albumDisplay = track.album.trim()
            if (albumDisplay.isEmpty()) return
            val key = TrackKeyRules.normalizeAlbumKey(albumDisplay)
            val updated = LinkedHashMap(state.snoozedAlbums).apply { put(key, albumDisplay) }
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            prefetchedNext = null
            label = albumDisplay
            state = state.copy(
                snoozedAlbums = updated,
                statusNotice = "今天先不听《$label》",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        emitState(nextState)
        submit(engineExecutor, onReject = {}) {
            selectAndPlayNext(myEpoch, reason = null)
        }
    }

    fun clearSnoozedArtist(key: String) {
        val next = synchronized(lock) {
            if (closed || key !in state.snoozedArtists) return
            prefetchedNext = null
            val updated = LinkedHashMap(state.snoozedArtists).apply { remove(key) }
            state = state.copy(snoozedArtists = updated)
            state
        }
        emitState(next)
    }

    fun clearSnoozedAlbum(key: String) {
        val next = synchronized(lock) {
            if (closed || key !in state.snoozedAlbums) return
            prefetchedNext = null
            val updated = LinkedHashMap(state.snoozedAlbums).apply { remove(key) }
            state = state.copy(snoozedAlbums = updated)
            state
        }
        emitState(next)
    }

    fun clearAllSnoozed() {
        val next = synchronized(lock) {
            if (closed || (state.snoozedArtists.isEmpty() && state.snoozedAlbums.isEmpty())) return
            prefetchedNext = null
            state = state.copy(snoozedArtists = emptyMap(), snoozedAlbums = emptyMap())
            state
        }
        emitState(next)
    }

    fun setSleepTimerTracks(count: Int) {
        val safe = count.coerceAtLeast(0)
        val next = synchronized(lock) {
            if (closed) return
            sleepPausedAtEnd = false
            val msg = if (safe > 0) "已设定：再播 $safe 首后自动暂停" else "已取消定时停播"
            state = state.copy(sleepRemainingTracks = safe, statusNotice = msg, noticeSeq = ++noticeSeq)
            state
        }
        emitState(next)
    }

    fun importHeartsFromHostFavorites() {
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        val addedCount: Int
        var startHeartEpoch: Long? = null
        synchronized(lock) {
            if (closed) return
            var added = 0
            val map = LinkedHashMap(state.profile.byTrackKey)
            for (track in snapshot.tracks) {
                if (track.trackKey in state.profile.blockedKeys) continue
                if (snapshot.behaviorOf(track)?.isFavorite != true) continue
                val existing = map[track.trackKey] ?: TrackFeedback()
                if (!existing.hearted) {
                    map[track.trackKey] = existing.copy(hearted = true)
                    added++
                }
            }
            addedCount = added
            newProfile = TasteProfileSnapshot(map)
            prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            if (addedCount > 0 && state.activeChannel == FmChannel.Heart && state.currentTrack == null) {
                startHeartEpoch = ++epoch
                advanceInFlight = false
            }
            val notice = if (addedCount > 0) "已导入 $addedCount 首收藏到红心电台" else "收藏已全部在红心电台中"
            state = state.copy(
                profile = newProfile,
                channels = channels,
                statusNotice = notice,
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        if (addedCount > 0) onProfileChanged(newProfile)
        emitState(nextState)
        val advEpoch = startHeartEpoch
        if (advEpoch != null) {
            submit(engineExecutor, onReject = {}) {
                selectAndPlayNext(advEpoch, reason = null)
            }
        }
    }

    fun importHeartsFromPlaylist(playlistId: String) {
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        val addedCount: Int
        var startHeartEpoch: Long? = null
        synchronized(lock) {
            if (closed) return
            val pl = state.hostPlaylists.firstOrNull { it.id == playlistId } ?: return
            var added = 0
            val map = LinkedHashMap(state.profile.byTrackKey)
            for (tid in pl.trackIds) {
                val track = snapshot.byId[tid] ?: continue
                if (track.trackKey in state.profile.blockedKeys) continue
                val existing = map[track.trackKey] ?: TrackFeedback()
                if (!existing.hearted) {
                    map[track.trackKey] = existing.copy(hearted = true)
                    added++
                }
            }
            addedCount = added
            newProfile = TasteProfileSnapshot(map)
            prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            if (addedCount > 0 && state.activeChannel == FmChannel.Heart && state.currentTrack == null) {
                startHeartEpoch = ++epoch
                advanceInFlight = false
            }
            val notice = if (addedCount > 0) "已从「${pl.title}」导入 $addedCount 首红心" else "「${pl.title}」里的歌曲已在红心电台中"
            state = state.copy(
                profile = newProfile,
                channels = channels,
                statusNotice = notice,
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        if (addedCount > 0) onProfileChanged(newProfile)
        emitState(nextState)
        val advEpoch = startHeartEpoch
        if (advEpoch != null) {
            submit(engineExecutor, onReject = {}) {
                selectAndPlayNext(advEpoch, reason = null)
            }
        }
    }

    fun restoreBlockedBatch(trackKeys: Collection<String>) {
        if (trackKeys.isEmpty()) return
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        val restoredCount: Int
        synchronized(lock) {
            if (closed) return
            var restored = 0
            val map = LinkedHashMap(state.profile.byTrackKey)
            for (key in trackKeys) {
                val fb = map[key] ?: continue
                if (fb.blocked) {
                    val nextFb = fb.copy(blocked = false)
                    if (nextFb == TrackFeedback()) map.remove(key) else map[key] = nextFb
                    restored++
                }
            }
            if (restored == 0) return
            restoredCount = restored
            newProfile = TasteProfileSnapshot(map)
            prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = buildBlockedTracks(snapshot, newProfile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = state.lastTrashUndo?.takeIf { it.track.trackKey !in trackKeys },
                statusNotice = "已恢复所选 $restoredCount 首曲目",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(newProfile)
        emitState(nextState)
    }

    fun applyImportedProfile(profile: TasteProfileSnapshot) {
        val nextState: FmSessionState
        var needSkipEpoch: Long? = null
        synchronized(lock) {
            if (closed) return
            prefetchedNext = null
            val channels = buildCatalog(snapshot, profile)
            val validChannel = resolveValidChannel(state.activeChannel, channels)
            val currentBlocked = state.currentTrack?.let { it.trackKey in profile.blockedKeys } == true
            val leaveHeartEmpty = state.activeChannel == FmChannel.Heart &&
                state.currentTrack?.let { it.trackKey !in profile.heartedKeys } == true
            if (currentBlocked || leaveHeartEmpty) {
                needSkipEpoch = ++epoch
                advanceInFlight = false
                sleepPausedAtEnd = false
            }
            state = state.copy(
                activeChannel = validChannel,
                profile = profile,
                channels = channels,
                blockedTracks = buildBlockedTracks(snapshot, profile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, profile),
                lastTrashUndo = null,
                statusNotice = "已导入喜好备份",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(profile)
        emitState(nextState)
        val advEpoch = needSkipEpoch
        if (advEpoch != null) {
            submit(engineExecutor, onReject = {}) {
                selectAndPlayNext(advEpoch, reason = null)
            }
        }
    }

    fun rebuildChannelsFromAcoustic() {
        val nextState = synchronized(lock) {
            if (closed || snapshot.tracks.isEmpty()) return
            val channels = buildCatalog(snapshot, state.profile)
            val validChannel = resolveValidChannel(state.activeChannel, channels)
            if (channels == state.channels && validChannel == state.activeChannel) return
            prefetchedNext = null
            state = state.copy(activeChannel = validChannel, channels = channels)
            state
        }
        emitState(nextState)
    }

    fun notifyMessage(message: String) {
        emitNotice(message)
    }

    fun trashCurrent() {
        val myEpoch: Long
        val trashed: FmTrack
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            trashed = state.currentTrack ?: return
            val wasHearted = state.profile.feedbackFor(trashed.trackKey).hearted
            newProfile = state.profile.withUpdated(trashed.trackKey) { fb ->
                fb.copy(blocked = true, hearted = false, lastPlayedAtMs = clock())
            }
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            if (prefetchedNext?.track?.trackKey == trashed.trackKey) {
                prefetchedNext = null
            }
            val channels = buildCatalog(snapshot, newProfile)
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = buildBlockedTracks(snapshot, newProfile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = TrashUndoEntry(trashed, wasHearted, state.currentReason),
                statusNotice = "不再播放《${trashed.title}》",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }

        onProfileChanged(newProfile)
        emitState(nextState)

        submit(engineExecutor, onReject = { emitNotice("切歌繁忙，请稍后再试") }) {
            selectAndPlayNext(myEpoch, reason = null)
        }
    }

    fun undoLastTrash() {
        val entry: TrashUndoEntry
        val myEpoch: Long
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            entry = state.lastTrashUndo ?: return
            newProfile = state.profile.withUpdated(entry.track.trackKey) { fb ->
                fb.copy(blocked = false, hearted = entry.wasHearted)
            }
            myEpoch = ++epoch
            advanceInFlight = false
            sleepPausedAtEnd = false
            prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = buildBlockedTracks(snapshot, newProfile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = null,
                statusNotice = "已恢复《${entry.track.title}》",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }

        onProfileChanged(newProfile)
        emitState(nextState)

        submit(auxExecutor, onReject = {}) {
            playAndCommit(myEpoch, entry.track, notice = null, reasonLabel = entry.previousReason)
        }
    }

    fun restoreBlocked(trackKey: String) {
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            newProfile = state.profile.withUpdated(trackKey) { fb -> fb.copy(blocked = false) }
            val channels = buildCatalog(snapshot, newProfile)
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = buildBlockedTracks(snapshot, newProfile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = state.lastTrashUndo?.takeIf { it.track.trackKey != trackKey },
                statusNotice = "已从不再播放列表恢复",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(newProfile)
        emitState(nextState)
    }

    fun restoreAllBlocked() {
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        val count: Int
        synchronized(lock) {
            if (closed) return
            count = state.profile.blockedKeys.size
            if (count == 0) return
            val cleaned = LinkedHashMap<String, TrackFeedback>(state.profile.byTrackKey.size)
            for ((key, fb) in state.profile.byTrackKey) {
                val nextFb = if (fb.blocked) fb.copy(blocked = false) else fb
                if (nextFb != TrackFeedback()) cleaned[key] = nextFb
            }
            newProfile = TasteProfileSnapshot(cleaned)
            prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = emptyList(),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = null,
                statusNotice = "已恢复全部 $count 首曲目",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(newProfile)
        emitState(nextState)
    }

    /** 重置红心、完播与跳过记录，但保留「不再播放」屏蔽列表。 */
    fun resetTasteProfile() {
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        var leaveHeartEpoch: Long? = null
        synchronized(lock) {
            if (closed) return
            val keptBlocked = LinkedHashMap<String, TrackFeedback>()
            for ((key, fb) in state.profile.byTrackKey) {
                if (fb.blocked) keptBlocked[key] = TrackFeedback(blocked = true)
            }
            newProfile = TasteProfileSnapshot(keptBlocked)
            prefetchedNext = null
            val channels = buildCatalog(snapshot, newProfile)
            if (state.activeChannel == FmChannel.Heart) {
                leaveHeartEpoch = ++epoch
                advanceInFlight = false
            }
            state = state.copy(
                profile = newProfile,
                channels = channels,
                statusNotice = "已重置本地喜好记录",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(newProfile)
        emitState(nextState)
        val advEpoch = leaveHeartEpoch
        if (advEpoch != null) {
            submit(engineExecutor, onReject = {}) {
                selectAndPlayNext(advEpoch, reason = null)
            }
        }
    }

    /** 来自宿主官方 PlaybackExtensionPoint 的即时播停通知，零延迟同步播放/暂停按钮。 */
    internal fun onHostIsPlayingChanged(playing: Boolean) {
        val checkEof: Boolean
        val restartPolling: Boolean
        val updated = synchronized(lock) {
            if (closed || !state.isRadioActive || advanceInFlight || sleepPausedAtEnd) return
            if (!playing) {
                val inStartGrace = playCommittedAtMs > 0L && (clock() - playCommittedAtMs) in 0L until PLAY_START_GRACE_MS
                if (inStartGrace && maxObservedPositionMs == 0L && userRequestedPauseAtMs < playCommittedAtMs) {
                    return
                }
            } else {
                userRequestedPauseAtMs = 0L
            }
            val changed = state.isPlaying != playing
            val effDur = maxOf(state.durationMs, state.currentTrack?.durationMs ?: 0L)
            checkEof = changed && !playing && effDur > 0L &&
                maxObservedPositionMs >= (effDur - EOF_STOP_MARGIN_MS).coerceAtLeast(effDur / 2L)
            restartPolling = playing && state.isRadioActive
            if (!changed) {
                null
            } else {
                state = state.copy(isPlaying = playing, playbackUnavailable = false)
                state
            }
        }
        if (restartPolling) {
            startPollingIfNeeded()
        }
        if (updated != null) {
            emitState(updated)
        }
        if (checkEof) {
            submit(auxExecutor, onReject = {}) { pollPlaybackOnce(fromEofSignal = true) }
        }
    }

    /** 来自宿主官方 PlaybackExtensionPoint 的进度/Seek 通知，降低轮询延迟并自愈误报暂停。 */
    internal fun onHostPositionUpdated(positionMs: Long, forceEmit: Boolean) {
        val safePos = positionMs.coerceAtLeast(0L)
        val updated = synchronized(lock) {
            if (closed || !state.isRadioActive || advanceInFlight) return
            if (safePos > maxObservedPositionMs) {
                maxObservedPositionMs = safePos
            }
            if (forceEmit) {
                lastPolledPositionMs = safePos
                consecutivePositionAdvancePolls = 0
            } else if (safePos > state.positionMs && !state.isPlaying && !sleepPausedAtEnd) {
                state = state.copy(isPlaying = true, positionMs = safePos, playbackUnavailable = false)
                return@synchronized state
            }
            if (!forceEmit && abs(safePos - state.positionMs) < POSITION_EMIT_DELTA_MS) {
                return
            }
            state = state.copy(positionMs = safePos)
            state
        }
        emitState(updated)
    }

    /** 来自宿主官方 PlaybackExtensionPoint 的自然播完信号，兜底触发下一首衔接。 */
    internal fun onHostPlaybackEnded() {
        synchronized(lock) {
            if (closed || !state.isRadioActive || advanceInFlight || sleepPausedAtEnd) return
            if (playCommittedAtMs > 0L &&
                (clock() - playCommittedAtMs) in 0L until END_SIGNAL_MIN_AGE_MS &&
                maxObservedPositionMs < END_SIGNAL_MIN_AGE_MS
            ) {
                return
            }
        }
        submit(auxExecutor, onReject = {}) { pollPlaybackOnce(fromEofSignal = true) }
    }

    /** 可供单元测试直接确定性驱动的单次播放状态核验。 */
    internal fun pollPlaybackOnce(fromEofSignal: Boolean = false) {
        val currentTrack: FmTrack
        val myEpoch: Long
        val radioActive: Boolean
        synchronized(lock) {
            if (closed || !state.isRadioActive || advanceInFlight || sleepPausedAtEnd) return
            currentTrack = state.currentTrack ?: return
            myEpoch = epoch
            radioActive = state.isRadioActive
        }
        if (!radioActive) return

        when (val res = hostPort.readPlaybackState()) {
            is HostReadResult.Unavailable -> {
                val updated = updateIfEpoch(myEpoch) {
                    it.copy(playbackUnavailable = true, isPlaying = false)
                } ?: return
                stopPolling()
                emitState(updated)
            }

            is HostReadResult.Available -> {
                val pb = res.value
                val sameTrack = currentTrack.matchesIdentity(pb.currentTrackId, pb.currentTrackPath)
                if (!sameTrack || pb.queueSize > 1) {
                    if (pb.queueSize <= 1) {
                        val inStartGrace = synchronized(lock) {
                            playCommittedAtMs > 0L && (clock() - playCommittedAtMs) in 0L until PLAY_START_GRACE_MS
                        }
                        if (inStartGrace) {
                            return
                        }
                    }
                    // 用户主动切换到其他专辑/歌单（含同曲进入多曲队列）：立即让出播放权，绝不干扰非电台播放
                    val yielded = updateIfEpoch(myEpoch) {
                        it.copy(isRadioActive = false, isPlaying = false, playbackUnavailable = false)
                    } ?: return
                    stopPolling()
                    emitState(yielded)
                    return
                }

                var shouldAdvance = false
                var shouldSleepPause = false
                var profileUpdate: TasteProfileSnapshot? = null
                val progressState = synchronized(lock) {
                    if (closed || epoch != myEpoch || !state.isRadioActive) return
                    val wasPlaying = state.isPlaying
                    val effDur = if (pb.durationMs > 0L) pb.durationMs else currentTrack.durationMs
                    if (pb.positionMs > maxObservedPositionMs) maxObservedPositionMs = pb.positionMs
                    val posDelta = if (lastPolledPositionMs >= 0L) pb.positionMs - lastPolledPositionMs else 0L
                    val posAdvancing = posDelta in 100L..2_500L
                    lastPolledPositionMs = pb.positionMs
                    consecutivePositionAdvancePolls = if (posAdvancing) consecutivePositionAdvancePolls + 1 else 0
                    val inStartGrace = playCommittedAtMs > 0L && (clock() - playCommittedAtMs) in 0L until PLAY_START_GRACE_MS
                    val suppressStartupPause = inStartGrace && !pb.isPlaying && pb.positionMs == 0L &&
                        maxObservedPositionMs == 0L && userRequestedPauseAtMs < playCommittedAtMs && state.isPlaying
                    val effectivePlaying = pb.isPlaying || consecutivePositionAdvancePolls >= 2 || suppressStartupPause
                    val ratio = if (effDur > 0L) maxObservedPositionMs.toDouble() / effDur.toDouble() else 0.0
                    if (ratio >= COMPLETION_RATIO && completedRecordedForKey != currentTrack.trackKey) {
                        completedRecordedForKey = currentTrack.trackKey
                        val slotBit = TimeSlot.fromEpochMs(clock(), zoneId).bit
                        val nextProf = state.profile.withUpdated(currentTrack.trackKey) { fb ->
                            fb.copy(
                                completions = fb.completions + 1,
                                lastPlayedAtMs = clock(),
                                timeSlotMask = fb.timeSlotMask or slotBit
                            )
                        }
                        state = state.copy(profile = nextProf)
                        profileUpdate = nextProf
                    }
                    state = state.copy(
                        isPlaying = effectivePlaying,
                        positionMs = pb.positionMs,
                        durationMs = effDur,
                        playbackUnavailable = false
                    )
                    if (!advanceInFlight && effDur > 0L) {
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
                        if (approachingEnd || stoppedAtEnd || endedBySignal || loopedBackToStart) {
                            when {
                                state.sleepRemainingTracks == 1 -> {
                                    shouldSleepPause = true
                                    sleepPausedAtEnd = true
                                    state = state.copy(
                                        sleepRemainingTracks = 0,
                                        isPlaying = false,
                                        statusNotice = "定时停播已生效，已暂停播放",
                                        noticeSeq = ++noticeSeq
                                    )
                                }
                                state.sleepRemainingTracks > 1 -> {
                                    state = state.copy(sleepRemainingTracks = state.sleepRemainingTracks - 1)
                                    advanceInFlight = true
                                    shouldAdvance = true
                                }
                                else -> {
                                    advanceInFlight = true
                                    shouldAdvance = true
                                }
                            }
                        }
                    }
                    state
                }

                profileUpdate?.let(onProfileChanged)
                emitState(progressState)

                if (shouldSleepPause) {
                    stopPolling()
                    submit(auxExecutor, onReject = {}) {
                        hostPort.controlPlayback("pause")
                    }
                } else if (shouldAdvance) {
                    submit(engineExecutor, onReject = {
                        synchronized(lock) { advanceInFlight = false }
                    }) {
                        selectAndPlayNext(myEpoch, reason = null, autoAdvance = true)
                    }
                }
            }
        }
    }

    fun close() {
        val task: ScheduledFuture<*>?
        synchronized(lock) {
            if (closed) return
            closed = true
            epoch++
            refreshEpoch++
            advanceInFlight = false
            prefetchedNext = null
            playCommittedAtMs = 0L
            userRequestedPauseAtMs = 0L
            lastPolledPositionMs = -1L
            consecutivePositionAdvancePolls = 0
            task = pollTask
            pollTask = null
            state = state.copy(isRadioActive = false, isPlaying = false)
        }
        task?.cancel(false)
    }

    private fun selectAndPlayNext(
        myEpoch: Long,
        reason: String?,
        fromSkip: Boolean = false,
        autoAdvance: Boolean = false
    ) {
        val snap: LibrarySnapshot
        val channel: FmChannel
        val mode: FmMode
        val profile: TasteProfileSnapshot
        val recent: List<String>
        val currentTrackSnapshot: FmTrack?
        val currentKey: String?
        val cachedPick: RecommendationPick?
        val snoozedArtists: Set<String>
        val snoozedAlbums: Set<String>
        synchronized(lock) {
            if (closed || epoch != myEpoch) return
            snap = snapshot
            channel = state.activeChannel
            mode = state.activeMode
            profile = state.profile
            recent = recentTrackKeys.toList()
            currentTrackSnapshot = state.currentTrack
            currentKey = currentTrackSnapshot?.trackKey
            snoozedArtists = state.snoozedArtists.keys
            snoozedAlbums = state.snoozedAlbums.keys
            val pref = prefetchedNext
            cachedPick = if (
                pref != null &&
                pref.channelId == channel.id &&
                pref.mode == mode &&
                pref.snapshotRef === snap &&
                pref.track.trackKey != currentKey &&
                pref.track.trackKey !in profile.blockedKeys &&
                (channel != FmChannel.Heart || pref.track.trackKey in profile.heartedKeys)
            ) {
                prefetchedNext = null
                RecommendationPick(pref.track, pref.reason)
            } else {
                prefetchedNext = null
                null
            }
        }

        val picked = cachedPick ?: engine.pickNextWithReason(
            snapshot = snap,
            channel = channel,
            mode = mode,
            profile = profile,
            recentTrackKeys = recent,
            currentTrackKey = currentKey,
            acousticLookup = acousticLookup,
            acousticWeight = acousticWeightProvider(),
            snoozedArtists = snoozedArtists,
            snoozedAlbums = snoozedAlbums,
            timeOfDayEnabled = timeOfDayEnabledProvider()
        )
        if (picked == null) {
            val emptyState = updateIfEpoch(myEpoch) {
                advanceInFlight = false
                it.copy(
                    currentTrack = null,
                    currentReason = null,
                    isRadioActive = false,
                    isPlaying = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    statusNotice = reason ?: it.statusNotice
                )
            } ?: return
            stopPolling()
            emitState(emptyState)
            return
        }

        playAndCommit(
            myEpoch,
            picked.track,
            notice = reason,
            fromSkip = fromSkip,
            reasonLabel = picked.reason,
            autoAdvance = autoAdvance,
            expectedCurrentTrack = currentTrackSnapshot
        )
    }

    private fun playAndCommit(
        myEpoch: Long,
        track: FmTrack,
        notice: String?,
        fromSkip: Boolean = false,
        reasonLabel: String? = null,
        autoAdvance: Boolean = false,
        expectedCurrentTrack: FmTrack? = null
    ) {
        val valid = synchronized(lock) { !closed && epoch == myEpoch }
        if (!valid) return

        if (autoAdvance) {
            val latestPb = hostPort.readPlaybackState()
            if (latestPb is HostReadResult.Available) {
                val pb = latestPb.value
                val stillOwnTrack = expectedCurrentTrack == null ||
                    expectedCurrentTrack.matchesIdentity(pb.currentTrackId, pb.currentTrackPath)
                if (pb.queueSize > 1 || !stillOwnTrack) {
                    val yielded = updateIfEpoch(myEpoch) {
                        advanceInFlight = false
                        it.copy(isRadioActive = false, isPlaying = false, playbackUnavailable = false)
                    } ?: return
                    stopPolling()
                    emitState(yielded)
                    return
                }
            }
        }

        val playResult = hostPort.playTrack(track)
        if (playResult.isFailure) {
            FmLog.warn("起播电台曲目失败", playResult.exceptionOrNull())
            val failed = updateIfEpoch(myEpoch) {
                advanceInFlight = false
                it.copy(
                    playbackUnavailable = true,
                    isPlaying = false,
                    statusNotice = "播放失败，请检查播放器状态",
                    noticeSeq = ++noticeSeq
                )
            } ?: return
            stopPolling()
            emitState(failed)
            return
        }

        val now = clock()
        val updatedProfile: TasteProfileSnapshot
        val committed = synchronized(lock) {
            if (closed || epoch != myEpoch) return
            advanceInFlight = false
            sleepPausedAtEnd = false
            prefetchedNext = null
            maxObservedPositionMs = 0L
            completedRecordedForKey = null
            playCommittedAtMs = now
            userRequestedPauseAtMs = 0L
            lastPolledPositionMs = -1L
            consecutivePositionAdvancePolls = 0
            if (!fromSkip) {
                recentSkipTimestamps.clear()
            }
            recentTrackKeys.addLast(track.trackKey)
            while (recentTrackKeys.size > MAX_RECENT_KEYS) recentTrackKeys.removeFirst()
            updatedProfile = state.profile.withUpdated(track.trackKey) { fb ->
                fb.copy(lastPlayedAtMs = now)
            }
            state = state.copy(
                currentTrack = track,
                currentReason = reasonLabel,
                recentHistory = pushHistory(state.recentHistory, track, now, reasonLabel),
                isRadioActive = true,
                isPlaying = true,
                positionMs = 0L,
                durationMs = track.durationMs,
                playbackUnavailable = false,
                profile = updatedProfile,
                statusNotice = notice ?: state.statusNotice,
                noticeSeq = if (notice != null) ++noticeSeq else state.noticeSeq
            )
            state
        }

        onProfileChanged(updatedProfile)
        startPollingIfNeeded()
        emitState(committed)
        schedulePrefetch(myEpoch)
    }

    private fun schedulePrefetch(myEpoch: Long) {
        submit(engineExecutor, onReject = {}) {
            val snap: LibrarySnapshot
            val channel: FmChannel
            val mode: FmMode
            val profile: TasteProfileSnapshot
            val recent: List<String>
            val currentKey: String?
            val snoozedArtists: Set<String>
            val snoozedAlbums: Set<String>
            synchronized(lock) {
                if (closed || epoch != myEpoch) return@submit
                snap = snapshot
                channel = state.activeChannel
                mode = state.activeMode
                profile = state.profile
                recent = recentTrackKeys.toList()
                currentKey = state.currentTrack?.trackKey
                snoozedArtists = state.snoozedArtists.keys
                snoozedAlbums = state.snoozedAlbums.keys
            }
            val next = engine.pickNextWithReason(
                snapshot = snap,
                channel = channel,
                mode = mode,
                profile = profile,
                recentTrackKeys = recent,
                currentTrackKey = currentKey,
                acousticLookup = acousticLookup,
                acousticWeight = acousticWeightProvider(),
                snoozedArtists = snoozedArtists,
                snoozedAlbums = snoozedAlbums,
                timeOfDayEnabled = timeOfDayEnabledProvider()
            ) ?: return@submit
            val accepted = synchronized(lock) {
                if (closed || epoch != myEpoch) false
                else {
                    prefetchedNext = PrefetchedNext(channel.id, mode, snap, next.track, next.reason)
                    true
                }
            }
            if (accepted) {
                onPrefetchTrack(next.track)
            }
        }
    }

    private fun startPollingIfNeeded() {
        val sched = scheduler ?: return
        synchronized(lock) {
            if (closed || pollTask != null) return
            pollTask = sched.scheduleWithFixedDelay(
                {
                    try {
                        pollPlaybackOnce()
                    } catch (error: Exception) {
                        FmLog.warnOnce("fm-poll-err", "电台进度同步异常", error)
                    }
                },
                500L,
                500L,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun stopPolling() {
        val task = synchronized(lock) {
            pollTask.also { pollTask = null }
        }
        task?.cancel(false)
    }

    private fun isBlocked(trackKey: String): Boolean =
        synchronized(lock) { trackKey in state.profile.blockedKeys }

    private fun buildCatalog(snap: LibrarySnapshot, profile: TasteProfileSnapshot): List<ChannelEntry> =
        ChannelCatalog.buildCatalog(snap, profile, acousticLookup = acousticLookup)

    private fun pushHistory(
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

    private fun resolveValidChannel(current: FmChannel, catalog: List<ChannelEntry>): FmChannel =
        catalog.firstOrNull { it.channel.id == current.id }?.channel ?: FmChannel.Personal

    private fun buildBlockedTracks(snap: LibrarySnapshot, profile: TasteProfileSnapshot): List<BlockedTrackItem> =
        profile.blockedKeys.map { key ->
            val track = snap.byTrackKey[key]
            if (track != null) {
                val subtitle = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ")
                BlockedTrackItem(key, track.title.ifBlank { "未知曲目" }, subtitle.ifBlank { "本地曲目" })
            } else {
                BlockedTrackItem(key, "已移除曲目", "当前曲库中未找到此文件")
            }
        }

    private fun updateIfEpoch(expectedEpoch: Long, transform: (FmSessionState) -> FmSessionState): FmSessionState? =
        synchronized(lock) {
            if (closed || epoch != expectedEpoch) return null
            state = transform(state)
            state
        }

    private fun updateIfRefreshEpoch(
        expectedRefreshEpoch: Long,
        transform: (FmSessionState) -> FmSessionState
    ): FmSessionState? = synchronized(lock) {
        if (closed || refreshEpoch != expectedRefreshEpoch) return null
        state = transform(state)
        state
    }

    private fun emitNotice(message: String) {
        val next = synchronized(lock) {
            if (closed) return
            state = state.copy(statusNotice = message, noticeSeq = ++noticeSeq)
            state
        }
        emitState(next)
    }

    private fun emitState(next: FmSessionState) {
        onStateChanged(next)
    }

    private fun submit(executor: ExecutorService, onReject: () -> Unit, block: () -> Unit) {
        try {
            executor.execute(block)
        } catch (_: RejectedExecutionException) {
            onReject()
        }
    }

    companion object {
        const val SHORT_SKIP_THRESHOLD_MS = 30_000L
        const val SHORT_SKIP_RATIO = 0.15
        const val MID_SKIP_RATIO = 0.50
        const val COMPLETION_RATIO = 0.75
        const val RAPID_SKIP_WINDOW_MS = 25_000L
        const val RAPID_SKIP_BURST_COUNT = 3
        const val END_MARGIN_MS = 1_500L
        const val EOF_STOP_MARGIN_MS = 3_500L
        const val PLAY_START_GRACE_MS = 2_500L
        const val END_SIGNAL_MIN_AGE_MS = 2_000L
        const val MAX_RECENT_KEYS = 32
        const val MAX_HISTORY_ITEMS = 20
        const val LIBRARY_RESYNC_COOLDOWN_MS = 15_000L
        const val POSITION_EMIT_DELTA_MS = 250L
    }
}
