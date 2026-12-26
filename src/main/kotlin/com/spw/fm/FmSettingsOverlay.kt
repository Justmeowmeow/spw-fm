package com.spw.fm

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.graphics.SolidColor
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
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Switcher
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.itemsIndexed
import com.moriafly.salt.ui.popup.PopupMenuDefaults
import kotlinx.coroutines.delay

private enum class SettingsConfirmAction {
    NONE,
    DISABLE_ACOUSTIC,
    IMPORT_BACKUP,
    RESTORE_ALL_BLOCKED,
    RESET_TASTE
}

/**
 * 右上角锚定设置 Popover：
 * 集成声学分析、曲风归并、时段微调、刷新曲库、备份恢复、歌单/收藏导入红心、屏蔽搜索批量恢复、导出日志与重置。
 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun FmSettingsOverlay(
    uiState: FmUiState,
    palette: FmPalette,
    topOffset: Dp,
    bottomInset: Dp,
    onDismiss: () -> Unit,
    onToggleAcousticIndex: (Boolean) -> Unit,
    onToggleMergeGenres: (Boolean) -> Unit,
    onToggleTimeOfDay: (Boolean) -> Unit,
    onExportLogs: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onImportHostFavorites: () -> Unit,
    onImportPlaylist: (String) -> Unit,
    onRestoreBlocked: (String) -> Unit,
    onRestoreBlockedBatch: (Collection<String>) -> Unit,
    onRestoreAllBlocked: () -> Unit,
    onResetTasteProfile: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onSyncLibrary: () -> Unit
) {
    val blocked = uiState.session.blockedTracks
    val playlists = uiState.session.hostPlaylists
    val nonEmptyPlaylists = remember(playlists) { playlists.filter { it.trackIds.isNotEmpty() } }
    val hostFavCount = uiState.session.hostFavoriteCount
    val popupStyle = PopupMenuDefaults.style()
    val panelShape = RoundedCornerShape(14.dp)
    val focusRequester = remember { FocusRequester() }
    var pendingConfirm by remember { mutableStateOf(SettingsConfirmAction.NONE) }
    var showImportSection by remember { mutableStateOf(false) }
    var showBlockedSection by remember { mutableStateOf(false) }
    var blockedQuery by remember { mutableStateOf("") }
    val selectedKeys = remember { mutableStateListOf<String>() }
    var refreshPulse by remember { mutableIntStateOf(0) }
    var refreshDone by remember { mutableStateOf(false) }
    var exportPulse by remember { mutableIntStateOf(0) }
    var exportDone by remember { mutableStateOf(false) }

    val filteredBlocked = remember(blocked, blockedQuery) {
        val q = blockedQuery.trim()
        if (q.isEmpty()) blocked
        else blocked.filter { it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true) }
    }

    LaunchedEffect(blocked) {
        val valid = blocked.map { it.trackKey }.toSet()
        selectedKeys.removeAll { it !in valid }
        if (blocked.isEmpty()) {
            showBlockedSection = false
            blockedQuery = ""
        }
    }
    LaunchedEffect(refreshPulse) {
        if (refreshPulse > 0) {
            refreshDone = true
            delay(1400L)
            refreshDone = false
        }
    }
    LaunchedEffect(exportPulse) {
        if (exportPulse > 0) {
            exportDone = true
            delay(1200L)
            exportDone = false
        }
    }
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
                .padding(top = topOffset, start = 16.dp, end = SaltTheme.dimens.padding, bottom = bottomInset)
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 376.dp)
                    .fillMaxWidth()
                    .heightIn(max = 580.dp)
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
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "设置",
                        style = SaltTheme.textStyles.main.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.textPrimary
                    )
                    FmPopoverCloseButton(palette = palette, onClick = onDismiss)
                }

                // 可滚动设置主体：3 组清爽卡片 + 底部极简工具栏
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (uiState.storageWarnings.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.dangerSoft)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            uiState.storageWarnings.forEach { warn ->
                                Text(
                                    text = warn,
                                    style = SaltTheme.textStyles.main.copy(fontSize = 11.sp),
                                    color = palette.danger
                                )
                            }
                        }
                    }

                    // 分组 1：推荐与分析
                    Column(modifier = Modifier.fillMaxWidth()) {
                        FmSettingsSectionHeader("推荐与分析", palette)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.cardBg)
                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                        ) {
                            FmSettingSwitchRow(
                                title = "声学特征分析",
                                subtitle = "后台分析歌曲节奏与氛围，提升选曲衔接度",
                                checked = uiState.settings.acousticIndexEnabled,
                                palette = palette,
                                onChange = { nextEnabled ->
                                    if (!nextEnabled && uiState.acousticStatus.running) {
                                        pendingConfirm = SettingsConfirmAction.DISABLE_ACOUSTIC
                                    } else {
                                        pendingConfirm = SettingsConfirmAction.NONE
                                        onToggleAcousticIndex(nextEnabled)
                                    }
                                }
                            )
                            AnimatedVisibility(
                                visible = pendingConfirm == SettingsConfirmAction.DISABLE_ACOUSTIC,
                                enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
                                exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
                            ) {
                                Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
                                    FmPopconfirmBubble(
                                        prompt = "确定暂停并关闭？",
                                        confirmText = "关闭",
                                        palette = palette,
                                        onConfirm = {
                                            pendingConfirm = SettingsConfirmAction.NONE
                                            onToggleAcousticIndex(false)
                                        },
                                        onDismiss = { pendingConfirm = SettingsConfirmAction.NONE }
                                    )
                                }
                            }
                            FmSettingDivider(palette)
                            FmSettingSwitchRow(
                                title = "智能归并同义曲风",
                                subtitle = "合并中英文混写曲风（如 MandarinPop / 国语流行）",
                                checked = uiState.settings.mergeSimilarGenres,
                                palette = palette,
                                onChange = onToggleMergeGenres
                            )
                            FmSettingDivider(palette)
                            FmSettingSwitchRow(
                                title = "按时段微调氛围",
                                subtitle = "早晚与深夜自动略微贴合当下听感",
                                checked = uiState.settings.timeOfDayEnabled,
                                palette = palette,
                                onChange = onToggleTimeOfDay
                            )
                        }
                    }

                    // 分组 2：曲库与红心
                    Column(modifier = Modifier.fillMaxWidth()) {
                        FmSettingsSectionHeader("曲库与红心", palette)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.cardBg)
                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                        ) {
                            FmSettingActionRow(
                                title = "刷新曲库",
                                subtitle = "同步新增曲目与标签变更",
                                palette = palette
                            ) {
                                FmActionPill(
                                    label = if (refreshDone) "已刷新" else "刷新",
                                    palette = palette,
                                    active = refreshDone,
                                    accentColor = palette.success,
                                    onClick = {
                                        refreshPulse++
                                        onSyncLibrary()
                                    }
                                )
                            }
                            FmSettingDivider(palette)
                            FmSettingActionRow(
                                title = "导入红心曲目",
                                subtitle = "从播放器收藏或歌单快速导入",
                                palette = palette
                            ) {
                                FmActionPill(
                                    label = if (showImportSection) "收起" else "展开",
                                    palette = palette,
                                    onClick = { showImportSection = !showImportSection }
                                )
                            }
                            AnimatedVisibility(
                                visible = showImportSection,
                                enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
                                exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    if (hostFavCount == 0 && nonEmptyPlaylists.isEmpty()) {
                                        Text(
                                            text = "暂未检测到可导入的歌单或收藏",
                                            style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp),
                                            color = palette.textMuted,
                                            modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp)
                                        )
                                    } else {
                                        if (hostFavCount > 0) {
                                            FmImportRow("播放器已收藏", "$hostFavCount 首", palette, onImportHostFavorites)
                                        }
                                        nonEmptyPlaylists.forEach { pl ->
                                            FmImportRow(pl.title, "${pl.trackIds.size} 首", palette) {
                                                onImportPlaylist(pl.id)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 分组 3：数据与屏蔽
                    Column(modifier = Modifier.fillMaxWidth()) {
                        FmSettingsSectionHeader("数据与屏蔽", palette)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.cardBg)
                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                        ) {
                            FmSettingActionRow(
                                title = "不再播放",
                                subtitle = if (blocked.isEmpty()) "暂无屏蔽曲目" else "已屏蔽 ${blocked.size} 首",
                                palette = palette
                            ) {
                                if (blocked.isNotEmpty()) {
                                    FmActionPill(
                                        label = if (showBlockedSection) "收起" else "管理",
                                        palette = palette,
                                        onClick = { showBlockedSection = !showBlockedSection }
                                    )
                                }
                            }
                            AnimatedVisibility(
                                visible = showBlockedSection && blocked.isNotEmpty(),
                                enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
                                exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(palette.subtleBg)
                                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(8.dp))
                                                .padding(horizontal = 9.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            FmSearchIcon(size = 13.dp, color = palette.textMuted)
                                            Box(modifier = Modifier.weight(1f)) {
                                                if (blockedQuery.isEmpty()) {
                                                    Text(
                                                        text = "搜索歌名或歌手…",
                                                        style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp),
                                                        color = palette.textMuted
                                                    )
                                                }
                                                @Suppress("DEPRECATION")
                                                BasicTextField(
                                                    value = blockedQuery,
                                                    onValueChange = { blockedQuery = it },
                                                    singleLine = true,
                                                    cursorBrush = SolidColor(palette.accentText),
                                                    textStyle = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp, color = palette.textPrimary),
                                                    modifier = Modifier.fillMaxWidth()
                                                )
                                            }
                                            if (blockedQuery.isNotEmpty()) {
                                                val clearSrc = remember { MutableInteractionSource() }
                                                val clearHovered by clearSrc.collectIsHoveredAsState()
                                                val clearPressed by clearSrc.collectIsPressedAsState()
                                                Box(
                                                    modifier = Modifier
                                                        .fmPressScale(clearPressed, 0.88f)
                                                        .size(18.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            when {
                                                                clearPressed -> palette.border
                                                                clearHovered -> palette.hoverBg
                                                                else -> Color.Transparent
                                                            }
                                                        )
                                                        .hoverable(clearSrc)
                                                        .fmClickable(clearSrc) { blockedQuery = "" },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    FmCloseIcon(
                                                        size = 9.dp,
                                                        color = if (clearHovered || clearPressed) palette.textPrimary else palette.textMuted
                                                    )
                                                }
                                            }
                                        }
                                        if (selectedKeys.isNotEmpty()) {
                                            FmActionPill(
                                                label = "恢复(${selectedKeys.size})",
                                                palette = palette,
                                                onClick = {
                                                    val copy = selectedKeys.toList()
                                                    selectedKeys.clear()
                                                    onRestoreBlockedBatch(copy)
                                                }
                                            )
                                        }
                                        val allSrc = remember { MutableInteractionSource() }
                                        val allHov by allSrc.collectIsHoveredAsState()
                                        val allPrs by allSrc.collectIsPressedAsState()
                                        Text(
                                            text = "全部恢复",
                                            style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                            color = palette.accentText,
                                            modifier = Modifier
                                                .fmPressScale(allPrs, 0.93f)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(if (allPrs) palette.accentSoft else if (allHov) palette.hoverBg else Color.Transparent)
                                                .hoverable(allSrc)
                                                .fmClickable(allSrc) { pendingConfirm = SettingsConfirmAction.RESTORE_ALL_BLOCKED }
                                                .padding(horizontal = 6.dp, vertical = 4.dp)
                                        )
                                    }

                                    AnimatedVisibility(
                                        visible = pendingConfirm == SettingsConfirmAction.RESTORE_ALL_BLOCKED,
                                        enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
                                        exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
                                    ) {
                                        Box(Modifier.padding(horizontal = 12.dp)) {
                                            FmPopconfirmBubble(
                                                prompt = "恢复全部 ${blocked.size} 首？",
                                                confirmText = "恢复",
                                                palette = palette,
                                                onConfirm = {
                                                    pendingConfirm = SettingsConfirmAction.NONE
                                                    selectedKeys.clear()
                                                    onRestoreAllBlocked()
                                                },
                                                onDismiss = { pendingConfirm = SettingsConfirmAction.NONE }
                                            )
                                        }
                                    }

                                    if (filteredBlocked.isEmpty()) {
                                        Box(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "没有匹配的曲目",
                                                style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp),
                                                color = palette.textMuted
                                            )
                                        }
                                    } else {
                                        LazyColumn(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(minOf(filteredBlocked.size * 44, 152).dp)
                                        ) {
                                            itemsIndexed(
                                                items = filteredBlocked,
                                                key = { index, item -> "${item.trackKey}#$index" }
                                            ) { _, item ->
                                                val checked = item.trackKey in selectedKeys
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    val checkSrc = remember(item.trackKey) { MutableInteractionSource() }
                                                    Box(
                                                        modifier = Modifier
                                                            .size(18.dp)
                                                            .clip(RoundedCornerShape(5.dp))
                                                            .background(if (checked) palette.accent else palette.subtleBg)
                                                            .border(1.dp, if (checked) palette.accent else palette.border, RoundedCornerShape(5.dp))
                                                            .fmClickable(checkSrc) {
                                                                if (checked) selectedKeys.remove(item.trackKey)
                                                                else selectedKeys.add(item.trackKey)
                                                            },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        if (checked) FmCheckIcon(size = 11.dp, color = Color.White)
                                                    }
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = item.title,
                                                            style = SaltTheme.textStyles.main.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                            color = palette.textPrimary,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        Text(
                                                            text = item.subtitle,
                                                            style = SaltTheme.textStyles.main.copy(fontSize = 10.5.sp),
                                                            color = palette.textSecondary,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                    FmActionPill(label = "恢复", palette = palette) {
                                                        selectedKeys.remove(item.trackKey)
                                                        onRestoreBlocked(item.trackKey)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            FmSettingDivider(palette)
                            FmSettingActionRow(
                                title = "喜好备份",
                                subtitle = "导出或从本地备份文件恢复",
                                palette = palette
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    FmActionPill(label = "导出", palette = palette, onClick = onExportBackup)
                                    FmActionPill(label = "导入", palette = palette) {
                                        pendingConfirm = SettingsConfirmAction.IMPORT_BACKUP
                                    }
                                }
                            }
                            AnimatedVisibility(
                                visible = pendingConfirm == SettingsConfirmAction.IMPORT_BACKUP,
                                enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
                                exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
                            ) {
                                Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
                                    FmPopconfirmBubble(
                                        prompt = "用备份覆盖当前喜好？",
                                        confirmText = "选择文件",
                                        palette = palette,
                                        onConfirm = {
                                            pendingConfirm = SettingsConfirmAction.NONE
                                            onImportBackup()
                                        },
                                        onDismiss = { pendingConfirm = SettingsConfirmAction.NONE }
                                    )
                                }
                            }

                            FmSettingDivider(palette)
                            FmSettingActionRow(
                                title = "重置本地喜好",
                                subtitle = "清空红心、完播与跳过记录",
                                palette = palette
                            ) {
                                val resetSource = remember { MutableInteractionSource() }
                                val resetHovered by resetSource.collectIsHoveredAsState()
                                val resetPressed by resetSource.collectIsPressedAsState()
                                Text(
                                    text = "重置",
                                    style = SaltTheme.textStyles.main.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.danger,
                                    modifier = Modifier
                                        .fmPressScale(resetPressed, 0.93f)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                resetPressed -> palette.danger.copy(alpha = if (palette.isDark) 0.34f else 0.24f)
                                                resetHovered -> palette.danger.copy(alpha = if (palette.isDark) 0.26f else 0.19f)
                                                else -> palette.dangerSoft
                                            }
                                        )
                                        .hoverable(resetSource)
                                        .fmClickable(resetSource) { pendingConfirm = SettingsConfirmAction.RESET_TASTE }
                                        .padding(horizontal = 12.dp, vertical = 5.dp)
                                )
                            }
                            AnimatedVisibility(
                                visible = pendingConfirm == SettingsConfirmAction.RESET_TASTE,
                                enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
                                exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
                            ) {
                                Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
                                    FmPopconfirmBubble(
                                        prompt = "重置喜好（保留屏蔽）？",
                                        confirmText = "重置",
                                        dangerous = true,
                                        palette = palette,
                                        onConfirm = {
                                            pendingConfirm = SettingsConfirmAction.NONE
                                            onResetTasteProfile()
                                        },
                                        onDismiss = { pendingConfirm = SettingsConfirmAction.NONE }
                                    )
                                }
                            }
                        }
                    }

                    // 底部极简工具栏
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        FmQuietFooterLink(
                            label = if (exportDone) "已导出日志" else "导出日志",
                            active = exportDone,
                            accentColor = palette.success,
                            palette = palette,
                            onClick = {
                                exportPulse++
                                onExportLogs()
                            }
                        )
                        FmQuietFooterLink(
                            label = "重新查看新手引导",
                            palette = palette,
                            onClick = onOpenOnboarding
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FmSettingsSectionHeader(
    title: String,
    palette: FmPalette
) {
    Text(
        text = title,
        style = SaltTheme.textStyles.main.copy(
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.5.sp
        ),
        color = palette.accentText,
        modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 4.dp)
    )
}

@Composable
private fun FmSettingActionRow(
    title: String,
    subtitle: String,
    palette: FmPalette,
    trailing: @Composable () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                color = palette.textPrimary
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = subtitle,
                style = SaltTheme.textStyles.main.copy(fontSize = 10.5.sp, letterSpacing = 0.2.sp),
                color = palette.textSecondary
            )
        }
        trailing()
    }
}

@Composable
private fun FmQuietFooterLink(
    label: String,
    palette: FmPalette,
    active: Boolean = false,
    accentColor: Color = palette.accentText,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    Text(
        text = label,
        style = SaltTheme.textStyles.main.copy(
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            letterSpacing = 0.2.sp
        ),
        color = when {
            active -> accentColor
            hovered || pressed -> palette.textPrimary
            else -> palette.textSecondary
        },
        modifier = Modifier
            .fmPressScale(pressed, 0.94f)
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    pressed -> palette.border
                    hovered -> palette.hoverBg
                    else -> Color.Transparent
                }
            )
            .hoverable(source)
            .fmClickable(source, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

@OptIn(UnstableSaltUiApi::class)
@Composable
private fun FmSettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    palette: FmPalette,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                color = palette.textPrimary
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = subtitle,
                style = SaltTheme.textStyles.main.copy(fontSize = 10.5.sp, letterSpacing = 0.2.sp),
                color = palette.textSecondary
            )
        }
        Switcher(checked, onChange)
    }
}

@Composable
private fun FmSettingDivider(palette: FmPalette) {
    Box(Modifier.padding(horizontal = 14.dp)) { ItemDivider(color = palette.borderSubtle) }
}

@Composable
private fun FmImportRow(
    title: String,
    meta: String,
    palette: FmPalette,
    onImport: () -> Unit
) {
    var pulse by remember { mutableIntStateOf(0) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(pulse) {
        if (pulse > 0) {
            done = true
            delay(1400L)
            done = false
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(palette.subtleBg)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = SaltTheme.textStyles.main.copy(fontSize = 12.sp),
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = meta,
            style = SaltTheme.textStyles.main.copy(fontSize = 11.sp),
            color = palette.textMuted
        )
        FmActionPill(
            label = if (done) "已导入" else "导入",
            palette = palette,
            active = done,
            accentColor = palette.success,
            onClick = {
                pulse++
                onImport()
            }
        )
    }
}
