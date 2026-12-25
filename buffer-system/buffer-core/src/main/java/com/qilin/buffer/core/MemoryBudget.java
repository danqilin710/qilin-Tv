package com.qilin.buffer.core;

import java.io.IOException;

/** Repository-wide hard cap for retained chunks, shared by every stream. */
public final class MemoryBudget {
    /** API-21-safe cancellation probe; avoids java.util.function library APIs. */
    public interface CancellationProbe { boolean isCancelled(); }

    public interface PressureHandler { void onPressure(long requestedBytes); }

    private final long maxBytes;
    private final PressureHandler pressureHandler;
    private long usedBytes;
    private boolean closed;

    public MemoryBudget(long maxBytes, PressureHandler pressureHandler) {
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
        this.maxBytes = maxBytes;
        this.pressureHandler = pressureHandler;
    }

    public long maxBytes() { return maxBytes; }
    public synchronized long usedBytes() { return usedBytes; }
    public synchronized long availableBytes() { return maxBytes - usedBytes; }

    public void acquire(long bytes, CancellationProbe cancelled) throws IOException {
        if (bytes <= 0 || bytes > maxBytes) throw new IOException("reservation exceeds global memory budget");
        boolean pressureInvoked = false;
        for (;;) {
            // Never call a stream callback while holding this monitor: stream release takes
            // the stream lock before returning budget, so the reverse order would deadlock.
            if (cancelled != null && cancelled.isCancelled()) throw new IOException("buffer producer cancelled");
            synchronized (this) {
                if (closed) throw new IOException("memory budget closed");
                if (maxBytes - usedBytes >= bytes) {
                    usedBytes += bytes;
                    return;
                }
            }

            if (!pressureInvoked && pressureHandler != null) {
                pressureInvoked = true;
                pressureHandler.onPressure(bytes);
            }

            synchronized (this) {
                if (closed) throw new IOException("memory budget closed");
                if (maxBytes - usedBytes >= bytes) {
                    usedBytes += bytes;
                    return;
                }
                try {
                    wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted waiting for global buffer memory", interrupted);
                }
            }
            pressureInvoked = false;
        }
    }

    public synchronized void release(long bytes) {
        if (bytes <= 0) return;
        if (bytes > usedBytes) throw new IllegalStateException("memory budget over-release");
        usedBytes -= bytes;
        notifyAll();
    }

    public synchronized void signalWaiters() { notifyAll(); }
    public synchronized void close() { closed = true; notifyAll(); }
}
