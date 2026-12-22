package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import java.util.Objects;
import okhttp3.OkHttpClient;

/**
 * Builds an A2-only prefetch chain.
 *
 * <p>Prefetch is deliberately restricted to immutable, explicitly versioned
 * representations. This avoids A1's mutable-source HEAD/Range freshness probe,
 * whose one-byte fallback is outside the prefetch media-payload budget.
 */
public final class VodPrefetchDataSourceFactory {
    private final SimpleCache sharedCache;
    private final DataSource.Factory upstreamFactory;
    private final VodUpstreamFactory injectedUpstreamFactory;

    public VodPrefetchDataSourceFactory(SimpleCache sharedCache, OkHttpClient sharedClient) {
        this(sharedCache, new OkHttpDataSource.Factory(
                Objects.requireNonNull(sharedClient, "sharedClient")));
    }

    /** Injects a request-aware host upstream for shared-buffer prefetch reads. */
    public VodPrefetchDataSourceFactory(
            SimpleCache sharedCache, VodUpstreamFactory upstreamFactory) {
        this.sharedCache = Objects.requireNonNull(sharedCache, "sharedCache");
        this.upstreamFactory = null;
        this.injectedUpstreamFactory = Objects.requireNonNull(upstreamFactory, "upstreamFactory");
    }

    VodPrefetchDataSourceFactory(
            SimpleCache sharedCache, DataSource.Factory upstreamFactory) {
        this.sharedCache = Objects.requireNonNull(sharedCache, "sharedCache");
        this.upstreamFactory = Objects.requireNonNull(upstreamFactory, "upstreamFactory");
        this.injectedUpstreamFactory = null;
    }

    /**
     * Creates a cache-backed source whose upstream payload reads share one cumulative budget.
     * The returned budget counter excludes cache hits because it wraps only the upstream source.
     */
    public CreatedDataSource create(
            VodRequest request, TaskCallScope callScope, long maxUpstreamPayloadBytes) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(callScope, "callScope");
        if (request.representationRevision() == null
                || request.freshnessPolicy() != VodRequest.FreshnessPolicy.IMMUTABLE_VERSIONED) {
            throw new IllegalArgumentException(
                    "A2 prefetch requires an explicit immutable representationRevision");
        }
        if (maxUpstreamPayloadBytes <= 0) {
            throw new IllegalArgumentException("maxUpstreamPayloadBytes must be > 0");
        }

        DataSource upstream;
        if (injectedUpstreamFactory != null) {
            upstream = Objects.requireNonNull(
                    injectedUpstreamFactory.createDataSource(
                            request, VodUpstreamFactory.Purpose.PREFETCH, callScope),
                    "injected prefetch DataSource");
        } else if (upstreamFactory instanceof OkHttpDataSource.Factory) {
            upstream = new OkHttpDataSource.Factory(callScope)
                    .setDefaultRequestProperties(request.headers())
                    .createDataSource();
        } else {
            upstream = upstreamFactory.createDataSource();
        }
        PrefetchBudgetDataSource budgetedUpstream =
                new PrefetchBudgetDataSource(upstream, maxUpstreamPayloadBytes);

        CacheDataSource cacheBacked = new CacheDataSource.Factory()
                .setCache(sharedCache)
                .setCacheKeyFactory(dataSpec -> request.cacheKey())
                .setUpstreamDataSourceFactory(() -> budgetedUpstream)
                .createDataSource();

        return new CreatedDataSource(cacheBacked, budgetedUpstream);
    }

    /** Both handles belong to one prefetch task; the worker closes dataSource(). */
    public static final class CreatedDataSource {
        private final CacheDataSource dataSource;
        private final PrefetchBudgetDataSource upstreamBudget;

        private CreatedDataSource(
                CacheDataSource dataSource, PrefetchBudgetDataSource upstreamBudget) {
            this.dataSource = dataSource;
            this.upstreamBudget = upstreamBudget;
        }

        public CacheDataSource dataSource() {
            return dataSource;
        }

        public PrefetchBudgetDataSource upstreamBudget() {
            return upstreamBudget;
        }
    }
}
