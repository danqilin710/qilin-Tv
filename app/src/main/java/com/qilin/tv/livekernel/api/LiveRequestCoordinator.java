package com.qilin.tv.livekernel.api;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Latest-request-wins coordinator for live URL resolution.
 *
 * <p>This class does not create a player, open a DataSource, or perform network
 * I/O itself. The supplied Resolver owns the resolution operation and must
 * honor thread interruption where its underlying API permits it.</p>
 *
 * <p>Callbacks run on the supplied callback executor. The default constructor
 * uses a direct executor; Android callers that update UI must provide a main
 * thread executor.</p>
 */
public final class LiveRequestCoordinator implements AutoCloseable {
    public interface Resolver {
        LivePlaybackRequest resolve() throws Exception;
    }

    public interface Callback {
        void onResolved(long requestId, LivePlaybackRequest request);
        void onFailed(long requestId, Throwable error);
        void onTimeout(long requestId);
    }

    private static final long DEFAULT_TIMEOUT_MS = 15_000L;

    private final ExecutorService workers;
    private final ScheduledExecutorService timer;
    private final Executor callbackExecutor;
    private final boolean ownsExecutors;

    private long nextRequestId = 1L;
    private RequestToken current;
    private boolean closed;

    /** Creates a coordinator with daemon worker/timer threads and direct callbacks. */
    public LiveRequestCoordinator() {
        this(Executors.newCachedThreadPool(namedFactory("qilin-live-resolve")),
                Executors.newSingleThreadScheduledExecutor(namedFactory("qilin-live-timeout")),
                Runnable::run, true);
    }

    /**
     * Injection constructor for tests and integration.
     * Executors are shut down by close() because this coordinator owns their lifecycle.
     */
    public LiveRequestCoordinator(
            ExecutorService workers,
            ScheduledExecutorService timer,
            Executor callbackExecutor
    ) {
        this(workers, timer, callbackExecutor, false);
    }

    private LiveRequestCoordinator(
            ExecutorService workers,
            ScheduledExecutorService timer,
            Executor callbackExecutor,
            boolean ownsExecutors
    ) {
        if (workers == null || timer == null || callbackExecutor == null) {
            throw new IllegalArgumentException("Executors must not be null");
        }
        this.workers = workers;
        this.timer = timer;
        this.callbackExecutor = callbackExecutor;
        this.ownsExecutors = ownsExecutors;
    }

    /** Starts a new latest-wins resolution request and returns its opaque ID. */
    public synchronized long submit(Resolver resolver, long timeoutMs, Callback callback) {
        if (closed) {
            throw new IllegalStateException("Coordinator is closed");
        }
        if (resolver == null || callback == null) {
            throw new IllegalArgumentException("Resolver and callback must not be null");
        }
        if (timeoutMs <= 0L) {
            throw new IllegalArgumentException("timeoutMs must be greater than zero");
        }

        cancelCurrentLocked();
        final RequestToken token = new RequestToken(nextRequestId++);
        current = token;
        token.timeout = timer.schedule(
                () -> finishTimeout(token, callback),
                timeoutMs,
                TimeUnit.MILLISECONDS
        );
        token.work = workers.submit(() -> {
            try {
                LivePlaybackRequest result = resolver.resolve();
                if (result == null) {
                    throw new IllegalStateException("Resolver returned no playback request");
                }
                finishResolved(token, result, callback);
            } catch (Throwable error) {
                if (!(error instanceof InterruptedException)) {
                    finishFailed(token, error, callback);
                }
                if (Thread.currentThread().isInterrupted()) Thread.currentThread().interrupt();
            }
        });
        return token.id;
    }

    /** Uses the conservative default timeout. */
    public long submit(Resolver resolver, Callback callback) {
        return submit(resolver, DEFAULT_TIMEOUT_MS, callback);
    }

    /** Cancels only the currently active request when its ID matches. */
    public synchronized boolean cancel(long requestId) {
        if (current == null || current.id != requestId || current.terminal) {
            return false;
        }
        cancelCurrentLocked();
        return true;
    }

    public synchronized long getCurrentRequestId() {
        return current == null ? 0L : current.id;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            cancelCurrentLocked();
        }
        if (ownsExecutors) {
            workers.shutdownNow();
            timer.shutdownNow();
        }
    }

    private void finishResolved(
            RequestToken token,
            LivePlaybackRequest request,
            Callback callback
    ) {
        if (!markTerminal(token)) return;
        dispatchIfCurrent(token, () -> callback.onResolved(token.id, request));
    }

    private void finishFailed(
            RequestToken token,
            Throwable error,
            Callback callback
    ) {
        if (!markTerminal(token)) return;
        dispatchIfCurrent(token, () -> callback.onFailed(token.id, error));
    }

    private void finishTimeout(RequestToken token, Callback callback) {
        if (!markTerminal(token)) return;
        Future<?> work = token.work;
        if (work != null) work.cancel(true);
        dispatchIfCurrent(token, () -> callback.onTimeout(token.id));
    }

    private synchronized boolean markTerminal(RequestToken token) {
        if (closed || current != token || token.terminal) return false;
        token.terminal = true;
        if (token.timeout != null) token.timeout.cancel(false);
        return true;
    }

    private void dispatchIfCurrent(RequestToken token, Runnable callback) {
        try {
            callbackExecutor.execute(() -> {
                synchronized (LiveRequestCoordinator.this) {
                    if (closed || current != token || !token.terminal) return;
                }
                callback.run();
            });
        } catch (RuntimeException ignored) {
            // A rejected callback must not resurrect or alter request state.
        }
    }

    /** Must be called while holding this coordinator's monitor. */
    private void cancelCurrentLocked() {
        RequestToken previous = current;
        current = null;
        if (previous == null || previous.terminal) return;
        previous.terminal = true;
        if (previous.timeout != null) previous.timeout.cancel(false);
        if (previous.work != null) previous.work.cancel(true);
    }

    private static ThreadFactory namedFactory(String prefix) {
        return new ThreadFactory() {
            private int index;

            @Override
            public synchronized Thread newThread(Runnable task) {
                Thread thread = new Thread(task, prefix + "-" + (++index));
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    private static final class RequestToken {
        final long id;
        volatile boolean terminal;
        volatile Future<?> work;
        volatile ScheduledFuture<?> timeout;

        RequestToken(long id) {
            this.id = id;
        }
    }
}
