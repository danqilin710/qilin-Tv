package com.qilin.playback.engine.vod;

import android.net.Uri;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheSpan;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.datasource.cache.SimpleCache;
import java.io.IOException;
import java.util.NavigableSet;
import java.util.Objects;
import java9.util.concurrent.CompletableFuture;
import java9.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** One independently cancellable CacheWriter operation with its own Call scope and worker cleanup. */
public final class VodPrefetchTask {
    public enum State {
        CREATED, QUEUED, RUNNING, CANCELLING, COMPLETED, CANCELLED, FAILED
    }

    public enum TerminalReason {
        COMPLETED, CANCELLED, DEADLINE_EXCEEDED, BUDGET_EXCEEDED, IO_FAILURE,
        INCOMPLETE_CACHE, CLEANUP_FAILURE
    }

    public static final class Progress {
        private final State state;
        private final long cacheBytesAtAdmission;
        private final long bytesCached;
        private final long newlyCommittedBytes;
        private final long upstreamPayloadBytes;
        private final long remainingBudgetBytes;
        private final boolean activeCall;
        private final boolean callScopeFinished;

        private Progress(State state, long cacheBytesAtAdmission, long bytesCached,
                         long newlyCommittedBytes, long upstreamPayloadBytes,
                         long remainingBudgetBytes, boolean activeCall,
                         boolean callScopeFinished) {
            this.state = state;
            this.cacheBytesAtAdmission = cacheBytesAtAdmission;
            this.bytesCached = bytesCached;
            this.newlyCommittedBytes = newlyCommittedBytes;
            this.upstreamPayloadBytes = upstreamPayloadBytes;
            this.remainingBudgetBytes = remainingBudgetBytes;
            this.activeCall = activeCall;
            this.callScopeFinished = callScopeFinished;
        }

        public State state() { return state; }
        public long cacheBytesAtAdmission() { return cacheBytesAtAdmission; }
        public long bytesCached() { return bytesCached; }
        public long newlyCommittedBytes() { return newlyCommittedBytes; }
        public long upstreamPayloadBytes() { return upstreamPayloadBytes; }
        public long remainingBudgetBytes() { return remainingBudgetBytes; }
        public boolean hasActiveCall() { return activeCall; }
        public boolean callScopeFinished() { return callScopeFinished; }
    }

    public static final class Result {
        private final State state;
        private final TerminalReason reason;
        private final Progress progress;
        private final Throwable failure;

        private Result(State state, TerminalReason reason, Progress progress, Throwable failure) {
            this.state = state;
            this.reason = reason;
            this.progress = progress;
            this.failure = failure;
        }

        public State state() { return state; }
        public TerminalReason reason() { return reason; }
        public Progress progress() { return progress; }
        public Throwable failure() { return failure; }
    }

    private final Object lock = new Object();
    private final VodPrefetchRequest request;
    private final VodPrefetchDataSourceFactory dataSourceFactory;
    private final TaskCallScope callScope;
    private final SimpleCache cache;
    private final Runnable onTerminated;
    private final CompletableFuture<Result> completion = new CompletableFuture<>();
    private final AtomicBoolean terminationNotified = new AtomicBoolean();

    private volatile State state = State.CREATED;
    private volatile CacheWriter writer;
    private volatile VodPrefetchDataSourceFactory.CreatedDataSource created;
    private volatile ScheduledFuture<?> deadlineFuture;
    private volatile long bytesCached;
    private volatile long newlyCommittedBytes;
    private volatile long cacheBytesAtAdmission;
    private volatile long startedNanos;
    private volatile TerminalReason requestedTerminalReason;
    private volatile Throwable workerFailure;
    private boolean started;

    VodPrefetchTask(VodPrefetchRequest request,
                    VodPrefetchDataSourceFactory dataSourceFactory,
                    TaskCallScope callScope,
                    SimpleCache cache,
                    Runnable onTerminated) {
        this.request = Objects.requireNonNull(request, "request");
        this.dataSourceFactory = Objects.requireNonNull(dataSourceFactory, "dataSourceFactory");
        this.callScope = Objects.requireNonNull(callScope, "callScope");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.onTerminated = Objects.requireNonNull(onTerminated, "onTerminated");
    }

    void markQueued() {
        synchronized (lock) {
            if (state == State.CREATED) state = State.QUEUED;
        }
    }

    void start(Executor worker, ScheduledExecutorService deadlineScheduler) {
        synchronized (lock) {
            if (started || isTerminal(state)) return;
            started = true;
            state = State.RUNNING;
            startedNanos = System.nanoTime();
        }
        try {
            // The deadline starts at task admission to the worker, before DataSource
            // and CacheWriter construction, so initialization cannot escape the budget.
            deadlineFuture = deadlineScheduler.schedule(
                    this::cancelForDeadline, request.deadlineMs(), TimeUnit.MILLISECONDS);
            worker.execute(this::runWorker);
        } catch (RuntimeException rejected) {
            ScheduledFuture<?> deadline = deadlineFuture;
            if (deadline != null) deadline.cancel(false);
            finishWithoutWorker(TerminalReason.CLEANUP_FAILURE, rejected);
        }
    }

    private void runWorker() {
        Throwable failure = null;
        TerminalReason reason = TerminalReason.COMPLETED;
        DataSpec dataSpec = new DataSpec.Builder()
                .setUri(Uri.parse(request.vodRequest().sourceUri().toString()))
                .setPosition(request.position())
                .setLength(request.length())
                .setKey(request.vodRequest().cacheKey())
                .build();
        try {
            synchronized (lock) {
                if (state == State.CANCELLING) {
                    reason = requestedTerminalReason == null
                            ? TerminalReason.CANCELLED : requestedTerminalReason;
                    return;
                }
            }
            cacheBytesAtAdmission = countCachedBytes(
                    cache, request.vodRequest().cacheKey(), request.position(), request.length());
            created = dataSourceFactory.create(
                    request.vodRequest(), callScope, request.maxUpstreamPayloadBytes());
            writer = new CacheWriter(
                    created.dataSource(), dataSpec, null,
                    (requestLength, cached, newlyCached) -> {
                        bytesCached = cached;
                        newlyCommittedBytes = newlyCached;
                    });
            writer.cache();
            if (isCancellationRequested()) {
                reason = requestedTerminalReason == null
                        ? TerminalReason.CANCELLED : requestedTerminalReason;
            } else if (!isRangeFullyCached(
                    cache, request.vodRequest().cacheKey(), request.position(), request.length())) {
                reason = TerminalReason.INCOMPLETE_CACHE;
                failure = new IOException("CacheWriter returned before the requested range was fully cached");
            }
        } catch (PrefetchBudgetDataSource.BudgetExceededException exhausted) {
            failure = exhausted;
            reason = TerminalReason.BUDGET_EXCEEDED;
        } catch (IOException | RuntimeException caught) {
            failure = caught;
            if (isCancellationRequested()) {
                reason = requestedTerminalReason == null
                        ? TerminalReason.CANCELLED : requestedTerminalReason;
            } else {
                reason = TerminalReason.IO_FAILURE;
            }
        } finally {
            ScheduledFuture<?> deadline = deadlineFuture;
            if (deadline != null) deadline.cancel(false);
            try {
                if (created != null) created.dataSource().close();
            } catch (IOException | RuntimeException closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
                reason = TerminalReason.CLEANUP_FAILURE;
            } finally {
                callScope.finish();
            }
            if (failure != null && reason == TerminalReason.COMPLETED) {
                reason = TerminalReason.IO_FAILURE;
            }
            complete(reason, failure);
        }
    }

    /** Cancellation signals CacheWriter and the task's real active OkHttp Call; it never closes a DataSource. */
    public void cancel() {
        boolean noWorker;
        synchronized (lock) {
            if (isTerminal(state)) return;
            if (requestedTerminalReason == null) requestedTerminalReason = TerminalReason.CANCELLED;
            state = State.CANCELLING;
            noWorker = !started;
        }
        CacheWriter currentWriter = writer;
        if (currentWriter != null) currentWriter.cancel();
        callScope.cancel();
        if (noWorker) finishWithoutWorker(TerminalReason.CANCELLED, null);
    }

    private void cancelForDeadline() {
        synchronized (lock) {
            if (isTerminal(state)) return;
            requestedTerminalReason = TerminalReason.DEADLINE_EXCEEDED;
            state = State.CANCELLING;
        }
        CacheWriter currentWriter = writer;
        if (currentWriter != null) currentWriter.cancel();
        callScope.cancel();
    }

    private boolean isCancellationRequested() {
        return state == State.CANCELLING || callScope.isCancelled();
    }

    private void finishWithoutWorker(TerminalReason reason, Throwable failure) {
        callScope.cancel();
        callScope.finish();
        complete(reason, failure);
    }

    private void complete(TerminalReason reason, Throwable failure) {
        State terminalState = reason == TerminalReason.COMPLETED
                ? State.COMPLETED
                : (reason == TerminalReason.CANCELLED ? State.CANCELLED : State.FAILED);
        synchronized (lock) {
            if (isTerminal(state)) return;
            state = terminalState;
        }
        // Publish terminal completion only after the coordinator has released this
        // task's scheduler slot and performed any queue handoff.
        if (terminationNotified.compareAndSet(false, true)) onTerminated.run();
        completion.complete(new Result(terminalState, reason, snapshot(), failure));
    }

    public State state() { return state; }

    public Progress progress() { return snapshot(); }

    private Progress snapshot() {
        VodPrefetchDataSourceFactory.CreatedDataSource source = created;
        long transferred = source == null ? 0L : source.upstreamBudget().bytesRead();
        long remaining = Math.max(0L, request.maxUpstreamPayloadBytes() - transferred);
        return new Progress(state, cacheBytesAtAdmission, bytesCached, newlyCommittedBytes,
                transferred, remaining, callScope.hasActiveCall(), callScope.isFinished());
    }

    public CompletionStage<Result> completion() { return completion; }

    private static boolean isTerminal(State value) {
        return value == State.COMPLETED || value == State.CANCELLED || value == State.FAILED;
    }

    private static long countCachedBytes(Cache cache, String key, long position, long length) {
        long end = position + length;
        long total = 0L;
        NavigableSet<CacheSpan> spans = cache.getCachedSpans(key);
        for (CacheSpan span : spans) {
            long overlapStart = Math.max(position, span.position);
            long overlapEnd = Math.min(end, span.position + span.length);
            if (overlapEnd > overlapStart) total += overlapEnd - overlapStart;
        }
        return total;
    }

    private static boolean isRangeFullyCached(Cache cache, String key, long position, long length) {
        long cursor = position;
        long remaining = length;
        while (remaining > 0) {
            long cached = cache.getCachedLength(key, cursor, remaining);
            if (cached <= 0) return false;
            cursor += cached;
            remaining -= cached;
        }
        return true;
    }
}
