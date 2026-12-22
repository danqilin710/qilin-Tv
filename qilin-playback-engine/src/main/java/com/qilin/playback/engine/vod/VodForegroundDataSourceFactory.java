package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import android.net.Uri;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Creates the single foreground DataSource path after a ForegroundReadLease has
 * been granted. Both cache-backed and cache-bypass reads remain lease-bound.
 */
public final class VodForegroundDataSourceFactory {
    private final VodDataSourceFactory cacheFactory;
    private final DataSource.Factory testCacheFactory;
    private final VodForegroundBypassDataSourceFactory bypassFactory;

    public VodForegroundDataSourceFactory(
            VodDataSourceFactory cacheFactory,
            VodForegroundBypassDataSourceFactory bypassFactory) {
        this.cacheFactory = Objects.requireNonNull(cacheFactory, "cacheFactory");
        this.testCacheFactory = null;
        this.bypassFactory = Objects.requireNonNull(bypassFactory, "bypassFactory");
    }

    // Package-private seam for deterministic lease/cleanup tests.
    VodForegroundDataSourceFactory(
            DataSource.Factory testCacheFactory,
            VodForegroundBypassDataSourceFactory bypassFactory) {
        this.cacheFactory = null;
        this.testCacheFactory = Objects.requireNonNull(testCacheFactory, "testCacheFactory");
        this.bypassFactory = Objects.requireNonNull(bypassFactory, "bypassFactory");
    }

    VodReadSession.DataSourceBinding create(
            ForegroundReadLease lease, VodRequest request, TaskCallScope callScope) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(callScope, "callScope");
        if (lease.isClosed()) {
            throw new IllegalStateException("Foreground lease is already closed");
        }
        if (!lease.cacheKey().equals(request.cacheKey())) {
            throw new IllegalArgumentException("Foreground lease cache key does not match the request");
        }

        if (lease.requiresCacheBypass()) {
            DataSource bypass = bypassFactory.createDataSource(lease, request, callScope);
            return new VodReadSession.DataSourceBinding(request, bypass);
        }

        // Reserve the lease before freshness preflight or DataSource construction.
        // This closes the gap in which speculative prefetch could otherwise resume.
        ForegroundReadLease.DataSourceUse use = lease.attachDataSource();
        try {
            if (testCacheFactory != null) {
                return new VodReadSession.DataSourceBinding(
                        request, new LeaseBoundDataSource(
                                testCacheFactory.createDataSource(), use));
            }
            VodRequest resolved = cacheFactory.resolveFreshness(request, callScope);
            DataSource delegate = cacheFactory.createDataSource(resolved, callScope);
            return new VodReadSession.DataSourceBinding(
                    resolved, new LeaseBoundDataSource(delegate, use));
        } catch (RuntimeException | Error failure) {
            use.close();
            throw failure;
        }
    }

    /**
     * A failed delegate close deliberately retains its lease attachment. The
     * session completion callback releases the lease only after all cleanup succeeds.
     */
    private static final class LeaseBoundDataSource implements DataSource {
        private final DataSource delegate;
        private final ForegroundReadLease.DataSourceUse use;
        private boolean delegateClosed;

        LeaseBoundDataSource(DataSource delegate, ForegroundReadLease.DataSourceUse use) {
            this.delegate = delegate;
            this.use = use;
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            use.ensureActive();
            return delegate.open(dataSpec);
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            use.ensureActive();
            return delegate.read(buffer, offset, length);
        }

        @Override public Uri getUri() {
            use.ensureActive();
            return delegate.getUri();
        }

        @Override public Map<String, List<String>> getResponseHeaders() {
            use.ensureActive();
            return delegate.getResponseHeaders();
        }

        @Override public void addTransferListener(TransferListener listener) {
            use.ensureActive();
            delegate.addTransferListener(listener);
        }

        @Override public void close() throws IOException {
            if (delegateClosed) return;
            delegate.close();
            delegateClosed = true;
            use.close();
        }
    }
}
