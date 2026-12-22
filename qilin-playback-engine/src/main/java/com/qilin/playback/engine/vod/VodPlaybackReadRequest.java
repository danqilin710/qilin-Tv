package com.qilin.playback.engine.vod;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java9.util.concurrent.CompletableFuture;
import java9.util.concurrent.CompletionStage;

/** Cancellable asynchronous admission for one foreground playback operation. */
public final class VodPlaybackReadRequest {
    private final Object lock = new Object();
    private final VodPrefetchCoordinator.ForegroundLeaseRequest leaseRequest;
    private final VodReadCoordinator readCoordinator;
    private final VodForegroundDataSourceFactory foregroundFactory;
    private final CompletableFuture<VodPlaybackReadOperation> completion = new CompletableFuture<>();

    private boolean cancelled;
    private VodPlaybackReadOperation operation;

    VodPlaybackReadRequest(
            VodPrefetchCoordinator.ForegroundLeaseRequest leaseRequest,
            VodReadCoordinator readCoordinator,
            VodForegroundDataSourceFactory foregroundFactory) {
        this.leaseRequest = Objects.requireNonNull(leaseRequest, "leaseRequest");
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.foregroundFactory = Objects.requireNonNull(foregroundFactory, "foregroundFactory");
        leaseRequest.completion().whenComplete(this::onLeaseResolved);
    }

    private void onLeaseResolved(ForegroundReadLease lease, Throwable failure) {
        VodPlaybackReadOperation created = null;
        boolean releaseLease = false;
        synchronized (lock) {
            if (cancelled) {
                releaseLease = lease != null;
            } else if (failure != null) {
                completion.completeExceptionally(failure);
            } else {
                created = new VodPlaybackReadOperation(
                        lease, readCoordinator, foregroundFactory);
                operation = created;
            }
        }
        if (releaseLease) {
            lease.close();
            completion.completeExceptionally(
                    new CancellationException("foreground playback request cancelled"));
        } else if (created != null) {
            completion.complete(created);
        }
    }

    public CompletionStage<VodPlaybackReadOperation> completion() {
        return completion;
    }

    /**
     * Cancels pending admission or the active operation. A pending request is
     * removed from the coordinator queue; a just-granted Lease is released safely.
     */
    public boolean cancel() {
        VodPlaybackReadOperation active;
        synchronized (lock) {
            if (cancelled) return false;
            cancelled = true;
            active = operation;
        }
        if (active != null) active.cancel();
        else leaseRequest.cancel();
        completion.completeExceptionally(
                new CancellationException("foreground playback request cancelled"));
        return true;
    }

    public boolean isCancelled() {
        synchronized (lock) { return cancelled; }
    }
}
