package com.qilin.tv.livekernel.fongmi;

import android.content.Context;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.EXOmPlayer;
import com.qilin.tv.livekernel.api.LiveKernelListener;
import com.qilin.tv.livekernel.api.LiveKernelSession;
import com.qilin.tv.livekernel.api.LivePlaybackRequest;
import com.qilin.tv.livekernel.api.LivePlaybackState;

import java.util.Map;
import java.util.UUID;

import xyz.doikki.videoplayer.player.AbstractPlayer;

/**
 * Live-only playback session.
 *
 * <p>The session owns one Qilin Media3 player instance. It deliberately reuses
 * EXOmPlayer's existing renderer, MediaSource and WarmMediaDataSource path;
 * VOD continues to use EXOmPlayer directly through its existing factory.</p>
 */
public final class FongMiLiveKernelSession extends EXOmPlayer implements LiveKernelSession {
    private final String sessionId = UUID.randomUUID().toString();
    private volatile boolean released;
    private boolean initialized;
    private LiveKernelListener kernelListener;
    private PlayerEventListener downstreamListener;
    private LivePlaybackRequest request;

    /** Constructor used by Doikki's PlayerFactory; the URL arrives in setDataSource(). */
    public FongMiLiveKernelSession(Context context) {
        super(context);
    }

    /** Constructor used by the standalone LiveKernel API. */
    FongMiLiveKernelSession(Context context, LivePlaybackRequest request,
                            @Nullable LiveKernelListener listener) {
        this(context);
        if (request == null) throw new IllegalArgumentException("request must not be null");
        this.kernelListener = listener;
        initPlayer();
        setDataSource(request.getUrl(), request.getHeaders());
    }

    void setKernelListener(@Nullable LiveKernelListener listener) {
        this.kernelListener = listener;
    }

    @Override
    public synchronized void initPlayer() {
        if (initialized || released) return;
        super.initPlayer();
        initialized = true;
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        if (released) return;
        String userAgent = null;
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && "user-agent".equalsIgnoreCase(entry.getKey())) {
                    userAgent = entry.getValue();
                    break;
                }
            }
        }
        request = new LivePlaybackRequest(path, headers, userAgent);
        super.setDataSource(path, headers);
    }

    @Override
    public void setPlayerEventListener(@Nullable PlayerEventListener listener) {
        downstreamListener = listener;
        super.setPlayerEventListener(new PlayerEventListener() {
            @Override
            public void onError(int code, String msg) {
                if (downstreamListener != null) downstreamListener.onError(code, msg);
                notifyError(code, msg, null);
            }

            @Override
            public void onCompletion() {
                if (downstreamListener != null) downstreamListener.onCompletion();
                notifyState(LivePlaybackState.ENDED);
            }

            @Override
            public void onInfo(int what, int extra) {
                if (downstreamListener != null) downstreamListener.onInfo(what, extra);
                if (what == MEDIA_INFO_BUFFERING_START) {
                    notifyState(LivePlaybackState.BUFFERING);
                } else if (what == MEDIA_INFO_BUFFERING_END || what == MEDIA_INFO_RENDERING_START) {
                    notifyState(LivePlaybackState.PLAYING);
                }
            }

            @Override
            public void onPrepared() {
                if (downstreamListener != null) downstreamListener.onPrepared();
                notifyState(LivePlaybackState.READY);
            }

            @Override
            public void onVideoSizeChanged(int width, int height) {
                if (downstreamListener != null) downstreamListener.onVideoSizeChanged(width, height);
            }
        });
    }

    @Override
    public void prepareAsync() {
        if (released) return;
        notifyState(LivePlaybackState.PREPARING);
        super.prepareAsync();
    }

    @Override
    public void start() {
        if (!released) super.start();
    }

    @Override
    public void pause() {
        if (!released) super.pause();
    }

    @Override
    public void stop() {
        if (!released) {
            super.stop();
            notifyState(LivePlaybackState.IDLE);
        }
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public void setVideoSurface(Surface surface) {
        if (!released) setSurface(surface);
    }

    @Override
    public void clearVideoSurface() {
        if (!released) setSurface(null);
    }

    @Override
    public void prepare() {
        prepareAsync();
    }

    @Override
    public void play() {
        start();
    }

    @Override
    public void release() {
        if (released) return;
        released = true;
        super.release();
        notifyState(LivePlaybackState.RELEASED);
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        if (!released) super.setDisplay(holder);
    }

    private void notifyState(LivePlaybackState state) {
        if (released && state != LivePlaybackState.RELEASED) return;
        LiveKernelListener listener = kernelListener;
        if (listener == null) return;
        try {
            listener.onStateChanged(sessionId, state);
        } catch (RuntimeException ignored) {
            // Client callbacks must not break the playback thread.
        }
    }

    private void notifyError(int code, String message, Throwable cause) {
        if (released) return;
        LiveKernelListener listener = kernelListener;
        if (listener == null) return;
        try {
            listener.onStateChanged(sessionId, LivePlaybackState.ERROR);
            listener.onError(sessionId, code, message, cause);
        } catch (RuntimeException ignored) {
            // Client callbacks must not break the playback thread.
        }
    }
}
