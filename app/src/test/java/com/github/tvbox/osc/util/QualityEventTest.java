package com.github.tvbox.osc.util;

import org.junit.Test;

import static org.junit.Assert.*;

public class QualityEventTest {
    @Test
    public void createsVersionedEventWithoutSensitiveUrlFields() {
        QualityEvent event = QualityEvent.create(
                QualityEventStore.PLAYBACK_FIRST_FRAME,
                "source-a",
                "source-a|line-1",
                "SUCCESS",
                "first_frame",
                1250L);

        assertNotNull(event.eventId);
        assertEquals(QualityEventStore.PLAYBACK_FIRST_FRAME, event.type);
        assertEquals("source-a", event.sourceKey);
        assertEquals("source-a|line-1", event.lineKey);
        assertEquals("SUCCESS", event.result);
        assertEquals(1250L, event.durationMs);
        assertEquals(1, event.schemaVersion);
        assertTrue(event.finishedAt >= event.startedAt);
        assertTrue(event.startedAt > 0L);
    }
}
