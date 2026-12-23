package com.github.tvbox.osc.playback.routing;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VodPlaybackClassifierTest {
    @Test public void acceptsMp4AndPreservesFormat() {
        VodPlaybackClassifier.Result result =
                VodPlaybackClassifier.classify("https://cdn.example/movie.mp4", null);
        assertTrue(result.isAccepted());
        assertEquals(VodPlaybackClassifier.Format.MP4, result.format());
    }

    @Test public void acceptsExtractorBackedProgressiveContainers() {
        assertFormat("https://cdn.example/movie.mkv", null,
                VodPlaybackClassifier.Format.PROGRESSIVE);
        assertFormat("https://cdn.example/movie.webm", null,
                VodPlaybackClassifier.Format.PROGRESSIVE);
        assertFormat("https://cdn.example/movie.flv", null,
                VodPlaybackClassifier.Format.PROGRESSIVE);
        assertFormat("https://cdn.example/movie.mpg", null,
                VodPlaybackClassifier.Format.PROGRESSIVE);
        assertFormat("https://cdn.example/movie.ts", "video/mp2t",
                VodPlaybackClassifier.Format.PROGRESSIVE);
        assertFormat("https://cdn.example/media", "video/x-matroska",
                VodPlaybackClassifier.Format.PROGRESSIVE);
    }

    @Test public void rejectsAmbiguousTransportStreamAndConflictingContainerMime() {
        assertRejected("https://cdn.example/segment.ts", null);
        assertRejected("https://cdn.example/movie.mkv", "video/mp4");
        assertRejected("https://cdn.example/movie.mkv", "text/html");
        assertRejected("https://cdn.example/segment.m4s", "video/mp2t");
    }

    @Test public void acceptsHlsPathQueryAndMime() {
        assertFormat("https://cdn.example/master.m3u8?token=x", null,
                VodPlaybackClassifier.Format.HLS);
        assertFormat("https://cdn.example/play?type=hls", null,
                VodPlaybackClassifier.Format.HLS);
        assertFormat("https://cdn.example/manifest", "application/vnd.apple.mpegurl",
                VodPlaybackClassifier.Format.HLS);
    }

    @Test public void acceptsDashPathQueryAndMime() {
        assertFormat("https://cdn.example/manifest.mpd", null,
                VodPlaybackClassifier.Format.DASH);
        assertFormat("https://cdn.example/play?format=dash", null,
                VodPlaybackClassifier.Format.DASH);
        assertFormat("https://cdn.example/manifest", "application/dash+xml",
                VodPlaybackClassifier.Format.DASH);
    }

    @Test public void rejectsConflictingFormatEvidence() {
        assertRejected("https://cdn.example/master.m3u8?type=mpd", null);
        assertRejected("https://cdn.example/manifest.mpd", "application/vnd.apple.mpegurl");
        assertRejected("https://cdn.example/movie.mp4", "application/dash+xml");
        assertRejected("https://cdn.example/master.m3u8", "text/html");
    }

    @Test public void rejectsAmbiguousAndUnsupportedUris() {
        assertRejected("https://cdn.example/play", "application/octet-stream");
        assertRejected("https://cdn.example/segment.ts?type=hls", null);
        assertRejected("https://cdn.example/segment.m4s?type=dash", null);
        assertRejected("file:///storage/master.m3u8", null);
    }

    private static void assertFormat(String uri, String mime, VodPlaybackClassifier.Format expected) {
        VodPlaybackClassifier.Result result = VodPlaybackClassifier.classify(uri, mime);
        assertTrue("Expected " + expected + " for " + uri + ", got " + result, result.isAccepted());
        assertEquals(expected, result.format());
    }

    private static void assertRejected(String uri, String mime) {
        assertFalse("Expected conservative rejection for " + uri,
                VodPlaybackClassifier.classify(uri, mime).isAccepted());
    }
}
