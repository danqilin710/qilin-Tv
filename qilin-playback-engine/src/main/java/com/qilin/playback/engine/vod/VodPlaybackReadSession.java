package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import java.io.IOException;
import java.util.Objects;
import java9.util.concurrent.CompletionStage;

/**
 * Public foreground playback handle. It owns the admission lease and delegates
 * byte-read lifecycle/cancellation to one VodReadSession.
 */
public final class VodPlaybackReadSession {
    private final ForegroundReadLease lease;
    private final VodReadSession readSession;

    VodPlaybackReadSession(ForegroundReadLease lease, VodReadSession readSession) {
        this.lease = Objects.requireNonNull(lease, "lease");
        this.readSession = Objects.requireNonNull(readSession, "readSession");

        // Read failures do not strand the coordinator lease when cleanup itself
        // succeeded. A close/scope/deregistration failure still retains it.
        readSession.cleanupCompletion().whenComplete((ignored, failure) -> {
            if (failure == null) lease.close();
        });
    }

    public VodRequest request() { return readSession.request(); }

    public ForegroundReadLease.Outcome admissionOutcome() { return lease.outcome(); }

    public boolean requiresCacheBypass() { return lease.requiresCacheBypass(); }

    /** Must be called by the worker that will perform open/read and close. */
    public DataSource dataSource() { return readSession.dataSource(); }

    /** Signals only this session's active Call; it never closes the DataSource. */
    public void cancel() { readSession.cancel(); }

    public void recordFailure(Throwable failure) { readSession.recordFailure(failure); }

    /** Closes on the owning worker and publishes completion after cleanup. */
    public void closeFromWorker() throws IOException { readSession.closeFromWorker(); }

    public CompletionStage<Void> completion() { return readSession.completion(); }

    public CompletionStage<Void> cleanupCompletion() {
        return readSession.cleanupCompletion();
    }

    public VodReadSession.State state() { return readSession.state(); }

    public boolean isCancelled() { return readSession.isCancelled(); }

    ForegroundReadLease leaseForTest() { return lease; }
}
