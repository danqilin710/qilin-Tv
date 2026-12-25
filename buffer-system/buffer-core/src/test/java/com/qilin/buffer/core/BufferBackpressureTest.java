package com.qilin.buffer.core;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class BufferBackpressureTest {
    @Test public void writerWaitsAtLimitAndResumesAfterReaderReleasesAChunk() throws Exception {
        final BufferStream stream = new BufferStream.Segmented(new BufferStream.Limits(4, 8));
        final BufferStream.Writer writer = stream.openWriter();
        final CountDownLatch atLimit = new CountDownLatch(1);
        final CountDownLatch producerDone = new CountDownLatch(1);
        final AtomicReference<Throwable> producerFailure = new AtomicReference<Throwable>();

        Thread producer = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    writer.write(new byte[]{0,1,2,3,4,5,6,7}, 0, 8);
                    atLimit.countDown();
                    writer.write(new byte[]{8,9,10,11}, 0, 4);
                    writer.complete();
                } catch (Throwable error) {
                    producerFailure.set(error);
                } finally { producerDone.countDown(); }
            }
        });
        producer.start();
        assertTrue(atLimit.await(2, TimeUnit.SECONDS));

        BufferStream.Reader reader = stream.openReader(0);
        byte[] firstChunk = new byte[4];
        assertEquals(4, reader.read(firstChunk, 0, 4));
        assertArrayEquals(new byte[]{0,1,2,3}, firstChunk);

        assertTrue(producerDone.await(2, TimeUnit.SECONDS));
        if (producerFailure.get() != null) throw new AssertionError(producerFailure.get());

        ByteArrayOutputStream rest = new ByteArrayOutputStream();
        byte[] block = new byte[4];
        int count;
        while ((count = reader.read(block, 0, block.length)) != -1) rest.write(block, 0, count);
        reader.close();
        assertArrayEquals(new byte[]{4,5,6,7,8,9,10,11}, rest.toByteArray());
        assertEquals(0L, stream.retainedBytes());
    }
}
