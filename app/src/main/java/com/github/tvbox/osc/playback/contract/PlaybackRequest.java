package com.github.tvbox.osc.playback.contract;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable request for a source that the host has already classified as
 * HTTP(S) VOD. This contract deliberately contains no Media3 types.
 *
 * The host owns semantic identity: contentId, sourceId and variantId must be
 * stable identifiers, not raw URLs or credentials.
 */
public final class PlaybackRequest {
    public enum Format { PROGRESSIVE_MP4, PROGRESSIVE, HLS, DASH }

    private final URI uri;
    private final Format format;
    private final String contentId;
    private final String sourceId;
    private final String variantId;
    private final String representationRevision;
    private final Map<String, String> headers;

    private PlaybackRequest(Builder builder) {
        uri = Objects.requireNonNull(builder.uri, "uri");
        format = Objects.requireNonNull(builder.format, "format");
        String scheme = uri.getScheme();
        if (uri.getHost() == null
                || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("VOD requires an absolute HTTP(S) URI");
        }
        contentId = requireText(builder.contentId, "contentId");
        sourceId = requireText(builder.sourceId, "sourceId");
        variantId = requireText(builder.variantId, "variantId");
        representationRevision = normalize(builder.representationRevision);
        headers = Collections.unmodifiableMap(new LinkedHashMap<>(builder.headers));
    }

    public static Builder progressiveVod(
            URI uri, String contentId, String sourceId, String variantId) {
        return new Builder(uri, contentId, sourceId, variantId);
    }

    /** Generic extractor-sniffed progressive container; not restricted to MP4. */
    public static Builder progressiveContainerVod(
            URI uri, String contentId, String sourceId, String variantId) {
        return new Builder(uri, contentId, sourceId, variantId).format(Format.PROGRESSIVE);
    }

    public static Builder hlsVod(
            URI uri, String contentId, String sourceId, String variantId) {
        return new Builder(uri, contentId, sourceId, variantId).format(Format.HLS);
    }

    public static Builder dashVod(
            URI uri, String contentId, String sourceId, String variantId) {
        return new Builder(uri, contentId, sourceId, variantId).format(Format.DASH);
    }

    public URI uri() { return uri; }
    public Format format() { return format; }
    public String contentId() { return contentId; }
    public String sourceId() { return sourceId; }
    public String variantId() { return variantId; }
    public String representationRevision() { return representationRevision; }
    public Map<String, String> headers() { return headers; }

    @Override
    public String toString() {
        return "PlaybackRequest{contentId='" + contentId
                + "', sourceId='" + sourceId
                + "', variantId='" + variantId
                + "', format=" + format
                + ", headers=<redacted>, uri=<redacted>}";
    }

    public static final class Builder {
        private final URI uri;
        private final String contentId;
        private final String sourceId;
        private final String variantId;
        private Format format = Format.PROGRESSIVE_MP4;
        private String representationRevision;
        private final Map<String, String> headers = new LinkedHashMap<>();

        private Builder(URI uri, String contentId, String sourceId, String variantId) {
            this.uri = uri;
            this.contentId = contentId;
            this.sourceId = sourceId;
            this.variantId = variantId;
        }

        public Builder format(Format value) {
            format = Objects.requireNonNull(value, "format");
            return this;
        }

        public Builder representationRevision(String value) {
            representationRevision = value;
            return this;
        }

        public Builder header(String name, String value) {
            String key = requireText(name, "header name");
            String headerValue = Objects.requireNonNull(value, "header value");
            if (key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0
                    || headerValue.indexOf('\r') >= 0 || headerValue.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("HTTP headers must not contain CR/LF");
            }
            headers.put(key, headerValue);
            return this;
        }

        public Builder headers(Map<String, String> values) {
            Objects.requireNonNull(values, "headers");
            for (Map.Entry<String, String> entry : values.entrySet()) {
                header(entry.getKey(), entry.getValue());
            }
            return this;
        }

        public PlaybackRequest build() {
            return new PlaybackRequest(this);
        }
    }

    private static String requireText(String value, String name) {
        String normalized = normalize(value);
        if (normalized == null) throw new IllegalArgumentException(name + " must not be blank");
        return normalized;
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
