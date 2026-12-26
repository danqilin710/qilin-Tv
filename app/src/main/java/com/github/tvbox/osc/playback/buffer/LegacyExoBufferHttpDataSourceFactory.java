package com.github.tvbox.osc.playback.buffer;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import com.github.tvbox.osc.BuildConfig;
import com.github.tvbox.osc.util.PlaybackPerfLog;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.VodRepresentationIdentity;
import com.qilin.playback.engine.vod.VodUpstreamFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;

/**
 * Adapts the shared BufferRepository upstream to the existing Doikki/Media3
 * HttpDataSource contract. The existing WarmMediaDataSource remains in front
 * of this adapter, so playlist filtering and first-segment warm handoff are
 * preserved while every subsequent HTTP media request can use the shared buffer.
 */
public final class LegacyExoBufferHttpDataSourceFactory implements HttpDataSource.Factory {
    private final BufferUpstreamDataSourceFactory bufferFactory;
    private final HttpDataSource.Factory fallbackFactory;
    private final String rootUrl;
    private final String sourceId;
    private final String sessionId;
    private final String contentId;
    @Nullable private final VodRepresentationIdentity handoffIdentity;
    private final Map<String, String> defaultProperties = new LinkedHashMap<>();

    public LegacyExoBufferHttpDataSourceFactory(
            BufferUpstreamDataSourceFactory bufferFactory,
            HttpDataSource.Factory fallbackFactory,
            String rootUrl,
            @Nullable String sourceId,
            String sessionId) {
        this(bufferFactory, fallbackFactory, rootUrl, sourceId, sessionId, null);
    }

    /** Optional Engine identity enables safe cross-owner reuse after a clean handoff. */
    public LegacyExoBufferHttpDataSourceFactory(
            BufferUpstreamDataSourceFactory bufferFactory,
            HttpDataSource.Factory fallbackFactory,
            String rootUrl,
            @Nullable String sourceId,
            String sessionId,
            @Nullable VodRepresentationIdentity handoffIdentity) {
        if (bufferFactory == null || fallbackFactory == null
                || rootUrl == null || rootUrl.trim().isEmpty()
                || sessionId == null || sessionId.trim().isEmpty()) {
            throw new IllegalArgumentException("bufferFactory/fallbackFactory/rootUrl/sessionId required");
        }
        this.bufferFactory = bufferFactory;
        this.fallbackFactory = fallbackFactory;
        this.rootUrl = rootUrl;
        this.sourceId = sourceId == null || sourceId.trim().isEmpty() ? "unknown" : sourceId.trim();
        this.sessionId = sessionId;
        this.contentId = digest(rootUrl);
        this.handoffIdentity = handoffIdentity;
    }

    @Override
    public synchronized LegacyExoBufferHttpDataSourceFactory setDefaultRequestProperties(
            Map<String, String> properties) {
        defaultProperties.clear();
        if (properties != null) defaultProperties.putAll(properties);
        fallbackFactory.setDefaultRequestProperties(defaultProperties);
        return this;
    }

    @Override
    public synchronized HttpDataSource createDataSource() {
        return new Source(new LinkedHashMap<>(defaultProperties));
    }

    private final class Source implements HttpDataSource {
        private final Map<String, String> defaults;
        private final Map<String, String> requestProperties = new LinkedHashMap<>();
        private final List<TransferListener> listeners = new ArrayList<>();
        @Nullable private HttpDataSource active;
        private boolean opened;
        private boolean closed;
        @Nullable private DataSpec openedSpec;

        Source(Map<String, String> defaults) {
            this.defaults = defaults;
        }

        @Override
        public long open(DataSpec dataSpec) throws HttpDataSourceException {
            if (opened || closed) throw new HttpDataSourceException(
                    "DataSource cannot be reopened", dataSpec, HttpDataSourceException.TYPE_OPEN);
            opened = true;
            openedSpec = dataSpec;
            boolean bufferable = dataSpec != null
                    && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET
                    && isHttp(dataSpec.uri);
            HttpDataSource selected;
            Map<String, String> directFallbackHeaders = null;
            if (bufferable) {
                Map<String, String> headers = mergedHeaders(defaults, requestProperties,
                        dataSpec.httpRequestHeaders);
                URI rootUri = safeHttpUri(rootUrl, dataSpec.uri.toString());
                String requestVariantId = digest(
                        rootUrl + "|" + sourceId + "|" + headerFingerprint(headers));
                if (BuildConfig.DEBUG) {
                    PlaybackPerfLog.event("vod_request_fingerprint",
                            "root_uri_fp=" + digest(rootUrl)
                                    + " data_uri_fp=" + digest(dataSpec.uri.toString())
                                    + " source_fp=" + digest(sourceId)
                                    + " session_fp=" + digest(sessionId)
                                    + " identity_fp=" + requestVariantId
                                    + " headers_fp=" + headerFingerprint(headers)
                                    + " header_count=" + headers.size()
                                    + " has_user_agent=" + hasHeader(headers, "User-Agent")
                                    + " has_referer=" + hasHeader(headers, "Referer")
                                    + " has_origin=" + hasHeader(headers, "Origin")
                                    + " has_cookie=" + hasHeader(headers, "Cookie")
                                    + " has_authorization=" + hasHeader(headers, "Authorization"));
                }
                VodRequest request = VodRequest.builder(
                                "qilintv-legacy-exo-v1",
                                contentId,
                                sourceId,
                                requestVariantId,
                                rootUri)
                        .range(dataSpec.position, dataSpec.length)
                        .headers(headers)
                        .build();
                if (handoffIdentity != null) {
                    try {
                        request = handoffIdentity.applyTo(request);
                        if (BuildConfig.DEBUG) {
                            PlaybackPerfLog.event("vod_handoff_identity",
                                    "status=applied persistentReuse="
                                            + request.allowsPersistentCacheReuse());
                        }
                    } catch (IllegalArgumentException | IllegalStateException mismatch) {
                        // A changed URL/header identity or unresolved freshness must not
                        // inherit the Engine generation. Keep the Legacy request session-scoped.
                        if (BuildConfig.DEBUG) {
                            PlaybackPerfLog.event("vod_handoff_identity",
                                    "status=not_applied reason=identity_not_compatible");
                        }
                    }
                }
                directFallbackHeaders = request.headers();
                DataSource created = bufferFactory.createSessionDataSource(
                        request, VodUpstreamFactory.Purpose.FOREGROUND, sessionId);
                if (!(created instanceof HttpDataSource)) {
                    throw new HttpDataSourceException(
                            "Shared buffer adapter did not create an HTTP DataSource",
                            dataSpec, HttpDataSourceException.TYPE_OPEN);
                }
                selected = (HttpDataSource) created;
            } else {
                selected = fallbackFactory.createDataSource();
                for (Map.Entry<String, String> header : requestProperties.entrySet()) {
                    selected.setRequestProperty(header.getKey(), header.getValue());
                }
            }
            active = selected;
            for (TransferListener listener : listeners) selected.addTransferListener(listener);
            if (BuildConfig.DEBUG) {
                PlaybackPerfLog.event("legacy_http_open",
                        "mode=" + (bufferable ? "shared_buffer" : "direct")
                                + " method=" + dataSpec.httpMethod
                                + " position=" + dataSpec.position
                                + " length=" + dataSpec.length
                                + " uri_fp=" + digest(dataSpec.uri.toString()));
            }
            try {
                return selected.open(dataSpec);
            } catch (HttpDataSourceException failure) {
                if (BuildConfig.DEBUG) {
                    PlaybackPerfLog.event("legacy_http_open_failure",
                            "mode=" + (bufferable ? "shared_buffer" : "direct")
                                    + " exception=" + failure.getClass().getSimpleName()
                                    + " uri_fp=" + digest(dataSpec.uri.toString())
                                    + " position=" + dataSpec.position
                                    + " length=" + dataSpec.length);
                }
                try { selected.close(); } catch (Throwable ignored) { }
                active = null;
                // Media3's HttpDataSourceException is a subclass of IOException.
                // BufferDataSource may wrap producer rejection in this more
                // specific type, so handle it before the generic IO branch.
                if (bufferable && isCancellationFailure(failure)) {
                    if (BuildConfig.DEBUG) {
                        PlaybackPerfLog.event("legacy_http_fallback_skipped",
                                "reason=interrupted_or_cancelled uri_fp=" + digest(dataSpec.uri.toString()));
                    }
                    throw failure;
                }
                if (bufferable) {
                    // Cancellation is not an upstream failure: retrying on this interrupted
                    // loader thread can create a second request after Media3 has abandoned it.
                    return openDirectFallback(dataSpec, directFallbackHeaders,
                            isProducerRejected(failure) ? "producer_rejected" : "shared_open_failed");
                }
                throw failure;
            } catch (IOException failure) {
                try { selected.close(); } catch (Throwable ignored) { }
                active = null;
                if (bufferable && isCancellationFailure(failure)) {
                    if (BuildConfig.DEBUG) {
                        PlaybackPerfLog.event("legacy_http_fallback_skipped",
                                "reason=interrupted_or_cancelled uri_fp=" + digest(dataSpec.uri.toString()));
                    }
                    throw HttpDataSourceException.createForIOException(
                            failure, dataSpec, HttpDataSourceException.TYPE_OPEN);
                }
                if (bufferable) {
                    return openDirectFallback(dataSpec, directFallbackHeaders,
                            isProducerRejected(failure) ? "producer_rejected" : "shared_open_failed");
                }
                throw HttpDataSourceException.createForIOException(
                        failure, dataSpec, HttpDataSourceException.TYPE_OPEN);
            }
        }

        private long openDirectFallback(
                DataSpec dataSpec, Map<String, String> resolvedHeaders, String reason)
                throws HttpDataSourceException {
            if (BuildConfig.DEBUG) {
                PlaybackPerfLog.event("legacy_http_direct_fallback",
                        "reason=" + reason
                                + " position=" + dataSpec.position
                                + " length=" + dataSpec.length
                                + " uri_fp=" + digest(dataSpec.uri.toString()));
            }
            HttpDataSource direct = fallbackFactory.createDataSource();
            // Preserve the exact merged request headers, including a validated
            // If-Match carried across Engine handoff, when bypassing buffer capacity.
            for (Map.Entry<String, String> header : resolvedHeaders.entrySet()) {
                direct.setRequestProperty(header.getKey(), header.getValue());
            }
            for (TransferListener listener : listeners) direct.addTransferListener(listener);
            active = direct;
            if (BuildConfig.DEBUG) {
                PlaybackPerfLog.event("buffer_fallback", "reason=" + reason);
            }
            try {
                return direct.open(dataSpec);
            } catch (HttpDataSourceException directFailure) {
                if (BuildConfig.DEBUG) {
                    PlaybackPerfLog.event("legacy_http_direct_fallback_failure",
                            "exception=" + directFailure.getClass().getSimpleName()
                                    + " causeTypes=" + causeTypeChain(directFailure)
                                    + " responseCode=" + direct.getResponseCode()
                                    + " uri_fp=" + digest(dataSpec.uri.toString()));
                }
                try { direct.close(); } catch (Throwable ignored) { }
                active = null;
                throw directFailure;
            } catch (IOException directFailure) {
                if (BuildConfig.DEBUG) {
                    PlaybackPerfLog.event("legacy_http_direct_fallback_failure",
                            "exception=" + directFailure.getClass().getSimpleName()
                                    + " causeTypes=" + causeTypeChain(directFailure)
                                    + " responseCode=" + direct.getResponseCode()
                                    + " uri_fp=" + digest(dataSpec.uri.toString()));
                }
                try { direct.close(); } catch (Throwable ignored) { }
                active = null;
                throw HttpDataSourceException.createForIOException(
                        directFailure, dataSpec, HttpDataSourceException.TYPE_OPEN);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws HttpDataSourceException {
            HttpDataSource selected = active;
            if (selected == null || closed) {
                throw new HttpDataSourceException(
                        "DataSource is not open", openedSpec, HttpDataSourceException.TYPE_READ);
            }
            return selected.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            HttpDataSource selected = active;
            return selected == null ? null : selected.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            HttpDataSource selected = active;
            return selected == null ? Collections.<String, List<String>>emptyMap()
                    : selected.getResponseHeaders();
        }

        @Override
        public int getResponseCode() {
            HttpDataSource selected = active;
            return selected == null ? -1 : selected.getResponseCode();
        }

        @Override
        public void addTransferListener(TransferListener listener) {
            if (listener == null || listeners.contains(listener)) return;
            listeners.add(listener);
            if (active != null) active.addTransferListener(listener);
        }

        @Override
        public void setRequestProperty(String name, String value) {
            if (name != null && value != null) requestProperties.put(name, value);
        }

        @Override
        public void clearRequestProperty(String name) {
            if (name == null) return;
            String found = null;
            for (String key : requestProperties.keySet()) {
                if (key.equalsIgnoreCase(name)) { found = key; break; }
            }
            if (found != null) requestProperties.remove(found);
        }

        @Override
        public void clearAllRequestProperties() {
            requestProperties.clear();
        }

        @Override
        public void close() throws HttpDataSourceException {
            if (closed) return;
            closed = true;
            HttpDataSource selected = active;
            active = null;
            if (selected != null) selected.close();
        }
    }

    /** Canonical credential-safe header identity shared with the Engine request builder. */
    public static String headerFingerprint(Map<String, String> headers) {
        return BufferUpstreamDataSourceFactory.headerFingerprint(headers);
    }

    private static boolean isCancellationFailure(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) return true;
        Throwable current = failure;
        int depth = 0;
        while (current != null && depth < 8) {
            // SocketTimeoutException extends InterruptedIOException; it is a real
            // transport failure and may be eligible for fallback. Only suppress
            // fallback for an actual thread/task interruption.
            if (current instanceof InterruptedException
                    || current instanceof CancellationException) return true;
            String message = current.getMessage();
            if ("DataSource closed while opening".equals(message)
                    || (message != null && message.contains("buffer producer cancelled before response metadata"))) {
                return true;
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return false;
    }

    private static boolean isProducerRejected(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof BufferUpstreamDataSourceFactory.ProducerRejectedException) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, String> mergedHeaders(
            Map<String, String> defaults,
            Map<String, String> requestProperties,
            Map<String, String> dataSpecHeaders) {
        Map<String, String> result = new LinkedHashMap<>();
        putHeaders(result, defaults);
        putHeaders(result, requestProperties);
        putHeaders(result, dataSpecHeaders);
        return result;
    }

    private static void putHeaders(Map<String, String> target, Map<String, String> values) {
        if (values == null) return;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String existing = null;
            for (String key : target.keySet()) {
                if (key.equalsIgnoreCase(entry.getKey())) { existing = key; break; }
            }
            if (existing != null) target.remove(existing);
            target.put(entry.getKey(), entry.getValue());
        }
    }

    private static boolean isHttp(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static URI safeHttpUri(String preferred, String fallback) {
        try {
            URI uri = URI.create(preferred);
            if ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) {
                return uri;
            }
        } catch (RuntimeException ignored) { }
        return URI.create(fallback);
    }

    private static String causeTypeChain(Throwable failure) {
        StringBuilder result = new StringBuilder();
        Throwable current = failure;
        int depth = 0;
        while (current != null && depth < 8) {
            if (depth > 0) result.append('>');
            result.append(current.getClass().getSimpleName());
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return result.length() == 0 ? "none" : result.toString();
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        for (String key : headers.keySet()) {
            if (key != null && key.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                out.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                out.append(Character.forDigit(b & 0x0f, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required", impossible);
        }
    }
}
