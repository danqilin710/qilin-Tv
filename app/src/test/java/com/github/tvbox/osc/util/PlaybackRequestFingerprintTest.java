package com.github.tvbox.osc.util;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

public class PlaybackRequestFingerprintTest {
    @Test
    public void headerFingerprintIgnoresMapOrderAndHeaderNameCase() {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("Referer", "https://example.test/");
        first.put("User-Agent", "QilinTV");

        Map<String, String> second = new LinkedHashMap<>();
        second.put("user-agent", "QilinTV");
        second.put("referer", "https://example.test/");

        assertEquals(
                PlaybackRequestFingerprint.headers(first),
                PlaybackRequestFingerprint.headers(second));
    }

    @Test
    public void headerFingerprintChangesWhenValueChangesForSameUrl() {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("Authorization", "Bearer first");
        Map<String, String> second = new LinkedHashMap<>();
        second.put("Authorization", "Bearer second");

        assertEquals(
                PlaybackRequestFingerprint.url("https://example.test/video.mp4"),
                PlaybackRequestFingerprint.url("https://example.test/video.mp4"));
        assertNotEquals(
                PlaybackRequestFingerprint.headers(first),
                PlaybackRequestFingerprint.headers(second));
    }

    @Test
    public void urlFingerprintChangesWhenResolvedUrlChanges() {
        assertNotEquals(
                PlaybackRequestFingerprint.url("https://example.test/first.mp4"),
                PlaybackRequestFingerprint.url("https://example.test/second.mp4"));
    }

    @Test
    public void identityFingerprintChangesWhenVariantChanges() {
        assertNotEquals(
                PlaybackRequestFingerprint.identity("content", "source", "season:1"),
                PlaybackRequestFingerprint.identity("content", "source", "season:2"));
    }
}
