package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import android.net.Uri;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import okhttp3.OkHttpClient;

/**
 * Foreground-only network path for a quarantined cache key.
 * This factory deliberately has no SimpleCache dependency and cannot read or write CacheSpan.
 */
public final class VodForegroundBypassDataSourceFactory {
    private final OkHttpClient client;
    private final VodUpstreamFactory injectedUpstreamFactory;

    public VodForegroundBypassDataSourceFactory(OkHttpClient client) {
        this(client, null);
    }

    /** Uses an isolated host upstream for foreground cache-bypass reads. */
    public VodForegroundBypassDataSourceFactory(
            OkHttpClient client, VodUpstreamFactory upstreamFactory) {
        this.client = Objects.requireNonNull(client, "client");
        this.injectedUpstreamFactory = upstreamFactory;
    }

    public DataSource createDataSource(
            ForegroundReadLease lease, VodRequest request, TaskCallScope callScope) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(callScope, "callScope");
        if (lease.isClosed()) {
            throw new IllegalStateException("Foreground lease is already closed");
        }
        if (!lease.requiresCacheBypass()) {
            throw new IllegalArgumentException("Foreground lease does not require cache bypass");
        }
        if (!lease.cacheKey().equals(request.cacheKey())) {
            throw new IllegalArgumentException("Foreground lease cache key does not match the request");
        }
        if (request.representationRevision() == null
                || request.freshnessPolicy() != VodRequest.FreshnessPolicy.IMMUTABLE_VERSIONED) {
            throw new IllegalArgumentException(
                    "Foreground cache bypass requires an immutable versioned representation");
        }

        ForegroundReadLease.DataSourceUse use = lease.attachDataSource();
        try {
            DataSource upstream = injectedUpstreamFactory == null
                    ? new OkHttpDataSource.Factory(callScope)
                            .setDefaultRequestProperties(request.headers())
                            .createDataSource()
                    : Objects.requireNonNull(
                            injectedUpstreamFactory.createDataSource(
                                    request, VodUpstreamFactory.Purpose.FOREGROUND_BYPASS, callScope),
                            "injected bypass DataSource");
            return new LeaseBoundDataSource(upstream, use);
        } catch (RuntimeException failure) {
            use.close();
            throw failure;
        }
    }

    /** Exposes the injected client for diagnostics without transferring ownership. */
    OkHttpClient sharedClient() { return client; }

    /**
     * Keeps the lease occupied for the complete upstream DataSource lifetime.
     * A failed delegate close deliberately retains the lease so prefetch cannot resume
     * while resource cleanup is uncertain; callers may retry close.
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
