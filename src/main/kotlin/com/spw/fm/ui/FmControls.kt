package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/** 统一圆形纯图标四键：[♥] [▶/⏸] [⏭] [🗑]，让图标说话。 */
@Composable
internal fun FmTransportControls(
    hasTrack: Boolean,
    hasPool: Boolean,
    isPlaying: Boolean,
    isHearted: Boolean,
    palette: FmPalette,
    onToggleHeart: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onTrash: () -> Unit,
    modifier: Modifier = Modifier
) {
    val reduced = LocalFmReducedMotion.current
    var heartPop by remember { mutableStateOf(false) }
    LaunchedEffect(isHearted) {
        if (isHearted && !reduced) {
            heartPop = true
            kotlinx.coroutines.delay(140L)
            heartPop = false
        } else {
            heartPop = false
        }
    }
    val heartScale by animateFloatAsState(
        targetValue = if (heartPop) 1.24f else 1f,
        animationSpec = if (reduced) snap() else spring(
            dampingRatio = 0.45f,
            stiffness = Spring.StiffnessMedium
        )
    )

    Row(
        modifier = modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FmTooltipBox(
            tooltip = if (isHearted) "取消红心" else "加入红心电台",
            palette = palette
        ) { source ->
            val hovered by source.collectIsHoveredAsState()
            val pressed by source.collectIsPressedAsState()
            val bg by animateColorAsState(
                targetValue = when {
                    isHearted -> palette.heartSoft
                    hovered -> palette.hoverBg
                    else -> palette.subtleBg
                },
                animationSpec = fmTween(130)
            )
            val tint by animateColorAsState(
                targetValue = when {
                    isHearted -> palette.heart
                    hovered -> palette.textPrimary
                    else -> palette.textSecondary
                },
                animationSpec = fmTween(130)
            )
            FmCircleIconButton(
                enabled = hasTrack,
                background = bg,
                border = if (isHearted) BorderStroke(1.dp, palette.heart.copy(alpha = 0.28f))
                else BorderStroke(1.dp, if (hovered) palette.border else palette.borderSubtle),
                interactionSource = source,
                pressed = pressed,
                onClick = onToggleHeart
            ) {
                Box(
                    Modifier.graphicsLayer {
                        scaleX = heartScale
                        scaleY = heartScale
                    }
                ) {
                    FmHeartIcon(filled = isHearted, size = 20.dp, color = tint)
                }
            }
        }

        FmTooltipBox(
            tooltip = if (isPlaying) "暂停" else "播放",
            palette = palette
        ) { source ->
            val hovered by source.collectIsHoveredAsState()
            val pressed by source.collectIsPressedAsState()
            val bg by animateColorAsState(
                targetValue = when {
                    pressed && hasTrack -> palette.accent.copy(alpha = 0.76f)
                    hovered && hasTrack -> palette.accent.copy(alpha = 0.88f)
                    else -> palette.accent
                },
                animationSpec = fmTween(100)
            )
            Box(
                modifier = Modifier
                    .fmPressScale(pressed, 0.91f)
                    .size(56.dp)
                    .alpha(if (hasTrack) 1f else 0.45f)
                    .clip(CircleShape)
                    .background(bg)
                    .hoverable(source)
                    .fmClickable(source, enabled = hasTrack, onClick = onTogglePlayPause),
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = isPlaying,
                    transitionSpec = {
                        val ms = if (reduced) 0 else 120
                        (fadeIn(tween(ms)) + scaleIn(tween(ms), initialScale = 0.84f)) togetherWith
                            (fadeOut(tween(ms)) + scaleOut(tween(ms), targetScale = 0.84f))
                    }
                ) { playing ->
                    if (playing) {
                        FmPauseIcon(size = 22.dp, color = Color.White)
                    } else {
                        FmPlayIcon(size = 22.dp, color = Color.White)
                    }
                }
            }
        }

        FmTooltipBox(tooltip = "下一首", palette = palette) { source ->
            val hovered by source.collectIsHoveredAsState()
            val pressed by source.collectIsPressedAsState()
            val bg by animateColorAsState(
                targetValue = if (hovered && hasPool) palette.hoverBg else palette.subtleBg,
                animationSpec = fmTween(130)
            )
            FmCircleIconButton(
                enabled = hasPool,
                background = bg,
                border = BorderStroke(1.dp, if (hovered && hasPool) palette.border else palette.borderSubtle),
                interactionSource = source,
                pressed = pressed,
                onClick = onSkipNext
            ) {
                FmSkipNextIcon(
                    size = 20.dp,
                    color = if (hovered && hasPool) palette.textPrimary else palette.textSecondary
                )
            }
        }

        FmTooltipBox(tooltip = "不再播放", palette = palette) { source ->
            val hovered by source.collectIsHoveredAsState()
            val pressed by source.collectIsPressedAsState()
            val bg by animateColorAsState(
                targetValue = if (hovered && hasTrack) palette.dangerSoft else palette.subtleBg,
                animationSpec = fmTween(130)
            )
            FmCircleIconButton(
                enabled = hasTrack,
                background = bg,
                border = BorderStroke(
                    1.dp,
                    if (hovered && hasTrack) palette.danger.copy(alpha = 0.35f) else palette.borderSubtle
                ),
                interactionSource = source,
                pressed = pressed,
                onClick = onTrash
            ) {
                FmTrashIcon(
                    size = 20.dp,
                    color = if (hovered && hasTrack) palette.danger else palette.textSecondary
                )
            }
        }
    }
}

@Composable
private fun FmCircleIconButton(
    enabled: Boolean,
    background: Color,
    border: BorderStroke?,
    interactionSource: MutableInteractionSource,
    pressed: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val base = Modifier
        .fmPressScale(pressed, 0.92f)
        .size(44.dp)
        .alpha(if (enabled) 1f else 0.4f)
        .clip(CircleShape)
        .background(background)
    val mod = if (border != null) base.border(border, CircleShape) else base
    Box(
        modifier = mod
            .hoverable(interactionSource)
            .fmClickable(interactionSource, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}
