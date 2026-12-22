package com.github.tvbox.osc.playback.buffer;

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import com.qilin.buffer.repository.BufferRepository;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.VodUpstreamFactory;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BufferUpstreamDataSourceFactoryRequestTest {
    @Test
    public void usesDataSpecUriForSegmentAndForwardsVodRequestHeaders() throws Exception {
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse().setBody("segment-bytes"));
        server.start();

        BufferUpstreamDataSourceFactory factory = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(),
                        System::currentTimeMillis),
                new OkHttpClient());
        DataSource source = null;
        try {
            String manifestUrl = server.url("/master.m3u8").toString();
            String segmentUrl = server.url("/segments/0001.ts").toString();
            Map<String, String> headers = new HashMap<>();
            headers.put("X-Qilin-Test-Auth", "header-value");

            VodRequest request = VodRequest.builder(
                    "qilin-tv-vod", "content-id", "source-id", "variant-id",
                    URI.create(manifestUrl)).headers(headers).build();

            source = factory.createDataSource(request, VodUpstreamFactory.Purpose.FOREGROUND);
            long openedLength = source.open(new DataSpec(Uri.parse(segmentUrl)));
            assertEquals(13L, openedLength);

            byte[] bytes = new byte[32];
            int count = source.read(bytes, 0, bytes.length);
            assertEquals("segment-bytes",
                    new String(bytes, 0, count, StandardCharsets.UTF_8));

            RecordedRequest actual = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull("Expected the buffer adapter to issue an upstream request", actual);
            assertEquals("/segments/0001.ts", actual.getPath());
            assertEquals("header-value", actual.getHeader("X-Qilin-Test-Auth"));
        } finally {
            try {
                if (source != null) source.close();
            } finally {
                try {
                    factory.close();
                } finally {
                    server.shutdown();
                }
            }
        }
    }
}
