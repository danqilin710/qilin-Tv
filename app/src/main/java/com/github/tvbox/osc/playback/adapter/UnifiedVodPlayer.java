package com.github.tvbox.osc.playback.adapter;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import com.github.tvbox.osc.player.EXOmPlayer;
import com.github.tvbox.osc.player.TrackInfo;
import com.github.tvbox.osc.player.TrackInfoBean;
import com.github.tvbox.osc.util.HawkUtils;
import com.github.tvbox.osc.util.PlaybackPerfLog;
import com.github.tvbox.osc.util.PlayerHelper;
import com.qilin.playback.engine.media3.VodPlaybackHandoff;
import com.qilin.playback.engine.media3.VodPlaybackLifecycleListener;
import com.qilin.playback.engine.vod.VodRepresentationIdentity;
import com.qilin.playback.engine.vod.VodRequest;

import java9.util.concurrent.CompletionStage;
import java.util.Locale;
import java.lang.reflect.Constructor;
import java.util.Map;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.AndroidMediaPlayer;
import com.github.tvbox.osc.player.IjkmPlayer;
import xyz.doikki.videoplayer.player.PlayerFactory;

/**
 * VOD playback boundary.
 *
 * The Qilin Engine owns supported progressive sessions. The configured legacy
 * player is created only for formats outside the Engine's current capability,
 * or when the Engine's extractor explicitly rejects an unknown progressive URL.
 *
 * Extending EXOmPlayer deliberately preserves the existing host's track-selection,
 * first-frame diagnostics and decoder-compatibility hooks while the Engine owns media IO.
 */
public final class UnifiedVodPlayer extends EXOmPlayer
        implements Player.Listener, AbstractPlayer.PlayerEventListener {
    private final PlayerFactory<? extends AbstractPlayer> legacyFactory;
    private final boolean preferSoftwareDecoder;
    private final boolean allowEngine;

    private ExoPlayer enginePlayer;
    private DefaultTrackSelector engineTrackSelector;
    private AbstractPlayer legacyPlayer;
    private String path;
    private Map<String, String> headers;
    private Surface surface;
    private SurfaceHolder surfaceHolder;
    private float volume = 1.0f;
    private float speed = 1.0f;
    private boolean looping;
    private boolean playWhenReady = true;
    private boolean prepared;
    private boolean renderingStarted;
    private long handoffPositionMs;
    private Object androidMediaDataSource;
    private final Handler mainHandler;
    private volatile CompletionStage<VodPlaybackHandoff> pendingEngineHandoff;
    private volatile boolean handoffInProgress;
    private volatile boolean released;
    private volatile long playbackGeneration;

    public UnifiedVodPlayer(
            Context context,
            PlayerFactory<? extends AbstractPlayer> legacyFactory,
            boolean preferSoftwareDecoder,
            boolean allowEngine) {
        super(context);
        this.legacyFactory = legacyFactory;
        this.preferSoftwareDecoder = preferSoftwareDecoder;
        this.allowEngine = allowEngine;
        this.mainHandler = new Handler(Looper.getMainLooper());
        // Engine errors are handed to PlayFragment; do not run the old Exo direct/proxy
        // retry loop around the new Engine session.
        setInternalRetryEnabled(false);
    }

    @Override public void initPlayer() {
        // BaseVideoView attaches its RenderView before it calls setDataSource().
        // Keep this stage lazy so the final URL determines the playback owner.
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        this.path = path;
        this.headers = headers;
        prepared = false;
        renderingStarted = false;
        handoffPositionMs = 0L;
        released = false;
        playbackGeneration++;
        pendingEngineHandoff = null;
        handoffInProgress = false;
        final long generation = playbackGeneration;
        final boolean engineCandidate = isEngineCandidate(path);
        final String routeReason = getEngineRouteReason(path, allowEngine, engineCandidate);
        String legacyReason = routeReason;
        Uri requestUri = path == null ? Uri.EMPTY : Uri.parse(path);
        PlaybackPerfLog.event("vod_route_decision",
                "allowEngine=" + allowEngine
                        + " candidate=" + engineCandidate
                        + " reason=" + routeReason
                        + " scheme=" + String.valueOf(requestUri.getScheme())
                        + " adaptive=" + isAdaptiveUrl(path)
                        + " inferredType=" + Util.inferContentType(requestUri));

        if (allowEngine && engineCandidate) {
            try {
                VodRequest request = VodEngineRuntime.createRequest(mAppContext, path, headers);
                if (request == null) {
                    legacyReason = "engine_request_null";
                    PlaybackPerfLog.event("vod_engine_unavailable", "reason=engine_request_null");
                } else {
                    VodPlaybackLifecycleListener lifecycleListener = completion -> {
                        if (generation == playbackGeneration && !released) {
                            pendingEngineHandoff = completion;
                        }
                    };
                    MediaSource.Factory mediaSourceFactory =
                            VodEngineRuntime.createMediaSourceFactory(
                                    mAppContext, request, lifecycleListener);
                    if (mediaSourceFactory == null) {
                        legacyReason = "engine_media_source_factory_null";
                        PlaybackPerfLog.event("vod_engine_unavailable",
                                "reason=media_source_factory_null");
                    } else {
                        createEnginePlayer(mediaSourceFactory);
                        enginePlayer.setMediaItem(MediaItem.fromUri(requestUri));
                        PlaybackPerfLog.event("vod_owner", "owner=qilin_engine capability=progressive");
                        return;
                    }
                }
            } catch (RuntimeException | LinkageError unavailable) {
                legacyReason = "engine_init_" + unavailable.getClass().getSimpleName();
                PlaybackPerfLog.event("vod_engine_unavailable",
                        "reason=" + unavailable.getClass().getSimpleName());
                releaseEngineBackend();
                super.release();
            }
        }

        createLegacyPlayer(false);
        setLegacyDataSource(path, headers);
        PlaybackPerfLog.event("vod_owner", "owner=legacy reason=" + legacyReason);
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        createLegacyPlayer(false);
        legacyPlayer.setDataSource(fd);
    }

    private static String getEngineRouteReason(String value, boolean engineAllowed,
                                               boolean candidate) {
        if (!engineAllowed) return "host_disabled_engine";
        if (value == null || value.trim().isEmpty()) return "empty_url";
        Uri uri = Uri.parse(value);
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return "unsupported_scheme";
        }
        if (isAdaptiveUrl(value)) return "adaptive_format_legacy";
        if (Util.inferContentType(uri) != C.CONTENT_TYPE_OTHER) {
            return "non_progressive_content_type";
        }
        return candidate ? "progressive_candidate" : "candidate_rejected";
    }

    static boolean isEngineCandidate(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        Uri uri = Uri.parse(value);
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        // Engine's current MediaSource.Factory advertises progressive (OTHER) only.
        // Adaptive manifests are routed to the legacy Exo path and its shared buffer.
        return !isAdaptiveUrl(value) && Util.inferContentType(uri) == C.CONTENT_TYPE_OTHER;
    }

    private boolean isHttpUrl(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        String scheme = Uri.parse(value).getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    static boolean isAdaptiveUrl(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        // Match the legacy source helper's manifest heuristic, including the local
        // /m3u8?id=... playlist proxy used by the host's purification path.
        String lowerValue = value.toLowerCase(Locale.ROOT);
        if (lowerValue.contains("m3u8") || lowerValue.contains(".mpd")) return true;
        Uri uri = Uri.parse(value);
        String type = uri.getQueryParameter("type");
        if (type != null) {
            String normalized = type.trim().toLowerCase(Locale.ROOT);
            if ("mpd".equals(normalized) || "dash".equals(normalized)
                    || "m3u8".equals(normalized) || "hls".equals(normalized)) return true;
        }
        int contentType = Util.inferContentType(uri);
        return contentType == C.CONTENT_TYPE_HLS
                || contentType == C.CONTENT_TYPE_DASH
                || contentType == C.CONTENT_TYPE_SS;
    }

    private void createEnginePlayer(MediaSource.Factory sourceFactory) {
        DefaultRenderersFactory engineRenderersFactory =
                HawkUtils.createExoRendererActualValue(mAppContext);
        engineRenderersFactory.setEnableDecoderFallback(true);
        int extensionMode = preferSoftwareDecoder
                ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                : HawkUtils.getExoRendererModeActualValue();
        engineRenderersFactory.setExtensionRendererMode(extensionMode);

        engineTrackSelector = new DefaultTrackSelector(mAppContext);
        engineTrackSelector.setParameters(engineTrackSelector.getParameters().buildUpon()
                .setPreferredTextLanguage(Locale.getDefault().getISO3Language())
                .setTunnelingEnabled(false));

        LoadControl engineLoadControl = new DefaultLoadControl.Builder().setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                1000,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS).build();

        mMediaPlayer = new ExoPlayer.Builder(mAppContext)
                .setLoadControl(engineLoadControl)
                .setRenderersFactory(engineRenderersFactory)
                .setTrackSelector(engineTrackSelector)
                .setMediaSourceFactory(sourceFactory)
                .build();
        enginePlayer = mMediaPlayer;
        enginePlayer.addListener(this);
        enginePlayer.setVolume(volume);
        enginePlayer.setRepeatMode(looping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
        enginePlayer.setPlaybackParameters(new PlaybackParameters(speed));
        enginePlayer.setPlayWhenReady(playWhenReady);
        attachEngineSurface();
    }

    private void createLegacyPlayer(boolean forceExo) {
        if (legacyPlayer != null) return;
        AbstractPlayer candidate = legacyFactory.createPlayer(mAppContext);
        boolean networkSource = isHttpUrl(path);
        boolean mustUseSharedExo = networkSource && (forceExo
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || isAdaptiveUrl(path));
        if (mustUseSharedExo && (candidate instanceof AndroidMediaPlayer
                || candidate instanceof IjkmPlayer)) {
            // Factory candidates are not initialized yet; discard without release.
            EXOmPlayer exo = new EXOmPlayer(mAppContext);
            exo.setFastStart(true);
            exo.setPreferSoftwareDecoder(preferSoftwareDecoder);
            candidate = exo;
            PlaybackPerfLog.event("vod_legacy_route", "owner=exo reason=shared_buffer_required");
        }
        legacyPlayer = candidate;
        if (legacyPlayer instanceof EXOmPlayer) {
            // Keep the configured proxy fallback, but let the host own same-URL retries.
            ((EXOmPlayer) legacyPlayer).setInternalDirectRetryEnabled(false);
        }
        configureLegacyPlayer();
    }

    private void configureLegacyPlayer() {
        legacyPlayer.setPlayerEventListener(this);
        legacyPlayer.initPlayer();
        legacyPlayer.setLooping(looping);
        legacyPlayer.setVolume(volume, volume);
        legacyPlayer.setSpeed(speed);
        legacyPlayer.setOptions();
        if (!playWhenReady && legacyPlayer instanceof EXOmPlayer) {
            // Exo can safely retain the paused state before prepare completes.
            legacyPlayer.pause();
        }
        if (surfaceHolder != null) legacyPlayer.setDisplay(surfaceHolder);
        else if (surface != null) legacyPlayer.setSurface(surface);
    }

    private void replaceLegacyPlayerWithExo() {
        if (legacyPlayer != null) {
            legacyPlayer.setPlayerEventListener(null);
            legacyPlayer.release();
        }
        closeAndroidMediaDataSource();
        EXOmPlayer exo = new EXOmPlayer(mAppContext);
        exo.setFastStart(true);
        exo.setPreferSoftwareDecoder(preferSoftwareDecoder);
        exo.setInternalDirectRetryEnabled(false);
        legacyPlayer = exo;
        configureLegacyPlayer();
    }

    private void setLegacyDataSource(String sourceUrl, Map<String, String> requestHeaders) {
        if (legacyPlayer instanceof AndroidMediaPlayer && isHttpUrl(sourceUrl)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isAdaptiveUrl(sourceUrl)) {
                try {
                    androidMediaDataSource = createSharedBufferMediaDataSource(sourceUrl, requestHeaders);
                    ((AndroidMediaPlayer) legacyPlayer).setMediaDataSource(androidMediaDataSource);
                    PlaybackPerfLog.event("vod_legacy_buffer", "owner=android mode=shared_buffer");
                    return;
                } catch (Exception unavailable) {
                    PlaybackPerfLog.event("vod_legacy_buffer_fallback",
                            "reason=" + unavailable.getClass().getSimpleName());
                    replaceLegacyPlayerWithExo();
                }
            }
        }
        legacyPlayer.setDataSource(sourceUrl, requestHeaders);
    }

    private Object createSharedBufferMediaDataSource(
            String sourceUrl, Map<String, String> requestHeaders) throws Exception {
        Class<?> type = Class.forName(
                "com.github.tvbox.osc.playback.adapter.SharedBufferMediaDataSource");
        Constructor<?> constructor = type.getConstructor(Context.class, String.class, Map.class);
        return constructor.newInstance(mAppContext, sourceUrl, requestHeaders);
    }

    private void closeAndroidMediaDataSource() {
        Object source = androidMediaDataSource;
        androidMediaDataSource = null;
        if (source == null) return;
        try {
            source.getClass().getMethod("close").invoke(source);
        } catch (Exception ignored) {
        }
    }

    private void attachEngineSurface() {
        if (enginePlayer == null) return;
        if (surfaceHolder != null) enginePlayer.setVideoSurfaceHolder(surfaceHolder);
        else enginePlayer.setVideoSurface(surface);
    }

    @Override public void start() {
        playWhenReady = true;
        if (enginePlayer != null) enginePlayer.setPlayWhenReady(true);
        else if (legacyPlayer != null) legacyPlayer.start();
    }

    @Override public void pause() {
        playWhenReady = false;
        if (enginePlayer != null) enginePlayer.setPlayWhenReady(false);
        else if (legacyPlayer != null) legacyPlayer.pause();
    }

    @Override public void stop() {
        if (enginePlayer != null) enginePlayer.stop();
        else if (legacyPlayer != null) legacyPlayer.stop();
    }

    @Override public void prepareAsync() {
        if (enginePlayer != null) {
            try {
                enginePlayer.prepare();
            } catch (RuntimeException | LinkageError failure) {
                PlaybackPerfLog.event("vod_engine_prepare_fallback",
                        "reason=" + failure.getClass().getSimpleName());
                handoffToLegacy();
            }
        } else if (legacyPlayer != null) {
            legacyPlayer.prepareAsync();
        }
    }

    @Override public void reset() {
        prepared = false;
        playbackGeneration++;
        pendingEngineHandoff = null;
        handoffInProgress = false;
        if (enginePlayer != null) {
            enginePlayer.stop();
            enginePlayer.clearMediaItems();
        } else if (legacyPlayer != null) {
            legacyPlayer.reset();
            closeAndroidMediaDataSource();
        }
    }

    /** True while the Engine owns the active progressive playback session. */
    public boolean isEngineActive() {
        return enginePlayer != null;
    }

    /** True when a legacy Android MediaPlayer owns the active compatibility session. */
    public boolean isLegacySystemActive() {
        return legacyPlayer instanceof AndroidMediaPlayer;
    }

    /** True when a legacy ExoPlayer owns the active compatibility session. */
    public boolean isLegacyExoActive() {
        return legacyPlayer instanceof EXOmPlayer;
    }

    @Override public boolean isPlaying() {
        return enginePlayer != null ? enginePlayer.isPlaying()
                : legacyPlayer != null && legacyPlayer.isPlaying();
    }

    @Override public void seekTo(long time) {
        if (enginePlayer != null) enginePlayer.seekTo(Math.max(0L, time));
        else if (legacyPlayer != null) legacyPlayer.seekTo(time);
    }

    private void releaseEngineBackend() {
        ExoPlayer player = enginePlayer != null ? enginePlayer : mMediaPlayer;
        enginePlayer = null;
        if (player != null) {
            try {
                player.removeListener(this);
            } catch (RuntimeException ignored) {
            }
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
        }
        mMediaPlayer = null;
        engineTrackSelector = null;
        prepared = false;
    }

    @Override public void release() {
        released = true;
        playbackGeneration++;
        pendingEngineHandoff = null;
        handoffInProgress = false;
        releaseEngineBackend();
        super.release();
        if (legacyPlayer != null) {
            legacyPlayer.setPlayerEventListener(null);
            legacyPlayer.release();
            legacyPlayer = null;
        }
        closeAndroidMediaDataSource();
        mMediaPlayer = null;
        prepared = false;
        handoffPositionMs = 0L;
        surface = null;
        surfaceHolder = null;
    }

    @Override public long getCurrentPosition() {
        if (enginePlayer != null) return Math.max(0L, enginePlayer.getCurrentPosition());
        return legacyPlayer == null ? 0L : Math.max(0L, legacyPlayer.getCurrentPosition());
    }

    @Override public long getDuration() {
        long duration = enginePlayer != null ? enginePlayer.getDuration()
                : legacyPlayer == null ? 0L : legacyPlayer.getDuration();
        return duration == C.TIME_UNSET ? 0L : Math.max(0L, duration);
    }

    @Override public int getBufferedPercentage() {
        return enginePlayer != null ? enginePlayer.getBufferedPercentage()
                : legacyPlayer == null ? 0 : legacyPlayer.getBufferedPercentage();
    }

    @Override public void setSurface(Surface surface) {
        this.surface = surface;
        this.surfaceHolder = null;
        if (enginePlayer != null) enginePlayer.setVideoSurface(surface);
        else if (legacyPlayer != null) legacyPlayer.setSurface(surface);
    }

    @Override public void setDisplay(SurfaceHolder holder) {
        this.surfaceHolder = holder;
        this.surface = holder == null ? null : holder.getSurface();
        if (enginePlayer != null) enginePlayer.setVideoSurfaceHolder(holder);
        else if (legacyPlayer != null) legacyPlayer.setDisplay(holder);
    }

    @Override public void setVolume(float left, float right) {
        volume = (left + right) / 2.0f;
        if (enginePlayer != null) enginePlayer.setVolume(volume);
        else if (legacyPlayer != null) legacyPlayer.setVolume(left, right);
    }

    @Override public void setLooping(boolean looping) {
        this.looping = looping;
        if (enginePlayer != null) {
            enginePlayer.setRepeatMode(looping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
        } else if (legacyPlayer != null) {
            legacyPlayer.setLooping(looping);
        }
    }

    @Override public void setOptions() {
        playWhenReady = true;
        if (enginePlayer != null) enginePlayer.setPlayWhenReady(true);
        else if (legacyPlayer != null) legacyPlayer.setOptions();
    }

    @Override public void setSpeed(float speed) {
        this.speed = speed > 0.0f ? speed : 1.0f;
        if (enginePlayer != null) enginePlayer.setPlaybackParameters(new PlaybackParameters(this.speed));
        else if (legacyPlayer != null) legacyPlayer.setSpeed(this.speed);
    }

    @Override public float getSpeed() {
        return enginePlayer != null ? enginePlayer.getPlaybackParameters().speed
                : legacyPlayer == null ? speed : legacyPlayer.getSpeed();
    }

    @Override public long getTcpSpeed() {
        return legacyPlayer != null ? legacyPlayer.getTcpSpeed() : super.getTcpSpeed();
    }

    @Override public DefaultTrackSelector getTrackSelector() {
        if (enginePlayer != null) return engineTrackSelector;
        if (legacyPlayer instanceof EXOmPlayer) {
            return ((EXOmPlayer) legacyPlayer).getTrackSelector();
        }
        return null;
    }

    @Override public TrackInfo getTrackInfo() {
        if (enginePlayer != null) return super.getTrackInfo();
        if (legacyPlayer instanceof EXOmPlayer) return ((EXOmPlayer) legacyPlayer).getTrackInfo();
        if (legacyPlayer instanceof AndroidMediaPlayer) {
            TrackInfo sourceInfo = ((AndroidMediaPlayer) legacyPlayer).getTrackInfo();
            if (sourceInfo == null) return null;
            // Android's timed-text callback is not wired to the Exo subtitle view.
            // Expose audio tracks only; external subtitle rendering remains unchanged.
            TrackInfo audioOnly = new TrackInfo();
            for (TrackInfoBean track : sourceInfo.getAudio()) audioOnly.addAudio(track);
            return audioOnly;
        }
        return null;
    }

    @Override public void selectExoTrack(TrackInfoBean track) {
        if (enginePlayer != null) super.selectExoTrack(track);
        else if (legacyPlayer instanceof EXOmPlayer) ((EXOmPlayer) legacyPlayer).selectExoTrack(track);
        else if (legacyPlayer instanceof AndroidMediaPlayer && track != null) {
            ((AndroidMediaPlayer) legacyPlayer).setTrack(track.trackId);
        }
    }

    @Override public void setOnTimedTextListener(Player.Listener listener) {
        if (enginePlayer != null) enginePlayer.addListener(listener);
        else if (legacyPlayer instanceof EXOmPlayer) {
            ((EXOmPlayer) legacyPlayer).setOnTimedTextListener(listener);
        }
    }

    @Override public boolean hasVideoTrack() {
        if (enginePlayer != null) return super.hasVideoTrack();
        if (legacyPlayer instanceof EXOmPlayer) return ((EXOmPlayer) legacyPlayer).hasVideoTrack();
        // Android MediaPlayer does not expose a video-track query through this adapter.
        return legacyPlayer instanceof AndroidMediaPlayer || legacyPlayer instanceof IjkmPlayer;
    }

    @Override public boolean isVideoFrameRendered() {
        if (enginePlayer != null) return renderingStarted;
        if (legacyPlayer instanceof EXOmPlayer) return ((EXOmPlayer) legacyPlayer).isVideoFrameRendered();
        // The system player has no Exo first-frame callback; advancing playback is
        // the available signal and prevents the host's black-screen watchdog misfiring.
        return (legacyPlayer instanceof AndroidMediaPlayer || legacyPlayer instanceof IjkmPlayer)
                && legacyPlayer.isPlaying() && legacyPlayer.getCurrentPosition() > 0L;
    }

    @Override public int getLastErrorCode() {
        if (legacyPlayer instanceof EXOmPlayer) return ((EXOmPlayer) legacyPlayer).getLastErrorCode();
        return super.getLastErrorCode();
    }

    @Override public String getLastErrorMessage() {
        if (legacyPlayer instanceof EXOmPlayer) return ((EXOmPlayer) legacyPlayer).getLastErrorMessage();
        return super.getLastErrorMessage();
    }

    @Override
    public void onTracksChanged(Tracks tracks) {
        if (enginePlayer != null) super.onTracksChanged(tracks);
    }

    @Override
    public void onRenderedFirstFrame() {
        if (enginePlayer != null) {
            super.onRenderedFirstFrame();
            notifyEngineRenderingStarted();
            PlaybackPerfLog.event("vod_real_first_frame",
                    "positionMs=" + getCurrentPosition()
                            + " videoTrack=" + hasVideoTrack());
        }
    }

    private void notifyEngineRenderingStarted() {
        if (renderingStarted || enginePlayer == null) return;
        renderingStarted = true;
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onInfo(MEDIA_INFO_RENDERING_START, 0);
        }
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        if (enginePlayer == null) return;
        String stateName;
        switch (state) {
            case Player.STATE_IDLE: stateName = "IDLE"; break;
            case Player.STATE_BUFFERING: stateName = "BUFFERING"; break;
            case Player.STATE_READY: stateName = "READY"; break;
            case Player.STATE_ENDED: stateName = "ENDED"; break;
            default: stateName = "UNKNOWN"; break;
        }
        PlaybackPerfLog.event("exo_state",
                "state=" + stateName
                        + " positionMs=" + getCurrentPosition()
                        + " durationMs=" + getDuration()
                        + " bufferedPercent=" + getBufferedPercentage()
                        + " playWhenReady=" + enginePlayer.getPlayWhenReady()
                        + " listenerPresent=" + (mPlayerEventListener != null)
                        + " videoTrack=" + hasVideoTrack()
                        + " firstFrame=" + isVideoFrameRendered());
        if (mPlayerEventListener == null) return;
        switch (state) {
            case Player.STATE_BUFFERING:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
                break;
            case Player.STATE_READY:
                if (!prepared) {
                    prepared = true;
                    mPlayerEventListener.onPrepared();
                    // READY means the media is prepared, not that a video frame reached
                    // the output surface. Wait for onRenderedFirstFrame() for video.
                    // Audio-only sources have no video-frame callback, so READY is enough.
                    if (!hasVideoTrack()) notifyEngineRenderingStarted();
                } else {
                    mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
                }
                break;
            case Player.STATE_ENDED:
                mPlayerEventListener.onCompletion();
                break;
            default:
                break;
        }
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        PlaybackPerfLog.event("vod_adapter_error",
                "owner=" + (enginePlayer != null ? "engine" : legacyPlayer != null ? "legacy" : "none")
                        + " code=" + error.errorCode
                        + " positionMs=" + getCurrentPosition()
                        + " durationMs=" + getDuration()
                        + " cause=" + error.getClass().getSimpleName());
        if (enginePlayer != null && isUnsupportedProgressive(error)) {
            handoffToLegacy();
            return;
        }
        // Reuse the existing Exo error mapping so host compatibility downgrade logic
        // continues to see the same error codes and root-cause classification.
        super.onPlayerError(error);
    }

    private boolean isUnsupportedProgressive(PlaybackException error) {
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
                || error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
            return true;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && message.contains("No Media3 Extractor recognized")) return true;
            if (cause.getCause() == cause) break;
        }
        return false;
    }

    private void handoffToLegacy() {
        if (enginePlayer == null || legacyPlayer != null || handoffInProgress || released) return;
        handoffInProgress = true;
        final long generation = playbackGeneration;
        try {
            handoffPositionMs = Math.max(0L, enginePlayer.getCurrentPosition());
        } catch (RuntimeException ignored) {
            handoffPositionMs = 0L;
        }

        final CompletionStage<VodPlaybackHandoff> cleanupBarrier;
        try {
            cleanupBarrier = releaseEngineForHandoff();
        } catch (RuntimeException | LinkageError releaseFailure) {
            abortHandoff("engine_release_failed");
            return;
        }

        // No MediaPeriod means Engine never opened a read session; otherwise the
        // host waits for the Engine's actual Loader/DataSource cleanup barrier.
        if (cleanupBarrier == null) {
            startLegacyHandoff(generation, null);
            return;
        }
        cleanupBarrier.whenComplete((handoff, cleanupFailure) ->
                mainHandler.post(() -> {
                    if (released || generation != playbackGeneration) return;
                    if (cleanupFailure != null || handoff == null) {
                        abortHandoff("engine_cleanup_failed");
                        return;
                    }
                    startLegacyHandoff(generation, handoff.representationIdentity());
                }));
    }

    private CompletionStage<VodPlaybackHandoff> releaseEngineForHandoff() {
        ExoPlayer player = enginePlayer != null ? enginePlayer : mMediaPlayer;
        enginePlayer = null;
        if (player != null) {
            try {
                player.removeListener(this);
            } catch (RuntimeException ignored) {
            }
            // Unlike the ordinary teardown path, a release exception must fail closed:
            // the adapter cannot prove that a second reader may safely start.
            player.release();
        }
        mMediaPlayer = null;
        engineTrackSelector = null;
        prepared = false;
        super.release();
        return pendingEngineHandoff;
    }

    private void startLegacyHandoff(
            long generation, VodRepresentationIdentity representationIdentity) {
        if (released || generation != playbackGeneration || legacyPlayer != null) return;
        try {
            createLegacyPlayer(true);
            if (representationIdentity != null && legacyPlayer instanceof EXOmPlayer) {
                MediaSource source = ExoMediaSourceHelper.getInstance(mAppContext)
                        .createLegacyVodMediaSource(path, headers, representationIdentity);
                if (source == null) {
                    throw new IllegalStateException("Legacy shared-buffer MediaSource unavailable");
                }
                // Keep the legacy player's URL/header state for its existing error
                // mapping and retry diagnostics, then replace only the MediaSource.
                legacyPlayer.setDataSource(path, headers);
                ((EXOmPlayer) legacyPlayer).setMediaSource(source);
            } else {
                setLegacyDataSource(path, headers);
            }
            PlaybackPerfLog.event("vod_handoff",
                    "from=qilin_engine to=legacy positionMs=" + handoffPositionMs
                            + " identityTransferred=" + (representationIdentity != null));
            handoffInProgress = false;
            legacyPlayer.prepareAsync();
        } catch (RuntimeException | LinkageError failure) {
            abortHandoff("legacy_start_failed_" + failure.getClass().getSimpleName());
        }
    }

    private void abortHandoff(String reason) {
        handoffInProgress = false;
        PlaybackPerfLog.event("vod_handoff_abort", "reason=" + reason);
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onError(
                    PlaybackException.ERROR_CODE_UNSPECIFIED,
                    "Playback handoff stopped because cleanup could not be confirmed");
        }
    }

    @Override public void onPrepared() {
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onPrepared();
            // BaseVideoView applies its saved position in onPrepared(); for a runtime
            // handoff, the exact Engine position must win after that callback returns.
            if (handoffPositionMs > 0L && legacyPlayer != null) {
                long resume = handoffPositionMs;
                handoffPositionMs = 0L;
                legacyPlayer.seekTo(resume);
            }
            // Android MediaPlayer is only safe to pause after onPrepared; this also
            // covers Exo handoffs where playWhenReady changed during Engine buffering.
            if (!playWhenReady && legacyPlayer instanceof EXOmPlayer) {
                legacyPlayer.pause();
            }
        }
    }

    @Override public void onCompletion() {
        if (mPlayerEventListener != null) mPlayerEventListener.onCompletion();
    }

    @Override public void onInfo(int what, int extra) {
        if (mPlayerEventListener != null) mPlayerEventListener.onInfo(what, extra);
    }

    @Override public void onError(int code, String message) {
        if (mPlayerEventListener != null) mPlayerEventListener.onError(code, message);
    }

    @Override public void onVideoSizeChanged(int width, int height) {
        if (mPlayerEventListener != null) mPlayerEventListener.onVideoSizeChanged(width, height);
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize size) {
        if (enginePlayer != null) super.onVideoSizeChanged(size);
    }
}
