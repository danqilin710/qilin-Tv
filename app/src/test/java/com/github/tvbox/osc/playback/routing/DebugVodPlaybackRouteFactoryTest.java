package com.github.tvbox.osc.playback.routing;

import com.github.tvbox.osc.playback.contract.PlaybackRequest;

import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DebugVodPlaybackRouteFactoryTest {
    @Test
    public void rejectedMediaNeverCreatesSessionOrEngine() {
        final int[] creates = {0};
        final int[] prepares = {0};
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(() -> {
            creates[0]++;
            return request -> prepares[0]++;
        });

        String[] rejected = {
                "https://cdn.example/segment.ts",
                "https://cdn.example/segment.m4s",
                "https://cdn.example/unknown?id=1"
        };
        for (String uri : rejected) {
            DebugVodPlaybackRouteFactory.RouteResult result = factory.route(
                    uri, null, "content", "source", "variant", Collections.emptyMap());
            assertFalse(result.isAccepted());
            assertFalse(result.isDispatched());
            assertNull(result.request());
        }
        assertEquals(0, creates[0]);
        assertEquals(0, prepares[0]);
    }

    @Test
    public void acceptedMp4CreatesSessionOnlyAfterClassificationAndDispatchesRequest() {
        final int[] creates = {0};
        final PlaybackRequest[] prepared = {null};
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(() -> {
            creates[0]++;
            return request -> prepared[0] = request;
        });

        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "QilinTV-Test");
        DebugVodPlaybackRouteFactory.RouteResult result = factory.route(
                "https://cdn.example/movie.mp4?token=abc",
                null, "content-1", "source-1", "variant-1", headers);

        assertTrue(result.isAccepted());
        assertTrue(result.isDispatched());
        assertEquals(VodPlaybackClassifier.Reason.ACCEPTED_MP4, result.reason());
        assertEquals(1, creates[0]);
        assertNotNull(result.request());
        assertNotNull(prepared[0]);
        assertEquals("https://cdn.example/movie.mp4?token=abc",
                prepared[0].uri().toString());
        assertEquals("QilinTV-Test", prepared[0].headers().get("User-Agent"));
    }

    @Test
    public void acceptedHlsAndDashCreateTypedRequests() {
        final PlaybackRequest[] prepared = {null};
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(
                () -> request -> prepared[0] = request);

        DebugVodPlaybackRouteFactory.RouteResult hls = factory.route(
                "https://cdn.example/master.m3u8?token=abc", null,
                "content", "source", "hls", null);
        assertTrue(hls.isAccepted());
        assertTrue(hls.isDispatched());
        assertEquals(PlaybackRequest.Format.HLS, prepared[0].format());

        DebugVodPlaybackRouteFactory.RouteResult dash = factory.route(
                "https://cdn.example/manifest.mpd", null,
                "content", "source", "dash", null);
        assertTrue(dash.isAccepted());
        assertTrue(dash.isDispatched());
        assertEquals(PlaybackRequest.Format.DASH, prepared[0].format());
    }

    @Test
    public void progressiveContainersUseGenericProgressiveRequestFormat() {
        final PlaybackRequest[] prepared = {null};
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(
                () -> request -> prepared[0] = request);

        DebugVodPlaybackRouteFactory.RouteResult result = factory.route(
                "https://cdn.example/movie.mkv", null,
                "content", "source", "mkv", null);

        assertTrue(result.isAccepted());
        assertTrue(result.isDispatched());
        assertEquals(VodPlaybackClassifier.Format.PROGRESSIVE,
                VodPlaybackClassifier.classify("https://cdn.example/movie.mkv", null).format());
        assertEquals(PlaybackRequest.Format.PROGRESSIVE, prepared[0].format());
    }

    @Test
    public void repeatedAcceptedRequestsReuseTheSameSession() {
        final int[] creates = {0};
        final int[] prepares = {0};
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(() -> {
            creates[0]++;
            return request -> prepares[0]++;
        });

        factory.route("https://cdn.example/one.mp4", null,
                "content", "source", "one", null);
        factory.route("https://cdn.example/two.mp4", "video/mp4",
                "content", "source", "two", null);

        assertEquals(1, creates[0]);
        assertEquals(2, prepares[0]);
    }

    @Test
    public void explicitNonMp4ContentTypeCannotCreateSessionForMp4LookingUrl() {
        final int[] creates = {0};
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(() -> {
            creates[0]++;
            return request -> { };
        });

        DebugVodPlaybackRouteFactory.RouteResult result = factory.route(
                "https://cdn.example/movie.mp4", "text/html",
                "content", "source", "variant", null);

        assertFalse(result.isAccepted());
        assertEquals(0, creates[0]);
    }

    @Test
    public void sessionCreationFailureIsReportedWithoutClaimingDispatch() {
        DebugVodPlaybackRouteFactory factory = new DebugVodPlaybackRouteFactory(
                () -> { throw new IllegalStateException("test failure"); });

        DebugVodPlaybackRouteFactory.RouteResult result = factory.route(
                "https://cdn.example/movie.mp4", null,
                "content", "source", "variant", null);

        assertTrue(result.isAccepted());
        assertFalse(result.isDispatched());
        assertNotNull(result.failure());
    }
}
