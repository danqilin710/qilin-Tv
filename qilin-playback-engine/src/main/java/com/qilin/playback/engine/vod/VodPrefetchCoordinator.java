package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.SimpleCache;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java9.util.concurrent.CompletableFuture;
import java9.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;

/** Serial prefetch scheduler with foreground admission, cancellation handoff, and quarantine. */
public final class VodPrefetchCoordinator implements AutoCloseable {
    public static final class Admission {
        private final boolean accepted;
        private final VodPrefetchTask task;
        private final String rejectionReason;

        private Admission(boolean accepted, VodPrefetchTask task, String rejectionReason) {
            this.accepted = accepted;
            this.task = task;
            this.rejectionReason = rejectionReason;
        }

        public boolean accepted() { return accepted; }
        public VodPrefetchTask task() { return task; }
        public String rejectionReason() { return rejectionReason; }
    }

    private enum LeaseRequestState { PENDING, GRANTED, CANCELLED }

    private static final class PendingLease {
        final String cacheKey;
        final CompletableFuture<ForegroundReadLease> future = new CompletableFuture<>();
        ScheduledFuture<?> timeout;
        LeaseRequestState state = LeaseRequestState.PENDING;
        ForegroundReadLease lease;

        PendingLease(String cacheKey) { this.cacheKey = cacheKey; }
    }

    /** Cancellable handle for a foreground lease request, including while it is queued. */
    public static final class ForegroundLeaseRequest {
        private final VodPrefetchCoordinator owner;
        private final PendingLease pending;

        private ForegroundLeaseRequest(VodPrefetchCoordinator owner, PendingLease pending) {
            this.owner = owner;
            this.pending = pending;
        }

        public CompletionStage<ForegroundReadLease> completion() {
            return pending.future;
        }

        /** Removes a pending request or releases a lease granted just before cancellation. */
        public boolean cancel() {
            return owner.cancelForegroundLeaseRequest(pending);
        }
    }

    private final Object lock = new Object();
    private final SimpleCache cache;
    private final OkHttpClient client;
    private final VodPrefetchDataSourceFactory factory;
    private final ExecutorService worker;
    private final ScheduledExecutorService deadlineScheduler;
    private final List<PendingLease> pendingLeases = new ArrayList<>();
    private final Set<String> quarantinedCacheKeys = new HashSet<>();
    private VodPrefetchTask running;
    private VodPrefetchTask queued;
    private boolean shuttingDown;
    private boolean permanentlyDisabled;
    private int activeLeaseCount;
    private final CompletableFuture<Void> shutdownCompletion = new CompletableFuture<>();

    public VodPrefetchCoordinator(SimpleCache cache, OkHttpClient client) {
        this(cache, client, (VodUpstreamFactory) null);
    }

    /** Public injection seam for host-managed, request-aware prefetch upstreams. */
    public VodPrefetchCoordinator(
            SimpleCache cache, OkHttpClient client, VodUpstreamFactory upstreamFactory) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.client = Objects.requireNonNull(client, "client");
        this.factory = upstreamFactory == null
                ? new VodPrefetchDataSourceFactory(cache, client)
                : new VodPrefetchDataSourceFactory(cache, upstreamFactory);
        this.worker = Executors.newSingleThreadExecutor(namedDaemonFactory("qilin-prefetch-worker"));
        this.deadlineScheduler = Executors.newSingleThreadScheduledExecutor(
                namedDaemonFactory("qilin-prefetch-deadline"));
    }

    // Package-private seam for deterministic factory tests.
    VodPrefetchCoordinator(
            SimpleCache cache, OkHttpClient client, DataSource.Factory testUpstreamFactory) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.client = Objects.requireNonNull(client, "client");
        this.factory = new VodPrefetchDataSourceFactory(
                cache, Objects.requireNonNull(testUpstreamFactory, "testUpstreamFactory"));
        this.worker = Executors.newSingleThreadExecutor(namedDaemonFactory("qilin-prefetch-worker"));
        this.deadlineScheduler = Executors.newSingleThreadScheduledExecutor(
                namedDaemonFactory("qilin-prefetch-deadline"));
    }

    public Admission submit(VodPrefetchRequest request) {
        Objects.requireNonNull(request, "request");
        VodPrefetchTask task;
        boolean startNow = false;
        synchronized (lock) {
            if (shuttingDown) return new Admission(false, null, "coordinator-shutting-down");
            if (permanentlyDisabled) return new Admission(false, null, "prefetch-disabled-after-cleanup-timeout");
            if (!pendingLeases.isEmpty() || activeLeaseCount > 0) {
                return new Admission(false, null, "foreground-lease-active");
            }
            if (quarantinedCacheKeys.contains(request.vodRequest().cacheKey())) {
                return new Admission(false, null, "cache-key-quarantined");
            }
            if (queued != null) return new Admission(false, null, "queue-full");
            final VodPrefetchTask[] holder = new VodPrefetchTask[1];
            task = new VodPrefetchTask(request, factory, new TaskCallScope(client), cache,
                    () -> onTaskTerminated(holder[0]));
            holder[0] = task;
            if (running == null) {
                running = task;
                startNow = true;
            } else {
                queued = task;
                task.markQueued();
            }
        }
        if (startNow) task.start(worker, deadlineScheduler);
        return new Admission(true, task, null);
    }

    /**
     * Closes prefetch admission immediately, cancels queued/running speculative work, and
     * grants only after the running worker has closed its DataSource and finished its CallScope.
     * A timeout returns BYPASS_REQUIRED and permanently disables prefetch for this coordinator.
     */
    public CompletionStage<ForegroundReadLease> acquireForegroundLease(
            String cacheKey, long cleanupTimeoutMs) {
        return requestForegroundLease(cacheKey, cleanupTimeoutMs).completion();
    }

    /** Starts a cancellable foreground lease request. */
    public ForegroundLeaseRequest requestForegroundLease(
            String cacheKey, long cleanupTimeoutMs) {
        if (cacheKey == null || cacheKey.trim().isEmpty()) {
            throw new IllegalArgumentException("cacheKey must not be blank");
        }
        if (cleanupTimeoutMs <= 0) {
            throw new IllegalArgumentException("cleanupTimeoutMs must be > 0");
        }

        PendingLease pending = new PendingLease(cacheKey);
        VodPrefetchTask active;
        VodPrefetchTask waiting;
        ForegroundReadLease immediate = null;
        synchronized (lock) {
            if (shuttingDown) {
                pending.state = LeaseRequestState.CANCELLED;
                pending.future.completeExceptionally(
                        new IllegalStateException("coordinator is shutting down"));
                return new ForegroundLeaseRequest(this, pending);
            }
            waiting = queued;
            queued = null;
            active = running;
            if (active == null) {
                immediate = createLeaseLocked(cacheKey, ForegroundReadLease.Outcome.GRANTED);
                pending.lease = immediate;
                pending.state = LeaseRequestState.GRANTED;
            } else {
                pendingLeases.add(pending);
                pending.timeout = deadlineScheduler.schedule(
                        () -> timeoutLease(pending), cleanupTimeoutMs, TimeUnit.MILLISECONDS);
            }
        }

        // Cancellation is a signal only. The worker remains the sole owner of DataSource.close().
        if (waiting != null) waiting.cancel();
        if (active != null) active.cancel();
        if (immediate != null) pending.future.complete(immediate);
        return new ForegroundLeaseRequest(this, pending);
    }

    private void timeoutLease(PendingLease pending) {
        ForegroundReadLease lease;
        synchronized (lock) {
            if (pending.state != LeaseRequestState.PENDING
                    || !pendingLeases.remove(pending) || pending.future.isDone()) return;
            permanentlyDisabled = true;
            quarantinedCacheKeys.add(pending.cacheKey);
            lease = createLeaseLocked(pending.cacheKey, ForegroundReadLease.Outcome.BYPASS_REQUIRED);
            pending.lease = lease;
            pending.state = LeaseRequestState.GRANTED;
        }
        pending.future.complete(lease);
    }

    private boolean cancelForegroundLeaseRequest(PendingLease pending) {
        ForegroundReadLease grantedLease = null;
        VodPrefetchTask next = null;
        boolean cancelled = false;
        synchronized (lock) {
            if (pending.state == LeaseRequestState.CANCELLED) return false;
            if (pending.state == LeaseRequestState.PENDING) {
                pendingLeases.remove(pending);
                if (pending.timeout != null) pending.timeout.cancel(false);
                pending.state = LeaseRequestState.CANCELLED;
                cancelled = true;
            } else if (pending.state == LeaseRequestState.GRANTED) {
                pending.state = LeaseRequestState.CANCELLED;
                grantedLease = pending.lease;
                pending.lease = null;
                cancelled = true;
            }
            if (cancelled && running == null && queued != null && pendingLeases.isEmpty()
                    && activeLeaseCount == 0 && !shuttingDown && !permanentlyDisabled) {
                next = queued;
                queued = null;
                running = next;
            }
        }
        if (grantedLease != null) grantedLease.close();
        if (cancelled) {
            pending.future.completeExceptionally(
                    new CancellationException("foreground lease request cancelled"));
        }
        if (next != null) next.start(worker, deadlineScheduler);
        return cancelled;
    }

    private void onTaskTerminated(VodPrefetchTask task) {
        VodPrefetchTask next = null;
        List<PendingLease> grant = new ArrayList<>();
        synchronized (lock) {
            if (task == null) return;
            if (running == task) {
                running = null;
                if (pendingLeases.isEmpty() && activeLeaseCount == 0
                        && !shuttingDown && !permanentlyDisabled && queued != null) {
                    next = queued;
                    queued = null;
                    running = next;
                }
            } else if (queued == task) {
                queued = null;
            }

            if (running == null && queued == null && !pendingLeases.isEmpty()) {
                grant.addAll(pendingLeases);
                pendingLeases.clear();
                for (PendingLease pending : grant) {
                    if (pending.state != LeaseRequestState.PENDING) continue;
                    if (pending.timeout != null) pending.timeout.cancel(false);
                    // Reserve every lease before releasing the lock. Cancellation can
                    // still revoke this grant before its future is delivered.
                    pending.lease = createLeaseLocked(
                            pending.cacheKey, ForegroundReadLease.Outcome.GRANTED);
                    pending.state = LeaseRequestState.GRANTED;
                }
            }
            if (shuttingDown && running == null && queued == null) {
                shutdownCompletion.complete(null);
            }
        }
        for (PendingLease pending : grant) {
            ForegroundReadLease lease;
            synchronized (lock) {
                lease = pending.state == LeaseRequestState.GRANTED ? pending.lease : null;
            }
            if (lease != null) pending.future.complete(lease);
        }
        if (next != null) next.start(worker, deadlineScheduler);
    }

    private ForegroundReadLease createLeaseLocked(
            String cacheKey, ForegroundReadLease.Outcome outcome) {
        activeLeaseCount++;
        return new ForegroundReadLease(outcome, cacheKey, this::releaseLease);
    }

    private ForegroundReadLease createLease(
            String cacheKey, ForegroundReadLease.Outcome outcome) {
        synchronized (lock) {
            return createLeaseLocked(cacheKey, outcome);
        }
    }

    private void releaseLease() {
        synchronized (lock) {
            if (activeLeaseCount > 0) activeLeaseCount--;
        }
    }

    public boolean isCacheKeyQuarantined(String cacheKey) {
        synchronized (lock) { return quarantinedCacheKeys.contains(cacheKey); }
    }

    public boolean isPrefetchPermanentlyDisabled() {
        synchronized (lock) { return permanentlyDisabled; }
    }

    public int activeForegroundLeaseCount() {
        synchronized (lock) { return activeLeaseCount; }
    }

    public int runningTaskCount() {
        synchronized (lock) { return running == null ? 0 : 1; }
    }

    public int queuedTaskCount() {
        synchronized (lock) { return queued == null ? 0 : 1; }
    }

    public CompletionStage<Void> shutdown() {
        VodPrefetchTask active;
        VodPrefetchTask pending;
        List<PendingLease> pendingForeground;
        synchronized (lock) {
            if (shuttingDown) return shutdownCompletion;
            shuttingDown = true;
            active = running;
            pending = queued;
            queued = null;
            pendingForeground = new ArrayList<>(pendingLeases);
            pendingLeases.clear();
            for (PendingLease lease : pendingForeground) {
                if (lease.timeout != null) lease.timeout.cancel(false);
                lease.state = LeaseRequestState.CANCELLED;
            }
            if (active == null && pending == null) shutdownCompletion.complete(null);
        }
        for (PendingLease lease : pendingForeground) {
            lease.future.completeExceptionally(new IllegalStateException("coordinator is shutting down"));
        }
        if (pending != null) pending.cancel();
        if (active != null) active.cancel();
        worker.shutdown();
        deadlineScheduler.shutdown();
        return shutdownCompletion;
    }

    @Override
    public void close() { shutdown(); }

    private static ThreadFactory namedDaemonFactory(String name) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
