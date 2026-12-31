package com.spw.fm.acoustic

import com.spw.fm.engine.*
import com.spw.fm.store.*

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

internal data class AcousticIndexStatus(
    val enabled: Boolean = false,
    val available: Boolean = false,
    val running: Boolean = false,
    val paused: Boolean = false,
    val indexedCount: Int = 0,
    val totalCount: Int = 0,
    val failedCount: Int = 0,
    val sessionProcessedCount: Int = 0
)

/**
 * 纯领域声学索引协调器（零 Compose / 零具体宿主桥接引用）。
 * - 私有锁仅保护内存状态与单调 epoch；所有回调、提取与 IO 一律在锁外执行。
 * - 按 (normalizedPathKey, fileSizeBytes, lastModifiedMs) 增量跳过未变化曲目。
 * - 单曲提取异常严格隔离，记录 failed 并继续后续曲目。
 */
internal class AcousticIndexCoordinator(
    private val extractor: AcousticStreamExtractor,
    private val store: AcousticIndexStore,
    private val fileStatProvider: (String) -> Pair<Long, Long>?,
    private val workerExecutor: ExecutorService,
    private val ioSubmit: (() -> Unit) -> Unit,
    private val onStatusChanged: (AcousticIndexStatus) -> Unit = {},
    private val onStorageWarning: () -> Unit = {},
    private val onBatchPersisted: () -> Unit = {},
    initialEnabled: Boolean = false
) {
    private val lock = Any()
    private val cacheMap = ConcurrentHashMap<String, AcousticCacheEntry>()

    private var closed = false
    private var epoch = 0L
    private var enabled = initialEnabled
    private var paused = false
    private var running = false
    private var sessionProcessedCount = 0
    private var tracks: List<FmTrack> = emptyList()
    private var status = AcousticIndexStatus(enabled = initialEnabled)

    fun currentStatus(): AcousticIndexStatus = synchronized(lock) { status }

    fun loadInitialCache() {
        val loaded = store.load()
        cacheMap.clear()
        cacheMap.putAll(loaded.entries)
        val avail = extractor.isAvailable()
        val shouldRebuildChannels: Boolean
        val next = synchronized(lock) {
            if (closed) return
            shouldRebuildChannels = enabled && cacheMap.isNotEmpty()
            status = status.copy(
                available = avail,
                indexedCount = countValidLocked(),
                failedCount = countFailedLocked(),
                totalCount = tracks.size
            )
            status
        }
        onStatusChanged(next)
        if (shouldRebuildChannels) {
            onBatchPersisted()
        }
        if (store.warning() != null) {
            onStorageWarning()
        }
    }

    fun onLibraryUpdated(snapshot: LibrarySnapshot) {
        val uniqueTracks = snapshot.tracks.distinctBy { it.trackKey }
        val shouldRun: Long?
        val next: AcousticIndexStatus
        synchronized(lock) {
            if (closed) return
            tracks = uniqueTracks
            shouldRun = if (enabled && !paused && uniqueTracks.isNotEmpty()) ++epoch else {
                epoch++
                running = false
                null
            }
            // 仅在真正发现新增/变更曲目时才在 runScan 里把 running 置为 true，避免误重置已收起的提示条
            status = status.copy(
                totalCount = uniqueTracks.size,
                indexedCount = countValidLocked(),
                failedCount = countFailedLocked(),
                running = if (shouldRun == null) false else running
            )
            next = status
        }
        onStatusChanged(next)
        if (shouldRun != null) {
            scheduleScan(shouldRun, uniqueTracks)
        }
    }

    fun setEnabled(newEnabled: Boolean) {
        val shouldRun: Long?
        val workTracks: List<FmTrack>
        val next: AcousticIndexStatus
        synchronized(lock) {
            if (closed || enabled == newEnabled) return
            enabled = newEnabled
            if (newEnabled) {
                paused = false
                workTracks = tracks
                shouldRun = if (workTracks.isNotEmpty()) ++epoch else null
                // 仅在真正发现未缓存/变更曲目时才在 runScan 里把 running 置为 true
                running = false
            } else {
                epoch++
                running = false
                sessionProcessedCount = 0
                workTracks = emptyList()
                shouldRun = null
            }
            status = status.copy(
                enabled = enabled,
                paused = paused,
                running = running,
                totalCount = tracks.size,
                indexedCount = countValidLocked(),
                failedCount = countFailedLocked(),
                sessionProcessedCount = sessionProcessedCount
            )
            next = status
        }
        onStatusChanged(next)
        if (shouldRun != null) {
            scheduleScan(shouldRun, workTracks)
        }
    }

    fun togglePause() {
        val currentlyPaused = synchronized(lock) { paused }
        if (currentlyPaused) resume() else pause()
    }

    fun pause() {
        val next: AcousticIndexStatus
        val shouldPersist: Boolean
        synchronized(lock) {
            if (closed || paused) return
            paused = true
            epoch++
            shouldPersist = running
            running = false
            status = status.copy(paused = true, running = false)
            next = status
        }
        onStatusChanged(next)
        if (shouldPersist) {
            persistSnapshot()
        }
    }

    fun resume() {
        val shouldRun: Long?
        val workTracks: List<FmTrack>
        val next: AcousticIndexStatus
        synchronized(lock) {
            if (closed || !enabled || !paused) return
            paused = false
            workTracks = tracks
            shouldRun = if (workTracks.isNotEmpty()) ++epoch else null
            running = shouldRun != null
            status = status.copy(paused = false, running = running)
            next = status
        }
        onStatusChanged(next)
        if (shouldRun != null) {
            scheduleScan(shouldRun, workTracks)
        }
    }

    fun lookup(trackKey: String): AcousticVector? {
        if (!enabled) return null
        return cacheMap[trackKey]?.takeIf { !it.failed }?.vector
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            epoch++
            running = false
            status = status.copy(running = false)
        }
    }

    private fun scheduleScan(myEpoch: Long, workTracks: List<FmTrack>) {
        try {
            workerExecutor.execute { runScan(myEpoch, workTracks) }
        } catch (_: RejectedExecutionException) {
            val next = synchronized(lock) {
                if (closed || epoch != myEpoch) return@synchronized null
                running = false
                status = status.copy(running = false)
                status
            }
            if (next != null) onStatusChanged(next)
        }
    }

    private fun runScan(myEpoch: Long, workTracks: List<FmTrack>) {
        val isCancelled = {
            synchronized(lock) { closed || epoch != myEpoch || !enabled || paused }
        }
        val available = extractor.isAvailable()
        if (!available) {
            val next = synchronized(lock) {
                if (closed || epoch != myEpoch) return@synchronized null
                running = false
                status = status.copy(
                    available = false,
                    running = false,
                    totalCount = workTracks.size,
                    indexedCount = countValidLocked(),
                    failedCount = countFailedLocked()
                )
                status
            }
            if (next != null) onStatusChanged(next)
            return
        }

        var indexedCount = 0
        var failedCount = 0
        synchronized(lock) {
            if (closed || epoch != myEpoch) return
            indexedCount = countValidLocked()
            failedCount = countFailedLocked()
            status = status.copy(
                available = true,
                totalCount = workTracks.size,
                indexedCount = indexedCount,
                failedCount = failedCount
            )
        }

        var missingStatCount = 0
        var startedRunning = false
        var dirtySinceFlush = 0
        var updatesSinceEmit = 0
        var emittedOnce = false
        var lastEmitNs = System.nanoTime()
        for (track in workTracks) {
            if (isCancelled() || Thread.currentThread().isInterrupted) break
            val stat = fileStatProvider(track.path)
            if (stat == null) {
                // 不写入 cacheMap（文件恢复后仍可重试），仅计入本轮未读取数，确保完成态正常收敛
                missingStatCount++
                continue
            }
            val (fileSize, lastModifiedMs) = stat
            val existing = cacheMap[track.trackKey]
            if (existing != null && existing.fileSizeBytes == fileSize && existing.lastModifiedMs == lastModifiedMs) {
                continue
            }

            if (!startedRunning) {
                startedRunning = true
                val startedStatus = synchronized(lock) {
                    if (closed || epoch != myEpoch) return@synchronized null
                    running = true
                    status = status.copy(
                        available = true,
                        running = true,
                        indexedCount = indexedCount,
                        failedCount = failedCount + missingStatCount,
                        totalCount = workTracks.size
                    )
                    status
                }
                if (startedStatus != null) onStatusChanged(startedStatus)
            }

            val vector = try {
                extractor.extract(track.path, isCancelled)
            } catch (error: Exception) {
                FmLog.warnOnce("acoustic-track-err", "单曲声学分析异常已跳过", error)
                null
            }

            if (isCancelled() || Thread.currentThread().isInterrupted) break

            val wasValid = existing != null && !existing.failed && existing.vector != null
            val wasFailed = existing != null && existing.failed
            val newEntry = if (vector != null) {
                AcousticCacheEntry(fileSize, lastModifiedMs, vector, failed = false)
            } else {
                AcousticCacheEntry(fileSize, lastModifiedMs, vector = null, failed = true)
            }
            cacheMap[track.trackKey] = newEntry
            if (wasValid) indexedCount--
            if (wasFailed) failedCount--
            if (vector != null) indexedCount++ else failedCount++
            val sessionDone = synchronized(lock) {
                sessionProcessedCount++
                sessionProcessedCount
            }
            dirtySinceFlush++
            updatesSinceEmit++

            val nowNs = System.nanoTime()
            if (!emittedOnce || updatesSinceEmit >= STATUS_EMIT_BATCH || nowNs - lastEmitNs >= STATUS_EMIT_INTERVAL_NS) {
                emittedOnce = true
                updatesSinceEmit = 0
                lastEmitNs = nowNs
                val progress = synchronized(lock) {
                    if (closed || epoch != myEpoch) return@synchronized null
                    status = status.copy(
                        indexedCount = indexedCount,
                        failedCount = failedCount + missingStatCount,
                        totalCount = workTracks.size,
                        sessionProcessedCount = sessionDone
                    )
                    status
                }
                if (progress != null) onStatusChanged(progress)
            }

            if (dirtySinceFlush >= FLUSH_BATCH_SIZE) {
                dirtySinceFlush = 0
                persistSnapshot()
            }
        }

        if (dirtySinceFlush > 0) {
            persistSnapshot()
            onBatchPersisted()
        }

        val finished = synchronized(lock) {
            if (closed || epoch != myEpoch) return@synchronized null
            running = false
            status = status.copy(
                available = true,
                running = false,
                indexedCount = indexedCount,
                failedCount = failedCount + missingStatCount,
                totalCount = workTracks.size,
                sessionProcessedCount = sessionProcessedCount
            )
            status
        }
        if (finished != null) onStatusChanged(finished)
    }

    private fun persistSnapshot() {
        val snapshot = AcousticIndexSnapshot(LinkedHashMap(cacheMap))
        ioSubmit {
            val ok = store.save(snapshot)
            if (!ok) onStorageWarning()
            else onBatchPersisted()
        }
    }

    private fun countValidLocked(): Int {
        var count = 0
        for (track in tracks) {
            val e = cacheMap[track.trackKey]
            if (e != null && !e.failed && e.vector != null) count++
        }
        return count
    }

    private fun countFailedLocked(): Int {
        var count = 0
        for (track in tracks) {
            val e = cacheMap[track.trackKey]
            if (e != null && e.failed) count++
        }
        return count
    }

    companion object {
        const val FLUSH_BATCH_SIZE = 16
        const val STATUS_EMIT_BATCH = 4
        const val STATUS_EMIT_INTERVAL_NS = 250_000_000L
    }
}
