package com.spw.fm.engine

import com.spw.fm.store.*

import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 纯领域电台会话协调器（零 Compose / 零具体宿主桥接引用）。
 * - 私有锁仅保护内存状态与单调 epoch；所有回调与 IO/宿主调用一律在锁外执行。
 * - 播放同步与 EOF 判定委托 [FmPlaybackSyncTracker]，定时停播委托 [FmSleepTimer]，
 *   画像与历史变换委托 [FmTasteMutations]。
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
    private val syncTracker = FmPlaybackSyncTracker()
    private val sleepTimer = FmSleepTimer()
    private var closed = false
    private var epoch = 0L
    private var refreshEpoch = 0L
    private var snapshot: LibrarySnapshot = LibrarySnapshot(emptyList())
    private var prefetchedNext: PrefetchedNext? = null
    private var recentTrackKeys = ArrayDeque<String>()
    private var recentSkipTimestamps = ArrayDeque<Long>()
    private var pollTask: ScheduledFuture<*>? = null
    private var noticeSeq = 0

    private var state = FmSessionState(
        activeChannel = initialChannel,
        activeMode = initialMode,
        profile = initialProfile,
        blockedTracks = FmTasteMutations.buildBlockedTracks(LibrarySnapshot(emptyList()), initialProfile)
    )

    fun currentState(): FmSessionState = synchronized(lock) { state }

    fun ensureLoadedAndStart() {
        val mode = synchronized(lock) {
            if (closed) return
            when (state.loadStatus) {
                LibraryLoadStatus.IDLE, LibraryLoadStatus.PERMISSION_DENIED, LibraryLoadStatus.FAILED -> 1
                LibraryLoadStatus.LOADING -> 0
                LibraryLoadStatus.READY -> {
                    if (!state.isRadioActive && state.currentTrack == null) 1
                    else if (clock() - snapshot.createdAtMs >= LIBRARY_RESYNC_COOLDOWN_MS) 2
                    else 0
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
            val behavior = (hostPort.readListeningBehavior() as? HostReadResult.Available)?.value
            val playlists = (hostPort.readHostPlaylists() as? HostReadResult.Available)?.value.orEmpty()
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
                    syncTracker.advanceInFlight = false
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
                    blockedTracks = FmTasteMutations.buildBlockedTracks(newSnapshot, state.profile),
                    tagCoverage = ChannelCatalog.analyzeTagCoverage(newSnapshot, state.profile),
                    playbackUnavailable = false,
                    statusNotice = notice ?: state.statusNotice,
                    noticeSeq = if (notice != null) ++noticeSeq else state.noticeSeq
                )
                state
            }
            if (currentRemoved) stopPolling()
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

    /** 冷启动打开时不盲目覆盖宿主歌单：单曲匹配则接管，其他歌单仅展示预览。 */
    private fun startOrAdoptOnColdOpen(myEpoch: Long, snap: LibrarySnapshot, channel: FmChannel) {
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
                            prefetchedNext = null
                            val effDur = maxOf(pb.durationMs, restored.durationMs)
                            syncTracker.resetForAdoptedTrack(pb.positionMs)
                            if (recentTrackKeys.lastOrNull() != restored.trackKey) {
                                recentTrackKeys.addLast(restored.trackKey)
                                while (recentTrackKeys.size > MAX_RECENT_KEYS) recentTrackKeys.removeFirst()
                            }
                            state = state.copy(
                                currentTrack = restored,
                                currentReason = null,
                                recentHistory = FmTasteMutations.pushHistory(state.recentHistory, restored, clock(), null),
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

                val previewPick = synchronized(lock) {
                    if (closed || epoch != myEpoch) return
                    pickNextInternal(snap, channel, state.activeMode, state.profile, currentKey = null)
                }
                val preview = previewPick?.track
                val previewState = updateIfEpoch(myEpoch) {
                    syncTracker.advanceInFlight = false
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
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
            prefetchedNext = null
            modeSnapshot = state.activeMode
            state = state.copy(activeChannel = channel, playbackUnavailable = false, lastTrashUndo = null)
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
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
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
            pausedBySleep = sleepTimer.pausedAtEnd
            targetPlaying = !state.isPlaying
            myEpoch = epoch
            if (currentTrack != null && radioActive && !pausedBySleep) {
                syncTracker.onUserPlayPauseRequest(targetPlaying, clock())
            }
        }

        if (pausedBySleep) {
            val nextEpoch = synchronized(lock) {
                if (closed) return
                sleepTimer.clearPausedAtEnd()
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
            if (targetPlaying) startPollingIfNeeded()
            emitState(toggled)
        }
    }

    fun skipNext() {
        val myEpoch: Long
        var updatedProfile: TasteProfileSnapshot? = null
        synchronized(lock) {
            if (closed) return
            myEpoch = ++epoch
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
            val now = clock()
            while (recentSkipTimestamps.isNotEmpty() && now - recentSkipTimestamps.first() > RAPID_SKIP_WINDOW_MS) {
                recentSkipTimestamps.removeFirst()
            }
            val isRapidSkipBurst = recentSkipTimestamps.size >= RAPID_SKIP_BURST_COUNT
            recentSkipTimestamps.addLast(now)

            val prevTrack = state.currentTrack
            if (prevTrack != null) {
                val effDur = maxOf(state.durationMs, prevTrack.durationMs)
                val outcome = FmTasteMutations.applySkipFeedback(
                    profile = state.profile,
                    trackKey = prevTrack.trackKey,
                    posMs = state.positionMs.coerceAtLeast(0L),
                    effDur = effDur,
                    nowMs = now,
                    isRapidSkipBurst = isRapidSkipBurst,
                    alreadyMarkedCompleted = false
                )
                if (outcome.markCompleted && !syncTracker.markCompletedIfNeeded(prevTrack.trackKey)) {
                    // Already recorded completion during playback polling
                } else if (outcome.updatedProfile != null) {
                    state = state.copy(profile = outcome.updatedProfile)
                    updatedProfile = outcome.updatedProfile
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
        val nextState: FmSessionState
        var needAdvanceEpoch: Long? = null
        var prefetchEpoch: Long? = null
        synchronized(lock) {
            if (closed) return
            val slotBit = TimeSlot.fromEpochMs(clock(), zoneId).bit
            val outcome = FmTasteMutations.toggleHeart(state.profile, trackKey, slotBit)
            newProfile = outcome.profile
            val channels = buildCatalog(snapshot, newProfile)
            val leavingHeartChannel = !outcome.heartedNow &&
                state.activeChannel == FmChannel.Heart &&
                state.currentTrack?.trackKey == trackKey
            prefetchedNext = null
            if (leavingHeartChannel) {
                needAdvanceEpoch = ++epoch
                syncTracker.advanceInFlight = false
            } else {
                prefetchEpoch = epoch
            }
            state = state.copy(
                profile = newProfile,
                channels = channels,
                blockedTracks = if (outcome.unblocking) FmTasteMutations.buildBlockedTracks(snapshot, newProfile) else state.blockedTracks,
                tagCoverage = if (outcome.unblocking) ChannelCatalog.analyzeTagCoverage(snapshot, newProfile) else state.tagCoverage,
                lastTrashUndo = if (outcome.unblocking) state.lastTrashUndo?.takeIf { it.track.trackKey != trackKey } else state.lastTrashUndo,
                statusNotice = when {
                    outcome.unblocking -> "已取消屏蔽并加入红心电台"
                    outcome.heartedNow -> "已加入红心电台"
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
            submit(engineExecutor, onReject = {}) { selectAndPlayNext(advEpoch, reason = null) }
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
                syncTracker.advanceInFlight = false
                sleepTimer.clearPausedAtEnd()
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
            if (state.currentTrack?.trackKey == trackKey) null
            else snapshot.byTrackKey[trackKey] ?: state.recentHistory.firstOrNull { it.track.trackKey == trackKey }?.track
        }
        if (target == null) {
            if (synchronized(lock) { state.currentTrack?.trackKey == trackKey }) trashCurrent()
            return
        }
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed || trackKey in state.profile.blockedKeys) return
            newProfile = FmTasteMutations.blockTrack(state.profile, trackKey, clock())
            if (prefetchedNext?.track?.trackKey == trackKey) prefetchedNext = null
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                blockedTracks = FmTasteMutations.buildBlockedTracks(snapshot, newProfile),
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
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
            prefetchedNext = null
            state = state.copy(snoozedArtists = updated, statusNotice = "今天先不听「$artistDisplay」", noticeSeq = ++noticeSeq)
            nextState = state
        }
        emitState(nextState)
        submit(engineExecutor, onReject = {}) { selectAndPlayNext(myEpoch, reason = null) }
    }

    fun snoozeCurrentAlbum() {
        val myEpoch: Long
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            val track = state.currentTrack ?: return
            val albumDisplay = track.album.trim()
            if (albumDisplay.isEmpty()) return
            val key = TrackKeyRules.normalizeAlbumKey(albumDisplay)
            val updated = LinkedHashMap(state.snoozedAlbums).apply { put(key, albumDisplay) }
            myEpoch = ++epoch
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
            prefetchedNext = null
            state = state.copy(snoozedAlbums = updated, statusNotice = "今天先不听《$albumDisplay》", noticeSeq = ++noticeSeq)
            nextState = state
        }
        emitState(nextState)
        submit(engineExecutor, onReject = {}) { selectAndPlayNext(myEpoch, reason = null) }
    }

    fun clearSnoozedArtist(key: String) {
        val next = synchronized(lock) {
            if (closed || key !in state.snoozedArtists) return
            prefetchedNext = null
            state = state.copy(snoozedArtists = LinkedHashMap(state.snoozedArtists).apply { remove(key) })
            state
        }
        emitState(next)
    }

    fun clearSnoozedAlbum(key: String) {
        val next = synchronized(lock) {
            if (closed || key !in state.snoozedAlbums) return
            prefetchedNext = null
            state = state.copy(snoozedAlbums = LinkedHashMap(state.snoozedAlbums).apply { remove(key) })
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
        val next = synchronized(lock) {
            if (closed) return
            val update = sleepTimer.setTracks(count)
            state = state.copy(sleepRemainingTracks = update.remainingTracks, statusNotice = update.notice, noticeSeq = ++noticeSeq)
            state
        }
        emitState(next)
    }

    fun importHeartsFromHostFavorites() {
        importHeartsWith(
            candidatesProvider = { snap, _ -> snap.tracks.filter { snap.behaviorOf(it)?.isFavorite == true } },
            noticeBuilder = { added, _ -> if (added > 0) "已导入 $added 首收藏到红心电台" else "收藏已全部在红心电台中" }
        )
    }

    fun importHeartsFromPlaylist(playlistId: String) {
        importHeartsWith(
            candidatesProvider = { snap, currentState ->
                val pl = currentState.hostPlaylists.firstOrNull { it.id == playlistId } ?: return@importHeartsWith null
                pl.trackIds.mapNotNull { snap.byId[it] }
            },
            noticeBuilder = { added, currentState ->
                val title = currentState.hostPlaylists.firstOrNull { it.id == playlistId }?.title.orEmpty()
                if (added > 0) "已从「$title」导入 $added 首红心" else "「$title」里的歌曲已在红心电台中"
            }
        )
    }

    private fun importHeartsWith(
        candidatesProvider: (LibrarySnapshot, FmSessionState) -> List<FmTrack>?,
        noticeBuilder: (Int, FmSessionState) -> String
    ) {
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        val addedCount: Int
        var startHeartEpoch: Long? = null
        synchronized(lock) {
            if (closed) return
            val candidates = candidatesProvider(snapshot, state) ?: return
            val outcome = FmTasteMutations.importHeartsFromTracks(state.profile, candidates)
            addedCount = outcome.addedCount
            newProfile = outcome.profile
            prefetchedNext = null
            if (addedCount > 0 && state.activeChannel == FmChannel.Heart && state.currentTrack == null) {
                startHeartEpoch = ++epoch
                syncTracker.advanceInFlight = false
            }
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                statusNotice = noticeBuilder(addedCount, state),
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        if (addedCount > 0) onProfileChanged(newProfile)
        emitState(nextState)
        startHeartEpoch?.let { advEpoch ->
            submit(engineExecutor, onReject = {}) { selectAndPlayNext(advEpoch, reason = null) }
        }
    }

    fun restoreBlockedBatch(trackKeys: Collection<String>) {
        if (trackKeys.isEmpty()) return
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            val outcome = FmTasteMutations.restoreBlockedBatch(state.profile, trackKeys)
            if (outcome.restoredCount == 0) return
            newProfile = outcome.profile
            prefetchedNext = null
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                blockedTracks = FmTasteMutations.buildBlockedTracks(snapshot, newProfile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = state.lastTrashUndo?.takeIf { it.track.trackKey !in trackKeys },
                statusNotice = "已恢复所选 ${outcome.restoredCount} 首曲目",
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
                syncTracker.advanceInFlight = false
                sleepTimer.clearPausedAtEnd()
            }
            state = state.copy(
                activeChannel = validChannel,
                profile = profile,
                channels = channels,
                blockedTracks = FmTasteMutations.buildBlockedTracks(snapshot, profile),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, profile),
                lastTrashUndo = null,
                statusNotice = "已导入喜好备份",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(profile)
        emitState(nextState)
        needSkipEpoch?.let { advEpoch ->
            submit(engineExecutor, onReject = {}) { selectAndPlayNext(advEpoch, reason = null) }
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

    fun notifyMessage(message: String) = emitNotice(message)

    fun trashCurrent() {
        val myEpoch: Long
        val newProfile: TasteProfileSnapshot
        val nextState: FmSessionState
        synchronized(lock) {
            if (closed) return
            val trashed = state.currentTrack ?: return
            val wasHearted = state.profile.feedbackFor(trashed.trackKey).hearted
            newProfile = FmTasteMutations.blockTrack(state.profile, trashed.trackKey, clock())
            myEpoch = ++epoch
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
            if (prefetchedNext?.track?.trackKey == trashed.trackKey) prefetchedNext = null
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                blockedTracks = FmTasteMutations.buildBlockedTracks(snapshot, newProfile),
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
            syncTracker.advanceInFlight = false
            sleepTimer.clearPausedAtEnd()
            prefetchedNext = null
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                blockedTracks = FmTasteMutations.buildBlockedTracks(snapshot, newProfile),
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
            newProfile = FmTasteMutations.restoreBlocked(state.profile, trackKey)
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                blockedTracks = FmTasteMutations.buildBlockedTracks(snapshot, newProfile),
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
        synchronized(lock) {
            if (closed) return
            val outcome = FmTasteMutations.restoreAllBlocked(state.profile)
            if (outcome.restoredCount == 0) return
            newProfile = outcome.profile
            prefetchedNext = null
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                blockedTracks = emptyList(),
                tagCoverage = ChannelCatalog.analyzeTagCoverage(snapshot, newProfile),
                lastTrashUndo = null,
                statusNotice = "已恢复全部 ${outcome.restoredCount} 首曲目",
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
            newProfile = FmTasteMutations.resetKeepingBlocked(state.profile)
            prefetchedNext = null
            if (state.activeChannel == FmChannel.Heart) {
                leaveHeartEpoch = ++epoch
                syncTracker.advanceInFlight = false
            }
            state = state.copy(
                profile = newProfile,
                channels = buildCatalog(snapshot, newProfile),
                statusNotice = "已重置本地喜好记录",
                noticeSeq = ++noticeSeq
            )
            nextState = state
        }
        onProfileChanged(newProfile)
        emitState(nextState)
        leaveHeartEpoch?.let { advEpoch ->
            submit(engineExecutor, onReject = {}) { selectAndPlayNext(advEpoch, reason = null) }
        }
    }

    internal fun onHostIsPlayingChanged(playing: Boolean) {
        val checkEof: Boolean
        val restartPolling: Boolean
        val updated = synchronized(lock) {
            if (closed || !state.isRadioActive || syncTracker.advanceInFlight || sleepTimer.pausedAtEnd) return
            if (!playing) {
                if (syncTracker.shouldIgnoreHostPause(clock())) return
            } else {
                syncTracker.onHostPlayingResumed()
            }
            val changed = state.isPlaying != playing
            val effDur = maxOf(state.durationMs, state.currentTrack?.durationMs ?: 0L)
            checkEof = changed && !playing && syncTracker.shouldCheckEofOnPause(effDur)
            restartPolling = playing && state.isRadioActive
            if (!changed) null
            else {
                state = state.copy(isPlaying = playing, playbackUnavailable = false)
                state
            }
        }
        if (restartPolling) startPollingIfNeeded()
        if (updated != null) emitState(updated)
        if (checkEof) {
            submit(auxExecutor, onReject = {}) { pollPlaybackOnce(fromEofSignal = true) }
        }
    }

    internal fun onHostPositionUpdated(positionMs: Long, forceEmit: Boolean) {
        val updated = synchronized(lock) {
            if (closed || !state.isRadioActive || syncTracker.advanceInFlight) return
            when (val decision = syncTracker.evaluatePositionUpdate(
                positionMs = positionMs,
                currentPosMs = state.positionMs,
                currentPlaying = state.isPlaying,
                sleepPausedAtEnd = sleepTimer.pausedAtEnd,
                forceEmit = forceEmit
            )) {
                FmPlaybackSyncTracker.PositionDecision.Ignore -> return
                is FmPlaybackSyncTracker.PositionDecision.Emit -> {
                    state = state.copy(
                        isPlaying = decision.isPlaying,
                        positionMs = decision.positionMs,
                        playbackUnavailable = if (decision.clearUnavailable) false else state.playbackUnavailable
                    )
                    state
                }
            }
        }
        emitState(updated)
    }

    internal fun onHostPlaybackEnded() {
        synchronized(lock) {
            if (closed || !state.isRadioActive || syncTracker.advanceInFlight || sleepTimer.pausedAtEnd) return
            if (syncTracker.shouldIgnoreEarlyEndSignal(clock())) return
        }
        submit(auxExecutor, onReject = {}) { pollPlaybackOnce(fromEofSignal = true) }
    }

    internal fun pollPlaybackOnce(fromEofSignal: Boolean = false) {
        val currentTrack: FmTrack
        val myEpoch: Long
        synchronized(lock) {
            if (closed || !state.isRadioActive || syncTracker.advanceInFlight || sleepTimer.pausedAtEnd) return
            currentTrack = state.currentTrack ?: return
            myEpoch = epoch
        }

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
                        val inStartGrace = synchronized(lock) { syncTracker.isInStartGrace(clock()) }
                        if (inStartGrace) return
                    }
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
                    val eval = syncTracker.evaluatePollSnapshot(
                        pb = pb,
                        currentTrack = currentTrack,
                        wasPlaying = state.isPlaying,
                        currentProfile = state.profile,
                        fromEofSignal = fromEofSignal,
                        nowMs = clock(),
                        zoneId = zoneId
                    )
                    if (eval.updatedProfile != null) {
                        state = state.copy(profile = eval.updatedProfile)
                        profileUpdate = eval.updatedProfile
                    }
                    state = state.copy(
                        isPlaying = eval.effectivePlaying,
                        positionMs = pb.positionMs,
                        durationMs = eval.effDur,
                        playbackUnavailable = false
                    )
                    if (eval.reachedEnd) {
                        when (val action = sleepTimer.onTrackEnded(state.sleepRemainingTracks)) {
                            is FmSleepTimer.EndAction.PauseNow -> {
                                shouldSleepPause = true
                                state = state.copy(
                                    sleepRemainingTracks = 0,
                                    isPlaying = false,
                                    statusNotice = action.notice,
                                    noticeSeq = ++noticeSeq
                                )
                            }
                            is FmSleepTimer.EndAction.DecrementAndAdvance -> {
                                state = state.copy(sleepRemainingTracks = action.remainingTracks)
                                syncTracker.advanceInFlight = true
                                shouldAdvance = true
                            }
                            FmSleepTimer.EndAction.Advance -> {
                                syncTracker.advanceInFlight = true
                                shouldAdvance = true
                            }
                        }
                    }
                    state
                }

                profileUpdate?.let(onProfileChanged)
                emitState(progressState)

                if (shouldSleepPause) {
                    stopPolling()
                    submit(auxExecutor, onReject = {}) { hostPort.controlPlayback("pause") }
                } else if (shouldAdvance) {
                    submit(engineExecutor, onReject = {
                        synchronized(lock) { syncTracker.advanceInFlight = false }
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
            syncTracker.clear()
            sleepTimer.reset()
            prefetchedNext = null
            task = pollTask
            pollTask = null
            state = state.copy(isRadioActive = false, isPlaying = false)
        }
        task?.cancel(false)
    }

    private fun pickNextInternal(
        snap: LibrarySnapshot,
        channel: FmChannel,
        mode: FmMode,
        profile: TasteProfileSnapshot,
        currentKey: String?
    ): RecommendationPick? = engine.pickNextWithReason(
        snapshot = snap,
        channel = channel,
        mode = mode,
        profile = profile,
        recentTrackKeys = recentTrackKeys.toList(),
        currentTrackKey = currentKey,
        acousticLookup = acousticLookup,
        acousticWeight = acousticWeightProvider(),
        snoozedArtists = state.snoozedArtists.keys,
        snoozedAlbums = state.snoozedAlbums.keys,
        timeOfDayEnabled = timeOfDayEnabledProvider()
    )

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
                syncTracker.advanceInFlight = false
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
            myEpoch = myEpoch,
            track = picked.track,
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
        if (!synchronized(lock) { !closed && epoch == myEpoch }) return

        if (autoAdvance) {
            val latestPb = hostPort.readPlaybackState()
            if (latestPb is HostReadResult.Available) {
                val pb = latestPb.value
                val stillOwnTrack = expectedCurrentTrack == null ||
                    expectedCurrentTrack.matchesIdentity(pb.currentTrackId, pb.currentTrackPath)
                if (pb.queueSize > 1 || !stillOwnTrack) {
                    val yielded = updateIfEpoch(myEpoch) {
                        syncTracker.advanceInFlight = false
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
                syncTracker.advanceInFlight = false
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
            syncTracker.resetForCommittedTrack(now)
            sleepTimer.clearPausedAtEnd()
            prefetchedNext = null
            if (!fromSkip) recentSkipTimestamps.clear()
            recentTrackKeys.addLast(track.trackKey)
            while (recentTrackKeys.size > MAX_RECENT_KEYS) recentTrackKeys.removeFirst()
            updatedProfile = state.profile.withUpdated(track.trackKey) { fb -> fb.copy(lastPlayedAtMs = now) }
            state = state.copy(
                currentTrack = track,
                currentReason = reasonLabel,
                recentHistory = FmTasteMutations.pushHistory(state.recentHistory, track, now, reasonLabel),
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
            if (accepted) onPrefetchTrack(next.track)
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
        val task = synchronized(lock) { pollTask.also { pollTask = null } }
        task?.cancel(false)
    }

    private fun isBlocked(trackKey: String): Boolean =
        synchronized(lock) { trackKey in state.profile.blockedKeys }

    private fun buildCatalog(snap: LibrarySnapshot, profile: TasteProfileSnapshot): List<ChannelEntry> =
        ChannelCatalog.buildCatalog(snap, profile, acousticLookup = acousticLookup)

    private fun resolveValidChannel(current: FmChannel, catalog: List<ChannelEntry>): FmChannel =
        catalog.firstOrNull { it.channel.id == current.id }?.channel ?: FmChannel.Personal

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

    private fun emitState(next: FmSessionState) = onStateChanged(next)

    private fun submit(executor: ExecutorService, onReject: () -> Unit, block: () -> Unit) {
        try {
            executor.execute(block)
        } catch (_: RejectedExecutionException) {
            onReject()
        }
    }

    companion object {
        const val SHORT_SKIP_THRESHOLD_MS = FmTasteMutations.SHORT_SKIP_THRESHOLD_MS
        const val SHORT_SKIP_RATIO = FmTasteMutations.SHORT_SKIP_RATIO
        const val MID_SKIP_RATIO = FmTasteMutations.MID_SKIP_RATIO
        const val COMPLETION_RATIO = FmPlaybackSyncTracker.COMPLETION_RATIO
        const val RAPID_SKIP_WINDOW_MS = FmTasteMutations.RAPID_SKIP_WINDOW_MS
        const val RAPID_SKIP_BURST_COUNT = FmTasteMutations.RAPID_SKIP_BURST_COUNT
        const val END_MARGIN_MS = FmPlaybackSyncTracker.END_MARGIN_MS
        const val EOF_STOP_MARGIN_MS = FmPlaybackSyncTracker.EOF_STOP_MARGIN_MS
        const val PLAY_START_GRACE_MS = FmPlaybackSyncTracker.PLAY_START_GRACE_MS
        const val END_SIGNAL_MIN_AGE_MS = FmPlaybackSyncTracker.END_SIGNAL_MIN_AGE_MS
        const val MAX_RECENT_KEYS = 32
        const val MAX_HISTORY_ITEMS = FmTasteMutations.MAX_HISTORY_ITEMS
        const val LIBRARY_RESYNC_COOLDOWN_MS = 15_000L
        const val POSITION_EMIT_DELTA_MS = FmPlaybackSyncTracker.POSITION_EMIT_DELTA_MS
    }
}
