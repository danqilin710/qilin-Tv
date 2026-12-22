package com.qilin.playback.engine.vod;

import java.util.Objects;

/**
 * One foreground load operation. It holds a single admission Lease while allowing
 * sequential DataSource attempts (for example, an Extractor RESULT_SEEK reopen).
 */
public final class VodPlaybackReadOperation {
    private final Object lock = new Object();
    private final ForegroundReadLease lease;
    private final VodReadCoordinator readCoordinator;
    private final VodForegroundDataSourceFactory foregroundFactory;
    private VodPlaybackReadAttempt activeAttempt;
    private boolean cancelled;
    private boolean finished;
    private boolean cleanupFailed;

    VodPlaybackReadOperation(
            ForegroundReadLease lease,
            VodReadCoordinator readCoordinator,
            VodForegroundDataSourceFactory foregroundFactory) {
        this.lease = Objects.requireNonNull(lease, "lease");
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.foregroundFactory = Objects.requireNonNull(foregroundFactory, "foregroundFactory");
    }

    /** Opens the next serial DataSource attempt under the same foreground Lease. */
    public VodPlaybackReadAttempt openAttempt(VodRequest request) {
        Objects.requireNonNull(request, "request");
        synchronized (lock) {
            if (finished) throw new IllegalStateException("Playback read operation is finished");
            if (cancelled) throw new IllegalStateException("Playback read operation is cancelled");
            if (activeAttempt != null) {
                throw new IllegalStateException("Previous read attempt has not completed cleanup");
            }
            if (!lease.cacheKey().equals(request.cacheKey())) {
                throw new IllegalArgumentException("Playback operation cache key does not match request");
            }
            VodReadSession.DataSourceProvider provider =
                    (resolvedRequest, callScope) ->
                            foregroundFactory.create(lease, resolvedRequest, callScope);
            VodReadSession readSession = readCoordinator.openRead(request, provider);
            activeAttempt = new VodPlaybackReadAttempt(this, readSession);
            return activeAttempt;
        }
    }

    void onAttemptCleanup(VodPlaybackReadAttempt attempt, Throwable cleanupFailure) {
        boolean finishAfterCancellation;
        synchronized (lock) {
            if (activeAttempt == attempt) activeAttempt = null;
            if (cleanupFailure != null) cleanupFailed = true;
            finishAfterCancellation = cancelled && activeAttempt == null && !finished;
        }
        // If cancellation happened before the Loader worker ever claimed the
        // DataSource, VodReadSession can finish cleanup synchronously here.
        if (finishAfterCancellation) finish();
    }

    /** Cancels only the current attempt. The owning worker still performs close(). */
    public void cancel() {
        VodPlaybackReadAttempt attempt;
        boolean finishWithoutAttempt;
        synchronized (lock) {
            if (finished || cancelled) return;
            cancelled = true;
            attempt = activeAttempt;
            finishWithoutAttempt = attempt == null;
        }
        if (attempt != null) {
            attempt.cancel();
        } else if (finishWithoutAttempt) {
            finish();
        }
    }

    /**
     * Completes the operation after all attempts have closed. The Lease is released
     * only if every attempt's DataSource, CallScope, and deregistration cleanup succeeded.
     */
    public void finish() {
        boolean releaseLease;
        synchronized (lock) {
            if (finished) return;
            if (activeAttempt != null) {
                throw new IllegalStateException("Cannot finish while a read attempt is active");
            }
            finished = true;
            releaseLease = !cleanupFailed;
        }
        if (releaseLease) lease.close();
    }

    public boolean isCancelled() {
        synchronized (lock) { return cancelled; }
    }

    public boolean isFinished() {
        synchronized (lock) { return finished; }
    }

    boolean hasCleanupFailureForTest() {
        synchronized (lock) { return cleanupFailed; }
    }

    ForegroundReadLease leaseForTest() { return lease; }
}
