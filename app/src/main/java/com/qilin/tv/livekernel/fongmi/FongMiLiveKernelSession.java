package com.qilin.tv.livekernel.fongmi;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.TrafficStats;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.HawkUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.PlaybackCompatProfile;
import com.orhanobut.hawk.Hawk;
import com.qilin.tv.livekernel.api.LiveKernelListener;
import com.qilin.tv.livekernel.api.LiveKernelSession;
import com.qilin.tv.livekernel.api.LivePlaybackRequest;
import com.qilin.tv.livekernel.api.LivePlaybackState;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.Media3PlayerProvider;
import xyz.doikki.videoplayer.util.PlayerUtils;

/**
 * Independent live-only Media3 session.
 *
 * <p>This class owns ExoPlayer directly; it does not inherit EXOmPlayer or
 * Doikki's ExoMediaPlayer. MediaSource construction intentionally remains on
 * Qilin's existing helper so HLS extraction, request headers and warm-data
 * behavior are not changed by this player-boundary migration.</p>
 */
@UnstableApi
public final class FongMiLiveKernelSession extends AbstractPlayer
        implements LiveKernelSession, Media3PlayerProvider, Player.Listener {

    private final String sessionId = UUID.randomUUID().toString();
    private final Context appContext;
    private final ExoMediaSourceHelper mediaSourceHelper;
    private volatile boolean released;
    private volatile ExoPlayer player;
    private volatile MediaSource mediaSource;
    private volatile String sourceUrl;
    private volatile Map<String, String> sourceHeaders;
    private int retriedTimes;
    private volatile boolean preparing;
    private volatile boolean preferSoftwareDecoder;
    private volatile PlaybackParameters playbackParameters;
    private volatile LiveKernelListener kernelListener;

    public FongMiLiveKernelSession(Context context) {
        if (context == null) throw new IllegalArgumentException("context must not be null");
        appContext = context.getApplicationContext();
        mediaSourceHelper = ExoMediaSourceHelper.getInstance(appContext);
    }

    FongMiLiveKernelSession(Context context, LivePlaybackRequest request,
                            @Nullable LiveKernelListener listener) {
        this(context);
        if (request == null) throw new IllegalArgumentException("request must not be null");
        kernelListener = listener;
        initPlayer();
        Map<String, String> requestHeaders = new HashMap<>(request.getHeaders());
        if (request.getUserAgent() != null && !request.getUserAgent().trim().isEmpty()) {
            boolean hasUserAgent = false;
            for (String key : requestHeaders.keySet()) {
                if ("User-Agent".equalsIgnoreCase(key)) {
                    hasUserAgent = true;
                    break;
                }
            }
            if (!hasUserAgent) requestHeaders.put("User-Agent", request.getUserAgent());
        }
        setDataSource(request.getUrl(), requestHeaders);
    }

    public void setPreferSoftwareDecoder(boolean preferSoftwareDecoder) {
        if (player != null) {
            throw new IllegalStateException("decoder preference must be set before initPlayer");
        }
        this.preferSoftwareDecoder = preferSoftwareDecoder;
    }

    @Override
    public synchronized void initPlayer() {
        if (released || player != null) return;

        DefaultRenderersFactory renderersFactory = HawkUtils.createExoRendererActualValue(appContext);
        renderersFactory.setEnableDecoderFallback(true);
        renderersFactory.setExtensionRendererMode(preferSoftwareDecoder
                ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                : HawkUtils.getExoRendererModeActualValue());

        DefaultTrackSelector trackSelector = new DefaultTrackSelector(appContext);
        trackSelector.setParameters(trackSelector.getParameters().buildUpon()
                .setTunnelingEnabled(false).build());

        ExoPlayer created = new ExoPlayer.Builder(appContext)
                .setLoadControl(new DefaultLoadControl())
                .setRenderersFactory(renderersFactory)
                .setTrackSelector(trackSelector)
                .build();
        created.addListener(this);
        player = created;
        mediaSourceHelper.clearSocksProxy();
        created.setPlayWhenReady(true);
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        if (released) return;
        sourceUrl = path;
        sourceHeaders = headers == null ? null : new HashMap<>(headers);
        mediaSource = path == null || path.trim().isEmpty()
                ? null : mediaSourceHelper.getMediaSource(path, sourceHeaders);
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        // Live URL sessions do not accept asset descriptors.
    }

    @Override
    public void prepareAsync() {
        ExoPlayer current = player;
        MediaSource source = mediaSource;
        if (released || current == null || source == null) return;
        preparing = true;
        notifyState(LivePlaybackState.PREPARING);
        current.setMediaSource(source);
        PlaybackParameters parameters = playbackParameters;
        if (parameters != null) current.setPlaybackParameters(parameters);
        current.prepare();
    }

    @Override
    public void start() {
        ExoPlayer current = player;
        if (!released && current != null) current.setPlayWhenReady(true);
    }

    @Override
    public void pause() {
        ExoPlayer current = player;
        if (!released && current != null) current.setPlayWhenReady(false);
    }

    @Override
    public void stop() {
        ExoPlayer current = player;
        if (released || current == null) return;
        current.stop();
        current.clearMediaItems();
        preparing = false;
        notifyState(LivePlaybackState.IDLE);
    }

    @Override
    public void reset() {
        stop();
        mediaSource = null;
    }

    @Override
    public boolean isPlaying() {
        ExoPlayer current = player;
        return !released && current != null && current.isPlaying();
    }

    @Override
    public void seekTo(long time) {
        ExoPlayer current = player;
        if (!released && current != null) current.seekTo(time);
    }

    @Override
    public synchronized void release() {
        if (released) return;
        released = true;
        ExoPlayer current = player;
        player = null;
        if (current != null) {
            current.removeListener(this);
            current.clearVideoSurface();
            current.release();
        }
        mediaSource = null;
        sourceUrl = null;
        sourceHeaders = null;
        preparing = false;
        notifyState(LivePlaybackState.RELEASED);
    }

    @Override
    public long getCurrentPosition() {
        ExoPlayer current = player;
        return released || current == null ? 0 : current.getCurrentPosition();
    }

    @Override
    public long getDuration() {
        ExoPlayer current = player;
        if (released || current == null) return 0;
        long duration = current.getDuration();
        return duration < 0 ? 0 : duration;
    }

    @Override
    public int getBufferedPercentage() {
        ExoPlayer current = player;
        return released || current == null ? 0 : current.getBufferedPercentage();
    }

    @Override
    public void setSurface(Surface surface) {
        ExoPlayer current = player;
        if (!released && current != null) current.setVideoSurface(surface);
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        ExoPlayer current = player;
        if (released || current == null) return;
        if (holder == null) current.clearVideoSurface();
        else current.setVideoSurfaceHolder(holder);
    }

    @Override
    public void setVolume(float left, float right) {
        ExoPlayer current = player;
        if (!released && current != null) current.setVolume((left + right) / 2f);
    }

    @Override
    public void setLooping(boolean looping) {
        ExoPlayer current = player;
        if (!released && current != null) {
            current.setRepeatMode(looping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
        }
    }

    @Override
    public void setOptions() {
        start();
    }

    @Override
    public void setSpeed(float speed) {
        PlaybackParameters parameters = new PlaybackParameters(speed);
        playbackParameters = parameters;
        ExoPlayer current = player;
        if (!released && current != null) current.setPlaybackParameters(parameters);
    }

    @Override
    public float getSpeed() {
        PlaybackParameters parameters = playbackParameters;
        return parameters == null ? 1f : parameters.speed;
    }

    @Override
    public long getTcpSpeed() {
        if (released || TrafficStats.getUidRxBytes(
                App.getInstance().getApplicationInfo().uid) == TrafficStats.UNSUPPORTED) return 0;
        return PlayerUtils.getNetSpeed(appContext);
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public void setVideoSurface(Surface surface) {
        setSurface(surface);
    }

    @Override
    public void clearVideoSurface() {
        setSurface(null);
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
    public Player getMedia3Player() {
        return player;
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        if (released) return;
        if (state == Player.STATE_BUFFERING) {
            notifyInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
        } else if (state == Player.STATE_READY) {
            if (preparing) {
                preparing = false;
                notifyState(LivePlaybackState.READY);
                if (mPlayerEventListener != null) mPlayerEventListener.onPrepared();
                notifyInfo(MEDIA_INFO_RENDERING_START, 0);
            } else {
                notifyInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
            }
        } else if (state == Player.STATE_ENDED) {
            if (mPlayerEventListener != null) mPlayerEventListener.onCompletion();
            notifyState(LivePlaybackState.ENDED);
        }
    }

    @Override
    public void onRenderedFirstFrame() {
        if (!released) notifyInfo(MEDIA_INFO_RENDERING_START, 0);
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize size) {
        if (!released && mPlayerEventListener != null) {
            mPlayerEventListener.onVideoSizeChanged(size.width, size.height);
        }
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        if (released) return;
        String message = error.getMessage() == null
                ? error.getClass().getSimpleName() : error.getMessage();

        // Preserve the existing live EXO compatibility gate and configured SOCKS retry path.
        if (!PlaybackCompatProfile.isCompatibilityError(error.errorCode, message)) {
            String proxyServer = Hawk.get(HawkConfig.PROXY_SERVER, "");
            if (proxyServer == null || proxyServer.isEmpty()) {
                if (retriedTimes == 0) {
                    retriedTimes++;
                    retryCurrentSource();
                    return;
                }
            } else {
                String[] servers = proxyServer.split("\\s+|,|;|，");
                if (retriedTimes < servers.length) {
                    String[] endpoint = servers[retriedTimes].split(":");
                    if (endpoint.length == 2) {
                        try {
                            mediaSourceHelper.setSocksProxy(endpoint[0], Integer.parseInt(endpoint[1]));
                            retriedTimes++;
                            retryCurrentSource();
                            return;
                        } catch (RuntimeException ignored) {
                            // Fall through to the original playback error.
                        }
                    }
                }
            }
        }
        notifyError(error.errorCode, message, error);
    }

    private void retryCurrentSource() {
        if (released || player == null || sourceUrl == null) return;
        try {
            mediaSource = mediaSourceHelper.getMediaSource(sourceUrl, sourceHeaders);
            prepareAsync();
            start();
        } catch (RuntimeException error) {
            notifyError(PlaybackException.ERROR_CODE_UNSPECIFIED,
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(),
                    error);
        }
    }

    private void notifyError(int code, String message, Throwable cause) {
        if (mPlayerEventListener != null) mPlayerEventListener.onError(code, message);
        LiveKernelListener listener = kernelListener;
        if (listener != null) {
            try {
                listener.onStateChanged(sessionId, LivePlaybackState.ERROR);
                listener.onError(sessionId, code, message, cause);
            } catch (RuntimeException ignored) {
                // External callbacks must not break the playback looper.
            }
        }
    }

    private void notifyInfo(int what, int extra) {
        if (released) return;
        if (what == MEDIA_INFO_BUFFERING_START) notifyState(LivePlaybackState.BUFFERING);
        else if (what == MEDIA_INFO_BUFFERING_END || what == MEDIA_INFO_RENDERING_START) {
            notifyState(LivePlaybackState.PLAYING);
        }
        if (mPlayerEventListener != null) mPlayerEventListener.onInfo(what, extra);
    }

    private void notifyState(LivePlaybackState state) {
        LiveKernelListener listener = kernelListener;
        if (listener == null || (released && state != LivePlaybackState.RELEASED)) return;
        try {
            listener.onStateChanged(sessionId, state);
        } catch (RuntimeException ignored) {
            // External callbacks must not break the playback looper.
        }
    }
}
