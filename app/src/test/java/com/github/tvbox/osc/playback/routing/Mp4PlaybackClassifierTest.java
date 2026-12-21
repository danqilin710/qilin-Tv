package com.github.tvbox.osc.playback.routing;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class Mp4PlaybackClassifierTest {

    @Test
    public void acceptsHttpMp4PathCaseInsensitively() {
        assertAccepted("https://cdn.example/video.mp4", null,
                Mp4PlaybackClassifier.Reason.ACCEPTED_PATH_EXTENSION);
        assertAccepted("http://cdn.example/path/VIDEO.MP4?token=abc", null,
                Mp4PlaybackClassifier.Reason.ACCEPTED_PATH_EXTENSION);
    }

    @Test
    public void acceptsExplicitMediaTypeQueryParameter() {
        assertAccepted("https://cdn.example/play?id=42&type=mp4", null,
                Mp4PlaybackClassifier.Reason.ACCEPTED_QUERY_TYPE);
        assertAccepted("https://cdn.example/play?format=video%2Fmp4", null,
                Mp4PlaybackClassifier.Reason.ACCEPTED_QUERY_TYPE);
        assertAccepted("https://cdn.example/play?mime_type=application%2Fmp4", null,
                Mp4PlaybackClassifier.Reason.ACCEPTED_QUERY_TYPE);
    }

    @Test
    public void acceptsExplicitMp4ResponseContentType() {
        assertAccepted("https://cdn.example/media?id=42", "video/mp4",
                Mp4PlaybackClassifier.Reason.ACCEPTED_CONTENT_TYPE);
        assertAccepted("https://cdn.example/media?id=42", "Application/MP4; charset=binary",
                Mp4PlaybackClassifier.Reason.ACCEPTED_CONTENT_TYPE);
    }

    @Test
    public void acceptsGenericBinaryContentTypeOnlyWhenPathIsMp4() {
        assertAccepted("https://cdn.example/video.mp4", "application/octet-stream",
                Mp4PlaybackClassifier.Reason.ACCEPTED_PATH_EXTENSION);
        assertRejected("https://cdn.example/download?id=1", "application/octet-stream",
                Mp4PlaybackClassifier.Reason.REJECTED_UNCONFIRMED);
    }

    @Test
    public void rejectsMp4TextThatAppearsOnlyInOtherQueryValues() {
        assertRejected("https://cdn.example/play?url=https%3A%2F%2Fcdn.example%2Fmovie.mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_UNCONFIRMED);
        assertRejected("https://cdn.example/play?download=movie.mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_UNCONFIRMED);
        assertRejected("https://cdn.example/movie.mp4/segment-1", null,
                Mp4PlaybackClassifier.Reason.REJECTED_UNCONFIRMED);
    }

    @Test
    public void rejectsKnownNonMp4PathEvenWhenOtherEvidenceClaimsMp4() {
        assertRejected("https://cdn.example/master.m3u8?type=mp4", "video/mp4",
                Mp4PlaybackClassifier.Reason.REJECTED_KNOWN_NON_MP4_PATH);
        assertRejected("https://cdn.example/manifest.mpd", "video/mp4",
                Mp4PlaybackClassifier.Reason.REJECTED_KNOWN_NON_MP4_PATH);
        assertRejected("https://cdn.example/segment.m4s?format=mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_KNOWN_NON_MP4_PATH);
        assertRejected("https://cdn.example/movie.mkv?type=mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_KNOWN_NON_MP4_PATH);
    }

    @Test
    public void rejectsConflictingQueryAndMimeEvidence() {
        assertRejected("https://cdn.example/video.mp4?type=hls", null,
                Mp4PlaybackClassifier.Reason.REJECTED_CONFLICTING_EVIDENCE);
        assertRejected("https://cdn.example/play?type=mp4&format=m3u8", null,
                Mp4PlaybackClassifier.Reason.REJECTED_CONFLICTING_EVIDENCE);
        assertRejected("https://cdn.example/video.mp4", "text/html",
                Mp4PlaybackClassifier.Reason.REJECTED_CONFLICTING_EVIDENCE);
        assertRejected("https://cdn.example/video.mp4", "application/json",
                Mp4PlaybackClassifier.Reason.REJECTED_CONFLICTING_EVIDENCE);
    }

    @Test
    public void rejectsMissingOrUnsupportedUriInformation() {
        assertRejected(null, null, Mp4PlaybackClassifier.Reason.REJECTED_EMPTY_URI);
        assertRejected("  ", null, Mp4PlaybackClassifier.Reason.REJECTED_EMPTY_URI);
        assertRejected("not a uri", null, Mp4PlaybackClassifier.Reason.REJECTED_INVALID_URI);
        assertRejected("file:///storage/video.mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_NON_HTTP_SCHEME);
        assertRejected("ftp://cdn.example/video.mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_NON_HTTP_SCHEME);
        assertRejected("https:/video.mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_MISSING_HOST);
    }

    @Test
    public void doesNotTreatFragmentAsMediaTypeEvidence() {
        assertRejected("https://cdn.example/play#video.mp4", null,
                Mp4PlaybackClassifier.Reason.REJECTED_UNCONFIRMED);
    }

    @Test
    public void unknownQueryTypeDoesNotBecomePositiveEvidence() {
        assertRejected("https://cdn.example/play?type=video", null,
                Mp4PlaybackClassifier.Reason.REJECTED_UNCONFIRMED);
    }

    private static void assertAccepted(
            String uri,
            String contentType,
            Mp4PlaybackClassifier.Reason expectedReason) {
        Mp4PlaybackClassifier.Result result = Mp4PlaybackClassifier.classify(uri, contentType);
        assertTrue("Expected MP4 acceptance for " + uri + ", got " + result, result.isAccepted());
        assertEquals(expectedReason, result.reason());
    }

    private static void assertRejected(
            String uri,
            String contentType,
            Mp4PlaybackClassifier.Reason expectedReason) {
        Mp4PlaybackClassifier.Result result = Mp4PlaybackClassifier.classify(uri, contentType);
        assertFalse("Expected legacy fallback for " + uri + ", got " + result, result.isAccepted());
        assertEquals(expectedReason, result.reason());
    }
}
