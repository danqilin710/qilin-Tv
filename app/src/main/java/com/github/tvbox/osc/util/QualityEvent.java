package com.github.tvbox.osc.util;

import java.util.UUID;

/**
 * 本机质量事件。仅保存站点/线路键、事件分类和耗时，不保存播放 URL、Cookie、
 * 请求头、令牌或用户/设备标识。
 */
public final class QualityEvent {
    public String eventId;
    public String type;
    public String sourceKey;
    public String lineKey;
    public long startedAt;
    public long finishedAt;
    public long durationMs;
    public String result;
    public String reason;
    public int schemaVersion;

    public QualityEvent() {
    }

    static QualityEvent create(String type, String sourceKey, String lineKey,
                               String result, String reason, long durationMs) {
        QualityEvent event = new QualityEvent();
        event.eventId = UUID.randomUUID().toString();
        event.type = type;
        event.sourceKey = sourceKey;
        event.lineKey = lineKey;
        event.finishedAt = System.currentTimeMillis();
        event.durationMs = Math.max(0L, durationMs);
        event.startedAt = event.durationMs > 0 ? event.finishedAt - event.durationMs : event.finishedAt;
        event.result = result;
        event.reason = reason;
        event.schemaVersion = 1;
        return event;
    }
}
