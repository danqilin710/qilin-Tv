package compat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.lzy.okgo.OkGo;
import com.lzy.okgo.request.GetRequest;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class OkGoRuntimeCompatibilityTest {
    private MockWebServer server;
    private OkHttpClient client;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = new OkHttpClient.Builder().build();
        OkGo.getInstance().setOkHttpClient(client);
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) server.shutdown();
        if (client != null) {
            client.dispatcher().cancelAll();
            client.dispatcher().executorService().shutdownNow();
            client.connectionPool().evictAll();
        }
    }

    @Test
    public void injectedClientExecutesRealOkGoGetAndReturnsRawResponse() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(202).setBody("okgo-runtime"));

        Object tag = "okgo-runtime-tag";
        GetRequest<String> request = OkGo.<String>get(server.url("/runtime").toString())
                .headers("X-Qilin-Test", "okgo-3.0.4")
                .tag(tag);

        assertSame(client, OkGo.getInstance().getOkHttpClient());

        try (Response response = request.execute()) {
            assertEquals(202, response.code());
            assertNotNull(response.body());
            assertEquals("okgo-runtime", response.body().string());
        }

        assertEquals(tag, request.getRequest().tag());
        RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals("GET", recorded.getMethod());
        assertEquals("okgo-3.0.4", recorded.getHeader("X-Qilin-Test"));
        assertEquals("/runtime", recorded.getPath());
    }

    @Test
    public void cancelTagCancelsAnInFlightOkGoCall() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));

        Object tag = "okgo-cancel-tag";
        GetRequest<String> request = OkGo.<String>get(server.url("/cancel").toString()).tag(tag);
        Call call = request.getRawCall();
        CountDownLatch failed = new CountDownLatch(1);
        AtomicReference<IOException> failure = new AtomicReference<>();

        call.enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                failure.set(e);
                failed.countDown();
            }

            @Override
            public void onResponse(Call call, Response response) {
                response.close();
                failed.countDown();
            }
        });

        RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull("request should reach the local test server", recorded);

        OkGo.getInstance().cancelTag(tag);

        assertTrue("cancelTag should cancel the active OkHttp call", call.isCanceled());
        assertTrue("cancel callback should complete", failed.await(2, TimeUnit.SECONDS));
        assertNotNull("cancellation should surface as an I/O failure", failure.get());
    }
}
