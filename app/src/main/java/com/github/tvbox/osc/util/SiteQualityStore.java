package com.github.tvbox.osc.util;

import com.github.tvbox.osc.util.media.VideoQuality;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本机站点 / 线路播放质量统计与分级熔断记录，只保存在本机 Hawk（键 site_quality），不上传。
 *
 * <p>键：站点用 sourceKey，线路用 sourceKey + "|" + 线路名。
 * 区分「搜索短冷却」（3..5 次 5 分钟，≥6 次 30 分钟）与「播放/探流阶梯冷却」（3 次 30 分钟，4..5 次 3 小时，≥6 次 12 小时），
 * 记录实测 hd/sd 画质分（±0.05 温和修正）以及单作品会话级临时靠后（10 分钟）。
 */
public final class SiteQualityStore {

    private static final String KEY = "site_quality";
    private static final int MAX_ENTRIES = 400;

    /** 连续失败达到此次数后触发短期熔断 */
    public static final int CIRCUIT_FAIL_THRESHOLD = 3;
    /** 播放/探流首档冷却时长：30 分钟（兼作向后兼容常量） */
    public static final long PLAY_COOLDOWN_STEP1_MS = 30L * 60 * 1000;
    public static final long PLAY_COOLDOWN_STEP2_MS = 3L * 60 * 60 * 1000;
    public static final long PLAY_COOLDOWN_STEP3_MS = 12L * 60 * 60 * 1000;
    public static final long CIRCUIT_COOLDOWN_MS = PLAY_COOLDOWN_STEP1_MS;

    /** 搜索连续失败短冷却：5 分钟 / 30 分钟 */
    public static final long SEARCH_COOLDOWN_STEP1_MS = 5L * 60 * 1000;
    public static final long SEARCH_COOLDOWN_STEP2_MS = 30L * 60 * 1000;

    /** 单作品临时靠后时长：10 分钟 */
    public static final long SETBACK_TTL_MS = 10L * 60 * 1000;

    static final class Stat {
        double s;             // 成功次数（已衰减）
        double f;             // 失败次数（已衰减）
        double ms;            // 起播/探测耗时的指数平均
        long t;               // 最近一次记录时间
        int cf;               // 播放/探流连续失败次数
        long coolUntil;       // 播放/探流熔断截止时间戳（毫秒）
        int sf;               // 搜索连续失败次数
        long searchCoolUntil; // 搜索短冷却截止时间戳（毫秒）
        int hd;               // 实测高清 (>=720P) 次数
        int sd;               // 实测低清 (SD_LOW) 次数
    }

    private static Map<String, Stat> cache;
    /** 会话内存态：workKey#sourceKey -> expireAtMs */
    private static final ConcurrentHashMap<String, Long> WORK_SETBACKS = new ConcurrentHashMap<>();

    private SiteQualityStore() {
    }

    public static String lineKey(String sourceKey, String flag) {
        return sourceKey + "|" + flag;
    }

    public static synchronized double score(String key) {
        Stat st = load().get(key);
        return scoreOf(st, System.currentTimeMillis());
    }

    static double scoreOf(Stat st, long nowMs) {
        if (st == null) return SourceRanker.unknownScore();
        double k = SourceRanker.decay(nowMs - st.t);
        double base = SourceRanker.qualityScore(st.s * k, st.f * k, st.ms);
        double qualityAdj = qualityAdjustment(st);
        double adjusted = Math.max(0.01, base + qualityAdj);
        if (isCircuitOpen(st, nowMs)) {
            return adjusted * 0.25;
        }
        if (isSearchCircuitOpen(st, nowMs)) {
            return adjusted * 0.60;
        }
        return adjusted;
    }

    static double qualityAdjustment(Stat st) {
        if (st == null) return 0.0;
        int total = st.hd + st.sd;
        if (total <= 0) return 0.0;
        return ((st.hd - st.sd) / (double) (total + 4)) * 0.05;
    }

    /** 站点或线路当前是否处于播放/探流熔断冷却期内 */
    public static synchronized boolean isCircuitOpen(String key) {
        if (key == null) return false;
        Stat st = load().get(key);
        return isCircuitOpen(st, System.currentTimeMillis());
    }

    static boolean isCircuitOpen(Stat st, long nowMs) {
        return st != null && st.coolUntil > nowMs;
    }

    /** 站点当前是否处于搜索短冷却或播放熔断期内 */
    public static synchronized boolean isSearchCircuitOpen(String key) {
        if (key == null) return false;
        Stat st = load().get(key);
        long now = System.currentTimeMillis();
        return isCircuitOpen(st, now) || isSearchCircuitOpen(st, now);
    }

    static boolean isSearchCircuitOpen(Stat st, long nowMs) {
        return st != null && st.searchCoolUntil > nowMs;
    }

    public static SourceRanker.Quality quality() {
        return new SourceRanker.Quality() {
            @Override
            public double score(String key) {
                return SiteQualityStore.score(key);
            }
        };
    }

    public static synchronized void recordSuccess(String key, long firstFrameMs) {
        if (key == null) return;
        Stat st = touch(key);
        applySuccess(st, 1.0, firstFrameMs);
        save();
    }

    public static synchronized void recordFailure(String key) {
        if (key == null) return;
        Stat st = touch(key);
        applyFailure(st, 1.0, System.currentTimeMillis());
        save();
    }

    /** 搜索/详情请求失败：记录搜索连败并施加温和短冷却（5m / 30m），不触发播放长熔断。 */
    public static synchronized void recordSearchFailure(String key) {
        if (key == null) return;
        Stat st = touch(key);
        applySearchFailure(st, System.currentTimeMillis());
        save();
    }

    /** 搜索成功：立即清零搜索连败与短冷却。 */
    public static synchronized void recordSearchSuccess(String key) {
        if (key == null) return;
        Stat st = load().get(key);
        if (st == null) return;
        if (st.sf != 0 || st.searchCoolUntil != 0) {
            st.sf = 0;
            st.searchCoolUntil = 0;
            save();
        }
    }

    /** 主动探测成功：清除熔断并轻量加分 */
    public static synchronized void recordProbeSuccess(String key, long latencyMs) {
        recordProbeSuccess(key, latencyMs, null);
    }

    /** 主动探测成功（带实测画质）：清除熔断、轻量加分并累计 hd/sd 画质统计。 */
    public static synchronized void recordProbeSuccess(String key, long latencyMs, VideoQuality quality) {
        if (key == null) return;
        Stat st = touch(key);
        applySuccess(st, 0.5, latencyMs);
        applyQuality(st, quality);
        QualityEventStore.record(QualityEventStore.PROBE_SUCCESS,
                key.contains("|") ? key.substring(0, key.indexOf('|')) : key,
                key.contains("|") ? key : null, "SUCCESS", "probe_playable", latencyMs);
        save();
    }

    /** 主动探测失败：推进连续失败计数，达到阈值触发阶梯冷却 */
    public static synchronized void recordProbeFailure(String key) {
        if (key == null) return;
        Stat st = touch(key);
        applyFailure(st, 0.5, System.currentTimeMillis());
        QualityEventStore.record(QualityEventStore.PROBE_FAILURE,
                key.contains("|") ? key.substring(0, key.indexOf('|')) : key,
                key.contains("|") ? key : null, "FAILURE", "probe_failed", 0);
        save();
    }

    /** 单作品会话内临时靠后（10 分钟），避免单部片的慢源反复抢跑。 */
    public static void setBack(String workTitle, String sourceKey) {
        if (workTitle == null || sourceKey == null) return;
        String k = setbackKey(workTitle, sourceKey);
        if (!k.isEmpty()) {
            WORK_SETBACKS.put(k, System.currentTimeMillis() + SETBACK_TTL_MS);
        }
    }

    public static boolean isSetBack(String workTitle, String sourceKey) {
        if (workTitle == null || sourceKey == null) return false;
        String k = setbackKey(workTitle, sourceKey);
        if (k.isEmpty()) return false;
        Long expireAt = WORK_SETBACKS.get(k);
        if (expireAt == null) return false;
        if (expireAt <= System.currentTimeMillis()) {
            WORK_SETBACKS.remove(k);
            return false;
        }
        return true;
    }

    private static String setbackKey(String workTitle, String sourceKey) {
        String wk = EpisodeMatcher.titleKey(workTitle).canonicalKey();
        if (wk.isEmpty() || sourceKey.trim().isEmpty()) return "";
        return wk + "#" + sourceKey.trim();
    }

    static void applySuccess(Stat st, double weight, long latencyMs) {
        st.s += weight;
        st.cf = 0;
        st.coolUntil = 0;
        st.sf = 0;
        st.searchCoolUntil = 0;
        if (latencyMs > 0) {
            st.ms = st.ms <= 0 ? latencyMs : st.ms * 0.7 + latencyMs * 0.3;
        }
    }

    static void applyQuality(Stat st, VideoQuality quality) {
        if (st == null || quality == null || !quality.isKnown()) return;
        if (quality.isHighDefinition()) {
            st.hd += 1;
        } else if (quality.isLowDefinition()) {
            st.sd += 1;
        }
    }

    static void applyFailure(Stat st, double weight, long nowMs) {
        st.f += weight;
        st.cf += 1;
        if (st.cf >= 6) {
            st.coolUntil = nowMs + PLAY_COOLDOWN_STEP3_MS;
        } else if (st.cf >= 4) {
            st.coolUntil = nowMs + PLAY_COOLDOWN_STEP2_MS;
        } else if (st.cf >= CIRCUIT_FAIL_THRESHOLD) {
            st.coolUntil = nowMs + PLAY_COOLDOWN_STEP1_MS;
        }
    }

    static void applySearchFailure(Stat st, long nowMs) {
        st.sf += 1;
        if (st.sf >= 6) {
            st.searchCoolUntil = nowMs + SEARCH_COOLDOWN_STEP2_MS;
        } else if (st.sf >= CIRCUIT_FAIL_THRESHOLD) {
            st.searchCoolUntil = nowMs + SEARCH_COOLDOWN_STEP1_MS;
        }
    }

    private static Stat touch(String key) {
        Map<String, Stat> map = load();
        Stat st = map.get(key);
        long now = System.currentTimeMillis();
        if (st == null) {
            st = new Stat();
            map.put(key, st);
        } else {
            double k = SourceRanker.decay(now - st.t);
            st.s *= k;
            st.f *= k;
        }
        st.t = now;
        return st;
    }

    private static Map<String, Stat> load() {
        if (cache != null) return cache;
        Map<String, Stat> map = null;
        try {
            String json = Hawk.get(KEY, "");
            if (json != null && !json.isEmpty()) {
                map = new Gson().fromJson(json, new TypeToken<HashMap<String, Stat>>() {
                }.getType());
            }
        } catch (Throwable ignored) {
            // 数据损坏时从头统计
        }
        cache = map == null ? new HashMap<String, Stat>() : map;
        return cache;
    }

    private static void save() {
        Map<String, Stat> map = load();
        if (map.size() > MAX_ENTRIES) {
            List<Map.Entry<String, Stat>> entries = new ArrayList<>(map.entrySet());
            Collections.sort(entries, new Comparator<Map.Entry<String, Stat>>() {
                @Override
                public int compare(Map.Entry<String, Stat> a, Map.Entry<String, Stat> b) {
                    return Long.compare(a.getValue().t, b.getValue().t);
                }
            });
            for (int i = 0; i < map.size() - MAX_ENTRIES && i < entries.size(); i++) {
                map.remove(entries.get(i).getKey());
            }
        }
        try {
            Hawk.put(KEY, new Gson().toJson(map));
        } catch (Throwable ignored) {
        }
    }
}
