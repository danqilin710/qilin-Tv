package com.github.tvbox.osc.util.stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.lang.reflect.Proxy;

import okhttp3.Call;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import xyz.doikki.videoplayer.exo.WarmMediaDataSource;

/**
 * SharedSegmentStream、WarmMediaCache 与 WarmMediaDataSource 并发与边界单元测试。
 */
public class WarmMediaCacheAndSharedStreamTest {

    @Test
    public void concurrentProducerConsumerMatchesBytesExactly() throws Exception {
        byte[] expected = new byte[256 * 1024];
        new Random(42).nextBytes(expected);

        final SharedSegmentStream stream = new SharedSegmentStream("https://a.com/0.ts", null, "video/mp2t", expected.length);
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final CountDownLatch readerStarted = new CountDownLatch(1);
        final CountDownLatch readerDone = new CountDownLatch(1);

        Thread consumer = new Thread(() -> {
            try (SharedSegmentStream.Reader r = stream.openReader()) {
                readerStarted.countDown();
                byte[] buf = new byte[4096];
                int n;
                while ((n = r.read(buf, 0, buf.length)) >= 0) {
                    received.write(buf, 0, n);
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                readerDone.countDown();
            }
        });
        consumer.start();
        assertTrue(readerStarted.await(2, TimeUnit.SECONDS));

        for (int off = 0; off < expected.length; off += 7777) {
            int len = Math.min(7777, expected.length - off);
            assertTrue(stream.write(expected, off, len));
        }
        byte[] completed = stream.end();
        assertNotNull(completed);
        assertTrue(readerDone.await(3, TimeUnit.SECONDS));
        assertArrayEquals(expected, received.toByteArray());

        // end() 完成后立刻打开新 Reader 不出现空读
        ByteArrayOutputStream lateRead = new ByteArrayOutputStream();
        try (SharedSegmentStream.Reader r2 = stream.openReader()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = r2.read(buf, 0, buf.length)) >= 0) {
                lateRead.write(buf, 0, n);
            }
        }
        assertArrayEquals(expected, lateRead.toByteArray());
    }

    @Test
    public void closingReaderWakesBlockedRead() throws Exception {
        SharedSegmentStream stream = new SharedSegmentStream(
                "https://a.com/close.ts", null, "video/mp2t", -1);
        SharedSegmentStream.Reader reader = stream.openReader();
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch readFinished = new CountDownLatch(1);
        AtomicInteger readResult = new AtomicInteger(Integer.MIN_VALUE);

        Thread consumer = new Thread(() -> {
            byte[] buffer = new byte[16];
            readStarted.countDown();
            try {
                readResult.set(reader.read(buffer, 0, buffer.length));
            } catch (IOException e) {
                readResult.set(-2);
            } finally {
                readFinished.countDown();
            }
        });
        consumer.start();

        assertTrue(readStarted.await(2, TimeUnit.SECONDS));
        reader.close();
        assertTrue("close must wake a blocked consumer", readFinished.await(2, TimeUnit.SECONDS));
        assertEquals(-1, readResult.get());
    }

    @Test
    public void producerFailureWakesBlockedRead() throws Exception {
        SharedSegmentStream stream = new SharedSegmentStream(
                "https://a.com/fail.ts", null, "video/mp2t", -1);
        SharedSegmentStream.Reader reader = stream.openReader();
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch readFinished = new CountDownLatch(1);
        AtomicBoolean readFailed = new AtomicBoolean(false);

        Thread consumer = new Thread(() -> {
            byte[] buffer = new byte[16];
            readStarted.countDown();
            try {
                reader.read(buffer, 0, buffer.length);
            } catch (IOException expected) {
                readFailed.set(true);
            } finally {
                reader.close();
                readFinished.countDown();
            }
        });
        consumer.start();

        assertTrue(readStarted.await(2, TimeUnit.SECONDS));
        stream.fail(new IOException("test upstream failure"));
        assertTrue("failure must wake a blocked consumer", readFinished.await(2, TimeUnit.SECONDS));
        assertTrue(readFailed.get());
    }

    @Test
    public void idleLimitStopsEarlyWhileActiveReaderAllowsStreamingBeyondIdleLimit() throws Exception {
        // 无 Reader 时超过 idleLimit(64KB) 返回 false 早停
        SharedSegmentStream idleStream = new SharedSegmentStream("https://a.com/big.ts", null, "video/mp2t", -1,
                64 * 1024, 256 * 1024);
        byte[] block = new byte[32 * 1024];
        assertTrue(idleStream.write(block, 0, block.length));
        assertTrue(idleStream.write(block, 0, block.length));
        assertFalse(idleStream.write(block, 0, block.length));
        assertTrue(idleStream.isFailed());

        // 有活跃 Reader 时允许超过 idleLimit(64KB) 持续透传到 160KB
        SharedSegmentStream activeStream = new SharedSegmentStream("https://a.com/big2.ts", null, "video/mp2t", -1,
                64 * 1024, 256 * 1024);
        try (SharedSegmentStream.Reader r = activeStream.openReader()) {
            for (int i = 0; i < 5; i++) {
                assertTrue(activeStream.write(block, 0, block.length));
            }
            activeStream.end();
            int total = 0;
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = r.read(buf, 0, buf.length)) >= 0) {
                total += n;
            }
            assertEquals(5 * 32 * 1024, total);
        }
    }

    @Test
    public void cacheEvictsLargeSegmentAfterReadKeepsManifestAndKeyAndRespectsTtl() {
        AtomicLong now = new AtomicLong(1_000_000L);
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, now::get);

        byte[] manifest = "#EXTM3U\n#EXTINF:5,\n0.ts\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8);
        byte[] key16 = new byte[16];
        byte[] largeSeg = new byte[128 * 1024]; // > 64KB

        cache.putWarmed("https://a.com/index.m3u8", null, "application/vnd.apple.mpegurl", manifest, true);
        cache.putWarmed("https://a.com/key.bin", null, "application/octet-stream", key16, true);
        cache.putWarmed("https://a.com/0.ts", null, "video/mp2t", largeSeg, false);

        // 大首片读一次后即逐出
        assertNotNull(cache.getWarmed("https://a.com/0.ts", true));
        assertNull(cache.getWarmed("https://a.com/0.ts", true));

        // 清单与 Key 在 TTL 内可重复读取
        assertNotNull(cache.getWarmed("https://a.com/index.m3u8", true));
        assertNotNull(cache.getWarmed("https://a.com/index.m3u8", true));
        assertNotNull(cache.getWarmed("https://a.com/key.bin", true));

        // 超过 TTL 后自动失效
        now.addAndGet(180_001L);
        assertNull(cache.getWarmed("https://a.com/index.m3u8", true));
        assertNull(cache.getWarmed("https://a.com/key.bin", true));
    }

    @Test
    public void cancelGroupExceptAbortsOnlyLosers() {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        SharedSegmentStream winner = new SharedSegmentStream("https://win.com/0.ts", null, "video/mp2t", -1);
        SharedSegmentStream loser = new SharedSegmentStream("https://lose.com/0.ts", null, "video/mp2t", -1);
        SharedSegmentStream otherGroup = new SharedSegmentStream("https://other.com/0.ts", null, "video/mp2t", -1);

        AtomicBoolean loserHookCalled = new AtomicBoolean(false);
        loser.setCancelHook(() -> loserHookCalled.set(true));

        cache.registerShared("https://win.com/0.ts", "g1", winner, null);
        cache.registerShared("https://lose.com/0.ts", "g1", loser, null);
        cache.registerShared("https://other.com/0.ts", "g2", otherGroup, null);

        cache.cancelGroupExcept("g1", "https://win.com/0.ts");

        assertFalse(winner.isFailed());
        assertNotNull(cache.getShared("https://win.com/0.ts"));
        assertTrue(loser.isFailed());
        assertTrue(loserHookCalled.get());
        assertNull(cache.getShared("https://lose.com/0.ts"));
        assertFalse(otherGroup.isFailed());
        assertNotNull(cache.getShared("https://other.com/0.ts"));
    }

    @Test
    public void warmMediaDataSourceFallsBackToDelegateWhenSharedStreamFailsAtZeroBytes() throws Exception {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        SharedSegmentStream shared = new SharedSegmentStream("https://cdn.example.com/seg0.ts", null, "video/mp2t", -1);
        cache.registerShared("https://cdn.example.com/seg0.ts", "g1", shared, null);

        byte[] fallbackPayload = "FALLBACK_TS_BYTES".getBytes(StandardCharsets.UTF_8);
        AtomicInteger delegateOpens = new AtomicInteger(0);
        StubHttpDataSource delegate = new StubHttpDataSource(fallbackPayload, delegateOpens);

        WarmMediaDataSource ds = new WarmMediaDataSource(delegate, cache, () -> true);
        ds.openForTest("https://cdn.example.com/seg0.ts", true);

        // 模拟生产者尚未写入任何字节即网络断流
        shared.fail(new IOException("upstream reset"));

        byte[] out = new byte[64];
        int n = ds.read(out, 0, out.length);
        assertEquals(fallbackPayload.length, n);
        assertEquals(1, delegateOpens.get());
        byte[] actual = new byte[n];
        System.arraycopy(out, 0, actual, 0, n);
        assertArrayEquals(fallbackPayload, actual);
        ds.close();
    }

    @Test
    public void registerContextDoesNotDowngradePreserveTimeline() {
        WarmMediaCache cache = new WarmMediaCache(1024 * 1024, 60_000L, () -> 1000L);
        String url = "https://cdn.example.com/sub/index.m3u8";
        cache.registerContext(url, "siteA", true);
        cache.registerContext(url, "siteA", false);
        WarmMediaCache.UrlContext ctx = cache.getContext(url);
        assertNotNull(ctx);
        assertEquals("siteA", ctx.sourceKey);
        assertTrue(ctx.preserveTimeline);
    }


    @Test
    public void delayedOldGenerationRegistrationMustNotReplaceNewGeneration() throws Exception {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        String url = "https://cdn.example.com/generation.ts";
        SharedSegmentStream g1 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        SharedSegmentStream g2 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        CountDownLatch allowG1Register = new CountDownLatch(1);
        CountDownLatch g1Registered = new CountDownLatch(1);

        Thread delayedG1 = new Thread(() -> {
            try {
                assertTrue(allowG1Register.await(2, TimeUnit.SECONDS));
                cache.registerShared(url, "G1", g1, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                g1Registered.countDown();
            }
        });
        delayedG1.start();

        cache.registerShared(url, "G2", g2, null);
        allowG1Register.countDown();
        assertTrue(g1Registered.await(2, TimeUnit.SECONDS));
        assertSame("late G1 registration must not replace G2", g2, cache.getShared(url));
        assertFalse("stale G1 must not remain active", g1.isFailed());
    }

    @Test
    public void delayedOldGenerationUnregisterMustNotRemoveNewGeneration() {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        String url = "https://cdn.example.com/unregister.ts";
        SharedSegmentStream g1 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        SharedSegmentStream g2 = new SharedSegmentStream(url, null, "video/mp2t", -1);

        cache.registerShared(url, "G1", g1, null);
        cache.registerShared(url, "G2", g2, null);
        cache.unregisterShared(url, g1);

        assertSame("G1 cleanup must not unregister G2", g2, cache.getShared(url));
        assertFalse(g2.isFailed());
    }

    @Test
    public void cancellingOldGenerationMustNotCancelNewGenerationCall() {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        String url = "https://cdn.example.com/cancel.ts";
        SharedSegmentStream g1 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        SharedSegmentStream g2 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        AtomicInteger g1Cancels = new AtomicInteger();
        AtomicInteger g2Cancels = new AtomicInteger();

        cache.registerShared(url, "G1", g1, trackingCall(g1Cancels));
        cache.registerShared(url, "G2", g2, trackingCall(g2Cancels));

        // Replacement cancels only the displaced G1 flow; later G1 cleanup is idempotent.
        g1.abort();
        assertTrue(g1Cancels.get() > 0);
        assertEquals("G2 Call must remain live", 0, g2Cancels.get());
        assertSame(g2, cache.getShared(url));
    }

    @Test
    public void abortWakesReaderBlockedOnEmptySharedStream() throws Exception {
        SharedSegmentStream g1 = new SharedSegmentStream(
                "https://cdn.example.com/wait.ts", null, "video/mp2t", -1);
        SharedSegmentStream.Reader reader = g1.openReader();
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch readFinished = new CountDownLatch(1);
        AtomicBoolean readFailed = new AtomicBoolean(false);

        Thread consumer = new Thread(() -> {
            try {
                readStarted.countDown();
                reader.read(new byte[32], 0, 32);
            } catch (IOException expected) {
                readFailed.set(true);
            } finally {
                reader.close();
                readFinished.countDown();
            }
        });
        consumer.start();

        assertTrue(readStarted.await(2, TimeUnit.SECONDS));
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (consumer.getState() != Thread.State.WAITING && System.nanoTime() < waitDeadline) {
            Thread.yield();
        }
        assertEquals("Reader must be waiting before cancellation", Thread.State.WAITING, consumer.getState());
        g1.abort();
        assertTrue("abort must signal a blocked Reader", readFinished.await(2, TimeUnit.SECONDS));
        assertTrue(readFailed.get());
    }

    @Test
    public void partialSharedDeliveryMustNeverContinueFromNewGenerationOrDelegate() throws Exception {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        String url = "https://cdn.example.com/no-splice.ts";
        SharedSegmentStream g1 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        SharedSegmentStream g2 = new SharedSegmentStream(url, null, "video/mp2t", -1);
        cache.registerShared(url, "G1", g1, null);

        byte[] first = "G1_PART".getBytes(StandardCharsets.UTF_8);
        assertTrue(g1.write(first, 0, first.length));
        AtomicInteger delegateOpens = new AtomicInteger();
        StubHttpDataSource delegate = new StubHttpDataSource(
                "DELEGATE".getBytes(StandardCharsets.UTF_8), delegateOpens);
        WarmMediaDataSource ds = new WarmMediaDataSource(delegate, cache, () -> true);
        ds.openForTest(url, true);

        byte[] out = new byte[32];
        int n = ds.read(out, 0, out.length);
        assertEquals(first.length, n);
        assertArrayEquals(first, copyOf(out, n));

        // A newer generation replaces G1 and aborts its stream. The current reader
        // has already emitted bytes, so it must fail rather than switch source.
        cache.registerShared(url, "G2", g2, null);
        boolean failed = false;
        try {
            ds.read(out, 0, out.length);
        } catch (HttpDataSource.HttpDataSourceException expected) {
            failed = true;
        } finally {
            ds.close();
        }
        assertTrue("post-delivery G1 failure must propagate", failed);
        assertEquals("no DELEGATE fallback after partial SHARED delivery", 0, delegateOpens.get());
        assertSame(g2, cache.getShared(url));
    }

    @Test
    public void delegateOpenReadCloseContractRemainsUnchanged() throws Exception {
        WarmMediaCache cache = new WarmMediaCache(2 * 1024 * 1024, 180_000L, System::currentTimeMillis);
        byte[] payload = "DIRECT".getBytes(StandardCharsets.UTF_8);
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        StubHttpDataSource delegate = new StubHttpDataSource(payload, opens, reads, closes);
        WarmMediaDataSource ds = new WarmMediaDataSource(delegate, cache, () -> true);

        long length = ds.openForTest("https://cdn.example.com/direct.ts", true);
        assertEquals(payload.length, length);
        byte[] out = new byte[32];
        int n = ds.read(out, 0, out.length);
        assertEquals(payload.length, n);
        assertArrayEquals(payload, copyOf(out, n));
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(out, 0, out.length));
        ds.close();

        assertEquals(1, opens.get());
        assertEquals(2, reads.get());
        assertEquals(1, closes.get());
    }

    private static byte[] copyOf(byte[] source, int length) {
        byte[] result = new byte[length];
        System.arraycopy(source, 0, result, 0, length);
        return result;
    }

    private static Call trackingCall(AtomicInteger cancelCount) {
        return (Call) Proxy.newProxyInstance(
                Call.class.getClassLoader(),
                new Class<?>[]{Call.class},
                (proxy, method, args) -> {
                    if ("cancel".equals(method.getName())) {
                        cancelCount.incrementAndGet();
                        return null;
                    }
                    if ("isCanceled".equals(method.getName())) return cancelCount.get() > 0;
                    if ("isExecuted".equals(method.getName())) return false;
                    if ("clone".equals(method.getName())) return proxy;
                    if ("toString".equals(method.getName())) return "TrackingCall";
                    return null;
                });
    }

    private static final class StubHttpDataSource extends BaseDataSource implements HttpDataSource {
        private final byte[] payload;
        private final AtomicInteger opens;
        private final AtomicInteger reads;
        private final AtomicInteger closes;
        private int pos = 0;

        StubHttpDataSource(byte[] payload, AtomicInteger opens) {
            this(payload, opens, new AtomicInteger(), new AtomicInteger());
        }

        StubHttpDataSource(byte[] payload, AtomicInteger opens, AtomicInteger reads, AtomicInteger closes) {
            super(true);
            this.payload = payload;
            this.opens = opens;
            this.reads = reads;
            this.closes = closes;
        }

        @Override
        public long open(DataSpec dataSpec) {
            opens.incrementAndGet();
            pos = 0;
            return payload.length;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            reads.incrementAndGet();
            if (pos >= payload.length) return C.RESULT_END_OF_INPUT;
            int n = Math.min(length, payload.length - pos);
            System.arraycopy(payload, pos, buffer, offset, n);
            pos += n;
            return n;
        }

        @Override public void close() { closes.incrementAndGet(); }
        @Override @Nullable public android.net.Uri getUri() { return null; }
        @Override public int getResponseCode() { return 200; }
        @Override public Map<String, List<String>> getResponseHeaders() { return Collections.emptyMap(); }
        @Override public void setRequestProperty(String name, String value) {}
        @Override public void clearRequestProperty(String name) {}
        @Override public void clearAllRequestProperties() {}
    }
}
