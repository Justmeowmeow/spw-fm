package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import kotlin.math.roundToInt

/** 粘连 + Q 弹双端错峰弹簧滑动模式切换胶囊（默认 / 熟悉 / 探索）。 */
@Composable
internal fun FmElasticModeSwitcher(
    activeMode: FmMode,
    palette: FmPalette,
    onSelectMode: (FmMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val reduced = LocalFmReducedMotion.current
    val density = LocalDensity.current
    val bounds = remember { mutableStateMapOf<FmMode, Pair<Float, Float>>() }
    var lastIndex by remember { mutableIntStateOf(FmMode.entries.indexOf(activeMode)) }
    val targetIndex = FmMode.entries.indexOf(activeMode)
    val movingRight = targetIndex >= lastIndex
    LaunchedEffect(targetIndex) { lastIndex = targetIndex }

    val targetBounds = bounds[activeMode]
    var hasMeasured by remember { mutableStateOf(false) }
    LaunchedEffect(targetBounds != null) {
        if (targetBounds != null) hasMeasured = true
    }
    val useSnap = reduced || !hasMeasured
    val leadingSpec = if (useSnap) snap<Float>() else spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium)
    val trailingSpec = if (useSnap) snap<Float>() else spring(dampingRatio = 0.60f, stiffness = Spring.StiffnessLow)
    val animLeft by animateFloatAsState(
        targetValue = targetBounds?.first ?: 0f,
        animationSpec = if (movingRight) trailingSpec else leadingSpec
    )
    val animRight by animateFloatAsState(
        targetValue = targetBounds?.second ?: 0f,
        animationSpec = if (movingRight) leadingSpec else trailingSpec
    )

    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(palette.subtleBg)
            .border(1.dp, palette.borderSubtle, CircleShape)
            .padding(3.dp)
    ) {
        if (targetBounds != null && animRight > animLeft) {
            val pillWidth = with(density) { (animRight - animLeft).toDp() }
            Box(
                modifier = Modifier
                    .offset { IntOffset(animLeft.roundToInt(), 0) }
                    .width(pillWidth)
                    .height(30.dp)
                    .clip(CircleShape)
                    .background(palette.accent)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            FmMode.entries.forEach { mode ->
                val selected = mode == activeMode
                val modeTip = when (mode) {
                    FmMode.DEFAULT -> "综合口味偏好与新鲜度，适合日常收听"
                    FmMode.FAMILIAR -> "优先播放红心与常听歌曲，重温熟悉的旋律"
                    FmMode.EXPLORE -> "优先挑选较少听到的歌曲，发现曲库宝藏"
                }
                FmTooltipBox(
                    tooltip = modeTip,
                    palette = palette,
                    above = false,
                    modifier = Modifier.onGloballyPositioned { coords ->
                        val x = coords.positionInParent().x
                        bounds[mode] = x to (x + coords.size.width.toFloat())
                    }
                ) { source ->
                    val hovered by source.collectIsHoveredAsState()
                    val pressed by source.collectIsPressedAsState()
                    val hoverBg by animateColorAsState(
                        targetValue = if (!selected && hovered) palette.hoverBg else Color.Transparent,
                        animationSpec = fmTween(120)
                    )
                    val fgColor by animateColorAsState(
                        targetValue = when {
                            selected -> Color.White
                            hovered -> palette.textPrimary
                            else -> palette.textSecondary
                        },
                        animationSpec = fmTween(140)
                    )
                    Box(
                        modifier = Modifier
                            .fmPressScale(pressed, 0.94f)
                            .height(30.dp)
                            .clip(CircleShape)
                            .background(hoverBg)
                            .hoverable(source)
                            .fmClickable(source) { onSelectMode(mode) }
                            .padding(horizontal = 13.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = mode.label,
                            style = SaltTheme.textStyles.main.copy(
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                letterSpacing = 0.25.sp
                            ),
                            color = fgColor,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun FmSnoozeChip(
    label: String,
    palette: FmPalette,
    onRemove: () -> Unit
) {
    val source = remember(label) { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fmPressScale(pressed, 0.93f)
            .clip(CircleShape)
            .background(if (pressed) palette.border else if (hovered) palette.hoverBg else palette.subtleBg)
            .border(1.dp, palette.borderSubtle, CircleShape)
            .hoverable(source)
            .fmClickable(source, onClick = onRemove)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            modifier = Modifier.widthIn(max = 128.dp),
            style = SaltTheme.textStyles.main.copy(fontSize = 11.sp),
            color = palette.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        FmCloseIcon(size = 9.dp, color = palette.textMuted)
    }
}
