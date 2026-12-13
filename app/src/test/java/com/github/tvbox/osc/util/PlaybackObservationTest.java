package com.github.tvbox.osc.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class PlaybackObservationTest {
    @Test
    public void hashUrlIsStableAndUsesShortHexFingerprint() {
        String first = PlaybackObservation.hashUrl("https://example.invalid/segment.ts?token=one");
        String second = PlaybackObservation.hashUrl("https://example.invalid/segment.ts?token=one");

        assertEquals(first, second);
        assertEquals(16, first.length());
        assertTrue(first.matches("[0-9a-f]{16}"));
    }

    @Test
    public void hashUrlDistinguishesDifferentRequestUris() {
        assertNotEquals(
                PlaybackObservation.hashUrl("https://example.invalid/a.ts"),
                PlaybackObservation.hashUrl("https://example.invalid/b.ts"));
    }

    @Test
    public void hashUrlHandlesMissingValues() {
        assertEquals("-", PlaybackObservation.hashUrl(null));
        assertEquals("-", PlaybackObservation.hashUrl(""));
    }
}
