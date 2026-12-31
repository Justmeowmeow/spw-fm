package com.spw.fm.engine

import com.spw.fm.store.*

internal data class FmTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val path: String,
    val year: Int = 0,
    val genre: String = "",
    val durationMs: Long = 0L
) {
    val normalizedPathKey: String = TrackKeyRules.normalizePathKey(path)
    val trackKey: String = TrackKeyRules.stableTrackKey(id, path)

    fun matchesIdentity(otherId: String, otherPath: String): Boolean {
        val normOther = TrackKeyRules.normalizePathKey(otherPath)
        val idMatch = id.isNotBlank() && otherId.isNotBlank() && id == otherId
        val pathMatch = normalizedPathKey.isNotBlank() && normOther.isNotBlank() && normalizedPathKey == normOther
        return when {
            id.isNotBlank() && otherId.isNotBlank() && normalizedPathKey.isNotBlank() && normOther.isNotBlank() -> idMatch && pathMatch
            id.isNotBlank() && otherId.isNotBlank() -> idMatch
            normalizedPathKey.isNotBlank() && normOther.isNotBlank() -> pathMatch
            else -> false
        }
    }
}

internal data class HostTrackBehavior(
    val trackId: String,
    val path: String,
    val playCount: Int,
    val addedTimeMs: Long,
    val lastPlayedAtMs: Long,
    val totalListenDurationMs: Long,
    val isFavorite: Boolean
)

internal data class HostBehaviorSnapshot(
    val byId: Map<String, HostTrackBehavior>,
    val byNormalizedPath: Map<String, HostTrackBehavior>,
    val hasListenTableData: Boolean
) {
    fun findFor(id: String, path: String): HostTrackBehavior? {
        if (id.isNotBlank()) byId[id]?.let { return it }
        val norm = TrackKeyRules.normalizePathKey(path)
        if (norm.isNotBlank()) byNormalizedPath[norm]?.let { return it }
        return null
    }
}

internal data class HostPlaylistSummary(
    val id: String,
    val title: String,
    val trackIds: List<String>
)

/** 单次不可变曲库快照：按需懒构建索引与特征，刷新时整体替换。 */
internal class LibrarySnapshot(
    val tracks: List<FmTrack>,
    val behavior: HostBehaviorSnapshot? = null,
    val createdAtMs: Long = 0L,
    val mergeSimilarGenres: Boolean = true
) {
    val byId: Map<String, FmTrack> by lazy {
        tracks.filter { it.id.isNotBlank() }.associateBy { it.id }
    }

    val byNormalizedPath: Map<String, FmTrack> by lazy {
        tracks.filter { it.normalizedPathKey.isNotBlank() }.associateBy { it.normalizedPathKey }
    }

    val byTrackKey: Map<String, FmTrack> by lazy {
        tracks.associateBy { it.trackKey }
    }

    val featuresByTrackKey: Map<String, TrackFeatures> by lazy {
        tracks.associate { it.trackKey to MetadataFeatureExtractor.extract(it, mergeSimilarGenres) }
    }

    fun featuresOf(track: FmTrack): TrackFeatures =
        featuresByTrackKey[track.trackKey] ?: MetadataFeatureExtractor.extract(track, mergeSimilarGenres)

    fun behaviorOf(track: FmTrack): HostTrackBehavior? =
        behavior?.findFor(track.id, track.path)

    /** 跨刷新定位曲目时同时核验 ID 与规范化路径，拒绝不一致的失效引用。 */
    fun resolveVerified(id: String, path: String): FmTrack? {
        val candidate = (if (id.isNotBlank()) byId[id] else null)
            ?: (TrackKeyRules.normalizePathKey(path).takeIf { it.isNotEmpty() }?.let { byNormalizedPath[it] })
            ?: return null
        return if (candidate.matchesIdentity(id, path)) candidate else null
    }
}
