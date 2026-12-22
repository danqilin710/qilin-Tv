package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import java.io.IOException;
import java.util.Objects;
import java9.util.concurrent.CompletableFuture;
import java9.util.concurrent.CompletionStage;
import java9.util.function.Consumer;

/** One serial DataSource lifecycle and its task-scoped cancellation handle. */
public final class VodReadSession {
    public enum State {
        CREATED, ACTIVE, CANCELLING, COMPLETED, CANCELLED, FAILED
    }

    private volatile VodRequest request;
    private final VodDataSourceFactory dataSourceFactory;
    private final DataSourceProvider customDataSourceProvider;
    private final TaskCallScope callScope;
    private final Runnable onTerminated;
    private final Consumer<Throwable> onCleanupFailure;
    private final CompletableFuture<Void> completion = new CompletableFuture<>();
    private final CompletableFuture<Void> cleanupCompletion = new CompletableFuture<>();

    private volatile State state = State.CREATED;
    private volatile boolean cancelled;
    private DataSource dataSource;
    private Thread ownerThread;
    private Throwable readFailure;
    private Throwable cancellationFailure;
    private boolean closed;
    private boolean creatingDataSource;

    VodReadSession(
            VodRequest request,
            VodDataSourceFactory dataSourceFactory,
            TaskCallScope callScope,
            Runnable onTerminated) {
        this(request, dataSourceFactory, callScope, onTerminated, failure -> { });
    }

    VodReadSession(
            VodRequest request,
            VodDataSourceFactory dataSourceFactory,
            TaskCallScope callScope,
            Runnable onTerminated,
            Consumer<Throwable> onCleanupFailure) {
        this.request = Objects.requireNonNull(request, "request");
        this.dataSourceFactory = Objects.requireNonNull(dataSourceFactory, "dataSourceFactory");
        this.customDataSourceProvider = null;
        this.callScope = Objects.requireNonNull(callScope, "callScope");
        this.onTerminated = Objects.requireNonNull(onTerminated, "onTerminated");
        this.onCleanupFailure = Objects.requireNonNull(onCleanupFailure, "onCleanupFailure");
    }

    VodReadSession(
            VodRequest request,
            DataSourceProvider dataSourceProvider,
            TaskCallScope callScope,
            Runnable onTerminated,
            Consumer<Throwable> onCleanupFailure) {
        this.request = Objects.requireNonNull(request, "request");
        this.dataSourceFactory = null;
        this.customDataSourceProvider = Objects.requireNonNull(dataSourceProvider, "dataSourceProvider");
        this.callScope = Objects.requireNonNull(callScope, "callScope");
        this.onTerminated = Objects.requireNonNull(onTerminated, "onTerminated");
        this.onCleanupFailure = Objects.requireNonNull(onCleanupFailure, "onCleanupFailure");
    }

    // Package-private injection seam for deterministic cleanup-failure tests.
    VodReadSession(
            VodRequest request,
            VodDataSourceFactory dataSourceFactory,
            TaskCallScope callScope,
            Runnable onTerminated,
            DataSource dataSource) {
        this(request, dataSourceFactory, callScope, onTerminated, failure -> { }, dataSource);
    }

    VodReadSession(
            VodRequest request,
            VodDataSourceFactory dataSourceFactory,
            TaskCallScope callScope,
            Runnable onTerminated,
            Consumer<Throwable> onCleanupFailure,
            DataSource dataSource) {
        this(request, dataSourceFactory, callScope, onTerminated, onCleanupFailure);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    public VodRequest request() {
        return request;
    }

    /**
     * Returns the session's sole DataSource. Call this on the worker that will
     * perform open/read and later invoke closeFromWorker().
     */
    public DataSource dataSource() {
        synchronized (this) {
            if (closed) throw new IllegalStateException("Read session is already closed");
            if (ownerThread == null) {
                ownerThread = Thread.currentThread();
            } else if (ownerThread != Thread.currentThread()) {
                throw new IllegalStateException("DataSource must be accessed by its owning worker");
            }
            if (state == State.CREATED) state = cancelled ? State.CANCELLING : State.ACTIVE;
            if (dataSource != null) return dataSource;
            if (creatingDataSource) {
                throw new IllegalStateException("DataSource creation is already in progress");
            }
            creatingDataSource = true;
        }

        // Do not hold the session monitor during network preflight. The cancelling
        // thread must remain able to signal the currently registered probe Call.
        try {
            DataSourceBinding binding;
            if (customDataSourceProvider != null) {
                binding = customDataSourceProvider.create(request, callScope);
            } else {
                VodRequest resolved = dataSourceFactory.resolveFreshness(request, callScope);
                binding = new DataSourceBinding(
                        resolved, dataSourceFactory.createDataSource(resolved, callScope));
            }
            synchronized (this) {
                request = binding.request;
                dataSource = binding.dataSource;
                creatingDataSource = false;
                return dataSource;
            }
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                creatingDataSource = false;
            }
            throw failure;
        }
    }

    /** Signals cancellation only. The worker remains responsible for close/cleanup. */
    public void cancel() {
        boolean finishBeforeWorkerStarts = false;
        synchronized (this) {
            if (closed || state == State.COMPLETED || state == State.CANCELLED
                    || state == State.FAILED) return;
            cancelled = true;
            state = State.CANCELLING;
            // A load can be cancelled after its session is created but before
            // Loader ever starts the worker. In that case no DataSource exists
            // and there is no worker-owned resource to close.
            if (ownerThread == null && dataSource == null) {
                closed = true;
                finishBeforeWorkerStarts = true;
            }
        }
        Throwable cancellationFailure = null;
        try {
            callScope.cancel();
        } catch (RuntimeException | Error failure) {
            cancellationFailure = failure;
        }
        if (finishBeforeWorkerStarts) {
            Throwable cleanupFailure = finishCleanup(cancellationFailure);
            publishTerminal(cleanupFailure, true);
            rethrowUnchecked(cleanupFailure);
            return;
        }
        if (cancellationFailure != null) {
            synchronized (this) {
                if (this.cancellationFailure == null) this.cancellationFailure = cancellationFailure;
            }
            rethrowUnchecked(cancellationFailure);
        }
    }

    /** Records a worker-side read/open failure; cleanup still occurs in closeFromWorker(). */
    public synchronized void recordFailure(Throwable failure) {
        if (failure == null) return;
        if (readFailure == null) readFailure = failure;
        if (!cancelled) state = State.FAILED;
    }

    /**
     * Closes the DataSource on its owning worker and publishes exactly one terminal
     * result, even when close or later cleanup callbacks fail.
     */
    public void closeFromWorker() throws IOException {
        DataSource source;
        Throwable priorFailure;
        Throwable priorCancellationFailure;
        synchronized (this) {
            if (closed) return;
            if (ownerThread != null && ownerThread != Thread.currentThread()) {
                throw new IllegalStateException("Only the DataSource-owning worker may close this session");
            }
            if (ownerThread == null) ownerThread = Thread.currentThread();
            closed = true;
            source = dataSource;
            priorFailure = readFailure;
            priorCancellationFailure = cancellationFailure;
        }

        Throwable cleanupFailure = null;
        try {
            if (source != null) source.close();
        } catch (IOException | RuntimeException | Error failure) {
            cleanupFailure = failure;
        }
        cleanupFailure = finishCleanup(cleanupFailure);

        // A read/open exception delivered after Call.cancel() is the expected
        // interruption path, not a failed playback session. A failure thrown
        // by the cancellation operation itself remains terminal.
        Throwable terminalFailure = cancelled ? priorCancellationFailure : priorFailure;
        if (cleanupFailure != null) {
            if (terminalFailure == null) terminalFailure = cleanupFailure;
            else addSuppressedSafely(terminalFailure, cleanupFailure);
        }
        publishTerminal(terminalFailure, cancelled);

        // Preserve the DataSource/cleanup exception contract for the worker while
        // ensuring completion and deregistration have already been published.
        rethrowCloseFailure(cleanupFailure);
    }

    /**
     * Always attempts both scope finalization and coordinator deregistration.
     * The first cleanup error remains primary; later errors are suppressed.
     */
    private Throwable finishCleanup(Throwable failure) {
        try {
            callScope.finish();
        } catch (RuntimeException | Error finishFailure) {
            failure = combine(failure, finishFailure);
        }
        try {
            onTerminated.run();
        } catch (RuntimeException | Error terminationFailure) {
            failure = combine(failure, terminationFailure);
        }
        if (failure != null) {
            try {
                onCleanupFailure.accept(failure);
            } catch (RuntimeException | Error notificationFailure) {
                failure = combine(failure, notificationFailure);
            }
        }
        if (failure == null) cleanupCompletion.complete(null);
        else cleanupCompletion.completeExceptionally(failure);
        return failure;
    }

    private void publishTerminal(Throwable failure, boolean wasCancelled) {
        synchronized (this) {
            state = failure != null ? State.FAILED
                    : (wasCancelled ? State.CANCELLED : State.COMPLETED);
        }
        if (failure != null) completion.completeExceptionally(failure);
        else completion.complete(null);
    }

    private static Throwable combine(Throwable primary, Throwable secondary) {
        if (primary == null) return secondary;
        addSuppressedSafely(primary, secondary);
        return primary;
    }

    private static void addSuppressedSafely(Throwable primary, Throwable secondary) {
        if (primary != secondary) primary.addSuppressed(secondary);
    }

    private static void rethrowCloseFailure(Throwable failure) throws IOException {
        if (failure == null) return;
        if (failure instanceof IOException) throw (IOException) failure;
        rethrowUnchecked(failure);
    }

    private static void rethrowUnchecked(Throwable failure) {
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure instanceof Error) throw (Error) failure;
    }

    interface DataSourceProvider {
        DataSourceBinding create(VodRequest request, TaskCallScope callScope);
    }

    static final class DataSourceBinding {
        final VodRequest request;
        final DataSource dataSource;

        DataSourceBinding(VodRequest request, DataSource dataSource) {
            this.request = Objects.requireNonNull(request, "request");
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }
    }

    public CompletionStage<Void> completion() {
        return completion;
    }

    /**
     * Completes successfully when DataSource.close(), CallScope.finish(), and
     * coordinator deregistration all succeed, even if the read itself failed.
     */
    public CompletionStage<Void> cleanupCompletion() {
        return cleanupCompletion;
    }

    public State state() {
        return state;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    TaskCallScope callScope() {
        return callScope;
    }
}
