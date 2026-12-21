package com.qilin.buffer.core;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-Java bounded shared stream. A single producer owns the writer; every
 * reader has an independent cursor. No network, Android or Media3 types enter
 * this module.
 */
public interface BufferStream {
    enum State { OPEN, COMPLETED, FAILED, CANCELLED }

    interface Writer {
        void write(byte[] data, int offset, int length) throws IOException;
        void complete();
        void fail(Throwable cause);
        void cancel();
    }

    interface Reader extends AutoCloseable {
        int read(byte[] target, int offset, int length) throws IOException;
        long position();
        void cancel();
        @Override void close();
    }

    final class Limits {
        public final int chunkBytes;
        public final long maxRetainedBytes;

        public Limits(int chunkBytes, long maxRetainedBytes) {
            if (chunkBytes <= 0 || maxRetainedBytes < chunkBytes) {
                throw new IllegalArgumentException("invalid buffer limits");
            }
            this.chunkBytes = chunkBytes;
            this.maxRetainedBytes = (maxRetainedBytes / chunkBytes) * chunkBytes;
        }

        public static Limits defaults() {
            return new Limits(64 * 1024, 4L * 1024 * 1024);
        }
    }

    Writer openWriter();
    Reader openReader(long startPosition) throws IOException;
    State state();
    long producedBytes();
    long retainedBytes();
    void cancel();

    /** Bounded chunk implementation with backpressure and reader-aware reclamation. */
    final class Segmented implements BufferStream {
        private final Limits limits;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final Map<Long, byte[]> chunks = new HashMap<Long, byte[]>();
        private final Map<Long, Long> readerPositions = new HashMap<Long, Long>();
        private long nextReaderId = 1L;
        private long produced;
        private long retainedStart;
        private State state = State.OPEN;
        private Throwable failure;
        private boolean writerClaimed;

        public Segmented(Limits limits) {
            if (limits == null) throw new IllegalArgumentException("limits == null");
            this.limits = limits;
        }

        @Override public Writer openWriter() {
            lock.lock();
            try {
                if (writerClaimed || state != State.OPEN) {
                    throw new IllegalStateException("writer unavailable");
                }
                writerClaimed = true;
                return new StreamWriter();
            } finally { lock.unlock(); }
        }

        @Override public Reader openReader(long startPosition) throws IOException {
            lock.lock();
            try {
                if (state == State.CANCELLED) throw new BufferException("stream cancelled");
                if (startPosition < retainedStart || startPosition > produced) {
                    throw new BufferException("position outside retained range");
                }
                long id = nextReaderId++;
                readerPositions.put(id, startPosition);
                changed.signalAll();
                return new StreamReader(id, startPosition);
            } finally { lock.unlock(); }
        }

        @Override public State state() {
            lock.lock();
            try { return state; } finally { lock.unlock(); }
        }

        @Override public long producedBytes() {
            lock.lock();
            try { return produced; } finally { lock.unlock(); }
        }

        @Override public long retainedBytes() {
            lock.lock();
            try { return (long) chunks.size() * limits.chunkBytes; }
            finally { lock.unlock(); }
        }

        @Override public void cancel() {
            lock.lock();
            try {
                if (state == State.OPEN) state = State.CANCELLED;
                changed.signalAll();
            } finally { lock.unlock(); }
        }

        private void writeBytes(byte[] data, int offset, int length) throws IOException {
            if (data == null) throw new NullPointerException("data");
            if (offset < 0 || length < 0 || offset > data.length - length) {
                throw new IndexOutOfBoundsException();
            }
            lock.lock();
            try {
                int sourceOffset = offset;
                int remaining = length;
                while (remaining > 0) {
                    ensureOpen();
                    long chunkIndex = produced / limits.chunkBytes;
                    int chunkOffset = (int) (produced % limits.chunkBytes);
                    byte[] chunk = chunks.get(chunkIndex);
                    if (chunk == null) {
                        reclaimConsumed();
                        while (((long) chunks.size() + 1L) * limits.chunkBytes
                                > limits.maxRetainedBytes) {
                            ensureOpen();
                            reclaimConsumed();
                            if (((long) chunks.size() + 1L) * limits.chunkBytes
                                    <= limits.maxRetainedBytes) break;
                            awaitChange();
                        }
                        ensureOpen();
                        chunk = new byte[limits.chunkBytes];
                        chunks.put(chunkIndex, chunk);
                    }
                    int count = Math.min(remaining, chunk.length - chunkOffset);
                    System.arraycopy(data, sourceOffset, chunk, chunkOffset, count);
                    produced += count;
                    sourceOffset += count;
                    remaining -= count;
                    changed.signalAll();
                }
            } finally { lock.unlock(); }
        }

        private int readBytes(StreamReader reader, byte[] target, int offset, int length)
                throws IOException {
            if (target == null) throw new NullPointerException("target");
            if (offset < 0 || length < 0 || offset > target.length - length) {
                throw new IndexOutOfBoundsException();
            }
            if (length == 0) return 0;
            lock.lock();
            try {
                while (reader.position >= produced && state == State.OPEN) {
                    if (reader.closed || !readerPositions.containsKey(reader.id)) {
                        throw new BufferException("reader closed");
                    }
                    awaitChange();
                }
                if (reader.closed || !readerPositions.containsKey(reader.id)) {
                    throw new BufferException("reader closed");
                }
                if (reader.position < retainedStart) {
                    throw new BufferException("reader position has been reclaimed");
                }
                if (reader.position >= produced) {
                    if (state == State.CANCELLED) throw new BufferException("stream cancelled");
                    if (state == State.FAILED) throw new BufferException("producer failed", failure);
                    return -1;
                }

                long cursor = reader.position;
                int remaining = (int) Math.min((long) length, produced - cursor);
                int total = remaining;
                int targetOffset = offset;
                while (remaining > 0) {
                    long chunkIndex = cursor / limits.chunkBytes;
                    int chunkOffset = (int) (cursor % limits.chunkBytes);
                    byte[] chunk = chunks.get(chunkIndex);
                    if (chunk == null) throw new BufferException("missing retained chunk");
                    int count = Math.min(remaining, limits.chunkBytes - chunkOffset);
                    System.arraycopy(chunk, chunkOffset, target, targetOffset, count);
                    cursor += count;
                    targetOffset += count;
                    remaining -= count;
                }
                reader.position = cursor;
                readerPositions.put(reader.id, cursor);
                reclaimConsumed();
                changed.signalAll();
                return total;
            } finally { lock.unlock(); }
        }

        private void ensureOpen() throws IOException {
            if (state == State.CANCELLED) throw new BufferException("stream cancelled");
            if (state == State.FAILED) throw new BufferException("producer failed", failure);
            if (state == State.COMPLETED) throw new BufferException("stream completed");
        }

        private void awaitChange() throws IOException {
            try {
                changed.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new BufferException("interrupted while waiting", interrupted);
            }
        }

        private void finish(State terminal, Throwable cause) {
            lock.lock();
            try {
                if (state == State.OPEN) {
                    state = terminal;
                    failure = cause;
                }
                changed.signalAll();
            } finally { lock.unlock(); }
        }

        private void closeReader(StreamReader reader) {
            lock.lock();
            try {
                reader.closed = true;
                readerPositions.remove(reader.id);
                reclaimConsumed();
                changed.signalAll();
            } finally { lock.unlock(); }
        }

        private void reclaimConsumed() {
            if (readerPositions.isEmpty()) return;
            long minimum = Long.MAX_VALUE;
            for (Long position : readerPositions.values()) minimum = Math.min(minimum, position);
            long firstRetainedChunk = minimum / limits.chunkBytes;
            java.util.Iterator<Map.Entry<Long, byte[]>> iterator = chunks.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Long, byte[]> item = iterator.next();
                if (item.getKey() < firstRetainedChunk) {
                    retainedStart = Math.max(retainedStart,
                            (item.getKey() + 1L) * limits.chunkBytes);
                    iterator.remove();
                }
            }
        }

        private final class StreamWriter implements Writer {
            @Override public void write(byte[] data, int offset, int length) throws IOException {
                writeBytes(data, offset, length);
            }
            @Override public void complete() { finish(State.COMPLETED, null); }
            @Override public void fail(Throwable cause) {
                finish(State.FAILED, cause == null ? new IOException("producer failed") : cause);
            }
            @Override public void cancel() { Segmented.this.cancel(); }
        }

        private final class StreamReader implements Reader {
            private final long id;
            private long position;
            private boolean closed;

            StreamReader(long id, long position) {
                this.id = id;
                this.position = position;
            }

            @Override public int read(byte[] target, int offset, int length) throws IOException {
                return readBytes(this, target, offset, length);
            }
            @Override public long position() {
                lock.lock();
                try { return position; } finally { lock.unlock(); }
            }
            @Override public void cancel() { close(); }
            @Override public void close() {
                lock.lock();
                try {
                    if (!closed) closeReader(this);
                } finally { lock.unlock(); }
            }
        }
    }

    final class BufferException extends IOException {
        public BufferException(String message) { super(message); }
        public BufferException(String message, Throwable cause) { super(message, cause); }
    }
}
