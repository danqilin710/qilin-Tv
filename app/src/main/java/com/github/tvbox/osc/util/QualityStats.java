package com.github.tvbox.osc.util;

/** 按质量维度聚合的新事件统计；不参与旧版选源评分。 */
public final class QualityStats {
    public long searchSuccess;
    public long searchFailure;
    public long detailSuccess;
    public long detailFailure;
    public long probeSuccess;
    public long probeFailure;
    public long probeUnverifiable;
    public long probeCancelled;
    public long playbackFirstFrame;
    public long playbackStable;
    public long playbackFailure;
    public long playbackStartTimeout;
    public long playbackBufferStall;

    public long sampleCount() {
        return searchSuccess + searchFailure + detailSuccess + detailFailure
                + probeSuccess + probeFailure + probeUnverifiable + probeCancelled
                + playbackFirstFrame + playbackStable + playbackFailure
                + playbackStartTimeout + playbackBufferStall;
    }

    void add(QualityEvent event) {
        if (event == null || event.type == null) return;
        switch (event.type) {
            case QualityEventStore.SEARCH_SUCCESS: searchSuccess++; break;
            case QualityEventStore.SEARCH_FAILURE: searchFailure++; break;
            case QualityEventStore.DETAIL_SUCCESS: detailSuccess++; break;
            case QualityEventStore.DETAIL_FAILURE: detailFailure++; break;
            case QualityEventStore.PROBE_SUCCESS: probeSuccess++; break;
            case QualityEventStore.PROBE_FAILURE: probeFailure++; break;
            case QualityEventStore.PROBE_UNVERIFIABLE: probeUnverifiable++; break;
            case QualityEventStore.PROBE_CANCELLED: probeCancelled++; break;
            case QualityEventStore.PLAYBACK_FIRST_FRAME: playbackFirstFrame++; break;
            case QualityEventStore.PLAYBACK_STABLE: playbackStable++; break;
            case QualityEventStore.PLAYBACK_FAILURE: playbackFailure++; break;
            case QualityEventStore.PLAYBACK_START_TIMEOUT: playbackStartTimeout++; break;
            case QualityEventStore.PLAYBACK_BUFFER_STALL: playbackBufferStall++; break;
            default: break;
        }
    }
}
