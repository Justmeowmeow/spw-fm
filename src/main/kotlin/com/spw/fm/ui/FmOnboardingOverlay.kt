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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuDefaults

internal data class OnboardingAnchors(
    val stageHeaderRect: IntRect? = null,
    val transportRect: IntRect? = null,
    val modeRect: IntRect? = null,
    val channelPanelRect: IntRect? = null,
    val channelsBtnRect: IntRect? = null,
    val timerBtnRect: IntRect? = null,
    val historyBtnRect: IntRect? = null,
    val settingsBtnRect: IntRect? = null
)

private data class OnboardingStep(
    val title: String,
    val description: String,
    val tip: String
)

private val ONBOARDING_STEPS = listOf(
    OnboardingStep(
        title = "打开即播的私人电台",
        description = "Salt FM 只用你的本地曲库和听歌习惯，不用联网、不用登录，也不会改动音频文件。如果正在听别的歌单，点进来也不会强行打断。",
        tip = "随时点左侧栏的「Salt FM」就能回到电台，点播放即可接管收听"
    ),
    OnboardingStep(
        title = "四键反馈与「暂听别家」",
        description = "点红心收藏，点垃圾桶跳过且不再播，点下一首切歌；底栏播放条和快捷键会实时同步。曲名旁会显示推荐理由，还能点「暂听别家」今天先跳过某位歌手或专辑。",
        tip = "误点垃圾桶可在提示条里立刻「撤销」；「暂听别家」仅本次生效"
    ),
    OnboardingStep(
        title = "默认 / 熟悉 / 探索与时段微调",
        description = "右上角胶囊可切换口味：默认平衡喜好与新鲜感，熟悉多播常听，探索帮你挖冷门歌；同时会按早中晚和深夜轻轻贴合当下氛围。",
        tip = "鼠标停在按钮上 0.5 秒可看提示，按时段微调可在设置里开关"
    ),
    OnboardingStep(
        title = "像调台一样切换频道",
        description = "除私人电台与红心电台外，还可按氛围、语种、曲风和年代选台；中英文同义曲风会自动合并，窗口变窄时可点顶部「频道」展开抽屉。",
        tip = "开启声学分析后会解锁「氛围」频道；补充标签后可在设置里点「刷新曲库」"
    ),
    OnboardingStep(
        title = "定时停播",
        description = "点右上角闹钟按钮，可设定播完当前这首，或再听 3 / 5 / 10 首后自动暂停，适合睡前或专注收听。",
        tip = "开启后按钮旁会显示剩余首数，随时可以点开调整或取消"
    ),
    OnboardingStep(
        title = "刚才听过",
        description = "点右上角历史按钮，随时翻看最近听过的 20 首歌，直接点回放、补点红心或加入不再播放。",
        tip = "手滑切走了喜欢的歌，点开这里就能立刻找回来"
    ),
    OnboardingStep(
        title = "导入红心、备份与更多设置",
        description = "点右上角齿轮可开启后台声学分析、一键导入播放器收藏或歌单里的红心、备份/恢复本地喜好，以及在屏蔽列表里搜索和批量恢复。",
        tip = "点击空白处或按 Esc 即可关闭弹层，随时可从设置里重看本引导"
    )
)

/**
 * 7 步锚定式 Popover 新手引导（无压暗全屏遮罩）：
 * 卡片根据真实控件位置平滑滑移，支持点外部 / 按 Esc / 跳过 / 上一步 / 下一步。
 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun FmOnboardingOverlay(
    palette: FmPalette,
    anchors: OnboardingAnchors,
    onSkip: () -> Unit,
    onFinish: () -> Unit,
    initialStep: Int = 0
) {
    var stepIndex by remember(initialStep) {
        mutableIntStateOf(initialStep.coerceIn(0, ONBOARDING_STEPS.lastIndex))
    }
    var slideDirection by remember { mutableIntStateOf(1) }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    val stepCount = ONBOARDING_STEPS.size
    val reduced = LocalFmReducedMotion.current
    val popupStyle = PopupMenuDefaults.style()
    val cardShape = RoundedCornerShape(14.dp)
    val density = LocalDensity.current
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .trapOverlayFocus()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onSkip()
                    true
                } else {
                    false
                }
            }
    ) {
        HostInputShield()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onSkip
                )
        )

        val containerW = with(density) { maxWidth.roundToPx() }
        val containerH = with(density) { maxHeight.roundToPx() }
        val gapPx = with(density) { 10.dp.roundToPx() }
        val marginPx = with(density) { 16.dp.roundToPx() }
        val bottomSafePx = with(density) { 104.dp.roundToPx() }
        val estCardW = if (cardSize.width > 0) cardSize.width else with(density) { 336.dp.roundToPx() }
        val estCardH = if (cardSize.height > 0) cardSize.height else with(density) { 216.dp.roundToPx() }

        val targetOffset = remember(stepIndex, anchors, containerW, containerH, estCardW, estCardH) {
            val raw = when (stepIndex) {
                0 -> {
                    val r = anchors.stageHeaderRect
                    if (r != null) IntOffset(r.left, r.bottom + gapPx)
                    else IntOffset(marginPx, with(density) { 88.dp.roundToPx() })
                }
                1 -> {
                    val r = anchors.transportRect
                    if (r != null) IntOffset(r.left + (r.width - estCardW) / 2, r.top - estCardH - gapPx)
                    else IntOffset((containerW - estCardW) / 2, containerH - estCardH - bottomSafePx - 64)
                }
                2 -> {
                    val r = anchors.modeRect
                    if (r != null) IntOffset(r.right - estCardW, r.bottom + gapPx)
                    else IntOffset(containerW / 2 - estCardW / 2, with(density) { 128.dp.roundToPx() })
                }
                3 -> {
                    val panelRect = anchors.channelPanelRect
                    val btnRect = anchors.channelsBtnRect
                    when {
                        panelRect != null -> IntOffset(panelRect.left - estCardW - gapPx, panelRect.top + (panelRect.height - estCardH) / 3)
                        btnRect != null -> IntOffset(btnRect.right - estCardW, btnRect.bottom + gapPx)
                        else -> IntOffset(containerW - estCardW - marginPx, with(density) { 140.dp.roundToPx() })
                    }
                }
                4 -> {
                    val r = anchors.timerBtnRect
                    if (r != null) IntOffset(r.right - estCardW, r.bottom + gapPx)
                    else IntOffset(containerW - estCardW - marginPx, with(density) { 64.dp.roundToPx() })
                }
                5 -> {
                    val r = anchors.historyBtnRect
                    if (r != null) IntOffset(r.right - estCardW, r.bottom + gapPx)
                    else IntOffset(containerW - estCardW - marginPx, with(density) { 64.dp.roundToPx() })
                }
                else -> {
                    val r = anchors.settingsBtnRect
                    if (r != null) IntOffset(r.right - estCardW, r.bottom + gapPx)
                    else IntOffset(containerW - estCardW - marginPx, with(density) { 64.dp.roundToPx() })
                }
            }
            val maxX = (containerW - estCardW - marginPx).coerceAtLeast(marginPx)
            val maxY = (containerH - estCardH - bottomSafePx).coerceAtLeast(marginPx)
            IntOffset(raw.x.coerceIn(marginPx, maxX), raw.y.coerceIn(marginPx, maxY))
        }

        val animatedOffset by animateIntOffsetAsState(
            targetValue = targetOffset,
            animationSpec = if (reduced) tween(0) else spring(
                dampingRatio = 0.82f,
                stiffness = Spring.StiffnessMediumLow
            )
        )

        Column(
            modifier = Modifier
                .offset { animatedOffset }
                .width(336.dp)
                .onSizeChanged { cardSize = it }
                .shadow(14.dp, cardShape)
                .clip(cardShape)
                .background(palette.popupBg)
                .border(
                    1.dp,
                    if (popupStyle.borderColor.alpha > 0.05f) popupStyle.borderColor else palette.border,
                    cardShape
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "新手引导 · ${stepIndex + 1} / $stepCount",
                    style = SaltTheme.textStyles.main.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.4.sp
                    ),
                    color = palette.accentText
                )
                val skipSource = remember { MutableInteractionSource() }
                val skipHovered by skipSource.collectIsHoveredAsState()
                val skipPressed by skipSource.collectIsPressedAsState()
                val skipBg by animateColorAsState(
                    targetValue = when {
                        skipPressed -> palette.border
                        skipHovered -> palette.hoverBg
                        else -> Color.Transparent
                    },
                    animationSpec = fmTween(100)
                )
                Text(
                    text = "跳过",
                    style = SaltTheme.textStyles.main.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.25.sp
                    ),
                    color = if (skipHovered || skipPressed) palette.textPrimary else palette.textSecondary,
                    modifier = Modifier
                        .fmPressScale(skipPressed, 0.92f)
                        .clip(CircleShape)
                        .background(skipBg)
                        .hoverable(skipSource)
                        .fmClickable(skipSource, onClick = onSkip)
                        .padding(horizontal = 9.dp, vertical = 3.dp)
                )
            }

            AnimatedContent(
                targetState = stepIndex,
                transitionSpec = {
                    val forward = slideDirection >= 0
                    val ms = if (reduced) 0 else 180
                    if (reduced) {
                        fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                    } else {
                        (fadeIn(tween(ms)) + slideInHorizontally(tween(ms)) { if (forward) it / 8 else -it / 8 }) togetherWith
                            (fadeOut(tween(110)) + slideOutHorizontally(tween(110)) { if (forward) -it / 10 else it / 10 })
                    }
                }
            ) { index ->
                val step = ONBOARDING_STEPS[index]
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.accentSoft),
                            contentAlignment = Alignment.Center
                        ) {
                            when (index) {
                                0 -> FmRadioIcon(size = 18.dp, color = palette.accentText)
                                1 -> FmHeartIcon(filled = true, size = 18.dp, color = palette.heart)
                                2 -> FmPlayIcon(size = 16.dp, color = palette.accentText)
                                3 -> FmAudioWaveIcon(size = 18.dp, color = palette.accentText)
                                4 -> FmTimerIcon(size = 18.dp, color = palette.accentText)
                                5 -> FmHistoryIcon(size = 18.dp, color = palette.accentText)
                                else -> FmSettingsGearIcon(size = 18.dp, color = palette.accentText)
                            }
                        }
                        Text(
                            text = step.title,
                            style = SaltTheme.textStyles.main.copy(
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.25).sp
                            ),
                            color = palette.textPrimary
                        )
                    }

                    Text(
                        text = step.description,
                        style = SaltTheme.textStyles.main.copy(
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            letterSpacing = 0.2.sp
                        ),
                        color = palette.textSecondary
                    )

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.subtleBg)
                            .border(1.dp, palette.borderSubtle, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = step.tip,
                            style = SaltTheme.textStyles.main.copy(
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                letterSpacing = 0.25.sp
                            ),
                            color = palette.textMuted
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (i in 0 until stepCount) {
                        val active = i == stepIndex
                        val dotWidth by animateDpAsState(
                            targetValue = if (active) 18.dp else 6.dp,
                            animationSpec = if (reduced) tween(0) else spring(
                                dampingRatio = 0.72f,
                                stiffness = Spring.StiffnessMedium
                            )
                        )
                        val dotColor by animateColorAsState(
                            targetValue = if (active) palette.accent else palette.border,
                            animationSpec = fmTween(150)
                        )
                        Spacer(
                            modifier = Modifier
                                .size(width = dotWidth, height = 6.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (stepIndex > 0) {
                        FmGuideButton(
                            label = "上一步",
                            primary = false,
                            palette = palette,
                            onClick = {
                                slideDirection = -1
                                stepIndex--
                            }
                        )
                    }
                    FmGuideButton(
                        label = if (stepIndex == stepCount - 1) "开始收听" else "下一步",
                        primary = true,
                        palette = palette,
                        onClick = {
                            if (stepIndex == stepCount - 1) {
                                onFinish()
                            } else {
                                slideDirection = 1
                                stepIndex++
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun FmGuideButton(
    label: String,
    primary: Boolean,
    palette: FmPalette,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = when {
            primary && pressed -> palette.accent.copy(alpha = 0.76f)
            primary && hovered -> palette.accent.copy(alpha = 0.88f)
            primary -> palette.accent
            pressed -> palette.border
            hovered -> palette.hoverBg
            else -> palette.subtleBg
        },
        animationSpec = fmTween(100)
    )
    Box(
        modifier = Modifier
            .fmPressScale(pressed, 0.92f)
            .height(30.dp)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, if (primary) Color.Transparent else palette.borderSubtle, CircleShape)
            .hoverable(source)
            .fmClickable(source, onClick = onClick)
            .padding(horizontal = 13.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = SaltTheme.textStyles.main.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.25.sp
            ),
            color = if (primary) Color.White else palette.textPrimary
        )
    }
}
