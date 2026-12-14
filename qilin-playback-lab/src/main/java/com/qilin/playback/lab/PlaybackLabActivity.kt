package com.qilin.playback.lab

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.ui.PlayerView
import com.qilin.playback.engine.QilinPlaybackEngine
import java.util.Locale

/**
 * Standalone validation host. It deliberately has no dependency on the QilinTV app module.
 * Media URLs are kept in memory only and are never uploaded or logged to an external service.
 */
class PlaybackLabActivity : Activity() {
    private lateinit var engine: QilinPlaybackEngine
    private lateinit var playerView: PlayerView
    private lateinit var urlInput: EditText
    private lateinit var mimeInput: EditText
    private lateinit var status: TextView
    private lateinit var eventLog: TextView
    private lateinit var seekBar: SeekBar
    private val handler = Handler(Looper.getMainLooper())
    private var userSeeking = false

    private val ticker = object : Runnable {
        override fun run() {
            if (::engine.isInitialized) {
                val player = engine.player
                val duration = player.duration.takeIf { it > 0L } ?: 0L
                val position = player.currentPosition.coerceAtLeast(0L)
                if (!userSeeking) {
                    seekBar.max = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                    seekBar.progress = position.coerceAtMost(seekBar.max.toLong()).toInt()
                }
                val bufferedPosition = player.bufferedPosition.coerceAtLeast(0L)
                val bufferLead = (bufferedPosition - position).coerceAtLeast(0L)
                status.text = "state=${stateName(player.playbackState)}  playing=${player.isPlaying}  loading=${player.isLoading}\n" +
                    "position=${time(position)} / ${if (duration > 0) time(duration) else "--"}\n" +
                    "bufferedPosition=${time(bufferedPosition)}  lead=${time(bufferLead)}  " +
                    "totalBuffered=${time(player.totalBufferedDuration.coerceAtLeast(0L))}"
            }
            handler.postDelayed(this, 500L)
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            log("playbackState=${stateName(playbackState)} ${bufferSnapshot()}")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            log("isPlaying=$isPlaying ${bufferSnapshot()}")
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            log("isLoading=$isLoading ${bufferSnapshot()}")
        }

        override fun onTracksChanged(tracks: Tracks) {
            logAudioTracks(tracks)
        }

        override fun onPlayerError(error: PlaybackException) {
            log("ERROR ${error.errorCodeName}: ${error.message ?: "no message"}")
        }

        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            log("mediaItemTransition reason=$reason")
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            log("LOAD_START type=${mediaLoadData.dataType} uri=${safeMediaLabel(loadEventInfo.dataSpec.uri.toString())}")
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            log("LOAD_END type=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs} uri=${safeMediaLabel(loadEventInfo.uri.toString())}")
        }

        override fun onLoadCanceled(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            log("LOAD_CANCEL type=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs}")
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            error: java.io.IOException,
            wasCanceled: Boolean
        ) {
            val causes = generateSequence(error as Throwable?) { it.cause }
                .take(4)
                .joinToString(" <- ") { "${it.javaClass.simpleName}:${it.message ?: "no message"}" }
            log("LOAD_ERROR type=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs} canceled=$wasCanceled cause=$causes")
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            log("AUDIO_DECODER name=$decoderName initMs=$initializationDurationMs")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            log("VIDEO_DECODER name=$decoderName initMs=$initializationDurationMs")
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            log("VIDEO_DROPPED frames=$droppedFrames elapsedMs=$elapsedMs")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = QilinPlaybackEngine(applicationContext)
        engine.addListener(listener)
        (engine.player as? ExoPlayer)?.addAnalyticsListener(analyticsListener)
        buildUi()
        playerView.player = engine.player
        handler.post(ticker)
        log("Lab ready; engine=Media3 ExoPlayer")
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(12))
            isFocusableInTouchMode = true
        }

        val heading = TextView(this).apply {
            text = "Qilin Playback Lab"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
        }
        root.addView(heading, matchWrap())

        playerView = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(0xFF000000.toInt())
        }
        root.addView(playerView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(250)
        ).apply { topMargin = dp(10) })

        urlInput = EditText(this).apply {
            hint = "Media URL (MP4 / HLS / DASH)"
            setSingleLine(true)
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFFAAAAAA.toInt())
            setSelectAllOnFocus(true)
        }
        root.addView(urlInput, matchWrap())

        mimeInput = EditText(this).apply {
            hint = "Optional MIME type (e.g. application/x-mpegURL)"
            setSingleLine(true)
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFFAAAAAA.toInt())
        }
        root.addView(mimeInput, matchWrap())

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        controls.addView(actionButton("Load / Play") { loadMedia() })
        controls.addView(actionButton("Pause") { engine.pause() })
        controls.addView(actionButton("Resume") { engine.play() })
        controls.addView(actionButton("Stop") {
            engine.player.stop()
            log("stop requested")
        })
        root.addView(controls, matchWrap())

        seekBar = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) { userSeeking = true }
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    bar?.let { engine.seekTo(it.progress.toLong()); log("seekTo=${it.progress}ms") }
                    userSeeking = false
                }
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
            })
        }
        root.addView(seekBar, matchWrap())

        status = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFB8D8FF.toInt())
        }
        root.addView(status, matchWrap())

        val logTitle = TextView(this).apply {
            text = "Event log"
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
        }
        root.addView(logTitle, matchWrap())

        eventLog = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFFE0E0E0.toInt())
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            addView(eventLog)
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        root.setBackgroundColor(0xFF17191D.toInt())
        setContentView(root)
        urlInput.requestFocus()
    }

    private fun actionButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setOnClickListener { action() }
        }

    private fun loadMedia() {
        val rawUrl = urlInput.text.toString().trim()
        if (rawUrl.isEmpty()) {
            log("Enter a media URL first")
            return
        }
        try {
            val mime = mimeInput.text.toString().trim().ifEmpty { null }
            engine.setMedia(Uri.parse(rawUrl), mime, autoPlay = true)
            log("load requested: ${safeMediaLabel(rawUrl)} mime=${mime ?: "auto"}")
        } catch (error: Exception) {
            log("LOAD ERROR: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun safeMediaLabel(url: String): String =
        runCatching { Uri.parse(url).let { "${it.scheme ?: "?"}://${it.host ?: "local"}${it.path ?: ""}" } }
            .getOrDefault("media URI")

    private fun bufferSnapshot(): String {
        val player = engine.player
        val position = player.currentPosition.coerceAtLeast(0L)
        val bufferedPosition = player.bufferedPosition.coerceAtLeast(0L)
        val lead = (bufferedPosition - position).coerceAtLeast(0L)
        return "pos=${position}ms bufferedPos=${bufferedPosition}ms lead=${lead}ms totalBuffered=${player.totalBufferedDuration}ms loading=${player.isLoading}"
    }

    private fun logAudioTracks(tracks: Tracks) {
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isEmpty()) {
            log("AUDIO_TRACKS none")
            return
        }
        audioGroups.forEachIndexed { groupIndex, group ->
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                log(
                    "AUDIO_TRACK group=$groupIndex track=$trackIndex selected=${group.isTrackSelected(trackIndex)} " +
                        "supported=${group.isTrackSupported(trackIndex)} mime=${format.sampleMimeType ?: "unknown"} " +
                        "codecs=${format.codecs ?: "unknown"} sampleRate=${format.sampleRate} channels=${format.channelCount} " +
                        "language=${format.language ?: "und"}"
                )
            }
        }
    }

    private fun log(message: String) {
        if (!::eventLog.isInitialized) return
        val line = "${System.currentTimeMillis()}  $message"
        val existing = eventLog.text.toString().split('\n').takeLast(99)
        eventLog.text = (existing + line).joinToString("\n")
    }

    private fun stateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }

    private fun time(ms: Long): String =
        String.format(Locale.US, "%d:%02d", ms / 60_000L, (ms / 1_000L) % 60L)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    override fun onResume() {
        super.onResume()
        if (::playerView.isInitialized && ::engine.isInitialized) playerView.player = engine.player
    }

    override fun onPause() {
        if (::playerView.isInitialized) playerView.player = null
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        if (::engine.isInitialized) {
            engine.removeListener(listener)
            (engine.player as? ExoPlayer)?.removeAnalyticsListener(analyticsListener)
            engine.release()
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && ::engine.isInitialized) {
            if (engine.player.isPlaying) engine.pause() else engine.play()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
