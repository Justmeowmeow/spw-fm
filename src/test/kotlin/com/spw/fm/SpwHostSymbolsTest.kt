package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpwHostSymbolsTest {
    private class ExactHost {
        fun title(): String = "ok"
        fun album(): String = "other"
    }

    private class UniqueHost {
        fun renamed(): String = "fallback"
        fun index(): Int = 7
    }

    private class EmptyHost

    @Test
    fun `readGetter matches exact name first`() {
        val method = SpwHostSymbols.readGetter(ExactHost::class.java, "title", String::class.java)
        assertEquals("title", method.name)
        assertEquals("ok", method.invoke(ExactHost()))
    }

    @Test
    fun `readGetter falls back to unique return type when unambiguous`() {
        val method = SpwHostSymbols.readGetter(UniqueHost::class.java, "oldName", String::class.java)
        assertEquals("renamed", method.name)
        assertEquals("fallback", method.invoke(UniqueHost()))
    }

    @Test
    fun `readGetter throws when zero or ambiguous candidates exist`() {
        assertFailsWith<NoSuchMethodException> {
            SpwHostSymbols.readGetter(EmptyHost::class.java, "missing", String::class.java)
        }
        assertFailsWith<NoSuchMethodException> {
            SpwHostSymbols.readGetter(ExactHost::class.java, "renamed", String::class.java)
        }
    }

    @Test
    fun `resolveFromArchive recovers scrambled defaults against local SPW host archive when present`() {
        val archive = Path.of("d:/program files (x86)/steam/steamapps/common/Salt Player for Windows/app/ffmpeg-x64.dll")
        if (!Files.isRegularFile(archive)) return
        val expected = SpwHostSymbolResolver.fromDefaults()
        val scrambled = expected.copy(
            mainSurfaceClass = "androidx.compose.ui.STALE_MAIN",
            navContentClass = "androidx.compose.ui.STALE_NAV",
            navContentMethod = "staleNav",
            navContentSingletonClass = "androidx.compose.ui.STALE_NAV_SINGLE",
            sidebarClass = "androidx.compose.ui.STALE_SIDEBAR",
            sidebarRouteItemClass = "androidx.compose.ui.STALE_ROUTE_ITEM",
            sidebarRouteGetter = "staleRoute",
            sidebarRouteItemMethod = "staleSidebarMethod",
            sidebarItemsContentClass = "androidx.compose.ui.STALE_SIDEBAR_CONTENT",
            sidebarItemLayoutClass = "androidx.compose.ui.STALE_LAYOUT",
            sidebarItemStyleLocalGetter = "staleLocal",
            sidebarItemStyleClass = "androidx.compose.ui.STALE_STYLE",
            sidebarStyleBgMethod = "staleBg",
            sidebarStyleTextColorMethod = "staleTextColor",
            sidebarStyleTextStyleMethod = "staleTextStyle",
            sidebarStyleIndicatorMethod = "staleIndicator",
            captionButtonsClass = "androidx.compose.ui.STALE_CAPTION",
            debugCaptionButtonClass = "androidx.compose.ui.STALE_DEBUG_BTN",
            debugCaptionButtonMethod = "staleDebugMethod",
            mainContentTintClass = "androidx.compose.ui.STALE_TINT",
            mainContentTintMethod = "staleTintMethod",
            playbackModeClass = "androidx.compose.ui.STALE_MODE",
            piscesProgressClass = "com.xuncorp.pisces.STALE_PROG",
            piscesProgressPositionMethod = "stalePos",
            piscesProgressDurationMethod = "staleDur",
            appDatabaseHolderClass = "com.xuncorp.voxzen.data.STALE_DB_HOLDER",
            appDatabaseHolderInstance = "staleInst",
            appDatabaseGetter = "staleDbGetter"
        )
        val recovered = SpwHostSymbolResolver.resolveFromArchive(archive, scrambled)
        assertEquals(expected.mainSurfaceClass, recovered.mainSurfaceClass)
        assertEquals(expected.navContentClass, recovered.navContentClass)
        assertEquals(expected.navContentMethod, recovered.navContentMethod)
        assertEquals(expected.navContentSingletonClass, recovered.navContentSingletonClass)
        assertEquals(expected.sidebarClass, recovered.sidebarClass)
        assertEquals(expected.sidebarRouteItemClass, recovered.sidebarRouteItemClass)
        assertEquals(expected.sidebarRouteGetter, recovered.sidebarRouteGetter)
        assertEquals(expected.sidebarRouteItemMethod, recovered.sidebarRouteItemMethod)
        assertEquals(expected.sidebarItemsContentClass, recovered.sidebarItemsContentClass)
        assertEquals(expected.sidebarItemLayoutClass, recovered.sidebarItemLayoutClass)
        assertEquals(expected.sidebarItemStyleLocalGetter, recovered.sidebarItemStyleLocalGetter)
        assertEquals(expected.sidebarItemStyleClass, recovered.sidebarItemStyleClass)
        assertEquals(expected.sidebarStyleBgMethod, recovered.sidebarStyleBgMethod)
        assertEquals(expected.sidebarStyleTextColorMethod, recovered.sidebarStyleTextColorMethod)
        assertEquals(expected.sidebarStyleTextStyleMethod, recovered.sidebarStyleTextStyleMethod)
        assertEquals(expected.sidebarStyleIndicatorMethod, recovered.sidebarStyleIndicatorMethod)
        assertEquals(expected.captionButtonsClass, recovered.captionButtonsClass)
        assertEquals(expected.debugCaptionButtonClass, recovered.debugCaptionButtonClass)
        assertEquals(expected.debugCaptionButtonMethod, recovered.debugCaptionButtonMethod)
        assertEquals(expected.mainContentTintClass, recovered.mainContentTintClass)
        assertEquals(expected.mainContentTintMethod, recovered.mainContentTintMethod)
        assertEquals(expected.playbackModeClass, recovered.playbackModeClass)
        assertEquals(expected.piscesProgressClass, recovered.piscesProgressClass)
        assertEquals(expected.piscesProgressPositionMethod, recovered.piscesProgressPositionMethod)
        assertEquals(expected.piscesProgressDurationMethod, recovered.piscesProgressDurationMethod)
        assertEquals(expected.appDatabaseHolderClass, recovered.appDatabaseHolderClass)
        assertEquals(expected.appDatabaseHolderInstance, recovered.appDatabaseHolderInstance)
        assertEquals(expected.appDatabaseGetter, recovered.appDatabaseGetter)
        assertEquals(28, recovered.adaptedCount, "Expected all 28 scrambled symbols recovered, got ${recovered.adaptedCount}")
    }
}
