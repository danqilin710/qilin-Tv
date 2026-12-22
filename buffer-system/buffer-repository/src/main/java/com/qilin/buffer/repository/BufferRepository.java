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

    /**
     * Opaque, policy-qualified identity for one representation generation.
     *
     * The repository never parses validators or decides HTTP freshness. The host adapter
     * must create CROSS_SESSION identities only after its own validation has succeeded.
     * Raw ETags, Last-Modified values, credentials and URLs must not be passed as opaque keys;
     * pass a host-generated, non-sensitive generation key instead.
     */
    public static final class RepresentationIdentity {
        public enum VersionKind {
            IMMUTABLE_REVISION,
            VALIDATED_STRONG_ETAG,
            WEAK_ETAG,
            LAST_MODIFIED,
            UNVALIDATED
        }

        public enum ReuseScope {
            CROSS_SESSION,
            SESSION_ONLY
        }

        private final String opaqueVersionKey;
        private final VersionKind versionKind;
        private final ReuseScope reuseScope;
        private final String sessionId;
        private final String validationPolicyVersion;

        private RepresentationIdentity(String opaqueVersionKey,
                                       VersionKind versionKind,
                                       ReuseScope reuseScope,
                                       String sessionId,
                                       String validationPolicyVersion) {
            this.opaqueVersionKey = requireText(opaqueVersionKey, "opaqueVersionKey");
            if (versionKind == null || reuseScope == null) {
                throw new IllegalArgumentException("versionKind/reuseScope == null");
            }
            this.versionKind = versionKind;
            this.reuseScope = reuseScope;
            String normalizedSessionId = sessionId;
            this.validationPolicyVersion = requireText(validationPolicyVersion,
                    "validationPolicyVersion");
            if (reuseScope == ReuseScope.CROSS_SESSION
                    && versionKind != VersionKind.IMMUTABLE_REVISION
                    && versionKind != VersionKind.VALIDATED_STRONG_ETAG) {
                throw new IllegalArgumentException("version kind is not eligible for cross-session reuse");
            }
            if (reuseScope == ReuseScope.SESSION_ONLY) {
                normalizedSessionId = requireText(sessionId, "sessionId");
                if (versionKind != VersionKind.WEAK_ETAG
                        && versionKind != VersionKind.LAST_MODIFIED
                        && versionKind != VersionKind.UNVALIDATED) {
                    throw new IllegalArgumentException("session-only identity requires a weak validator or an unvalidated representation");
                }
            } else if (sessionId != null) {
                throw new IllegalArgumentException("cross-session identity must not contain sessionId");
            }
            this.sessionId = normalizedSessionId;
        }

        /** Caller asserts that the revision is immutable for the lifetime of the key. */
        public static RepresentationIdentity immutableRevision(String opaqueRevisionKey,
                                                                String policyVersion) {
            return new RepresentationIdentity(opaqueRevisionKey, VersionKind.IMMUTABLE_REVISION,
                    ReuseScope.CROSS_SESSION, null, policyVersion);
        }

        /**
         * Call only after the host's freshness resolution has validated the strong ETag
         * and bound the corresponding media request to that validator (for example If-Match).
         */
        public static RepresentationIdentity validatedStrongEtag(String opaqueGenerationKey,
                                                                  String policyVersion) {
            return new RepresentationIdentity(opaqueGenerationKey, VersionKind.VALIDATED_STRONG_ETAG,
                    ReuseScope.CROSS_SESSION, null, policyVersion);
        }

        /** Weak validators and unvalidated representations may identify data within one session, never across sessions. */
        public static RepresentationIdentity sessionOnly(VersionKind kind,
                                                          String opaqueGenerationKey,
                                                          String sessionId,
                                                          String policyVersion) {
            if (kind != VersionKind.WEAK_ETAG && kind != VersionKind.LAST_MODIFIED
                    && kind != VersionKind.UNVALIDATED) {
                throw new IllegalArgumentException("sessionOnly supports WEAK_ETAG, LAST_MODIFIED or UNVALIDATED");
            }
            return new RepresentationIdentity(opaqueGenerationKey, kind, ReuseScope.SESSION_ONLY,
                    sessionId, policyVersion);
        }

        public String value() { return opaqueVersionKey; }
        public VersionKind versionKind() { return versionKind; }
        public ReuseScope reuseScope() { return reuseScope; }
        public String sessionId() { return sessionId; }
        public String validationPolicyVersion() { return validationPolicyVersion; }
        public boolean canReuseAcrossSessions() { return reuseScope == ReuseScope.CROSS_SESSION; }

        @Override public boolean equals(Object other) {
            if (!(other instanceof RepresentationIdentity)) return false;
            RepresentationIdentity that = (RepresentationIdentity) other;
            return opaqueVersionKey.equals(that.opaqueVersionKey)
                    && versionKind == that.versionKind
                    && reuseScope == that.reuseScope
                    && equalNullable(sessionId, that.sessionId)
                    && validationPolicyVersion.equals(that.validationPolicyVersion);
        }

        @Override public int hashCode() {
            int result = opaqueVersionKey.hashCode();
            result = 31 * result + versionKind.hashCode();
            result = 31 * result + reuseScope.hashCode();
            result = 31 * result + (sessionId == null ? 0 : sessionId.hashCode());
            result = 31 * result + validationPolicyVersion.hashCode();
            return result;
        }

        private static boolean equalNullable(Object left, Object right) {
            return left == null ? right == null : left.equals(right);
        }

        private static String requireText(String value, String name) {
            if (value == null || value.trim().isEmpty()) {
                throw new IllegalArgumentException(name + " is required");
            }
            return value;
        }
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

    /** A bounded, read-only view over a fully completed representation. */
    public interface CompletedReader extends AutoCloseable {
        int read(byte[] target, int offset, int length) throws IOException;
        long position();
        long contentLength();
        String contentType();
        @Override void close();
    }

    private static final class Entry {
        final BufferStream stream;
        final long createdAt;
        final String contentType;
        long lastAccess;
        int activeReaders;
        ProducerHandle producer;
        Entry(BufferStream stream, long now, String contentType) {
            this.stream = stream;
            this.contentType = contentType;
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
        return create(key, limits, null);
    }

    /** Creates an entry with optional non-sensitive representation metadata. */
    public synchronized BufferStream create(Key key, BufferStream.Limits limits,
                                             String contentType) throws IOException {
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
        entries.put(key, new Entry(stream, clock.nowMillis(), contentType));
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

    /**
     * Opens only a complete, fully retained byte range. A miss (including an OPEN,
     * failed, cancelled, expired, or insufficient-range entry) returns null.
     * The returned reader cannot read beyond the requested length.
     */
    public synchronized CompletedReader openCompletedReader(Key key, long position,
                                                               long length) throws IOException {
        ensureOpen();
        evictExpired();
        if (key == null || position < 0L || length < 0L) return null;
        Entry entry = entries.get(key);
        if (entry == null || entry.stream.state() != BufferStream.State.COMPLETED) return null;

        long produced = entry.stream.producedBytes();
        if (position > produced || length > produced - position) return null;

        final BufferStream.Reader reader;
        try {
            // openReader atomically verifies the retained start and registers this cursor,
            // protecting the requested bytes from subsequent reclamation.
            reader = entry.stream.openReader(position);
        } catch (IOException unavailableRange) {
            return null;
        }
        entry.activeReaders++;
        entry.lastAccess = clock.nowMillis();
        return new CompletedLeaseReader(key, entry, reader, position, length);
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

    private final class CompletedLeaseReader implements CompletedReader {
        private final Key key;
        private final Entry entry;
        private final BufferStream.Reader reader;
        private final long start;
        private final long length;
        private final AtomicBoolean released = new AtomicBoolean(false);

        CompletedLeaseReader(Key key, Entry entry, BufferStream.Reader reader,
                             long start, long length) {
            this.key = key;
            this.entry = entry;
            this.reader = reader;
            this.start = start;
            this.length = length;
        }

        @Override public int read(byte[] target, int offset, int requested) throws IOException {
            if (target == null) throw new NullPointerException("target");
            if (offset < 0 || requested < 0 || offset > target.length - requested) {
                throw new IndexOutOfBoundsException();
            }
            if (released.get()) throw new IOException("completed reader closed");
            if (requested == 0) return 0;
            long consumed = reader.position() - start;
            if (consumed >= length) return -1;
            int bounded = (int) Math.min((long) requested, length - consumed);
            return reader.read(target, offset, bounded);
        }

        @Override public long position() { return reader.position(); }
        @Override public long contentLength() { return length; }
        @Override public String contentType() { return entry.contentType; }

        @Override public void close() {
            if (!released.compareAndSet(false, true)) return;
            reader.close();
            release(key, entry);
        }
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
