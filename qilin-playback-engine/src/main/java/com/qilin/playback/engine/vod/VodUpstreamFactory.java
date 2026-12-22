package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;

/**
 * Host injection point for media-byte reads used by the VOD Engine.
 *
 * <p>The factory must return a new DataSource for every call. Implementations may
 * share an upstream producer across FOREGROUND and PREFETCH readers, but each
 * returned DataSource must own an independent read cursor. Closing one DataSource
 * releases only that reader; it must not cancel a producer still used by another
 * reader. FOREGROUND_BYPASS is intentionally a separate isolation domain and must
 * not join the ordinary foreground/prefetch producer or Engine cache path.
 *
 * <p>The host is responsible for applying VodRequest headers, byte-range semantics,
 * response metadata, and cancellation/cleanup behavior. Engine freshness probes
 * remain on the Engine-owned OkHttp client and are not routed through this factory.
 */
public interface VodUpstreamFactory {
    enum Purpose {
        FOREGROUND,
        PREFETCH,
        FOREGROUND_BYPASS
    }

    /**
     * Creates one independent Media3 DataSource for the requested read purpose.
     * The returned source is closed by the Engine's existing session/task owner.
     */
    DataSource createDataSource(VodRequest request, Purpose purpose);

    /**
     * Creates an upstream source bound to the owning task's cancellation scope.
     * Cancellation closes only this DataSource/reader; a shared producer remains
     * alive while any other reader is attached.
     */
    default DataSource createDataSource(
            VodRequest request, Purpose purpose, TaskCallScope callScope) {
        DataSource delegate = createDataSource(request, purpose);
        return new TaskScopedDataSource(delegate, callScope);
    }
}
