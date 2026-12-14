package com.qilin.tv.livekernel.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable input for a live session.
 *
 * <p>Credentials and headers are runtime input only. Implementations and
 * callers must not write their values to logs or persistent diagnostics.</p>
 */
public final class LivePlaybackRequest {
    private final String url;
    private final Map<String, String> headers;
    private final String userAgent;

    public LivePlaybackRequest(
            String url,
            Map<String, String> headers,
            String userAgent
    ) {
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalArgumentException("Live URL must not be empty");
        }
        this.url = url;
        Map<String, String> copy = new LinkedHashMap<>();
        if (headers != null) {
            copy.putAll(headers);
        }
        this.headers = Collections.unmodifiableMap(copy);
        this.userAgent = userAgent;
    }

    public String getUrl() {
        return url;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public String getUserAgent() {
        return userAgent;
    }
}
