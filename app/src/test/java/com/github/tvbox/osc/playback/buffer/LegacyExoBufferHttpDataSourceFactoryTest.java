package com.github.tvbox.osc.playback.buffer;

import android.net.Uri;

import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;

import com.google.androidx.media3.exoplayer.ext.okhttp.OkHttpDataSource;
import com.qilin.buffer.core.BufferStream;
import com.qilin.buffer.repository.BufferRepository;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LegacyExoBufferHttpDataSourceFactoryTest {
    @Test
    public void mergesDefaultInstanceAndDataSpecHeadersAndReportsHttpMetadata() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        byte[] body = "segment-data".getBytes(StandardCharsets.US_ASCII);
        server.enqueue(new MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "video/mp2t")
                .setBody(new String(body, StandardCharsets.US_ASCII)));

        OkHttpClient client = new OkHttpClient();
        BufferUpstreamDataSourceFactory upstream = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(), System::currentTimeMillis),
                client, BufferStream.Limits.defaults());
        LegacyExoBufferHttpDataSourceFactory factory =
                new LegacyExoBufferHttpDataSourceFactory(
                        upstream,
                        new OkHttpDataSource.Factory(client),
                        server.url("/master.m3u8").toString(),
                        "source-a",
                        "play-session-a");
        factory.setDefaultRequestProperties(Collections.singletonMap("X-Default", "default"));

        Map<String, String> dataSpecHeaders = new HashMap<>();
        dataSpecHeaders.put("X-DataSpec", "spec");
        HttpDataSource source = factory.createDataSource();
        source.setRequestProperty("X-Instance", "instance");
        try {
            DataSpec spec = new DataSpec.Builder()
                    .setUri(Uri.parse(server.url("/segments/001.ts").toString()))
                    .setHttpRequestHeaders(dataSpecHeaders)
                    .build();
            assertEquals(body.length, source.open(spec));
            assertEquals(200, source.getResponseCode());
            assertEquals("video/mp2t", headerValue(source.getResponseHeaders(), "Content-Type"));
            assertArrayEquals(body, readAll(source));

            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("default", request.getHeader("X-Default"));
            assertEquals("instance", request.getHeader("X-Instance"));
            assertEquals("spec", request.getHeader("X-DataSpec"));
            assertEquals("/segments/001.ts", request.getPath());
        } finally {
            source.close();
            upstream.close();
            server.shutdown();
        }
    }

    @Test
    public void twoDataSourcesInOnePlaybackSessionShareOneUpstreamProducer() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        byte[] body = "shared-segment-payload".getBytes(StandardCharsets.US_ASCII);
        server.enqueue(new MockResponse().setResponseCode(200)
                .throttleBody(8, 20, TimeUnit.MILLISECONDS)
                .setBody(new String(body, StandardCharsets.US_ASCII)));

        OkHttpClient client = new OkHttpClient();
        BufferUpstreamDataSourceFactory upstream = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(), System::currentTimeMillis),
                client, BufferStream.Limits.defaults());
        LegacyExoBufferHttpDataSourceFactory factory =
                new LegacyExoBufferHttpDataSourceFactory(
                        upstream,
                        new OkHttpDataSource.Factory(client),
                        server.url("/master.m3u8").toString(),
                        "source-a",
                        "play-session-shared");
        HttpDataSource first = factory.createDataSource();
        HttpDataSource second = factory.createDataSource();
        DataSpec spec = new DataSpec.Builder()
                .setUri(Uri.parse(server.url("/segments/001.ts").toString()))
                .build();
        try {
            first.open(spec);
            second.open(spec);
            assertArrayEquals(body, readAll(first));
            assertArrayEquals(body, readAll(second));

            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("/segments/001.ts", request.getPath());
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS));
        } finally {
            first.close();
            second.close();
            upstream.close();
            server.shutdown();
        }
    }

    @Test
    public void bypassesBufferWhenProducerCapacityIsRejected() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBodyDelay(5, TimeUnit.SECONDS)
                .setBody("slow-first-response"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("fallback-ok"));

        OkHttpClient client = new OkHttpClient();
        BufferUpstreamDataSourceFactory upstream = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(), System::currentTimeMillis),
                () -> client,
                BufferStream.Limits.defaults(),
                new java.util.concurrent.ThreadPoolExecutor(
                        1, 1, 0L, TimeUnit.MILLISECONDS,
                        new java.util.concurrent.SynchronousQueue<Runnable>(),
                        new java.util.concurrent.ThreadPoolExecutor.AbortPolicy()));
        LegacyExoBufferHttpDataSourceFactory firstFactory =
                new LegacyExoBufferHttpDataSourceFactory(
                        upstream, new OkHttpDataSource.Factory(client),
                        server.url("/master.m3u8").toString(), "source-a", "session-a");
        LegacyExoBufferHttpDataSourceFactory secondFactory =
                new LegacyExoBufferHttpDataSourceFactory(
                        upstream, new OkHttpDataSource.Factory(client),
                        server.url("/master.m3u8").toString(), "source-a", "session-b");
        HttpDataSource first = firstFactory.createDataSource();
        HttpDataSource second = secondFactory.createDataSource();
        Map<String, String> dataSpecHeaders = Collections.singletonMap("X-Handoff-Test", "preserved");
        DataSpec spec = new DataSpec.Builder()
                .setUri(Uri.parse(server.url("/segments/001.ts").toString()))
                .setHttpRequestHeaders(dataSpecHeaders)
                .build();
        try {
            first.open(spec);
            assertEquals("fallback-ok".length(), second.open(spec));
            assertArrayEquals("fallback-ok".getBytes(StandardCharsets.US_ASCII), readAll(second));
            RecordedRequest firstRequest = server.takeRequest(5, TimeUnit.SECONDS);
            RecordedRequest fallbackRequest = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(firstRequest);
            assertNotNull(fallbackRequest);
            assertEquals("preserved", firstRequest.getHeader("X-Handoff-Test"));
            assertEquals("preserved", fallbackRequest.getHeader("X-Handoff-Test"));
        } finally {
            first.close();
            second.close();
            upstream.close();
            server.shutdown();
        }
    }

    @Test
    public void doesNotStartDirectFallbackWhenSharedOpenWasInterrupted() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();

        OkHttpClient client = new OkHttpClient();
        BufferUpstreamDataSourceFactory upstream = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(), System::currentTimeMillis),
                client, BufferStream.Limits.defaults());
        AtomicInteger fallbackCreations = new AtomicInteger();
        HttpDataSource.Factory fallbackFactory = new HttpDataSource.Factory() {
            @Override
            public HttpDataSource createDataSource() {
                fallbackCreations.incrementAndGet();
                return new OkHttpDataSource.Factory(client).createDataSource();
            }

            @Override
            public HttpDataSource.Factory setDefaultRequestProperties(Map<String, String> properties) {
                return this;
            }
        };
        LegacyExoBufferHttpDataSourceFactory factory =
                new LegacyExoBufferHttpDataSourceFactory(
                        upstream, fallbackFactory,
                        server.url("/master.m3u8").toString(), "source-a", "session-interrupted");
        HttpDataSource source = factory.createDataSource();
        DataSpec spec = new DataSpec.Builder()
                .setUri(Uri.parse(server.url("/segments/interrupted.ts").toString()))
                .build();

        try {
            Thread.currentThread().interrupt();
            boolean failedAsCancelled = false;
            try {
                source.open(spec);
            } catch (HttpDataSource.HttpDataSourceException expected) {
                failedAsCancelled = true;
            }
            assertTrue("interrupted shared open must propagate cancellation", failedAsCancelled);
            assertEquals("direct fallback must not be created on an interrupted loader", 0,
                    fallbackCreations.get());
        } finally {
            Thread.interrupted();
            source.close();
            upstream.close();
            server.shutdown();
        }
    }

    private static String headerValue(Map<String, java.util.List<String>> headers, String name) {
        for (Map.Entry<String, java.util.List<String>> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private static byte[] readAll(HttpDataSource source) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[19];
        int count;
        while ((count = source.read(buffer, 0, buffer.length)) != androidx.media3.common.C.RESULT_END_OF_INPUT) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
