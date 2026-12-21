package com.qilin.buffer.repository;

import com.qilin.buffer.core.BufferStream;
import com.qilin.buffer.core.MemoryBudget;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Registry and owner of the shared memory budget for all streams it creates. */
public final class BufferRepository implements AutoCloseable {
    public interface Clock { long nowMillis(); }
    public interface ProducerHandle { boolean isRunning(); void cancel(); }

    public static final class RepresentationIdentity {
        private final String opaqueVersionKey;
        public RepresentationIdentity(String opaqueVersionKey) {
            if (opaqueVersionKey == null || opaqueVersionKey.trim().isEmpty()) {
                throw new IllegalArgumentException("representation identity is required");
            }
            this.opaqueVersionKey = opaqueVersionKey;
        }
        public String value() { return opaqueVersionKey; }
        @Override public boolean equals(Object other) {
            return other instanceof RepresentationIdentity
                    && opaqueVersionKey.equals(((RepresentationIdentity) other).opaqueVersionKey);
        }
        @Override public int hashCode() { return opaqueVersionKey.hashCode(); }
    }

    public static final class Key {
        private final String resourceId;
        private final RepresentationIdentity identity;
        public Key(String resourceId, RepresentationIdentity identity) {
            if (resourceId == null || resourceId.trim().isEmpty() || identity == null) {
                throw new IllegalArgumentException("resourceId and representation identity are required");
            }
            this.resourceId = resourceId;
            this.identity = identity;
        }
        public String resourceId() { return resourceId; }
        public RepresentationIdentity identity() { return identity; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key that = (Key) other;
            return resourceId.equals(that.resourceId) && identity.equals(that.identity);
        }
        @Override public int hashCode() { return 31 * resourceId.hashCode() + identity.hashCode(); }
    }

    public static final class Policy {
        public final long ttlMillis;
        public final int maxEntries;
        public final long maxRetainedBytes;
        public Policy(long ttlMillis, int maxEntries, long maxRetainedBytes) {
            if (ttlMillis <= 0 || maxEntries <= 0 || maxRetainedBytes <= 0) {
                throw new IllegalArgumentException("invalid repository policy");
            }
            this.ttlMillis = ttlMillis;
            this.maxEntries = maxEntries;
            this.maxRetainedBytes = maxRetainedBytes;
        }
        public static Policy defaults() {
            return new Policy(180_000L, 128, 32L * 1024 * 1024);
        }
    }

    public interface ReaderLease extends AutoCloseable {
        BufferStream.Reader reader();
        int read(byte[] target, int offset, int length) throws IOException;
        long position();
        void cancel();
        @Override void close();
    }

    private static final class Entry {
        final BufferStream stream;
        final long createdAt;
        long lastAccess;
        int activeReaders;
        ProducerHandle producer;
        Entry(BufferStream stream, long now) {
            this.stream = stream;
            createdAt = now;
            lastAccess = now;
        }
        boolean producerRunning() { return producer != null && producer.isRunning(); }
        boolean idleForEviction() {
            return activeReaders == 0 && !producerRunning() && stream.state() != BufferStream.State.OPEN;
        }
    }

    private final Policy policy;
    private final Clock clock;
    private final MemoryBudget memoryBudget;
    private final Map<Key, Entry> entries = new HashMap<Key, Entry>();
    private boolean closed;

    public BufferRepository(Policy policy, Clock clock) {
        if (policy == null || clock == null) throw new IllegalArgumentException("policy/clock == null");
        this.policy = policy;
        this.clock = clock;
        this.memoryBudget = new MemoryBudget(policy.maxRetainedBytes,
                new MemoryBudget.PressureHandler() {
                    @Override public void onPressure(long requestedBytes) {
                        evictForBudget(requestedBytes);
                    }
                });
    }

    public synchronized BufferStream create(Key key, BufferStream.Limits limits) throws IOException {
        ensureOpen();
        evictExpired();
        requireNewKey(key);
        makeEntryRoom();
        if (entries.size() >= policy.maxEntries) throw new IOException("buffer repository entry limit reached");
        if (limits == null) throw new IllegalArgumentException("limits == null");
        if (limits.chunkBytes > policy.maxRetainedBytes) {
            throw new IllegalArgumentException("chunk size exceeds repository memory budget");
        }
        BufferStream stream = new BufferStream.Segmented(limits, memoryBudget);
        entries.put(key, new Entry(stream, clock.nowMillis()));
        return stream;
    }

    public synchronized void attachProducer(Key key, ProducerHandle producer) throws IOException {
        ensureOpen();
        Entry entry = entries.get(key);
        if (entry == null) throw new IOException("buffer entry not found");
        if (entry.producer != null) throw new IOException("producer handle must be detached before replacement");
        if (producer == null) throw new IllegalArgumentException("producer == null");
        entry.producer = producer;
    }

    /** Called by the producer task in finally after complete/fail/cancel; drops its retained handle. */
    public void detachProducer(Key key, ProducerHandle producer) {
        synchronized (this) {
            Entry entry = entries.get(key);
            if (entry != null && entry.producer == producer) entry.producer = null;
        }
        evictExpired();
    }

    public synchronized ReaderLease openReader(Key key, long startPosition) throws IOException {
        ensureOpen();
        evictExpired();
        Entry entry = entries.get(key);
        if (entry == null) return null;
        BufferStream.Reader reader = entry.stream.openReader(startPosition);
        entry.activeReaders++;
        entry.lastAccess = clock.nowMillis();
        return new Lease(key, entry, reader);
    }

    public synchronized boolean contains(Key key) {
        evictExpired();
        return entries.containsKey(key);
    }

    public synchronized int size() {
        evictExpired();
        return entries.size();
    }

    public synchronized long retainedBytes() { return memoryBudget.usedBytes(); }
    public long maxRetainedBytes() { return memoryBudget.maxBytes(); }

    /** Explicitly remove expired entries and reclaim their backing chunks. */
    public void evictExpired() {
        List<Entry> removed = new ArrayList<Entry>();
        synchronized (this) {
            long now = clock.nowMillis();
            List<Key> keys = new ArrayList<Key>();
            for (Map.Entry<Key, Entry> item : entries.entrySet()) {
                Entry entry = item.getValue();
                boolean expired = now - entry.createdAt >= policy.ttlMillis;
                if (expired && entry.idleForEviction()) keys.add(item.getKey());
            }
            for (Key key : keys) {
                Entry entry = entries.remove(key);
                if (entry != null) removed.add(entry);
            }
        }
        disposeEntries(removed);
    }

    /** Memory pressure evicts least-recently-used terminal entries, never active streams. */
    private void evictForBudget(long requestedBytes) {
        List<Entry> removed = new ArrayList<Entry>();
        synchronized (this) {
            long reclaimable = 0L;
            List<Map.Entry<Key, Entry>> candidates = idleOldestFirst();
            for (Map.Entry<Key, Entry> item : candidates) {
                if (reclaimable >= requestedBytes) break;
                Entry entry = item.getValue();
                reclaimable += entry.stream.retainedBytes();
                entries.remove(item.getKey());
                removed.add(entry);
            }
        }
        disposeEntries(removed);
    }

    /** Trim idle terminal entries to 75% of the configured hard cap, leaving headroom. */
    public void trim() {
        trimTo(policy.maxRetainedBytes * 3L / 4L);
    }

    public void trimTo(long targetBytes) {
        if (targetBytes < 0 || targetBytes > policy.maxRetainedBytes) {
            throw new IllegalArgumentException("targetBytes outside repository budget");
        }
        List<Entry> removed = new ArrayList<Entry>();
        synchronized (this) {
            List<Map.Entry<Key, Entry>> candidates = idleOldestFirst();
            long reclaimable = 0L;
            long used = memoryBudget.usedBytes();
            for (Map.Entry<Key, Entry> item : candidates) {
                if (used - reclaimable <= targetBytes) break;
                Entry entry = item.getValue();
                reclaimable += entry.stream.retainedBytes();
                entries.remove(item.getKey());
                removed.add(entry);
            }
        }
        disposeEntries(removed);
    }

    @Override public void close() {
        List<Entry> snapshot;
        synchronized (this) {
            if (closed) return;
            closed = true;
            snapshot = new ArrayList<Entry>(entries.values());
            entries.clear();
        }
        for (Entry entry : snapshot) {
            try {
                if (entry.producer != null && entry.producer.isRunning()) entry.producer.cancel();
            } catch (RuntimeException ignored) {
                // Stream disposal must still release memory if an external cancel hook fails.
            } finally {
                entry.stream.dispose();
            }
        }
        memoryBudget.close();
    }

    private void disposeEntries(List<Entry> entries) {
        for (Entry entry : entries) entry.stream.dispose();
    }

    private void ensureOpen() throws IOException {
        if (closed) throw new IOException("repository closed");
    }

    private void requireNewKey(Key key) throws IOException {
        if (key == null) throw new IllegalArgumentException("key == null");
        if (entries.containsKey(key)) throw new IOException("buffer key already registered");
    }

    private void release(Key key, Entry expected) {
        synchronized (this) {
            Entry current = entries.get(key);
            if (current == expected && current.activeReaders > 0) {
                current.activeReaders--;
                current.lastAccess = clock.nowMillis();
            }
        }
        evictExpired();
    }

    private void makeEntryRoom() {
        List<Map.Entry<Key, Entry>> candidates = idleOldestFirst();
        for (Map.Entry<Key, Entry> item : candidates) {
            if (entries.size() < policy.maxEntries) break;
            entries.remove(item.getKey());
            item.getValue().stream.dispose();
        }
    }

    private List<Map.Entry<Key, Entry>> idleOldestFirst() {
        List<Map.Entry<Key, Entry>> result = new ArrayList<Map.Entry<Key, Entry>>();
        for (Map.Entry<Key, Entry> item : entries.entrySet()) {
            if (item.getValue().idleForEviction()) result.add(item);
        }
        Collections.sort(result, new Comparator<Map.Entry<Key, Entry>>() {
            @Override public int compare(Map.Entry<Key, Entry> left, Map.Entry<Key, Entry> right) {
                return Long.compare(left.getValue().lastAccess, right.getValue().lastAccess);
            }
        });
        return result;
    }

    private final class Lease implements ReaderLease {
        private final Key key;
        private final Entry entry;
        private final BufferStream.Reader reader;
        private final AtomicBoolean released = new AtomicBoolean(false);
        Lease(Key key, Entry entry, BufferStream.Reader reader) {
            this.key = key;
            this.entry = entry;
            this.reader = reader;
        }
        @Override public BufferStream.Reader reader() { return reader; }
        @Override public int read(byte[] target, int offset, int length) throws IOException {
            return reader.read(target, offset, length);
        }
        @Override public long position() { return reader.position(); }
        @Override public void cancel() { close(); }
        @Override public void close() {
            if (!released.compareAndSet(false, true)) return;
            reader.close();
            release(key, entry);
        }
    }
}
