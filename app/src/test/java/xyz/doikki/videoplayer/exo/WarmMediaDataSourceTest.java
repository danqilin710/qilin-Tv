package xyz.doikki.videoplayer.exo;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import com.github.tvbox.osc.util.stream.SharedSegmentStream;
import com.github.tvbox.osc.util.stream.WarmMediaCache;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class WarmMediaDataSourceTest {
    @Test
    public void doesNotFallbackToNetworkWhenSharedReadIsInterrupted() throws Exception {
        String url = "http://127.0.0.1:19091/segments/shared.ts";
        WarmMediaCache cache = new WarmMediaCache(
                1024L * 1024L, 60_000L, System::currentTimeMillis);
        SharedSegmentStream shared = new SharedSegmentStream(
                url, url, "video/mp2t", -1L);
        cache.registerShared(url, "test-group", shared, null);

        CountingHttpDataSource delegate = new CountingHttpDataSource();
        WarmMediaDataSource source = new WarmMediaDataSource(delegate, cache, () -> false);
        DataSpec spec = new DataSpec.Builder().setUri(Uri.parse(url)).build();

        try {
            source.open(spec);
            Thread.currentThread().interrupt();
            boolean interrupted = false;
            try {
                source.read(new byte[32], 0, 32);
            } catch (HttpDataSource.HttpDataSourceException expected) {
                interrupted = true;
            }
            assertTrue("shared read cancellation must propagate", interrupted);
            assertEquals("cancelled shared read must not open the network delegate",
                    0, delegate.openCalls.get());
        } finally {
            Thread.interrupted();
            source.close();
            cache.clearAll();
        }
    }

    private static final class CountingHttpDataSource implements HttpDataSource {
        final AtomicInteger openCalls = new AtomicInteger();

        @Override public long open(DataSpec dataSpec) {
            openCalls.incrementAndGet();
            return 0L;
        }

        @Override public int read(byte[] buffer, int offset, int length) {
            return C.RESULT_END_OF_INPUT;
        }

        @Override public Uri getUri() { return null; }
        @Override public Map<String, List<String>> getResponseHeaders() {
            return Collections.emptyMap();
        }
        @Override public int getResponseCode() { return -1; }
        @Override public void addTransferListener(TransferListener listener) { }
        @Override public void setRequestProperty(String name, String value) { }
        @Override public void clearRequestProperty(String name) { }
        @Override public void clearAllRequestProperties() { }
        @Override public void close() { }
    }
}
