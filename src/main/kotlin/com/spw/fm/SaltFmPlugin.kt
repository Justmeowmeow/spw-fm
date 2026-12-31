@file:Suppress("unused")
@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import java.awt.Desktop
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/** 可选宿主入口尚未就绪或不兼容时降级并脱敏记录；意外程序错误继续传播。 */
internal fun optionalHostCall(label: String, call: () -> Unit) {
    try {
        call()
    } catch (error: Exception) {
        if (error !is IllegalStateException && error !is UnsupportedOperationException && error !is SecurityException) {
            throw error
        }
        FmLog.warn(label, error)
    } catch (error: LinkageError) {
        FmLog.warn("$label：宿主接口不兼容", error)
    }
}

/** 释放失败不妨碍后续收尾；全部尝试完成后优先传播 JVM Error 并附加其余异常。 */
internal fun releasePluginResources(vararg releases: Pair<String, () -> Unit>) {
    val failures = mutableListOf<Throwable>()
    for ((label, release) in releases) {
        try {
            release()
        } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            FmLog.warn(label, error)
            failures += error
        }
    }
    val failure = failures.firstOrNull { it is Error } ?: failures.firstOrNull() ?: return
    failures.filter { it !== failure }.forEach(failure::addSuppressed)
    throw failure
}

internal fun fmStatusMessage(state: FmHooks.InstallState?): String = when (state) {
    null, FmHooks.InstallState.INACTIVE -> "Salt FM 尚未启动，请先启用插件"
    FmHooks.InstallState.PERMISSION_DENIED -> "请授予 Salt FM「修改应用行为与界面」权限并重新启用插件"
    FmHooks.InstallState.HOOK_FAILED -> "Salt FM 已获授权，但内嵌界面安装失败，请检查插件与 SPW 版本是否兼容"
    FmHooks.InstallState.ACTIVE -> "Salt FM 已启用"
}

private fun daemonFactory(name: String, priority: Int = Thread.NORM_PRIORITY): ThreadFactory = ThreadFactory { r ->
    Thread(r, name).apply {
        isDaemon = true
        this.priority = priority
    }
}

private fun readFileStat(rawPath: String): Pair<Long, Long>? = try {
    val p = Path.of(rawPath)
    if (!Files.isRegularFile(p)) null
    else Files.size(p) to Files.getLastModifiedTime(p).toMillis()
} catch (_: InvalidPathException) {
    null
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

private fun resolveInitialChannel(id: String): FmChannel = when (id) {
    FmChannel.Heart.id -> FmChannel.Heart
    FmChannel.RecentAdded.id -> FmChannel.RecentAdded
    FmChannel.Personal.id -> FmChannel.Personal
    else -> {
        val parts = id.split(':', limit = 2)
        if (parts.size == 2) {
            val dim = when (parts[0]) {
                "mood" -> ChannelDimension.MOOD
                "lang" -> ChannelDimension.LANGUAGE
                "genre" -> ChannelDimension.GENRE
                "decade" -> ChannelDimension.DECADE
                else -> null
            }
            if (dim != null) {
                if (dim == ChannelDimension.MOOD) {
                    val mood = AcousticMood.entries.firstOrNull { it.key == parts[1] || it.label == parts[1] }
                    if (mood != null) FmChannel.Category("mood:${mood.key}", mood.label, ChannelDimension.MOOD)
                    else FmChannel.Personal
                } else {
                    val mappedName = if (dim == ChannelDimension.DECADE) normalizeLegacyDecadeLabel(parts[1]) else parts[1]
                    FmChannel.Category("${parts[0]}:$mappedName", mappedName, dim)
                }
            } else {
                FmChannel.Personal
            }
        } else {
            FmChannel.Personal
        }
    }
}

private fun normalizeLegacyDecadeLabel(name: String): String = when (name) {
    "20 年代" -> "2020 年代"
    "10 年代" -> "2010 年代"
    "00 年代" -> "2000 年代"
    "90 年代" -> "1990 年代"
    "80 年代" -> "1980 年代"
    "经典老歌" -> "1980 年前"
    else -> name
}

class SaltFmPlugin(
    pluginContext: PluginContext
) : SpwPlugin(pluginContext) {
    private var configManager: ConfigManager? = null
    private var configListener: Consumer<ConfigHelper>? = null
    private var engineExecutor: ThreadPoolExecutor? = null
    private var auxExecutor: ThreadPoolExecutor? = null
    private var acousticExecutor: ExecutorService? = null
    private var ioExecutor: ExecutorService? = null
    private var pollScheduler: ScheduledExecutorService? = null
    private var sessionCoordinator: FmSessionCoordinator? = null
    private var acousticCoordinator: AcousticIndexCoordinator? = null
    private var artworkLoader: FmArtworkLoader? = null

    @Synchronized
    override fun start() {
        if (activeController != null) return
        FmLog.info("Salt FM ${BuildInfo.VERSION} 正在启动")

        val settingsStore = FmSettingsStore()
        val tasteStore = TasteProfileStore()
        val acousticStore = AcousticIndexStore()
        var currentSettings = settingsStore.load()
        val initialProfile = tasteStore.load()
        val settingsLock = Any()

        val hostPort = createSpwHostPort()
        val engineExec = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(8),
            daemonFactory("spw-fm-engine")
        )
        val auxExec = ThreadPoolExecutor(
            1, 2, 30L, TimeUnit.SECONDS,
            LinkedBlockingQueue(16),
            daemonFactory("spw-fm-aux")
        )
        val artwork = FmArtworkLoader(
            coverProvider = { trackId -> hostPort.readCoverBytesAsync(trackId) },
            decodeExecutor = auxExec
        )
        val acousticExec = Executors.newSingleThreadExecutor(
            daemonFactory("spw-fm-acoustic", Thread.MIN_PRIORITY)
        )
        // spw-fm-io 为单线程 FIFO 写盘队列；停用时只允许 shutdown() 排空，禁止 shutdownNow()
        val ioExec = Executors.newSingleThreadExecutor(daemonFactory("spw-fm-io"))
        val scheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory("spw-fm-poll"))

        lateinit var controller: FmUiController
        lateinit var coordinator: FmSessionCoordinator
        fun collectWarnings(): List<String> = listOfNotNull(
            settingsStore.warning(),
            tasteStore.warning(),
            acousticStore.warning()
        )
        fun submitIo(block: () -> Unit) {
            try {
                ioExec.execute(block)
            } catch (_: RejectedExecutionException) {
                FmLog.warnOnce("io-rejected", "写入队列已关闭，忽略迟到保存请求")
            }
        }

        val acousticCoord = AcousticIndexCoordinator(
            extractor = SpwBassStreamExtractor(),
            store = acousticStore,
            fileStatProvider = ::readFileStat,
            workerExecutor = acousticExec,
            ioSubmit = ::submitIo,
            onStatusChanged = { st -> controller.updateAcousticStatus(st) },
            onStorageWarning = { controller.updateStorageWarnings(collectWarnings()) },
            onBatchPersisted = { coordinator.rebuildChannelsFromAcoustic() },
            initialEnabled = currentSettings.acousticIndexEnabled
        )

        coordinator = FmSessionCoordinator(
            hostPort = hostPort,
            engine = RecommendationEngine(),
            engineExecutor = engineExec,
            auxExecutor = auxExec,
            scheduler = scheduler,
            initialChannel = resolveInitialChannel(currentSettings.defaultChannelId),
            initialMode = currentSettings.defaultMode,
            initialProfile = initialProfile,
            acousticLookup = { key -> acousticCoord.lookup(key) },
            acousticWeightProvider = {
                synchronized(settingsLock) {
                    if (currentSettings.acousticIndexEnabled) currentSettings.acousticWeight else 0.0
                }
            },
            mergeSimilarGenresProvider = {
                synchronized(settingsLock) { currentSettings.mergeSimilarGenres }
            },
            timeOfDayEnabledProvider = {
                synchronized(settingsLock) { currentSettings.timeOfDayEnabled }
            },
            onStateChanged = { sessionState -> controller.applySessionState(sessionState) },
            onProfileChanged = { profile ->
                submitIo {
                    val saved = tasteStore.save(profile)
                    if (!saved) controller.updateStorageWarnings(collectWarnings())
                }
            },
            onChannelOrModeChanged = { channel, mode ->
                val updated = synchronized(settingsLock) {
                    currentSettings = currentSettings.copy(defaultChannelId = channel.id, defaultMode = mode)
                    currentSettings
                }
                controller.updateSettings(updated)
                submitIo {
                    val saved = settingsStore.save(updated)
                    if (!saved) controller.updateStorageWarnings(collectWarnings())
                }
            },
            onSnapshotLoaded = { snap -> acousticCoord.onLibraryUpdated(snap) },
            onPrefetchTrack = { track -> artwork.prefetch(track.id) }
        )
        val backupDialogOpen = AtomicBoolean(false)
        controller = FmUiController(
            onFirstOpen = { coordinator.ensureLoadedAndStart() },
            sessionProvider = { coordinator },
            onAcousticToggle = { enabled ->
                val updated = synchronized(settingsLock) {
                    currentSettings = currentSettings.copy(acousticIndexEnabled = enabled)
                    currentSettings
                }
                acousticCoord.setEnabled(enabled)
                coordinator.rebuildChannelsFromAcoustic()
                submitIo {
                    val saved = settingsStore.save(updated)
                    if (!saved) controller.updateStorageWarnings(collectWarnings())
                }
            },
            onAcousticPauseToggle = { acousticCoord.togglePause() },
            onMergeGenresToggle = { enabled ->
                val updated = synchronized(settingsLock) {
                    currentSettings = currentSettings.copy(mergeSimilarGenres = enabled)
                    currentSettings
                }
                coordinator.refreshLibrarySilent(notifyUser = false)
                submitIo {
                    val saved = settingsStore.save(updated)
                    if (!saved) controller.updateStorageWarnings(collectWarnings())
                }
            },
            onTimeOfDayToggle = { enabled ->
                val updated = synchronized(settingsLock) {
                    currentSettings = currentSettings.copy(timeOfDayEnabled = enabled)
                    currentSettings
                }
                submitIo {
                    val saved = settingsStore.save(updated)
                    if (!saved) controller.updateStorageWarnings(collectWarnings())
                }
            },
            onExportBackup = {
                if (!backupDialogOpen.compareAndSet(false, true)) return@FmUiController
                Thread({
                    try {
                        val target = FmProfileBackup.chooseSavePath() ?: return@Thread
                        val settingsSnap = synchronized(settingsLock) { currentSettings }
                        val profileSnap = coordinator.currentState().profile
                        val res = FmProfileBackup.exportToFile(target, settingsSnap, profileSnap)
                        if (res.isSuccess) {
                            coordinator.notifyMessage("喜好备份已导出")
                        } else {
                            FmLog.warn("导出喜好备份失败", res.exceptionOrNull())
                            coordinator.notifyMessage("备份导出失败，请检查目录权限")
                        }
                    } finally {
                        backupDialogOpen.set(false)
                    }
                }, "spw-fm-backup-export").apply { isDaemon = true }.start()
            },
            onImportBackup = {
                if (!backupDialogOpen.compareAndSet(false, true)) return@FmUiController
                Thread({
                    try {
                        val target = FmProfileBackup.chooseOpenPath() ?: return@Thread
                        val res = FmProfileBackup.importFromFile(target)
                        val pair = res.getOrElse { err ->
                            FmLog.warn("导入喜好备份失败", err)
                            coordinator.notifyMessage("备份文件无效或无法读取")
                            return@Thread
                        }
                        val (importedSettings, importedProfile) = pair
                        synchronized(settingsLock) { currentSettings = importedSettings }
                        controller.updateSettings(importedSettings)
                        acousticCoord.setEnabled(importedSettings.acousticIndexEnabled)
                        coordinator.rebuildChannelsFromAcoustic()
                        coordinator.applyImportedProfile(importedProfile)
                        coordinator.refreshLibrarySilent(notifyUser = false)
                        submitIo {
                            val saved = settingsStore.save(importedSettings)
                            if (!saved) controller.updateStorageWarnings(collectWarnings())
                        }
                    } finally {
                        backupDialogOpen.set(false)
                    }
                }, "spw-fm-backup-import").apply { isDaemon = true }.start()
            },
            onOnboardingCompleted = {
                val updated = synchronized(settingsLock) {
                    currentSettings = currentSettings.copy(onboardingCompleted = true)
                    currentSettings
                }
                submitIo {
                    val saved = settingsStore.save(updated)
                    if (!saved) controller.updateStorageWarnings(collectWarnings())
                }
            },
            onExportLogs = { exportLogs() },
            artworkLoader = artwork
        )
        controller.updateSettings(currentSettings)
        controller.updateStorageWarnings(collectWarnings())
        try {
            acousticExec.execute { acousticCoord.loadInitialCache() }
        } catch (_: RejectedExecutionException) {
            FmLog.warnOnce("acoustic-init-rejected", "声学缓存预加载任务被拒绝")
        }

        artworkLoader = artwork
        engineExecutor = engineExec
        auxExecutor = auxExec
        acousticExecutor = acousticExec
        ioExecutor = ioExec
        pollScheduler = scheduler
        sessionCoordinator = coordinator
        acousticCoordinator = acousticCoord
        activeCoordinator = coordinator
        activeController = controller

        val hooks = FmHooks(controller = controller)
        hooks.install()
        activeHooks = hooks

        optionalHostCall("注册宿主设置监听失败") {
            val mgr = WorkshopApi.manager.createConfigManager()
            controller.updateHostPreferences(FmHostPreferencesReader.read(mgr.getConfig()))
            val listener = Consumer<ConfigHelper> { config ->
                controller.updateHostPreferences(FmHostPreferencesReader.read(config))
            }
            configListener = listener
            configManager = mgr
            mgr.addConfigChangeListener(listener)
        }

        optionalHostCall("显示插件启动通知失败") {
            WorkshopApi.ui.toast(
                fmStatusMessage(hooks.installState),
                if (hooks.isEmbeddedActive) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning
            )
        }
        FmLog.info("Salt FM 启动结果：${hooks.installState}")
    }

    @Synchronized
    override fun stop() {
        FmLog.info("Salt FM 正在停止")
        val listener = configListener
        val manager = configManager
        val coordinator = sessionCoordinator
        val acousticCoord = acousticCoordinator
        val hooks = activeHooks
        val controller = activeController
        val engineExec = engineExecutor
        val auxExec = auxExecutor
        val acousticExec = acousticExecutor
        val ioExec = ioExecutor
        val scheduler = pollScheduler
        val artwork = artworkLoader

        configListener = null
        configManager = null
        sessionCoordinator = null
        acousticCoordinator = null
        activeCoordinator = null
        activeHooks = null
        activeController = null
        engineExecutor = null
        auxExecutor = null
        acousticExecutor = null
        ioExecutor = null
        pollScheduler = null
        artworkLoader = null

        releasePluginResources(
            "解除宿主设置监听失败" to { listener?.let { manager?.removeConfigChangeListener(it) } },
            "停止电台会话失败" to { coordinator?.close() },
            "停止声学索引器失败" to { acousticCoord?.close() },
            "解除界面 Hook 失败" to { hooks?.uninstall() },
            "释放控制器失败" to { controller?.dispose() },
            "关闭轮询线程失败" to { scheduler?.shutdownNow() },
            "关闭推荐线程失败" to { engineExec?.shutdownNow() },
            "关闭辅助线程失败" to { auxExec?.shutdownNow() },
            "关闭声学线程失败" to {
                if (acousticExec != null) {
                    acousticExec.shutdownNow()
                    acousticExec.awaitTermination(2, TimeUnit.SECONDS)
                }
            },
            "排空 IO 写入队列失败" to {
                if (ioExec != null) {
                    ioExec.shutdown()
                    if (!ioExec.awaitTermination(3, TimeUnit.SECONDS)) {
                        FmLog.warn("IO 写入队列排空超时")
                    }
                }
            },
            "清空封面缓存失败" to { artwork?.clear() }
        )
        FmLog.info("Salt FM 已停止")
    }

    companion object {
        @Volatile
        private var activeController: FmUiController? = null

        @Volatile
        private var activeCoordinator: FmSessionCoordinator? = null

        @Volatile
        private var activeHooks: FmHooks? = null

        internal fun onHostIsPlayingChanged(isPlaying: Boolean) {
            activeCoordinator?.onHostIsPlayingChanged(isPlaying)
        }

        internal fun onHostPlaybackEnded() {
            activeCoordinator?.onHostPlaybackEnded()
        }

        internal fun onHostPositionUpdated(positionMs: Long, forceEmit: Boolean) {
            activeCoordinator?.onHostPositionUpdated(positionMs, forceEmit)
        }

        private val exportingLogs = AtomicBoolean(false)

        @JvmStatic
        @JvmName("exportLogs")
        fun exportLogs() {
            if (!exportingLogs.compareAndSet(false, true)) {
                optionalHostCall("显示日志导出状态失败") {
                    WorkshopApi.ui.toast("正在导出日志，请稍候。", WorkshopApi.Ui.ToastType.Warning)
                }
                return
            }
            val worker = Thread({
                try {
                    FmLog.info("用户请求导出日志")
                    val result = FmLogExport.export()
                    if (result.revealFailure != null) {
                        FmLog.warn("日志已导出，但文件管理器打开失败", result.revealFailure)
                    }
                    optionalHostCall("显示日志导出结果失败") {
                        WorkshopApi.ui.toast(
                            if (result.revealFailure == null) "日志已导出，已在文件管理器中选中。"
                            else "日志已导出，但无法打开文件管理器。",
                            if (result.revealFailure == null) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning
                        )
                    }
                } catch (error: IOException) {
                    reportLogExportFailure(error)
                } catch (error: SecurityException) {
                    reportLogExportFailure(error)
                } finally {
                    exportingLogs.set(false)
                }
            }, "spw-fm-log-export").apply { isDaemon = true }
            try {
                worker.start()
            } catch (error: SecurityException) {
                exportingLogs.set(false)
                reportLogExportFailure(error)
            }
        }

        private fun reportLogExportFailure(error: Exception) {
            FmLog.warn("导出日志失败", error)
            optionalHostCall("显示日志导出失败通知失败") {
                WorkshopApi.ui.toast("日志导出失败，请检查数据目录权限与磁盘空间。", WorkshopApi.Ui.ToastType.Error)
            }
        }

        @JvmStatic
        @JvmName("openFeedback")
        fun openFeedback() {
            openBrowserPage(FEEDBACK_PAGE_URL, "无法打开浏览器，请手动访问 $FEEDBACK_PAGE_URL")
        }

        @JvmStatic
        @JvmName("checkForUpdates")
        fun checkForUpdates() {
            optionalHostCall("显示检查更新提示失败") {
                WorkshopApi.ui.toast("正在检查更新...", WorkshopApi.Ui.ToastType.Success)
            }
            Thread({
                var conn: HttpURLConnection? = null
                try {
                    conn = URI.create(LATEST_RELEASE_WEB_URL).toURL().openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 10_000
                    conn.setRequestProperty("User-Agent", BuildInfo.USER_AGENT)

                    val code = conn.responseCode
                    val location = conn.getHeaderField("Location").orEmpty().trim()
                    if (code !in 300..399 && code !in 200..299) {
                        optionalHostCall("显示更新状态失败") {
                            WorkshopApi.ui.toast("检查更新失败（HTTP $code）", WorkshopApi.Ui.ToastType.Warning)
                        }
                        return@Thread
                    }
                    val tag = extractTagFromReleaseLocation(location)
                    if (tag.isBlank()) {
                        optionalHostCall("显示更新状态失败") {
                            WorkshopApi.ui.toast("当前尚未发布正式版本（${BuildInfo.VERSION}）", WorkshopApi.Ui.ToastType.Warning)
                        }
                        return@Thread
                    }
                    if (!isRemoteNewer(tag, BuildInfo.VERSION)) {
                        optionalHostCall("显示更新状态失败") {
                            WorkshopApi.ui.toast("已是最新版本（${BuildInfo.VERSION}）", WorkshopApi.Ui.ToastType.Success)
                        }
                    } else {
                        val targetUrl = if (location.startsWith("http")) location else "$RELEASES_PAGE_URL/tag/$tag"
                        optionalHostCall("显示更新状态失败") {
                            WorkshopApi.ui.toast("发现新版本 $tag，正在打开发布页...", WorkshopApi.Ui.ToastType.Success)
                        }
                        openBrowserPage(targetUrl, "无法打开发布页，请手动访问 $RELEASES_PAGE_URL")
                    }
                } catch (error: IOException) {
                    FmLog.warn("检查更新失败", error)
                    optionalHostCall("显示更新失败通知失败") {
                        WorkshopApi.ui.toast("检查更新失败，请稍后重试。", WorkshopApi.Ui.ToastType.Error)
                    }
                } finally {
                    conn?.disconnect()
                }
            }, "spw-fm-update-check").apply { isDaemon = true }.start()
        }

        private fun openBrowserPage(url: String, failureMessage: String) {
            try {
                Desktop.getDesktop().browse(URI(url))
            } catch (error: IOException) {
                reportBrowserOpenFailure(error, failureMessage)
            } catch (error: UnsupportedOperationException) {
                reportBrowserOpenFailure(error, failureMessage)
            } catch (error: SecurityException) {
                reportBrowserOpenFailure(error, failureMessage)
            }
        }

        private fun reportBrowserOpenFailure(error: Exception, message: String) {
            FmLog.warn("打开浏览器失败", error)
            optionalHostCall("显示浏览器打开失败通知失败") {
                WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Warning)
            }
        }

        internal fun extractTagFromReleaseLocation(location: String): String {
            val marker = "/releases/tag/"
            val idx = location.indexOf(marker)
            if (idx < 0) return ""
            return location.substring(idx + marker.length)
                .substringBefore('?')
                .substringBefore('#')
                .trim()
        }

        internal fun isRemoteNewer(remoteTag: String, currentVersion: String): Boolean {
            val r = parseSemVer(remoteTag)
            val c = parseSemVer(currentVersion)
            if (r == null || c == null) {
                val rn = remoteTag.removePrefix("v").removePrefix("V").trim()
                val cn = currentVersion.removePrefix("v").removePrefix("V").trim()
                return rn.isNotEmpty() && !rn.equals(cn, ignoreCase = true)
            }
            for (i in 0 until 3) {
                if (r.core[i] != c.core[i]) return r.core[i] > c.core[i]
            }
            return r.preRelease.isEmpty() && c.preRelease.isNotEmpty()
        }

        private data class SemVer(val core: IntArray, val preRelease: String)

        private fun parseSemVer(raw: String): SemVer? {
            val clean = raw.trim().removePrefix("v").removePrefix("V")
            if (clean.isEmpty()) return null
            val parts = clean.split('-', limit = 2)
            val nums = parts[0].split('.').mapNotNull { it.toIntOrNull() }
            if (nums.isEmpty()) return null
            val core = intArrayOf(
                nums.getOrElse(0) { 0 },
                nums.getOrElse(1) { 0 },
                nums.getOrElse(2) { 0 }
            )
            return SemVer(core, parts.getOrElse(1) { "" })
        }

        private const val LATEST_RELEASE_WEB_URL = "https://github.com/Justmeowmeow/spw-fm/releases/latest"
        private const val RELEASES_PAGE_URL = "https://github.com/Justmeowmeow/spw-fm/releases"
        private const val FEEDBACK_PAGE_URL = "https://github.com/Justmeowmeow/spw-fm/issues"
    }
}
