package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.cache.ContentMetadataMutations;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Builds one Media3 read chain for one session and its private Call scope. */
public final class VodDataSourceFactory {
    private static final String META_SEMANTIC_ID = "custom_qilin_semantic_identity";
    private static final String META_KIND = "custom_qilin_validator_kind";
    private static final String META_ETAG = "custom_qilin_validator_etag";
    private static final String META_LAST_MODIFIED = "custom_qilin_validator_last_modified";
    private static final String META_DIGEST = "custom_qilin_validator_digest";
    private static final String META_CONTENT_TYPE = "custom_qilin_content_type";
    private static final String META_VALIDATED_AT = "custom_qilin_validated_at_ms";
    private static final String META_POLICY_VERSION = "custom_qilin_freshness_policy_version";
    private static final String META_CONTENT_LENGTH = "custom_qilin_content_length";
    private static final String POLICY_VERSION = "1";
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes 0-0/(\\d+)");

    private final SimpleCache sharedCache;
    private final OkHttpClient sharedClient;
    private final VodUpstreamFactory injectedUpstreamFactory;

    public VodDataSourceFactory(SimpleCache sharedCache, OkHttpClient sharedClient) {
        this(sharedCache, sharedClient, null);
    }

    /** Injects host-managed media reads while retaining Engine-owned freshness probes. */
    public VodDataSourceFactory(
            SimpleCache sharedCache, OkHttpClient sharedClient,
            VodUpstreamFactory upstreamFactory) {
        this.sharedCache = Objects.requireNonNull(sharedCache, "sharedCache");
        this.sharedClient = Objects.requireNonNull(sharedClient, "sharedClient");
        this.injectedUpstreamFactory = upstreamFactory;
    }

    /**
     * Resolves mutable-source freshness before a DataSource can consult cached bytes.
     * Validator metadata is attached to its media generation. SimpleCache retains that
     * metadata while the generation has cached spans; generations with no media bytes
     * are deliberately not treated as reusable after process restart.
     */
    VodRequest resolveFreshness(VodRequest request, TaskCallScope callScope) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(callScope, "callScope");
        if (request.representationRevision() != null || request.allowsPersistentCacheReuse()
                || request.freshnessResolved()) {
            return request;
        }

        StoredGeneration previous = findPreviousGeneration(request);
        String previousEtag = previous == null ? null : previous.etag;
        String previousModified = previous == null ? null : previous.lastModified;

        ProbeResult head = executeProbe(request, callScope, false, previousEtag, previousModified);
        if (head == null) return request.withFreshnessResolved();
        ProbeResult result = head;
        if (head.status == 405 || head.status == 501
                || (head.status >= 200 && head.status < 300
                    && head.etag == null && head.lastModified == null)) {
            result = executeProbe(request, callScope, true, previousEtag, previousModified);
        }

        if (result == null) return request.withFreshnessResolved(); // Fail closed and bypass cache.
        if (result.status == 304) {
            if (previous == null || !"strong-etag".equals(previous.kind)
                    || !isStrongEtag(previous.etag)) {
                return request.withFreshnessResolved();
            }
            long now = System.currentTimeMillis();
            if (!persistGenerationMetadata(request, previous.kind, previous.etag,
                    previous.lastModified, previous.digest, previous.contentType,
                    previous.contentLength, now)) return request.withFreshnessResolved();
            VodRequest validated = request.withStrongValidator(previous.etag).withFreshnessResolved();
            return validated.cacheKey().equals(previous.cacheKey)
                    ? validated : request.withFreshnessResolved();
        }

        if (!result.usable) {
            return request.withFreshnessResolved();
        }

        String kind = isStrongEtag(result.etag) ? "strong-etag"
                : (result.etag != null ? "weak-etag" : "last-modified");
        String digest = validatorDigest(result.etag != null ? result.etag : result.lastModified);
        if (!"strong-etag".equals(kind)) {
            // Weak validators are useful for conditional requests but do not authorize
            // persistent cache reuse or cross-session partial-range stitching.
            return request.withWeakValidator(result.etag, result.lastModified)
                    .withFreshnessResolved();
        }

        VodRequest validated = request.withStrongValidator(result.etag).withFreshnessResolved();
        boolean saved = persistGenerationMetadata(validated, kind, result.etag,
                result.lastModified, digest, result.contentType,
                result.contentLength, System.currentTimeMillis());
        return saved ? validated : request.withFreshnessResolved();
    }

    public DataSource createDataSource(VodRequest request, TaskCallScope callScope) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(callScope, "callScope");

        if (!request.allowsPersistentCacheReuse()) {
            return createForegroundUpstream(request, callScope);
        }

        return new CacheDataSource.Factory()
                .setCache(sharedCache)
                .setCacheKeyFactory(dataSpec -> request.cacheKey())
                .setUpstreamDataSourceFactory(
                        () -> createForegroundUpstream(request, callScope))
                .createDataSource();
    }

    private DataSource createForegroundUpstream(VodRequest request, TaskCallScope callScope) {
        if (injectedUpstreamFactory != null) {
            return Objects.requireNonNull(
                    injectedUpstreamFactory.createDataSource(
                            request, VodUpstreamFactory.Purpose.FOREGROUND, callScope),
                    "injected foreground DataSource");
        }
        return new OkHttpDataSource.Factory(callScope)
                .setDefaultRequestProperties(request.headers())
                .createDataSource();
    }

    private StoredGeneration findPreviousGeneration(VodRequest request) {
        StoredGeneration latest = null;
        for (String key : sharedCache.getKeys()) {
            if (!key.startsWith("qilin-vod:v1:")) continue;
            ContentMetadata metadata = sharedCache.getContentMetadata(key);
            if (!request.metadataKey().equals(metadata.get(META_SEMANTIC_ID, (String) null))) {
                continue;
            }
            String kind = metadata.get(META_KIND, (String) null);
            String etag = metadata.get(META_ETAG, (String) null);
            String modified = metadata.get(META_LAST_MODIFIED, (String) null);
            long validatedAt = metadata.get(META_VALIDATED_AT, -1L);
            if (kind == null || validatedAt < 0) continue;
            StoredGeneration candidate = new StoredGeneration(
                    key, kind, etag, modified,
                    metadata.get(META_DIGEST, (String) null),
                    metadata.get(META_CONTENT_TYPE, (String) null),
                    metadata.get(META_CONTENT_LENGTH, -1L), validatedAt);
            if (latest == null || candidate.validatedAt > latest.validatedAt) {
                latest = candidate;
            }
        }
        return latest;
    }

    private ProbeResult executeProbe(
            VodRequest request, TaskCallScope scope, boolean rangeFallback,
            String etag, String lastModified) {
        try {
            Request.Builder builder = new Request.Builder().url(request.sourceUri().toString());
            for (Map.Entry<String, String> entry : request.headers().entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
            }
            if (etag != null) builder.header("If-None-Match", etag);
            else if (lastModified != null) builder.header("If-Modified-Since", lastModified);

            if (rangeFallback) {
                builder.header("Range", "bytes=0-0").get();
            } else {
                builder.head();
            }

            okhttp3.Call probeCall = scope.newCall(builder.build());
            probeCall.timeout().timeout(8, TimeUnit.SECONDS);
            try (Response response = probeCall.execute()) {
                int status = response.code();
                String responseEtag = response.header("ETag");
                String responseModified = response.header("Last-Modified");
                String contentType = response.header("Content-Type");
                long length = parseLong(response.header("Content-Length"), -1L);

                if (status == 304) {
                    return ProbeResult.notModified();
                }
                if (!rangeFallback && status >= 200 && status < 300) {
                    return new ProbeResult(status, responseEtag, responseModified,
                            length, contentType, true);
                }
                if (rangeFallback && status == 206) {
                    Matcher matcher = CONTENT_RANGE.matcher(
                            Objects.toString(response.header("Content-Range"), ""));
                    if (!matcher.matches()) return ProbeResult.unusable(status);
                    long total = parseLong(matcher.group(1), -1L);
                    if (total < 1) return ProbeResult.unusable(status);
                    ResponseBody body = response.body();
                    if (body == null || body.byteStream().read() < 0) {
                        return ProbeResult.unusable(status);
                    }
                    return new ProbeResult(status, responseEtag, responseModified,
                            total, contentType, responseEtag != null || responseModified != null);
                }
                return ProbeResult.unusable(status);
            }
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    private boolean persistGenerationMetadata(VodRequest request, String kind, String etag,
            String lastModified, String digest, String contentType, long length, long validatedAt) {
        ContentMetadataMutations mutations = new ContentMetadataMutations()
                .set(META_SEMANTIC_ID, request.metadataKey())
                .set(META_KIND, kind)
                .set(META_DIGEST, digest == null ? "" : digest)
                .set(META_VALIDATED_AT, validatedAt)
                .set(META_POLICY_VERSION, POLICY_VERSION);
        setOrRemove(mutations, META_ETAG, etag);
        setOrRemove(mutations, META_LAST_MODIFIED, lastModified);
        setOrRemove(mutations, META_CONTENT_TYPE, contentType);
        if (length >= 0) {
            mutations.set(META_CONTENT_LENGTH, length);
            ContentMetadataMutations.setContentLength(mutations, length);
        } else {
            mutations.remove(META_CONTENT_LENGTH);
            mutations.remove(ContentMetadata.KEY_CONTENT_LENGTH);
        }
        try {
            sharedCache.applyContentMetadataMutations(request.cacheKey(), mutations);
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    private static void setOrRemove(ContentMetadataMutations mutations, String key, String value) {
        if (value == null) mutations.remove(key);
        else mutations.set(key, value);
    }

    private static boolean isStrongEtag(String value) {
        return value != null && !value.regionMatches(true, 0, "W/", 0, 2);
    }

    private static long parseLong(String value, long fallback) {
        if (value == null) return fallback;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String validatorDigest(String validator) {
        if (validator == null) return null;
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(validator.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                result.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                result.append(Character.forDigit(value & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required", impossible);
        }
    }

    private static final class StoredGeneration {
        final String cacheKey;
        final String kind;
        final String etag;
        final String lastModified;
        final String digest;
        final String contentType;
        final long contentLength;
        final long validatedAt;

        StoredGeneration(String cacheKey, String kind, String etag, String lastModified,
                String digest, String contentType, long contentLength, long validatedAt) {
            this.cacheKey = cacheKey;
            this.kind = kind;
            this.etag = etag;
            this.lastModified = lastModified;
            this.digest = digest;
            this.contentType = contentType;
            this.contentLength = contentLength;
            this.validatedAt = validatedAt;
        }
    }

    private static final class ProbeResult {
        final int status;
        final String etag;
        final String lastModified;
        final long contentLength;
        final String contentType;
        final boolean usable;

        ProbeResult(int status, String etag, String lastModified,
                long contentLength, String contentType, boolean usable) {
            this.status = status;
            this.etag = etag;
            this.lastModified = lastModified;
            this.contentLength = contentLength;
            this.contentType = contentType;
            this.usable = usable;
        }

        static ProbeResult notModified() {
            return new ProbeResult(304, null, null, -1L, null, true);
        }

        static ProbeResult unusable(int status) {
            return new ProbeResult(status, null, null, -1L, null, false);
        }
    }

    /** Exposes the injected client for diagnostics without transferring ownership. */
    OkHttpClient sharedClient() {
        return sharedClient;
    }
}
