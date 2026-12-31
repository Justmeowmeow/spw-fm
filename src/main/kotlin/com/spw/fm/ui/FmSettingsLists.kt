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
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.itemsIndexed
import kotlinx.coroutines.delay

@Composable
internal fun FmHeartImportSection(
    hostFavCount: Int,
    nonEmptyPlaylists: List<HostPlaylistSummary>,
    palette: FmPalette,
    onImportHostFavorites: () -> Unit,
    onImportPlaylist: (String) -> Unit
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

@Composable
internal fun FmBlockedTracksSection(
    blocked: List<BlockedTrackItem>,
    filteredBlocked: List<BlockedTrackItem>,
    blockedQuery: String,
    selectedKeys: MutableList<String>,
    showRestoreAllConfirm: Boolean,
    palette: FmPalette,
    onQueryChange: (String) -> Unit,
    onRequestRestoreAll: () -> Unit,
    onCancelRestoreAll: () -> Unit,
    onRestoreBlocked: (String) -> Unit,
    onRestoreBlockedBatch: (Collection<String>) -> Unit,
    onRestoreAllBlocked: () -> Unit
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
                        onValueChange = onQueryChange,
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
                            .fmClickable(clearSrc) { onQueryChange("") },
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
                    .fmClickable(allSrc, onClick = onRequestRestoreAll)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            )
        }

        AnimatedVisibility(
            visible = showRestoreAllConfirm,
            enter = fadeIn(fmTween(120)) + expandVertically(fmTween(140)),
            exit = fadeOut(fmTween(100)) + shrinkVertically(fmTween(120))
        ) {
            Box(Modifier.padding(horizontal = 12.dp)) {
                FmPopconfirmBubble(
                    prompt = "恢复全部 ${blocked.size} 首？",
                    confirmText = "恢复",
                    palette = palette,
                    onConfirm = {
                        selectedKeys.clear()
                        onRestoreAllBlocked()
                    },
                    onDismiss = onCancelRestoreAll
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

@Composable
internal fun FmImportRow(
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
