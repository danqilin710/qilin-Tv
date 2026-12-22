package com.github.tvbox.osc.playback.buffer;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import com.qilin.buffer.repository.BufferRepository;
import com.qilin.playback.engine.vod.VodRequest;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class BufferUpstreamDataSourceHttpIntegrationTest {

    @Test
    public void foregroundAndPrefetchShareOneProducerAndIndependentReaders() throws Exception {
        MockWebServer server = new MockWebServer();
        BufferUpstreamDataSourceFactory factory = newFactory();
        server.start();
        byte[] expected = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(
                StandardCharsets.US_ASCII);
        server.enqueue(new MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-61/62")
                .throttleBody(16, 40, TimeUnit.MILLISECONDS)
                .setBody(new String(expected, StandardCharsets.US_ASCII)));
        URI uri = server.url("/video").uri();
        VodRequest request = request(uri, 0L, expected.length);
        DataSource foreground = factory.createDataSource(
                request, com.qilin.playback.engine.vod.VodUpstreamFactory.Purpose.FOREGROUND);
        DataSource prefetch = factory.createDataSource(
                request, com.qilin.playback.engine.vod.VodUpstreamFactory.Purpose.PREFETCH);
        try {
            foreground.open(dataSpec(uri, 0L, expected.length));
            prefetch.open(dataSpec(uri, 0L, expected.length));
            okhttp3.mockwebserver.RecordedRequest upstream = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(upstream);
            foreground.close();
            assertArrayEquals(expected, readAll(prefetch));
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS));
        } finally {
            foreground.close();
            prefetch.close();
            factory.close();
            server.shutdown();
        }
    }

    @Test
    public void rejectsUnsolicitedHttp206WhenNoRangeWasRequested() throws Exception {
        MockWebServer server = new MockWebServer();
        BufferUpstreamDataSourceFactory factory = newFactory();
        server.start();
        server.enqueue(new MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-4/10")
                .setBody("01234"));
        URI uri = server.url("/video").uri();
        DataSource source = factory.createDataSource(
                request(uri, 0L, C.LENGTH_UNSET),
                com.qilin.playback.engine.vod.VodUpstreamFactory.Purpose.FOREGROUND);
        try {
            try {
                source.open(dataSpec(uri, 0L, C.LENGTH_UNSET));
                fail("Expected unsolicited HTTP 206 to be rejected");
            } catch (IOException expected) {
                // A partial body must not masquerade as a complete unknown-length resource.
            }
            okhttp3.mockwebserver.RecordedRequest upstream = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(upstream);
            assertNull(upstream.getHeader("Range"));
        } finally {
            source.close();
            factory.close();
            server.shutdown();
        }
    }

    @Test
    public void rejectsHttp206WhenBodyLengthDisagreesWithContentRange() throws Exception {
        MockWebServer server = new MockWebServer();
        BufferUpstreamDataSourceFactory factory = newFactory();
        server.start();
        server.enqueue(new MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-9/10")
                .setBody("123456789"));
        DataSource source = factory.createDataSource(
                request(server.url("/video").uri(), 0L, 10L),
                com.qilin.playback.engine.vod.VodUpstreamFactory.Purpose.FOREGROUND);
        try {
            try {
                source.open(dataSpec(server.url("/video").uri(), 0L, 10L));
                fail("Expected mismatched Content-Length to be rejected");
            } catch (IOException expected) {
                // The upstream metadata is inconsistent and must not reach the player.
            }
        } finally {
            source.close();
            factory.close();
            server.shutdown();
        }
    }

    @Test
    public void readsCorrectBytesWhenServerIgnoresRangeWithHttp200() throws Exception {
        MockWebServer server = new MockWebServer();
        BufferUpstreamDataSourceFactory factory = newFactory();
        server.start();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("0123456789"));
        DataSource source = factory.createDataSource(
                request(server.url("/video").uri(), 4L, 3L),
                com.qilin.playback.engine.vod.VodUpstreamFactory.Purpose.FOREGROUND);
        try {
            assertEquals(3L, source.open(dataSpec(server.url("/video").uri(), 4L, 3L)));
            assertArrayEquals("456".getBytes(StandardCharsets.US_ASCII), readAll(source));
            okhttp3.mockwebserver.RecordedRequest upstream = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(upstream);
            assertEquals("bytes=4-6", upstream.getHeader("Range"));
        } finally {
            source.close();
            factory.close();
            server.shutdown();
        }
    }

    @Test
    public void readsRealHttp206RangeThroughBufferDataSource() throws Exception {
        MockWebServer server = new MockWebServer();
        BufferUpstreamDataSourceFactory factory = newFactory();
        server.start();
        byte[] expected = "0123456789".getBytes(StandardCharsets.US_ASCII);
        server.enqueue(new MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-9/10")
                .setBody(new String(expected, StandardCharsets.US_ASCII)));
        DataSource source = factory.createDataSource(
                request(server.url("/video").uri(), 0L, 10L),
                com.qilin.playback.engine.vod.VodUpstreamFactory.Purpose.FOREGROUND);
        try {
            assertEquals(10L, source.open(dataSpec(server.url("/video").uri(), 0L, 10L)));
            assertArrayEquals(expected, readAll(source));
            okhttp3.mockwebserver.RecordedRequest upstream = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(upstream);
            assertEquals("bytes=0-9", upstream.getHeader("Range"));
            assertEquals("identity", upstream.getHeader("Accept-Encoding"));
        } finally {
            source.close();
            factory.close();
            server.shutdown();
        }
    }

    private static BufferUpstreamDataSourceFactory newFactory() {
        return new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(),
                        () -> System.currentTimeMillis()),
                new okhttp3.OkHttpClient());
    }

    private static VodRequest request(URI uri, long position, long length) {
        return VodRequest.builder("test", "content", "source", "variant", uri)
                .range(position, length)
                .header("X-Qilin-Test", "adapter")
                .build();
    }

    private static DataSpec dataSpec(URI uri, long position, long length) {
        return new DataSpec(Uri.parse(uri.toString()), position, length);
    }

    private static byte[] readAll(DataSource source) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[17];
        int count;
        while ((count = source.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

}
