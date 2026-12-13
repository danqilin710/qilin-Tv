package xyz.doikki.videoplayer.exo;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.PlaybackPerfLog;
import com.github.tvbox.osc.util.PlaybackObservation;
import com.github.tvbox.osc.util.PlaybackTraceLog;
import com.github.tvbox.osc.util.hls.HlsAdRules;
import com.github.tvbox.osc.util.hls.PlaylistFilter;
import com.github.tvbox.osc.util.stream.SharedSegmentStream;
import com.github.tvbox.osc.util.stream.WarmMediaCache;
import com.google.androidx.media3.exoplayer.ext.okhttp.OkHttpDataSource;
import com.orhanobut.hawk.Hawk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;

/**
 * 衔接 {@link WarmMediaCache} / {@link SharedSegmentStream} 与 Media3 ExoPlayer 的 HttpDataSource。
 *
 * <p>核心能力：
 * <ol>
 *     <li>完整请求优先零拷贝命中探源阶段预热的清单、16B AES-128 Key 与已完成首片；</li>
 *     <li>实时接管正在下载中的 {@link SharedSegmentStream} 首片流；若尚未吐出任何字节前共享流出错，自动静默回退到内部 {@link HttpDataSource}；</li>
 *     <li>对所有完整拉取的 HLS 清单（无论命中缓存还是首次拉取）透明运行 {@link PlaylistFilter} 去插播广告，并在主清单含分离音轨/字幕轨时自动传播 {@code preserveTimeline}。</li>
 * </ol>
 */
@UnstableApi
public final class WarmMediaDataSource extends BaseDataSource implements HttpDataSource {

    public interface PurifyToggle {
        boolean isEnabled();
    }

    private static final int MAX_MANIFEST_BUFFER_BYTES = 2 * 1024 * 1024;
    private static final AtomicLong REQUEST_IDS = new AtomicLong();

    private enum Mode {
        NONE,
        MEMORY,
        SHARED,
        DELEGATE
    }

    private final HttpDataSource delegate;
    private final WarmMediaCache cache;
    private final PurifyToggle purifyToggle;

    private Mode mode = Mode.NONE;
    private boolean opened = false;
    @Nullable
    private DataSpec openedSpec;
    @Nullable
    private Uri resolvedUri;
    private int responseCode = -1;
    private Map<String, List<String>> responseHeaders = Collections.emptyMap();

    // MEMORY 模式状态
    private byte[] memoryBytes;
    private int memoryPos;

    // SHARED 模式状态
    private SharedSegmentStream.Reader sharedReader;
    @Nullable
    private SharedSegmentStream sharedFlow;
    private long sharedBytesDelivered = 0;
    private long requestId;
    private long readSequence;
    private long memoryBytesDelivered = 0;
    private long delegateBytesDelivered = 0;
    private boolean sharedFallback = false;
    private long openStartedNs;
    private String requestUriHash = "";

    public WarmMediaDataSource(HttpDataSource delegate, WarmMediaCache cache, PurifyToggle purifyToggle) {
        super(/* isNetwork= */ true);
        this.delegate = delegate;
        this.cache = cache == null ? WarmMediaCache.get() : cache;
        this.purifyToggle = purifyToggle == null ? WarmMediaDataSource::defaultPurifyEnabled : purifyToggle;
    }

    private static boolean defaultPurifyEnabled() {
        try {
            return Hawk.get(HawkConfig.VIDEO_PURIFY, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Override
    public long open(DataSpec dataSpec) throws HttpDataSourceException {
        String url = dataSpec.uri != null ? dataSpec.uri.toString() : "";
        boolean isFullRequest = dataSpec.position == 0 && dataSpec.length == C.LENGTH_UNSET
                && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET;
        return openInternal(url, isFullRequest, dataSpec);
    }

    /** 供纯 JVM 单测在无 Android Uri 实现时直接验证缓存命中、共享流接管与 0 字节回退逻辑。 */
    public long openForTest(String url, boolean isFullRequest) throws HttpDataSourceException {
        return openInternal(url == null ? "" : url, isFullRequest, null);
    }

    private long openInternal(String url, boolean isFullRequest, @Nullable DataSpec dataSpec) throws HttpDataSourceException {
        this.requestId = REQUEST_IDS.incrementAndGet();
        this.openStartedNs = PlaybackTraceLog.nowNs();
        this.requestUriHash = PlaybackObservation.hashUrl(url);
        this.readSequence = 0;
        PlaybackTraceLog.event("data_open_start",
                "request=" + requestId
                        + " uriHash=" + requestUriHash
                        + " openStartedNs=" + openStartedNs
                        + " position=" + (dataSpec == null ? -1 : dataSpec.position)
                        + " length=" + (dataSpec == null ? C.LENGTH_UNSET : dataSpec.length)
                        + " method=" + (dataSpec == null ? -1 : dataSpec.httpMethod));
        this.memoryBytesDelivered = 0;
        this.delegateBytesDelivered = 0;
        this.sharedFallback = false;
        this.openedSpec = dataSpec;
        this.mode = Mode.NONE;
        this.memoryBytes = null;
        this.memoryPos = 0;
        this.sharedReader = null;
        this.sharedFlow = null;
        this.sharedBytesDelivered = 0;
        this.responseCode = -1;
        this.responseHeaders = Collections.emptyMap();

        if (com.github.tvbox.osc.util.ContentSafetyFilter.isBlockedMediaUrl(url)) {
            throw HttpDataSourceException.createForIOException(
                    new IOException("Blocked adult media host"), dataSpec, HttpDataSourceException.TYPE_OPEN);
        }
        if (isFullRequest && !url.isEmpty()) {
            // 1. 尝试命中预热缓存（清单 / Key / 已完成首片）
            WarmMediaCache.WarmEntry warmed = cache.getWarmed(url, true);
            if (warmed != null) {
                if (dataSpec != null) transferInitializing(dataSpec);
                byte[] payload = maybeFilterManifest(url, warmed.finalUrl, warmed.contentType, warmed.bytes);
                this.memoryBytes = payload;
                this.memoryPos = 0;
                this.mode = Mode.MEMORY;
                this.resolvedUri = parseUriOrFallback(warmed.finalUrl, dataSpec == null ? null : dataSpec.uri);
                this.responseCode = 200;
                this.responseHeaders = contentTypeHeader(warmed.contentType);
                this.opened = true;
                PlaybackPerfLog.event("data_source_open", "request=" + requestId + ",mode=MEMORY,origin=warm_cache,bytes=" + payload.length);
                if (dataSpec != null) transferStarted(dataSpec);
                traceOpenEnd("MEMORY", payload.length);
                return payload.length;
            }

            // 2. 尝试接管正在下载中的首片共享流
            SharedSegmentStream flow = cache.getShared(url);
            if (flow != null) {
                SharedSegmentStream.Reader reader = flow.openReader();
                if (reader != null) {
                    if (dataSpec != null) transferInitializing(dataSpec);
                    this.sharedReader = reader;
                    this.sharedFlow = flow;
                    this.mode = Mode.SHARED;
                    this.resolvedUri = parseUriOrFallback(flow.getFinalUrl(), dataSpec == null ? null : dataSpec.uri);
                    this.responseCode = 200;
                    this.responseHeaders = contentTypeHeader(flow.getContentType());
                    this.opened = true;
                    PlaybackPerfLog.event("data_source_open", "request=" + requestId + ",mode=SHARED,readyBytes=" + flow.getTotalWritten()
                            + ",flowId=" + flow.getFlowId()
                            + ",groupId=" + (flow.getProbeGroupId() == null ? "-" : flow.getProbeGroupId())
                            + ",uriHash=" + requestUriHash);
                    if (dataSpec != null) transferStarted(dataSpec);
                    long sharedLength = flow.getContentLength() > 0 ? flow.getContentLength() : C.LENGTH_UNSET;
                    traceOpenEnd("SHARED", sharedLength);
                    return sharedLength;
                }
            }
        }

        // 3. 未命中或 Range 请求：走底层 OkHttpDataSource
        long delegateLen = openDelegate(dataSpec);
        traceOpenEnd("DELEGATE", delegateLen);
        PlaybackPerfLog.event("data_source_open", "request=" + requestId + ",mode=DELEGATE,origin=network");
        String redirectedUrl = delegate.getUri() != null ? delegate.getUri().toString() : null;
        if (isFullRequest && purifyToggle.isEnabled()
                && looksLikeManifestRequest(url, redirectedUrl, delegate.getResponseHeaders())
                && (delegateLen == C.LENGTH_UNSET || delegateLen <= MAX_MANIFEST_BUFFER_BYTES)) {
            try {
                byte[] raw = readAllFromDelegate(MAX_MANIFEST_BUFFER_BYTES);
                Uri finalUri = delegate.getUri();
                String finalUrl = finalUri != null ? finalUri.toString() : url;
                String contentType = firstHeader(delegate.getResponseHeaders(), "Content-Type");
                int code = delegate.getResponseCode();
                Map<String, List<String>> hdrs = delegate.getResponseHeaders();
                safeCloseDelegate();

                byte[] processed = maybeFilterManifest(url, finalUrl, contentType, raw);
                this.memoryBytes = processed;
                this.memoryPos = 0;
                this.mode = Mode.MEMORY;
                PlaybackPerfLog.event("data_source_mode", "request=" + requestId + ",mode=MEMORY,origin=manifest_buffer,bytes=" + processed.length);
                PlaybackTraceLog.event("data_open_mode_change",
                        "request=" + requestId + " uriHash=" + requestUriHash
                                + " from=DELEGATE to=MEMORY bytes=" + processed.length);
                this.resolvedUri = finalUri != null ? finalUri : (dataSpec == null ? null : dataSpec.uri);
                this.responseCode = code;
                this.responseHeaders = hdrs;
                return processed.length;
            } catch (IOException e) {
                safeCloseDelegate();
                throw HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSourceException.TYPE_OPEN);
            }
        }
        return delegateLen;
    }

    private void traceOpenEnd(String finalMode, long expectedBytes) {
        PlaybackTraceLog.event("data_open_end",
                "request=" + requestId
                        + " uriHash=" + requestUriHash
                        + " mode=" + finalMode
                        + " responseCode=" + responseCode
                        + " expectedBytes=" + expectedBytes
                        + " openElapsedNs=" + Math.max(0L, PlaybackTraceLog.nowNs() - openStartedNs));
    }

    private long openDelegate(@Nullable DataSpec dataSpec) throws HttpDataSourceException {
        if (dataSpec != null) transferInitializing(dataSpec);
        long len = delegate.open(dataSpec);
        this.mode = Mode.DELEGATE;
        this.resolvedUri = delegate.getUri() != null ? delegate.getUri() : (dataSpec == null ? null : dataSpec.uri);
        this.responseCode = delegate.getResponseCode();
        this.responseHeaders = delegate.getResponseHeaders();
        this.opened = true;
        if (dataSpec != null) transferStarted(dataSpec);
        return len;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws HttpDataSourceException {
        long startedNs = PlaybackTraceLog.nowNs();
        long sequence = ++readSequence;
        int result = Integer.MIN_VALUE;
        String error = "";
        try {
            result = readInternal(buffer, offset, length);
            return result;
        } catch (HttpDataSourceException e) {
            error = e.getCause() == null ? e.getClass().getSimpleName()
                    : e.getCause().getClass().getSimpleName();
            throw e;
        } catch (RuntimeException e) {
            error = e.getClass().getSimpleName();
            throw e;
        } finally {
            long elapsedNs = Math.max(0L, PlaybackTraceLog.nowNs() - startedNs);
            PlaybackTraceLog.event("data_read",
                    "request=" + requestId
                            + " seq=" + sequence
                            + " mode=" + mode
                            + " flowId=" + (sharedFlow == null ? "-" : sharedFlow.getFlowId())
                            + " groupId=" + (sharedFlow == null || sharedFlow.getProbeGroupId() == null ? "-" : sharedFlow.getProbeGroupId())
                            + " requested=" + length
                            + " returned=" + result
                            + " elapsedNs=" + elapsedNs
                            + " error=" + (error.isEmpty() ? "none" : error));
        }
    }

    private int readInternal(byte[] buffer, int offset, int length) throws HttpDataSourceException {
        if (length == 0) return 0;
        if (mode == Mode.MEMORY) {
            if (memoryBytes == null || memoryPos >= memoryBytes.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int toCopy = Math.min(length, memoryBytes.length - memoryPos);
            System.arraycopy(memoryBytes, memoryPos, buffer, offset, toCopy);
            memoryPos += toCopy;
            memoryBytesDelivered += toCopy;
            bytesTransferred(toCopy);
            return toCopy;
        }

        if (mode == Mode.SHARED) {
            try {
                int n = sharedReader.read(buffer, offset, length);
                if (n < 0) {
                    return C.RESULT_END_OF_INPUT;
                }
                sharedBytesDelivered += n;
                bytesTransferred(n);
                return n;
            } catch (IOException e) {
                // 尚未向播放器吐出任何字节时，静默回退到内部 delegate 重拉，零感知兜底
                if (sharedBytesDelivered == 0) {
                    sharedFallback = true;
                    PlaybackPerfLog.event("shared_fallback", "request=" + requestId + ",reason=" + e.getClass().getSimpleName() + ",sharedBytes=0");
                    closeSharedReaderQuietly();
                    delegate.open(openedSpec);
                    this.mode = Mode.DELEGATE;
                    PlaybackPerfLog.event("data_source_mode", "request=" + requestId + ",mode=DELEGATE,origin=shared_fallback");
                    this.resolvedUri = delegate.getUri() != null ? delegate.getUri() : (openedSpec == null ? null : openedSpec.uri);
                    this.responseCode = delegate.getResponseCode();
                    this.responseHeaders = delegate.getResponseHeaders();
                    int n = delegate.read(buffer, offset, length);
                    if (n > 0) {
                        delegateBytesDelivered += n;
                        bytesTransferred(n);
                    }
                    return n;
                }
                throw HttpDataSourceException.createForIOException(e, openedSpec, HttpDataSourceException.TYPE_READ);
            }
        }

        if (mode == Mode.DELEGATE) {
            int n = delegate.read(buffer, offset, length);
            if (n > 0) {
                delegateBytesDelivered += n;
                bytesTransferred(n);
            }
            return n;
        }

        return C.RESULT_END_OF_INPUT;
    }

    @Override
    public void close() throws HttpDataSourceException {
        try {
            closeSharedReaderQuietly();
            if (mode == Mode.DELEGATE) {
                delegate.close();
            }
        } finally {
            PlaybackTraceLog.event("data_close",
                    "request=" + requestId
                            + " uriHash=" + requestUriHash
                            + " finalMode=" + mode
                            + " flowId=" + (sharedFlow == null ? "-" : sharedFlow.getFlowId())
                            + " groupId=" + (sharedFlow == null || sharedFlow.getProbeGroupId() == null ? "-" : sharedFlow.getProbeGroupId())
                            + " responseCode=" + responseCode
                            + " memoryBytes=" + memoryBytesDelivered
                            + " sharedBytes=" + sharedBytesDelivered
                            + " delegateBytes=" + delegateBytesDelivered
                            + " sharedFallback=" + sharedFallback);
            PlaybackPerfLog.event("data_source_close", "request=" + requestId
                    + ",finalMode=" + mode
                    + ",memoryBytes=" + memoryBytesDelivered
                    + ",sharedBytes=" + sharedBytesDelivered
                    + ",delegateBytes=" + delegateBytesDelivered
                    + ",deliveredBytes=" + (memoryBytesDelivered + sharedBytesDelivered + delegateBytesDelivered)
                    + ",sharedFallback=" + sharedFallback);
            memoryBytes = null;
            sharedFlow = null;
            mode = Mode.NONE;
            if (opened) {
                opened = false;
                if (openedSpec != null) transferEnded();
            }
        }
    }

    @Override
    @Nullable
    public Uri getUri() {
        return resolvedUri;
    }

    @Override
    public int getResponseCode() {
        return responseCode;
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return responseHeaders;
    }

    @Override
    public void setRequestProperty(String name, String value) {
        delegate.setRequestProperty(name, value);
    }

    @Override
    public void clearRequestProperty(String name) {
        delegate.clearRequestProperty(name);
    }

    @Override
    public void clearAllRequestProperties() {
        delegate.clearAllRequestProperties();
    }

    private byte[] maybeFilterManifest(String reqUrl, String finalUrl, String contentType, byte[] raw) {
        if (raw == null || raw.length == 0 || !purifyToggle.isEnabled()) return raw;
        if (!looksLikeManifestBytes(reqUrl, contentType, raw)) return raw;

        String text = new String(raw, StandardCharsets.UTF_8);
        String trimmed = text.startsWith("\uFEFF") ? text.substring(1).trim() : text.trim();
        if (!trimmed.startsWith("#EXTM3U")) return raw;

        String base = (finalUrl != null && !finalUrl.isEmpty()) ? finalUrl : reqUrl;
        WarmMediaCache.UrlContext ctx = cache.getContext(reqUrl);
        if (ctx == null && finalUrl != null && !finalUrl.equals(reqUrl)) {
            ctx = cache.getContext(finalUrl);
        }
        String sourceKey = ctx == null ? null : ctx.sourceKey;
        boolean preserveTimeline = ctx != null && ctx.preserveTimeline;

        // 若是主清单，检查是否有分离音轨/字幕轨，并把上下文传播到全部子清单 URI
        if (trimmed.contains("#EXT-X-STREAM-INF:")) {
            boolean syncTracks = preserveTimeline || PlaylistFilter.hasSynchronizedTracks(trimmed);
            propagateMasterContext(trimmed, base, sourceKey, syncTracks);
            return raw;
        }

        HlsAdRules.SiteRule rule = HlsAdRules.matchRule(sourceKey, base);
        List<String> hostRegex = HlsAdRules.getHostRegexRules(base);
        PlaylistFilter.FilterResult filtered = PlaylistFilter.filterPlaylist(
                trimmed, base, rule, hostRegex, preserveTimeline);
        if (!filtered.modified) {
            return raw;
        }
        try {
            LOG.i("WarmMediaDataSource filtered " + filtered.removedSegments + " ad segs ("
                    + String.format(Locale.ROOT, "%.1fs", filtered.removedSeconds)
                    + ") evidence=" + filtered.evidence);
        } catch (Throwable ignored) {
        }
        String abs = PlaylistFilter.absolutizePlaylist(filtered.text, base);
        return abs.getBytes(StandardCharsets.UTF_8);
    }

    private void propagateMasterContext(String masterText, String baseUrl, String sourceKey, boolean preserveTimeline) {
        if ((sourceKey == null || sourceKey.isEmpty()) && !preserveTimeline) return;
        String[] lines = masterText.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String resolved = resolveUrl(baseUrl, line);
            if (!resolved.isEmpty()) {
                cache.registerContext(resolved, sourceKey, preserveTimeline);
            }
        }
    }

    private byte[] readAllFromDelegate(int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        int total = 0;
        while (true) {
            int n = delegate.read(buf, 0, buf.length);
            if (n == C.RESULT_END_OF_INPUT || n < 0) break;
            if (total + n > maxBytes) {
                throw new IOException("manifest too large: > " + maxBytes);
            }
            bos.write(buf, 0, n);
            total += n;
        }
        return bos.toByteArray();
    }

    private void closeSharedReaderQuietly() {
        if (sharedReader != null) {
            try {
                sharedReader.close();
            } catch (Throwable ignored) {
            }
            sharedReader = null;
        }
    }

    private void safeCloseDelegate() {
        try {
            delegate.close();
        } catch (Throwable ignored) {
        }
    }

    private static boolean looksLikeManifestRequest(String url, @Nullable String finalUrl, Map<String, List<String>> headers) {
        if (hasM3uExtension(url) || hasM3uExtension(finalUrl)) return true;
        String ct = firstHeader(headers, "Content-Type").toLowerCase(Locale.ROOT);
        return ct.contains("mpegurl");
    }

    private static boolean hasM3uExtension(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains(".m3u8") || lower.contains(".m3u");
    }

    private static boolean looksLikeManifestBytes(String url, String contentType, byte[] bytes) {
        if (url != null) {
            String lower = url.toLowerCase(Locale.ROOT);
            if (lower.contains(".m3u8") || lower.contains(".m3u")) return true;
        }
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("mpegurl")) {
            return true;
        }
        if (bytes.length >= 7) {
            int start = (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                    && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) ? 3 : 0;
            if (bytes.length - start >= 7) {
                String head = new String(bytes, start, 7, StandardCharsets.UTF_8);
                return "#EXTM3U".equals(head);
            }
        }
        return false;
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) return "";
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)
                    && e.getValue() != null && !e.getValue().isEmpty()) {
                return e.getValue().get(0);
            }
        }
        return "";
    }

    private static Map<String, List<String>> contentTypeHeader(String ct) {
        if (ct == null || ct.isEmpty()) return Collections.emptyMap();
        Map<String, List<String>> map = new HashMap<>(1);
        map.put("Content-Type", Collections.singletonList(ct));
        return map;
    }

    private static Uri parseUriOrFallback(String url, Uri fallback) {
        if (url == null || url.isEmpty()) return fallback;
        try {
            Uri parsed = Uri.parse(url);
            return parsed != null ? parsed : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String resolveUrl(String baseUrl, String target) {
        if (target == null || target.isEmpty()) return "";
        if (target.startsWith("http://") || target.startsWith("https://")) return target;
        if (baseUrl == null || baseUrl.isEmpty()) return target;
        try {
            return URI.create(baseUrl).resolve(target).toString();
        } catch (Throwable ignored) {
            return target;
        }
    }

    public static final class Factory implements HttpDataSource.Factory {
        private final OkHttpDataSource.Factory delegateFactory;
        private final WarmMediaCache cache;
        @Nullable
        private TransferListener transferListener;

        public Factory(Call.Factory callFactory) {
            this(callFactory, WarmMediaCache.get());
        }

        public Factory(Call.Factory callFactory, WarmMediaCache cache) {
            this.delegateFactory = new OkHttpDataSource.Factory(callFactory);
            this.cache = cache == null ? WarmMediaCache.get() : cache;
        }

        public Factory setUserAgent(@Nullable String userAgent) {
            delegateFactory.setUserAgent(userAgent);
            return this;
        }

        @Override
        public Factory setDefaultRequestProperties(Map<String, String> defaultRequestProperties) {
            delegateFactory.setDefaultRequestProperties(defaultRequestProperties);
            return this;
        }

        public Factory setTransferListener(@Nullable TransferListener listener) {
            this.transferListener = listener;
            return this;
        }

        @Override
        public WarmMediaDataSource createDataSource() {
            WarmMediaDataSource ds = new WarmMediaDataSource(delegateFactory.createDataSource(), cache, null);
            if (transferListener != null) {
                ds.addTransferListener(transferListener);
            }
            return ds;
        }
    }
}
