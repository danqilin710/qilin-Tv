package com.qilin.buffer.core;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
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
                    while ((count = reader.read(block, 0, block.length)) != -1) {
                        received.write(block, 0, count);
                    }
                } catch (Throwable error) {
                    failure.set(error);
                } finally { done.countDown(); }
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

    @Test public void cancellingOneReaderDoesNotCancelAnother() throws Exception {
        BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        BufferStream.Reader first = stream.openReader(0);
        BufferStream.Reader second = stream.openReader(0);
        byte[] expected = "independent-readers".getBytes("UTF-8");
        writer.write(expected, 0, expected.length);
        writer.complete();
        first.cancel();

        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] block = new byte[5];
        int count;
        while ((count = second.read(block, 0, block.length)) != -1) received.write(block, 0, count);
        second.close();
        assertArrayEquals(expected, received.toByteArray());
        assertEquals(BufferStream.State.COMPLETED, stream.state());
    }

    @Test public void producerCancellationWakesWaitingReader() throws Exception {
        final BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(16, 64));
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Throwable> result = new AtomicReference<Throwable>();
        Thread consumer = new Thread(new Runnable() {
            @Override public void run() {
                try (BufferStream.Reader reader = stream.openReader(0)) {
                    reader.read(new byte[8], 0, 8);
                } catch (Throwable error) {
                    result.set(error);
                } finally { done.countDown(); }
            }
        });
        consumer.start();
        Thread.sleep(30L);
        stream.cancel();
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertTrue(result.get() instanceof BufferStream.BufferException);
    }
}
