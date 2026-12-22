package com.qilin.playback.engine.vod;

import java.net.URI;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Immutable semantic identity and byte-range metadata for one VOD read. */
public final class VodRequest {
    public enum FreshnessPolicy {
        IMMUTABLE_VERSIONED,
        STRONG_ETAG,
        WEAK_VALIDATOR,
        UNVALIDATED
    }

    public static final long LENGTH_UNSET = -1L;
    private static final String CACHE_KEY_PREFIX = "qilin-vod:v1:";

    private final String identityNamespace;
    private final String contentId;
    private final String sourceId;
    private final String variantId;
    private final String representationRevision;
    private final URI sourceUri;
    private final long position;
    private final long length;
    private final Map<String, String> headers;
    private final String etag;
    private final String lastModified;
    private final boolean strongEtagValidated;
    private final boolean freshnessResolved;
    private final FreshnessPolicy freshnessPolicy;
    private final String cacheKey;
    private final String metadataKey;

    private VodRequest(Builder builder) {
        identityNamespace = requireText(builder.identityNamespace, "identityNamespace");
        contentId = requireText(builder.contentId, "contentId");
        sourceId = requireText(builder.sourceId, "sourceId");
        variantId = requireText(builder.variantId, "variantId");
        representationRevision = normalizeOptional(builder.representationRevision);
        sourceUri = Objects.requireNonNull(builder.sourceUri, "sourceUri");
        String scheme = sourceUri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("sourceUri must use HTTP or HTTPS");
        }
        if (builder.position < 0) {
            throw new IllegalArgumentException("position must be >= 0");
        }
        if (builder.length != LENGTH_UNSET && builder.length <= 0) {
            throw new IllegalArgumentException("length must be > 0 or LENGTH_UNSET");
        }
        position = builder.position;
        length = builder.length;
        headers = Collections.unmodifiableMap(new LinkedHashMap<>(builder.headers));
        etag = normalizeOptional(builder.etag);
        lastModified = normalizeOptional(builder.lastModified);
        strongEtagValidated = builder.strongEtagValidated && isStrongEtag(etag);
        freshnessResolved = builder.freshnessResolved;

        if (representationRevision != null) {
            freshnessPolicy = FreshnessPolicy.IMMUTABLE_VERSIONED;
        } else if (isStrongEtag(etag)) {
            freshnessPolicy = FreshnessPolicy.STRONG_ETAG;
        } else if (etag != null || lastModified != null) {
            freshnessPolicy = FreshnessPolicy.WEAK_VALIDATOR;
        } else {
            freshnessPolicy = FreshnessPolicy.UNVALIDATED;
        }
        cacheKey = CACHE_KEY_PREFIX + sha256Hex(canonicalIdentity(true));
        metadataKey = "qilin-vod-meta:v1:" + sha256Hex(canonicalIdentity(false));
    }

    public static Builder builder(
            String identityNamespace,
            String contentId,
            String sourceId,
            String variantId,
            URI sourceUri) {
        return new Builder(identityNamespace, contentId, sourceId, variantId, sourceUri);
    }

    public String identityNamespace() { return identityNamespace; }
    public String contentId() { return contentId; }
    public String sourceId() { return sourceId; }
    public String variantId() { return variantId; }
    public String representationRevision() { return representationRevision; }
    public URI sourceUri() { return sourceUri; }
    public long position() { return position; }
    public long length() { return length; }
    public Map<String, String> headers() { return headers; }
    public String etag() { return etag; }
    public String lastModified() { return lastModified; }
    public FreshnessPolicy freshnessPolicy() { return freshnessPolicy; }
    public String cacheKey() { return cacheKey; }
    public String metadataKey() { return metadataKey; }

    boolean freshnessResolved() { return freshnessResolved; }

    VodRequest withFreshnessResolved() {
        Builder copy = copyBuilder();
        copy.freshnessResolved = true;
        return copy.build();
    }

    VodRequest withStrongValidator(String value) {
        Builder copy = copyBuilder();
        copy.validatedStrongEtag(value);
        copy.header("If-Match", value);
        return copy.build();
    }

    VodRequest withWeakValidator(String weakEtag, String modified) {
        Builder copy = copyBuilder();
        copy.etag(weakEtag);
        copy.lastModified(modified);
        return copy.build();
    }

    /** Returns the same semantic representation with a different byte range. */
    public VodRequest withRange(long newPosition, long newLength) {
        Builder copy = copyBuilder().range(newPosition, newLength);
        if (strongEtagValidated && etag != null) {
            copy.validatedStrongEtag(etag);
        }
        return copy.build();
    }

    private Builder copyBuilder() {
        Builder copy = builder(identityNamespace, contentId, sourceId, variantId, sourceUri)
                .range(position, length)
                .headers(headers);
        if (representationRevision != null) copy.representationRevision(representationRevision);
        if (etag != null) {
            if (strongEtagValidated) copy.validatedStrongEtag(etag);
            else copy.etag(etag);
        }
        if (lastModified != null) copy.lastModified(lastModified);
        copy.freshnessResolved = freshnessResolved;
        return copy;
    }

    /** True only when the request carries a generation identity safe for cache reuse. */
    public boolean allowsPersistentCacheReuse() {
        return freshnessPolicy == FreshnessPolicy.IMMUTABLE_VERSIONED
                || (freshnessPolicy == FreshnessPolicy.STRONG_ETAG && strongEtagValidated);
    }

    private byte[] canonicalIdentity(boolean includeValidator) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writeField(out, "namespace", identityNamespace);
            writeField(out, "content", contentId);
            writeField(out, "source", sourceId);
            writeField(out, "variant", variantId);
            writeField(out, "revision", representationRevision == null ? "" : representationRevision);
            // A strong validator is a generation discriminator, not a replacement
            // for the semantic identity fields. Never place the raw validator in the key.
            writeField(out, "strong-etag-digest",
                    includeValidator && isStrongEtag(etag)
                            ? sha256Hex(etag.getBytes(StandardCharsets.UTF_8)) : "");
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("Unable to encode cache identity", impossible);
        }
    }

    private static void writeField(DataOutputStream out, String name, String value) throws IOException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] valueBytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(nameBytes.length);
        out.write(nameBytes);
        out.writeInt(valueBytes.length);
        out.write(valueBytes);
    }

    private static boolean isStrongEtag(String value) {
        return value != null && !value.regionMatches(true, 0, "W/", 0, 2);
    }

    private static String requireText(String value, String name) {
        String normalized = normalizeOptional(value);
        if (normalized == null) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return normalized;
    }

    private static String normalizeOptional(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private static String sha256Hex(byte[] input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                result.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                result.append(Character.forDigit(value & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by the Java platform", impossible);
        }
    }

    @Override
    public String toString() {
        return "VodRequest{contentId='" + contentId
                + "', sourceId='" + sourceId
                + "', variantId='" + variantId
                + "', position=" + position
                + ", length=" + length
                + ", freshnessPolicy=" + freshnessPolicy
                + ", cacheKey='" + cacheKey + "'"
                + ", headers=<redacted>, sourceUri=<redacted>}";
    }

    public static final class Builder {
        private final String identityNamespace;
        private final String contentId;
        private final String sourceId;
        private final String variantId;
        private final URI sourceUri;
        private long position;
        private long length = LENGTH_UNSET;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String representationRevision;
        private String etag;
        private String lastModified;
        private boolean strongEtagValidated;
        private boolean freshnessResolved;

        private Builder(String identityNamespace, String contentId, String sourceId,
                        String variantId, URI sourceUri) {
            this.identityNamespace = identityNamespace;
            this.contentId = contentId;
            this.sourceId = sourceId;
            this.variantId = variantId;
            this.sourceUri = sourceUri;
        }

        public Builder range(long position, long length) {
            this.position = position;
            this.length = length;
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

        public Builder representationRevision(String value) {
            representationRevision = value;
            return this;
        }

        public Builder etag(String value) {
            etag = value;
            strongEtagValidated = false;
            return this;
        }

        /** Marks this strong ETag as revalidated for the current playback session. */
        public Builder validatedStrongEtag(String value) {
            etag = value;
            strongEtagValidated = true;
            return this;
        }

        public Builder lastModified(String value) {
            lastModified = value;
            return this;
        }

        public VodRequest build() {
            return new VodRequest(this);
        }
    }
}
