package com.qilin.playback.engine.vod;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Binds one DataSource reader to its task cancellation scope.
 *
 * <p>Closing this wrapper releases only its delegate. If the delegate is a
 * Buffer reader, the Buffer adapter decides whether the shared producer still
 * has other readers and cancels it only when the last reader leaves.
 */
final class TaskScopedDataSource implements DataSource {
    private final DataSource delegate;
    @Nullable private final TaskCallScope callScope;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Runnable cancellationListener = this::closeQuietly;

    TaskScopedDataSource(DataSource delegate, @Nullable TaskCallScope callScope) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.callScope = callScope;
        if (callScope != null) {
            callScope.addCancellationListener(cancellationListener);
        }
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        ensureOpen();
        return delegate.open(dataSpec);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        ensureOpen();
        return delegate.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public android.net.Uri getUri() {
        return delegate.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return delegate.getResponseHeaders();
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        delegate.addTransferListener(transferListener);
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        if (callScope != null) {
            callScope.removeCancellationListener(cancellationListener);
        }
        delegate.close();
    }

    private void ensureOpen() throws IOException {
        if (closed.get()) throw new IOException("task-scoped DataSource is closed");
    }

    private void closeQuietly() {
        try {
            close();
        } catch (IOException ignored) {
            // Cancellation is best-effort; the owning task still observes its cancel state.
        }
    }
}
