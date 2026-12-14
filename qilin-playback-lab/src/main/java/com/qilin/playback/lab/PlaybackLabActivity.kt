package com.qilin.playback.lab

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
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
import com.qilin.playback.engine.PlaybackConfig
import com.qilin.playback.engine.PlaybackDataSourceEvent
import com.qilin.playback.engine.PlaybackDataSourceEventListener
import com.qilin.playback.engine.PlaybackHttpTransport
import com.qilin.playback.engine.QilinPlaybackEngine
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Standalone validation host. URLs and diagnostic logs remain on-device unless exported by the user. */
class PlaybackLabActivity : Activity() {
    private lateinit var engine: QilinPlaybackEngine
    private lateinit var playerView: PlayerView
    private lateinit var urlInput: EditText
    private lateinit var mimeInput: EditText
    private lateinit var status: TextView
    private lateinit var eventLog: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var sessionLogFile: File
    private lateinit var transportButton: Button
    private var selectedTransport = PlaybackHttpTransport.OKHTTP

    private val handler = Handler(Looper.getMainLooper())
    private val logWriter = Executors.newSingleThreadExecutor()
    private val pendingFileLines = ConcurrentLinkedQueue<String>()
    private val pendingUiLines = ConcurrentLinkedQueue<String>()
    private val fileFlushScheduled = AtomicBoolean(false)
    private val uiFlushScheduled = AtomicBoolean(false)
    private var userSeeking = false

    private val uiLogFlush = object : Runnable {
        override fun run() {
            if (!::eventLog.isInitialized) {
                uiFlushScheduled.set(false)
                return
            }
            val batch = ArrayList<String>()
            while (true) batch.add(pendingUiLines.poll() ?: break)
            if (batch.isNotEmpty()) {
                val combined = (eventLog.text.toString().split('\n') + batch)
                    .takeLast(MAX_VISIBLE_LOG_LINES)
                eventLog.text = combined.joinToString("\n")
            }
            uiFlushScheduled.set(false)
            if (pendingUiLines.isNotEmpty()) scheduleUiLogFlush()
        }
    }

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
                val buffered = player.bufferedPosition.coerceAtLeast(0L)
                val lead = (buffered - position).coerceAtLeast(0L)
                status.text = "state=${stateName(player.playbackState)}  playing=${player.isPlaying}  loading=${player.isLoading}\n" +
                    "position=${time(position)} / ${if (duration > 0) time(duration) else "--"}\n" +
                    "bufferedPosition=${time(buffered)}  lead=${time(lead)}  totalBuffered=${time(player.totalBufferedDuration.coerceAtLeast(0L))}"
            }
            handler.postDelayed(this, 500L)
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) =
            log("playbackState=${stateName(playbackState)} ${bufferSnapshot()}")
        override fun onIsPlayingChanged(isPlaying: Boolean) = log("isPlaying=$isPlaying ${bufferSnapshot()}")
        override fun onIsLoadingChanged(isLoading: Boolean) = log("isLoading=$isLoading ${bufferSnapshot()}")
        override fun onTracksChanged(tracks: Tracks) {
            logTracks(tracks, C.TRACK_TYPE_AUDIO, "AUDIO")
            logTracks(tracks, C.TRACK_TYPE_VIDEO, "VIDEO")
        }
        override fun onPlayerError(error: PlaybackException) =
            log("ERROR ${error.errorCodeName}: ${error.javaClass.simpleName}")
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) =
            log("mediaItemTransition reason=$reason")
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
            log("LOAD_START monoMs=${eventTime.realtimeMs} type=${mediaLoadData.dataType} uri=${safeMediaLabel(loadEventInfo.dataSpec.uri.toString())}")
        }
        override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
            log("LOAD_END monoMs=${eventTime.realtimeMs} type=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs} uri=${safeMediaLabel(loadEventInfo.uri.toString())}")
        }
        override fun onLoadCanceled(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
            log("LOAD_CANCEL monoMs=${eventTime.realtimeMs} type=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs}")
        }
        override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) {
            val causes = generateSequence(error as Throwable?) { it.cause }.take(4).joinToString(" <- ") { it.javaClass.simpleName }
            log("LOAD_ERROR monoMs=${eventTime.realtimeMs} type=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs} canceled=$wasCanceled cause=$causes")
        }
        override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            log("AUDIO_DECODER name=$decoderName initMs=$initializationDurationMs")
        }
        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            log("VIDEO_DECODER name=$decoderName initMs=$initializationDurationMs")
        }
        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
            log("VIDEO_DROPPED frames=$droppedFrames elapsedMs=$elapsedMs")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionLogFile = File(filesDir, "qilin-playback-${System.currentTimeMillis()}.log")
        sessionLogFile.writeText("# Qilin Playback Lab diagnostic session\n")
        engine = createEngine()
        attachEngineListeners()
        buildUi()
        playerView.player = engine.player
        handler.post(ticker)
        log("Lab ready; engine=Media3 ExoPlayer; transport=${selectedTransport.name}; fullLog=${sessionLogFile.name}")
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(12))
            isFocusableInTouchMode = true
        }
        root.addView(TextView(this).apply {
            text = "Qilin Playback Lab · I/O diagnostics"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
        }, matchWrap())

        playerView = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(0xFF000000.toInt())
        }
        root.addView(playerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(250)).apply { topMargin = dp(10) })

        urlInput = EditText(this).apply {
            hint = "Media URL (MP4 / HLS / DASH)"
            setSingleLine(true); textSize = 14f
            setTextColor(0xFFFFFFFF.toInt()); setHintTextColor(0xFFAAAAAA.toInt())
            setSelectAllOnFocus(true)
        }
        root.addView(urlInput, matchWrap())
        mimeInput = EditText(this).apply {
            hint = "Optional MIME type (e.g. application/x-mpegURL)"
            setSingleLine(true); textSize = 13f
            setTextColor(0xFFFFFFFF.toInt()); setHintTextColor(0xFFAAAAAA.toInt())
        }
        root.addView(mimeInput, matchWrap())

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        controls.addView(actionButton("Load / Play") { loadMedia() })
        controls.addView(actionButton("Pause") { engine.pause() })
        controls.addView(actionButton("Resume") { engine.play() })
        controls.addView(actionButton("Stop") { engine.player.stop(); log("stop requested") })
        root.addView(controls, matchWrap())

        val diagnosticsControls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        transportButton = actionButton("Transport: OkHttp") { toggleTransport() }
        diagnosticsControls.addView(transportButton)
        diagnosticsControls.addView(actionButton("Export log") { exportLog() })
        root.addView(diagnosticsControls, matchWrap())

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
        status = TextView(this).apply { textSize = 12f; setTextColor(0xFFB8D8FF.toInt()) }
        root.addView(status, matchWrap())
        root.addView(TextView(this).apply {
            text = "Event log · screen: latest 300 lines · export: full session"
            textSize = 14f; setTextColor(0xFFFFFFFF.toInt())
        }, matchWrap())
        eventLog = TextView(this).apply {
            textSize = 11f; setTextColor(0xFFE0E0E0.toInt()); setTextIsSelectable(true)
        }
        root.addView(ScrollView(this).apply { addView(eventLog) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.setBackgroundColor(0xFF17191D.toInt())
        setContentView(root)
        urlInput.requestFocus()
    }

    private fun actionButton(label: String, action: () -> Unit): Button =
        Button(this).apply { text = label; textSize = 11f; isAllCaps = false; setOnClickListener { action() } }

    private fun createEngine(): QilinPlaybackEngine = QilinPlaybackEngine(
        applicationContext,
        PlaybackConfig(
            httpTransport = selectedTransport,
            dataSourceEventListener = PlaybackDataSourceEventListener { logDataSourceEvent(it) }
        )
    )

    private fun attachEngineListeners() {
        engine.addListener(listener)
        (engine.player as? ExoPlayer)?.addAnalyticsListener(analyticsListener)
    }

    private fun toggleTransport() {
        val next = if (selectedTransport == PlaybackHttpTransport.OKHTTP) {
            PlaybackHttpTransport.DEFAULT
        } else {
            PlaybackHttpTransport.OKHTTP
        }
        val previous = selectedTransport
        playerView.player = null
        engine.player.stop()
        engine.removeListener(listener)
        (engine.player as? ExoPlayer)?.removeAnalyticsListener(analyticsListener)
        engine.release()
        selectedTransport = next
        engine = createEngine()
        attachEngineListeners()
        playerView.player = engine.player
        transportButton.text = if (next == PlaybackHttpTransport.OKHTTP) "Transport: OkHttp" else "Transport: Default"
        log("HTTP_TRANSPORT_SWITCH previous=${previous.name} selected=${next.name}; old session stopped; press Load / Play to start a fresh session")
    }

    private fun loadMedia() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) { log("Enter a media URL first"); return }
        try {
            val mime = mimeInput.text.toString().trim().ifEmpty { null }
            engine.setMedia(Uri.parse(raw), mime, autoPlay = true)
            log("load requested: ${safeMediaLabel(raw)} mime=${mime ?: "auto"}")
        } catch (error: Exception) { log("LOAD_ERROR_LOCAL ${error.javaClass.simpleName}") }
    }

    private fun exportLog() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, sessionLogFile.name)
        }
        startActivityForResult(intent, REQUEST_EXPORT_LOG)
    }

    @Deprecated("Deprecated API retained for minSdk 21 compatibility.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT_LOG || resultCode != RESULT_OK) return
        val destination = data?.data ?: return
        logWriter.execute {
            try {
                drainFileLogQueue()
                contentResolver.openOutputStream(destination)?.use { output ->
                    sessionLogFile.inputStream().use { it.copyTo(output) }
                } ?: throw IllegalStateException("Unable to open destination")
                log("LOG_EXPORTED")
            } catch (error: Exception) { log("LOG_EXPORT_ERROR ${error.javaClass.simpleName}") }
        }
    }

    private fun logDataSourceEvent(event: PlaybackDataSourceEvent) {
        val fields = mutableListOf("monoMs=${event.elapsedRealtimeMs}", "req=${event.requestId}", "uri=${event.uri}")
        event.readId?.let { fields.add("read=$it") }
        event.durationUs?.let { fields.add("durationUs=$it") }
        event.bytes?.let { fields.add("bytes=$it") }
        event.totalBytes?.let { fields.add("totalBytes=$it") }
        event.responseCode?.let { fields.add("http=$it") }
        event.contentLength?.let { fields.add("openLength=$it") }
        event.responseMetadata?.let { fields.add("headers=[$it]") }
        event.errorClass?.let { fields.add("error=$it") }
        log("DS_${event.event} ${fields.joinToString(" ")}")
    }

    private fun safeMediaLabel(raw: String): String =
        runCatching { Uri.parse(raw).let { "${it.scheme ?: "?"}://${it.host ?: "local"}${it.encodedPath ?: ""}" } }
            .getOrDefault("media URI")

    private fun bufferSnapshot(): String {
        val p = engine.player
        val pos = p.currentPosition.coerceAtLeast(0L)
        val buffered = p.bufferedPosition.coerceAtLeast(0L)
        return "pos=${pos}ms bufferedPos=${buffered}ms lead=${(buffered - pos).coerceAtLeast(0L)}ms totalBuffered=${p.totalBufferedDuration}ms loading=${p.isLoading}"
    }

    private fun logTracks(tracks: Tracks, type: Int, label: String) {
        val groups = tracks.groups.filter { it.type == type }
        if (groups.isEmpty()) { log("${label}_TRACKS none"); return }
        groups.forEachIndexed { gi, group ->
            for (ti in 0 until group.length) {
                val f = group.getTrackFormat(ti)
                if (type == C.TRACK_TYPE_AUDIO) {
                    log("AUDIO_TRACK group=$gi track=$ti selected=${group.isTrackSelected(ti)} supported=${group.isTrackSupported(ti)} mime=${f.sampleMimeType ?: "unknown"} codecs=${f.codecs ?: "unknown"} sampleRate=${f.sampleRate} channels=${f.channelCount} language=${f.language ?: "und"}")
                } else {
                    log("VIDEO_TRACK group=$gi track=$ti selected=${group.isTrackSelected(ti)} supported=${group.isTrackSupported(ti)} size=${f.width}x${f.height} bitrate=${f.bitrate} mime=${f.sampleMimeType ?: "unknown"} codecs=${f.codecs ?: "unknown"}")
                }
            }
        }
    }

    private fun log(message: String) {
        if (!::sessionLogFile.isInitialized) return
        val line = "${System.currentTimeMillis()} monoMs=${SystemClock.elapsedRealtime()}  $message"
        pendingFileLines.add(line)
        scheduleFileLogFlush()
        if (::eventLog.isInitialized) {
            pendingUiLines.add(line)
            scheduleUiLogFlush()
        }
    }

    /** Coalesce high-frequency read events into one bounded UI update. */
    private fun scheduleUiLogFlush() {
        if (uiFlushScheduled.compareAndSet(false, true)) {
            handler.postDelayed(uiLogFlush, UI_LOG_FLUSH_INTERVAL_MS)
        }
    }

    /** Persist queued events in batches; the full diagnostic stream remains lossless. */
    private fun scheduleFileLogFlush() {
        if (!fileFlushScheduled.compareAndSet(false, true)) return
        runCatching {
            logWriter.execute {
                try {
                    drainFileLogQueue()
                } finally {
                    fileFlushScheduled.set(false)
                    if (pendingFileLines.isNotEmpty()) scheduleFileLogFlush()
                }
            }
        }.onFailure {
            fileFlushScheduled.set(false)
        }
    }

    private fun drainFileLogQueue() {
        val batch = ArrayList<String>()
        while (true) batch.add(pendingFileLines.poll() ?: break)
        if (batch.isNotEmpty()) {
            sessionLogFile.appendText(batch.joinToString("\n", postfix = "\n"))
        }
    }

    private fun stateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }
    private fun time(ms: Long): String = String.format(Locale.US, "%d:%02d", ms / 60_000L, (ms / 1_000L) % 60L)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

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
        logWriter.shutdown()
        super.onDestroy()
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && ::engine.isInitialized) {
            if (engine.player.isPlaying) engine.pause() else engine.play()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private companion object {
        const val REQUEST_EXPORT_LOG = 4107
        const val UI_LOG_FLUSH_INTERVAL_MS = 250L
        const val MAX_VISIBLE_LOG_LINES = 300
    }
}
