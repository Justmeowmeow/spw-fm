package com.spw.fm

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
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
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.itemsIndexed
import com.moriafly.salt.ui.lazy.rememberLazyListState
import kotlin.math.roundToInt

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

/** 右栏频道切换器：上方「常用频道」（私人电台 / 红心电台），下方「分类频道」（SaltUI LazyColumn）。 */
@Composable
internal fun FmChannelPanel(
    channels: List<ChannelEntry>,
    activeChannel: FmChannel,
    loadStatus: LibraryLoadStatus,
    tagCoverage: TagCoverageReport,
    tagHintDismissed: Boolean,
    selectedDimension: ChannelDimension,
    palette: FmPalette,
    onSelectChannel: (FmChannel) -> Unit,
    onSelectDimension: (ChannelDimension) -> Unit,
    onDismissTagHint: () -> Unit,
    onRefreshLibrary: () -> Unit,
    modifier: Modifier = Modifier
) {
    val personalEntry = remember(channels) {
        channels.firstOrNull { it.channel == FmChannel.Personal } ?: ChannelEntry(FmChannel.Personal, 0)
    }
    val heartEntry = remember(channels) {
        channels.firstOrNull { it.channel == FmChannel.Heart } ?: ChannelEntry(FmChannel.Heart, 0)
    }
    val recentAddedEntry = remember(channels) {
        channels.firstOrNull { it.channel == FmChannel.RecentAdded }
    }
    val categoryEntries = remember(channels, selectedDimension) {
        channels.filter { entry ->
            val cat = entry.channel as? FmChannel.Category ?: return@filter false
            selectedDimension == ChannelDimension.ALL || cat.dimension == selectedDimension
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(selectedDimension) {
        listState.scrollToItem(0)
    }
    val canScrollDown by remember { derivedStateOf { listState.canScrollForward } }
    val canScrollUp by remember { derivedStateOf { listState.canScrollBackward } }
    val tagHint = remember(tagCoverage, selectedDimension, loadStatus, tagHintDismissed) {
        if (loadStatus == LibraryLoadStatus.READY && !tagHintDismissed) {
            tagCoverage.hintFor(selectedDimension)
        } else null
    }

    Column(
        modifier = modifier.fillMaxHeight(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(palette.cardBg)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = "常用频道",
                style = SaltTheme.textStyles.main.copy(
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.6.sp
                ),
                color = palette.accentText,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)
            )
            FmChannelRow(
                title = "私人电台",
                subtitle = "根据听歌反馈持续选曲",
                count = personalEntry.playableCount,
                selected = activeChannel == FmChannel.Personal,
                heartTone = false,
                palette = palette,
                icon = { iconColor -> FmRadioIcon(size = 20.dp, color = iconColor) },
                onClick = { onSelectChannel(FmChannel.Personal) }
            )
            FmChannelRow(
                title = "红心电台",
                subtitle = "仅播放已红心曲目",
                count = heartEntry.playableCount,
                selected = activeChannel == FmChannel.Heart,
                heartTone = true,
                palette = palette,
                icon = { iconColor -> FmHeartIcon(filled = false, size = 20.dp, color = iconColor) },
                onClick = { onSelectChannel(FmChannel.Heart) }
            )
            if (recentAddedEntry != null) {
                FmChannelRow(
                    title = "最近入库",
                    subtitle = "优先播放新加入曲库歌曲",
                    count = recentAddedEntry.playableCount,
                    selected = activeChannel == FmChannel.RecentAdded,
                    heartTone = false,
                    palette = palette,
                    icon = { iconColor -> FmRecentAddedIcon(size = 20.dp, color = iconColor) },
                    onClick = { onSelectChannel(FmChannel.RecentAdded) }
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(palette.cardBg)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
        ) {
            Text(
                text = "分类频道",
                style = SaltTheme.textStyles.main.copy(
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.6.sp
                ),
                color = palette.accentText,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp)
            )
            FmDimensionSegmentedBar(
                selected = selectedDimension,
                palette = palette,
                onSelect = onSelectDimension,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
            )
            if (tagHint != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.warn.copy(alpha = if (palette.isDark) 0.16f else 0.12f))
                        .border(1.dp, palette.warn.copy(alpha = 0.32f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = tagHint,
                        modifier = Modifier.weight(1f),
                        style = SaltTheme.textStyles.main.copy(
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            letterSpacing = 0.2.sp
                        ),
                        color = palette.textPrimary
                    )
                    val refreshSrc = remember { MutableInteractionSource() }
                    val refreshHov by refreshSrc.collectIsHoveredAsState()
                    val refreshPrs by refreshSrc.collectIsPressedAsState()
                    Text(
                        text = "刷新",
                        style = SaltTheme.textStyles.main.copy(
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.2.sp
                        ),
                        color = palette.accentText,
                        modifier = Modifier
                            .fmPressScale(refreshPrs, 0.92f)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (refreshPrs) palette.accentSoft else if (refreshHov) palette.hoverBg else Color.Transparent)
                            .hoverable(refreshSrc)
                            .fmClickable(refreshSrc, onClick = onRefreshLibrary)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                    val dismissSrc = remember { MutableInteractionSource() }
                    val dismissHov by dismissSrc.collectIsHoveredAsState()
                    val dismissPrs by dismissSrc.collectIsPressedAsState()
                    Box(
                        modifier = Modifier
                            .fmPressScale(dismissPrs, 0.88f)
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(if (dismissPrs) palette.border else if (dismissHov) palette.hoverBg else Color.Transparent)
                            .hoverable(dismissSrc)
                            .fmClickable(dismissSrc, onClick = onDismissTagHint),
                        contentAlignment = Alignment.Center
                    ) {
                        FmCloseIcon(
                            size = 11.dp,
                            color = if (dismissHov || dismissPrs) palette.textPrimary else palette.textMuted
                        )
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(1.dp)
                    .background(palette.borderSubtle)
            )

            if (categoryEntries.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when {
                            loadStatus != LibraryLoadStatus.READY -> "正在读取曲库…"
                            selectedDimension == ChannelDimension.MOOD -> "开启声学特征分析后将自动生成氛围频道"
                            else -> "暂无符合数量的分类频道"
                        },
                        style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp, letterSpacing = 0.25.sp),
                        color = palette.textMuted
                    )
                }
            } else {
                val topMaskAlpha by animateFloatAsState(
                    targetValue = if (canScrollUp) 1f else 0f,
                    animationSpec = fmTween(160)
                )
                val bottomMaskAlpha by animateFloatAsState(
                    targetValue = if (canScrollDown) 1f else 0f,
                    animationSpec = fmTween(160)
                )
                val density = LocalDensity.current
                val topFadePx = with(density) { 20.dp.toPx() }
                val bottomFadePx = with(density) { 36.dp.toPx() }
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                            .drawWithContent {
                                drawContent()
                                val heightPx = (this as DrawScope).size.height
                                if (heightPx > 0f && topMaskAlpha > 0.01f) {
                                    val stop = (topFadePx / heightPx).coerceIn(0f, 0.2f)
                                    drawRect(
                                        brush = Brush.verticalGradient(
                                            0f to Color.Black.copy(alpha = 1f - 0.85f * topMaskAlpha),
                                            stop to Color.Black
                                        ),
                                        blendMode = BlendMode.DstIn
                                    )
                                }
                                if (heightPx > 0f && bottomMaskAlpha > 0.01f) {
                                    val stop = (1f - bottomFadePx / heightPx).coerceIn(0.6f, 1f)
                                    drawRect(
                                        brush = Brush.verticalGradient(
                                            stop to Color.Black,
                                            1f to Color.Black.copy(alpha = 1f - 0.9f * bottomMaskAlpha)
                                        ),
                                        blendMode = BlendMode.DstIn
                                    )
                                }
                            },
                        contentPadding = PaddingValues(top = 6.dp, bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        itemsIndexed(
                            items = categoryEntries,
                            key = { index, item -> "${item.channel.id}#$index" }
                        ) { _, entry ->
                            val cat = entry.channel as FmChannel.Category
                            FmChannelRow(
                                title = cat.name,
                                subtitle = null,
                                badge = cat.dimension.label,
                                count = entry.playableCount,
                                selected = activeChannel.id == cat.id,
                                heartTone = false,
                                palette = palette,
                                icon = { iconColor -> FmAudioWaveIcon(size = 20.dp, color = iconColor) },
                                onClick = { onSelectChannel(cat) }
                            )
                        }
                    }

                    // 底部轻巧提示胶囊（滑到底部自动淡出，不遮盖透明材质背景）
                    androidx.compose.animation.AnimatedVisibility(
                        visible = canScrollDown,
                        enter = fadeIn(fmTween(160)),
                        exit = fadeOut(fmTween(160)),
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(palette.elevatedBg.copy(alpha = if (palette.isTranslucentBackdrop) 0.72f else 0.9f))
                                .border(1.dp, palette.borderSubtle, CircleShape)
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "向下滑动查看更多",
                                style = SaltTheme.textStyles.main.copy(
                                    fontSize = 11.sp,
                                    letterSpacing = 0.35.sp
                                ),
                                color = palette.textMuted
                            )
                            FmChevronDownIcon(size = 11.dp, color = palette.textMuted)
                        }
                    }

                    // 极细滚动条指示器
                    val totalItems = categoryEntries.size
                    val visibleInfo = listState.layoutInfo.visibleItemsInfo
                    if ((canScrollDown || canScrollUp) && visibleInfo.isNotEmpty() && totalItems > 0) {
                        val fracVisible = (visibleInfo.size.toFloat() / totalItems.toFloat()).coerceIn(0.16f, 0.9f)
                        val scrollFrac = (listState.firstVisibleItemIndex.toFloat() /
                            (totalItems - visibleInfo.size).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .fillMaxHeight()
                                .padding(end = 3.dp, top = 6.dp, bottom = 6.dp)
                                .width(3.dp)
                        ) {
                            Column(Modifier.fillMaxSize()) {
                                val topWeight = (1f - fracVisible) * scrollFrac
                                val bottomWeight = (1f - fracVisible) * (1f - scrollFrac)
                                if (topWeight > 0.001f) Spacer(Modifier.weight(topWeight))
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .weight(fracVisible)
                                        .clip(CircleShape)
                                        .background(palette.textMuted.copy(alpha = 0.45f))
                                )
                                if (bottomWeight > 0.001f) Spacer(Modifier.weight(bottomWeight))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FmDimensionSegmentedBar(
    selected: ChannelDimension,
    palette: FmPalette,
    onSelect: (ChannelDimension) -> Unit,
    modifier: Modifier = Modifier
) {
    val reduced = LocalFmReducedMotion.current
    val density = LocalDensity.current
    val bounds = remember { mutableStateMapOf<ChannelDimension, Pair<Float, Float>>() }
    var lastIndex by remember { mutableStateOf(ChannelDimension.entries.indexOf(selected)) }
    val targetIndex = ChannelDimension.entries.indexOf(selected)
    val movingRight = targetIndex >= lastIndex
    LaunchedEffect(targetIndex) { lastIndex = targetIndex }

    val targetBounds = bounds[selected]
    var hasMeasured by remember { mutableStateOf(false) }
    LaunchedEffect(targetBounds != null) {
        if (targetBounds != null) hasMeasured = true
    }
    val useSnap = reduced || !hasMeasured
    val leadingSpec = if (useSnap) snap<Float>() else spring(dampingRatio = 0.74f, stiffness = Spring.StiffnessMedium)
    val trailingSpec = if (useSnap) snap<Float>() else spring(dampingRatio = 0.64f, stiffness = Spring.StiffnessLow)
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
            .fillMaxWidth()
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
                    .height(28.dp)
                    .clip(CircleShape)
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accentBorder, CircleShape)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            ChannelDimension.entries.forEach { dim ->
                val isSelected = dim == selected
                val source = remember(dim) { MutableInteractionSource() }
                val hovered by source.collectIsHoveredAsState()
                val pressed by source.collectIsPressedAsState()
                val textColor by animateColorAsState(
                    targetValue = when {
                        isSelected -> palette.accentText
                        hovered -> palette.textPrimary
                        else -> palette.textSecondary
                    },
                    animationSpec = fmTween(130)
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .onGloballyPositioned { coords ->
                            val x = coords.positionInParent().x
                            bounds[dim] = x to (x + coords.size.width.toFloat())
                        }
                        .fmPressScale(pressed, 0.94f)
                        .clip(CircleShape)
                        .background(if (!isSelected && hovered) palette.hoverBg else Color.Transparent)
                        .hoverable(source)
                        .fmClickable(source) { onSelect(dim) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = dim.label,
                        style = SaltTheme.textStyles.main.copy(
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            letterSpacing = 0.3.sp
                        ),
                        color = textColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun FmChannelRow(
    title: String,
    subtitle: String?,
    count: Int,
    selected: Boolean,
    heartTone: Boolean,
    palette: FmPalette,
    badge: String? = null,
    icon: @Composable (Color) -> Unit,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val activeTint = if (heartTone) palette.heart else palette.accentText
    val bg by animateColorAsState(
        targetValue = when {
            selected && heartTone -> palette.heartSoft
            selected -> palette.accentSoft
            pressed -> palette.border
            hovered -> palette.hoverBg
            else -> Color.Transparent
        },
        animationSpec = fmTween(100)
    )
    val iconColor = when {
        selected -> activeTint
        hovered || pressed -> palette.textPrimary
        else -> palette.textSecondary
    }
    val textColor = if (selected) activeTint else palette.textPrimary

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .fmPressScale(pressed, 0.98f)
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .hoverable(source)
            .fmClickable(source, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            icon(iconColor)
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = SaltTheme.textStyles.main.copy(
                        fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (badge != null) {
                    Text(
                        text = badge,
                        style = SaltTheme.textStyles.main.copy(fontSize = 10.5.sp),
                        color = palette.textMuted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(palette.subtleBg)
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp),
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Text(
            text = "$count 首",
            style = SaltTheme.textStyles.main.copy(fontSize = 12.sp),
            color = palette.textMuted
        )
    }
}
