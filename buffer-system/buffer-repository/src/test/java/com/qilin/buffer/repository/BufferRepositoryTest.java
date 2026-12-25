package com.qilin.buffer.repository;

import com.qilin.buffer.core.BufferStream;
import org.junit.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class BufferRepositoryTest {
    @Test public void representationIdentitySeparatesSameResource() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L), 1024L);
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

    @Test public void immutableRevisionAndValidatedStrongEtagAreCrossSessionIdentities() {
        BufferRepository.RepresentationIdentity revision =
                BufferRepository.RepresentationIdentity.immutableRevision("generation-7", "p1-policy-1");
        BufferRepository.RepresentationIdentity strong =
                BufferRepository.RepresentationIdentity.validatedStrongEtag("generation-7", "p1-policy-1");
        assertTrue(revision.canReuseAcrossSessions());
        assertTrue(strong.canReuseAcrossSessions());
        assertNotEquals(revision, strong);
        assertEquals(BufferRepository.RepresentationIdentity.immutableRevision("generation-7", "p1-policy-1"),
                revision);
    }

    @Test public void weakEtagAndLastModifiedAreSessionScoped() {
        BufferRepository.RepresentationIdentity weakA =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.WEAK_ETAG,
                        "opaque-weak-generation", "session-A", "p1-policy-1");
        BufferRepository.RepresentationIdentity weakASameSession =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.WEAK_ETAG,
                        "opaque-weak-generation", "session-A", "p1-policy-1");
        BufferRepository.RepresentationIdentity weakB =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.WEAK_ETAG,
                        "opaque-weak-generation", "session-B", "p1-policy-1");
        BufferRepository.RepresentationIdentity modified =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.LAST_MODIFIED,
                        "opaque-last-modified-generation", "session-A", "p1-policy-1");

        assertFalse(weakA.canReuseAcrossSessions());
        assertEquals(weakA, weakASameSession);
        assertNotEquals(weakA, weakB);
        assertNotEquals(weakA, modified);
    }

    @Test public void unvalidatedIdentityIsSessionScoped() {
        BufferRepository.RepresentationIdentity first =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.UNVALIDATED,
                        "opaque-unvalidated", "session-A", "policy");
        BufferRepository.RepresentationIdentity second =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.UNVALIDATED,
                        "opaque-unvalidated", "session-B", "policy");
        assertFalse(first.canReuseAcrossSessions());
        assertNotEquals(first, second);
        assertEquals(BufferRepository.RepresentationIdentity.ReuseScope.SESSION_ONLY,
                first.reuseScope());
    }

    @Test public void identityPolicyVersionParticipatesInEquality() {
        BufferRepository.RepresentationIdentity oldPolicy =
                BufferRepository.RepresentationIdentity.validatedStrongEtag("same-generation", "policy-1");
        BufferRepository.RepresentationIdentity newPolicy =
                BufferRepository.RepresentationIdentity.validatedStrongEtag("same-generation", "policy-2");
        assertNotEquals(oldPolicy, newPolicy);
    }

    @Test public void crossSessionReuseRejectsWeakAndLastModifiedValidators() {
        BufferRepository.RepresentationIdentity weak =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.WEAK_ETAG,
                        "opaque-weak", "session", "policy");
        BufferRepository.RepresentationIdentity modified =
                BufferRepository.RepresentationIdentity.sessionOnly(
                        BufferRepository.RepresentationIdentity.VersionKind.LAST_MODIFIED,
                        "opaque-modified", "session", "policy");
        assertFalse(weak.canReuseAcrossSessions());
        assertFalse(modified.canReuseAcrossSessions());
        assertEquals(BufferRepository.RepresentationIdentity.ReuseScope.SESSION_ONLY,
                weak.reuseScope());
        assertEquals(BufferRepository.RepresentationIdentity.ReuseScope.SESSION_ONLY,
                modified.reuseScope());

        try {
            BufferRepository.RepresentationIdentity.sessionOnly(
                    BufferRepository.RepresentationIdentity.VersionKind.LAST_MODIFIED,
                    "opaque", "", "policy");
            fail("session id is mandatory");
        } catch (IllegalArgumentException expected) { }
        try {
            BufferRepository.RepresentationIdentity.sessionOnly(
                    BufferRepository.RepresentationIdentity.VersionKind.VALIDATED_STRONG_ETAG,
                    "opaque", "session", "policy");
            fail("strong ETag must use the validated cross-session factory");
        } catch (IllegalArgumentException expected) { }
    }

    @Test public void ttlCannotEvictActiveReaderButReleasesAfterLeaseCloses() throws Exception {
        AtomicLong now = new AtomicLong(1000L);
        BufferRepository repository = newRepository(now, 1024L);
        BufferRepository.Key key = key("resource", "etag:1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[16], 0, 16);
        writer.complete();
        BufferRepository.ReaderLease lease = repository.openReader(key, 0);
        now.addAndGet(10_001L);
        repository.evictExpired();
        assertTrue(repository.contains(key));
        lease.close(); lease.close();
        repository.evictExpired();
        assertFalse(repository.contains(key));
        assertEquals(0L, repository.retainedBytes());
        assertEquals(BufferStream.State.DISPOSED, stream.state());
        repository.close();
    }

    @Test public void repositoryCloseCancelsProducerAndReleasesAllMemory() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L), 1024L);
        BufferRepository.Key key = key("resource", "etag:1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[32], 0, 32);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        repository.attachProducer(key, new BufferRepository.ProducerHandle() {
            @Override public boolean isRunning() { return !cancelled.get(); }
            @Override public void cancel() { cancelled.set(true); }
        });
        repository.close(); repository.close();
        assertTrue(cancelled.get());
        assertEquals(BufferStream.State.DISPOSED, stream.state());
        assertEquals(0L, repository.retainedBytes());
    }

    @Test public void repositoryBudgetIsHardSharedCapAndEvictsIdleTerminalStream() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L), 64L);
        BufferRepository.Key firstKey = key("first", "v1");
        BufferRepository.Key secondKey = key("second", "v1");
        BufferStream first = repository.create(firstKey, new BufferStream.Limits(16, 64));
        BufferStream.Writer firstWriter = first.openWriter();
        firstWriter.write(new byte[64], 0, 64);
        firstWriter.complete();
        assertEquals(64L, repository.retainedBytes());

        BufferStream second = repository.create(secondKey, new BufferStream.Limits(16, 64));
        BufferStream.Writer secondWriter = second.openWriter();
        secondWriter.write(new byte[64], 0, 64);
        secondWriter.complete();

        assertFalse(repository.contains(firstKey));
        assertEquals(BufferStream.State.DISPOSED, first.state());
        assertEquals(64L, repository.retainedBytes());
        assertTrue(repository.retainedBytes() <= repository.maxRetainedBytes());
        repository.close();
        assertEquals(0L, repository.retainedBytes());
    }

    @Test public void activeReaderPreventsPressureEvictionAndConsumptionReleasesBudget() throws Exception {
        final BufferRepository repository = newRepository(new AtomicLong(1000L), 16L);
        BufferRepository.Key firstKey = key("active", "v1");
        BufferRepository.Key secondKey = key("next", "v1");
        BufferStream first = repository.create(firstKey, new BufferStream.Limits(16, 16));
        BufferStream.Writer firstWriter = first.openWriter();
        firstWriter.write(new byte[16], 0, 16);
        firstWriter.complete();
        BufferRepository.ReaderLease lease = repository.openReader(firstKey, 0);

        final BufferStream second = repository.create(secondKey, new BufferStream.Limits(16, 16));
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final CountDownLatch finished = new CountDownLatch(1);
        Thread producer = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferStream.Writer writer = second.openWriter();
                    writer.write(new byte[16], 0, 16);
                    writer.complete();
                } catch (Throwable error) { failure.set(error); }
                finally { finished.countDown(); }
            }
        });
        producer.start();
        Thread.sleep(50L);
        assertTrue(producer.isAlive());
        assertTrue(repository.contains(firstKey));

        byte[] block = new byte[16];
        assertEquals(16, lease.read(block, 0, 16));
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertTrue(repository.retainedBytes() <= 16L);
        lease.close();
        repository.close();
    }

    @Test public void producerCompletionAndTtlEvictionLeaveNoProducerOrChunkReferences() throws Exception {
        AtomicLong now = new AtomicLong(100L);
        BufferRepository repository = newRepository(now, 128L);
        BufferRepository.Key key = key("resource", "etag:1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 128));
        final AtomicBoolean running = new AtomicBoolean(true);
        final BufferRepository.ProducerHandle producerHandle = new BufferRepository.ProducerHandle() {
            @Override public boolean isRunning() { return running.get(); }
            @Override public void cancel() { running.set(false); }
        };
        repository.attachProducer(key, producerHandle);
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[48], 0, 48);
        writer.complete();
        running.set(false);
        repository.detachProducer(key, producerHandle);
        assertEquals(48L, repository.retainedBytes());
        now.addAndGet(10_001L);
        repository.evictExpired();
        assertFalse(repository.contains(key));
        assertEquals(BufferStream.State.DISPOSED, stream.state());
        assertEquals(0L, stream.retainedBytes());
        assertEquals(0L, repository.retainedBytes());
        repository.close();
    }

    @Test public void producerHandleMustBeDetachedAndCanThenBeReplaced() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(100L), 128L);
        BufferRepository.Key key = key("resource", "etag:1");
        repository.create(key, new BufferStream.Limits(16, 128));
        final AtomicBoolean running = new AtomicBoolean(false);
        BufferRepository.ProducerHandle first = new BufferRepository.ProducerHandle() {
            @Override public boolean isRunning() { return running.get(); }
            @Override public void cancel() { running.set(false); }
        };
        BufferRepository.ProducerHandle second = new BufferRepository.ProducerHandle() {
            @Override public boolean isRunning() { return false; }
            @Override public void cancel() { }
        };
        repository.attachProducer(key, first);
        try {
            repository.attachProducer(key, second);
            fail("old producer handle must be explicitly detached");
        } catch (java.io.IOException expected) { }
        repository.detachProducer(key, first);
        repository.attachProducer(key, second);
        repository.close();
    }

    @Test public void failedProducerMemoryIsReleasedWhenEntryIsEvicted() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(100L), 128L);
        BufferRepository.Key key = key("failed", "v1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 128));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[32], 0, 32);
        writer.fail(new java.io.IOException("network failed"));
        assertEquals(32L, repository.retainedBytes());
        repository.evictExpired();
        assertTrue(repository.contains(key));
        repository.close();
        assertEquals(0L, repository.retainedBytes());
        assertEquals(BufferStream.State.DISPOSED, stream.state());
    }

    @Test public void explicitTrimReleasesIdleEntriesToTargetBudget() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(100L), 64L);
        BufferRepository.Key key = key("trim", "v1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(16, 64));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[64], 0, 64);
        writer.complete();
        assertEquals(64L, repository.retainedBytes());
        repository.trimTo(16L);
        assertEquals(0L, repository.retainedBytes());
        assertFalse(repository.contains(key));
        assertEquals(BufferStream.State.DISPOSED, stream.state());
        repository.close();
    }

    @Test public void completedReaderRequiresCompleteEntryAndEntireRequestedRange() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L), 1024L);
        BufferRepository.Key openKey = key("open", "v1");
        BufferStream openStream = repository.create(openKey, new BufferStream.Limits(4, 128));
        BufferStream.Writer openWriter = openStream.openWriter();
        openWriter.write(new byte[]{1, 2, 3, 4}, 0, 4);
        assertNull(repository.openCompletedReader(openKey, 0, 4));

        BufferRepository.Key completeKey = key("complete", "v1");
        BufferStream complete = repository.create(completeKey, new BufferStream.Limits(4, 128),
                "video/mp2t");
        BufferStream.Writer writer = complete.openWriter();
        byte[] expected = new byte[]{10, 11, 12, 13, 14, 15, 16, 17};
        writer.write(expected, 0, expected.length);
        writer.complete();

        assertNull(repository.openCompletedReader(completeKey, 0, 9));
        assertNull(repository.openCompletedReader(completeKey, -1, 1));
        assertNull(repository.openCompletedReader(completeKey, 0, -1));
        assertNull(repository.openCompletedReader(completeKey, Long.MAX_VALUE, 1));

        BufferRepository.CompletedReader reader =
                repository.openCompletedReader(completeKey, 2, 4);
        assertNotNull(reader);
        assertEquals(4L, reader.contentLength());
        assertEquals("video/mp2t", reader.contentType());
        assertEquals(2L, reader.position());
        byte[] actual = new byte[8];
        assertEquals(4, reader.read(actual, 0, actual.length));
        assertArrayEquals(new byte[]{12, 13, 14, 15},
                java.util.Arrays.copyOf(actual, 4));
        assertEquals(-1, reader.read(actual, 0, actual.length));
        reader.close();
        reader.close();
        try {
            reader.read(actual, 0, actual.length);
            fail("closed completed reader must reject further reads");
        } catch (java.io.IOException expectedClosed) { }
        repository.close();
    }

    @Test public void completedReaderRejectsAStartWhoseChunkWasReclaimed() throws Exception {
        BufferRepository repository = newRepository(new AtomicLong(1000L), 1024L);
        BufferRepository.Key key = key("reclaimed", "v1");
        BufferStream stream = repository.create(key, new BufferStream.Limits(4, 128));
        BufferStream.Writer writer = stream.openWriter();
        writer.write(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, 0, 8);
        writer.complete();

        BufferRepository.ReaderLease advancing = repository.openReader(key, 0);
        byte[] block = new byte[4];
        assertEquals(4, advancing.read(block, 0, block.length));
        advancing.close();

        assertNull(repository.openCompletedReader(key, 0, 4));
        BufferRepository.CompletedReader retained =
                repository.openCompletedReader(key, 4, 4);
        assertNotNull(retained);
        assertEquals(4, retained.read(block, 0, block.length));
        assertArrayEquals(new byte[]{5, 6, 7, 8}, block);
        retained.close();
        repository.close();
    }

    private static BufferRepository newRepository(final AtomicLong now, long budget) {
        return new BufferRepository(new BufferRepository.Policy(10_000L, 16, budget),
                new BufferRepository.Clock() {
                    @Override public long nowMillis() { return now.get(); }
                });
    }

    private static BufferRepository.Key key(String resource, String version) {
        return new BufferRepository.Key(resource,
                BufferRepository.RepresentationIdentity.immutableRevision(version, "test-policy-1"));
    }
}
