package com.github.tvbox.osc.util;

/**
 * 只读质量仓库：读取旧评分与新事件统计，不执行迁移、写入或排序。
 */
public final class QualityRepository {
    private QualityRepository() {
    }

    public static QualitySnapshot snapshot(String sourceKey, String lineKey) {
        String scoreKey = lineKey == null || lineKey.trim().isEmpty() ? sourceKey : lineKey;
        return new QualitySnapshot(sourceKey, lineKey, SiteQualityStore.score(scoreKey),
                QualityEventStore.statsFor(sourceKey, lineKey));
    }
}
