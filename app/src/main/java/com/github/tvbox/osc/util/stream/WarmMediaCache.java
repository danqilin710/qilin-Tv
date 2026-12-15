package com.github.tvbox.osc.util.stream;

import android.app.ActivityManager;
import android.content.Context;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Call;

import com.github.tvbox.osc.util.PlaybackPerfLog;

/**
 * 进程内探源预热媒体缓存与活跃首片流注册表。
 *
 * <p>维护三张有界结构：
 * <ol>
 *     <li>{@code warmed}：LRU 缓存（默认 8MB，低内存设备 4MB，TTL 3 分钟），保存原清单、16B AES-128 Key 与已完成首片；
 *         大于 64KB 的媒体分片设为读后即逐出，小清单与 Key 在 TTL 内保留供降级重试复用。</li>
 *     <li>{@code activeFlows}：正在下载中的活跃首片 {@link SharedSegmentStream}，关联 {@code probeGroupId} 与 OkHttp {@link Call}。</li>
 *     <li>{@code urlContexts}：LRU 缓存（上限 2048），记录清单/子分片对应的 {@code sourceKey} 与 {@code preserveTimeline}。</li>
 * </ol>
 */
public final class WarmMediaCache {

    public interface Clock {
        long nowMs();
    }

    public static final long DEFAULT_TTL_MS = 3L * 60 * 1000;
    public static final long DEFAULT_MAX_BYTES = 8L * 1024 * 1024;
    public static final long LOW_RAM_MAX_BYTES = 4L * 1024 * 1024;
    public static final int LARGE_SEGMENT_THRESHOLD = 64 * 1024;
    private static final int MAX_CONTEXT_ENTRIES = 2048;

    public static final class WarmEntry {
        public final String url;
        public final String finalUrl;
        public final String contentType;
        public final byte[] bytes;
        public final boolean keepOnRead;
        final long expireAt;

        WarmEntry(String url, String finalUrl, String contentType, byte[] bytes, boolean keepOnRead, long expireAt) {
            this.url = url;
            this.finalUrl = (finalUrl == null || finalUrl.isEmpty()) ? url : finalUrl;
            this.contentType = contentType == null ? "" : contentType;
            this.bytes = bytes;
            this.keepOnRead = keepOnRead;
            this.expireAt = expireAt;
        }
    }

    public static final class UrlContext {
        public final String sourceKey;
        public final boolean preserveTimeline;

        public UrlContext(String sourceKey, boolean preserveTimeline) {
            this.sourceKey = sourceKey;
            this.preserveTimeline = preserveTimeline;
        }
    }

    private static final class ActiveFlow {
        final String url;
        final String probeGroupId;
        final SharedSegmentStream stream;
        final Call call;
        final long createdAt;

        ActiveFlow(String url, String probeGroupId, SharedSegmentStream stream, Call call, long createdAt) {
            this.url = url;
            this.probeGroupId = probeGroupId;
            this.stream = stream;
            this.call = call;
            this.createdAt = createdAt;
        }
    }

    private static final WarmMediaCache INSTANCE = new WarmMediaCache(DEFAULT_MAX_BYTES, DEFAULT_TTL_MS, System::currentTimeMillis);

    private volatile long maxBytes;
    private final long ttlMs;
    private final Clock clock;

    private final LinkedHashMap<String, WarmEntry> warmed = new LinkedHashMap<>(32, 0.75f, true);
    private long currentBytes = 0;

    private final ConcurrentHashMap<String, ActiveFlow> activeFlows = new ConcurrentHashMap<>();

    private final LinkedHashMap<String, UrlContext> urlContexts =
            new LinkedHashMap<String, UrlContext>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, UrlContext> eldest) {
                    return size() > MAX_CONTEXT_ENTRIES;
                }
            };

    public WarmMediaCache(long maxBytes, long ttlMs, Clock clock) {
        this.maxBytes = Math.max(256 * 1024, maxBytes);
        this.ttlMs = Math.max(1000, ttlMs);
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    public static WarmMediaCache get() {
        return INSTANCE;
    }

    /** 根据设备内存配置低内存设备预算（4MB），普通设备 8MB。 */
    public static void configureMemoryBudget(Context context) {
        if (context == null) return;
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && am.isLowRamDevice()) {
                INSTANCE.setMaxBytes(LOW_RAM_MAX_BYTES);
            }
        } catch (Throwable ignored) {
        }
    }

    public synchronized void setMaxBytes(long newMaxBytes) {
        this.maxBytes = Math.max(256 * 1024, newMaxBytes);
        evictIfNeededLocked(clock.nowMs());
    }

    /** 写入预热内容（清单、Key、或已完成首片）。 */
    public synchronized void putWarmed(String url, String finalUrl, String contentType, byte[] bytes, boolean keepOnRead) {
        if (url == null || url.isEmpty() || bytes == null || bytes.length == 0) return;
        if (bytes.length > maxBytes) return;
        long now = clock.nowMs();
        WarmEntry old = warmed.remove(url);
        if (old != null) {
            currentBytes -= old.bytes.length;
        }
        WarmEntry entry = new WarmEntry(url, finalUrl, contentType, bytes, keepOnRead, now + ttlMs);
        warmed.put(url, entry);
        currentBytes += bytes.length;
        evictIfNeededLocked(now);
    }

    /**
     * 读取预热内容。
     *
     * @param evictIfLargeSegment 若为 true 且条目未标记 {@code keepOnRead} 且体积 > 64KB，读后立即逐出。
     */
    public synchronized WarmEntry getWarmed(String url, boolean evictIfLargeSegment) {
        if (url == null || url.isEmpty()) return null;
        long now = clock.nowMs();
        WarmEntry entry = warmed.get(url);
        if (entry == null) return null;
        if (entry.expireAt <= now) {
            warmed.remove(url);
            currentBytes -= entry.bytes.length;
            return null;
        }
        if (evictIfLargeSegment && !entry.keepOnRead && entry.bytes.length > LARGE_SEGMENT_THRESHOLD) {
            warmed.remove(url);
            currentBytes -= entry.bytes.length;
        }
        PlaybackPerfLog.event("warm_cache_hit", "bytes=" + entry.bytes.length);
        return entry;
    }

    public synchronized long getCurrentBytes() {
        return currentBytes;
    }

    /** 注册正在下载中的活跃首片流。 */
    public void registerShared(String url, String probeGroupId, SharedSegmentStream stream, Call call) {
        if (url == null || url.isEmpty() || stream == null) return;
        ActiveFlow flow = new ActiveFlow(url, probeGroupId, stream, call, clock.nowMs());
        ActiveFlow old = activeFlows.put(url, flow);
        PlaybackPerfLog.event("shared_stream_registered",
                "urlKey=" + PlaybackPerfLog.urlKey(url)
                        + ",finalUrlKey=" + PlaybackPerfLog.urlKey(stream.getFinalUrl())
                        + ",groupPresent=" + (probeGroupId != null && !probeGroupId.isEmpty()));
        if (old != null && old.stream != stream) {
            abortFlow(old);
        }
    }

    /** 查找正在下载中的首片共享流（TTL 内有效）。 */
    public SharedSegmentStream getShared(String url) {
        if (url == null || url.isEmpty()) return null;
        ActiveFlow flow = activeFlows.get(url);
        if (flow == null) return null;
        if (clock.nowMs() - flow.createdAt > ttlMs) {
            activeFlows.remove(url, flow);
            abortFlow(flow);
            return null;
        }
        PlaybackPerfLog.event("shared_stream_lookup",
                "urlKey=" + PlaybackPerfLog.urlKey(url)
                        + ",hit=true,readyBytes=" + flow.stream.getTotalWritten()
                        + ",readers=" + flow.stream.getActiveReaderCount()
                        + ",failed=" + flow.stream.isFailed());
        return flow.stream;
    }

    /** 活跃流结束或失败后注销。 */
    public void unregisterShared(String url, SharedSegmentStream stream) {
        if (url == null || stream == null) return;
        ActiveFlow flow = activeFlows.get(url);
        if (flow != null && flow.stream == stream) {
            activeFlows.remove(url, flow);
            PlaybackPerfLog.event("shared_stream_unregistered",
                    "urlKey=" + PlaybackPerfLog.urlKey(url)
                            + ",writtenBytes=" + stream.getTotalWritten()
                            + ",readers=" + stream.getActiveReaderCount()
                            + ",completed=" + stream.isCompleted()
                            + ",failed=" + stream.isFailed());
        }
    }

    /** 并发探源决出胜者后，立即中断同组内所有落败源的 HTTP Call 并关闭其 SharedSegmentStream。 */
    public void cancelGroupExcept(String probeGroupId, String keepSegmentUrl) {
        if (probeGroupId == null || probeGroupId.isEmpty()) return;
        for (Map.Entry<String, ActiveFlow> e : activeFlows.entrySet()) {
            ActiveFlow flow = e.getValue();
            if (flow == null || !probeGroupId.equals(flow.probeGroupId)) continue;
            if (keepSegmentUrl != null && keepSegmentUrl.equals(flow.url)) continue;
            if (activeFlows.remove(e.getKey(), flow)) {
                abortFlow(flow);
            }
        }
    }

    /** 注册 URL 上下文（sourceKey 与 preserveTimeline），供 WarmMediaDataSource 实时过滤清单。 */
    public void registerContext(String url, String sourceKey, boolean preserveTimeline) {
        if (url == null || url.isEmpty()) return;
        synchronized (urlContexts) {
            UrlContext prev = urlContexts.get(url);
            String mergedSource = (sourceKey != null && !sourceKey.isEmpty())
                    ? sourceKey
                    : (prev == null ? null : prev.sourceKey);
            boolean mergedPreserve = preserveTimeline || (prev != null && prev.preserveTimeline);
            urlContexts.put(url, new UrlContext(mergedSource, mergedPreserve));
        }
    }

    public UrlContext getContext(String url) {
        if (url == null || url.isEmpty()) return null;
        synchronized (urlContexts) {
            return urlContexts.get(url);
        }
    }

    public void clearAll() {
        synchronized (this) {
            warmed.clear();
            currentBytes = 0;
        }
        for (ActiveFlow flow : activeFlows.values()) {
            abortFlow(flow);
        }
        activeFlows.clear();
        synchronized (urlContexts) {
            urlContexts.clear();
        }
    }

    private void evictIfNeededLocked(long now) {
        Iterator<Map.Entry<String, WarmEntry>> it = warmed.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, WarmEntry> e = it.next();
            if (e.getValue().expireAt <= now) {
                currentBytes -= e.getValue().bytes.length;
                it.remove();
            }
        }
        it = warmed.entrySet().iterator();
        while (currentBytes > maxBytes && it.hasNext()) {
            Map.Entry<String, WarmEntry> eldest = it.next();
            currentBytes -= eldest.getValue().bytes.length;
            it.remove();
        }
        if (currentBytes < 0) currentBytes = 0;
    }

    private static void abortFlow(ActiveFlow flow) {
        if (flow == null) return;
        if (flow.call != null) {
            try {
                flow.call.cancel();
            } catch (Throwable ignored) {
            }
        }
        if (flow.stream != null) {
            flow.stream.abort();
        }
    }
}
