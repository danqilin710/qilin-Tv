package com.github.tvbox.osc.playback.engine;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import com.github.tvbox.osc.playback.buffer.BufferUpstreamDataSourceFactory;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.TaskCallScope;
import com.qilin.playback.engine.vod.VodUpstreamFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Creates one buffer-backed upstream DataSource per HLS/DASH load.
 * DataSpec.uri is authoritative for manifests, segments, initialization data and keys.
 */
final class AdaptiveBufferDataSourceFactory implements DataSource.Factory {
    private final BufferUpstreamDataSourceFactory upstreamFactory;
    private final VodRequest baseRequest;
    private final TaskCallScope callScope;

    AdaptiveBufferDataSourceFactory(
            BufferUpstreamDataSourceFactory upstreamFactory,
            VodRequest baseRequest, TaskCallScope callScope) {
        if (upstreamFactory == null || baseRequest == null || callScope == null) {
            throw new IllegalArgumentException("upstreamFactory/baseRequest/callScope must not be null");
        }
        this.upstreamFactory = upstreamFactory;
        this.baseRequest = baseRequest;
        this.callScope = callScope;
    }

    @Override
    public DataSource createDataSource() {
        return new AdaptiveDataSource();
    }

    private final class AdaptiveDataSource implements DataSource {
        private final List<TransferListener> listeners = new ArrayList<>();
        @Nullable private DataSource delegate;
        @Nullable private Uri requestedUri;
        @Override
        public long open(DataSpec dataSpec) throws IOException {
            if (delegate != null) close();
            requestedUri = dataSpec.uri;
            DataSource created = upstreamFactory.createDataSource(
                    baseRequest, VodUpstreamFactory.Purpose.FOREGROUND, callScope);
            delegate = created;
            for (TransferListener listener : listeners) created.addTransferListener(listener);
            return created.open(dataSpec);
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
            return requestedUri == null
                    ? Uri.parse(baseRequest.sourceUri().toString()) : requestedUri;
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
            if (active != null) active.close();
        }
    }
}
