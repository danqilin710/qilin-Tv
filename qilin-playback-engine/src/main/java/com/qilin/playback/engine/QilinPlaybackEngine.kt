package com.qilin.playback.engine

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * A small, host-agnostic facade over the native Media3 ExoPlayer.
 *
 * The engine owns its ExoPlayer instance. The host may attach player to a
 * Media3 PlayerView, but must call release() when the playback session ends.
 */
class QilinPlaybackEngine(
    context: Context,
    config: PlaybackConfig = PlaybackConfig()
) {
    val player: Player

    private val exoPlayer: ExoPlayer

    @Volatile
    private var released: Boolean = false

    init {
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(config.userAgent)
            .setConnectTimeoutMs(config.connectTimeoutMs)
            .setReadTimeoutMs(config.readTimeoutMs)
            .setAllowCrossProtocolRedirects(config.allowCrossProtocolRedirects)
            .setDefaultRequestProperties(config.requestHeaders)

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

        exoPlayer = ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()

        player = exoPlayer
    }

    fun setMedia(uri: Uri, mimeType: String? = null, autoPlay: Boolean = false) {
        check(!released) { "QilinPlaybackEngine has been released" }

        val itemBuilder = MediaItem.Builder().setUri(uri)
        if (!mimeType.isNullOrBlank()) {
            itemBuilder.setMimeType(mimeType)
        }

        exoPlayer.setMediaItem(itemBuilder.build())
        exoPlayer.playWhenReady = autoPlay
        exoPlayer.prepare()
    }

    fun play() {
        check(!released) { "QilinPlaybackEngine has been released" }
        exoPlayer.play()
    }

    fun pause() {
        check(!released) { "QilinPlaybackEngine has been released" }
        exoPlayer.pause()
    }

    fun seekTo(positionMs: Long) {
        check(!released) { "QilinPlaybackEngine has been released" }
        require(positionMs >= 0L) { "positionMs must not be negative" }
        exoPlayer.seekTo(positionMs)
    }

    fun addListener(listener: Player.Listener) {
        check(!released) { "QilinPlaybackEngine has been released" }
        exoPlayer.addListener(listener)
    }

    fun removeListener(listener: Player.Listener) {
        if (!released) {
            exoPlayer.removeListener(listener)
        }
    }

    fun release() {
        if (!released) {
            released = true
            exoPlayer.release()
        }
    }
}
