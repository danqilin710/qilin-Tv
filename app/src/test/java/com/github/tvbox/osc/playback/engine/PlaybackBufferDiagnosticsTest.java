package com.github.tvbox.osc.playback.engine;

import androidx.media3.common.Player;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class PlaybackBufferDiagnosticsTest {
    @Test
    public void recordsStartupAndRebufferSeparately() {
        PlaybackBufferDiagnostics diagnostics = new PlaybackBufferDiagnostics();
        diagnostics.reset();

        assertNull(diagnostics.onPlaybackStateChanged(
                Player.STATE_BUFFERING, 1_000L, 0L, 0L));

        PlaybackBufferDiagnostics.Event startup = diagnostics.onPlaybackStateChanged(
                Player.STATE_READY, 7_500L, 0L, 5_000L);
        assertEquals("STARTUP_BUFFER_COMPLETE", startup.stage);
        assertEquals(6_500L, startup.durationMs);
        assertEquals(5_000L, startup.bufferedAheadMs);
        assertEquals(0, startup.rebufferCount);

        assertNull(diagnostics.onPlaybackStateChanged(
                Player.STATE_BUFFERING, 10_000L, 8_000L, 9_000L));

        PlaybackBufferDiagnostics.Event rebuffer = diagnostics.onPlaybackStateChanged(
                Player.STATE_READY, 14_000L, 8_000L, 13_000L);
        assertEquals("REBUFFER_COMPLETE", rebuffer.stage);
        assertEquals(4_000L, rebuffer.durationMs);
        assertEquals(5_000L, rebuffer.bufferedAheadMs);
        assertEquals(1, rebuffer.rebufferCount);

        PlaybackBufferDiagnostics.Summary summary = diagnostics.summary();
        assertEquals(1, summary.rebufferCount);
        assertEquals(4_000L, summary.totalRebufferMs);
        assertEquals(4_000L, summary.maxRebufferMs);
    }

    @Test
    public void ignoresReadyEventsWithoutAnActiveBufferingInterval() {
        PlaybackBufferDiagnostics diagnostics = new PlaybackBufferDiagnostics();
        diagnostics.reset();

        assertNull(diagnostics.onPlaybackStateChanged(
                Player.STATE_READY, 2_000L, 1_000L, 4_000L));
        assertNull(diagnostics.onPlaybackStateChanged(
                Player.STATE_IDLE, 3_000L, 1_000L, 4_000L));
        assertEquals(0, diagnostics.summary().rebufferCount);
    }

    @Test
    public void resetsCountersForTheNextMediaItem() {
        PlaybackBufferDiagnostics diagnostics = new PlaybackBufferDiagnostics();
        diagnostics.reset();
        diagnostics.onPlaybackStateChanged(Player.STATE_BUFFERING, 0L, 0L, 0L);
        diagnostics.onPlaybackStateChanged(Player.STATE_READY, 1_000L, 0L, 2_000L);
        diagnostics.onPlaybackStateChanged(Player.STATE_BUFFERING, 2_000L, 1_000L, 1_000L);
        diagnostics.onPlaybackStateChanged(Player.STATE_READY, 3_000L, 1_000L, 3_000L);

        diagnostics.reset();
        assertEquals(0, diagnostics.summary().rebufferCount);
        assertEquals(0L, diagnostics.summary().totalRebufferMs);
    }
}
