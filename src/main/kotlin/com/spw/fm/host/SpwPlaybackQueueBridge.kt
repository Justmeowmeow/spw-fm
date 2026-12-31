package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

import java.lang.reflect.InvocationTargetException

/**
 * SPW 1.21.0 PlaybackController 桥接（全部混淆符号集中来自 [SpwHostSymbols]）。
 * 读取故障一律返回 [HostReadResult.Unavailable]，绝不伪装为空队列或暂停状态。
 */
internal object SpwPlaybackQueueBridge {
    private data class QueueSnapshot(
        val modeName: String,
        val currentIndex: Int,
        val queueSize: Int,
        val currentId: String,
        val currentPath: String
    )

    fun playSingleTrack(track: FmTrack): Result<Unit> = runCatching {
        val (controllerCls, instance) = resolveController()
        val piscesCls = Class.forName(SpwHostSymbols.PISCES_MEDIA_ITEM_CLASS)
        val ctor = piscesCls.getConstructor(
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java
        )
        val item = ctor.newInstance(
            track.id,
            track.title,
            track.artist,
            track.album,
            track.albumArtist,
            track.path
        )
        val setQueue = controllerCls.getMethod("setPlaybackQueue", List::class.java, Int::class.javaPrimitiveType)
        // 与 SPW 原生起播严格一致：setPlaybackQueue -> prepare -> play
        setQueue.invoke(instance, listOf(item), 0)
        controllerCls.getMethod("prepare").invoke(instance)
        controllerCls.getMethod("play").invoke(instance)
    }

    fun controlPlayback(action: String): Result<Unit> = runCatching {
        val (controllerCls, instance) = resolveController()
        val methodName = when (action.trim().lowercase()) {
            "play" -> "play"
            "pause" -> "pause"
            "toggle" -> "playOrPause"
            else -> throw IllegalArgumentException("Unsupported playback action: $action")
        }
        controllerCls.getMethod(methodName).invoke(instance)
    }

    fun readPlaybackState(
        isPlayingProvider: () -> Boolean,
        durationMsProvider: () -> Long,
        fallbackTrackProvider: () -> Pair<String, String>?
    ): HostReadResult<FmPlaybackState> = playbackHostQuery("读取 SPW 播放状态") {
        val queue = readQueueSnapshot()
        val (posMs, progDurationMs) = readProgressOrFallback()
        val playing = isPlayingProvider() || (readMonitorIsPlayingOrNull() == true)
        val durationMs = maxOf(durationMsProvider().coerceAtLeast(0L), progDurationMs)
        val (id, path) = if (queue.currentId.isNotBlank() || queue.currentPath.isNotBlank()) {
            queue.currentId to queue.currentPath
        } else {
            fallbackTrackProvider() ?: ("" to "")
        }
        FmPlaybackState(
            isPlaying = playing,
            currentTrackId = id,
            currentTrackPath = path,
            positionMs = posMs.coerceAtLeast(0L),
            durationMs = durationMs,
            modeName = queue.modeName,
            queueSize = queue.queueSize,
            currentIndex = queue.currentIndex
        )
    }

    private fun readQueueSnapshot(): QueueSnapshot {
        val sym = SpwHostSymbols.resolved()
        val (controllerCls, instance) = resolveController()
        val modeCls = Class.forName(sym.playbackModeClass)
        val stateFlowCls = Class.forName(SpwHostSymbols.STATE_FLOW_CLASS)
        val stateFlow = controllerCls.getMethod("getPlaybackQueueState").invoke(instance)
            ?: throw ReflectiveOperationException("队列状态流不可用")
        val queueState = stateFlowCls.getMethod("getValue").invoke(stateFlow)
            ?: throw ReflectiveOperationException("队列状态不可用")

        val modeMethod = SpwHostSymbols.readGetter(
            queueState.javaClass, SpwHostSymbols.PLAYBACK_QUEUE_STATE_MODE_METHOD, modeCls
        )
        modeMethod.isAccessible = true
        val modeName = (modeMethod.invoke(queueState) as? Enum<*>)?.name
            ?: throw ReflectiveOperationException("队列模式类型不匹配")

        val useShuffled = modeName == "Random"
        val listMethodName = if (useShuffled) {
            SpwHostSymbols.PLAYBACK_QUEUE_STATE_SHUFFLE_LIST_METHOD
        } else {
            SpwHostSymbols.PLAYBACK_QUEUE_STATE_NORMAL_LIST_METHOD
        }
        val indexMethodName = if (useShuffled) {
            SpwHostSymbols.PLAYBACK_QUEUE_STATE_SHUFFLE_INDEX_METHOD
        } else {
            SpwHostSymbols.PLAYBACK_QUEUE_STATE_NORMAL_INDEX_METHOD
        }
        val rawList = queueState.javaClass.getMethod(listMethodName).invoke(queueState) as? List<*>
            ?: throw ReflectiveOperationException("队列列表类型不匹配")
        val rawIndex = queueState.javaClass.getMethod(indexMethodName).invoke(queueState) as? Int
            ?: throw ReflectiveOperationException("队列索引类型不匹配")

        var currentId = ""
        var currentPath = ""
        if (rawIndex in rawList.indices) {
            val entry = rawList[rawIndex]
                ?: throw ReflectiveOperationException("当前队列条目为空")
            val piscesCls = Class.forName(SpwHostSymbols.PISCES_MEDIA_ITEM_CLASS)
            val mediaObj = if (piscesCls.isInstance(entry)) {
                entry
            } else {
                val getter = SpwHostSymbols.readGetter(
                    entry.javaClass, SpwHostSymbols.PLAYBACK_QUEUE_ITEM_WRAPPER_GETTER, Any::class.java
                )
                getter.invoke(entry)
            } ?: throw ReflectiveOperationException("当前队列包装条目为空")
            if (!piscesCls.isInstance(mediaObj)) {
                throw ReflectiveOperationException("当前队列条目类型不匹配")
            }
            currentId = piscesCls.getMethod(SpwHostSymbols.PISCES_ITEM_ID_METHOD).invoke(mediaObj) as? String ?: ""
            currentPath = piscesCls.getMethod(SpwHostSymbols.PISCES_ITEM_PATH_METHOD).invoke(mediaObj) as? String ?: ""
        }

        return QueueSnapshot(
            modeName = modeName,
            currentIndex = rawIndex,
            queueSize = rawList.size,
            currentId = currentId,
            currentPath = currentPath
        )
    }

    private fun readProgressOrFallback(): Pair<Long, Long> {
        var posMs = 0L
        var durMs = 0L
        try {
            val monitor = Class.forName(SpwHostSymbols.PLAYBACK_MONITOR_CLASS)
            val instance = monitor.getField("INSTANCE").get(null)
            val stateFlowCls = Class.forName(SpwHostSymbols.STATE_FLOW_CLASS)
            val flow = monitor.getMethod(SpwHostSymbols.PLAYBACK_PROGRESS_METHOD).invoke(instance)
            val progress = stateFlowCls.getMethod("getValue").invoke(flow)
            if (progress != null) {
                val sym = SpwHostSymbols.resolved()
                val progCls = Class.forName(sym.piscesProgressClass)
                if (progCls.isInstance(progress)) {
                    posMs = (progCls.getMethod(sym.piscesProgressPositionMethod).invoke(progress) as Number)
                        .toLong().coerceAtLeast(0L)
                    durMs = (progCls.getMethod(sym.piscesProgressDurationMethod).invoke(progress) as Number)
                        .toLong().coerceAtLeast(0L)
                }
            }
        } catch (error: ReflectiveOperationException) {
            FmLog.warnOnce("fm-progress-read", "无法读取当前播放进度对象", error)
        } catch (error: LinkageError) {
            FmLog.warnOnce("fm-progress-link", "播放进度对象接口不兼容", error)
        } catch (error: ClassCastException) {
            FmLog.warnOnce("fm-progress-cast", "播放进度对象类型不匹配", error)
        }
        if (posMs == 0L) {
            val lyricsTime = readLyricsTimeOrZero()
            if (lyricsTime > 0L) {
                posMs = lyricsTime
            }
        }
        return posMs to durMs
    }

    private fun readMonitorIsPlayingOrNull(): Boolean? = try {
        val monitor = Class.forName(SpwHostSymbols.PLAYBACK_MONITOR_CLASS)
        val instance = monitor.getField("INSTANCE").get(null)
        val stateFlowCls = Class.forName(SpwHostSymbols.STATE_FLOW_CLASS)
        val flow = monitor.getMethod(SpwHostSymbols.PLAYBACK_IS_PLAYING_METHOD).invoke(instance)
        stateFlowCls.getMethod("getValue").invoke(flow) as? Boolean
    } catch (error: ReflectiveOperationException) {
        FmLog.warnOnce("fm-playing-read", "无法读取当前播停状态流", error)
        null
    } catch (error: LinkageError) {
        FmLog.warnOnce("fm-playing-link", "播停状态流接口不兼容", error)
        null
    } catch (error: ClassCastException) {
        FmLog.warnOnce("fm-playing-cast", "播停状态流类型不匹配", error)
        null
    }

    private fun readLyricsTimeOrZero(): Long = try {
        val monitor = Class.forName(SpwHostSymbols.PLAYBACK_MONITOR_CLASS)
        val flow = monitor.getMethod(SpwHostSymbols.PLAYBACK_LYRICS_TIME_METHOD)
            .invoke(monitor.getField("INSTANCE").get(null))
        (Class.forName(SpwHostSymbols.STATE_FLOW_CLASS).getMethod("getValue").invoke(flow) as Number).toLong()
    } catch (error: ReflectiveOperationException) {
        FmLog.warnOnce("fm-position-read", "无法读取当前歌词进度", error)
        0L
    } catch (error: LinkageError) {
        FmLog.warnOnce("fm-position-link", "歌词进度接口不兼容", error)
        0L
    } catch (error: ClassCastException) {
        FmLog.warnOnce("fm-position-cast", "歌词进度类型不匹配", error)
        0L
    }

    private fun resolveController(): Pair<Class<*>, Any> {
        val controllerCls = Class.forName(SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS)
        val instance = controllerCls.getField("INSTANCE").get(null)
            ?: throw ReflectiveOperationException("无法获取 PlaybackController.INSTANCE")
        return controllerCls to instance
    }

    private fun <T> playbackHostQuery(label: String, read: () -> T): HostReadResult<T> = try {
        HostReadResult.Available(read())
    } catch (error: ReflectiveOperationException) {
        val cause = (error as? InvocationTargetException)?.targetException
        if (cause is Error && cause !is LinkageError) throw cause
        if (cause is RuntimeException && cause !is SecurityException) throw cause
        if (cause is InterruptedException) Thread.currentThread().interrupt()
        val typeName = (cause ?: error).javaClass.simpleName
        FmLog.warnOnce("fm-playback-read:$label:$typeName", "$label 失败", cause ?: error)
        HostReadResult.Unavailable(typeName)
    } catch (error: LinkageError) {
        val typeName = error.javaClass.simpleName
        FmLog.warnOnce("fm-playback-link:$label:$typeName", "$label：宿主接口不兼容", error)
        HostReadResult.Unavailable(typeName)
    } catch (error: SecurityException) {
        val typeName = error.javaClass.simpleName
        FmLog.warnOnce("fm-playback-sec:$label:$typeName", "$label 被拒绝", error)
        HostReadResult.Unavailable(typeName)
    }
}
