package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class DirectExecutorService : AbstractExecutorService() {
    @Volatile private var terminated = false
    override fun shutdown() { terminated = true }
    override fun shutdownNow(): MutableList<Runnable> { terminated = true; return mutableListOf() }
    override fun isShutdown(): Boolean = terminated
    override fun isTerminated(): Boolean = terminated
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    override fun execute(command: Runnable) { if (!terminated) command.run() }
}

private class FakeHostPort(
    private val tracks: List<FmTrack>,
    var permitted: Boolean = true,
    var playbackStateResult: HostReadResult<FmPlaybackState> = HostReadResult.Unavailable("NotPlaying")
) : FmHostPort {
    val played = mutableListOf<FmTrack>()
    val actions = mutableListOf<String>()
    override fun hasLibraryPermission(): Boolean = permitted
    override fun loadAllTracks(): HostReadResult<List<FmTrack>> =
        if (permitted) HostReadResult.Available(tracks) else HostReadResult.Unavailable("Denied")
    override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
        HostReadResult.Available(HostBehaviorSnapshot(emptyMap(), emptyMap(), false))
    override fun readPlaybackState(): HostReadResult<FmPlaybackState> = playbackStateResult
    override fun playTrack(track: FmTrack): Result<Unit> {
        played += track
        playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, track.id, track.path, 0L, track.durationMs, "Circle", 1, 0)
        )
        return Result.success(Unit)
    }
    override fun controlPlayback(action: String): Result<Unit> {
        actions += action
        return Result.success(Unit)
    }
    override fun readCoverBytes(trackId: String): ByteArray? = null
}

class FmSessionCoordinatorTest {
    private val tracks = (1..12).map { i ->
        FmTrack("t$i", "曲目 $i", "歌手 $i", "专辑 $i", "歌手 $i", "D:/Music/t$i.flac", 2015, "流行", 200_000L)
    }

    private fun newCoordinator(host: FakeHostPort): Pair<FmSessionCoordinator, MutableList<TasteProfileSnapshot>> {
        val profileChanges = mutableListOf<TasteProfileSnapshot>()
        val direct = DirectExecutorService()
        val coordinator = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(42)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L },
            onProfileChanged = { profileChanges += it }
        )
        return coordinator to profileChanges
    }

    @Test
    fun `permission denied never writes host queue`() {
        val host = FakeHostPort(tracks, permitted = false)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        assertEquals(LibraryLoadStatus.PERMISSION_DENIED, coord.currentState().loadStatus)
        assertTrue(host.played.isEmpty())
    }

    @Test
    fun `unavailable playback state pauses auto-advance without writing queue`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val playedCountAfterStart = host.played.size
        assertEquals(1, playedCountAfterStart)

        host.playbackStateResult = HostReadResult.Unavailable("ReflectiveOperationException")
        coord.pollPlaybackOnce()
        assertTrue(coord.currentState().playbackUnavailable)
        assertFalse(coord.currentState().isPlaying)
        assertEquals(playedCountAfterStart, host.played.size)
    }

    @Test
    fun `external track change yields radio session without interrupting user`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        assertTrue(coord.currentState().isRadioActive)

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, "other_id", "D:/Other/album.flac", 10_000L, 200_000L, "Circle", 10, 0)
        )
        coord.pollPlaybackOnce()
        assertFalse(coord.currentState().isRadioActive)
        assertEquals(1, host.played.size)
    }

    @Test
    fun `heart trash undo and restore maintain accurate profile and channels`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        coord.toggleHeart()
        assertTrue(coord.currentState().profile.feedbackFor(first.trackKey).hearted)
        assertEquals(1, coord.currentState().channels.first { it.channel == FmChannel.Heart }.playableCount)

        coord.trashCurrent()
        val afterTrash = coord.currentState()
        assertTrue(afterTrash.profile.feedbackFor(first.trackKey).blocked)
        assertFalse(afterTrash.profile.feedbackFor(first.trackKey).hearted)
        assertNotEquals(first.trackKey, afterTrash.currentTrack?.trackKey)
        assertNotNull(afterTrash.lastTrashUndo)

        coord.undoLastTrash()
        assertFalse(coord.currentState().profile.feedbackFor(first.trackKey).blocked)
        assertTrue(coord.currentState().profile.feedbackFor(first.trackKey).hearted)
        assertEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `skip under 30s records short skip and advances track`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        coord.skipNext()
        assertEquals(1, coord.currentState().profile.feedbackFor(first.trackKey).shortSkips)
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `reaching track end records completion and advances to next track`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, 199_000L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertEquals(1, coord.currentState().profile.feedbackFor(first.trackKey).completions)
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
        assertEquals(2, host.played.size)
    }

    @Test
    fun `restoreBlocked removes track from blockedTracks and notifies profile listener`() {
        val host = FakeHostPort(tracks)
        val (coord, profileChanges) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        coord.trashCurrent()
        assertEquals(1, coord.currentState().blockedTracks.size)
        assertEquals(first.trackKey, coord.currentState().blockedTracks[0].trackKey)

        val before = profileChanges.size
        coord.restoreBlocked(first.trackKey)
        assertTrue(coord.currentState().blockedTracks.isEmpty())
        assertFalse(coord.currentState().profile.feedbackFor(first.trackKey).blocked)
        assertTrue(profileChanges.size > before)
    }

    @Test
    fun `hydrates initial channel mode profile and notifies channel or mode changes`() {
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val channelEvents = mutableListOf<Pair<FmChannel, FmMode>>()
        val initProfile = TasteProfileSnapshot()
            .withUpdated(tracks[0].trackKey) { it.copy(hearted = true) }
            .withUpdated(tracks[1].trackKey) { it.copy(blocked = true) }
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(9)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L },
            initialChannel = FmChannel.Heart,
            initialMode = FmMode.EXPLORE,
            initialProfile = initProfile,
            onChannelOrModeChanged = { ch, m -> channelEvents += ch to m }
        )
        coord.ensureLoadedAndStart()
        assertEquals(FmChannel.Heart, coord.currentState().activeChannel)
        assertEquals(FmMode.EXPLORE, coord.currentState().activeMode)
        assertEquals(tracks[0].trackKey, coord.currentState().currentTrack?.trackKey)
        assertEquals(1, coord.currentState().blockedTracks.size)

        coord.tuneChannel(FmChannel.Personal)
        coord.selectMode(FmMode.FAMILIAR)
        assertEquals(FmChannel.Personal to FmMode.EXPLORE, channelEvents[0])
        assertEquals(FmChannel.Personal to FmMode.FAMILIAR, channelEvents[1])
    }

    @Test
    fun `stopping at end of track between poll ticks advances to next track`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, 197_500L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertEquals(1, host.played.size)

        // SPW finished the 1-track queue and transitioned to paused at EOF before the next poll
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 200_000L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertEquals(2, host.played.size)
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `repeat one wrap back to start after reaching near end advances to next track`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, 197_500L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertEquals(1, host.played.size)

        // RepeatOne looped back to 0:00 while still playing
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, 500L, 200_000L, "RepeatOne", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertEquals(2, host.played.size)
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `manual pause mid-track does not falsely advance`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, 100_000L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 100_000L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertEquals(1, host.played.size)
        assertFalse(coord.currentState().isPlaying)
        assertEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `prefetch runs after play, skip consumes it, and tune invalidates stale prefetch`() {
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val prefetched = mutableListOf<FmTrack>()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(42)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L },
            onPrefetchTrack = { prefetched += it }
        )

        coord.ensureLoadedAndStart()
        assertEquals(1, prefetched.size)
        val expectedNext = prefetched[0]

        coord.skipNext()
        assertEquals(expectedNext.trackKey, coord.currentState().currentTrack?.trackKey)
        assertEquals(2, prefetched.size)

        // Switching to Heart channel (empty) invalidates the stale personal prefetch
        coord.tuneChannel(FmChannel.Heart)
        assertEquals(null, coord.currentState().currentTrack)
    }

    @Test
    fun `restoreAllBlocked clears blocks and resetTasteProfile keeps blocked list`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        coord.toggleHeart()
        assertEquals(1, coord.currentState().profile.heartedKeys.size)

        coord.trashCurrent()
        assertEquals(1, coord.currentState().blockedTracks.size)

        // Heart the new track, then reset taste -> heart cleared, block kept
        coord.toggleHeart()
        assertEquals(1, coord.currentState().profile.heartedKeys.size)
        coord.resetTasteProfile()
        assertTrue(coord.currentState().profile.heartedKeys.isEmpty())
        assertEquals(1, coord.currentState().blockedTracks.size)

        coord.restoreAllBlocked()
        assertTrue(coord.currentState().blockedTracks.isEmpty())
        assertFalse(coord.currentState().profile.feedbackFor(first.trackKey).blocked)
    }

    @Test
    fun `cold open with existing multi-track host queue shows preview without overwriting queue`() {
        val host = FakeHostPort(
            tracks = tracks,
            playbackStateResult = HostReadResult.Available(
                FmPlaybackState(true, "playlist_song", "D:/Other/playlist.flac", 45_000L, 220_000L, "Circle", 25, 3)
            )
        )
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        assertTrue(host.played.isEmpty(), "Must not overwrite an existing host playlist on cold open")
        assertNotNull(coord.currentState().currentTrack)
        assertFalse(coord.currentState().isRadioActive)
        assertFalse(coord.currentState().isPlaying)
    }

    @Test
    fun `cold open adopts existing single-track FM item matching active channel without re-queueing`() {
        val target = tracks[4]
        val host = FakeHostPort(
            tracks = tracks,
            playbackStateResult = HostReadResult.Available(
                FmPlaybackState(true, target.id, target.path, 32_000L, target.durationMs, "Circle", 1, 0)
            )
        )
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        assertTrue(host.played.isEmpty(), "Should adopt matching single-track queue without calling playTrack")
        assertEquals(target.trackKey, coord.currentState().currentTrack?.trackKey)
        assertTrue(coord.currentState().isRadioActive)
        assertTrue(coord.currentState().isPlaying)
        assertEquals(32_000L, coord.currentState().positionMs)
    }

    @Test
    fun `onHostIsPlayingChanged and onHostPositionUpdated sync radio state immediately`() {
        var now = 1_000_000L
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { now }, random = Random(42)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { now }
        )
        coord.ensureLoadedAndStart()
        assertTrue(coord.currentState().isPlaying)

        now += 3_000L
        coord.onHostIsPlayingChanged(false)
        assertFalse(coord.currentState().isPlaying)
        coord.onHostIsPlayingChanged(true)
        assertTrue(coord.currentState().isPlaying)

        coord.onHostPositionUpdated(15_000L, forceEmit = false)
        assertEquals(15_000L, coord.currentState().positionMs)
        coord.onHostPositionUpdated(15_100L, forceEmit = false)
        assertEquals(15_000L, coord.currentState().positionMs)
        coord.onHostPositionUpdated(15_100L, forceEmit = true)
        assertEquals(15_100L, coord.currentState().positionMs)
    }

    @Test
    fun `refreshLibrarySilent picks up newly added tracks without interrupting playback`() {
        val mutableTracks = tracks.toMutableList()
        val host = object : FmHostPort {
            override fun hasLibraryPermission(): Boolean = true
            override fun loadAllTracks(): HostReadResult<List<FmTrack>> = HostReadResult.Available(mutableTracks.toList())
            override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
                HostReadResult.Available(HostBehaviorSnapshot(emptyMap(), emptyMap(), false))
            override fun readPlaybackState(): HostReadResult<FmPlaybackState> = HostReadResult.Unavailable("None")
            override fun playTrack(track: FmTrack): Result<Unit> = Result.success(Unit)
            override fun controlPlayback(action: String): Result<Unit> = Result.success(Unit)
            override fun readCoverBytes(trackId: String): ByteArray? = null
        }
        val loadedSnapshots = mutableListOf<LibrarySnapshot>()
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(7)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L },
            onSnapshotLoaded = { loadedSnapshots += it }
        )
        coord.ensureLoadedAndStart()
        val playing = coord.currentState().currentTrack
        assertNotNull(playing)
        assertEquals(1, loadedSnapshots.size)

        mutableTracks += FmTrack("t13", "新歌", "歌手 13", "专辑 13", "歌手 13", "D:/Music/t13.flac", 2025, "流行", 190_000L)
        coord.refreshLibrarySilent(notifyUser = true)
        assertEquals(2, loadedSnapshots.size)
        assertEquals(13, loadedSnapshots.last().tracks.size)
        assertEquals(playing.trackKey, coord.currentState().currentTrack?.trackKey)
        assertTrue(coord.currentState().isRadioActive)
        assertEquals("曲库已刷新，发现 1 首新歌曲", coord.currentState().statusNotice)

        coord.refreshLibrarySilent(notifyUser = true)
        assertEquals("曲库已是最新（共 13 首）", coord.currentState().statusNotice)
    }

    @Test
    fun `skipNext applies four playback progress tiers and rapid-skip burst protection`() {
        var now = 1_000_000L
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { now }, random = Random(11)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { now }
        )
        coord.ensureLoadedAndStart()

        // Tier 1: < 30s -> strong skip (shortSkips)
        val t1 = assertNotNull(coord.currentState().currentTrack)
        coord.onHostPositionUpdated(10_000L, forceEmit = true)
        coord.skipNext()
        assertEquals(1, coord.currentState().profile.feedbackFor(t1.trackKey).shortSkips)
        assertEquals(0, coord.currentState().profile.feedbackFor(t1.trackKey).midSkips)
        assertEquals(now, coord.currentState().profile.feedbackFor(t1.trackKey).lastSkippedAtMs)

        // Tier 2: 30s ~ 50% (70s / 200s = 35%) -> mild skip (midSkips)
        now += 40_000L
        val t2 = assertNotNull(coord.currentState().currentTrack)
        coord.onHostPositionUpdated(70_000L, forceEmit = true)
        coord.skipNext()
        assertEquals(0, coord.currentState().profile.feedbackFor(t2.trackKey).shortSkips)
        assertEquals(1, coord.currentState().profile.feedbackFor(t2.trackKey).midSkips)

        // Tier 3: 50% ~ 75% (120s / 200s = 60%) -> neutral
        now += 40_000L
        val t3 = assertNotNull(coord.currentState().currentTrack)
        coord.onHostPositionUpdated(120_000L, forceEmit = true)
        coord.skipNext()
        val fb3 = coord.currentState().profile.feedbackFor(t3.trackKey)
        assertEquals(0, fb3.shortSkips)
        assertEquals(0, fb3.midSkips)
        assertEquals(0, fb3.completions)

        // Tier 4: >= 75% (160s / 200s = 80%) -> counts as completion
        now += 40_000L
        val t4 = assertNotNull(coord.currentState().currentTrack)
        coord.onHostPositionUpdated(160_000L, forceEmit = true)
        coord.skipNext()
        assertEquals(1, coord.currentState().profile.feedbackFor(t4.trackKey).completions)

        // Rapid-skip burst protection: 4 quick skips in < 25s downgrades the 4th first-time skip to midSkips
        now += 40_000L
        repeat(3) {
            now += 1_000L
            coord.onHostPositionUpdated(5_000L, forceEmit = true)
            coord.skipNext()
        }
        now += 1_000L
        val tBurst = assertNotNull(coord.currentState().currentTrack)
        coord.onHostPositionUpdated(5_000L, forceEmit = true)
        coord.skipNext()
        val fbBurst = coord.currentState().profile.feedbackFor(tBurst.trackKey)
        assertEquals(0, fbBurst.shortSkips)
        assertEquals(1, fbBurst.midSkips)
    }

    @Test
    fun `history replay sleep timer import hearts and batch restore work cleanly`() {
        val playlists = listOf(HostPlaylistSummary("pl1", "测试收藏", listOf("t1", "t2")))
        val favMap = tracks.take(2).associate { t ->
            t.id to HostTrackBehavior(t.id, t.path, 1, 0L, 0L, 0L, isFavorite = true)
        }
        val host = object : FmHostPort {
            val actions = mutableListOf<String>()
            var pb: HostReadResult<FmPlaybackState> = HostReadResult.Unavailable("None")
            override fun hasLibraryPermission(): Boolean = true
            override fun loadAllTracks(): HostReadResult<List<FmTrack>> = HostReadResult.Available(tracks)
            override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
                HostReadResult.Available(HostBehaviorSnapshot(favMap, emptyMap(), false))
            override fun readHostPlaylists(): HostReadResult<List<HostPlaylistSummary>> =
                HostReadResult.Available(playlists)
            override fun readPlaybackState(): HostReadResult<FmPlaybackState> = pb
            override fun playTrack(track: FmTrack): Result<Unit> {
                pb = HostReadResult.Available(FmPlaybackState(true, track.id, track.path, 0L, track.durationMs, "Circle", 1, 0))
                return Result.success(Unit)
            }
            override fun controlPlayback(action: String): Result<Unit> {
                actions += action
                return Result.success(Unit)
            }
            override fun readCoverBytes(trackId: String): ByteArray? = null
        }
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(5)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)
        assertTrue(coord.currentState().recentHistory.isNotEmpty())
        assertEquals(2, coord.currentState().hostFavoriteCount)
        assertEquals(1, coord.currentState().hostPlaylists.size)

        // Import from host favorites & playlist
        coord.importHeartsFromHostFavorites()
        assertEquals(2, coord.currentState().profile.heartedKeys.size)
        coord.importHeartsFromPlaylist("pl1")
        assertEquals(2, coord.currentState().profile.heartedKeys.size)

        // Sleep timer pauses instead of advancing at EOF
        coord.setSleepTimerTracks(1)
        host.pb = HostReadResult.Available(FmPlaybackState(true, first.id, first.path, 199_000L, 200_000L, "Circle", 1, 0))
        coord.pollPlaybackOnce()
        assertEquals(0, coord.currentState().sleepRemainingTracks)
        assertFalse(coord.currentState().isPlaying)
        assertTrue("pause" in host.actions)

        // Batch restore blocked tracks
        coord.blockTrack(tracks[2].trackKey)
        coord.blockTrack(tracks[3].trackKey)
        assertEquals(2, coord.currentState().blockedTracks.size)
        coord.restoreBlockedBatch(listOf(tracks[2].trackKey, tracks[3].trackKey))
        assertTrue(coord.currentState().blockedTracks.isEmpty())

        // Replay from history
        coord.playFromHistory(tracks[5].trackKey)
        assertEquals(tracks[5].trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `sleep timer blocks further EOF auto-advance until resumed and empty heart auto-starts after import`() {
        val playlists = listOf(HostPlaylistSummary("pl1", "导入测试", listOf("t1", "t2")))
        val host = object : FmHostPort {
            val played = mutableListOf<FmTrack>()
            val actions = mutableListOf<String>()
            var pb: HostReadResult<FmPlaybackState> = HostReadResult.Unavailable("None")
            override fun hasLibraryPermission(): Boolean = true
            override fun loadAllTracks(): HostReadResult<List<FmTrack>> = HostReadResult.Available(tracks)
            override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
                HostReadResult.Available(HostBehaviorSnapshot(emptyMap(), emptyMap(), false))
            override fun readHostPlaylists(): HostReadResult<List<HostPlaylistSummary>> =
                HostReadResult.Available(playlists)
            override fun readPlaybackState(): HostReadResult<FmPlaybackState> = pb
            override fun playTrack(track: FmTrack): Result<Unit> {
                played += track
                pb = HostReadResult.Available(FmPlaybackState(true, track.id, track.path, 0L, track.durationMs, "Circle", 1, 0))
                return Result.success(Unit)
            }
            override fun controlPlayback(action: String): Result<Unit> {
                actions += action
                return Result.success(Unit)
            }
            override fun readCoverBytes(trackId: String): ByteArray? = null
        }
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(9)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)
        val playedBefore = host.played.size

        // Trigger sleep pause at EOF, then poll repeatedly — must NOT auto-advance
        coord.setSleepTimerTracks(1)
        host.pb = HostReadResult.Available(FmPlaybackState(true, first.id, first.path, 199_000L, 200_000L, "Circle", 1, 0))
        coord.pollPlaybackOnce()
        coord.pollPlaybackOnce()
        coord.onHostIsPlayingChanged(true)
        assertEquals(playedBefore, host.played.size, "Sleep-paused session must not advance on subsequent polls")

        // Manual togglePlayPause resumes with next track cleanly
        coord.togglePlayPause()
        assertEquals(playedBefore + 1, host.played.size)

        // Switching to empty Heart channel then importing playlist auto-starts playback
        coord.tuneChannel(FmChannel.Heart)
        assertEquals(null, coord.currentState().currentTrack)
        coord.importHeartsFromPlaylist("pl1")
        assertNotNull(coord.currentState().currentTrack)

        // Importing a backup that blocks the currently playing track advances away immediately
        val playingNow = assertNotNull(coord.currentState().currentTrack)
        coord.applyImportedProfile(
            TasteProfileSnapshot(mapOf(playingNow.trackKey to TrackFeedback(blocked = true)))
        )
        assertNotEquals(playingNow.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `rebuildChannelsFromAcoustic falls back to Personal if active mood disappears`() {
        var acousticEnabled = true
        val chillVec = AcousticVector(bpm = 78f, energy = 0.28f, brightness = 0.32f, dynamicRange = 0.45f)
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(3)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L },
            acousticLookup = { if (acousticEnabled) chillVec else null }
        )
        coord.ensureLoadedAndStart()
        val chillChannel = coord.currentState().channels
            .mapNotNull { it.channel as? FmChannel.Category }
            .first { it.id == "mood:chill" }
        coord.tuneChannel(chillChannel)
        assertEquals(chillChannel.id, coord.currentState().activeChannel.id)

        // Disabling acoustic removes mood:chill -> must fall back safely to Personal
        acousticEnabled = false
        coord.rebuildChannelsFromAcoustic()
        assertEquals(FmChannel.Personal, coord.currentState().activeChannel)
    }

    @Test
    fun `natural EOF via onHostIsPlayingChanged advances even after isPlaying became false`() {
        val host = object : FmHostPort {
            val played = mutableListOf<FmTrack>()
            var pb: HostReadResult<FmPlaybackState> = HostReadResult.Unavailable("None")
            override fun hasLibraryPermission(): Boolean = true
            override fun loadAllTracks(): HostReadResult<List<FmTrack>> = HostReadResult.Available(tracks)
            override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
                HostReadResult.Available(HostBehaviorSnapshot(emptyMap(), emptyMap(), false))
            override fun readPlaybackState(): HostReadResult<FmPlaybackState> = pb
            override fun playTrack(track: FmTrack): Result<Unit> {
                played += track
                pb = HostReadResult.Available(FmPlaybackState(true, track.id, track.path, 0L, track.durationMs, "Circle", 1, 0))
                return Result.success(Unit)
            }
            override fun controlPlayback(action: String): Result<Unit> = Result.success(Unit)
            override fun readCoverBytes(trackId: String): ByteArray? = null
        }
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(11)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)
        val countBefore = host.played.size

        // Host advances progress near end, then pushes isPlaying=false before polling runs
        coord.onHostPositionUpdated(198_500L, forceEmit = true)
        host.pb = HostReadResult.Available(FmPlaybackState(false, first.id, first.path, 198_500L, 200_000L, "Circle", 1, 0))
        coord.onHostIsPlayingChanged(false)

        assertEquals(countBefore + 1, host.played.size)
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `togglePlayPause sends explicit play and pause and does not double-flip`() {
        lateinit var coord: FmSessionCoordinator
        val actions = mutableListOf<String>()
        val host = object : FmHostPort {
            var pb: HostReadResult<FmPlaybackState> = HostReadResult.Unavailable("None")
            override fun hasLibraryPermission(): Boolean = true
            override fun loadAllTracks(): HostReadResult<List<FmTrack>> = HostReadResult.Available(tracks)
            override fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> =
                HostReadResult.Available(HostBehaviorSnapshot(emptyMap(), emptyMap(), false))
            override fun readPlaybackState(): HostReadResult<FmPlaybackState> = pb
            override fun playTrack(track: FmTrack): Result<Unit> {
                pb = HostReadResult.Available(FmPlaybackState(true, track.id, track.path, 0L, track.durationMs, "Circle", 1, 0))
                return Result.success(Unit)
            }
            override fun controlPlayback(action: String): Result<Unit> {
                actions += action
                if (action == "pause" || action == "toggle") {
                    // Simulate PlaybackExtensionPoint firing synchronously before controlPlayback returns
                    coord.onHostIsPlayingChanged(false)
                } else if (action == "play") {
                    coord.onHostIsPlayingChanged(true)
                }
                return Result.success(Unit)
            }
            override fun readCoverBytes(trackId: String): ByteArray? = null
        }
        val direct = DirectExecutorService()
        coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(12)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L }
        )
        coord.ensureLoadedAndStart()
        assertEquals(true, coord.currentState().isPlaying)

        coord.togglePlayPause()
        assertEquals(listOf("pause"), actions)
        assertEquals(false, coord.currentState().isPlaying, "Must stay paused and not double-flip back to playing")

        coord.togglePlayPause()
        assertEquals(listOf("pause", "play"), actions)
        assertEquals(true, coord.currentState().isPlaying, "Must resume with explicit play action")
    }

    @Test
    fun `startup grace ignores stale single track and transient pause while multi-track switch still yields`() {
        var now = 1_000_000L
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { now }, random = Random(14)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { now }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        // Advance clock by 500ms (inside 2.5s startup grace window): stale single-track queue must not yield
        now += 500L
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, "prev_id", "D:/Music/prev.flac", 0L, 200_000L, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertTrue(coord.currentState().isRadioActive)
        assertTrue(coord.currentState().isPlaying)

        // Transient isPlaying=false at 0ms during startup grace must be ignored
        coord.onHostIsPlayingChanged(false)
        assertTrue(coord.currentState().isPlaying)
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 0L, first.durationMs, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertTrue(coord.currentState().isPlaying)

        // Switching to a multi-track playlist (queueSize = 10) yields immediately even inside startup grace
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, "other_id", "D:/Other/playlist.flac", 0L, 200_000L, "Circle", 10, 0)
        )
        coord.pollPlaybackOnce()
        assertFalse(coord.currentState().isRadioActive)
    }

    @Test
    fun `advancing playback position heals erroneous paused state and auto-advances at EOF`() {
        var now = 1_000_000L
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { now }, random = Random(15)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { now }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)

        // Simulate host erroneously reporting isPlaying=false after grace period
        now += 5_000L
        coord.onHostIsPlayingChanged(false)
        assertFalse(coord.currentState().isPlaying)

        // Real clock tick via onHostPositionUpdated heals isPlaying back to true immediately
        coord.onHostPositionUpdated(1_100L, forceEmit = false)
        assertTrue(coord.currentState().isPlaying)

        // Consecutive advancing polls also heal even if host read still reports isPlaying=false
        coord.onHostIsPlayingChanged(false)
        assertFalse(coord.currentState().isPlaying)
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 2_000L, first.durationMs, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 2_500L, first.durationMs, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 3_000L, first.durationMs, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertTrue(coord.currentState().isPlaying)

        // Reaching near EOF heals and auto-advances
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, first.durationMs - 500L, first.durationMs, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `onHostPlaybackEnded advances even when isPlaying was already false`() {
        var now = 1_000_000L
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { now }, random = Random(16)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { now }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)
        val playedBefore = host.played.size

        // Stale Ended right after track commit is ignored
        coord.onHostPlaybackEnded()
        assertEquals(playedBefore, host.played.size)

        // Real Ended after playback started advances cleanly even when isPlaying is already false and position reset to 0
        now += 10_000L
        coord.onHostIsPlayingChanged(false)
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(false, first.id, first.path, 0L, first.durationMs, "Circle", 1, 0)
        )
        coord.onHostPlaybackEnded()
        assertEquals(playedBefore + 1, host.played.size)
        assertNotEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
    }

    @Test
    fun `silent refresh preserves active playback, undo restores reason, and hearting unblocks`() {
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(13)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L }
        )
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)
        val firstReason = coord.currentState().currentReason

        // Silent refresh must keep radio active and not drop playing state
        coord.refreshLibrarySilent(notifyUser = true)
        assertEquals(true, coord.currentState().isRadioActive)
        assertEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)

        // Trash then undo restores original track and its recommendation reason
        coord.trashCurrent()
        assertEquals(true, first.trackKey in coord.currentState().profile.blockedKeys)
        coord.undoLastTrash()
        assertEquals(first.trackKey, coord.currentState().currentTrack?.trackKey)
        assertEquals(firstReason, coord.currentState().currentReason)

        // Block a different track, then heart it from history -> must unblock and heart in one step
        val other = tracks.first { it.trackKey != first.trackKey }
        coord.blockTrack(other.trackKey)
        assertEquals(true, other.trackKey in coord.currentState().profile.blockedKeys)
        coord.toggleHeartForTrack(other.trackKey)
        val fb = coord.currentState().profile.feedbackFor(other.trackKey)
        assertEquals(false, fb.blocked)
        assertEquals(true, fb.hearted)
    }

    @Test
    fun `restored mood channel resolves canonical localized display name`() {
        val host = FakeHostPort(tracks)
        val direct = DirectExecutorService()
        val nightVec = AcousticVector(bpm = 74f, energy = 0.24f, brightness = 0.26f, dynamicRange = 0.50f)
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(17)),
            engineExecutor = direct,
            auxExecutor = direct,
            clock = { 1_000_000L },
            initialChannel = FmChannel.Category("mood:late_night", "late_night", ChannelDimension.MOOD),
            acousticLookup = { nightVec }
        )
        coord.ensureLoadedAndStart()
        assertEquals("mood:late_night", coord.currentState().activeChannel.id)
        assertEquals("深夜静谧", coord.currentState().activeChannel.name)
    }

    @Test
    fun `same track inside multi-track user playlist yields radio session without overwriting queue`() {
        val host = FakeHostPort(tracks)
        val (coord, _) = newCoordinator(host)
        coord.ensureLoadedAndStart()
        val first = assertNotNull(coord.currentState().currentTrack)
        assertTrue(coord.currentState().isRadioActive)

        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(
                isPlaying = true,
                currentTrackId = first.id,
                currentTrackPath = first.path,
                positionMs = first.durationMs - 500L,
                durationMs = first.durationMs,
                modeName = "Circle",
                queueSize = 1000,
                currentIndex = 0
            )
        )
        coord.pollPlaybackOnce(fromEofSignal = true)
        assertFalse(coord.currentState().isRadioActive)
        assertFalse(coord.currentState().isPlaying)
        assertEquals(1, host.played.size)
    }

    @Test
    fun `auto-advance aborts and yields if user switches to multi-track playlist before playTrack commits`() {
        val pendingTasks = mutableListOf<Runnable>()
        val queueingExecutor = object : AbstractExecutorService() {
            @Volatile private var terminated = false
            override fun shutdown() { terminated = true }
            override fun shutdownNow(): MutableList<Runnable> { terminated = true; return mutableListOf() }
            override fun isShutdown(): Boolean = terminated
            override fun isTerminated(): Boolean = terminated
            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
            override fun execute(command: Runnable) { if (!terminated) pendingTasks.add(command) }
        }
        fun flushPending() {
            while (pendingTasks.isNotEmpty()) {
                pendingTasks.removeAt(0).run()
            }
        }

        val host = FakeHostPort(tracks)
        val coord = FmSessionCoordinator(
            hostPort = host,
            engine = RecommendationEngine(clock = { 1_000_000L }, random = Random(19)),
            engineExecutor = queueingExecutor,
            auxExecutor = DirectExecutorService(),
            clock = { 1_000_000L }
        )
        coord.ensureLoadedAndStart()
        flushPending()
        val first = assertNotNull(coord.currentState().currentTrack)
        assertEquals(1, host.played.size)

        // Track reaches EOF while radio owns single-track queue: queues auto-advance onto engineExecutor
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, first.durationMs - 500L, first.durationMs, "Circle", 1, 0)
        )
        coord.pollPlaybackOnce()
        assertTrue(pendingTasks.isNotEmpty(), "Expected auto-advance task to be queued")

        // Before queued auto-advance runs, user switches to a 1000-song playlist (same song id/path)
        host.playbackStateResult = HostReadResult.Available(
            FmPlaybackState(true, first.id, first.path, 0L, first.durationMs, "Circle", 1000, 0)
        )
        flushPending()

        assertFalse(coord.currentState().isRadioActive)
        assertFalse(coord.currentState().isPlaying)
        assertEquals(1, host.played.size)
    }
}
