package com.qilin.playback.engine.vod;

import java.util.Objects;

/**
 * A foreground admission token. A requested close is deferred until every attached
 * foreground DataSource has successfully closed.
 */
public final class ForegroundReadLease implements AutoCloseable {
    public enum Outcome { GRANTED, BYPASS_REQUIRED }

    private final Outcome outcome;
    private final String cacheKey;
    private final Runnable release;
    private int attachedDataSources;
    private boolean closeRequested;
    private boolean released;

    ForegroundReadLease(Outcome outcome, String cacheKey, Runnable release) {
        this.outcome = Objects.requireNonNull(outcome, "outcome");
        this.cacheKey = Objects.requireNonNull(cacheKey, "cacheKey");
        this.release = Objects.requireNonNull(release, "release");
    }

    public Outcome outcome() { return outcome; }
    public String cacheKey() { return cacheKey; }
    public boolean requiresCacheBypass() { return outcome == Outcome.BYPASS_REQUIRED; }

    /** True only after the coordinator occupancy has actually been released. */
    public synchronized boolean isClosed() { return released; }

    synchronized DataSourceUse attachDataSource() {
        if (closeRequested || released) {
            throw new IllegalStateException("Foreground lease is closing or already closed");
        }
        attachedDataSources++;
        return new DataSourceUse(this);
    }

    private void detachDataSource(DataSourceUse use) {
        Runnable callback = null;
        synchronized (this) {
            if (!use.markDetached()) return;
            if (attachedDataSources <= 0) {
                throw new IllegalStateException("Foreground DataSource attachment underflow");
            }
            attachedDataSources--;
            if (closeRequested && attachedDataSources == 0 && !released) {
                released = true;
                callback = release;
            }
        }
        if (callback != null) callback.run();
    }

    @Override
    public void close() {
        Runnable callback = null;
        synchronized (this) {
            if (closeRequested) return;
            closeRequested = true;
            if (attachedDataSources == 0 && !released) {
                released = true;
                callback = release;
            }
        }
        if (callback != null) callback.run();
    }

    static final class DataSourceUse implements AutoCloseable {
        private final ForegroundReadLease owner;
        private boolean detached;

        DataSourceUse(ForegroundReadLease owner) { this.owner = owner; }

        void ensureActive() {
            synchronized (owner) {
                if (detached || owner.released) {
                    throw new IllegalStateException("Foreground DataSource lease is no longer active");
                }
            }
        }

        boolean markDetached() {
            if (detached) return false;
            detached = true;
            return true;
        }

        @Override public void close() { owner.detachDataSource(this); }
    }
}
