package com.qilin.buffer.repository;

import com.qilin.buffer.core.BufferStream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory buffer registry. It performs no network I/O and does not create
 * producers. The task that starts a producer owns the supplied handle.
 */
public final class BufferRepository implements AutoCloseable {
    public interface Clock { long nowMillis(); }
    public interface ProducerHandle {
        boolean isRunning();
        void cancel();
    }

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
        /** Target used by explicit trim(); per-stream hard limits live in BufferStream.Limits. */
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
            this.createdAt = now;
            this.lastAccess = now;
        }
    }

    private final Policy policy;
    private final Clock clock;
    private final Map<Key, Entry> entries = new HashMap<Key, Entry>();
    private boolean closed;

    public BufferRepository(Policy policy, Clock clock) {
        if (policy == null || clock == null) throw new IllegalArgumentException("policy/clock == null");
        this.policy = policy;
        this.clock = clock;
    }

    public synchronized BufferStream create(Key key, BufferStream.Limits limits) throws IOException {
        ensureOpen();
        expireLocked();
        requireNewKey(key);
        makeEntryRoomLocked();
        if (entries.size() >= policy.maxEntries) throw new IOException("buffer repository entry limit reached");
        BufferStream stream = new BufferStream.Segmented(limits);
        entries.put(key, new Entry(stream, clock.nowMillis()));
        return stream;
    }

    public synchronized void register(Key key, BufferStream stream) throws IOException {
        ensureOpen();
        if (stream == null) throw new IllegalArgumentException("stream == null");
        expireLocked();
        requireNewKey(key);
        makeEntryRoomLocked();
        if (entries.size() >= policy.maxEntries) throw new IOException("buffer repository entry limit reached");
        entries.put(key, new Entry(stream, clock.nowMillis()));
    }

    public synchronized void attachProducer(Key key, ProducerHandle producer) throws IOException {
        ensureOpen();
        Entry entry = entries.get(key);
        if (entry == null) throw new IOException("buffer entry not found");
        if (entry.producer != null && entry.producer.isRunning()) throw new IOException("producer already attached");
        entry.producer = producer;
    }

    public synchronized ReaderLease openReader(Key key, long startPosition) throws IOException {
        ensureOpen();
        expireLocked();
        Entry entry = entries.get(key);
        if (entry == null) return null;
        BufferStream.Reader reader = entry.stream.openReader(startPosition);
        entry.activeReaders++;
        entry.lastAccess = clock.nowMillis();
        return new Lease(key, entry, reader);
    }

    public synchronized boolean contains(Key key) {
        expireLocked();
        return entries.containsKey(key);
    }

    public synchronized int size() {
        expireLocked();
        return entries.size();
    }

    public synchronized long retainedBytes() {
        long total = 0L;
        for (Entry entry : entries.values()) total += entry.stream.retainedBytes();
        return total;
    }

    /** Evicts expired or over-target idle entries; never evicts an active reader/producer. */
    public synchronized void trim() {
        expireLocked();
        List<Map.Entry<Key, Entry>> idle = idleOldestFirst();
        long total = retainedBytesLocked();
        for (Map.Entry<Key, Entry> item : idle) {
            if (total <= policy.maxRetainedBytes) break;
            Entry entry = item.getValue();
            total -= entry.stream.retainedBytes();
            entries.remove(item.getKey());
        }
    }

    public synchronized void evictExpired() { expireLocked(); }

    /**
     * Detaches state under the monitor, then calls external cancellation hooks
     * outside it to avoid lock inversion with producer worker shutdown.
     */
    @Override public void close() {
        List<Entry> snapshot;
        synchronized (this) {
            if (closed) return;
            closed = true;
            snapshot = new ArrayList<Entry>(entries.values());
            entries.clear();
        }
        for (Entry entry : snapshot) {
            if (entry.producer != null && entry.producer.isRunning()) entry.producer.cancel();
            entry.stream.cancel();
        }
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
            expireLocked();
        }
    }

    private void expireLocked() {
        long now = clock.nowMillis();
        List<Key> remove = new ArrayList<Key>();
        for (Map.Entry<Key, Entry> item : entries.entrySet()) {
            Entry entry = item.getValue();
            boolean expired = now - entry.createdAt >= policy.ttlMillis;
            boolean producerRunning = entry.producer != null && entry.producer.isRunning();
            if (expired && entry.activeReaders == 0 && !producerRunning) remove.add(item.getKey());
        }
        for (Key key : remove) entries.remove(key);
    }

    private void makeEntryRoomLocked() {
        List<Map.Entry<Key, Entry>> idle = idleOldestFirst();
        for (Map.Entry<Key, Entry> item : idle) {
            if (entries.size() < policy.maxEntries) break;
            entries.remove(item.getKey());
        }
    }

    private List<Map.Entry<Key, Entry>> idleOldestFirst() {
        List<Map.Entry<Key, Entry>> result = new ArrayList<Map.Entry<Key, Entry>>();
        for (Map.Entry<Key, Entry> item : entries.entrySet()) {
            Entry entry = item.getValue();
            boolean producerRunning = entry.producer != null && entry.producer.isRunning();
            if (entry.activeReaders == 0 && !producerRunning) result.add(item);
        }
        Collections.sort(result, new Comparator<Map.Entry<Key, Entry>>() {
            @Override public int compare(Map.Entry<Key, Entry> left, Map.Entry<Key, Entry> right) {
                return Long.compare(left.getValue().lastAccess, right.getValue().lastAccess);
            }
        });
        return result;
    }

    private long retainedBytesLocked() {
        long total = 0L;
        for (Entry entry : entries.values()) total += entry.stream.retainedBytes();
        return total;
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
