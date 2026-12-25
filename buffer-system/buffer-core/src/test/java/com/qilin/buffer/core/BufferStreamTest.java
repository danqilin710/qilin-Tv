package com.qilin.buffer.core;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class BufferStreamTest {
    @Test public void concurrentProducerConsumerPreservesBytes() throws Exception {
        final byte[] expected = new byte[512 * 1024];
        new Random(42).nextBytes(expected);
        final BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(4096, 32 * 1024));
        final BufferStream.Writer writer = stream.openWriter();
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final CountDownLatch done = new CountDownLatch(1);
        Thread consumer = new Thread(new Runnable() {
            @Override public void run() {
                try (BufferStream.Reader reader = stream.openReader(0)) {
                    byte[] block = new byte[3001];
                    int count;
                    while ((count = reader.read(block, 0, block.length)) != -1) received.write(block, 0, count);
                } catch (Throwable error) { failure.set(error); }
                finally { done.countDown(); }
            }
        });
        consumer.start();
        for (int offset = 0; offset < expected.length; offset += 7777) {
            int length = Math.min(7777, expected.length - offset);
            writer.write(expected, offset, length);
        }
        writer.complete();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertArrayEquals(expected, received.toByteArray());
        assertEquals(BufferStream.State.COMPLETED, stream.state());
    }

    @Test public void twoConcurrentReadersReceiveIdenticalData() throws Exception {
        final BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(32, 256));
        final byte[] expected = new byte[4096];
        new Random(7).nextBytes(expected);
        final BufferStream.Writer writer = stream.openWriter();
        final ByteArrayOutputStream first = new ByteArrayOutputStream();
        final ByteArrayOutputStream second = new ByteArrayOutputStream();
        final CountDownLatch ready = new CountDownLatch(2);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Runnable consumerA = consumer(stream, first, ready, start, failure);
        Runnable consumerB = consumer(stream, second, ready, start, failure);
        Thread a = new Thread(consumerA);
        Thread b = new Thread(consumerB);
        a.start(); b.start();
        assertTrue(ready.await(2, TimeUnit.SECONDS));
        start.countDown();
        for (int i = 0; i < expected.length; i += 113) {
            int n = Math.min(113, expected.length - i);
            writer.write(expected, i, n);
        }
        writer.complete();
        a.join(3000); b.join(3000);
        assertFalse(a.isAlive()); assertFalse(b.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertArrayEquals(expected, first.toByteArray());
        assertArrayEquals(expected, second.toByteArray());
    }

    private Runnable consumer(final BufferStream stream, final ByteArrayOutputStream out,
                              final CountDownLatch ready, final CountDownLatch start,
                              final AtomicReference<Throwable> failure) {
        return new Runnable() {
            @Override public void run() {
                try (BufferStream.Reader reader = stream.openReader(0)) {
                    ready.countDown();
                    start.await();
                    byte[] bytes = new byte[97];
                    int n;
                    while ((n = reader.read(bytes, 0, bytes.length)) != -1) out.write(bytes, 0, n);
                } catch (Throwable error) { failure.compareAndSet(null, error); }
            }
        };
    }

    @Test public void failureIsDeliveredAfterAlreadyProducedBytes() throws Exception {
        BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        BufferStream.Reader reader = stream.openReader(0);
        IOException cause = new IOException("synthetic upstream failure");
        byte[] expected = new byte[]{1,2,3,4,5};
        writer.write(expected, 0, expected.length);
        writer.fail(cause);
        byte[] output = new byte[16];
        assertEquals(expected.length, reader.read(output, 0, output.length));
        assertArrayEquals(expected, java.util.Arrays.copyOf(output, expected.length));
        try {
            reader.read(output, 0, output.length);
            fail("expected producer failure");
        } catch (BufferStream.BufferException error) {
            assertSame(cause, error.getCause());
        }
        reader.close();
    }

    @Test public void cancellingOneReaderDoesNotCancelAnother() throws Exception {
        BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        BufferStream.Reader first = stream.openReader(0);
        BufferStream.Reader second = stream.openReader(0);
        byte[] expected = "independent-readers".getBytes("UTF-8");
        writer.write(expected, 0, expected.length);
        writer.complete();
        first.cancel(); first.cancel(); first.close();
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] block = new byte[5];
        int count;
        while ((count = second.read(block, 0, block.length)) != -1) received.write(block, 0, count);
        second.close();
        assertArrayEquals(expected, received.toByteArray());
    }

    @Test public void producerCancellationWakesWaitingReaderAndIsIdempotent() throws Exception {
        final BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(16, 64));
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Throwable> result = new AtomicReference<Throwable>();
        Thread consumer = new Thread(new Runnable() {
            @Override public void run() {
                try (BufferStream.Reader reader = stream.openReader(0)) {
                    reader.read(new byte[8], 0, 8);
                } catch (Throwable error) { result.set(error); }
                finally { done.countDown(); }
            }
        });
        consumer.start();
        Thread.sleep(30L);
        stream.cancel(); stream.cancel();
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertTrue(result.get() instanceof BufferStream.BufferException);
        assertEquals(BufferStream.State.CANCELLED, stream.state());
    }
}
