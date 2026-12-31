package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Salt FM 内嵌主界面（支持窄窗口自适应、历史抽屉、定时停播与锚定式设置/引导 Popover）。 */
@Composable
internal fun FmScreen(
    controller: FmUiController,
    startInsetDp: Float = 0f
) {
    val palette = rememberFmPalette()
    val topPadding = rememberHostScreenTopPadding()
    val bottomPadding = rememberHostScreenBottomPadding()
    val titleBarHeight = rememberHostTitleBarHeight()
    val ui = controller.uiState
    val session = ui.session

    var toastVisible by remember { mutableStateOf(false) }
    var toastSeqShown by remember { mutableIntStateOf(session.noticeSeq) }
    var activeToastNotice by remember { mutableStateOf<String?>(null) }
    var activeToastHasUndo by remember { mutableStateOf(false) }
    LaunchedEffect(session.noticeSeq) {
        val notice = session.statusNotice
        if (session.noticeSeq > toastSeqShown && !notice.isNullOrBlank()) {
            toastSeqShown = session.noticeSeq
            val hasUndo = session.lastTrashUndo != null
            activeToastNotice = notice
            activeToastHasUndo = hasUndo
            toastVisible = true
            try {
                delay(if (hasUndo) 4200L else 2000L)
            } finally {
                toastVisible = false
            }
        } else {
            toastVisible = false
        }
    }

    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    var anchors by remember { mutableStateOf(OnboardingAnchors()) }
    fun relativeRect(coords: LayoutCoordinates): IntRect {
        val pos = coords.positionInRoot()
        val left = (pos.x - rootOrigin.x).roundToInt()
        val top = (pos.y - rootOrigin.y).roundToInt()
        return IntRect(left, top, left + coords.size.width, top + coords.size.height)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = startInsetDp.dp)
            .onGloballyPositioned { rootOrigin = it.positionInRoot() }
            .background(palette.canvasBg)
            .trapOverlayFocus()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    when {
                        ui.showOnboarding -> { controller.dismissOnboarding(markCompleted = true); true }
                        ui.showChannelDrawer -> { controller.closeChannelDrawer(); true }
                        ui.showSleepTimerOverlay -> { controller.closeSleepTimerOverlay(); true }
                        ui.showHistoryOverlay -> { controller.closeHistoryOverlay(); true }
                        ui.showSettingsOverlay -> { controller.closeSettingsOverlay(); true }
                        else -> false
                    }
                } else false
            }
    ) {
        val isNarrowWindow = maxWidth < 760.dp
        LaunchedEffect(isNarrowWindow) {
            if (isNarrowWindow) {
                if (anchors.channelPanelRect != null) {
                    anchors = anchors.copy(channelPanelRect = null)
                }
            } else {
                if (ui.showChannelDrawer) {
                    controller.closeChannelDrawer()
                }
                if (anchors.channelsBtnRect != null) {
                    anchors = anchors.copy(channelsBtnRect = null)
                }
            }
        }
        HostInputShield()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = topPadding,
                    start = SaltTheme.dimens.padding,
                    end = SaltTheme.dimens.padding,
                    bottom = bottomPadding
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(titleBarHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Salt FM",
                    color = palette.textPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = palette.fontFamily,
                    letterSpacing = (-0.4).sp,
                    maxLines = 1
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isNarrowWindow) {
                        FmTooltipBox(tooltip = "切换频道", palette = palette, above = false) { source ->
                            val hovered by source.collectIsHoveredAsState()
                            val pressed by source.collectIsPressedAsState()
                            val bg by animateColorAsState(
                                targetValue = when {
                                    ui.showChannelDrawer -> palette.accentSoft
                                    pressed -> palette.border
                                    hovered -> palette.hoverBg
                                    else -> palette.subtleBg
                                },
                                animationSpec = fmTween(100)
                            )
                            Row(
                                modifier = Modifier
                                    .onGloballyPositioned { coords ->
                                        val rect = relativeRect(coords)
                                        if (anchors.channelsBtnRect != rect) {
                                            anchors = anchors.copy(channelsBtnRect = rect)
                                        }
                                    }
                                    .fmPressScale(pressed, 0.92f)
                                    .height(32.dp)
                                    .clip(CircleShape)
                                    .background(bg)
                                    .border(1.dp, if (ui.showChannelDrawer) palette.accentBorder else palette.borderSubtle, CircleShape)
                                    .hoverable(source)
                                    .fmClickable(source) {
                                        if (ui.showChannelDrawer) controller.closeChannelDrawer()
                                        else controller.openChannelDrawer()
                                    }
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                FmChannelsIcon(size = 15.dp, color = if (ui.showChannelDrawer) palette.accentText else palette.textPrimary)
                                Text(
                                    text = "频道",
                                    style = SaltTheme.textStyles.main.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = if (ui.showChannelDrawer) palette.accentText else palette.textPrimary
                                )
                            }
                        }
                    }

                    // 定时停播按钮
                    FmTopBarIconButton(
                        tooltip = if (session.sleepRemainingTracks > 0) "定时停播（剩 ${session.sleepRemainingTracks} 首）" else "定时停播",
                        active = ui.showSleepTimerOverlay || session.sleepRemainingTracks > 0,
                        badgeText = session.sleepRemainingTracks.takeIf { it > 0 }?.toString(),
                        palette = palette,
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val rect = relativeRect(coords)
                            if (anchors.timerBtnRect != rect) {
                                anchors = anchors.copy(timerBtnRect = rect)
                            }
                        },
                        onClick = {
                            if (ui.showSleepTimerOverlay) controller.closeSleepTimerOverlay()
                            else controller.openSleepTimerOverlay()
                        }
                    ) { iconColor ->
                        FmTimerIcon(size = 18.dp, color = iconColor)
                    }

                    // 刚才听过历史按钮
                    FmTopBarIconButton(
                        tooltip = "刚才听过",
                        active = ui.showHistoryOverlay,
                        badgeText = null,
                        palette = palette,
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val rect = relativeRect(coords)
                            if (anchors.historyBtnRect != rect) {
                                anchors = anchors.copy(historyBtnRect = rect)
                            }
                        },
                        onClick = {
                            if (ui.showHistoryOverlay) controller.closeHistoryOverlay()
                            else controller.openHistoryOverlay()
                        }
                    ) { iconColor ->
                        FmHistoryIcon(size = 18.dp, color = iconColor)
                    }

                    // 设置齿轮按钮
                    FmTopBarIconButton(
                        tooltip = "设置",
                        active = ui.showSettingsOverlay,
                        badgeText = null,
                        palette = palette,
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val rect = relativeRect(coords)
                            if (anchors.settingsBtnRect != rect) {
                                anchors = anchors.copy(settingsBtnRect = rect)
                            }
                        },
                        onClick = {
                            if (ui.showSettingsOverlay) controller.closeSettingsOverlay()
                            else controller.openSettingsOverlay()
                        }
                    ) { iconColor ->
                        FmSettingsGearIcon(size = 20.dp, color = iconColor)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                FmStageCard(
                    session = session,
                    artworkLoader = controller.artworkLoader,
                    palette = palette,
                    onSelectMode = controller::selectMode,
                    onToggleHeart = controller::toggleHeart,
                    onTogglePlayPause = controller::togglePlayPause,
                    onSkipNext = controller::skipNext,
                    onTrash = controller::trashCurrent,
                    onBackToPersonal = { controller.tuneChannel(FmChannel.Personal) },
                    onRetryLoad = controller::refreshLibrary,
                    onSnoozeArtist = controller::snoozeCurrentArtist,
                    onSnoozeAlbum = controller::snoozeCurrentAlbum,
                    onClearSnoozedArtist = controller::clearSnoozedArtist,
                    onClearSnoozedAlbum = controller::clearSnoozedAlbum,
                    onClearAllSnoozed = controller::clearAllSnoozed,
                    mergeSimilarGenres = ui.settings.mergeSimilarGenres,
                    onHeaderPositioned = { coords ->
                        val rect = relativeRect(coords)
                        if (anchors.stageHeaderRect != rect) {
                            anchors = anchors.copy(stageHeaderRect = rect)
                        }
                    },
                    onModePositioned = { coords ->
                        val rect = relativeRect(coords)
                        if (anchors.modeRect != rect) {
                            anchors = anchors.copy(modeRect = rect)
                        }
                    },
                    onTransportPositioned = { coords ->
                        val rect = relativeRect(coords)
                        if (anchors.transportRect != rect) {
                            anchors = anchors.copy(transportRect = rect)
                        }
                    },
                    modifier = Modifier.weight(if (isNarrowWindow) 1f else 1.35f)
                )

                if (!isNarrowWindow) {
                    FmChannelPanel(
                        channels = session.channels,
                        activeChannel = session.activeChannel,
                        loadStatus = session.loadStatus,
                        tagCoverage = session.tagCoverage,
                        tagHintDismissed = ui.tagHintDismissed,
                        selectedDimension = ui.selectedDimension,
                        palette = palette,
                        onSelectChannel = controller::tuneChannel,
                        onSelectDimension = controller::selectDimension,
                        onDismissTagHint = controller::dismissTagHint,
                        onRefreshLibrary = controller::syncLibraryNow,
                        modifier = Modifier
                            .weight(0.85f)
                            .onGloballyPositioned { coords ->
                                val rect = relativeRect(coords)
                                if (anchors.channelPanelRect != rect) {
                                    anchors = anchors.copy(channelPanelRect = rect)
                                }
                            }
                    )
                }
            }

            val showAcousticStrip = ui.settings.acousticIndexEnabled &&
                ui.acousticStatus.totalCount > 0 &&
                !ui.acousticStripDismissed &&
                (ui.acousticStatus.running ||
                    ui.acousticStatus.paused ||
                    !ui.acousticStatus.available ||
                    ui.acousticStatus.sessionProcessedCount > 0)
            if (showAcousticStrip) {
                FmAcousticStatusStrip(
                    status = ui.acousticStatus,
                    palette = palette,
                    onTogglePause = controller::toggleAcousticPause,
                    onDismiss = controller::dismissAcousticStrip
                )
            }
        }

        // 窄屏频道抽屉
        AnimatedVisibility(
            visibleState = fmVisibilityState(ui.showChannelDrawer && isNarrowWindow),
            enter = fadeIn(fmTween(140)),
            exit = fadeOut(fmTween(100))
        ) {
            FmChannelDrawerOverlay(
                channels = session.channels,
                activeChannel = session.activeChannel,
                loadStatus = session.loadStatus,
                tagCoverage = session.tagCoverage,
                tagHintDismissed = ui.tagHintDismissed,
                selectedDimension = ui.selectedDimension,
                palette = palette,
                topOffset = topPadding + titleBarHeight - 4.dp,
                bottomInset = bottomPadding,
                onSelectChannel = controller::tuneChannel,
                onSelectDimension = controller::selectDimension,
                onDismissTagHint = controller::dismissTagHint,
                onRefreshLibrary = controller::syncLibraryNow,
                onDismiss = controller::closeChannelDrawer
            )
        }

        // 定时停播 Popover
        AnimatedVisibility(
            visibleState = fmVisibilityState(ui.showSleepTimerOverlay),
            enter = fadeIn(fmTween(120)) + scaleIn(fmTween(140), 0.94f, TransformOrigin(1f, 0f)),
            exit = fadeOut(fmTween(90)) + scaleOut(fmTween(100), 0.96f, TransformOrigin(1f, 0f))
        ) {
            FmSleepTimerOverlay(
                remainingTracks = session.sleepRemainingTracks,
                palette = palette,
                topOffset = topPadding + titleBarHeight - 6.dp,
                onDismiss = controller::closeSleepTimerOverlay,
                onSelectTracks = controller::setSleepTimerTracks
            )
        }

        // 刚才听过 Popover
        AnimatedVisibility(
            visibleState = fmVisibilityState(ui.showHistoryOverlay),
            enter = fadeIn(fmTween(140)) + scaleIn(fmTween(160), 0.94f, TransformOrigin(1f, 0f)),
            exit = fadeOut(fmTween(100)) + scaleOut(fmTween(110), 0.96f, TransformOrigin(1f, 0f))
        ) {
            FmHistoryOverlay(
                history = session.recentHistory,
                currentTrackKey = session.currentTrack?.trackKey,
                profile = session.profile,
                palette = palette,
                topOffset = topPadding + titleBarHeight - 6.dp,
                bottomInset = bottomPadding,
                onDismiss = controller::closeHistoryOverlay,
                onPlayTrack = controller::playFromHistory,
                onToggleHeart = controller::toggleHeartForTrack,
                onBlockTrack = controller::blockTrack
            )
        }

        // 设置 Popover
        AnimatedVisibility(
            visibleState = fmVisibilityState(ui.showSettingsOverlay),
            enter = fadeIn(fmTween(140)) + scaleIn(fmTween(160), 0.94f, TransformOrigin(1f, 0f)),
            exit = fadeOut(fmTween(100)) + scaleOut(fmTween(110), 0.96f, TransformOrigin(1f, 0f))
        ) {
            FmSettingsOverlay(
                uiState = ui,
                palette = palette,
                topOffset = topPadding + titleBarHeight - 6.dp,
                bottomInset = bottomPadding,
                onDismiss = controller::closeSettingsOverlay,
                onToggleAcousticIndex = controller::setAcousticIndexEnabled,
                onToggleMergeGenres = controller::setMergeSimilarGenres,
                onToggleTimeOfDay = controller::setTimeOfDayEnabled,
                onExportLogs = controller::exportLogs,
                onExportBackup = controller::exportProfileBackup,
                onImportBackup = controller::importProfileBackup,
                onImportHostFavorites = controller::importHeartsFromHostFavorites,
                onImportPlaylist = controller::importHeartsFromPlaylist,
                onRestoreBlocked = controller::restoreBlocked,
                onRestoreBlockedBatch = controller::restoreBlockedBatch,
                onRestoreAllBlocked = controller::restoreAllBlocked,
                onResetTasteProfile = controller::resetTasteProfile,
                onOpenOnboarding = controller::openOnboarding,
                onSyncLibrary = controller::syncLibraryNow
            )
        }

        // 新手引导 Popover
        AnimatedVisibility(
            visibleState = fmVisibilityState(ui.showOnboarding),
            enter = fadeIn(fmTween(150)) + scaleIn(fmTween(170), 0.96f, TransformOrigin(0.5f, 0.25f)),
            exit = fadeOut(fmTween(110)) + scaleOut(fmTween(120), 0.97f, TransformOrigin(0.5f, 0.25f))
        ) {
            FmOnboardingOverlay(
                palette = palette,
                anchors = anchors,
                onSkip = { controller.dismissOnboarding(markCompleted = true) },
                onFinish = { controller.dismissOnboarding(markCompleted = true) }
            )
        }

        Box(modifier = Modifier.fillMaxSize()) {
            AnimatedVisibility(
                visible = toastVisible && !activeToastNotice.isNullOrBlank(),
                enter = fadeIn(fmTween(160)) + slideInVertically(fmTween(180)) { it / 3 },
                exit = fadeOut(fmTween(140)) + slideOutVertically(fmTween(140)) { it / 3 },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = bottomPadding + 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(palette.toastBg)
                        .border(1.dp, palette.toastBorder, CircleShape)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = activeToastNotice.orEmpty(),
                        style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp, letterSpacing = 0.2.sp),
                        color = palette.toastText
                    )
                    if (activeToastHasUndo && session.lastTrashUndo != null) {
                        val undoSource = remember { MutableInteractionSource() }
                        val undoHovered by undoSource.collectIsHoveredAsState()
                        val undoPressed by undoSource.collectIsPressedAsState()
                        Text(
                            text = "撤销",
                            style = SaltTheme.textStyles.main.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
                            color = palette.toastAction,
                            modifier = Modifier
                                .fmPressScale(undoPressed, 0.92f)
                                .clip(CircleShape)
                                .background(palette.accent.copy(alpha = if (undoPressed) 0.42f else if (undoHovered) 0.34f else 0.26f))
                                .hoverable(undoSource)
                                .fmClickable(undoSource) {
                                    toastVisible = false
                                    controller.undoLastTrash()
                                }
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FmTopBarIconButton(
    tooltip: String,
    active: Boolean,
    badgeText: String?,
    palette: FmPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit
) {
    FmTooltipBox(tooltip = tooltip, palette = palette, above = false, modifier = modifier) { source ->
        val hovered by source.collectIsHoveredAsState()
        val pressed by source.collectIsPressedAsState()
        val bg by animateColorAsState(
            targetValue = when {
                active -> palette.accentSoft
                pressed -> palette.border
                hovered -> palette.hoverBg
                else -> Color.Transparent
            },
            animationSpec = fmTween(100)
        )
        Box(
            modifier = Modifier
                .size(36.dp)
                .fmPressScale(pressed, 0.90f)
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(bg)
                    .hoverable(source)
                    .fmClickable(source, onClick = onClick),
                contentAlignment = Alignment.Center
            ) {
                icon(if (active || hovered) palette.accentText.takeIf { active } ?: palette.textPrimary else palette.textSecondary)
            }
            if (badgeText != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .clip(CircleShape)
                        .background(palette.accent)
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = badgeText,
                        style = SaltTheme.textStyles.main.copy(fontSize = 8.5.sp, fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun FmAcousticStatusStrip(
    status: AcousticIndexStatus,
    palette: FmPalette,
    onTogglePause: () -> Unit,
    onDismiss: () -> Unit
) {
    val processed = (status.indexedCount + status.failedCount).coerceAtMost(status.totalCount)
    val isComplete = status.available && !status.running && !status.paused &&
        status.totalCount > 0 && processed >= status.totalCount
    val fraction = when {
        isComplete -> 1f
        status.totalCount > 0 -> (processed.toFloat() / status.totalCount.toFloat()).coerceIn(0f, 1f)
        else -> 0f
    }
    val label = when {
        !status.available && !status.running -> "当前环境暂不支持声学分析"
        isComplete -> "声学分析已完成 · %,d 首".format(status.indexedCount)
        status.paused -> "声学分析已暂停 · %,d / %,d".format(status.indexedCount, status.totalCount)
        else -> "声学分析 · %,d / %,d".format(status.indexedCount, status.totalCount)
    }
    val animFraction by animateFloatAsState(targetValue = fraction, animationSpec = fmTween(220))
    val barColor by animateColorAsState(targetValue = if (isComplete) palette.success else palette.accent, animationSpec = fmTween(220))
    val canTogglePause = status.available && (status.running || status.paused)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.subtleBg)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (isComplete) {
                FmCheckIcon(size = 15.dp, color = palette.success)
            }
            Box(
                modifier = Modifier
                    .width(120.dp)
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(palette.border)
            ) {
                if (animFraction > 0.002f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(animFraction)
                            .clip(CircleShape)
                            .background(barColor)
                    )
                }
            }
            Text(
                text = label,
                style = SaltTheme.textStyles.main.copy(fontSize = 12.sp, letterSpacing = 0.25.sp),
                color = if (isComplete) palette.textPrimary else palette.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        when {
            isComplete || !status.available -> {
                FmTooltipBox(tooltip = "收起提示条", palette = palette) { source ->
                    val hovered by source.collectIsHoveredAsState()
                    val pressed by source.collectIsPressedAsState()
                    Box(
                        modifier = Modifier
                            .fmPressScale(pressed, 0.88f)
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(if (pressed) palette.border else if (hovered) palette.hoverBg else Color.Transparent)
                            .hoverable(source)
                            .fmClickable(source, onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        FmCloseIcon(size = 14.dp, color = if (hovered) palette.textPrimary else palette.textSecondary)
                    }
                }
            }
            canTogglePause -> {
                FmTooltipBox(tooltip = if (status.paused) "继续声学分析" else "暂停声学分析", palette = palette) { source ->
                    val hovered by source.collectIsHoveredAsState()
                    val pressed by source.collectIsPressedAsState()
                    Box(
                        modifier = Modifier
                            .fmPressScale(pressed, 0.88f)
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(if (pressed) palette.border else if (hovered) palette.hoverBg else Color.Transparent)
                            .hoverable(source)
                            .fmClickable(source, onClick = onTogglePause),
                        contentAlignment = Alignment.Center
                    ) {
                        if (status.paused) {
                            FmPlayIcon(size = 15.dp, color = if (hovered) palette.textPrimary else palette.textSecondary)
                        } else {
                            FmPauseIcon(size = 15.dp, color = if (hovered) palette.textPrimary else palette.textSecondary)
                        }
                    }
                }
            }
        }
    }
}
