package com.spw.fm.engine

import com.spw.fm.store.*

import java.util.Locale

internal object MetadataFeatureExtractor {
    fun extract(track: FmTrack, mergeSimilarGenres: Boolean = true): TrackFeatures {
        val artists = TrackKeyRules.splitArtists(track.artist)
            .ifEmpty { TrackKeyRules.splitArtists(track.albumArtist) }
        val primaryArtist = artists.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
        val artistKeys = artists.map { it.lowercase(Locale.ROOT) }
        val albumKey = TrackKeyRules.normalizeAlbumKey(track.album)
        val genres = TrackKeyRules.splitAndNormalizeGenres(track.genre, mergeAliases = mergeSimilarGenres)
        val language = TrackKeyRules.inferLanguageHint(track.title, track.artist, track.album, genres)
        val decade = TrackKeyRules.decadeLabel(track.year)
        val moodCue = TrackKeyRules.inferMoodCue(track.title, track.album)
        return TrackFeatures(
            trackKey = track.trackKey,
            primaryArtist = primaryArtist,
            artists = artistKeys,
            albumKey = albumKey,
            year = track.year,
            decade = decade,
            genres = genres,
            language = language,
            durationMs = track.durationMs,
            moodCue = moodCue
        )
    }
}
