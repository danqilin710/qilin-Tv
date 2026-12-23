package com.github.tvbox.osc.playback.integration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.github.tvbox.osc.playback.routing.VodPlaybackClassifier;
import com.github.tvbox.osc.server.RemoteServer;

import org.junit.Test;

public class VodPlaybackBuildIntegrationMimeTest {

    @Test
    public void recognizesQilinTokenizedHlsManifestAndKeepsItEngineEligible() {
        String url = "http://127.0.0.1:" + RemoteServer.serverPort + "/m3u8?id=m1";

        String contentType = VodPlaybackBuildIntegration.resolveLocalManifestContentType(url);

        assertEquals("application/vnd.apple.mpegurl", contentType);
        VodPlaybackClassifier.Result result = VodPlaybackClassifier.classify(url, contentType);
        assertTrue("Expected local purified HLS to be admitted: " + result, result.isAccepted());
        assertEquals(VodPlaybackClassifier.Format.HLS, result.format());
    }

    @Test
    public void recognizesQilinLocalDashProxyMime() {
        String url = "http://127.0.0.1:" + RemoteServer.serverPort + "/dash/proxy.mpd";

        assertEquals("application/dash+xml",
                VodPlaybackBuildIntegration.resolveLocalManifestContentType(url));
    }

    @Test
    public void doesNotTrustRemoteOrOtherLocalPortsAsQilinManifestEndpoints() {
        assertNull(VodPlaybackBuildIntegration.resolveLocalManifestContentType(
                "https://cdn.example/m3u8?id=m1"));
        assertNull(VodPlaybackBuildIntegration.resolveLocalManifestContentType(
                "http://127.0.0.1:" + (RemoteServer.serverPort + 1) + "/m3u8?id=m1"));
    }

    @Test
    public void malformedUrlDoesNotProduceMimeEvidence() {
        assertNull(VodPlaybackBuildIntegration.resolveLocalManifestContentType("http://["));
    }
}
