package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import kotlinx.coroutines.delay

/** 统一绑定同一个 InteractionSource 的无波纹点击，确保 hovered / pressed 反馈真正生效。 */
internal fun Modifier.fmClickable(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier = this.clickable(
    interactionSource = interactionSource,
    indication = null,
    enabled = enabled,
    onClick = onClick
)

/** 按压微缩反馈修饰符（尊重减少动效偏好）。 */
@Composable
internal fun Modifier.fmPressScale(
    pressed: Boolean,
    pressedScale: Float = 0.94f
): Modifier {
    val reduced = LocalFmReducedMotion.current
    val scale by animateFloatAsState(
        targetValue = if (pressed && !reduced) pressedScale else 1f,
        animationSpec = fmTween(90)
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

private class CenteredTooltipPositionProvider(
    private val above: Boolean,
    private val gapPx: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val rawX = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
        val maxX = (windowSize.width - popupContentSize.width - 8).coerceAtLeast(8)
        val x = rawX.coerceIn(8, maxX)
        val yAbove = anchorBounds.top - popupContentSize.height - gapPx
        val yBelow = anchorBounds.bottom + gapPx
        val y = when {
            above && yAbove >= 8 -> yAbove
            !above && yBelow + popupContentSize.height <= windowSize.height - 8 -> yBelow
            yAbove >= 8 -> yAbove
            else -> yBelow.coerceAtLeast(8)
        }
        return IntOffset(x, y)
    }
}

/**
 * 悬浮 0.5 秒后出现的轻巧提示气泡；移出或按下时立即隐藏，不抢占焦点，不阻断点击。
 */
@Composable
internal fun FmTooltipBox(
    tooltip: String,
    palette: FmPalette,
    above: Boolean = true,
    delayMs: Long = 500L,
    modifier: Modifier = Modifier,
    content: @Composable (MutableInteractionSource) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(isHovered, isPressed, tooltip) {
        if (isHovered && !isPressed && tooltip.isNotBlank()) {
            delay(delayMs)
            visible = true
        } else {
            visible = false
        }
    }

    val gapPx = with(LocalDensity.current) { 8.dp.roundToPx() }
    val positionProvider = remember(above, gapPx) { CenteredTooltipPositionProvider(above, gapPx) }

    Box(modifier = modifier) {
        content(interactionSource)
        if (visible && tooltip.isNotBlank()) {
            Popup(
                popupPositionProvider = positionProvider,
                properties = PopupProperties(focusable = false)
            ) {
                AnimatedVisibility(
                    visibleState = fmVisibilityState(true),
                    enter = fadeIn(fmTween(120)),
                    exit = fadeOut(fmTween(80))
                ) {
                    Box(
                        modifier = Modifier
                            .shadow(6.dp, RoundedCornerShape(8.dp))
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.toastBg)
                            .border(1.dp, palette.toastBorder, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = tooltip,
                            style = SaltTheme.textStyles.main.copy(
                                fontSize = 11.5.sp,
                                letterSpacing = 0.25.sp,
                                lineHeight = 16.sp
                            ),
                            color = palette.toastText,
                            maxLines = 2
                        )
                    }
                }
            }
        }
    }
}

/** 紧凑单行二次确认条（Popconfirm），简短直接不臃肿。 */
@Composable
internal fun FmPopconfirmBubble(
    prompt: String,
    palette: FmPalette,
    confirmText: String = "确定",
    cancelText: String = "取消",
    dangerous: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accentBg = if (dangerous) palette.danger else palette.accent
    val shape = RoundedCornerShape(10.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(palette.elevatedBg)
            .border(1.dp, if (dangerous) palette.danger.copy(alpha = 0.35f) else palette.accentBorder, shape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = prompt,
            modifier = Modifier.weight(1f),
            style = SaltTheme.textStyles.main.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.15.sp
            ),
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        FmPopconfirmButton(
            label = cancelText,
            background = palette.subtleBg,
            hoverBackground = palette.hoverBg,
            pressedBackground = palette.border,
            borderColor = palette.borderSubtle,
            textColor = palette.textSecondary,
            onClick = onDismiss
        )
        FmPopconfirmButton(
            label = confirmText,
            background = accentBg,
            hoverBackground = accentBg.copy(alpha = 0.88f),
            pressedBackground = accentBg.copy(alpha = 0.74f),
            borderColor = Color.Transparent,
            textColor = Color.White,
            onClick = onConfirm
        )
    }
}

@Composable
private fun FmPopconfirmButton(
    label: String,
    background: Color,
    hoverBackground: Color,
    pressedBackground: Color,
    borderColor: Color,
    textColor: Color,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val shape = RoundedCornerShape(7.dp)
    val fill = when {
        pressed -> pressedBackground
        hovered -> hoverBackground
        else -> background
    }

    Box(
        modifier = Modifier
            .fmPressScale(pressed, 0.93f)
            .clip(shape)
            .background(fill)
            .border(1.dp, borderColor, shape)
            .hoverable(interactionSource)
            .fmClickable(interactionSource, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = SaltTheme.textStyles.main.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.2.sp
            ),
            color = textColor
        )
    }
}
