package com.github.tvbox.osc.playback.adapter;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Build;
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
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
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
import com.qilin.playback.engine.vod.VodRequest;

import java.util.Locale;
import java.lang.reflect.Constructor;
import java.util.Map;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.io.EOFException;
import java.util.concurrent.CancellationException;
import javax.net.ssl.SSLException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.AndroidMediaPlayer;
import com.github.tvbox.osc.player.IjkmPlayer;
import xyz.doikki.videoplayer.player.PlayerFactory;

/**
 * VOD playback boundary.
 *
 * The Qilin Engine owns progressive HTTP VOD. HLS, DASH and SmoothStreaming use
 * native Media3 MediaSources over the same host shared-buffer HTTP adapter, but
 * remain under this one Media3 player owner.
 *
 * Extending EXOmPlayer preserves the host's track-selection, first-frame diagnostics
 * and decoder-compatibility hooks without creating a second player for parser failures.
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
    private Object androidMediaDataSource;

    // The unified player is created lazily and does not pass through EXOmPlayer.initPlayer().
    // Attach its own load listener so the real DataSpec and deepest I/O cause are visible.
    private final AnalyticsListener engineLoadDiagnosticsListener = new AnalyticsListener() {
        @Override
        public void onLoadError(
                EventTime eventTime,
                LoadEventInfo loadEventInfo,
                MediaLoadData mediaLoadData,
                IOException error,
                boolean wasCanceled) {
            DataSpec spec = loadEventInfo == null ? null : loadEventInfo.dataSpec;
            StringBuilder detail = new StringBuilder()
                    .append("cancelled=").append(wasCanceled)
                    .append(" dataType=").append(mediaLoadData == null ? -1 : mediaLoadData.dataType)
                    .append(" bytesLoaded=").append(loadEventInfo == null ? -1 : loadEventInfo.bytesLoaded)
                    .append(" loadDurationMs=").append(loadEventInfo == null ? -1 : loadEventInfo.loadDurationMs);
            if (spec != null) {
                detail.append(" method=").append(spec.httpMethod)
                        .append(" position=").append(spec.position)
                        .append(" length=").append(spec.length)
                        .append(" uri_fp=").append(uriFingerprint(spec.uri == null ? "" : spec.uri.toString()));
            }
            detail.append(" causeTypes=").append(causeTypeChain(error))
                    .append(" failureReason=").append(failureReason(error))
                    .append(" messageFp=").append(messageFingerprint(error))
                    .append(" httpFailure=").append(httpFailureSummary(error));
            PlaybackPerfLog.event("vod_load_error", detail.toString());
        }
    };


    public UnifiedVodPlayer(
            Context context,
            PlayerFactory<? extends AbstractPlayer> legacyFactory,
            boolean preferSoftwareDecoder,
            boolean allowEngine) {
        super(context);
        this.legacyFactory = legacyFactory;
        this.preferSoftwareDecoder = preferSoftwareDecoder;
        this.allowEngine = allowEngine;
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
        final boolean adaptiveCandidate = isAdaptiveMedia3Candidate(path);
        final boolean engineCandidate = isEngineCandidate(path);
        final String routeReason = getEngineRouteReason(
                path, allowEngine, engineCandidate || adaptiveCandidate);
        String legacyReason = routeReason;
        Uri requestUri = path == null ? Uri.EMPTY : Uri.parse(path);
        PlaybackPerfLog.event("vod_route_decision",
                "allowEngine=" + allowEngine
                        + " candidate=" + (engineCandidate || adaptiveCandidate)
                        + " reason=" + routeReason
                        + " scheme=" + String.valueOf(requestUri.getScheme())
                        + " adaptive=" + isAdaptiveUrl(path)
                        + " inferredType=" + Util.inferContentType(requestUri));

        // Adaptive protocols are not yet part of the independent Engine AAR's
        // progressive MediaSource.Factory. Keep one Media3 player owner in QilinTV
        // and build their native MediaSources over the same shared-buffer HTTP adapter.
        if (allowEngine && adaptiveCandidate) {
            try {
                MediaSource adaptiveSource = ExoMediaSourceHelper.getInstance(mAppContext)
                        .getMediaSource(path, headers, false);
                if (adaptiveSource == null) {
                    throw new IllegalStateException("Media3 adaptive MediaSource unavailable");
                }
                createEnginePlayer(null);
                enginePlayer.setMediaSource(adaptiveSource);
                PlaybackPerfLog.event("vod_owner",
                        "owner=media3_unified capability=adaptive_shared_buffer");
                return;
            } catch (RuntimeException | LinkageError unavailable) {
                PlaybackPerfLog.event("vod_media3_adaptive_unavailable",
                        "reason=" + unavailable.getClass().getSimpleName());
                releaseEngineBackend();
                super.release();
                reportAdapterError("Media3 could not initialize this adaptive source");
                return;
            }
        }

        if (allowEngine && engineCandidate) {
            try {
                VodRequest request = VodEngineRuntime.createRequest(mAppContext, path, headers);
                if (request == null) {
                    legacyReason = "engine_request_null";
                    PlaybackPerfLog.event("vod_engine_unavailable", "reason=engine_request_null");
                } else {
                    MediaSource.Factory mediaSourceFactory =
                            VodEngineRuntime.createMediaSourceFactory(mAppContext, request);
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
        if (isAdaptiveMedia3Candidate(value)) return "adaptive_media3_shared_buffer_candidate";
        if (isAdaptiveUrl(value)) return "adaptive_format_not_supported_by_unified_media3";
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
        // Adaptive manifests use the unified Media3 player and host shared-buffer adapter.
        return !isAdaptiveUrl(value) && Util.inferContentType(uri) == C.CONTENT_TYPE_OTHER;
    }

    static boolean isAdaptiveMedia3Candidate(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        Uri uri = Uri.parse(value);
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        // HLS, DASH and SmoothStreaming are provided by the app's pinned Media3
        // modules and all HTTP reads are routed through the shared-buffer factory.
        return isAdaptiveUrl(value);
    }

    private boolean isHttpUrl(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        String scheme = Uri.parse(value).getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    static boolean isAdaptiveUrl(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        // Match the host's manifest heuristic, including the local /m3u8?id=...
        // playlist proxy used by the host's purification path.
        String lowerValue = value.toLowerCase(Locale.ROOT);
        if (lowerValue.contains("m3u8") || lowerValue.contains(".mpd")
                || lowerValue.contains(".ism/manifest")
                || lowerValue.contains(".isml/manifest")) return true;
        Uri uri = Uri.parse(value);
        String type = uri.getQueryParameter("type");
        if (type != null) {
            String normalized = type.trim().toLowerCase(Locale.ROOT);
            if ("mpd".equals(normalized) || "dash".equals(normalized)
                    || "m3u8".equals(normalized) || "hls".equals(normalized)
                    || "ss".equals(normalized) || "smoothstreaming".equals(normalized)) return true;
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

        ExoPlayer.Builder builder = new ExoPlayer.Builder(mAppContext)
                .setLoadControl(engineLoadControl)
                .setRenderersFactory(engineRenderersFactory)
                .setTrackSelector(engineTrackSelector);
        if (sourceFactory != null) {
            builder.setMediaSourceFactory(sourceFactory);
        }
        mMediaPlayer = builder.build();
        enginePlayer = mMediaPlayer;
        enginePlayer.addListener(this);
        enginePlayer.addAnalyticsListener(engineLoadDiagnosticsListener);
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
                PlaybackPerfLog.event("vod_media3_prepare_failure",
                        "reason=" + failure.getClass().getSimpleName());
                reportAdapterError("Media3 could not prepare this source");
            }
        } else if (legacyPlayer != null) {
            legacyPlayer.prepareAsync();
        }
    }

    private void reportAdapterError(String message) {
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onError(
                    PlaybackException.ERROR_CODE_UNSPECIFIED, message);
        }
    }

    @Override public void reset() {
        prepared = false;
        if (enginePlayer != null) {
            enginePlayer.stop();
            enginePlayer.clearMediaItems();
        } else if (legacyPlayer != null) {
            legacyPlayer.reset();
            closeAndroidMediaDataSource();
        }
    }

    /** True while the unified Media3 player owns the active VOD session. */
    public boolean isUnifiedMedia3Active() {
        return enginePlayer != null;
    }

    /** Compatibility alias for existing host callers. */
    public boolean isEngineActive() {
        return isUnifiedMedia3Active();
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
                player.removeAnalyticsListener(engineLoadDiagnosticsListener);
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
    public void onIsPlayingChanged(boolean isPlaying) {
        if (enginePlayer != null) {
            PlaybackPerfLog.event("vod_is_playing",
                    "isPlaying=" + isPlaying
                            + " positionMs=" + getCurrentPosition()
                            + " playbackState=" + enginePlayer.getPlaybackState()
                            + " playWhenReady=" + enginePlayer.getPlayWhenReady());
        }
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


    /** Classifies transport failures without writing exception messages or signed URLs to logs. */
    private static String failureReason(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 10) {
            if (current instanceof SocketTimeoutException) return "socket_timeout";
            if (current instanceof UnknownHostException) return "dns_failure";
            if (current instanceof ConnectException) return "connect_failure";
            if (current instanceof SSLException) return "tls_failure";
            if (current instanceof InterruptedIOException) return "interrupted_or_timeout";
            if (current instanceof SocketException) return "socket_failure";
            if (current instanceof EOFException) return "premature_eof";
            if (current instanceof CancellationException) return "load_cancelled";
            String message = current.getMessage();
            if ("DataSource closed while opening".equals(message)
                    || (message != null && message.contains("buffer producer cancelled before response metadata"))) {
                return "load_cancelled";
            }
            if ("Blocked adult media host".equals(message)) return "blocked_host";
            if (message != null && message.startsWith("unexpected upstream HTTP status ")) {
                return "upstream_http_status";
            }
            if (message != null && message.contains("producer registry is full")) {
                return "producer_registry_full";
            }
            if (message != null && message.contains("repository entry limit")) {
                return "buffer_repository_capacity";
            }
            if (message != null && message.toLowerCase(Locale.ROOT).contains("buffer")) {
                return "buffer_io_failure";
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return error == null ? "none" : error.getClass().getSimpleName();
    }

    /** A one-way digest permits grouping identical failures without persisting their messages. */
    private static String messageFingerprint(Throwable error) {
        Throwable root = error;
        int depth = 0;
        while (root != null && root.getCause() != null && root.getCause() != root && depth++ < 10) {
            root = root.getCause();
        }
        String message = root == null ? null : root.getMessage();
        return message == null ? "none" : uriFingerprint(message);
    }

    private static String causeTypeChain(Throwable error) {
        StringBuilder chain = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 8) {
            if (depth > 0) chain.append('>');
            chain.append(current.getClass().getSimpleName());
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return chain.length() == 0 ? "none" : chain.toString();
    }

    private static String httpFailureSummary(Throwable error) {
        HttpDataSource.HttpDataSourceException first = null;
        HttpDataSource.InvalidResponseCodeException response = null;
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 10) {
            if (current instanceof HttpDataSource.HttpDataSourceException && first == null) {
                first = (HttpDataSource.HttpDataSourceException) current;
            }
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                response = (HttpDataSource.InvalidResponseCodeException) current;
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        if (first == null) return "httpStatus=unavailable";
        StringBuilder result = new StringBuilder("type=").append(first.type);
        DataSpec spec = response != null ? response.dataSpec : first.dataSpec;
        if (spec != null) {
            result.append(",method=").append(spec.httpMethod)
                    .append(",position=").append(spec.position)
                    .append(",length=").append(spec.length)
                    .append(",uri_fp=").append(uriFingerprint(spec.uri == null ? "" : spec.uri.toString()));
        }
        result.append(",responseCode=").append(response == null ? "unavailable" : response.responseCode);
        return result.toString();
    }

    private static String uriFingerprint(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                int item = digest[i] & 0xff;
                result.append(Character.forDigit(item >>> 4, 16));
                result.append(Character.forDigit(item & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required", impossible);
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
                "owner=" + (enginePlayer != null ? "media3_unified" : legacyPlayer != null ? "legacy" : "none")
                        + " code=" + error.errorCode
                        + " positionMs=" + getCurrentPosition()
                        + " durationMs=" + getDuration()
                        + " cause=" + error.getClass().getSimpleName());
        // A format/parser failure is reported to the host; it must not silently
        // create a second player and transfer ownership to the legacy stack.
        super.onPlayerError(error);
    }

    @Override public void onPrepared() {
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onPrepared();
            // Android MediaPlayer is only safe to pause after onPrepared; this also
            // This also covers Exo playback when playWhenReady changed during buffering.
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
