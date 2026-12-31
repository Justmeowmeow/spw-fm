package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.itemsIndexed
import com.moriafly.salt.ui.popup.PopupMenuDefaults

/** 「刚才听过」历史抽屉 Popover：只读回看最近 20 首，支持重播、补点红心和屏蔽。 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun FmHistoryOverlay(
    history: List<FmHistoryItem>,
    currentTrackKey: String?,
    profile: TasteProfileSnapshot,
    palette: FmPalette,
    topOffset: Dp,
    bottomInset: Dp,
    onDismiss: () -> Unit,
    onPlayTrack: (String) -> Unit,
    onToggleHeart: (String) -> Unit,
    onBlockTrack: (String) -> Unit
) {
    val popupStyle = PopupMenuDefaults.style()
    val panelShape = RoundedCornerShape(14.dp)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .trapOverlayFocus()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            }
    ) {
        HostInputShield()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = topOffset, start = 16.dp, end = SaltTheme.dimens.padding + 40.dp, bottom = bottomInset)
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .shadow(16.dp, panelShape)
                    .clip(panelShape)
                    .background(palette.popupBg)
                    .border(
                        1.dp,
                        if (popupStyle.borderColor.alpha > 0.05f) popupStyle.borderColor else palette.border,
                        panelShape
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "刚才听过（${history.size}）",
                        style = SaltTheme.textStyles.main.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.1).sp
                        ),
                        color = palette.textPrimary
                    )
                    FmPopoverCloseButton(palette = palette, onClick = onDismiss)
                }

                if (history.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "还没有听歌记录",
                            style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp),
                            color = palette.textMuted
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        itemsIndexed(
                            items = history,
                            key = { idx, item -> "${item.track.trackKey}#$idx" }
                        ) { _, item ->
                            val track = item.track
                            val isCurrent = track.trackKey == currentTrackKey
                            val fb = profile.feedbackFor(track.trackKey)
                            val isBlocked = fb.blocked
                            val rowSource = remember(track.trackKey) { MutableInteractionSource() }
                            val rowHovered by rowSource.collectIsHoveredAsState()
                            val rowPressed by rowSource.collectIsPressedAsState()
                            val rowBg by animateColorAsState(
                                targetValue = when {
                                    isCurrent -> palette.accentSoft
                                    rowPressed -> palette.border
                                    rowHovered -> palette.hoverBg
                                    else -> palette.subtleBg
                                },
                                animationSpec = fmTween(100)
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(rowBg)
                                    .hoverable(rowSource)
                                    .fmClickable(rowSource) { onPlayTrack(track.trackKey) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = track.title.ifBlank { "未知曲目" },
                                            modifier = Modifier.weight(1f, fill = false),
                                            style = SaltTheme.textStyles.main.copy(
                                                fontSize = 12.5.sp,
                                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium
                                            ),
                                            color = when {
                                                isCurrent -> palette.accentText
                                                isBlocked -> palette.textMuted
                                                else -> palette.textPrimary
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (isBlocked) {
                                            Text(
                                                text = "已屏蔽",
                                                style = SaltTheme.textStyles.main.copy(fontSize = 10.sp),
                                                color = palette.textMuted,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(palette.borderSubtle)
                                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                                            )
                                        } else if (!item.reason.isNullOrBlank()) {
                                            Text(
                                                text = item.reason,
                                                style = SaltTheme.textStyles.main.copy(fontSize = 10.sp),
                                                color = palette.accentText,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(palette.accentSoft)
                                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = track.artist.ifBlank { "未知歌手" },
                                        style = SaltTheme.textStyles.main.copy(fontSize = 11.sp),
                                        color = palette.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                FmMiniIconAction(
                                    tooltip = if (fb.hearted) "取消红心" else "红心",
                                    palette = palette,
                                    onClick = { onToggleHeart(track.trackKey) }
                                ) { hovered ->
                                    FmHeartIcon(
                                        filled = fb.hearted,
                                        size = 14.dp,
                                        color = when {
                                            fb.hearted -> palette.heart
                                            hovered -> palette.textPrimary
                                            else -> palette.textSecondary
                                        }
                                    )
                                }
                                if (!isBlocked) {
                                    FmMiniIconAction(
                                        tooltip = "不再播放",
                                        palette = palette,
                                        onClick = { onBlockTrack(track.trackKey) }
                                    ) { hovered ->
                                        FmTrashIcon(
                                            size = 14.dp,
                                            color = if (hovered) palette.danger else palette.textSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 定时停播 Popover：按剩余首数自动暂停，不打断当前正在放的歌。 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun FmSleepTimerOverlay(
    remainingTracks: Int,
    palette: FmPalette,
    topOffset: Dp,
    onDismiss: () -> Unit,
    onSelectTracks: (Int) -> Unit
) {
    val popupStyle = PopupMenuDefaults.style()
    val panelShape = RoundedCornerShape(14.dp)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .trapOverlayFocus()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            }
    ) {
        HostInputShield()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = topOffset, start = 16.dp, end = SaltTheme.dimens.padding + 80.dp)
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 210.dp)
                    .fillMaxWidth()
                    .shadow(14.dp, panelShape)
                    .clip(panelShape)
                    .background(palette.popupBg)
                    .border(
                        1.dp,
                        if (popupStyle.borderColor.alpha > 0.05f) popupStyle.borderColor else palette.border,
                        panelShape
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "定时停播",
                    style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
                listOf(1 to "播完本首后暂停", 3 to "再播 3 首后暂停", 5 to "再播 5 首后暂停", 10 to "再播 10 首后暂停").forEach { (count, label) ->
                    val selected = remainingTracks == count
                    val source = remember(count) { MutableInteractionSource() }
                    val hovered by source.collectIsHoveredAsState()
                    val pressed by source.collectIsPressedAsState()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fmPressScale(pressed, 0.97f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                when {
                                    selected -> palette.accentSoft
                                    pressed -> palette.border
                                    hovered -> palette.hoverBg
                                    else -> Color.Transparent
                                }
                            )
                            .hoverable(source)
                            .fmClickable(source) {
                                onSelectTracks(count)
                                onDismiss()
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = label,
                            style = SaltTheme.textStyles.main.copy(
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            ),
                            color = if (selected) palette.accentText else palette.textPrimary
                        )
                        if (selected) {
                            FmCheckIcon(size = 13.dp, color = palette.accentText)
                        }
                    }
                }
                if (remainingTracks > 0) {
                    val cancelSource = remember { MutableInteractionSource() }
                    val cancelHovered by cancelSource.collectIsHoveredAsState()
                    val cancelPressed by cancelSource.collectIsPressedAsState()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fmPressScale(cancelPressed, 0.96f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (cancelPressed) palette.danger.copy(alpha = 0.25f) else if (cancelHovered) palette.dangerSoft else Color.Transparent)
                            .hoverable(cancelSource)
                            .fmClickable(cancelSource) {
                                onSelectTracks(0)
                                onDismiss()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = "取消定时（剩 $remainingTracks 首）",
                            style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.danger
                        )
                    }
                }
            }
        }
    }
}

/** 窄窗口下的右侧频道抽屉 Popover。 */
@Composable
internal fun FmChannelDrawerOverlay(
    channels: List<ChannelEntry>,
    activeChannel: FmChannel,
    loadStatus: LibraryLoadStatus,
    tagCoverage: TagCoverageReport,
    tagHintDismissed: Boolean,
    selectedDimension: ChannelDimension,
    palette: FmPalette,
    topOffset: Dp,
    bottomInset: Dp,
    onSelectChannel: (FmChannel) -> Unit,
    onSelectDimension: (ChannelDimension) -> Unit,
    onDismissTagHint: () -> Unit,
    onRefreshLibrary: () -> Unit,
    onDismiss: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .trapOverlayFocus()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            }
    ) {
        HostInputShield()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.scrim.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )
        val opaqueDrawerPalette = remember(palette) {
            palette.copy(cardBg = palette.popupBg, elevatedBg = palette.popupBg)
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight()
                .widthIn(max = 320.dp)
                .fillMaxWidth()
                .padding(top = topOffset, start = 16.dp, end = SaltTheme.dimens.padding, bottom = bottomInset)
                .shadow(16.dp, RoundedCornerShape(16.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
        ) {
            FmChannelPanel(
                channels = channels,
                activeChannel = activeChannel,
                loadStatus = loadStatus,
                tagCoverage = tagCoverage,
                tagHintDismissed = tagHintDismissed,
                selectedDimension = selectedDimension,
                palette = opaqueDrawerPalette,
                onSelectChannel = {
                    onSelectChannel(it)
                    onDismiss()
                },
                onSelectDimension = onSelectDimension,
                onDismissTagHint = onDismissTagHint,
                onRefreshLibrary = onRefreshLibrary,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
internal fun FmPopoverCloseButton(
    palette: FmPalette,
    onClick: () -> Unit
) {
    val closeSource = remember { MutableInteractionSource() }
    val closeHovered by closeSource.collectIsHoveredAsState()
    val closePressed by closeSource.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .fmPressScale(closePressed, 0.88f)
            .size(28.dp)
            .clip(CircleShape)
            .background(if (closePressed) palette.border else if (closeHovered) palette.hoverBg else Color.Transparent)
            .hoverable(closeSource)
            .fmClickable(closeSource, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        FmCloseIcon(
            size = 13.dp,
            color = if (closeHovered || closePressed) palette.textPrimary else palette.textSecondary
        )
    }
}

@Composable
private fun FmMiniIconAction(
    tooltip: String,
    palette: FmPalette,
    onClick: () -> Unit,
    icon: @Composable (Boolean) -> Unit
) {
    FmTooltipBox(tooltip = tooltip, palette = palette) { source ->
        val hovered by source.collectIsHoveredAsState()
        val pressed by source.collectIsPressedAsState()
        Box(
            modifier = Modifier
                .fmPressScale(pressed, 0.86f)
                .size(26.dp)
                .clip(CircleShape)
                .background(if (pressed) palette.border else if (hovered) palette.hoverBg else Color.Transparent)
                .hoverable(source)
                .fmClickable(source, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            icon(hovered || pressed)
        }
    }
}
