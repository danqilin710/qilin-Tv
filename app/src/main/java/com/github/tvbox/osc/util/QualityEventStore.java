package com.github.tvbox.osc.util;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.orhanobut.hawk.Hawk;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 与旧 site_quality 完全隔离的追加式质量事件存储。
 * 只使用新的 Hawk 键；不会读取、清空、迁移或覆盖 site_quality。
 */
public final class QualityEventStore {
    private static final String KEY = "qilin_quality_events_v1";
    private static final int MAX_EVENTS = 2000;
    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<QualityEvent>>() {}.getType();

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
            events.add(QualityEvent.create(type, safeKey(sourceKey), safeKey(lineKey),
                    safeToken(result), safeToken(reason), durationMs));
            if (events.size() > MAX_EVENTS) {
                events = new ArrayList<>(events.subList(events.size() - MAX_EVENTS, events.size()));
            }
            Hawk.put(KEY, GSON.toJson(events));
        } catch (Throwable ignored) {
            // 质量事件是辅助统计；存储异常不得影响搜索或播放。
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

    private static List<QualityEvent> load() {
        try {
            String json = Hawk.get(KEY, "");
            if (json != null && !json.isEmpty()) {
                List<QualityEvent> events = GSON.fromJson(json, LIST_TYPE);
                if (events != null) return events;
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<>();
    }

    private static String safeKey(String value) {
        if (value == null) return null;
        String safe = value.trim();
        return safe.length() > 256 ? safe.substring(0, 256) : safe;
    }

    private static String safeToken(String value) {
        if (value == null) return null;
        String safe = value.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return safe.length() > 80 ? safe.substring(0, 80) : safe;
    }
}
