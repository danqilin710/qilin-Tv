package com.github.tvbox.osc.util;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.orhanobut.hawk.Hawk;
import android.util.Log;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 与旧 site_quality 完全隔离的追加式质量事件存储。
 * 只使用新的 Hawk 键；不会读取、清空、迁移或覆盖 site_quality。
 */
public final class QualityEventStore {
    private static final String KEY = "qilin_quality_events_v1";
    private static final String LOG_TAG = "QILIN_QUALITY_EVENT";
    private static final int MAX_EVENTS = 2000;
    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<QualityEvent>>() {}.getType();
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "qilin-quality-events");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean WRITE_QUEUED = new AtomicBoolean(false);
    private static final AtomicBoolean DIRTY = new AtomicBoolean(false);
    private static List<QualityEvent> cache;

    public static final String SEARCH_SUCCESS = "SEARCH_SUCCESS";
    public static final String SEARCH_FAILURE = "SEARCH_FAILURE";
    public static final String DETAIL_SUCCESS = "DETAIL_SUCCESS";
    public static final String DETAIL_FAILURE = "DETAIL_FAILURE";
    public static final String PROBE_SUCCESS = "PROBE_SUCCESS";
    public static final String PROBE_FAILURE = "PROBE_FAILURE";
    public static final String PROBE_UNVERIFIABLE = "PROBE_UNVERIFIABLE";
    public static final String PROBE_CANCELLED = "PROBE_CANCELLED";
    public static final String PLAYBACK_FIRST_FRAME = "PLAYBACK_FIRST_FRAME";
    public static final String PLAYBACK_STABLE = "PLAYBACK_STABLE";
    public static final String PLAYBACK_FAILURE = "PLAYBACK_FAILURE";
    public static final String PLAYBACK_START_TIMEOUT = "PLAYBACK_START_TIMEOUT";
    public static final String PLAYBACK_BUFFER_STALL = "PLAYBACK_BUFFER_STALL";

    private QualityEventStore() {
    }

    public static synchronized void record(String type, String sourceKey, String lineKey,
                                           String result, String reason, long durationMs) {
        if (type == null || type.trim().isEmpty()) return;
        try {
            List<QualityEvent> events = load();
            QualityEvent event = QualityEvent.create(type, safeKey(sourceKey), safeKey(lineKey),
                    safeToken(result), safeToken(reason), durationMs);
            events.add(event);
            if (events.size() > MAX_EVENTS) {
                events = new ArrayList<>(events.subList(events.size() - MAX_EVENTS, events.size()));
            }
            cache = events;
            DIRTY.set(true);
            scheduleWrite();
            // 只输出受限字段；不记录 URL、Cookie、请求头、搜索词或播放令牌。
            Log.i(LOG_TAG, "eventId=" + event.eventId
                    + " type=" + event.type
                    + " sourceKey=" + safeLogValue(event.sourceKey)
                    + " lineKey=" + safeLogValue(event.lineKey)
                    + " result=" + safeLogValue(event.result)
                    + " reason=" + safeLogValue(event.reason)
                    + " durationMs=" + event.durationMs
                    + " finishedAt=" + event.finishedAt
                    + " cachedCount=" + events.size());
        } catch (Throwable ignored) {
            // 质量事件是辅助统计；存储或日志异常不得影响搜索或播放。
        }
    }

    public static synchronized List<QualityEvent> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(load()));
    }

    /** 返回按事件类型聚合的成功/失败/其他样本数，不参与当前选源评分。 */
    public static synchronized Map<String, long[]> summary() {
        Map<String, long[]> result = new HashMap<>();
        for (QualityEvent event : load()) {
            if (event == null || event.type == null) continue;
            long[] counts = result.get(event.type);
            if (counts == null) {
                counts = new long[3]; // success, failure, other
                result.put(event.type, counts);
            }
            if ("SUCCESS".equals(event.result)) counts[0]++;
            else if ("FAILURE".equals(event.result)) counts[1]++;
            else counts[2]++;
        }
        return result;
    }

    /** 读取指定站点或线路的四维统计；lineKey 为空时汇总该站点及其线路事件。 */
    public static synchronized QualityStats statsFor(String sourceKey, String lineKey) {
        QualityStats stats = new QualityStats();
        if (sourceKey == null) return stats;
        for (QualityEvent event : load()) {
            if (event == null || !sourceKey.equals(event.sourceKey)) continue;
            if (lineKey != null && !lineKey.equals(event.lineKey)) continue;
            stats.add(event);
        }
        return stats;
    }

    private static synchronized List<QualityEvent> load() {
        if (cache != null) return cache;
        try {
            String json = Hawk.get(KEY, "");
            if (json != null && !json.isEmpty()) {
                List<QualityEvent> events = GSON.fromJson(json, LIST_TYPE);
                if (events != null) {
                    cache = events;
                    return cache;
                }
            }
        } catch (Throwable ignored) {
        }
        cache = new ArrayList<>();
        return cache;
    }

    private static void scheduleWrite() {
        if (!WRITE_QUEUED.compareAndSet(false, true)) return;
        WRITER.execute(() -> {
            try {
                do {
                    DIRTY.set(false);
                    String json;
                    int eventCount;
                    synchronized (QualityEventStore.class) {
                        List<QualityEvent> current = load();
                        eventCount = current.size();
                        json = GSON.toJson(current);
                    }
                    Hawk.put(KEY, json);
                    Log.i(LOG_TAG, "persisted key=" + KEY + " eventCount=" + eventCount);
                } while (DIRTY.get());
            } catch (Throwable ignored) {
                Log.w(LOG_TAG, "persistence_failed key=" + KEY);
                // Persistence is best-effort and must never block playback.
            } finally {
                WRITE_QUEUED.set(false);
                if (DIRTY.get()) scheduleWrite();
            }
        });
    }

    private static String safeKey(String value) {
        if (value == null) return null;
        String safe = value.trim();
        return safe.length() > 256 ? safe.substring(0, 256) : safe;
    }

    private static String safeLogValue(String value) {
        if (value == null) return "-";
        String safe = value.trim();
        if (safe.regionMatches(true, 0, "http://", 0, 7)
                || safe.regionMatches(true, 0, "https://", 0, 8)) {
            return "url_key_redacted";
        }
        safe = safe.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return safe.length() > 80 ? safe.substring(0, 80) : safe;
    }

    private static String safeToken(String value) {
        if (value == null) return null;
        String safe = value.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return safe.length() > 80 ? safe.substring(0, 80) : safe;
    }
}
