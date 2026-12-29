package com.spw.fm

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.layout.LayoutCoordinates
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

/** 左栏单曲电台主卡片：对齐定稿原型（32dp 图标徽章 + 单行标题/曲数 + 仅私人电台模式胶囊 + 居中封面 + 四圆钮）。 */
@Composable
internal fun FmStageCard(
    session: FmSessionState,
    artworkLoader: FmArtworkLoader?,
    palette: FmPalette,
    onSelectMode: (FmMode) -> Unit,
    onToggleHeart: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onTrash: () -> Unit,
    onBackToPersonal: () -> Unit,
    onRetryLoad: () -> Unit,
    onSnoozeArtist: () -> Unit = {},
    onSnoozeAlbum: () -> Unit = {},
    onClearSnoozedArtist: (String) -> Unit = {},
    onClearSnoozedAlbum: (String) -> Unit = {},
    onClearAllSnoozed: () -> Unit = {},
    mergeSimilarGenres: Boolean = true,
    onHeaderPositioned: ((LayoutCoordinates) -> Unit)? = null,
    onModePositioned: ((LayoutCoordinates) -> Unit)? = null,
    onTransportPositioned: ((LayoutCoordinates) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val activeEntry = session.channels.firstOrNull { it.channel.id == session.activeChannel.id }
    val playableCount = activeEntry?.playableCount ?: 0
    val isPersonal = session.activeChannel == FmChannel.Personal
    val isHeartChannel = session.activeChannel == FmChannel.Heart
    val isRecentAdded = session.activeChannel == FmChannel.RecentAdded
    val track = session.currentTrack
    val isHearted = track != null && session.profile.feedbackFor(track.trackKey).hearted

    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.cardBg)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 卡片顶栏：32dp 圆角徽章 + 单行频道名与曲数 + 模式切换胶囊
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = if (onHeaderPositioned != null) Modifier.onGloballyPositioned(onHeaderPositioned) else Modifier
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isHeartChannel) palette.heartSoft else palette.accentSoft),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        isHeartChannel -> FmHeartIcon(filled = false, size = 18.dp, color = palette.heart)
                        isRecentAdded -> FmRecentAddedIcon(size = 18.dp, color = palette.accent)
                        isPersonal -> FmRadioIcon(size = 18.dp, color = palette.accent)
                        else -> FmAudioWaveIcon(size = 18.dp, color = palette.accent)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = session.activeChannel.name,
                        style = SaltTheme.textStyles.main.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.2).sp
                        ),
                        color = palette.textPrimary
                    )
                    Text(
                        text = "$playableCount 首",
                        style = SaltTheme.textStyles.main.copy(fontSize = 12.sp, letterSpacing = 0.35.sp),
                        color = palette.textSecondary
                    )
                }
            }

            if (isPersonal) {
                FmElasticModeSwitcher(
                    activeMode = session.activeMode,
                    palette = palette,
                    onSelectMode = onSelectMode,
                    modifier = if (onModePositioned != null) Modifier.onGloballyPositioned(onModePositioned) else Modifier
                )
            }
        }

        // 临时跳过标签条（限宽防撑破，超过 2 项折叠为 +N 并提供清空）
        if (session.snoozedArtists.isNotEmpty() || session.snoozedAlbums.isNotEmpty()) {
            val totalSnoozed = session.snoozedArtists.size + session.snoozedAlbums.size
            val chips = buildList<Pair<String, () -> Unit>> {
                session.snoozedArtists.forEach { (k, label) -> add(label to { onClearSnoozedArtist(k) }) }
                session.snoozedAlbums.forEach { (k, label) -> add("《$label》" to { onClearSnoozedAlbum(k) }) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "今天不听：",
                    style = SaltTheme.textStyles.main.copy(fontSize = 11.sp),
                    color = palette.textMuted
                )
                chips.take(2).forEach { (label, remove) ->
                    FmSnoozeChip(label = label, palette = palette, onRemove = remove)
                }
                if (totalSnoozed > 2) {
                    Text(
                        text = "+${totalSnoozed - 2}",
                        style = SaltTheme.textStyles.main.copy(fontSize = 11.sp),
                        color = palette.textMuted
                    )
                }
                Spacer(Modifier.weight(1f))
                val clearSrc = remember { MutableInteractionSource() }
                val clearHov by clearSrc.collectIsHoveredAsState()
                Text(
                    text = "清空",
                    style = SaltTheme.textStyles.main.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = if (clearHov) palette.accentText else palette.textMuted,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .hoverable(clearSrc)
                        .fmClickable(clearSrc, onClick = onClearAllSnoozed)
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }

        // 故障/权限提示横幅
        when {
            session.loadStatus == LibraryLoadStatus.PERMISSION_DENIED -> {
                FmStatusBanner(
                    text = "请授予「读取音乐库」权限后点击重试",
                    actionLabel = "重试",
                    palette = palette,
                    onAction = onRetryLoad
                )
            }
            session.playbackUnavailable -> {
                FmStatusBanner(
                    text = "播放状态暂时不可用，已暂停自动切歌",
                    actionLabel = null,
                    palette = palette,
                    onAction = {}
                )
            }
        }

        // 中部封面与曲目信息（水平轻移过渡，符合「下一首」切换直觉）
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center
        ) {
            val reduced = LocalFmReducedMotion.current
            AnimatedContent(
                targetState = track,
                transitionSpec = {
                    val enterMs = if (reduced) 0 else 210
                    val exitMs = if (reduced) 0 else 130
                    if (reduced) {
                        fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                    } else {
                        (fadeIn(tween(enterMs)) + slideInHorizontally(tween(enterMs)) { it / 22 }) togetherWith
                            (fadeOut(tween(exitMs)) + slideOutHorizontally(tween(exitMs)) { -it / 26 })
                    }
                },
                contentKey = { it?.trackKey ?: "__empty__" }
            ) { current ->
                if (current != null) {
                    FmTrackHero(
                        track = current,
                        reason = session.currentReason,
                        mergeSimilarGenres = mergeSimilarGenres,
                        artworkLoader = artworkLoader,
                        palette = palette,
                        onSnoozeArtist = onSnoozeArtist,
                        onSnoozeAlbum = onSnoozeAlbum
                    )
                } else {
                    FmEmptyState(
                        session = session,
                        palette = palette,
                        onBackToPersonal = onBackToPersonal,
                        onRetryLoad = onRetryLoad
                    )
                }
            }
        }

        // 进度条（向前推进平滑插值，切歌或回跳立即归位）
        val dur = session.durationMs.coerceAtLeast(track?.durationMs ?: 0L)
        val rawFraction = if (dur > 0L) (session.positionMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
        val reduced = LocalFmReducedMotion.current
        var lastFraction by remember(track?.trackKey) { androidx.compose.runtime.mutableFloatStateOf(rawFraction) }
        val isForward = rawFraction >= lastFraction
        LaunchedEffect(rawFraction, track?.trackKey) { lastFraction = rawFraction }
        val smoothFraction by animateFloatAsState(
            targetValue = rawFraction,
            animationSpec = if (reduced || !isForward) snap() else tween(260)
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(palette.subtleBg)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(smoothFraction)
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(palette.accent)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formatTimeMs(session.positionMs),
                    style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp, letterSpacing = 0.4.sp),
                    color = palette.textMuted
                )
                Text(
                    text = formatTimeMs(dur),
                    style = SaltTheme.textStyles.main.copy(fontSize = 11.5.sp, letterSpacing = 0.4.sp),
                    color = palette.textMuted
                )
            }
        }

        FmTransportControls(
            hasTrack = track != null,
            hasPool = playableCount > 0,
            isPlaying = session.isPlaying,
            isHearted = isHearted,
            palette = palette,
            onToggleHeart = onToggleHeart,
            onTogglePlayPause = onTogglePlayPause,
            onSkipNext = onSkipNext,
            onTrash = onTrash,
            modifier = if (onTransportPositioned != null) Modifier.onGloballyPositioned(onTransportPositioned) else Modifier
        )
    }
}

/** 粘连 + Q 弹双端错峰弹簧滑动模式切换胶囊（默认 / 熟悉 / 探索）。 */
@Composable
private fun FmElasticModeSwitcher(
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
private fun FmSnoozeChip(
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

@Composable
private fun FmTrackHero(
    track: FmTrack,
    reason: String?,
    mergeSimilarGenres: Boolean,
    artworkLoader: FmArtworkLoader?,
    palette: FmPalette,
    onSnoozeArtist: () -> Unit,
    onSnoozeAlbum: () -> Unit
) {
    val tags = remember(track.trackKey, mergeSimilarGenres) {
        val features = MetadataFeatureExtractor.extract(track, mergeSimilarGenres)
        buildList {
            if (features.language != LanguageHint.OTHER) add(features.language.displayName)
            addAll(features.genres.take(2))
        }
    }
    var showSnoozeMenu by remember(track.trackKey) { mutableStateOf(false) }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val isCompact = maxWidth < 440.dp
        val infoBlock: @Composable (Modifier) -> Unit = { colMod ->
            Column(
                modifier = colMod,
                horizontalAlignment = if (isCompact) Alignment.CenterHorizontally else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = track.title.ifBlank { "未知曲目" },
                    style = SaltTheme.textStyles.main.copy(
                        fontSize = if (isCompact) 22.sp else 26.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.5).sp,
                        lineHeight = if (isCompact) 28.sp else 32.sp
                    ),
                    color = palette.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = track.artist.ifBlank { "未知歌手" },
                    style = SaltTheme.textStyles.main.copy(
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.2.sp
                    ),
                    color = palette.textPrimary.copy(alpha = 0.88f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val albumLine = buildString {
                    append(track.album.ifBlank { "未知专辑" })
                    if (track.year > 0) append(" · ${track.year}")
                }
                Text(
                    text = albumLine,
                    style = SaltTheme.textStyles.main.copy(fontSize = 13.sp, letterSpacing = 0.25.sp),
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!reason.isNullOrBlank() || tags.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!reason.isNullOrBlank()) {
                            Text(
                                text = reason,
                                style = SaltTheme.textStyles.main.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.25.sp
                                ),
                                color = palette.accentText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = 104.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(palette.accentSoft)
                                    .border(1.dp, palette.accentBorder, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                        tags.forEach { tag ->
                            Text(
                                text = tag,
                                style = SaltTheme.textStyles.main.copy(fontSize = 11.sp, letterSpacing = 0.35.sp),
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = 104.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(palette.subtleBg)
                                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                if (track.artist.isNotBlank() || track.album.isNotBlank()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FmTooltipBox(tooltip = "今天先不听此歌手/专辑", palette = palette) { snoozeSrc ->
                            val hovered by snoozeSrc.collectIsHoveredAsState()
                            val pressed by snoozeSrc.collectIsPressedAsState()
                            Row(
                                modifier = Modifier
                                    .fmPressScale(pressed, 0.92f)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (showSnoozeMenu) palette.accentSoft else if (pressed) palette.border else if (hovered) palette.hoverBg else Color.Transparent)
                                    .hoverable(snoozeSrc)
                                    .fmClickable(snoozeSrc) { showSnoozeMenu = !showSnoozeMenu }
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                FmSnoozeIcon(size = 12.dp, color = if (showSnoozeMenu || hovered) palette.textPrimary else palette.textMuted)
                                Text(
                                    text = "暂听别家",
                                    style = SaltTheme.textStyles.main.copy(fontSize = 10.5.sp),
                                    color = if (showSnoozeMenu || hovered) palette.textPrimary else palette.textMuted
                                )
                            }
                        }
                    }
                }
                AnimatedVisibility(
                    visible = showSnoozeMenu,
                    enter = fadeIn(fmTween(110)) + expandVertically(fmTween(130)),
                    exit = fadeOut(fmTween(90)) + shrinkVertically(fmTween(110))
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (track.artist.isNotBlank()) {
                            FmActionPill(label = "今天不听此歌手", palette = palette) {
                                showSnoozeMenu = false
                                onSnoozeArtist()
                            }
                        }
                        if (track.album.isNotBlank()) {
                            FmActionPill(label = "今天不听此专辑", palette = palette) {
                                showSnoozeMenu = false
                                onSnoozeAlbum()
                            }
                        }
                    }
                }
            }
        }

        if (isCompact) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                FmCoverArtwork(trackId = track.id, loader = artworkLoader, palette = palette, size = 148.dp)
                infoBlock(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                FmCoverArtwork(trackId = track.id, loader = artworkLoader, palette = palette, size = 192.dp)
                infoBlock(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun FmEmptyState(
    session: FmSessionState,
    palette: FmPalette,
    onBackToPersonal: () -> Unit,
    onRetryLoad: () -> Unit
) {
    val (title, desc) = when {
        session.loadStatus == LibraryLoadStatus.LOADING -> "正在准备电台…" to "正在读取本地曲库与听歌记录。"
        session.loadStatus == LibraryLoadStatus.PERMISSION_DENIED -> "缺少曲库读取权限" to "请在插件管理中授予曲库读取权限。"
        session.loadStatus == LibraryLoadStatus.FAILED -> "曲库读取失败" to "请稍后点击重试。"
        session.activeChannel == FmChannel.Heart -> "红心电台还是空的" to "点击红心即可将喜欢的歌曲收录到这里。"
        session.activeChannel == FmChannel.RecentAdded -> "最近入库暂无可播曲目" to "曲库新增歌曲后会自动出现在这里。"
        else -> "当前频道暂无可播曲目" to "可切回私人电台继续收听。"
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(20.dp)
    ) {
        FmHeartIcon(filled = false, size = 36.dp, color = palette.textMuted)
        Text(
            text = title,
            style = SaltTheme.textStyles.main.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
            color = palette.textPrimary
        )
        Text(
            text = desc,
            style = SaltTheme.textStyles.main.copy(fontSize = 13.sp),
            color = palette.textSecondary
        )
        if (session.loadStatus == LibraryLoadStatus.PERMISSION_DENIED || session.loadStatus == LibraryLoadStatus.FAILED) {
            Spacer(Modifier.height(4.dp))
            FmActionPill(label = "重试", palette = palette, onClick = onRetryLoad)
        } else if (session.activeChannel != FmChannel.Personal && session.loadStatus == LibraryLoadStatus.READY) {
            Spacer(Modifier.height(4.dp))
            FmActionPill(label = "回到私人电台", palette = palette, onClick = onBackToPersonal)
        }
    }
}

@Composable
private fun FmStatusBanner(
    text: String,
    actionLabel: String?,
    palette: FmPalette,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.dangerSoft)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = text,
            style = SaltTheme.textStyles.main.copy(fontSize = 12.5.sp),
            color = palette.danger,
            modifier = Modifier.weight(1f)
        )
        if (actionLabel != null) {
            FmActionPill(label = actionLabel, palette = palette, onClick = onAction)
        }
    }
}

@Composable
internal fun FmActionPill(
    label: String,
    palette: FmPalette,
    active: Boolean = false,
    accentColor: Color = palette.accentText,
    onClick: () -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = when {
            active -> accentColor.copy(alpha = if (palette.isDark) 0.22f else 0.14f)
            pressed -> palette.border
            hovered -> palette.hoverBg
            else -> palette.subtleBg
        },
        animationSpec = fmTween(100)
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            active -> accentColor.copy(alpha = 0.45f)
            pressed || hovered -> palette.accentBorder
            else -> palette.borderSubtle
        },
        animationSpec = fmTween(100)
    )
    val fgColor by animateColorAsState(
        targetValue = if (active) accentColor else palette.accentText,
        animationSpec = fmTween(120)
    )
    Box(
        modifier = Modifier
            .fmPressScale(pressed, 0.93f)
            .height(30.dp)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, borderColor, CircleShape)
            .hoverable(source)
            .fmClickable(source, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = SaltTheme.textStyles.main.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.25.sp
            ),
            color = fgColor
        )
    }
}

internal fun formatTimeMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60L
    val s = totalSec % 60L
    return "%02d:%02d".format(m, s)
}
