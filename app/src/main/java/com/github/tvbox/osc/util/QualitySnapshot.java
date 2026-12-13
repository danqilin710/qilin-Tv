package com.github.tvbox.osc.util;

/** 新旧质量数据的只读联合视图。 */
public final class QualitySnapshot {
    public final String sourceKey;
    public final String lineKey;
    public final double legacyScore;
    public final QualityStats stats;
    public final String confidence;

    QualitySnapshot(String sourceKey, String lineKey, double legacyScore, QualityStats stats) {
        this.sourceKey = sourceKey;
        this.lineKey = lineKey;
        this.legacyScore = legacyScore;
        this.stats = stats;
        long samples = stats == null ? 0 : stats.sampleCount();
        this.confidence = samples >= 20 ? "HIGH" : samples >= 5 ? "MEDIUM" : "LOW";
    }
}
