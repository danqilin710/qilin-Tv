package com.qilin.playback.engine.vod;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import org.junit.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class TaskScopedDataSourceTest {
    @Test
    public void cancellationClosesOnlyTheScopedReaderOnce() {
        FakeDataSource delegate = new FakeDataSource();
        TaskCallScope scope = new TaskCallScope(request -> {
            throw new AssertionError("no OkHttp Call should be created");
        });
        TaskScopedDataSource scoped = new TaskScopedDataSource(delegate, scope);

        scope.cancel();
        scope.finish();

        assertEquals(1, delegate.closeCount);
        assertTrue(delegate.closed);
    }

    @Test
    public void normalCloseUnregistersCancellationListener() throws IOException {
        FakeDataSource delegate = new FakeDataSource();
        TaskCallScope scope = new TaskCallScope(request -> {
            throw new AssertionError("no OkHttp Call should be created");
        });
        TaskScopedDataSource scoped = new TaskScopedDataSource(delegate, scope);

        scoped.close();
        scope.cancel();

        assertEquals(1, delegate.closeCount);
    }

    @Test
    public void registrationAfterCancellationClosesImmediately() {
        FakeDataSource delegate = new FakeDataSource();
        TaskCallScope scope = new TaskCallScope(request -> {
            throw new AssertionError("no OkHttp Call should be created");
        });
        scope.cancel();

        new TaskScopedDataSource(delegate, scope);

        assertEquals(1, delegate.closeCount);
    }

    private static final class FakeDataSource implements DataSource {
        int closeCount;
        boolean closed;

        @Override public long open(DataSpec dataSpec) { return 0L; }
        @Override public int read(byte[] buffer, int offset, int length) { return -1; }
        @Override public android.net.Uri getUri() { return null; }
        @Override public Map<String, List<String>> getResponseHeaders() {
            return Collections.emptyMap();
        }
        @Override public void addTransferListener(TransferListener listener) { }
        @Override public void close() {
            closeCount++;
            closed = true;
        }
    }
}
