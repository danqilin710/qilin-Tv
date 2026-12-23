package com.github.tvbox.osc.playback.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import com.qilin.playback.engine.vod.TaskCallScope;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.VodUpstreamFactory;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AdaptiveBufferDataSourceFactoryTest {

    @Test
    public void eachAdaptiveLoadGetsAnIndependentCallScopeAndParentCancelsAllLoads()
            throws Exception {
        OkHttpClient client = new OkHttpClient();
        TaskCallScope parent = new TaskCallScope(client);
        RecordingUpstream upstream = new RecordingUpstream();
        VodRequest request = VodRequest.builder(
                        "qilin-test", "content", "source", "variant",
                        URI.create("https://cdn.example/master.m3u8"))
                .headers(Collections.singletonMap("Authorization", "Bearer test"))
                .build();
        AdaptiveBufferDataSourceFactory factory =
                new AdaptiveBufferDataSourceFactory(upstream, request, parent, client);

        DataSource first = factory.createDataSource();
        DataSource second = factory.createDataSource();
        first.open(new DataSpec(Uri.parse("https://cdn.example/video/seg-1.ts")));
        second.open(new DataSpec(Uri.parse("https://cdn.example/audio/seg-1.aac")));

        assertEquals(2, upstream.scopes.size());
        assertNotSame(upstream.scopes.get(0), upstream.scopes.get(1));
        assertSame(request, upstream.requests.get(0));
        assertSame(request, upstream.requests.get(1));
        assertEquals(VodUpstreamFactory.Purpose.FOREGROUND, upstream.purposes.get(0));
        assertEquals(VodUpstreamFactory.Purpose.FOREGROUND, upstream.purposes.get(1));
        assertFalse(upstream.scopes.get(0).isCancelled());
        assertFalse(upstream.scopes.get(1).isCancelled());

        Call videoCall = upstream.scopes.get(0).newCall(
                new Request.Builder().url("https://cdn.example/video/seg-1.ts").build());
        Call audioCall = upstream.scopes.get(1).newCall(
                new Request.Builder().url("https://cdn.example/audio/seg-1.aac").build());
        assertTrue(upstream.scopes.get(0).hasActiveCall());
        assertTrue(upstream.scopes.get(1).hasActiveCall());

        parent.cancel();
        videoCall.cancel();
        audioCall.cancel();

        assertTrue(upstream.scopes.get(0).isCancelled());
        assertTrue(upstream.scopes.get(0).isFinished());
        assertTrue(upstream.scopes.get(1).isCancelled());
        assertTrue(upstream.scopes.get(1).isFinished());

        first.close();
        second.close();
        parent.finish();
    }

    private static final class RecordingUpstream implements VodUpstreamFactory {
        final List<TaskCallScope> scopes = new ArrayList<>();
        final List<VodRequest> requests = new ArrayList<>();
        final List<VodUpstreamFactory.Purpose> purposes = new ArrayList<>();

        @Override
        public DataSource createDataSource(VodRequest request, VodUpstreamFactory.Purpose purpose) {
            throw new AssertionError("Adaptive loads must supply their child CallScope");
        }

        @Override
        public DataSource createDataSource(
                VodRequest request, VodUpstreamFactory.Purpose purpose, TaskCallScope callScope) {
            requests.add(request);
            purposes.add(purpose);
            scopes.add(callScope);
            return new StubDataSource();
        }
    }

    private static final class StubDataSource implements DataSource {
        private Uri uri;

        @Override public void addTransferListener(TransferListener listener) { }
        @Override public long open(DataSpec dataSpec) { uri = dataSpec.uri; return 0L; }
        @Override public int read(byte[] buffer, int offset, int length) { return -1; }
        @Override public Uri getUri() { return uri; }
        @Override public Map<String, List<String>> getResponseHeaders() {
            return Collections.emptyMap();
        }
        @Override public void close() throws IOException { uri = null; }
    }
}
