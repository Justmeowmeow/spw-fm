package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrackKeyRulesTest {
    @Test
    fun `normalizePathKey and stableTrackKey handle Windows paths and blanks`() {
        assertEquals("c:/music/flac/song.flac", TrackKeyRules.normalizePathKey("  C:\\Music\\FLAC\\Song.FLAC  "))
        assertEquals("c:/music/song.flac", TrackKeyRules.stableTrackKey("42", "C:\\Music\\Song.flac"))
        assertEquals("id:42", TrackKeyRules.stableTrackKey("42", "   "))
    }

    @Test
    fun `splitArtists handles delimiters feat collaborations and duplicates`() {
        assertEquals(
            listOf("Artist A", "Artist B", "Artist C"),
            TrackKeyRules.splitArtists("Artist A feat. Artist B, artist a & Artist C")
        )
        assertEquals(listOf("周杰伦", "费玉清"), TrackKeyRules.splitArtists("周杰伦 / 费玉清"))
        assertEquals(listOf("X Japan"), TrackKeyRules.splitArtists("X Japan"))
    }

    @Test
    fun `splitAndNormalizeGenres maps common English and Chinese aliases`() {
        assertEquals(
            setOf("摇滚", "流行", "原声音乐"),
            TrackKeyRules.splitAndNormalizeGenres("Rock / c-pop, Soundtrack")
        )
        assertEquals(
            setOf("国语流行", "粤语流行", "欧美流行"),
            TrackKeyRules.splitAndNormalizeGenres("MandarinPop, 国语流行, Cantopop, 粤语流行, WesternPop, 国际流行")
        )
        assertEquals(
            setOf("MandarinPop", "国语流行"),
            TrackKeyRules.splitAndNormalizeGenres("MandarinPop, 国语流行", mergeAliases = false)
        )
    }

    @Test
    fun `inferLanguageHint detects scripts and instrumental keywords`() {
        assertEquals(LanguageHint.JAPANESE, TrackKeyRules.inferLanguageHint("レモン", "米津玄師", "", emptySet()))
        assertEquals(LanguageHint.KOREAN, TrackKeyRules.inferLanguageHint("밤편지", "아이유", "", emptySet()))
        assertEquals(LanguageHint.CHINESE, TrackKeyRules.inferLanguageHint("晴天", "周杰伦", "叶惠美", emptySet()))
        assertEquals(LanguageHint.WESTERN, TrackKeyRules.inferLanguageHint("Creep", "Radiohead", "", setOf("摇滚")))
        assertEquals(LanguageHint.INSTRUMENTAL, TrackKeyRules.inferLanguageHint("Time", "Hans Zimmer", "Inception OST", emptySet()))
        assertEquals(LanguageHint.INSTRUMENTAL, TrackKeyRules.inferLanguageHint("夜曲", "Artist", "", setOf("纯音乐")))
    }

    @Test
    fun `decadeLabel maps valid years cleanly`() {
        assertEquals("1980 年前", TrackKeyRules.decadeLabel(1968))
        assertEquals("1980 年代", TrackKeyRules.decadeLabel(1985))
        assertEquals("1990 年代", TrackKeyRules.decadeLabel(1998))
        assertEquals("2000 年代", TrackKeyRules.decadeLabel(2005))
        assertEquals("2010 年代", TrackKeyRules.decadeLabel(2016))
        assertEquals("2020 年代", TrackKeyRules.decadeLabel(2024))
        assertNull(TrackKeyRules.decadeLabel(0))
    }

    @Test
    fun `inferMoodCue detects calm and energetic title or album cues conservatively`() {
        assertEquals(-1, TrackKeyRules.inferMoodCue("晴天 (Acoustic)", ""))
        assertEquals(-1, TrackKeyRules.inferMoodCue("夜曲", "晚安钢琴版"))
        assertEquals(1, TrackKeyRules.inferMoodCue("Track (Remix)", ""))
        assertEquals(1, TrackKeyRules.inferMoodCue("电音串烧", "Club Mix"))
        assertEquals(0, TrackKeyRules.inferMoodCue("七里香", "七里香"))
    }
}
