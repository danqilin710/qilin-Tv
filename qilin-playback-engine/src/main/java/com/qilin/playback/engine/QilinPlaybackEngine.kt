package com.qilin.playback.engine

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/** Host-agnostic facade over Media3. The host must call release() at session end. */
class QilinPlaybackEngine(context: Context, config: PlaybackConfig = PlaybackConfig()) {
    val player: Player
    private val exoPlayer: ExoPlayer
    @Volatile private var released = false

    init {
        // Keep transport settings aligned so the selected DataSource is the only intended variable.
        val upstreamFactory: DataSource.Factory = when (config.httpTransport) {
            PlaybackHttpTransport.OKHTTP -> {
                // Reuse one OkHttpClient for all DataSources created by this engine.
                val httpClient = OkHttpClient.Builder()
                    .connectTimeout(config.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .readTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                    .followRedirects(true)
                    .followSslRedirects(config.allowCrossProtocolRedirects)
                    .build()
                OkHttpDataSource.Factory(httpClient)
                    .setUserAgent(config.userAgent)
                    .setDefaultRequestProperties(config.requestHeaders)
            }
            PlaybackHttpTransport.DEFAULT -> {
                DefaultHttpDataSource.Factory()
                    .setUserAgent(config.userAgent)
                    .setConnectTimeoutMs(config.connectTimeoutMs)
                    .setReadTimeoutMs(config.readTimeoutMs)
                    .setAllowCrossProtocolRedirects(config.allowCrossProtocolRedirects)
                    .setDefaultRequestProperties(config.requestHeaders)
            }
        }

        // Transparent observation only: no request, buffering, retry, or byte changes.
        val dataSourceFactory: DataSource.Factory = config.dataSourceEventListener?.let {
            DiagnosticDataSourceFactory(upstreamFactory, it)
        } ?: upstreamFactory

        exoPlayer = ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
        player = exoPlayer
    }

    fun setMedia(uri: Uri, mimeType: String? = null, autoPlay: Boolean = false) {
        check(!released) { "QilinPlaybackEngine has been released" }
        val builder = MediaItem.Builder().setUri(uri)
        if (!mimeType.isNullOrBlank()) builder.setMimeType(mimeType)
        exoPlayer.setMediaItem(builder.build())
        exoPlayer.playWhenReady = autoPlay
        exoPlayer.prepare()
    }

    fun play() { check(!released); exoPlayer.play() }
    fun pause() { check(!released); exoPlayer.pause() }
    fun seekTo(positionMs: Long) {
        check(!released)
        require(positionMs >= 0L) { "positionMs must not be negative" }
        exoPlayer.seekTo(positionMs)
    }
    fun addListener(listener: Player.Listener) { check(!released); exoPlayer.addListener(listener) }
    fun removeListener(listener: Player.Listener) { if (!released) exoPlayer.removeListener(listener) }
    fun release() {
        if (!released) {
            released = true
            exoPlayer.release()
        }
    }
}
