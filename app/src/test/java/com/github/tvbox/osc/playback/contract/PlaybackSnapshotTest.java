package com.github.tvbox.osc.playback.contract;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class PlaybackSnapshotTest {
    @Test
    public void exposesPlaybackSpeedAndVideoDimensions() {
        PlaybackSnapshot snapshot = new PlaybackSnapshot(
                PlaybackSnapshot.State.READY, 1200L, 3000L, 9000L,
                true, 1.5f, 1920, 1080);

        assertEquals(1.5f, snapshot.playbackSpeed(), 0.001f);
        assertEquals(1920, snapshot.videoWidth());
        assertEquals(1080, snapshot.videoHeight());
    }

    @Test
    public void bufferingSnapshotPreservesPlayWhenReadyIntent() {
        PlaybackSnapshot snapshot = new PlaybackSnapshot(
                PlaybackSnapshot.State.BUFFERING, 1200L, 1800L, 9000L,
                false, true, 1.0f, 1920, 1080);

        org.junit.Assert.assertFalse(snapshot.isPlaying());
        org.junit.Assert.assertTrue(snapshot.isPlayWhenReady());
    }

    @Test
    public void legacyConstructorKeepsNeutralMetadataDefaults() {
        PlaybackSnapshot snapshot = new PlaybackSnapshot(
                PlaybackSnapshot.State.IDLE, 0L, 0L, -1L, false);

        assertEquals(1.0f, snapshot.playbackSpeed(), 0.001f);
        assertEquals(0, snapshot.videoWidth());
        assertEquals(0, snapshot.videoHeight());
    }

    @Test
    public void invalidSpeedFallsBackToNormalSpeedAndDimensionsAreNonNegative() {
        PlaybackSnapshot snapshot = new PlaybackSnapshot(
                PlaybackSnapshot.State.READY, 0L, 0L, 1000L,
                false, 0.0f, -1920, -1080);

        assertEquals(1.0f, snapshot.playbackSpeed(), 0.001f);
        assertEquals(0, snapshot.videoWidth());
        assertEquals(0, snapshot.videoHeight());
    }
}
