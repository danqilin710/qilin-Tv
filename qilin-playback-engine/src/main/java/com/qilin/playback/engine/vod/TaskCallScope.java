package com.qilin.playback.engine.vod;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;
import okio.Timeout;

/**
 * Per-DataSource ownership scope for the actual OkHttp Call.
 *
 * Stage A permits one active upstream Call at a time, while allowing sequential
 * calls after the prior response body has been closed.
 */
public final class TaskCallScope implements Call.Factory {
    private final Call.Factory delegateFactory;
    private Call activeCall;
    private boolean cancelled;
    private boolean finished;
    private final List<Runnable> cancellationListeners = new ArrayList<>();

    public TaskCallScope(Call.Factory delegateFactory) {
        this.delegateFactory = Objects.requireNonNull(delegateFactory, "delegateFactory");
    }

    @Override
    public Call newCall(Request request) {
        Objects.requireNonNull(request, "request");
        return register(delegateFactory.newCall(request));
    }

    private Call register(Call delegate) {
        TrackedCall tracked = new TrackedCall(delegate);
        boolean cancelImmediately;
        synchronized (this) {
            if (finished) {
                delegate.cancel();
                throw new IllegalStateException("Call scope is already finished");
            }
            if (activeCall != null) {
                delegate.cancel();
                throw new IllegalStateException(
                        "A DataSource session may own only one active upstream Call");
            }
            activeCall = tracked;
            cancelImmediately = cancelled;
        }
        if (cancelImmediately) {
            delegate.cancel();
        }
        return tracked;
    }

    /** Cancels only the actual Call currently registered to this session. */
    public void cancel() {
        Call call;
        List<Runnable> listeners;
        synchronized (this) {
            cancelled = true;
            call = activeCall;
            listeners = new ArrayList<>(cancellationListeners);
            cancellationListeners.clear();
        }
        try {
            if (call != null) call.cancel();
        } finally {
            runCancellationListeners(listeners);
        }
    }

    /**
     * Registers task-local cleanup. Listeners run on cancel or finish, outside
     * the scope monitor, so a listener may safely close a DataSource and
     * unregister itself. Registration after cancellation closes immediately.
     */
    public void addCancellationListener(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        boolean runImmediately;
        synchronized (this) {
            runImmediately = cancelled || finished;
            if (!runImmediately) cancellationListeners.add(listener);
        }
        if (runImmediately) runCancellationListener(listener);
    }

    public synchronized void removeCancellationListener(Runnable listener) {
        cancellationListeners.remove(listener);
    }

    private static void runCancellationListeners(List<Runnable> listeners) {
        for (Runnable listener : listeners) runCancellationListener(listener);
    }

    private static void runCancellationListener(Runnable listener) {
        try {
            listener.run();
        } catch (RuntimeException ignored) {
            // One cleanup callback must not prevent the remaining readers from closing.
        }
    }

    /**
     * Ends this scope after the owning worker has closed its DataSource.
     * Any unexpectedly remaining Call is defensively cancelled.
     */
    public void finish() {
        Call call;
        List<Runnable> listeners;
        synchronized (this) {
            if (finished) return;
            finished = true;
            call = activeCall;
            activeCall = null;
            listeners = new ArrayList<>(cancellationListeners);
            cancellationListeners.clear();
        }
        try {
            if (call != null) call.cancel();
        } finally {
            runCancellationListeners(listeners);
        }
    }

    public synchronized boolean isCancelled() {
        return cancelled;
    }

    public synchronized boolean isFinished() {
        return finished;
    }

    public synchronized boolean hasActiveCall() {
        return activeCall != null;
    }

    private void release(Call call) {
        synchronized (this) {
            if (activeCall == call) {
                activeCall = null;
            }
        }
    }

    private final class TrackedCall implements Call {
        private final Call delegate;
        private boolean released;

        private TrackedCall(Call delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public Request request() {
            return delegate.request();
        }

        @Override
        public Response execute() throws IOException {
            try {
                return trackResponse(delegate.execute());
            } catch (IOException | RuntimeException failure) {
                releaseOnce();
                throw failure;
            }
        }

        @Override
        public void enqueue(Callback callback) {
            Objects.requireNonNull(callback, "callback");
            delegate.enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException failure) {
                    releaseOnce();
                    callback.onFailure(TrackedCall.this, failure);
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    try {
                        callback.onResponse(TrackedCall.this, trackResponse(response));
                    } catch (IOException failure) {
                        releaseOnce();
                        callback.onFailure(TrackedCall.this, failure);
                    }
                }
            });
        }

        private Response trackResponse(Response response) throws IOException {
            // A validated strong ETag is bound to every media request. Verify the
            // origin actually returned that representation before Media3 can expose
            // bytes to CacheDataSource under this generation's key.
            String requiredEtag = delegate.request().header("If-Match");
            if (requiredEtag != null && response.isSuccessful()) {
                String actualEtag = response.header("ETag");
                if (!requiredEtag.equals(actualEtag)) {
                    response.close();
                    releaseOnce();
                    throw new IOException("Origin response did not match the validated representation");
                }
            }
            ResponseBody body = response.body();
            if (body == null) {
                releaseOnce();
                return response;
            }
            ResponseBody trackedBody = new TrackedResponseBody(body, this::releaseOnce);
            return response.newBuilder().body(trackedBody).build();
        }

        @Override
        public void cancel() {
            delegate.cancel();
        }

        @Override
        public boolean isExecuted() {
            return delegate.isExecuted();
        }

        @Override
        public boolean isCanceled() {
            return delegate.isCanceled();
        }

        @Override
        public Timeout timeout() {
            return delegate.timeout();
        }

        @Override
        public Call clone() {
            return register(delegate.clone());
        }

        private void releaseOnce() {
            synchronized (this) {
                if (released) return;
                released = true;
            }
            release(this);
        }
    }

    private static final class TrackedResponseBody extends ResponseBody {
        private final ResponseBody delegate;
        private final Runnable onClose;
        private BufferedSource trackedSource;

        private TrackedResponseBody(ResponseBody delegate, Runnable onClose) {
            this.delegate = delegate;
            this.onClose = onClose;
        }

        @Override
        public okhttp3.MediaType contentType() {
            return delegate.contentType();
        }

        @Override
        public long contentLength() {
            return delegate.contentLength();
        }

        @Override
        public synchronized BufferedSource source() {
            if (trackedSource == null) {
                Source forwarding = new ForwardingSource(delegate.source()) {
                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            onClose.run();
                        }
                    }
                };
                trackedSource = Okio.buffer(forwarding);
            }
            return trackedSource;
        }
    }
}
