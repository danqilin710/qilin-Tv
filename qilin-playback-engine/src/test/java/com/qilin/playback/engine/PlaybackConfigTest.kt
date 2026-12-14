package com.qilin.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaybackConfigTest {
    @Test
    fun defaultsKeepNetworkTimeoutsExplicitAndPositive() {
        val config = PlaybackConfig()

        assertEquals(15_000, config.connectTimeoutMs)
        assertEquals(30_000, config.readTimeoutMs)
    }

    @Test
    fun rejectsNonPositiveTimeouts() {
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackConfig(connectTimeoutMs = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackConfig(readTimeoutMs = -1)
        }
    }

    @Test
    fun rejectsBlankUserAgent() {
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackConfig(userAgent = " ")
        }
    }
}
