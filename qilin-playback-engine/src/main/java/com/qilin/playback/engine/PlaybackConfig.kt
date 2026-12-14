package com.qilin.playback.engine

/**
 * Configuration for the isolated Media3 playback engine.
 *
 * Buffer values intentionally retain Media3 defaults in the first milestone.
 * Do not tune them until repeatable playback measurements justify a change.
 */
data class PlaybackConfig(
    val userAgent: String = "QilinPlaybackEngine",
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000,
    val allowCrossProtocolRedirects: Boolean = true,
    val requestHeaders: Map<String, String> = emptyMap()
) {
    init {
        require(userAgent.isNotBlank()) { "userAgent must not be blank" }
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
        require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
        require(requestHeaders.keys.none { it.isBlank() }) {
            "request header names must not be blank"
        }
    }
}
