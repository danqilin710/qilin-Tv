package com.qilin.playback.engine.media3;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.upstream.Loader;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import com.qilin.playback.engine.vod.VodPlaybackReadAttempt;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodPlaybackReadOperation;
import com.qilin.playback.engine.vod.VodPlaybackReadRequest;
import com.qilin.playback.engine.vod.VodRequest;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;

/**
 * Progressive Extractor Loadable whose cancellation is wired to one foreground
 * read operation. Extractor RESULT_SEEK reopens a fresh DataSource attempt while
 * retaining the same foreground Lease.
 *
 * <p>All DataSource open/read/close calls happen on the Loader worker thread.
 */
@UnstableApi
public final class VodMedia3Loadable implements Loader.Loadable {
    private static final int MAX_SEQUENTIAL_SEEKS = 64;

    private final Object lock = new Object();
    private final VodPlaybackReadCoordinator readCoordinator;
    private final ExtractorsFactory extractorsFactory;
    private final ExtractorOutput extractorOutput;
    private final long seekTimeUs;
    private final PositionHolder positionHolder = new PositionHolder();

    private volatile VodRequest currentRequest;
    private volatile VodPlaybackReadRequest pendingRequest;
    private volatile VodPlaybackReadOperation operation;
    private volatile VodPlaybackReadAttempt activeAttempt;
    private volatile boolean cancelled;
    private volatile boolean loadingFinished;
    private volatile boolean cleanupFailed;
    private boolean released;
    private boolean extractorInitialized;
    private Extractor extractor;

    public VodMedia3Loadable(
            VodPlaybackReadCoordinator readCoordinator,
            VodRequest request,
            ExtractorsFactory extractorsFactory,
            ExtractorOutput extractorOutput,
            long seekTimeUs) {
        this.readCoordinator = Objects.requireNonNull(readCoordinator, "readCoordinator");
        this.currentRequest = Objects.requireNonNull(request, "request");
        this.extractorsFactory = Objects.requireNonNull(extractorsFactory, "extractorsFactory");
        this.extractorOutput = Objects.requireNonNull(extractorOutput, "extractorOutput");
        this.seekTimeUs = seekTimeUs;
        this.positionHolder.position = request.position();
    }

    @Override
    public void cancelLoad() {
        VodPlaybackReadRequest pending;
        VodPlaybackReadOperation active;
        synchronized (lock) {
            cancelled = true;
            pending = pendingRequest;
            active = operation;
        }
        if (pending != null) pending.cancel();
        if (active != null) active.cancel();
    }

    @Override
    public void load() throws IOException {
        synchronized (lock) {
            if (released) throw new IllegalStateException("Loadable has been released");
            if (cancelled || loadingFinished) return;
        }

        VodPlaybackReadOperation activeOperation = null;
        Throwable primaryFailure = null;
        Throwable cleanupFailure = null;
        try {
            VodPlaybackReadRequest requestHandle =
                    readCoordinator.requestOperation(currentRequest);
            synchronized (lock) {
                if (cancelled) requestHandle.cancel();
                else pendingRequest = requestHandle;
            }
            if (cancelled) return;

            activeOperation = awaitOperation(requestHandle);
            synchronized (lock) {
                pendingRequest = null;
                if (cancelled) activeOperation.cancel();
                else operation = activeOperation;
            }
            if (cancelled) return;

            int result = Extractor.RESULT_CONTINUE;
            int sequentialSeekCount = 0;
            while (!cancelled && result == Extractor.RESULT_CONTINUE) {
                long position = positionHolder.position;
                long length = remainingLength(position);
                VodRequest attemptRequest = currentRequest.withRange(position, length);
                VodPlaybackReadAttempt attempt = activeOperation.openAttempt(attemptRequest);
                synchronized (lock) {
                    if (cancelled) attempt.cancel();
                    else activeAttempt = attempt;
                }
                if (cancelled) break;

                DataSource dataSource = attempt.dataSource();
                currentRequest = attempt.request();
                DataSpec dataSpec = buildDataSpec(currentRequest, position, length);
                long openedLength = dataSource.open(dataSpec);
                long totalLength = openedLength == C.LENGTH_UNSET
                        ? C.LENGTH_UNSET : position + openedLength;
                ExtractorInput input = new DefaultExtractorInput(
                        dataSource, position, totalLength);

                if (!extractorInitialized) {
                    extractor = selectExtractor(input, dataSource.getUri(),
                            dataSource.getResponseHeaders());
                    extractor.init(extractorOutput);
                    extractor.seek(position, seekTimeUs);
                    extractorInitialized = true;
                }

                result = Extractor.RESULT_CONTINUE;
                while (!cancelled && result == Extractor.RESULT_CONTINUE) {
                    result = extractor.read(input, positionHolder);
                }

                if (result != Extractor.RESULT_SEEK) {
                    positionHolder.position = input.getPosition();
                }

                attempt.closeFromWorker();
                synchronized (lock) {
                    if (activeAttempt == attempt) activeAttempt = null;
                }

                if (result == Extractor.RESULT_SEEK) {
                    sequentialSeekCount++;
                    if (sequentialSeekCount > MAX_SEQUENTIAL_SEEKS) {
                        throw new IOException("Extractor exceeded sequential seek limit");
                    }
                    // The Extractor already updated PositionHolder and its internal
                    // state. Reopen at that byte position without calling seek() again.
                    result = Extractor.RESULT_CONTINUE;
                    continue;
                }

                if (result == Extractor.RESULT_END_OF_INPUT) {
                    loadingFinished = true;
                    break;
                }
                if (cancelled) break;
                throw new IOException("Unexpected Extractor result: " + result);
            }
        } catch (IOException | RuntimeException | Error failure) {
            VodPlaybackReadAttempt attempt = activeAttempt;
            boolean attemptCleanupFailed = attempt != null
                    && attempt.cleanupCompletion().toCompletableFuture().isCompletedExceptionally();
            if (attemptCleanupFailed) cleanupFailed = true;
            if (cancelled) {
                // A cancellation-induced read error is expected, but a completed
                // cleanup failure must still fail closed and remain observable.
                if (attempt != null
                        && attempt.cleanupCompletion().toCompletableFuture().isCompletedExceptionally()) {
                    cleanupFailure = failure;
                }
                return;
            }
            primaryFailure = failure;
            if (attempt != null) attempt.recordFailure(failure);
            throw failure;
        } finally {
            VodPlaybackReadAttempt attempt = activeAttempt;
            if (attempt != null) {
                try {
                    attempt.closeFromWorker();
                } catch (Throwable closeFailure) {
                    cleanupFailure = combine(cleanupFailure, closeFailure);
                }
                synchronized (lock) {
                    if (activeAttempt == attempt) activeAttempt = null;
                }
            }

            if (activeOperation != null) {
                try {
                    activeOperation.finish();
                } catch (Throwable finishFailure) {
                    cleanupFailure = combine(cleanupFailure, finishFailure);
                }
            }

            synchronized (lock) {
                pendingRequest = null;
                operation = null;
            }

            if (cleanupFailure != null) {
                cleanupFailed = true;
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                else if (cleanupFailure instanceof IOException) throw (IOException) cleanupFailure;
                else if (cleanupFailure instanceof RuntimeException) {
                    throw (RuntimeException) cleanupFailure;
                } else if (cleanupFailure instanceof Error) {
                    throw (Error) cleanupFailure;
                } else {
                    throw new IOException("VOD cleanup failed", cleanupFailure);
                }
            }
            if (primaryFailure != null && !cancelled) {
                if (primaryFailure instanceof IOException) throw (IOException) primaryFailure;
                if (primaryFailure instanceof RuntimeException) {
                    throw (RuntimeException) primaryFailure;
                }
                if (primaryFailure instanceof Error) throw (Error) primaryFailure;
                throw new IOException("VOD load failed", primaryFailure);
            }
        }
    }

    private VodPlaybackReadOperation awaitOperation(VodPlaybackReadRequest request)
            throws IOException {
        try {
            return request.completion().toCompletableFuture().get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (cancelled) throw new CancellationException("Loadable cancelled");
            InterruptedIOException failure =
                    new InterruptedIOException("Interrupted while waiting for foreground Lease");
            failure.initCause(interrupted);
            throw failure;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            if (cancelled && cause instanceof CancellationException) {
                throw (CancellationException) cause;
            }
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IOException("Unable to acquire foreground playback Lease", cause);
        } catch (CancellationException cancelledRequest) {
            throw cancelledRequest;
        }
    }

    private Extractor selectExtractor(
            ExtractorInput input, Uri uri, Map<String, java.util.List<String>> responseHeaders)
            throws IOException {
        Extractor[] candidates = extractorsFactory.createExtractors(uri, responseHeaders);
        for (Extractor candidate : candidates) {
            try {
                if (candidate.sniff(input)) return candidate;
            } catch (EOFException notEnoughData) {
                // A short prefix is not a network failure. Try the next candidate.
            }
            input.resetPeekPosition();
        }
        throw new IOException("No Media3 Extractor recognized " + uri);
    }

    private DataSpec buildDataSpec(VodRequest request, long position, long length) {
        return new DataSpec.Builder()
                .setUri(Uri.parse(request.sourceUri().toString()))
                .setPosition(position)
                .setLength(length)
                .setKey(request.cacheKey())
                .setHttpRequestHeaders(request.headers())
                .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .build();
    }

    private long remainingLength(long position) throws EOFException {
        if (currentRequest.length() == C.LENGTH_UNSET) return C.LENGTH_UNSET;
        long end = currentRequest.position() + currentRequest.length();
        if (position >= end) {
            throw new EOFException("Extractor seek is outside the requested VOD byte range");
        }
        return end - position;
    }

    private static Throwable combine(Throwable primary, Throwable secondary) {
        if (primary == null) return secondary;
        if (primary != secondary) primary.addSuppressed(secondary);
        return primary;
    }

    /** Must be called after Loader has stopped using this Loadable. */
    public void release() {
        synchronized (lock) {
            if (operation != null || activeAttempt != null || pendingRequest != null) {
                throw new IllegalStateException("Cannot release a running Loadable");
            }
            if (released) return;
            released = true;
        }
        if (extractor != null) {
            extractor.release();
            extractor = null;
        }
    }

    public boolean isLoadingFinished() { return loadingFinished; }

    public boolean hasCleanupFailure() { return cleanupFailed; }

    public long nextLoadPosition() { return positionHolder.position; }

    /** Latest request after freshness resolution, safe to carry into a later seek load. */
    public VodRequest currentRequest() { return currentRequest; }
}
