package com.github.tvbox.osc.util.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.brotli.BrotliInterceptor;
import org.junit.Test;

/**
 * Isolated Brotli protocol tests using okhttp-brotli 4.12.0.
 * The interceptor is test-only here; app production dependencies are unchanged.
 */
public class BrotliIntegrationTest {

    private static byte[] compress(String value) throws IOException {
        Process encoder = new ProcessBuilder("brotli", "-c").start();
        try (java.io.OutputStream input = encoder.getOutputStream()) {
        input.write(value.getBytes(StandardCharsets.UTF_8));
        }
        byte[] encoded = encoder.getInputStream().readAllBytes();
        int exit = encoder.waitFor();
        if (exit != 0) {
            String error = new String(encoder.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            throw new IOException("Brotli test encoder failed: " + error);
        }
        return encoded;
    }

    private static Response fetch(byte[] body, boolean brotliEncoded) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread peer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader request = new BufferedReader(new InputStreamReader(
                            socket.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = request.readLine()) != null && !line.isEmpty()) {
                        // Consume request headers before writing the response.
                    }
                    String headers = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: text/plain; charset=utf-8\r\n"
                            + (brotliEncoded ? "Content-Encoding: br\r\n" : "")
                            + "Content-Length: " + body.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(body);
                    socket.getOutputStream().flush();
                } catch (IOException ignored) {
                }
            }, "qilin-brotli-test-peer");
            peer.setDaemon(true);
            peer.start();

            OkHttpClient client = new OkHttpClient.Builder()
                    .addInterceptor(BrotliInterceptor.INSTANCE)
                    .callTimeout(5, TimeUnit.SECONDS)
                    .build();
            Request request = new Request.Builder()
                    .url("http://127.0.0.1:" + server.getLocalPort() + "/payload")
                    .build();
            Response response = client.newCall(request).execute();
            peer.join(1000);
            return response;
        }
    }

    @Test
    public void brotliResponseIsDecodedExactlyOnceAndCompletely() throws Exception {
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < 2048; i++) {
            expected.append("QilinTV-Brotli-").append(i).append("|");
        }
        byte[] encoded = compress(expected.toString());
        try (Response response = fetch(encoded, true)) {
            assertEquals(200, response.code());
            assertNotNull(response.body());
            assertEquals(expected.toString(), response.body().string());
            assertFalse("Content-Encoding should be removed after transparent decoding",
                    response.headers().names().stream().anyMatch("Content-Encoding"::equalsIgnoreCase));
            assertFalse("Encoded Content-Length should not survive transparent decoding",
                    response.headers().names().stream().anyMatch("Content-Length"::equalsIgnoreCase));
        }
    }

    @Test
    public void nonBrotliResponseRemainsByteForByteReadable() throws Exception {
        String expected = "plain response must not be decompressed";
        try (Response response = fetch(expected.getBytes(StandardCharsets.UTF_8), false)) {
            assertEquals(expected, response.body().string());
        }
    }

    @Test
    public void corruptBrotliPayloadFailsInsteadOfReturningSilentGarbage() throws Exception {
        byte[] corrupt = new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        try (Response response = fetch(corrupt, true)) {
            try {
                String unexpected = response.body().string();
                fail("Corrupt Brotli payload was silently accepted: " + unexpected);
            } catch (Exception expected) {
                assertTrue("Expected a non-empty decoder error", expected.getMessage() == null
                        || !expected.getMessage().trim().isEmpty());
            }
        }
    }

    @Test
    public void truncatedBrotliPayloadFailsInsteadOfReturningPartialContent() throws Exception {
        byte[] complete = compress("This payload must be complete before it is accepted.");
        byte[] truncated = java.util.Arrays.copyOf(complete, Math.max(1, complete.length - 2));
        try (Response response = fetch(truncated, true)) {
            try {
                String unexpected = response.body().string();
                fail("Truncated Brotli payload was silently accepted: " + unexpected);
            } catch (Exception expected) {
                // Decoder must report truncation/corruption rather than expose partial text as success.
            }
        }
    }
}
