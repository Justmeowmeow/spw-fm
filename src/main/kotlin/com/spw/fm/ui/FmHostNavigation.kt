package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.screen.TitleBarButton

@Composable
internal fun rememberHostNavigator(): Any? {
    val localNav = remember {
        runCatching {
            val cls = Class.forName(SpwHostSymbols.APP_NAVIGATION_CLASS)
            cls.getMethod("getLocalNavigator").invoke(null) as? CompositionLocal<*>
        }.onFailure { err ->
            FmLog.warnOnce("host-local-navigator", "获取宿主 LocalNavigator 失败", err)
        }.getOrNull()
    } ?: return null
    return localNav.current
}

@Composable
internal fun rememberCurrentHostRoute(): Any? {
    val navigator = rememberHostNavigator() ?: return null
    return runCatching {
        val backStack = navigator.javaClass.getMethod("getNavBackStack").invoke(navigator) as? List<*>
        backStack?.lastOrNull()
    }.getOrNull()
}

@Suppress("UNCHECKED_CAST")
private fun nudgeHostNavBackStack(navigator: Any) {
    runCatching {
        val backStack = navigator.javaClass.getMethod("getNavBackStack").invoke(navigator) as? MutableList<Any?> ?: return
        if (backStack.isNotEmpty()) {
            val last = backStack[backStack.lastIndex]
            Snapshot.withMutableSnapshot {
                backStack.add(last)
                backStack.removeAt(backStack.lastIndex)
            }
        }
    }
}

private fun notifyOtherPluginsToLeave(navigator: Any) {
    runCatching {
        val backStack = navigator.javaClass.getMethod("getNavBackStack").invoke(navigator) as? List<*> ?: return
        val current = backStack.lastOrNull() ?: return
        val routeCls = Class.forName(SpwHostSymbols.SCREEN_ROUTE_CLASS, false, navigator.javaClass.classLoader)
        val navigateMethod = navigator.javaClass.getMethod("navigate", routeCls)
        FmHooks.isSelfNavigationDispatching = true
        try {
            navigateMethod.invoke(navigator, current)
        } finally {
            FmHooks.isSelfNavigationDispatching = false
        }
    }
}

@Composable
internal fun HostSidebarSelectionSync(isOpen: Boolean, openTriggerSeq: Int = 0) {
    val navigator = rememberHostNavigator()
    var lastObservedOpen by remember { mutableStateOf(isOpen) }
    var lastObservedSeq by remember { mutableStateOf(openTriggerSeq) }
    LaunchedEffect(isOpen, openTriggerSeq, navigator) {
        val openedOrReopened = isOpen && (!lastObservedOpen || openTriggerSeq != lastObservedSeq)
        val closed = !isOpen && lastObservedOpen
        if (navigator != null && (openedOrReopened || closed)) {
            lastObservedOpen = isOpen
            lastObservedSeq = openTriggerSeq
            if (openedOrReopened) {
                notifyOtherPluginsToLeave(navigator)
            }
            nudgeHostNavBackStack(navigator)
        }
    }
}

/** 侧栏「Salt FM」入口，像素对齐 SPW 原生 SidebarItemLayout。 */
@Composable
internal fun FmSidebarEntry(
    selected: Boolean,
    onClick: () -> Unit,
    onHostRouteChanged: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val palette = rememberFmPalette()

    val currentHostRoute = rememberCurrentHostRoute()
    var routeWhenOpened by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(selected) {
        routeWhenOpened = if (selected) currentHostRoute else null
    }
    LaunchedEffect(currentHostRoute) {
        if (selected && routeWhenOpened != null && currentHostRoute != routeWhenOpened) {
            onHostRouteChanged()
        }
    }

    val sidebarStyle = rememberHostSidebarStyle(palette)
    val labelColor = if (selected) sidebarStyle.selectedTextColor else sidebarStyle.textColor
    val labelStyle = if (selected) sidebarStyle.selectedTextStyle else sidebarStyle.textStyle
    val dimens = SaltTheme.dimens
    val iconColor = SaltTheme.colors.highlight

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = dimens.padding, vertical = 2.dp)
            .clip(SaltTheme.shapes.medium)
            .background(if (selected) sidebarStyle.selectedBg else Color.Transparent)
            .heightIn(min = 36.dp, max = 36.dp)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(28.dp),
                contentAlignment = Alignment.Center
            ) {
                FmRadioIcon(size = dimens.itemIcon, color = iconColor)
            }
            Spacer(Modifier.width(dimens.padding))
            Text(
                text = "Salt FM",
                modifier = Modifier.weight(1f),
                color = labelColor,
                style = labelStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        AnimatedVisibility(
            visibleState = fmVisibilityState(selected && sidebarStyle.showIndicator),
            enter = fadeIn(fmTween(150)) + expandVertically(fmTween(160), expandFrom = Alignment.CenterVertically),
            exit = shrinkVertically(fmTween(130), shrinkTowards = Alignment.CenterVertically) + fadeOut(fmTween(130)),
            modifier = Modifier.align(Alignment.CenterStart)
        ) {
            Spacer(
                modifier = Modifier
                    .size(width = 3.dp, height = 16.dp)
                    .clip(CircleShape)
                    .background(SaltTheme.colors.highlight)
            )
        }
    }
}

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun FmTopBarEntry(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    TitleBarButton(
        onClick = onClick,
        modifier = modifier
    ) {
        FmRadioIcon(size = SaltTheme.dimens.itemIcon, color = SaltTheme.colors.text)
    }
}
