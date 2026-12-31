@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.moriafly.salt.ui.SaltColors
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltDynamicColors
import com.moriafly.salt.ui.SaltTheme
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FmThemeTest {
    @Test
    fun `rememberFmPalette preserves all four SPW window styles in light and dark modes plus wallpaper`() {
        data class ThemeCase(
            val label: String,
            val dark: Boolean,
            val subBackground: Color,
            val highlight: Color
        )

        val cases = listOf(
            ThemeCase("Light None", false, Color(0x80FFFFFF), Color(0xFF0470E6)),
            ThemeCase("Light Acrylic", false, Color(0x33FFFFFF), Color(0xFF0470E6)),
            ThemeCase("Light Mica", false, Color(0xB9FFFFFF), Color(0xFF0470E6)),
            ThemeCase("Light MicaAlt", false, Color(0x99FFFFFF), Color(0xFF0470E6)),
            ThemeCase("Dark None", true, Color(0x08FFFFFF), Color(0xFF4CC2FF)),
            ThemeCase("Dark Acrylic", true, Color(0x0DFFFFFF), Color(0xFF4CC2FF)),
            ThemeCase("Dark Mica", true, Color(0x0DFFFFFF), Color(0xFF4CC2FF)),
            ThemeCase("Dark MicaAlt", true, Color(0x0DFFFFFF), Color(0xFF4CC2FF)),
            ThemeCase("Dark Wallpaper", true, Color(0x33000000), Color(0xFF4CC2FF))
        )
        registerSkikoComposeImplementation()

        for (case in cases) {
            var observed: FmPalette? = null
            val colors = if (case.dark) {
                SaltDynamicColors.default(
                    dark = SaltColors.defaultDark(
                        highlight = case.highlight,
                        subBackground = case.subBackground
                    )
                )
            } else {
                SaltDynamicColors.default(
                    light = SaltColors.defaultLight(
                        highlight = case.highlight,
                        subBackground = case.subBackground
                    )
                )
            }
            FrameRecomposer(Dispatchers.Unconfined).use { frames ->
                CanvasLayersComposeScene(
                    frameRecomposer = frames,
                    density = Density(1f),
                    size = IntSize(400, 200)
                ).use { scene ->
                    scene.setContent {
                        SaltTheme(
                            configs = SaltConfigs.default(isDarkTheme = case.dark),
                            dynamicColors = colors
                        ) {
                            observed = rememberFmPalette()
                        }
                    }
                    frames.performFrame(16_000_000L)
                    scene.measureAndLayout()
                    Surface.makeRasterN32Premul(400, 200).use { surface ->
                        scene.draw(surface.canvas.asComposeCanvas())
                    }
                }
            }
            val palette = requireNotNull(observed) { "${case.label}: palette was not composed" }
            assertEquals(case.dark, palette.isDark, "${case.label}: isDark mismatch")
            assertEquals(case.subBackground, palette.cardBg, "${case.label}: cardBg mismatch")
            assertEquals(case.highlight, palette.accentText, "${case.label}: accentText mismatch")
            assertTrue(palette.popupBg.alpha >= 0.95f, "${case.label}: popupBg must remain opaque")
        }
    }

    @Test
    fun `FmSettingsOverlay renders safely with scroll container and bounded blocked LazyColumn`() {
        registerSkikoComposeImplementation()
        val blocked = (1..15).map { i ->
            BlockedTrackItem("k$i", "已屏蔽歌曲 $i", "歌手 $i · 专辑 $i")
        }
        val state = FmUiState(
            isOpen = true,
            showSettingsOverlay = true,
            session = FmSessionState(
                blockedTracks = blocked,
                hostFavoriteCount = 3,
                hostPlaylists = (1..8).map { HostPlaylistSummary("p$it", "歌单 $it", listOf("t1")) }
            )
        )
        FrameRecomposer(Dispatchers.Unconfined).use { frames ->
            CanvasLayersComposeScene(
                frameRecomposer = frames,
                density = Density(1f),
                size = IntSize(960, 640)
            ).use { scene ->
                scene.setContent {
                    SaltTheme(configs = SaltConfigs.default(isDarkTheme = true)) {
                        FmSettingsOverlay(
                            uiState = state,
                            palette = rememberFmPalette(),
                            topOffset = androidx.compose.ui.unit.Dp(50f),
                            bottomInset = androidx.compose.ui.unit.Dp(96f),
                            onDismiss = {},
                            onToggleAcousticIndex = {},
                            onToggleMergeGenres = {},
                            onToggleTimeOfDay = {},
                            onExportLogs = {},
                            onExportBackup = {},
                            onImportBackup = {},
                            onImportHostFavorites = {},
                            onImportPlaylist = {},
                            onRestoreBlocked = {},
                            onRestoreBlockedBatch = {},
                            onRestoreAllBlocked = {},
                            onResetTasteProfile = {},
                            onOpenOnboarding = {},
                            onSyncLibrary = {}
                        )
                    }
                }
                frames.performFrame(16_000_000L)
                scene.measureAndLayout()
                Surface.makeRasterN32Premul(960, 640).use { surface ->
                    scene.draw(surface.canvas.asComposeCanvas())
                }
            }
        }
    }

    @Test
    fun `FmOnboardingOverlay renders all steps safely in wide and narrow anchors`() {
        registerSkikoComposeImplementation()
        val wideAnchors = OnboardingAnchors(
            stageHeaderRect = IntRect(24, 64, 520, 120),
            transportRect = IntRect(80, 440, 480, 504),
            modeRect = IntRect(360, 72, 520, 108),
            channelPanelRect = IntRect(560, 64, 936, 540),
            timerBtnRect = IntRect(820, 16, 852, 48),
            historyBtnRect = IntRect(860, 16, 892, 48),
            settingsBtnRect = IntRect(900, 16, 932, 48)
        )
        val narrowAnchors = OnboardingAnchors(
            stageHeaderRect = IntRect(24, 64, 580, 120),
            transportRect = IntRect(60, 440, 540, 504),
            modeRect = IntRect(400, 72, 580, 108),
            channelsBtnRect = IntRect(420, 16, 488, 48),
            timerBtnRect = IntRect(496, 16, 528, 48),
            historyBtnRect = IntRect(536, 16, 568, 48),
            settingsBtnRect = IntRect(576, 16, 608, 48)
        )
        for (anchors in listOf(wideAnchors, narrowAnchors)) {
            val width = if (anchors.channelPanelRect != null) 960 else 640
            for (step in 0..6) {
                FrameRecomposer(Dispatchers.Unconfined).use { frames ->
                    CanvasLayersComposeScene(
                        frameRecomposer = frames,
                        density = Density(1f),
                        size = IntSize(width, 640)
                    ).use { scene ->
                        scene.setContent {
                            SaltTheme(configs = SaltConfigs.default(isDarkTheme = step % 2 == 0)) {
                                FmOnboardingOverlay(
                                    palette = rememberFmPalette(),
                                    anchors = anchors,
                                    onSkip = {},
                                    onFinish = {},
                                    initialStep = step
                                )
                            }
                        }
                        frames.performFrame(16_000_000L)
                        scene.measureAndLayout()
                        Surface.makeRasterN32Premul(width, 640).use { surface ->
                            scene.draw(surface.canvas.asComposeCanvas())
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `FmHostOverlay removes FmScreen immediately on close with zero lingering frames`() {
        registerSkikoComposeImplementation()
        val controller = FmUiController()
        controller.updateSettings(FmSettings(onboardingCompleted = true))
        controller.updateHostPreferences(FmHostPreferences(reduceMotion = false))
        fun hasVisiblePixels(scene: androidx.compose.ui.scene.ComposeScene): Boolean {
            Surface.makeRasterN32Premul(320, 200).use { surface ->
                scene.draw(surface.canvas.asComposeCanvas())
                val img = surface.makeImageSnapshot()
                val info = img.imageInfo
                val bytes = org.jetbrains.skia.Bitmap().apply {
                    allocPixels(info)
                    img.readPixels(this)
                }.readPixels(info) ?: return false
                for (i in 3 until bytes.size step 4) {
                    if (bytes[i] != 0.toByte()) return true
                }
                return false
            }
        }
        FrameRecomposer(Dispatchers.Unconfined).use { frames ->
            CanvasLayersComposeScene(
                frameRecomposer = frames,
                density = Density(1f),
                size = IntSize(320, 200)
            ).use { scene ->
                scene.setContent {
                    SaltTheme(configs = SaltConfigs.default(isDarkTheme = true)) {
                        FmHostOverlay(controller = controller, startInsetDp = 0f)
                    }
                }
                controller.open()
                frames.performFrame(16_000_000L)
                frames.performFrame(120_000_000L)
                scene.measureAndLayout()
                assertTrue(hasVisiblePixels(scene), "FmScreen should be drawn while open")

                controller.close()
                frames.performFrame(136_000_000L)
                scene.measureAndLayout()
                assertEquals(false, hasVisiblePixels(scene), "FmScreen must vanish on the exact frame isOpen becomes false")
            }
        }
    }

    @Test
    fun `rememberHostScreenTopPadding matches native BasicScreenDefaults ContentPadding`() {
        registerSkikoComposeImplementation()
        var observed: androidx.compose.ui.unit.Dp? = null
        var expected: androidx.compose.ui.unit.Dp? = null
        FrameRecomposer(Dispatchers.Unconfined).use { frames ->
            CanvasLayersComposeScene(
                frameRecomposer = frames,
                density = Density(1f),
                size = IntSize(400, 200)
            ).use { scene ->
                scene.setContent {
                    SaltTheme(configs = SaltConfigs.default(isDarkTheme = true)) {
                        @OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)
                        expected = com.moriafly.salt.ui.screen.BasicScreenDefaults.ContentPadding.calculateTopPadding()
                        observed = rememberHostScreenTopPadding()
                    }
                }
                frames.performFrame(16_000_000L)
                scene.measureAndLayout()
                Surface.makeRasterN32Premul(400, 200).use { surface ->
                    scene.draw(surface.canvas.asComposeCanvas())
                }
            }
        }
        assertEquals(requireNotNull(expected), requireNotNull(observed))
    }
}
