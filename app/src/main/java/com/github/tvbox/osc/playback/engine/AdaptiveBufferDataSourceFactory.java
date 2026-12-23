package com.github.tvbox.osc.playback.engine;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.TaskCallScope;
import com.qilin.playback.engine.vod.VodUpstreamFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import okhttp3.Call;

/**
 * Creates a buffer-backed upstream DataSource per HLS/DASH load.
 * DataSpec.uri is authoritative for manifests, segments, initialization data and keys.
 *
 * <p>Each open gets its own TaskCallScope because the Engine scope permits one active
 * OkHttp Call. Media3 may load different adaptive tracks concurrently. The media-item
 * scope is only the parent cancellation boundary and cancels every child load.
 */
final class AdaptiveBufferDataSourceFactory implements DataSource.Factory {
    private final VodUpstreamFactory upstreamFactory;
    private final VodRequest baseRequest;
    private final TaskCallScope parentCallScope;
    private final Call.Factory callFactory;

    AdaptiveBufferDataSourceFactory(
            VodUpstreamFactory upstreamFactory,
            VodRequest baseRequest,
            TaskCallScope parentCallScope,
            Call.Factory callFactory) {
        if (upstreamFactory == null || baseRequest == null
                || parentCallScope == null || callFactory == null) {
            throw new IllegalArgumentException(
                    "upstreamFactory/baseRequest/parentCallScope/callFactory must not be null");
        }
        this.upstreamFactory = upstreamFactory;
        this.baseRequest = baseRequest;
        this.parentCallScope = parentCallScope;
        this.callFactory = callFactory;
    }

    @Override
    public DataSource createDataSource() {
        return new AdaptiveDataSource();
    }

    private final class AdaptiveDataSource implements DataSource {
        private final List<TransferListener> listeners = new ArrayList<>();
        @Nullable private DataSource delegate;
        @Nullable private Uri requestedUri;
        @Nullable private TaskCallScope activeCallScope;
        @Nullable private Runnable parentCancellationListener;

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            if (delegate != null || activeCallScope != null) close();
            if (parentCallScope.isCancelled() || parentCallScope.isFinished()) {
                throw new IOException("Adaptive media item is no longer active");
            }

            TaskCallScope childScope = new TaskCallScope(callFactory);
            Runnable cancellationListener = () -> {
                childScope.cancel();
                childScope.finish();
            };
            parentCallScope.addCancellationListener(cancellationListener);
            activeCallScope = childScope;
            parentCancellationListener = cancellationListener;
            requestedUri = dataSpec.uri;

            try {
                if (childScope.isCancelled() || childScope.isFinished()) {
                    throw new IOException("Adaptive media item was cancelled while opening");
                }
                DataSource created = upstreamFactory.createDataSource(
                        baseRequest, VodUpstreamFactory.Purpose.FOREGROUND, childScope);
                delegate = created;
                for (TransferListener listener : listeners) {
                    created.addTransferListener(listener);
                }
                if (childScope.isCancelled() || childScope.isFinished()) {
                    throw new IOException("Adaptive media item was cancelled while opening");
                }
                return created.open(dataSpec);
            } catch (IOException failure) {
                closeAfterFailure(failure);
                throw failure;
            } catch (RuntimeException | Error failure) {
                closeAfterFailure(failure);
                throw failure;
            }
        }

        private void closeAfterFailure(Throwable failure) {
            try {
                close();
            } catch (IOException | RuntimeException | Error closeFailure) {
                if (failure != closeFailure) failure.addSuppressed(closeFailure);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            DataSource active = delegate;
            if (active == null) throw new IOException("Adaptive DataSource is not open");
            return active.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            DataSource active = delegate;
            if (active != null) return active.getUri();
            return requestedUri;
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            DataSource active = delegate;
            return active == null ? java.util.Collections.<String, List<String>>emptyMap()
                    : active.getResponseHeaders();
        }

        @Override
        public void addTransferListener(TransferListener listener) {
            if (listener == null || listeners.contains(listener)) return;
            listeners.add(listener);
            DataSource active = delegate;
            if (active != null) active.addTransferListener(listener);
        }

        @Override
        public void close() throws IOException {
            DataSource active = delegate;
            delegate = null;
            requestedUri = null;
            TaskCallScope scope = activeCallScope;
            activeCallScope = null;
            Runnable cancellationListener = parentCancellationListener;
            parentCancellationListener = null;
            if (cancellationListener != null) {
                parentCallScope.removeCancellationListener(cancellationListener);
            }

            IOException closeFailure = null;
            try {
                if (active != null) active.close();
            } catch (IOException failure) {
                closeFailure = failure;
            } finally {
                if (scope != null) scope.finish();
            }
            if (closeFailure != null) throw closeFailure;
        }
    }
}
