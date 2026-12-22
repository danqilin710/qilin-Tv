package com.qilin.playback.engine.vod;

import androidx.media3.datasource.cache.SimpleCache;
import java.util.Objects;
import java9.util.concurrent.CompletableFuture;
import java9.util.concurrent.CompletionStage;
import okhttp3.OkHttpClient;

/**
 * The only public foreground-read entry point. It resolves prefetch handoff
 * before constructing a read session, then binds every read to that lease.
 */
public final class VodPlaybackReadCoordinator implements AutoCloseable {
    private final VodPrefetchCoordinator prefetchCoordinator;
    private final VodReadCoordinator readCoordinator;
    private final VodForegroundDataSourceFactory foregroundFactory;
    private final long leaseCleanupTimeoutMs;

    public VodPlaybackReadCoordinator(
            SimpleCache cache, OkHttpClient client, long leaseCleanupTimeoutMs) {
        this(cache, client, leaseCleanupTimeoutMs, null);
    }

    /**
     * Creates an Engine whose media-byte upstream is supplied by the host.
     * Freshness probes remain Engine-owned; the injected factory handles only
     * foreground, prefetch, and isolated bypass media reads.
     */
    public VodPlaybackReadCoordinator(
            SimpleCache cache, OkHttpClient client, long leaseCleanupTimeoutMs,
            VodUpstreamFactory upstreamFactory) {
        this(new VodPrefetchCoordinator(
                        Objects.requireNonNull(cache, "cache"),
                        Objects.requireNonNull(client, "client"), upstreamFactory),
                new VodReadCoordinator(cache, client),
                new VodForegroundDataSourceFactory(
                        new VodDataSourceFactory(cache, client, upstreamFactory),
                        new VodForegroundBypassDataSourceFactory(client, upstreamFactory)),
                leaseCleanupTimeoutMs);
    }

    VodPlaybackReadCoordinator(
            VodPrefetchCoordinator prefetchCoordinator,
            VodReadCoordinator readCoordinator,
            VodForegroundDataSourceFactory foregroundFactory,
            long leaseCleanupTimeoutMs) {
        this.prefetchCoordinator = Objects.requireNonNull(prefetchCoordinator, "prefetchCoordinator");
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.foregroundFactory = Objects.requireNonNull(foregroundFactory, "foregroundFactory");
        if (leaseCleanupTimeoutMs <= 0) {
            throw new IllegalArgumentException("leaseCleanupTimeoutMs must be > 0");
        }
        this.leaseCleanupTimeoutMs = leaseCleanupTimeoutMs;
    }

    /**
     * Starts a cancellable foreground operation. The operation owns one Lease and
     * may open multiple sequential read attempts under that Lease.
     */
    public VodPlaybackReadRequest requestOperation(VodRequest request) {
        Objects.requireNonNull(request, "request");
        VodPrefetchCoordinator.ForegroundLeaseRequest leaseRequest =
                prefetchCoordinator.requestForegroundLease(
                        request.cacheKey(), leaseCleanupTimeoutMs);
        return new VodPlaybackReadRequest(
                leaseRequest, readCoordinator, foregroundFactory);
    }

    /**
     * Acquires foreground admission first. No read session, CallScope, freshness
     * probe, or DataSource is created while the prefetch handoff is pending.
     */
    public CompletionStage<VodPlaybackReadSession> openRead(VodRequest request) {
        Objects.requireNonNull(request, "request");
        CompletableFuture<VodPlaybackReadSession> result = new CompletableFuture<>();
        prefetchCoordinator.acquireForegroundLease(
                request.cacheKey(), leaseCleanupTimeoutMs).whenComplete((lease, admissionFailure) -> {
            if (admissionFailure != null) {
                result.completeExceptionally(admissionFailure);
                return;
            }
            try {
                VodReadSession.DataSourceProvider provider =
                        (resolvedRequest, callScope) ->
                                foregroundFactory.create(lease, resolvedRequest, callScope);
                VodReadSession readSession = readCoordinator.openRead(request, provider);
                result.complete(new VodPlaybackReadSession(lease, readSession));
            } catch (RuntimeException | Error creationFailure) {
                // No DataSource attachment exists if session creation failed.
                lease.close();
                result.completeExceptionally(creationFailure);
            }
        });
        return result;
    }

    /** Submit bounded speculative work through the same admission coordinator. */
    public VodPrefetchCoordinator.Admission submitPrefetch(VodPrefetchRequest request) {
        return prefetchCoordinator.submit(request);
    }

    int activeForegroundLeaseCount() {
        return prefetchCoordinator.activeForegroundLeaseCount();
    }

    boolean isPrefetchPermanentlyDisabled() {
        return prefetchCoordinator.isPrefetchPermanentlyDisabled();
    }

    public CompletionStage<Void> shutdown() {
        // Stop foreground admission and wait for every read worker to clean up
        // before shutting down the prefetch scheduler.
        CompletableFuture<Void> result = new CompletableFuture<>();
        readCoordinator.shutdown().whenComplete((ignored, readFailure) ->
                prefetchCoordinator.shutdown().whenComplete((prefetchIgnored, prefetchFailure) -> {
                    Throwable failure = readFailure != null ? readFailure : prefetchFailure;
                    if (failure == null) result.complete(null);
                    else {
                        if (readFailure != null && prefetchFailure != null
                                && readFailure != prefetchFailure) {
                            readFailure.addSuppressed(prefetchFailure);
                        }
                        result.completeExceptionally(failure);
                    }
                }));
        return result;
    }

    @Override public void close() { shutdown(); }
}
