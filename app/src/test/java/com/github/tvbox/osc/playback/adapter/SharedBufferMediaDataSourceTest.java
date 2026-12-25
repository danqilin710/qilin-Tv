package com.github.tvbox.osc.playback.adapter;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SharedBufferMediaDataSourceTest {
    @Test
    public void randomReadsUseSharedRangePipelineAndReuseLoadedChunk() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        byte[] payload = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        server.enqueue(new MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-0/16")
                .addHeader("Content-Length", "1")
                .setBody("0"));
        server.enqueue(new MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-15/16")
                .addHeader("Content-Length", "16")
                .setBody(new String(payload, StandardCharsets.US_ASCII)));

        SharedBufferMediaDataSource source = null;
        try {
            Context context = RuntimeEnvironment.getApplication();
            source = new SharedBufferMediaDataSource(
                    context, server.url("/movie.mp4").toString(),
                    java.util.Collections.singletonMap("X-Auth", "test-token"));

            assertEquals(16L, source.getSize());

            byte[] first = new byte[8];
            assertEquals(8, source.readAt(0L, first, 0, first.length));
            assertArrayEquals("01234567".getBytes(StandardCharsets.US_ASCII), first);

            byte[] second = new byte[8];
            assertEquals(8, source.readAt(8L, second, 0, second.length));
            assertArrayEquals("89abcdef".getBytes(StandardCharsets.US_ASCII), second);

            assertEquals(-1, source.readAt(16L, new byte[1], 0, 1));

            RecordedRequest sizeProbe = server.takeRequest(5, TimeUnit.SECONDS);
            RecordedRequest mediaRange = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(sizeProbe);
            assertNotNull(mediaRange);
            assertEquals("bytes=0-0", sizeProbe.getHeader("Range"));
            String mediaRangeHeader = mediaRange.getHeader("Range");
            org.junit.Assert.assertTrue(mediaRangeHeader != null && mediaRangeHeader.startsWith("bytes=0-"));
            assertEquals("test-token", mediaRange.getHeader("X-Auth"));
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS));
        } finally {
            if (source != null) source.close();
            server.shutdown();
        }
    }

}
