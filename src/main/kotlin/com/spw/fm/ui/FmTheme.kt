package com.spw.fm.ui

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.BuildInfo
import com.spw.fm.SaltFmPlugin

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltColors
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.screen.BasicScreenDefaults

internal val LocalFmReducedMotion = staticCompositionLocalOf { false }

@Composable
internal fun <T> fmTween(durationMillis: Int): TweenSpec<T> =
    tween(durationMillis = if (LocalFmReducedMotion.current) 0 else durationMillis)

/** 减少动效时直接采用目标状态，避免展开/退场残留过渡。 */
@Composable
internal fun fmVisibilityState(visible: Boolean): MutableTransitionState<Boolean> {
    val reduced = LocalFmReducedMotion.current
    return remember(reduced, reduced && visible) { MutableTransitionState(visible) }
        .also { it.targetState = visible }
}

internal data class FmPalette(
    val isDark: Boolean,
    val isTranslucentBackdrop: Boolean = false,
    val fontFamily: FontFamily? = null,
    val canvasBg: Color,
    val cardBg: Color,
    val elevatedBg: Color,
    val popupBg: Color,
    val subtleBg: Color,
    val hoverBg: Color,
    val sidebarSelectedBg: Color,
    val border: Color,
    val borderSubtle: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val accentText: Color,
    val heart: Color,
    val heartSoft: Color,
    val success: Color,
    val warn: Color,
    val danger: Color,
    val dangerSoft: Color,
    val toastBg: Color,
    val toastBorder: Color,
    val toastText: Color,
    val toastAction: Color,
    val scrim: Color
)

private val LightFmPalette = FmPalette(
    isDark = false,
    canvasBg = Color(0xFFF5F5F5),
    cardBg = Color(0xCCFFFFFF),
    elevatedBg = Color(0xFFFAFAFA),
    popupBg = Color(0xFFFFFFFF),
    subtleBg = Color(0x0A000000),
    hoverBg = Color(0x14000000),
    sidebarSelectedBg = Color(0x0D000000),
    border = Color(0x1F000000),
    borderSubtle = Color(0x12000000),
    textPrimary = Color(0xFF1E1715),
    textSecondary = Color(0xFF686868),
    textMuted = Color(0x80000000),
    accent = Color(0xFF0470E6),
    accentSoft = Color(0x1A0470E6),
    accentBorder = Color(0x4D0470E6),
    accentText = Color(0xFF0470E6),
    heart = Color(0xFFD93848),
    heartSoft = Color(0x1CD93848),
    success = Color(0xFF16A34A),
    warn = Color(0xFFD97706),
    danger = Color(0xFFC93B3B),
    dangerSoft = Color(0x1AC93B3B),
    toastBg = Color(0xFF242424),
    toastBorder = Color(0x24FFFFFF),
    toastText = Color(0xFFF7F7F7),
    toastAction = Color(0xFF7CB8FF),
    scrim = Color(0x55000000)
)

// 深色兜底严格保持中性炭灰，禁止蓝灰偏色
private val DarkFmPalette = FmPalette(
    isDark = true,
    canvasBg = Color(0xFF202020),
    cardBg = Color(0x08FFFFFF),
    elevatedBg = Color(0xFF262626),
    popupBg = Color(0xFF242424),
    subtleBg = Color(0x0CFFFFFF),
    hoverBg = Color(0x18FFFFFF),
    sidebarSelectedBg = Color(0x14FFFFFF),
    border = Color(0x1AEBEEF1),
    borderSubtle = Color(0x10EBEEF1),
    textPrimary = Color(0xFFEBEEF1),
    textSecondary = Color(0xBFE1E6EB),
    textMuted = Color(0x78E1E6EB),
    accent = Color(0xFF0088FF),
    accentSoft = Color(0x244CC2FF),
    accentBorder = Color(0x554CC2FF),
    accentText = Color(0xFF4CC2FF),
    heart = Color(0xFFF25565),
    heartSoft = Color(0x2EF25565),
    success = Color(0xFF22C55E),
    warn = Color(0xFFF59E0B),
    danger = Color(0xFFEF5A5A),
    dangerSoft = Color(0x29EF5A5A),
    toastBg = Color(0xFF333333),
    toastBorder = Color(0x33FFFFFF),
    toastText = Color(0xFFF7F7F7),
    toastAction = Color(0xFF60A5FA),
    scrim = Color(0x88000000)
)

internal data class HostSidebarStyle(
    val selectedBg: Color,
    val hoverBg: Color,
    val textColor: Color,
    val selectedTextColor: Color,
    val textStyle: TextStyle,
    val selectedTextStyle: TextStyle,
    val showIndicator: Boolean
)

private fun readHostWindowStyleName(): String =
    runCatching {
        val appConfigCls = HostThemeMembers.type(SpwHostSymbols.APP_CONFIG_CLASS)
        val instance = appConfigCls.hostThemeField("INSTANCE").get(null)
        appConfigCls.hostThemeMethod("getSpwWindowStyle").invoke(instance)?.toString().orEmpty()
    }.getOrDefault("None")

private fun hasHostCustomWallpaper(): Boolean =
    runCatching {
        val appConfigCls = HostThemeMembers.type(SpwHostSymbols.APP_CONFIG_CLASS)
        val instance = appConfigCls.hostThemeField("INSTANCE").get(null)
        val path = appConfigCls.hostThemeMethod("getWallpaperFilePath").invoke(instance) as? String
        path?.isNotBlank() == true
    }.getOrDefault(false)

@OptIn(InternalComposeApi::class)
@Composable
private fun rememberHostContentSurfaceTint(): Color? {
    val composer = currentComposer
    return runCatching {
        val sym = SpwHostSymbols.resolved()
        val cls = HostThemeMembers.type(sym.mainContentTintClass)
        val raw = (cls.hostThemeMethod(sym.mainContentTintMethod, Composer::class.java)
            .invoke(null, composer) as? Long) ?: return null
        if (raw == 0L || raw == 16L) return null
        Color(raw.toULong())
    }.onFailure { err ->
        FmLog.warnOnce("host-content-tint", "读取宿主主内容区画布叠加色失败，回退内置中性色值", err)
    }.getOrNull()
}

/** 直接从宿主 SaltUI [SaltTheme] 读取颜色、深浅色与字体族，完整适配 None/Acrylic/Mica/MicaAlt 四种窗口材质。 */
@Composable
internal fun rememberFmPalette(): FmPalette {
    val saltColors: SaltColors = SaltTheme.colors
    val hostDark = SaltTheme.configs.isDarkTheme
    val fontFamily = SaltTheme.textStyles.main.fontFamily
    val contentTint = rememberHostContentSurfaceTint()
    val windowStyle = readHostWindowStyleName()
    val isTranslucentBackdrop = (windowStyle.isNotBlank() && windowStyle != "None") || hasHostCustomWallpaper()
    val useTransparentCanvas = FmHooks.isHostContentHiddenHookActive

    if (!hostDark) {
        val baseBg = saltColors.background.takeIf { it.alpha >= 0.95f } ?: Color(0xFFF3F3F3)
        val fallbackCanvas = (contentTint ?: Color(0x64FFFFFF)).compositeOver(baseBg)
        val canvasBg = if (useTransparentCanvas) Color.Transparent else fallbackCanvas
        val highlight = saltColors.highlight
        val border = saltColors.stroke.let { s -> if (s.alpha < 0.08f) Color(0x1A000000) else s }
        val popupBg = if (saltColors.popup.alpha >= 0.95f) saltColors.popup else saltColors.popup.compositeOver(Color.White)
        // 保留 4 种浅色样式各自的原生半透明卡片色（None / Acrylic / Mica / MicaAlt）
        val cardBg = saltColors.subBackground
        val elevatedBg = if (isTranslucentBackdrop) saltColors.subBackground else LightFmPalette.elevatedBg
        return LightFmPalette.copy(
            isTranslucentBackdrop = isTranslucentBackdrop,
            fontFamily = fontFamily,
            canvasBg = canvasBg,
            cardBg = cardBg,
            elevatedBg = elevatedBg,
            popupBg = popupBg,
            border = border,
            borderSubtle = border.copy(alpha = (border.alpha * 0.6f).coerceAtLeast(0.06f)),
            textPrimary = saltColors.text,
            textSecondary = saltColors.subText,
            textMuted = saltColors.text.copy(alpha = 0.48f),
            accent = highlight,
            accentSoft = highlight.copy(alpha = 0.12f),
            accentBorder = highlight.copy(alpha = 0.34f),
            accentText = highlight,
            success = saltColors.success,
            warn = saltColors.warning,
            danger = saltColors.error,
            dangerSoft = saltColors.error.copy(alpha = 0.14f)
        )
    }

    val baseBg = saltColors.background.takeIf { it.alpha >= 0.95f } ?: Color(0xFF202020)
    val fallbackCanvas = (contentTint ?: Color(0x1E3A3A3A)).compositeOver(baseBg)
    val canvasBg = if (useTransparentCanvas) Color.Transparent else fallbackCanvas
    val highlight = saltColors.highlight
    val border = saltColors.stroke.let { s -> if (s.alpha < 0.08f) Color(0x1AEBEEF1) else s }
    val popupBg = if (saltColors.popup.alpha >= 0.95f) saltColors.popup else saltColors.popup.compositeOver(DarkFmPalette.popupBg)
    val cardBg = saltColors.subBackground
    val elevatedBg = if (isTranslucentBackdrop) saltColors.subBackground else DarkFmPalette.elevatedBg
    return DarkFmPalette.copy(
        isTranslucentBackdrop = isTranslucentBackdrop,
        fontFamily = fontFamily,
        canvasBg = canvasBg,
        cardBg = cardBg,
        elevatedBg = elevatedBg,
        popupBg = popupBg,
        border = border,
        borderSubtle = border.copy(alpha = (border.alpha * 0.6f).coerceAtLeast(0.06f)),
        textPrimary = saltColors.text,
        textSecondary = saltColors.subText,
        textMuted = saltColors.text.copy(alpha = 0.48f),
        accent = Color(0xFF0088FF),
        accentSoft = highlight.copy(alpha = 0.16f),
        accentBorder = highlight.copy(alpha = 0.38f),
        accentText = highlight,
        success = saltColors.success,
        warn = saltColors.warning,
        danger = saltColors.error,
        dangerSoft = saltColors.error.copy(alpha = 0.20f)
    )
}

/** 读取 SPW 原生 SidebarItemStyle；4 处 Hook 须通过 bypassSidebarStyleMask 放行本次读取。 */
@Composable
internal fun rememberHostSidebarStyle(palette: FmPalette): HostSidebarStyle {
    val defaultTextStyle = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.Normal)
    val fallbackSelectedBg = SaltTheme.colors.subText.copy(alpha = 0.05f)
    val fallback = HostSidebarStyle(
        selectedBg = if (fallbackSelectedBg.alpha > 0f) fallbackSelectedBg else palette.sidebarSelectedBg,
        hoverBg = if (fallbackSelectedBg.alpha > 0f) fallbackSelectedBg else palette.hoverBg,
        textColor = SaltTheme.colors.text,
        selectedTextColor = SaltTheme.colors.text,
        textStyle = defaultTextStyle,
        selectedTextStyle = defaultTextStyle,
        showIndicator = true
    )

    val sym = remember { SpwHostSymbols.resolved() }
    val local = remember(sym) {
        runCatching {
            val cls = HostThemeMembers.type(sym.sidebarItemLayoutClass)
            cls.hostThemeMethod(sym.sidebarItemStyleLocalGetter).invoke(null) as? CompositionLocal<*>
        }.getOrNull()
    }
    val style = local?.current ?: return fallback

    return remember(style, fallback, palette, sym) {
        runCatching {
            val cls = style.javaClass
            val bgMethod = cls.hostThemeMethod(
                sym.sidebarStyleBgMethod,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType
            )
            val textColorMethod = cls.hostThemeMethod(
                sym.sidebarStyleTextColorMethod,
                Boolean::class.javaPrimitiveType
            )
            val textStyleMethod = cls.hostThemeMethod(
                sym.sidebarStyleTextStyleMethod,
                Boolean::class.javaPrimitiveType
            )
            val indicatorMethod = cls.hostThemeMethod(sym.sidebarStyleIndicatorMethod)

            FmHooks.bypassSidebarStyleMask = true
            try {
                fun decodeColor(raw: Any?, default: Color): Color {
                    val v = (raw as? Long) ?: return default
                    return if (v == 0L || v == 16L) default else Color(v.toULong())
                }
                HostSidebarStyle(
                    selectedBg = decodeColor(bgMethod.invoke(style, true, false), fallback.selectedBg),
                    hoverBg = decodeColor(bgMethod.invoke(style, false, true), fallback.hoverBg),
                    textColor = decodeColor(textColorMethod.invoke(style, false), fallback.textColor),
                    selectedTextColor = decodeColor(textColorMethod.invoke(style, true), fallback.selectedTextColor),
                    textStyle = (textStyleMethod.invoke(style, false) as? TextStyle) ?: fallback.textStyle,
                    selectedTextStyle = (textStyleMethod.invoke(style, true) as? TextStyle) ?: fallback.selectedTextStyle,
                    showIndicator = (indicatorMethod.invoke(style) as? Boolean) ?: fallback.showIndicator
                )
            } finally {
                FmHooks.bypassSidebarStyleMask = false
            }
        }.onFailure { err ->
            FmLog.warnOnce("host-sidebar-style", "读取宿主 SidebarItemStyle 失败，回退至 SaltTheme 默认样式", err)
        }.getOrDefault(fallback)
    }
}

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun rememberHostScreenTopPadding(): Dp =
    BasicScreenDefaults.ContentPadding.calculateTopPadding()

/** 避开 SPW 1.21.0 底部悬浮播放胶囊（64dp + 16dp 外边距，留足呼吸空间）。 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun rememberHostScreenBottomPadding(): Dp =
    maxOf(BasicScreenDefaults.ContentPadding.calculateBottomPadding(), 96.dp)

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun rememberHostTitleBarHeight(): Dp = 56.dp
