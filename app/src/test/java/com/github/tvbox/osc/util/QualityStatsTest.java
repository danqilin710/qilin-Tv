package com.github.tvbox.osc.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class QualityStatsTest {
    @Test
    public void aggregatesEachQualityDimensionIndependently() {
        QualityStats stats = new QualityStats();
        stats.add(QualityEvent.create(QualityEventStore.SEARCH_SUCCESS, "s", null, "SUCCESS", "ok", 0));
        stats.add(QualityEvent.create(QualityEventStore.DETAIL_FAILURE, "s", null, "FAILURE", "timeout", 0));
        stats.add(QualityEvent.create(QualityEventStore.PROBE_CANCELLED, "s", "s|line", "CANCELLED", "cancelled", 0));
        stats.add(QualityEvent.create(QualityEventStore.PLAYBACK_STABLE, "s", "s|line", "SUCCESS", "stable", 10000));

        assertEquals(1L, stats.searchSuccess);
        assertEquals(1L, stats.detailFailure);
        assertEquals(1L, stats.probeCancelled);
        assertEquals(1L, stats.playbackStable);
        assertEquals(4L, stats.sampleCount());
    }
}
