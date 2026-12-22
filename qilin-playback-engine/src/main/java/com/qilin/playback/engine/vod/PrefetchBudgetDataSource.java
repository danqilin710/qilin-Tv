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
 * Counts and limits media payload bytes read from an upstream DataSource.
 *
 * <p>This wrapper must sit below CacheDataSource, around the network upstream,
 * so cache hits do not consume the prefetch network-payload budget. The byte
 * count is cumulative across multiple open/close cycles on the same instance,
 * which is required when CacheDataSource fills more than one cache hole.</p>
 *
 * <p>The limit applies to bytes returned by the upstream DataSource. It does
 * not account for HTTP headers, TLS/TCP framing, or bytes read ahead internally
 * by the HTTP stack.</p>
 */
public final class PrefetchBudgetDataSource implements DataSource {
    private final DataSource upstream;
    private final long maxBytes;

    private long bytesRead;
    private boolean budgetExceeded;

    public PrefetchBudgetDataSource(DataSource upstream, long maxBytes) {
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be > 0");
        }
        this.maxBytes = maxBytes;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        return upstream.open(dataSpec);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        Objects.requireNonNull(buffer, "buffer");
        if (offset < 0 || length < 0 || offset > buffer.length - length) {
            throw new IndexOutOfBoundsException("Invalid buffer range");
        }
        if (length == 0) {
            return 0;
        }
        if (budgetExceeded || bytesRead >= maxBytes) {
            budgetExceeded = true;
            throw new BudgetExceededException(maxBytes, bytesRead);
        }

        int allowed = (int) Math.min((long) length, maxBytes - bytesRead);
        int result = upstream.read(buffer, offset, allowed);
        if (result > allowed) {
            throw new IOException("Upstream DataSource returned more bytes than requested");
        }
        if (result > 0) {
            bytesRead += result;
            if (bytesRead > maxBytes) {
                // Defensive invariant; the upstream should never be able to
                // return more than the clamped read length.
                budgetExceeded = true;
                throw new IOException("Prefetch upstream byte budget invariant violated");
            }
        }
        return result;
    }

    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        upstream.close();
    }

    public long bytesRead() {
        return bytesRead;
    }

    public long remainingBytes() {
        return Math.max(0L, maxBytes - bytesRead);
    }

    public long maxBytes() {
        return maxBytes;
    }

    public boolean isBudgetExceeded() {
        return budgetExceeded || bytesRead >= maxBytes;
    }

    /** Indicates that the requested range could not finish within its byte budget. */
    public static final class BudgetExceededException extends IOException {
        private final long maxBytes;
        private final long bytesRead;

        public BudgetExceededException(long maxBytes, long bytesRead) {
            super("Prefetch byte budget exhausted: " + bytesRead + "/" + maxBytes);
            this.maxBytes = maxBytes;
            this.bytesRead = bytesRead;
        }

        public long maxBytes() {
            return maxBytes;
        }

        public long bytesRead() {
            return bytesRead;
        }
    }
}
