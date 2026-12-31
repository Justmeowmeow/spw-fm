package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput

/** 隐藏底层宿主内容并阻断键盘焦点进入（Tab / 方向键不会穿透到不可见的 SPW 页面）。 */
internal fun Modifier.isolateHiddenHostFocus(hidden: Boolean): Modifier =
    if (!hidden) {
        this
    } else {
        this.alpha(0f)
            .focusProperties {
                canFocus = false
                onEnter = { cancelFocusChange() }
            }
            .focusGroup()
    }

/** 将键盘焦点限制在当前浮层内，防止逃逸到底层宿主控件。 */
internal fun Modifier.trapOverlayFocus(): Modifier =
    this.focusProperties {
        onExit = { cancelFocusChange() }
    }.focusGroup()

/** 放在内容之前的兄弟节点，仅吞掉空白区域的指针事件，避免阻断子控件点击与拖动。 */
@Composable
internal fun BoxScope.HostInputShield() {
    Box(
        Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent().changes.forEach { it.consume() }
                }
            }
        }
    )
}
