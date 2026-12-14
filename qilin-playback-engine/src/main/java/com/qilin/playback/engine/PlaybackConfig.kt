package com.qilin.playback.engine

/** HTTP implementations available to the isolated transport comparison. */
enum class PlaybackHttpTransport {
    OKHTTP,
    DEFAULT
}

/** Buffer values intentionally retain Media3 defaults until measurements justify tuning. */
data class PlaybackConfig(
    val userAgent: String = "QilinPlaybackEngine",
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000,
    val allowCrossProtocolRedirects: Boolean = true,
    val requestHeaders: Map<String, String> = emptyMap(),
    val httpTransport: PlaybackHttpTransport = PlaybackHttpTransport.OKHTTP,
    /** Optional in-process diagnostics. URI query strings and request headers are never emitted. */
    val dataSourceEventListener: PlaybackDataSourceEventListener? = null
) {
    init {
        require(userAgent.isNotBlank()) { "userAgent must not be blank" }
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
        require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
        require(requestHeaders.keys.none { it.isBlank() }) { "request header names must not be blank" }
    }
}
