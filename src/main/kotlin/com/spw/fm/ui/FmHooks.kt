@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hook 回调安全舱：隔离非预期的宿主反射/链接或运行时异常，绝不拖垮 SPW 宿主。
 * 严禁吞掉非 LinkageError 的 JVM Error（如 OutOfMemoryError）。
 */
internal inline fun safeHookBefore(tag: String, block: () -> Unit) {
    try {
        block()
    } catch (error: Exception) {
        FmLog.warnOnce("hook-guard:$tag", "宿主 Hook 回调已安全降级：$tag", error)
    } catch (error: LinkageError) {
        FmLog.warnOnce("hook-guard-link:$tag", "宿主 Hook 回调接口不兼容已降级：$tag", error)
    }
}

internal inline fun <T> safeHookCall(tag: String, default: T, block: () -> T): T = try {
    block()
} catch (error: Exception) {
    FmLog.warnOnce("hook-guard:$tag", "宿主 Hook 回调已安全降级：$tag", error)
    default
} catch (error: LinkageError) {
    FmLog.warnOnce("hook-guard-link:$tag", "宿主 Hook 回调接口不兼容已降级：$tag", error)
    default
}

/**
 * SPW 1.21.0 左侧栏与主内容区原生 Compose UI Hook 管理器。
 * 全部混淆符号均从 [SpwHostSymbols] 读取，释放由 [HookLifetime] 锁外逆序完成。
 */
internal class FmHooks(
    private val controller: FmUiController
) {
    private val hookLifetime = HookLifetime()
    private val hostContentHideHookAttempted = AtomicBoolean(false)

    private fun own(handle: HookHandle, update: () -> Unit = {}): Boolean =
        hookLifetime.add({ handle.unhook() }, update)

    internal enum class InstallState { INACTIVE, PERMISSION_DENIED, HOOK_FAILED, ACTIVE }

    @Volatile
    internal var installState: InstallState = InstallState.INACTIVE
        private set

    val isEmbeddedActive: Boolean get() = installState == InstallState.ACTIVE

    @Volatile
    private var appNavHookInstalled: Boolean = false

    var sidebarHookInstalled: Boolean by mutableStateOf(false)
        private set

    var topBarHookInstalled: Boolean by mutableStateOf(false)
        private set

    fun install() {
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            hookLifetime.commit { installState = InstallState.PERMISSION_DENIED }
            FmLog.warn("未授予 CLASS_TRANSFORM 权限，内嵌原生 UI 未启用。")
            return
        }

        if (!hookLifetime.commit { installState = InstallState.HOOK_FAILED }) return
        val registrar = WorkshopApi.hookRegistrar
        val sym = SpwHostSymbols.resolved()

        // 1. 主内容区叠加层（priority = 100 高于默认 50，避免遮盖其他插件页面）
        val appNavResult = runCatching {
            registrar.afterComposable(
                className = SpwHostSymbols.APP_NAVIGATION_CLASS,
                methodName = SpwHostSymbols.APP_NAVIGATION_METHOD,
                inClass = sym.navContentSingletonClass,
                priority = 100
            ) {
                FmHostOverlay(
                    controller = controller,
                    startInsetDp = 0f,
                    onEnsureHostHideHook = ::ensureHostContentHideHookInstalled
                )
            }
        }

        if (appNavResult.isSuccess) {
            if (!own(appNavResult.getOrThrow()) {
                    appNavHookInstalled = true
                    installState = InstallState.ACTIVE
                }) return
        } else {
            FmLog.warn("AppNavigation Hook 安装失败，回退尝试 NavigationContent", appNavResult.exceptionOrNull())
            val navContentResult = runCatching {
                registrar.afterComposable(
                    className = sym.navContentClass,
                    methodName = sym.navContentMethod,
                    inClass = sym.mainSurfaceClass,
                    parameterTypes = listOf(
                        "dev.chrisbanes.haze.HazeState",
                        "androidx.compose.ui.Modifier",
                        "float",
                        "float"
                    ),
                    priority = 50
                ) { call ->
                    val startInsetDp = safeHookCall("nav-inset", 0f) {
                        (call.getArgument(2) as? Number)?.toFloat()?.coerceAtLeast(0f) ?: 0f
                    }
                    FmHostOverlay(
                        controller = controller,
                        startInsetDp = startInsetDp,
                        onEnsureHostHideHook = ::ensureHostContentHideHookInstalled
                    )
                }
            }
            navContentResult.onSuccess { handle ->
                if (!own(handle) { installState = InstallState.ACTIVE }) return
            }.onFailure { err ->
                FmLog.warn("主内容区 Hook 安装失败", err)
                return
            }
        }

        // 2a. 侧栏入口挂载于原生「音乐库」路由项之后（使用 afterComposable 与 Aura 等插件的 replaceComposable 共存）
        runCatching {
            val routeItemClass = Class.forName(sym.sidebarRouteItemClass)
            val routeGetter = routeItemClass.getMethod(sym.sidebarRouteGetter)
            val musicLibraryRouteClass = Class.forName(SpwHostSymbols.MUSIC_LIBRARY_ROUTE_CLASS)
            registrar.afterComposable(
                className = sym.sidebarClass,
                methodName = sym.sidebarRouteItemMethod,
                inClass = sym.sidebarItemsContentClass,
                parameterTypes = listOf(sym.sidebarRouteItemClass),
                priority = 100
            ) { call ->
                val isMusicLibrary = safeHookCall("sidebar-route-match", false) {
                    val routeItem = call.getArgument(0)
                    routeItem != null && musicLibraryRouteClass.isInstance(routeGetter.invoke(routeItem))
                }
                if (isMusicLibrary) {
                    CompositionLocalProvider(LocalFmReducedMotion provides controller.hostPreferences.reduceMotion) {
                        if (controller.showSidebarEntry) {
                            FmSidebarEntry(
                                selected = controller.isOpen,
                                onClick = {
                                    ensureHostContentHideHookInstalled()
                                    controller.open()
                                },
                                onHostRouteChanged = { controller.close() }
                            )
                        }
                    }
                }
            }
        }.onSuccess { handle ->
            own(handle) { Snapshot.withMutableSnapshot { sidebarHookInstalled = true } }
            FmLog.info("左侧栏入口 Hook 安装成功。")
        }.onFailure { err ->
            FmLog.warn("左侧栏入口 Hook 安装失败，回退顶栏入口", err)
        }

        // 2b. 顶栏入口（用户关闭侧栏入口或侧栏 Hook 失败时生效）
        runCatching {
            registrar.afterComposable(
                className = sym.debugCaptionButtonClass,
                methodName = sym.debugCaptionButtonMethod,
                inClass = sym.captionButtonsClass,
                parameterTypes = emptyList()
            ) {
                CompositionLocalProvider(LocalFmReducedMotion provides controller.hostPreferences.reduceMotion) {
                    if (!controller.showSidebarEntry || !sidebarHookInstalled) {
                        FmTopBarEntry(
                            onClick = {
                                ensureHostContentHideHookInstalled()
                                controller.open()
                            }
                        )
                    }
                }
            }
        }.onSuccess { handle ->
            own(handle) { Snapshot.withMutableSnapshot { topBarHookInstalled = true } }
            FmLog.info("顶部标题栏入口 Hook 安装成功。")
        }.onFailure { err ->
            FmLog.warn("顶部标题栏入口 Hook 安装失败", err)
        }

        // 3. 路由联动（priority = 200）：back 优先关闭 Popover，不直接退出插件页
        listOf(
            "navigate" to listOf(SpwHostSymbols.SCREEN_ROUTE_CLASS),
            "replace" to listOf(SpwHostSymbols.SCREEN_ROUTE_CLASS),
            "forward" to emptyList()
        ).forEach { (navMethod, paramTypes) ->
            runCatching {
                registrar.hookMethod(
                    className = SpwHostSymbols.NAVIGATOR_CLASS,
                    methodName = navMethod,
                    parameterTypes = paramTypes,
                    priority = 200
                ) {
                    before {
                        safeHookBefore("navigator:$navMethod") {
                            if (!isSelfNavigationDispatching && controller.hasAnyOpenLayer) {
                                controller.close()
                            }
                        }
                    }
                }
            }.onSuccess { own(it) }
                .onFailure { err -> FmLog.warn("Navigator.$navMethod Hook 失败", err) }
        }

        runCatching {
            registrar.hookMethod(
                className = SpwHostSymbols.NAVIGATOR_CLASS,
                methodName = "back",
                parameterTypes = emptyList(),
                priority = 200
            ) {
                before { param ->
                    safeHookBefore("navigator:back") {
                        if (!isSelfNavigationDispatching) {
                            when {
                                controller.showOnboarding -> {
                                    param.setResult(null)
                                    controller.dismissOnboarding(markCompleted = true)
                                }
                                controller.showChannelDrawer -> {
                                    param.setResult(null)
                                    controller.closeChannelDrawer()
                                }
                                controller.showSleepTimerOverlay -> {
                                    param.setResult(null)
                                    controller.closeSleepTimerOverlay()
                                }
                                controller.showHistoryOverlay -> {
                                    param.setResult(null)
                                    controller.closeHistoryOverlay()
                                }
                                controller.showSettingsOverlay -> {
                                    param.setResult(null)
                                    controller.closeSettingsOverlay()
                                }
                                controller.isOpen -> {
                                    controller.close()
                                }
                            }
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("Navigator.back Hook 失败", err) }

        // 4. 侧栏单选互斥（全部 4 个 Hook 均必须检查 !bypassSidebarStyleMask）
        runCatching {
            registrar.hookMethod(
                className = sym.sidebarItemStyleClass,
                methodName = sym.sidebarStyleBgMethod,
                parameterTypes = listOf("boolean", "boolean")
            ) {
                before { param ->
                    safeHookBefore("sidebar-style:bg") {
                        val fmOpen = controller.isOpen
                        if (fmOpen && !bypassSidebarStyleMask && param.args.size >= 2 && param.args[0] == true) {
                            if (param.args[1] != true) {
                                param.setResult(16L) // Color.Unspecified
                            } else {
                                param.args[0] = false
                            }
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("SidebarItemStyle 背景 Hook 失败", err) }

        runCatching {
            registrar.hookMethod(
                className = sym.sidebarItemStyleClass,
                methodName = sym.sidebarStyleTextColorMethod,
                parameterTypes = listOf("boolean")
            ) {
                before { param ->
                    safeHookBefore("sidebar-style:textColor") {
                        val fmOpen = controller.isOpen
                        if (fmOpen && !bypassSidebarStyleMask && param.args.isNotEmpty() && param.args[0] == true) {
                            param.args[0] = false
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("SidebarItemStyle 文字色 Hook 失败", err) }

        runCatching {
            registrar.hookMethod(
                className = sym.sidebarItemStyleClass,
                methodName = sym.sidebarStyleTextStyleMethod,
                parameterTypes = listOf("boolean")
            ) {
                before { param ->
                    safeHookBefore("sidebar-style:textStyle") {
                        val fmOpen = controller.isOpen
                        if (fmOpen && !bypassSidebarStyleMask && param.args.isNotEmpty() && param.args[0] == true) {
                            param.args[0] = false
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("SidebarItemStyle 字体样式 Hook 失败", err) }

        runCatching {
            registrar.hookMethod(
                className = sym.sidebarItemStyleClass,
                methodName = sym.sidebarStyleIndicatorMethod,
                parameterTypes = emptyList()
            ) {
                before { param ->
                    safeHookBefore("sidebar-style:indicator") {
                        val fmOpen = controller.isOpen
                        if (fmOpen && !bypassSidebarStyleMask) {
                            param.setResult(false)
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("SidebarItemStyle 蓝条指示器 Hook 失败", err) }

        // 5. 原生播放条 / 快捷键 / 媒体键切歌联动：电台激活时接管 next() 并静默禁用 previous()
        runCatching {
            registrar.hookMethod(
                className = SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS,
                methodName = "next",
                parameterTypes = emptyList(),
                priority = 100
            ) {
                before { param ->
                    safeHookBefore("playback:next") {
                        if (controller.isRadioActive) {
                            param.setResult(null)
                            controller.skipNext()
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("PlaybackController.next Hook 失败", err) }

        runCatching {
            registrar.hookMethod(
                className = SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS,
                methodName = "previous",
                parameterTypes = emptyList(),
                priority = 100
            ) {
                before { param ->
                    safeHookBefore("playback:previous") {
                        if (controller.isRadioActive) {
                            param.setResult(null)
                        }
                    }
                }
            }
        }.onSuccess { own(it) }
            .onFailure { err -> FmLog.warn("PlaybackController.previous Hook 失败", err) }
    }

    /** 延迟安装透明隐藏 Hook：仅在首次打开页面时转换唯一外层调用点，避免干扰授权弹窗。 */
    @OptIn(InternalComposeApi::class)
    fun ensureHostContentHideHookInstalled() {
        if (!isEmbeddedActive || !appNavHookInstalled || !hostContentHideHookAttempted.compareAndSet(false, true)) return
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) return

        runCatching {
            val appNavigationMethod = Class.forName(SpwHostSymbols.APP_NAVIGATION_CLASS).getMethod(
                SpwHostSymbols.APP_NAVIGATION_METHOD,
                Composer::class.java,
                Int::class.javaPrimitiveType
            )
            WorkshopApi.hookRegistrar.replaceComposable(
                className = SpwHostSymbols.APP_NAVIGATION_CLASS,
                methodName = SpwHostSymbols.APP_NAVIGATION_METHOD,
                inClass = SpwHostSymbols.resolved().navContentSingletonClass,
                parameterTypes = emptyList(),
                priority = 100
            ) {
                // 在组合体内读取 owner，确保 commit 后触发 SideEffect 重跑，避免竞态
                val activeOwner = hostContentHideOwner
                SideEffect {
                    if (activeOwner === this@FmHooks && hostContentHideRenderedOwner !== this@FmHooks) {
                        hostContentHideRenderedOwner = this@FmHooks
                    }
                }
                Box(Modifier.fillMaxSize().isolateHiddenHostFocus(controller.isOpen)) {
                    appNavigationMethod.invoke(null, currentComposer, 0)
                }
            }
        }.onSuccess { handle ->
            own(handle) {
                Snapshot.withMutableSnapshot { hostContentHideOwner = this@FmHooks }
            }
            FmLog.info("主路由透明隐藏 Hook 安装成功。")
        }.onFailure { err ->
            hookLifetime.commit {
                Snapshot.withMutableSnapshot {
                    if (hostContentHideOwner === this@FmHooks) hostContentHideOwner = null
                    if (hostContentHideRenderedOwner === this@FmHooks) hostContentHideRenderedOwner = null
                }
            }
            FmLog.warn("主路由透明隐藏 Hook 安装失败，回退不透明画布模式", err)
        }
    }

    fun uninstall() {
        hookLifetime.close {
            installState = InstallState.INACTIVE
            appNavHookInstalled = false
            Snapshot.withMutableSnapshot {
                sidebarHookInstalled = false
                topBarHookInstalled = false
                if (hostContentHideOwner === this@FmHooks) hostContentHideOwner = null
                if (hostContentHideRenderedOwner === this@FmHooks) hostContentHideRenderedOwner = null
            }
        }
    }

    companion object {
        @Volatile
        internal var isSelfNavigationDispatching: Boolean = false

        @Volatile
        internal var bypassSidebarStyleMask: Boolean = false

        private var hostContentHideOwner: FmHooks? by mutableStateOf(null)
        private var hostContentHideRenderedOwner: FmHooks? by mutableStateOf(null)

        internal val isHostContentHiddenHookActive: Boolean
            get() = hostContentHideOwner != null && hostContentHideRenderedOwner === hostContentHideOwner
    }
}

@Composable
internal fun FmHostOverlay(
    controller: FmUiController,
    startInsetDp: Float,
    onEnsureHostHideHook: () -> Unit = {}
) {
    val focusManager = LocalFocusManager.current
    LaunchedEffect(controller.isOpen) {
        if (controller.isOpen) onEnsureHostHideHook()
    }
    LaunchedEffect(controller.isOpen, controller.openTriggerSeq) {
        if (controller.isOpen) {
            focusManager.clearFocus(force = true)
        }
    }
    CompositionLocalProvider(LocalFmReducedMotion provides controller.hostPreferences.reduceMotion) {
        HostSidebarSelectionSync(isOpen = controller.isOpen, openTriggerSeq = controller.openTriggerSeq)
        if (controller.isOpen) {
            val reduced = LocalFmReducedMotion.current
            val enterState = remember(reduced) {
                MutableTransitionState(reduced).apply { targetState = true }
            }
            AnimatedVisibility(
                visibleState = enterState,
                enter = fadeIn(fmTween(180)) + slideInVertically(fmTween(210)) { it / 28 },
                exit = ExitTransition.None
            ) {
                FmScreen(controller = controller, startInsetDp = startInsetDp)
            }
        }
    }
}
