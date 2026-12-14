package com.qilin.tv.livekernel.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class LiveRequestCoordinatorTest {

    @Test
    public void onlyLatestRequestCanPublishResult() throws Exception {
        LiveRequestCoordinator coordinator = new LiveRequestCoordinator();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        AtomicLong deliveredId = new AtomicLong();

        try {
            long firstId = coordinator.submit(() -> {
                firstStarted.countDown();
                boolean released = false;
                while (!released) {
                    try {
                        released = releaseFirst.await(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        // Simulate a resolver whose underlying operation is slow to cancel.
                    }
                }
                return request("https://example.invalid/old.m3u8");
            }, 5_000L, callback(deliveredId, secondDone));

            assertTrue(firstStarted.await(2, TimeUnit.SECONDS));
            long secondId = coordinator.submit(
                    () -> request("https://example.invalid/new.m3u8"),
                    5_000L,
                    callback(deliveredId, secondDone)
            );
            releaseFirst.countDown();

            assertTrue(secondDone.await(2, TimeUnit.SECONDS));
            assertTrue(secondId > firstId);
            assertEquals(secondId, deliveredId.get());
        } finally {
            releaseFirst.countDown();
            coordinator.close();
        }
    }

    @Test
    public void timeoutCancelsRequestAndReportsOnce() throws Exception {
        LiveRequestCoordinator coordinator = new LiveRequestCoordinator();
        CountDownLatch timedOut = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();

        try {
            coordinator.submit(() -> {
                Thread.sleep(5_000L);
                return request("https://example.invalid/late.m3u8");
            }, 50L, new LiveRequestCoordinator.Callback() {
                @Override public void onResolved(long id, LivePlaybackRequest request) {
                    callbacks.incrementAndGet();
                }
                @Override public void onFailed(long id, Throwable error) {
                    callbacks.incrementAndGet();
                }
                @Override public void onTimeout(long id) {
                    callbacks.incrementAndGet();
                    timedOut.countDown();
                }
            });

            assertTrue(timedOut.await(2, TimeUnit.SECONDS));
            Thread.sleep(100L);
            assertEquals(1, callbacks.get());
        } finally {
            coordinator.close();
        }
    }

    @Test
    public void cancelAndCloseSuppressLateCallbacks() throws Exception {
        LiveRequestCoordinator coordinator = new LiveRequestCoordinator();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();

        try {
            long id = coordinator.submit(() -> {
                started.countDown();
                boolean done = false;
                while (!done) {
                    try {
                        done = release.await(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        // Deliberately emulate a non-cooperative resolver.
                    }
                }
                return request("https://example.invalid/cancelled.m3u8");
            }, 5_000L, new LiveRequestCoordinator.Callback() {
                @Override public void onResolved(long requestId, LivePlaybackRequest request) {
                    callbacks.incrementAndGet();
                }
                @Override public void onFailed(long requestId, Throwable error) {
                    callbacks.incrementAndGet();
                }
                @Override public void onTimeout(long requestId) {
                    callbacks.incrementAndGet();
                }
            });

            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertTrue(coordinator.cancel(id));
            assertFalse(coordinator.cancel(id));
            release.countDown();
            Thread.sleep(150L);
            assertEquals(0, callbacks.get());
        } finally {
            release.countDown();
            coordinator.close();
        }

        assertTrue(coordinator.isClosed());
    }

    private static LivePlaybackRequest request(String url) {
        return new LivePlaybackRequest(url, Collections.emptyMap(), null);
    }

    private static LiveRequestCoordinator.Callback callback(
            AtomicLong deliveredId,
            CountDownLatch done
    ) {
        return new LiveRequestCoordinator.Callback() {
            @Override public void onResolved(long id, LivePlaybackRequest request) {
                deliveredId.set(id);
                done.countDown();
            }
            @Override public void onFailed(long id, Throwable error) {
                done.countDown();
            }
            @Override public void onTimeout(long id) {
                done.countDown();
            }
        };
    }
}
