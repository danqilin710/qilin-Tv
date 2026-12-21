package com.qilin.buffer.repository;

import com.qilin.buffer.core.BufferStream;
import org.junit.Test;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

public class BufferRepositoryTest {
    @Test public void representationIdentitySeparatesSameResource() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L));
        BufferRepository.Key oldVersion = key("https://cdn.example/video.mp4", "etag:v1");
        BufferRepository.Key newVersion = key("https://cdn.example/video.mp4", "etag:v2");
        BufferStream stream = repository.create(oldVersion, new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[]{1, 2, 3}, 0, 3);
        writer.complete();
        assertTrue(repository.contains(oldVersion));
        assertFalse(repository.contains(newVersion));
        repository.close();
    }

    @Test public void ttlCannotEvictAnActiveReaderLease() throws Exception {
        AtomicLong now = new AtomicLong(1000L);
        BufferRepository repository = newRepository(now);
        BufferRepository.Key key = key("resource", "etag:1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[]{4, 5, 6}, 0, 3);
        writer.complete();
        BufferRepository.ReaderLease lease = repository.openReader(key, 0);
        now.addAndGet(10_001L);
        repository.evictExpired();
        assertTrue(repository.contains(key));
        lease.close();
        repository.evictExpired();
        assertFalse(repository.contains(key));
        repository.close();
    }

    @Test public void repositoryCloseCancelsProducerAndStream() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L));
        BufferRepository.Key key = key("resource", "etag:1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 128));
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        repository.attachProducer(key, new BufferRepository.ProducerHandle() {
            @Override public boolean isRunning() { return !cancelled.get(); }
            @Override public void cancel() { cancelled.set(true); }
        });
        repository.close();
        assertTrue(cancelled.get());
        assertEquals(BufferStream.State.CANCELLED, stream.state());
    }

    private static BufferRepository newRepository(final AtomicLong now) {
        return new BufferRepository(new BufferRepository.Policy(10_000L, 8, 1024L),
                new BufferRepository.Clock() {
                    @Override public long nowMillis() { return now.get(); }
                });
    }

    private static BufferRepository.Key key(String resource, String version) {
        return new BufferRepository.Key(resource,
                new BufferRepository.RepresentationIdentity(version));
    }
}
