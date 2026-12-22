package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.SimpleCache;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java9.util.concurrent.CompletableFuture;
import java9.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.OkHttpClient;

/**
 * Application-scoped admission/lifecycle coordinator. The supplied SimpleCache
 * and OkHttpClient are borrowed dependencies and are never released here.
 */
public final class VodReadCoordinator implements AutoCloseable {
    private final Object lock = new Object();
    private final SimpleCache sharedCache;
    private final OkHttpClient sharedClient;
    private final VodDataSourceFactory dataSourceFactory;
    private final Set<VodReadSession> activeSessions = Collections.newSetFromMap(
            new ConcurrentHashMap<VodReadSession, Boolean>());
    private boolean shuttingDown;
    private Throwable cleanupFailure;

    public VodReadCoordinator(SimpleCache sharedCache, OkHttpClient sharedClient) {
        this.sharedCache = java.util.Objects.requireNonNull(sharedCache, "sharedCache");
        this.sharedClient = java.util.Objects.requireNonNull(sharedClient, "sharedClient");
        this.dataSourceFactory = new VodDataSourceFactory(sharedCache, sharedClient);
    }

    // Package-private: production foreground reads must enter through
    // VodPlaybackReadCoordinator so a ForegroundReadLease cannot be skipped.
    VodReadSession openRead(VodRequest request) {
        return openReadInternal(request, null, null);
    }

    VodReadSession openRead(VodRequest request, VodReadSession.DataSourceProvider provider) {
        return openReadInternal(request, null,
                java.util.Objects.requireNonNull(provider, "provider"));
    }

    // Package-private seam for deterministic session-cleanup tests.
    VodReadSession openReadForTest(VodRequest request, DataSource dataSource) {
        return openReadInternal(request,
                java.util.Objects.requireNonNull(dataSource, "dataSource"), null);
    }

    private VodReadSession openReadInternal(
            VodRequest request, DataSource injectedDataSource,
            VodReadSession.DataSourceProvider provider) {
        java.util.Objects.requireNonNull(request, "request");
        synchronized (lock) {
            if (shuttingDown || cleanupFailure != null) {
                throw new IllegalStateException("VOD read coordinator is shutting down after cleanup failure",
                        cleanupFailure);
            }

            TaskCallScope scope = new TaskCallScope(sharedClient);
            final VodReadSession[] holder = new VodReadSession[1];
            Runnable onTerminated = () -> activeSessions.remove(holder[0]);
            VodReadSession session;
            if (injectedDataSource != null) {
                session = new VodReadSession(request, dataSourceFactory, scope, onTerminated,
                        this::onSessionCleanupFailure, injectedDataSource);
            } else if (provider != null) {
                session = new VodReadSession(request, provider, scope, onTerminated,
                        this::onSessionCleanupFailure);
            } else {
                session = new VodReadSession(request, dataSourceFactory, scope, onTerminated,
                        this::onSessionCleanupFailure);
            }
            holder[0] = session;
            activeSessions.add(session);
            return session;
        }
    }

    private void onSessionCleanupFailure(Throwable failure) {
        synchronized (lock) {
            if (cleanupFailure == null) cleanupFailure = failure;
            shuttingDown = true;
        }
    }

    public int activeSessionCount() {
        return activeSessions.size();
    }

    /**
     * Stops admission and signals every active session. Completion waits for
     * each owning worker to close its DataSource and finish its Call scope.
     */
    public CompletionStage<Void> shutdown() {
        ArrayList<VodReadSession> snapshot;
        Throwable priorCleanupFailure;
        synchronized (lock) {
            shuttingDown = true;
            snapshot = new ArrayList<>(activeSessions);
            priorCleanupFailure = cleanupFailure;
        }
        for (VodReadSession session : snapshot) {
            session.cancel();
        }
        CompletableFuture<?>[] completions = new CompletableFuture<?>[snapshot.size()];
        for (int i = 0; i < snapshot.size(); i++) {
            completions[i] = snapshot.get(i).completion().toCompletableFuture();
        }
        CompletableFuture<Void> all = CompletableFuture.allOf(completions);
        if (priorCleanupFailure == null) return all;
        CompletableFuture<Void> failedShutdown = new CompletableFuture<>();
        all.whenComplete((ignored, activeFailure) -> {
            Throwable failure = priorCleanupFailure;
            if (activeFailure != null && activeFailure != failure) {
                failure.addSuppressed(activeFailure);
            }
            failedShutdown.completeExceptionally(failure);
        });
        return failedShutdown;
    }

    @Override
    public void close() {
        // Non-blocking: callers may observe shutdown() to await worker cleanup.
        shutdown();
    }

    /** The coordinator borrows this cache; lifecycle remains with the application owner. */
    SimpleCache borrowedCache() {
        return sharedCache;
    }

    /** The coordinator borrows this client; lifecycle remains with the application owner. */
    OkHttpClient borrowedClient() {
        return sharedClient;
    }
}
