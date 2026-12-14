package com.qilin.playback.engine

import android.net.Uri
import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Monotonic timestamps correlate with AnalyticsListener.EventTime.realtimeMs. */
data class PlaybackDataSourceEvent(
    val event: String,
    val requestId: Long,
    val elapsedRealtimeMs: Long,
    val uri: String,
    val readId: Long? = null,
    val durationUs: Long? = null,
    val bytes: Int? = null,
    val totalBytes: Long? = null,
    val responseCode: Int? = null,
    val contentLength: Long? = null,
    val responseMetadata: String? = null,
    val errorClass: String? = null
)

fun interface PlaybackDataSourceEventListener {
    fun onEvent(event: PlaybackDataSourceEvent)
}

internal class DiagnosticDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val listener: PlaybackDataSourceEventListener
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        DiagnosticDataSource(upstreamFactory.createDataSource(), listener)
}

/** Delegates all I/O unchanged and records open/read/close timing and byte counts. */
private class DiagnosticDataSource(
    private val upstream: DataSource,
    private val listener: PlaybackDataSourceEventListener
) : DataSource {
    private var requestId = 0L
    private var readSequence = 0L
    private var currentUri = "unknown"
    private var totalBytes = 0L

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        requestId = nextRequestId.incrementAndGet()
        readSequence = 0L
        totalBytes = 0L
        currentUri = safeUri(dataSpec.uri)
        val started = SystemClock.elapsedRealtimeNanos()
        emit("OPEN_START")
        return try {
            val length = upstream.open(dataSpec)
            val http = upstream as? HttpDataSource
            emit(
                "OPEN_END",
                durationUs = elapsedUs(started),
                responseCode = runCatching { http?.responseCode }.getOrNull(),
                contentLength = length,
                responseMetadata = safeResponseMetadata(upstream.responseHeaders)
            )
            length
        } catch (error: IOException) {
            emit("OPEN_ERROR", durationUs = elapsedUs(started), errorClass = error.javaClass.simpleName)
            throw error
        } catch (error: RuntimeException) {
            emit("OPEN_ERROR", durationUs = elapsedUs(started), errorClass = error.javaClass.simpleName)
            throw error
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val readId = ++readSequence
        val started = SystemClock.elapsedRealtimeNanos()
        emit("READ_START", readId = readId, bytes = length)
        return try {
            val count = upstream.read(buffer, offset, length)
            if (count > 0) totalBytes += count.toLong()
            emit("READ_END", readId = readId, durationUs = elapsedUs(started),
                bytes = count, totalBytes = totalBytes)
            count
        } catch (error: IOException) {
            emit("READ_ERROR", readId = readId, durationUs = elapsedUs(started),
                totalBytes = totalBytes, errorClass = error.javaClass.simpleName)
            throw error
        } catch (error: RuntimeException) {
            emit("READ_ERROR", readId = readId, durationUs = elapsedUs(started),
                totalBytes = totalBytes, errorClass = error.javaClass.simpleName)
            throw error
        }
    }

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        val started = SystemClock.elapsedRealtimeNanos()
        emit("CLOSE_START", totalBytes = totalBytes)
        try {
            upstream.close()
        } finally {
            emit("CLOSE_END", durationUs = elapsedUs(started), totalBytes = totalBytes)
        }
    }

    private fun emit(
        event: String,
        readId: Long? = null,
        durationUs: Long? = null,
        bytes: Int? = null,
        totalBytes: Long? = null,
        responseCode: Int? = null,
        contentLength: Long? = null,
        responseMetadata: String? = null,
        errorClass: String? = null
    ) {
        // Observer failures must never alter playback behavior.
        runCatching {
            listener.onEvent(PlaybackDataSourceEvent(
                event, requestId, SystemClock.elapsedRealtime(), currentUri, readId,
                durationUs, bytes, totalBytes, responseCode, contentLength,
                responseMetadata, errorClass
            ))
        }
    }

    private fun elapsedUs(startedNs: Long): Long =
        (SystemClock.elapsedRealtimeNanos() - startedNs).coerceAtLeast(0L) / 1_000L

    private fun safeResponseMetadata(headers: Map<String, List<String>>): String? {
        val allowed = setOf("content-type", "content-length", "content-range", "accept-ranges")
        return headers.entries
            .filter { it.key.lowercase() in allowed }
            .map { entry -> entry.key + "=" + entry.value.joinToString(",") }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(";")
    }

    private fun safeUri(uri: Uri): String =
        (uri.scheme ?: "?") + "://" + (uri.host ?: "local") + (uri.encodedPath ?: "")

    private companion object {
        val nextRequestId = AtomicLong(0L)
    }
}
