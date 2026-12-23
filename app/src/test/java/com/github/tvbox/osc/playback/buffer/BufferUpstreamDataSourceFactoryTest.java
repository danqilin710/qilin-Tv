package com.github.tvbox.osc.playback.buffer;

import com.qilin.buffer.repository.BufferRepository;
import com.qilin.playback.engine.vod.TaskCallScope;
import okhttp3.OkHttpClient;
import org.junit.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.fail;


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
    public void acceptsCaseInsensitiveContentRangeUnit() throws Exception {
        assertEquals(10L, BufferUpstreamDataSourceFactory.validatePartialContentRange(
                "Bytes 0-9/10", 0L, 10L));
    }

    @Test
    public void acceptsUppercaseContentRangeUnit() throws Exception {
        assertEquals(10L, BufferUpstreamDataSourceFactory.validatePartialContentRange(
                "BYTES 0-9/10", 0L, 10L));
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
    public void acceptsOpenEndedRangeThatReachesKnownResourceEnd() throws Exception {
        assertEquals(50L, BufferUpstreamDataSourceFactory.validatePartialContentRange(
                "bytes 100-149/150", 100L, androidx.media3.common.C.LENGTH_UNSET));
    }

    @Test
    public void rejectsTruncatedOpenEndedRangeWhenResourceEndIsKnown() throws Exception {
        assertInvalidRange("bytes 100-149/1000", 100L,
                androidx.media3.common.C.LENGTH_UNSET);
    }

    @Test
    public void acceptsOpenEndedRangeWhenCompleteLengthIsUnknown() throws Exception {
        assertEquals(50L, BufferUpstreamDataSourceFactory.validatePartialContentRange(
                "bytes 100-149/*", 100L, androidx.media3.common.C.LENGTH_UNSET));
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
    public void headerFingerprintMatchesOkHttpCaseInsensitiveLastValueWins() {
        Map<String, String> first = new LinkedHashMap<String, String>();
        first.put("Authorization", "Bearer alpha");
        first.put("authorization", "Bearer beta");
        Map<String, String> sameEffectiveHeader = new LinkedHashMap<String, String>();
        sameEffectiveHeader.put("Authorization", "Bearer beta");
        Map<String, String> reversed = new LinkedHashMap<String, String>();
        reversed.put("authorization", "Bearer beta");
        reversed.put("Authorization", "Bearer alpha");

        assertEquals(BufferUpstreamDataSourceFactory.headerFingerprint(first),
                BufferUpstreamDataSourceFactory.headerFingerprint(sameEffectiveHeader));
        assertNotEquals(BufferUpstreamDataSourceFactory.headerFingerprint(first),
                BufferUpstreamDataSourceFactory.headerFingerprint(reversed));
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
    @Test
    public void cancelledQueuedProducerCanBeRemovedWithoutWaitingForWorker() throws Exception {
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(2));
        final CountDownLatch workerStarted = new CountDownLatch(1);
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final AtomicBoolean queuedTaskRan = new AtomicBoolean(false);
        Runnable blocker = new Runnable() {
            @Override public void run() {
                workerStarted.countDown();
                try {
                    releaseWorker.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Runnable cancelledProducer = new Runnable() {
            @Override public void run() { queuedTaskRan.set(true); }
        };
        try {
            executor.execute(blocker);
            org.junit.Assert.assertTrue(workerStarted.await(2, TimeUnit.SECONDS));
            executor.execute(cancelledProducer);
            org.junit.Assert.assertEquals(1, executor.getQueue().size());

            org.junit.Assert.assertTrue(BufferUpstreamDataSourceFactory
                    .removeQueuedProducer(executor, cancelledProducer));
            org.junit.Assert.assertEquals(0, executor.getQueue().size());
            releaseWorker.countDown();
            executor.shutdown();
            org.junit.Assert.assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
            org.junit.Assert.assertFalse(queuedTaskRan.get());
        } finally {
            releaseWorker.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void closeIsIdempotentAndRejectsNewDataSources() {
        BufferUpstreamDataSourceFactory factory = new BufferUpstreamDataSourceFactory(
                new BufferRepository(BufferRepository.Policy.defaults(),
                        () -> System.currentTimeMillis()),
                new OkHttpClient());
        factory.close();
        factory.close();
        try {
            factory.createDataSource(null, null);
            fail("Expected closed factory to reject new DataSources");
        } catch (IllegalStateException expected) {
            // Expected: shutdown is terminal and idempotent.
        }
    }

}
