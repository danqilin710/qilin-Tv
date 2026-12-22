package com.github.tvbox.osc.playback.buffer;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import com.qilin.playback.engine.vod.VodRequest;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import java.io.IOException;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import com.qilin.buffer.repository.BufferRepository;
import com.qilin.playback.engine.vod.TaskCallScope;

import okhttp3.OkHttpClient;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class BufferUpstreamDataSourceFactoryTest {
    @Test
    public void preservesRequestedLengthWhenUpstreamLengthIsUnknown() {
        assertEquals(100L, BufferUpstreamDataSourceFactory.resolveOutputLength(
                100L, androidx.media3.common.C.LENGTH_UNSET));
    }

    @Test
    public void usesKnownAvailableLengthWhenRequestLengthIsUnknown() {
        assertEquals(100L, BufferUpstreamDataSourceFactory.resolveOutputLength(
                androidx.media3.common.C.LENGTH_UNSET, 100L));
    }

    @Test
    public void capsOutputToSmallerKnownLength() {
        assertEquals(50L, BufferUpstreamDataSourceFactory.resolveOutputLength(100L, 50L));
    }

    @Test
    public void acceptsMatchingPartialContentLength() throws Exception {
        assertEquals(100L, BufferUpstreamDataSourceFactory
                .validatePartialContentLength(100L, 100L));
    }

    @Test
    public void acceptsUnknownPartialContentLengthAndUsesContentRange() throws Exception {
        assertEquals(100L, BufferUpstreamDataSourceFactory
                .validatePartialContentLength(-1L, 100L));
    }

    @Test
    public void rejectsShorterPartialContentLength() throws Exception {
        assertMismatch(99L, 100L);
    }

    @Test
    public void rejectsLongerPartialContentLength() throws Exception {
        assertMismatch(101L, 100L);
    }

    @Test
    public void rejectsInvalidContentRangeLength() throws Exception {
        try {
            BufferUpstreamDataSourceFactory.validatePartialContentLength(-1L, -1L);
            fail("Expected IOException");
        } catch (IOException expected) {
            // Expected: malformed or overflowing Content-Range interval.
        }
    }

    @Test
    public void sessionOnlyIdentityIsScopedToTaskCallScope() {
        BufferUpstreamDataSourceFactory factory = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(),
                        () -> System.currentTimeMillis()),
                new OkHttpClient());
        TaskCallScope first = new TaskCallScope(new OkHttpClient());
        TaskCallScope second = new TaskCallScope(new OkHttpClient());
        try {
            assertEquals(factory.sessionIdentity(first), factory.sessionIdentity(first));
            assertNotEquals(factory.sessionIdentity(first), factory.sessionIdentity(second));
        } finally {
            first.finish();
            second.finish();
            factory.close();
        }
    }

    @Test
    public void distinctSourceUrisHaveDistinctBufferIdentity() {
        String cacheKey = "semantic-cache-key";
        String headers = "headers-fingerprint";
        assertNotEquals(
                BufferUpstreamDataSourceFactory.scopedSourceIdentity(
                        cacheKey, "https://cdn-a.example/video.mp4?token=one", headers),
                BufferUpstreamDataSourceFactory.scopedSourceIdentity(
                        cacheKey, "https://cdn-b.example/video.mp4?token=two", headers));
    }

    @Test
    public void acceptsShorterValidRangeAtEndOfResource() throws Exception {
        assertEquals(50L, BufferUpstreamDataSourceFactory.validatePartialContentRange(
                "bytes 100-149/150", 100L, 100L));
    }

    @Test
    public void rejectsShortRangeThatDoesNotReachResourceEnd() throws Exception {
        assertInvalidRange("bytes 100-149/1000", 100L, 100L);
    }

    @Test
    public void rejectsShortRangeWhenCompleteLengthIsUnknown() throws Exception {
        assertInvalidRange("bytes 100-149/*", 100L, 100L);
    }

    @Test
    public void acceptsUnknownCompleteLength() throws Exception {
        assertEquals(100L, BufferUpstreamDataSourceFactory.validatePartialContentRange(
                "bytes 100-199/*", 100L, 100L));
    }

    @Test
    public void rejectsRangeStartingAtWrongOffset() throws Exception {
        assertInvalidRange("bytes 99-149/150", 100L, 100L);
    }

    @Test
    public void rejectsRangeExtendingPastRequestedEnd() throws Exception {
        assertInvalidRange("bytes 100-200/300", 100L, 100L);
    }

    @Test
    public void rejectsRangeBeyondCompleteRepresentation() throws Exception {
        assertInvalidRange("bytes 100-149/149", 100L, 100L);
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

    private static void assertInvalidRange(String value, long position, long length)
            throws Exception {
        try {
            BufferUpstreamDataSourceFactory.validatePartialContentRange(value, position, length);
            fail("Expected invalid Content-Range rejection");
        } catch (IOException expected) {
            // Expected: the server response must stay inside the requested representation range.
        }
    }

    private static void assertMismatch(long bodyLength, long rangeLength) throws Exception {
        try {
            BufferUpstreamDataSourceFactory.validatePartialContentLength(bodyLength, rangeLength);
            fail("Expected Content-Length / Content-Range mismatch");
        } catch (IOException expected) {
            // Expected: inconsistent HTTP 206 metadata must not be accepted.
        }
    }
}
