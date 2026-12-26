package com.github.tvbox.osc.playback.adapter;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Capability routing must be decided before an Engine session takes playback ownership. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class UnifiedVodPlayerRouteTest {
    @Test
    public void routesProgressiveHttpSourcesToEngine() {
        assertTrue(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/video.mp4?token=opaque"));
        assertTrue(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/video"));
    }

    @Test
    public void routesAdaptiveManifestsToUnifiedMedia3SharedBufferPath() {
        assertFalse(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/master.m3u8"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/manifest.mpd"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/play?type=mpd"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/play?manifest=movie.mpd"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate(
                "https://cdn.example.test/play?type=m3u8"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate(
                "http://127.0.0.1:9978/m3u8?id=local-playlist"));

        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/master.m3u8"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/manifest.mpd"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/play?type=mpd"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/play?type=dash"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/play?type=hls"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/stream.ism/Manifest"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "https://cdn.example.test/play?type=smoothstreaming"));
        assertTrue(UnifiedVodPlayer.isAdaptiveMedia3Candidate(
                "http://127.0.0.1:9978/m3u8?id=local-playlist"));
    }

    @Test
    public void leavesNonHttpProtocolsToHostCompatibilityPath() {
        assertFalse(UnifiedVodPlayer.isEngineCandidate("rtmp://cdn.example.test/live/stream"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate("file:///sdcard/video.mp4"));
        assertFalse(UnifiedVodPlayer.isEngineCandidate("data:application/dash+xml;base64,AA=="));
    }
}
