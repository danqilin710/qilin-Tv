package xyz.doikki.videoplayer.exo;

import android.net.Uri;

import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;

import com.github.tvbox.osc.util.stream.SharedSegmentStream;
import com.github.tvbox.osc.util.stream.WarmMediaCache;
import com.google.androidx.media3.exoplayer.ext.okhttp.OkHttpDataSource;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class WarmMediaDataSourceTest {
    @Test
    public void doesNotFallbackToNetworkWhenSharedReadIsInterrupted() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("fallback"));

        String url = server.url("/segments/shared.ts").toString();
        WarmMediaCache cache = new WarmMediaCache(
                1024L * 1024L, 60_000L, System::currentTimeMillis);
        SharedSegmentStream shared = new SharedSegmentStream(
                url, url, "video/mp2t", -1L);
        cache.registerShared(url, "test-group", shared, null);

        OkHttpClient client = new OkHttpClient();
        WarmMediaDataSource source = new WarmMediaDataSource(
                new OkHttpDataSource.Factory(client).createDataSource(),
                cache,
                () -> false);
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
            assertNull("cancelled shared read must not start a second HTTP request",
                    server.takeRequest(200, TimeUnit.MILLISECONDS));
        } finally {
            Thread.interrupted();
            source.close();
            cache.clearAll();
            server.shutdown();
        }
    }
}
