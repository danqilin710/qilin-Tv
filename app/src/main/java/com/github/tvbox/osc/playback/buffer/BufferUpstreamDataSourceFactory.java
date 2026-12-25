package com.github.tvbox.osc.playback.buffer;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;

import com.qilin.buffer.core.BufferStream;
import com.qilin.buffer.repository.BufferRepository;
import com.qilin.playback.engine.vod.TaskCallScope;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.VodUpstreamFactory;
import com.github.tvbox.osc.util.PlaybackPerfLog;

import com.github.tvbox.osc.BuildConfig;

import java.io.IOException;
import java.io.EOFException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.TreeMap;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Adapts the independent BufferRepository to the Engine's request-aware
 * upstream contract. FOREGROUND and PREFETCH share one producer namespace;
 * FOREGROUND_BYPASS is deliberately isolated.
 *
 * Each Engine DataSource owns one BufferRepository.ReaderLease. Closing one
 * reader never closes a producer while another reader still uses it.
 */
public final class BufferUpstreamDataSourceFactory implements VodUpstreamFactory, AutoCloseable {
    public interface ClientProvider {
        OkHttpClient get();
    }

    /** Signals local producer-capacity rejection so the host can bypass buffering safely. */
    public static final class ProducerRejectedException extends IOException {
        public ProducerRejectedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
    private static final String POLICY_VERSION = "qilin-buffer-policy-v1";
    private static final String TAG = "QilinBufferIO";
    private static final long SLOW_IO_THRESHOLD_MS = 500L;
    private static final int MAX_TRACKED_PRODUCERS = 128;
    private static final Pattern CONTENT_RANGE =
            Pattern.compile("(?i)bytes (\\d+)-(\\d+)/(\\d+|\\*)");
    private static final Pattern UPSTREAM_HTTP_STATUS =
            Pattern.compile("unexpected upstream HTTP status (\\d{3})");

    private final BufferRepository repository;
    private final ClientProvider clientProvider;
    private final BufferStream.Limits limits;
    private final String fallbackSessionId = UUID.randomUUID().toString();
    private final Map<TaskCallScope, String> taskSessionIds =
            new WeakHashMap<TaskCallScope, String>();
    private final ThreadPoolExecutor producerExecutor;
    private final Object producerLock = new Object();
    private final Map<String, SharedProducer> producers =
            new LinkedHashMap<String, SharedProducer>();
    private volatile boolean closed;

    public BufferUpstreamDataSourceFactory(
            BufferRepository repository, OkHttpClient client) {
        this(repository, () -> client, BufferStream.Limits.defaults());
    }

    public BufferUpstreamDataSourceFactory(
            BufferRepository repository, OkHttpClient client, BufferStream.Limits limits) {
        this(repository, () -> client, limits, newProducerExecutor());
    }

    public BufferUpstreamDataSourceFactory(
            BufferRepository repository, ClientProvider clientProvider, BufferStream.Limits limits) {
        this(repository, clientProvider, limits, newProducerExecutor());
    }

    BufferUpstreamDataSourceFactory(
            BufferRepository repository, OkHttpClient client, BufferStream.Limits limits,
            ThreadPoolExecutor producerExecutor) {
        this(repository, () -> client, limits, producerExecutor);
    }

    BufferUpstreamDataSourceFactory(
            BufferRepository repository, ClientProvider clientProvider, BufferStream.Limits limits,
            ThreadPoolExecutor producerExecutor) {
        if (repository == null || clientProvider == null || limits == null || producerExecutor == null) {
            throw new IllegalArgumentException("repository/clientProvider/limits/executor must not be null");
        }
        this.repository = repository;
        this.clientProvider = clientProvider;
        this.limits = limits;
        this.producerExecutor = producerExecutor;
    }

    private static void logBufferIo(String detail) {
        Log.i(TAG, "BUFFER_IO " + detail);
        // Keep slow buffer stages in the same diagnostic stream as playback rebuffer events.
        PlaybackPerfLog.event("buffer_io", detail);
    }

    private static ThreadPoolExecutor newProducerExecutor() {
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(16), r -> {
                    Thread thread = new Thread(r, "qilin-buffer-producer");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    static boolean removeQueuedProducer(ThreadPoolExecutor executor, Runnable producer) {
        return executor.remove(producer);
    }

    @Override
    public DataSource createDataSource(VodRequest request, Purpose purpose) {
        if (closed) throw new IllegalStateException("buffer upstream factory is closed");
        if (request == null || purpose == null) {
            throw new IllegalArgumentException("request/purpose must not be null");
        }
        return new BufferDataSource(request, purpose, null, null);
    }

    @Override
    public DataSource createDataSource(
            VodRequest request, Purpose purpose, TaskCallScope callScope) {
        if (closed) throw new IllegalStateException("buffer upstream factory is closed");
        if (request == null || purpose == null) {
            throw new IllegalArgumentException("request/purpose must not be null");
        }
        return new ScopedBufferDataSource(
                new BufferDataSource(request, purpose, callScope, null), callScope);
    }

    /** Creates a host-adapter DataSource bound to one playback session identity. */
    public DataSource createSessionDataSource(
            VodRequest request, Purpose purpose, String sessionId) {
        if (closed) throw new IllegalStateException("buffer upstream factory is closed");
        if (request == null || purpose == null || sessionId == null || sessionId.trim().isEmpty()) {
            throw new IllegalArgumentException("request/purpose/sessionId must not be null or blank");
        }
        return new BufferDataSource(request, purpose, null, sessionId);
    }

    @Override
    public void close() {
        List<SharedProducer> snapshot;
        synchronized (producerLock) {
            if (closed) return;
            closed = true;
            snapshot = new ArrayList<SharedProducer>(producers.values());
            producers.clear();
        }
        for (SharedProducer producer : snapshot) producer.cancel();
        synchronized (taskSessionIds) { taskSessionIds.clear(); }
        producerExecutor.shutdownNow();
        repository.close();
    }

    private ReaderBinding acquireReader(
            VodRequest request, Purpose purpose, DataSpec dataSpec,
            @Nullable TaskCallScope callScope, @Nullable String sessionIdOverride) throws IOException {
        if (closed) throw new IOException("buffer upstream factory is closed");
        long position = dataSpec.position;
        long length = dataSpec.length;
        String purposeNamespace = purpose == Purpose.FOREGROUND_BYPASS ? "bypass" : "shared";
        String dataSourceUri = dataSpec.uri.toString();
        BufferRepository.RepresentationIdentity identity =
                representationIdentity(request, callScope, sessionIdOverride, dataSourceUri);
        String logicalKey = sha256(identity.versionKind().name() + "|" + identity.value()
                + "|" + identity.sessionId() + "|" + purposeNamespace
                + "|" + position + "|" + length);
        synchronized (producerLock) {
            // Recheck after taking the same lock used by close(): an open that
            // raced with shutdown must never create a producer in a closed repository.
            if (closed) throw new IOException("buffer upstream factory is closed");
            SharedProducer existing = producers.get(logicalKey);
            if (existing != null) {
                BufferRepository.ReaderLease lease = existing.openReader();
                if (lease != null) return new ReaderBinding(existing, lease);
                if (producers.get(logicalKey) == existing) producers.remove(logicalKey);
            }

            pruneIdleProducersLocked();
            if (producers.size() >= MAX_TRACKED_PRODUCERS) {
                throw new IOException("shared Buffer producer registry is full");
            }
            String generation = UUID.randomUUID().toString();
            String resourceId = sha256(logicalKey + "|" + generation);
            BufferRepository.Key repositoryKey =
                    new BufferRepository.Key(resourceId, identity);
            BufferStream stream = repository.create(repositoryKey, limits);
            SharedProducer created = new SharedProducer(
                    logicalKey, repositoryKey, stream, stream.openWriter(),
                    request, dataSourceUri, position, length);
            repository.attachProducer(repositoryKey, created);
            BufferRepository.ReaderLease lease = created.openReader();
            if (lease == null) {
                created.cancel();
                throw new IOException("unable to open the initial shared-buffer reader");
            }
            producers.put(logicalKey, created);
            try {
                producerExecutor.execute(created);
            } catch (RuntimeException rejected) {
                if (BuildConfig.DEBUG) {
                    ThreadPoolExecutor executor = (ThreadPoolExecutor) producerExecutor;
                    logBufferIo("stage=PRODUCER_REJECTED active_workers=" + executor.getActiveCount()
                            + " queued_tasks=" + executor.getQueue().size());
                }
                created.failBeforeStart(new ProducerRejectedException(
                        "buffer producer executor rejected work", rejected));
            }
            return new ReaderBinding(created, lease);
        }
    }

    private BufferRepository.RepresentationIdentity representationIdentity(
            VodRequest request, @Nullable TaskCallScope callScope,
            @Nullable String sessionIdOverride, String dataSourceUri) {
        String sessionId = sessionIdOverride == null
                ? sessionIdentity(callScope) : sessionIdOverride;
        boolean sameResource = request.sourceUri().toString().equals(dataSourceUri);
        // Header values may contain credentials. Only a digest enters Buffer identity;
        // raw values remain confined to the OkHttp request and are never logged or keyed.
        String scopedKey = scopedSourceIdentity(
                request.cacheKey(), dataSourceUri, headerFingerprint(request.headers()));
        if (request.representationRevision() != null) {
            return BufferRepository.RepresentationIdentity.immutableRevision(
                    scopedKey, POLICY_VERSION);
        }
        // Validators belong to the exact resource URI. A manifest ETag must never
        // authorize reuse of a different HLS/DASH segment URI.
        if (sameResource && request.allowsPersistentCacheReuse()) {
            return BufferRepository.RepresentationIdentity.validatedStrongEtag(
                    scopedKey, POLICY_VERSION);
        }
        if (sameResource
                && request.freshnessPolicy() == VodRequest.FreshnessPolicy.WEAK_VALIDATOR
                && request.etag() != null) {
            return BufferRepository.RepresentationIdentity.sessionOnly(
                    BufferRepository.RepresentationIdentity.VersionKind.WEAK_ETAG,
                    sha256(scopedKey + "|weak-etag|" + request.etag()),
                    sessionId, POLICY_VERSION);
        }
        if (sameResource && request.lastModified() != null) {
            return BufferRepository.RepresentationIdentity.sessionOnly(
                    BufferRepository.RepresentationIdentity.VersionKind.LAST_MODIFIED,
                    sha256(scopedKey + "|last-modified|" + request.lastModified()),
                    sessionId, POLICY_VERSION);
        }
        return BufferRepository.RepresentationIdentity.sessionOnly(
                BufferRepository.RepresentationIdentity.VersionKind.UNVALIDATED,
                scopedKey, sessionId, POLICY_VERSION);
    }

    String sessionIdentity(@Nullable TaskCallScope callScope) {
        if (callScope == null) return fallbackSessionId;
        synchronized (taskSessionIds) {
            String identity = taskSessionIds.get(callScope);
            if (identity == null) {
                identity = UUID.randomUUID().toString();
                taskSessionIds.put(callScope, identity);
            }
            return identity;
        }
    }

    static String scopedSourceIdentity(String cacheKey, String sourceUri, String headersFingerprint) {
        // Source URIs may contain signed credentials. Include only a digest so distinct
        // endpoints cannot accidentally share bytes, without retaining the raw URI.
        return sha256(cacheKey + "|uri|" + sha256(sourceUri)
                + "|headers|" + headersFingerprint);
    }

    static String headerFingerprint(Map<String, String> headers) {
        // OkHttp Request.Builder.header() replaces an existing field of the same
        // case-insensitive name. Mirror that last-value-wins behavior exactly.
        TreeMap<String, String> effective = new TreeMap<String, String>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            effective.put(entry.getKey().toLowerCase(Locale.US), entry.getValue());
        }
        StringBuilder canonical = new StringBuilder();
        for (Map.Entry<String, String> entry : effective.entrySet()) {
            canonical.append(entry.getKey().length()).append(':').append(entry.getKey())
                    .append(entry.getValue().length()).append(':').append(entry.getValue());
        }
        return sha256(canonical.toString());
    }

    private void pruneIdleProducersLocked() {
        Iterator<Map.Entry<String, SharedProducer>> iterator = producers.entrySet().iterator();
        while (iterator.hasNext() && producers.size() >= MAX_TRACKED_PRODUCERS) {
            SharedProducer candidate = iterator.next().getValue();
            if (!candidate.isRunning() && !candidate.hasReaders()) iterator.remove();
        }
    }

    private void onProducerTerminal(String logicalKey, SharedProducer producer, boolean reusable) {
        if (reusable) return;
        synchronized (producerLock) {
            if (producers.get(logicalKey) == producer) producers.remove(logicalKey);
        }
    }

    private final class SharedProducer implements BufferRepository.ProducerHandle, Runnable {
        private final Object lock = new Object();
        private final String logicalKey;
        private final BufferRepository.Key key;
        private final BufferStream stream;
        private final BufferStream.Writer writer;
        private final VodRequest vodRequest;
        private final String dataSourceUri;
        private final long rangePosition;
        private final long requestedLength;
        private final long submittedAtElapsedMs = SystemClock.elapsedRealtime();
        private final CountDownLatch metadataReady = new CountDownLatch(1);
        private final AtomicBoolean terminalNotified = new AtomicBoolean();

        @Nullable private volatile Call call;
        @Nullable private volatile Metadata metadata;
        @Nullable private volatile IOException failure;
        private volatile boolean running = true;
        private volatile boolean cancelled;
        private int readerCount;

        SharedProducer(String logicalKey, BufferRepository.Key key, BufferStream stream,
                       BufferStream.Writer writer, VodRequest request, String dataSourceUri,
                       long rangePosition, long requestedLength) {
            this.logicalKey = logicalKey;
            this.key = key;
            this.stream = stream;
            this.writer = writer;
            this.vodRequest = request;
            this.dataSourceUri = dataSourceUri;
            this.rangePosition = rangePosition;
            this.requestedLength = requestedLength;
        }

        @Nullable BufferRepository.ReaderLease openReader() throws IOException {
            synchronized (lock) {
                if (cancelled || stream.state() == BufferStream.State.CANCELLED
                        || stream.state() == BufferStream.State.FAILED
                        || stream.state() == BufferStream.State.DISPOSED) return null;
                final BufferRepository.ReaderLease lease;
                try {
                    lease = repository.openReader(key, 0L);
                } catch (BufferStream.BufferException unavailableStart) {
                    // A faster existing reader may already have advanced the retained
                    // window. Treat that producer as a miss so this caller can start a
                    // fresh stream instead of failing playback on an unavailable cursor.
                    return null;
                }
                if (lease == null) return null;
                readerCount++;
                return lease;
            }
        }

        void releaseReader(BufferRepository.ReaderLease lease) {
            lease.close();
            boolean cancelNow;
            synchronized (lock) {
                if (readerCount > 0) readerCount--;
                cancelNow = readerCount == 0 && running;
            }
            // Recheck under the producer lock: another reader may have attached
            // after the count reached zero but before cancellation is attempted.
            if (cancelNow) cancelInternal(true);
        }

        Metadata awaitMetadata() throws IOException {
            try {
                metadataReady.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted waiting for buffer upstream headers");
            }
            IOException problem = failure;
            if (problem != null) throw problem;
            Metadata ready = metadata;
            if (ready == null) throw new IOException("buffer producer completed without response metadata");
            return ready;
        }

        @Override public boolean isRunning() { return running; }

        boolean hasReaders() {
            synchronized (lock) { return readerCount > 0; }
        }

        @Override
        public void cancel() {
            cancelInternal(false);
        }

        private void cancelInternal(boolean onlyIfUnobserved) {
            Call active;
            synchronized (lock) {
                if (!running || cancelled || (onlyIfUnobserved && readerCount != 0)) return;
                cancelled = true;
                active = call;
            }
            if (metadata == null) {
                failure = new IOException("buffer producer cancelled before response metadata");
                metadataReady.countDown();
            }
            writer.cancel();
            if (active != null) active.cancel();
            // A producer cancelled before a worker picks it up must not occupy one
            // of the bounded queue slots until unrelated network work completes.
            if (removeQueuedProducer(producerExecutor, this)) finish(false);
        }

        void failBeforeStart(IOException problem) {
            failure = problem;
            metadataReady.countDown();
            writer.fail(problem);
            finish(false);
        }

        @Override public void run() {
            Response response = null;
            boolean completed = false;
            long queueWaitMs = SystemClock.elapsedRealtime() - submittedAtElapsedMs;
            if (BuildConfig.DEBUG && queueWaitMs >= SLOW_IO_THRESHOLD_MS) {
                ThreadPoolExecutor executor = (ThreadPoolExecutor) producerExecutor;
                logBufferIo("stage=PRODUCER_QUEUE_WAIT wait_ms=" + queueWaitMs
                        + " active_workers=" + executor.getActiveCount()
                        + " queued_tasks=" + executor.getQueue().size()
                        + " uri_fp=" + sha256(dataSourceUri));
            }
            try {
                if (cancelled) throw new IOException("buffer producer cancelled before start");
                Request upstreamRequest = buildRequest();
                OkHttpClient activeClient = clientProvider.get();
                if (activeClient == null) throw new IOException("buffer upstream client is unavailable");
                Call nextCall = activeClient.newCall(upstreamRequest);
                call = nextCall;
                if (cancelled) nextCall.cancel();
                long upstreamRequestStartedAtMs = SystemClock.elapsedRealtime();
                response = nextCall.execute();
                long responseHeadersWaitMs = SystemClock.elapsedRealtime() - upstreamRequestStartedAtMs;
                if (BuildConfig.DEBUG && responseHeadersWaitMs >= SLOW_IO_THRESHOLD_MS) {
                    logBufferIo("stage=UPSTREAM_HEADERS wait_ms=" + responseHeadersWaitMs
                            + " uri_fp=" + sha256(dataSourceUri));
                }
                if (cancelled) throw new IOException("buffer producer cancelled");
                ResponseBody body = response.body();
                if (body == null) throw new IOException("upstream response has no body");
                int status = response.code();
                if (status != 200 && status != 206) {
                    throw new IOException("unexpected upstream HTTP status " + status);
                }

                long bodyLength = body.contentLength();
                long availableLength = resolveAvailableLength(response, bodyLength);
                long outputLength = resolveOutputLength(requestedLength, availableLength);
                InputStream input = body.byteStream();
                if (status == 200 && rangePosition > 0L) skipFully(input, rangePosition);
                metadata = new Metadata(
                        response.request().url().toString(),
                        response.headers().toMultimap(),
                        body.contentType() == null ? null : body.contentType().toString(),
                        outputLength, status);
                metadataReady.countDown();

                byte[] buffer = new byte[32 * 1024];
                long written = 0L;
                while (!cancelled && (outputLength == C.LENGTH_UNSET || written < outputLength)) {
                    int wanted = buffer.length;
                    if (outputLength != C.LENGTH_UNSET) {
                        wanted = (int) Math.min((long) wanted, outputLength - written);
                    }
                    long upstreamReadStartedAtMs = SystemClock.elapsedRealtime();
                    int count = input.read(buffer, 0, wanted);
                    long upstreamReadWaitMs = SystemClock.elapsedRealtime() - upstreamReadStartedAtMs;
                    if (BuildConfig.DEBUG && upstreamReadWaitMs >= SLOW_IO_THRESHOLD_MS) {
                        logBufferIo("stage=UPSTREAM_READ wait_ms=" + upstreamReadWaitMs
                                + " written_bytes=" + written
                                + " uri_fp=" + sha256(dataSourceUri));
                    }
                    if (count < 0) break;
                    if (count == 0) continue;
                    long bufferWriteStartedAtMs = SystemClock.elapsedRealtime();
                    writer.write(buffer, 0, count);
                    long bufferWriteWaitMs = SystemClock.elapsedRealtime() - bufferWriteStartedAtMs;
                    if (BuildConfig.DEBUG && bufferWriteWaitMs >= SLOW_IO_THRESHOLD_MS) {
                        logBufferIo("stage=BUFFER_WRITE_WAIT wait_ms=" + bufferWriteWaitMs
                                + " chunk_bytes=" + count + " written_bytes=" + written
                                + " uri_fp=" + sha256(dataSourceUri));
                    }
                    written += count;
                }
                if (cancelled) throw new IOException("buffer producer cancelled");
                if (outputLength != C.LENGTH_UNSET && written != outputLength) {
                    throw new EOFException("upstream ended before the requested byte range was complete");
                }
                writer.complete();
                completed = true;
            } catch (IOException | RuntimeException problem) {
                IOException io = problem instanceof IOException
                        ? (IOException) problem
                        : new IOException("buffer producer failed", problem);
                if (BuildConfig.DEBUG) {
                    // Reader teardown intentionally cancels an unobserved producer. OkHttp
                    // may surface that cancellation as SocketException; do not report it
                    // as an upstream/network failure in playback diagnostics.
                    String failureStage = cancelled
                            ? "UPSTREAM_CANCELLED" : "UPSTREAM_FAILURE";
                    logBufferIo("stage=" + failureStage
                            + " causeTypes=" + failureTypeChain(io)
                            + " httpStatus=" + safeUpstreamHttpStatus(io)
                            + " uri_fp=" + sha256(dataSourceUri));
                }
                failure = io;
                metadataReady.countDown();
                if (cancelled) writer.cancel();
                else writer.fail(io);
            } finally {
                if (response != null) response.close();
                call = null;
                finish(completed);
            }
        }

        private Request buildRequest() {
            Request.Builder builder = new Request.Builder().url(dataSourceUri).get();
            for (Map.Entry<String, String> header : vodRequest.headers().entrySet()) {
                builder.header(header.getKey(), header.getValue());
            }
            builder.header("Accept-Encoding", "identity");
            if (rangePosition > 0L || requestedLength != C.LENGTH_UNSET) {
                String end = requestedLength == C.LENGTH_UNSET
                        ? "" : Long.toString(rangePosition + requestedLength - 1L);
                builder.header("Range", "bytes=" + rangePosition + "-" + end);
            }
            return builder.build();
        }

        private long resolveAvailableLength(Response response, long bodyLength) throws IOException {
            if (response.code() == 206) {
                // A partial response is valid only when this DataSpec actually
                // requested a byte range. Do not silently expose an unsolicited
                // truncated representation as a complete, unknown-length stream.
                if (rangePosition == 0L && requestedLength == C.LENGTH_UNSET) {
                    throw new IOException("upstream returned unsolicited HTTP 206 without a Range request");
                }
                String value = response.header("Content-Range");
                if (value == null) throw new IOException("206 response omitted Content-Range");
                Matcher matcher = CONTENT_RANGE.matcher(value.trim());
                if (!matcher.matches()) throw new IOException("invalid Content-Range response");
                long rangeLength = validatePartialContentRange(
                        value, rangePosition, requestedLength);
                return validatePartialContentLength(bodyLength, rangeLength);
            }
            if (bodyLength < 0L) return C.LENGTH_UNSET;
            if (bodyLength < rangePosition) {
                throw new IOException("requested byte position is beyond the upstream resource");
            }
            return bodyLength - rangePosition;
        }

        private void finish(boolean completed) {
            running = false;
            repository.detachProducer(key, this);
            if (terminalNotified.compareAndSet(false, true)) {
                onProducerTerminal(logicalKey, this, completed && !cancelled);
            }
        }
    }

    private final class BufferDataSource implements HttpDataSource {
        private final VodRequest request;
        private final Purpose purpose;
        @Nullable private final TaskCallScope callScope;
        @Nullable private final String sessionIdOverride;
        private final List<TransferListener> listeners = new ArrayList<TransferListener>();
        @Nullable private volatile ReaderBinding binding;
        @Nullable private volatile Metadata metadata;
        @Nullable private volatile DataSpec openedSpec;
        private long remaining = C.LENGTH_UNSET;
        private boolean opened;
        private volatile boolean transferStarted;
        private volatile boolean closedSource;

        BufferDataSource(VodRequest request, Purpose purpose,
                         @Nullable TaskCallScope callScope, @Nullable String sessionIdOverride) {
            this.request = request;
            this.purpose = purpose;
            this.callScope = callScope;
            this.sessionIdOverride = sessionIdOverride;
        }

        @Override
        public long open(DataSpec dataSpec) throws HttpDataSourceException {
            if (opened || closedSource) throw new HttpDataSourceException(
                    "DataSource cannot be reopened", dataSpec, HttpDataSourceException.TYPE_OPEN);
            opened = true;
            openedSpec = dataSpec;
            for (TransferListener listener : listeners) {
                listener.onTransferInitializing(this, dataSpec, true);
            }
            long openStartedAtMs = SystemClock.elapsedRealtime();
            ReaderBinding acquired = null;
            try {
                acquired = acquireReader(request, purpose, dataSpec, callScope, sessionIdOverride);
                binding = acquired;
                // Cancellation may close the DataSource between acquireReader()
                // returning and publishing this binding. Recheck after publication
                // so that race cannot leave an unowned ReaderLease waiting on headers.
                if (closedSource) throw new IOException("DataSource closed while opening");
                metadata = acquired.producer.awaitMetadata();
                long openWaitMs = SystemClock.elapsedRealtime() - openStartedAtMs;
                if (BuildConfig.DEBUG && openWaitMs >= SLOW_IO_THRESHOLD_MS) {
                    logBufferIo("stage=DATA_SOURCE_OPEN wait_ms=" + openWaitMs
                            + " purpose=" + purpose
                            + " position=" + dataSpec.position
                            + " uri_fp=" + sha256(dataSpec.uri.toString()));
                }
                if (closedSource) throw new IOException("DataSource closed while opening");
                remaining = metadata.contentLength;
                for (TransferListener listener : listeners) {
                    listener.onTransferStart(this, dataSpec, true);
                }
                transferStarted = true;
                return remaining;
            } catch (IOException failure) {
                if (BuildConfig.DEBUG) {
                    logBufferIo("stage=DATA_SOURCE_OPEN_FAILURE causeTypes="
                            + failureTypeChain(failure)
                            + " httpStatus=" + safeUpstreamHttpStatus(failure)
                            + " position=" + dataSpec.position
                            + " uri_fp=" + sha256(dataSpec.uri.toString()));
                }
                if (binding == acquired) binding = null;
                if (acquired != null) acquired.release();
                HttpDataSourceException wrapped = new HttpDataSourceException(
                        failure.getMessage(), dataSpec, HttpDataSourceException.TYPE_OPEN);
                wrapped.initCause(failure);
                throw wrapped;
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws HttpDataSourceException {
            ReaderBinding active = binding;
            if (!opened || closedSource || active == null) {
                throw new HttpDataSourceException(
                        "DataSource is not open", openedSpec, HttpDataSourceException.TYPE_READ);
            }
            if (length == 0) return 0;
            if (remaining == 0L) return -1;
            int wanted = remaining == C.LENGTH_UNSET
                    ? length : (int) Math.min((long) length, remaining);
            long readerWaitStartedAtMs = SystemClock.elapsedRealtime();
            final int count;
            try {
                count = active.lease.read(buffer, offset, wanted);
            } catch (IOException failure) {
                HttpDataSourceException wrapped = new HttpDataSourceException(
                        failure.getMessage(), openedSpec, HttpDataSourceException.TYPE_READ);
                wrapped.initCause(failure);
                throw wrapped;
            }
            long readerWaitMs = SystemClock.elapsedRealtime() - readerWaitStartedAtMs;
            if (BuildConfig.DEBUG && readerWaitMs >= SLOW_IO_THRESHOLD_MS) {
                logBufferIo("stage=READER_WAIT wait_ms=" + readerWaitMs
                        + " purpose=" + purpose
                        + " remaining_bytes=" + remaining
                        + " uri_fp=" + sha256(openedSpec.uri.toString()));
            }
            if (count > 0) {
                if (remaining != C.LENGTH_UNSET) remaining -= count;
                for (TransferListener listener : listeners) {
                    listener.onBytesTransferred(this, openedSpec, true, count);
                }
            }
            return count;
        }

        @Override
        public Uri getUri() {
            Metadata value = metadata;
            DataSpec spec = openedSpec;
            String fallbackUri = spec == null
                    ? request.sourceUri().toString() : spec.uri.toString();
            return Uri.parse(value == null ? fallbackUri : value.finalUri);
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            Metadata value = metadata;
            return value == null ? Collections.<String, List<String>>emptyMap() : value.headers;
        }

        @Override
        public int getResponseCode() {
            Metadata value = metadata;
            return value == null ? -1 : value.responseCode;
        }

        @Override public void setRequestProperty(String name, String value) {
            throw new UnsupportedOperationException("request properties must be supplied before DataSource creation");
        }
        @Override public void clearRequestProperty(String name) { }
        @Override public void clearAllRequestProperties() { }

        @Override
        public void addTransferListener(TransferListener listener) {
            if (listener != null && !listeners.contains(listener)) listeners.add(listener);
        }

        @Override
        public void close() {
            if (closedSource) return;
            closedSource = true;
            ReaderBinding active = binding;
            binding = null;
            if (active != null) {
                active.release();
                if (transferStarted) {
                    transferStarted = false;
                    for (TransferListener listener : listeners) {
                        listener.onTransferEnd(this, openedSpec, true);
                    }
                }
            }
        }
    }

    /** Adapter-local task scope bridge; Engine's wrapper is package-private. */
    private static final class ScopedBufferDataSource implements DataSource {
        private final DataSource delegate;
        @Nullable private final TaskCallScope callScope;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Runnable cancellationListener = this::closeQuietly;

        ScopedBufferDataSource(DataSource delegate, @Nullable TaskCallScope callScope) {
            this.delegate = delegate;
            this.callScope = callScope;
            if (callScope != null) callScope.addCancellationListener(cancellationListener);
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            ensureOpen();
            return delegate.open(dataSpec);
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            ensureOpen();
            return delegate.read(buffer, offset, length);
        }

        @Override public Uri getUri() { return delegate.getUri(); }

        @Override public Map<String, List<String>> getResponseHeaders() {
            return delegate.getResponseHeaders();
        }

        @Override public void addTransferListener(TransferListener listener) {
            delegate.addTransferListener(listener);
        }

        @Override public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) return;
            if (callScope != null) callScope.removeCancellationListener(cancellationListener);
            delegate.close();
        }

        private void ensureOpen() throws IOException {
            if (closed.get()) throw new IOException("task-scoped buffer DataSource is closed");
        }

        private void closeQuietly() {
            try { close(); } catch (IOException ignored) {
                // Cancellation is best-effort; the owning task observes its cancellation state.
            }
        }
    }

    private static final class ReaderBinding {
        final SharedProducer producer;
        final BufferRepository.ReaderLease lease;
        private final AtomicBoolean released = new AtomicBoolean(false);
        ReaderBinding(SharedProducer producer, BufferRepository.ReaderLease lease) {
            this.producer = producer;
            this.lease = lease;
        }
        void release() {
            if (released.compareAndSet(false, true)) producer.releaseReader(lease);
        }
    }

    private static final class Metadata {
        final String finalUri;
        final Map<String, List<String>> headers;
        @Nullable final String contentType;
        final long contentLength;
        final int responseCode;
        Metadata(String finalUri, Map<String, List<String>> headers,
                 @Nullable String contentType, long contentLength, int responseCode) {
            this.finalUri = finalUri;
            this.headers = headers;
            this.contentType = contentType;
            this.contentLength = contentLength;
            this.responseCode = responseCode;
        }
    }

    static long resolveOutputLength(long requestedLength, long availableLength) {
        if (requestedLength == C.LENGTH_UNSET) return availableLength;
        if (availableLength == C.LENGTH_UNSET) return requestedLength;
        return Math.min(requestedLength, availableLength);
    }

    static long validatePartialContentRange(
            String value, long requestedPosition, long requestedLength) throws IOException {
        if (value == null) throw new IOException("206 response omitted Content-Range");
        Matcher matcher = CONTENT_RANGE.matcher(value.trim());
        if (!matcher.matches()) throw new IOException("invalid Content-Range response");
        long start = parseLong(matcher.group(1));
        long end = parseLong(matcher.group(2));
        if (start != requestedPosition || end < start) {
            throw new IOException("upstream returned a mismatched byte range");
        }
        String totalValue = matcher.group(3);
        long total = C.LENGTH_UNSET;
        if (!"*".equals(totalValue)) {
            total = parseLong(totalValue);
            if (total <= end) {
                throw new IOException("Content-Range end is outside the complete representation");
            }
        }
        if (requestedLength == C.LENGTH_UNSET
                && total != C.LENGTH_UNSET && end != total - 1L) {
            throw new IOException(
                    "open-ended range response did not reach the end of the representation");
        }
        if (requestedLength != C.LENGTH_UNSET) {
            if (requestedLength <= 0L
                    || requestedLength - 1L > Long.MAX_VALUE - requestedPosition) {
                throw new IOException("requested byte range overflows");
            }
            long requestedEnd = requestedPosition + requestedLength - 1L;
            if (end > requestedEnd) {
                throw new IOException("upstream returned bytes beyond the requested range");
            }
            if (end < requestedEnd && (total == C.LENGTH_UNSET || end != total - 1L)) {
                throw new IOException(
                        "upstream ended before the requested range without reaching resource EOF");
            }
        }
        long rangeLength = end - start + 1L;
        if (rangeLength <= 0L) throw new IOException("invalid Content-Range interval length");
        return rangeLength;
    }

    static long validatePartialContentLength(long bodyLength, long contentRangeLength)
            throws IOException {
        if (contentRangeLength < 0L) {
            throw new IOException("invalid Content-Range interval length");
        }
        if (bodyLength >= 0L && bodyLength != contentRangeLength) {
            throw new IOException("Content-Length does not match Content-Range interval");
        }
        return contentRangeLength;
    }

    private static long parseLong(String value) throws IOException {
        try { return Long.parseLong(value); }
        catch (NumberFormatException failure) { throw new IOException("invalid Content-Range number", failure); }
    }

    private static void skipFully(InputStream input, long bytes) throws IOException {
        long remaining = bytes;
        byte[] discard = new byte[16 * 1024];
        while (remaining > 0L) {
            long skipped = input.skip(remaining);
            if (skipped > 0L) {
                remaining -= skipped;
                continue;
            }
            int count = input.read(discard, 0, (int) Math.min((long) discard.length, remaining));
            if (count < 0) throw new IOException("upstream body ended before requested byte position");
            remaining -= count;
        }
    }

    private static String failureTypeChain(Throwable failure) {
        StringBuilder result = new StringBuilder();
        Throwable current = failure;
        int depth = 0;
        while (current != null && depth < 8) {
            if (depth > 0) result.append('>');
            result.append(current.getClass().getSimpleName());
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return result.toString();
    }

    /** Extract only the explicit three-digit status from our own sanitized upstream error. */
    private static String safeUpstreamHttpStatus(Throwable failure) {
        Throwable current = failure;
        int depth = 0;
        while (current != null && depth < 8) {
            String message = current.getMessage();
            if (message != null) {
                Matcher matcher = UPSTREAM_HTTP_STATUS.matcher(message);
                if (matcher.find()) return matcher.group(1);
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return "unavailable";
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                result.append(Character.forDigit((item >>> 4) & 0x0f, 16));
                result.append(Character.forDigit(item & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required", impossible);
        }
    }
}
