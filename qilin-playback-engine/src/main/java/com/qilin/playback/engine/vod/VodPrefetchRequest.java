package com.qilin.playback.engine.vod;

import java.util.Objects;

/** Immutable, finite prefetch intent. A2-1 accepts only caller-declared immutable versions. */
public final class VodPrefetchRequest {
    public static final long MAX_TASK_BYTES = 2L * 1024L * 1024L;
    public static final long MAX_TASK_DURATION_MS = 10_000L;

    private final VodRequest vodRequest;
    private final long maxUpstreamPayloadBytes;
    private final long deadlineMs;

    public VodPrefetchRequest(
            VodRequest vodRequest, long maxUpstreamPayloadBytes, long deadlineMs) {
        this.vodRequest = Objects.requireNonNull(vodRequest, "vodRequest");
        if (vodRequest.representationRevision() == null
                || vodRequest.freshnessPolicy() != VodRequest.FreshnessPolicy.IMMUTABLE_VERSIONED) {
            throw new IllegalArgumentException(
                    "A2-1 requires an explicit immutable representationRevision");
        }
        if (vodRequest.length() <= 0 || vodRequest.length() == VodRequest.LENGTH_UNSET) {
            throw new IllegalArgumentException("Prefetch requires a finite positive VodRequest range");
        }
        if (maxUpstreamPayloadBytes <= 0 || maxUpstreamPayloadBytes > MAX_TASK_BYTES) {
            throw new IllegalArgumentException("maxUpstreamPayloadBytes must be in (0, 2 MiB]");
        }
        if (deadlineMs <= 0 || deadlineMs > MAX_TASK_DURATION_MS) {
            throw new IllegalArgumentException("deadlineMs must be in (0, 10000]");
        }
        this.maxUpstreamPayloadBytes = maxUpstreamPayloadBytes;
        this.deadlineMs = deadlineMs;
    }

    public VodRequest vodRequest() { return vodRequest; }
    public long position() { return vodRequest.position(); }
    public long length() { return vodRequest.length(); }
    public long maxUpstreamPayloadBytes() { return maxUpstreamPayloadBytes; }
    public long deadlineMs() { return deadlineMs; }

    @Override
    public String toString() {
        return "VodPrefetchRequest{contentId='" + vodRequest.contentId()
                + "', sourceId='" + vodRequest.sourceId()
                + "', variantId='" + vodRequest.variantId()
                + "', position=" + position()
                + ", length=" + length()
                + ", maxUpstreamPayloadBytes=" + maxUpstreamPayloadBytes
                + ", deadlineMs=" + deadlineMs + "}";
    }
}
