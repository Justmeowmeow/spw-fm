package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

/** 官方 Workshop API 播放状态扩展点：让空格键 / 原生播放条播停与进度变更零延迟同步到 FM。 */
@Extension
class FmPlaybackExtension : PlaybackExtensionPoint {
    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        if (state == PlaybackExtensionPoint.State.Ended) {
            SaltFmPlugin.onHostPlaybackEnded()
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        SaltFmPlugin.onHostIsPlayingChanged(isPlaying)
    }

    override fun onSeekTo(position: Long) {
        SaltFmPlugin.onHostPositionUpdated(position, forceEmit = true)
    }

    override fun onPositionUpdated(position: Long) {
        SaltFmPlugin.onHostPositionUpdated(position, forceEmit = false)
    }
}
