package xyz.doikki.videoplayer.exo;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.TrafficStats;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.HttpDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.TrackSelectionArray;
import androidx.media3.ui.PlayerView;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HawkUtils;
import com.github.tvbox.osc.util.PlaybackCompatProfile;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.PlaybackPerfLog;
import com.orhanobut.hawk.Hawk;

import java.util.Locale;
import java.util.Map;

import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.util.PlayerUtils;

public class ExoMediaPlayer extends AbstractPlayer implements Player.Listener {

    protected Context mAppContext;
    protected ExoPlayer mMediaPlayer;
    protected MediaSource mMediaSource;
    protected ExoMediaSourceHelper mMediaSourceHelper;
    protected ExoTrackNameProvider trackNameProvider;
    protected TrackSelectionArray mTrackSelections;
    private PlaybackParameters mSpeedPlaybackParameters;
    private boolean mIsPreparing;

    private LoadControl mLoadControl;
    private DefaultRenderersFactory mRenderersFactory;
    private DefaultTrackSelector mTrackSelector;

    private volatile int errorCode = 0;
    private volatile String lastErrorMessage = "";
    private volatile boolean videoFrameRendered = false;
    private volatile boolean hasVideoTrack = false;
    private String path;
    private Map<String, String> headers;
    private long lastTotalRxBytes = 0;
    private long lastTimeStamp = 0;

    private int retriedTimes = 0;
    private volatile boolean internalRetryEnabled = true;
    private volatile boolean internalDirectRetryEnabled = true;
    // Preserve the last playback position when an internal network retry rebuilds the MediaSource.
    private long retrySeekPositionMs = C.TIME_UNSET;
    /** 点播快速起播：缓冲 1 秒即开播（默认 2.5 秒）；直播保持默认，避免频繁卡顿 */
    private boolean fastStart = false;
    /** 兼容软解模式：优先使用内置 FFmpeg 扩展解码器，规避老芯片硬解花屏或黑屏 */
    private boolean preferSoftwareDecoder = false;

    /** Captures the exact Media3 load request that failed, before the player-level error is wrapped. */
    private final AnalyticsListener loadDiagnosticsListener = new AnalyticsListener() {
        @Override
        public void onLoadError(EventTime eventTime, LoadEventInfo loadEventInfo,
                                MediaLoadData mediaLoadData, IOException error,
                                boolean wasCanceled) {
            androidx.media3.datasource.DataSpec spec = loadEventInfo.dataSpec;
            StringBuilder detail = new StringBuilder()
                    .append("cancelled=").append(wasCanceled)
                    .append(" dataType=").append(mediaLoadData == null ? -1 : mediaLoadData.dataType)
                    .append(" bytesLoaded=").append(loadEventInfo.bytesLoaded)
                    .append(" loadDurationMs=").append(loadEventInfo.loadDurationMs);
            if (spec != null) {
                detail.append(" method=").append(spec.httpMethod)
                        .append(" position=").append(spec.position)
                        .append(" length=").append(spec.length)
                        .append(" uri_fp=").append(uriFingerprint(
                                spec.uri == null ? "" : spec.uri.toString()));
            }
            detail.append(" causeTypes=").append(causeTypeChain(error))
                    .append(" httpFailure=").append(httpFailureSummary(error));
            PlaybackPerfLog.event("exo_load_error", detail.toString());
        }
    };

    public void setFastStart(boolean fastStart) {
        this.fastStart = fastStart;
    }

    public void setPreferSoftwareDecoder(boolean preferSoftwareDecoder) {
        this.preferSoftwareDecoder = preferSoftwareDecoder;
    }

    /** Allows the unified adapter to own all retries for Engine-backed sessions. */
    public void setInternalRetryEnabled(boolean enabled) {
        this.internalRetryEnabled = enabled;
    }

    /** Disables the legacy same-URL direct retry while retaining configured proxy fallback. */
    public void setInternalDirectRetryEnabled(boolean enabled) {
        this.internalDirectRetryEnabled = enabled;
    }

    public int getLastErrorCode() {
        return errorCode;
    }

    public String getLastErrorMessage() {
        return lastErrorMessage;
    }

    public boolean isVideoFrameRendered() {
        return videoFrameRendered;
    }

    public boolean hasVideoTrack() {
        return hasVideoTrack;
    }

    public ExoMediaPlayer(Context context) {
        mAppContext = context.getApplicationContext();
        mMediaSourceHelper = ExoMediaSourceHelper.getInstance(context);
    }

    @SuppressLint("UnsafeOptInUsageError")
    @Override
    public void initPlayer() {
        if (mRenderersFactory == null) {
            mRenderersFactory = HawkUtils.createExoRendererActualValue(mAppContext);
        }
        // 硬解初始化失败时允许自动回退系统/FFmpeg 软解，避免老电视遇到高规格编码直接黑屏
        mRenderersFactory.setEnableDecoderFallback(true);
        int extMode = preferSoftwareDecoder
                ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                : HawkUtils.getExoRendererModeActualValue();
        mRenderersFactory.setExtensionRendererMode(extMode);

        if (mTrackSelector == null) {
            mTrackSelector = new DefaultTrackSelector(mAppContext);
        }
        if (mLoadControl == null) {
            mLoadControl = fastStart
                    ? new DefaultLoadControl.Builder().setBufferDurationsMs(
                            DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                            DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                            1000,
                            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS).build()
                    : new DefaultLoadControl();
        }
        // 关闭 Tunneling：它与 TextureView 冲突，且大量老旧电视芯片谎报支持导致黑屏卡死
        mTrackSelector.setParameters(mTrackSelector.getParameters().buildUpon().setPreferredTextLanguage(Locale.getDefault().getISO3Language()).setTunnelingEnabled(false));
        /*mMediaPlayer = new ExoPlayer.Builder(
                mAppContext,
                mRenderersFactory,
                mTrackSelector,
                new DefaultMediaSourceFactory(mAppContext),
                mLoadControl,
                DefaultBandwidthMeter.getSingletonInstance(mAppContext),
                new AnalyticsCollector(Clock.DEFAULT))
                .build();*/
        mMediaPlayer = new ExoPlayer.Builder(mAppContext)
                .setLoadControl(mLoadControl)
                .setRenderersFactory(mRenderersFactory)
                .setTrackSelector(mTrackSelector).build();

        setOptions();

        mMediaPlayer.addListener(this);
        mMediaPlayer.addAnalyticsListener(loadDiagnosticsListener);
        mMediaSourceHelper.clearSocksProxy();
    }

    public DefaultTrackSelector getTrackSelector() {
        return mTrackSelector;
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        this.path = path;
        this.headers = headers;
        mMediaSource = mMediaSourceHelper.getMediaSource(path, headers);
        errorCode = -1;
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        //no support
    }

    @Override
    public void start() {
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.setPlayWhenReady(true);
    }

    @Override
    public void pause() {
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.setPlayWhenReady(false);
    }

    @Override
    public void stop() {
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.stop();
    }

    @SuppressLint("UnsafeOptInUsageError")
    @Override
    public void prepareAsync() {
        if (mMediaPlayer == null)
            return;
        if (mMediaSource == null) return;
        if (mSpeedPlaybackParameters != null) {
            mMediaPlayer.setPlaybackParameters(mSpeedPlaybackParameters);
        }
        videoFrameRendered = false;
        hasVideoTrack = false;
        errorCode = 0;
        lastErrorMessage = "";
        mIsPreparing = true;
        mMediaPlayer.setMediaSource(mMediaSource);
        mMediaPlayer.prepare();
    }

    @Override
    public void reset() {
        if (mMediaPlayer != null) {
            mMediaPlayer.stop();
            mMediaPlayer.clearMediaItems();
            mMediaPlayer.setVideoSurface(null);
            mIsPreparing = false;
            videoFrameRendered = false;
            hasVideoTrack = false;
        }
    }

    @Override
    public boolean isPlaying() {
        if (mMediaPlayer == null)
            return false;
        int state = mMediaPlayer.getPlaybackState();
        switch (state) {
            case Player.STATE_BUFFERING:
            case Player.STATE_READY:
                return mMediaPlayer.getPlayWhenReady();
            case Player.STATE_IDLE:
            case Player.STATE_ENDED:
            default:
                return false;
        }
    }

    @Override
    public void seekTo(long time) {
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.seekTo(time);
    }

    @Override
    public void release() {
        if (mMediaPlayer != null) {
            mMediaPlayer.removeListener(this);
            mMediaPlayer.removeAnalyticsListener(loadDiagnosticsListener);
            mMediaPlayer.release();
            mMediaPlayer = null;
        }
        lastTotalRxBytes = 0;
        lastTimeStamp = 0;
        mIsPreparing = false;
        retrySeekPositionMs = C.TIME_UNSET;
        mSpeedPlaybackParameters = null;
    }

    @Override
    public long getCurrentPosition() {
        if (mMediaPlayer == null)
            return 0;
        return mMediaPlayer.getCurrentPosition();
    }

    @Override
    public long getDuration() {
        if (mMediaPlayer == null)
            return 0;
        return mMediaPlayer.getDuration();
    }

    @Override
    public int getBufferedPercentage() {
        return mMediaPlayer == null ? 0 : mMediaPlayer.getBufferedPercentage();
    }

    public void setPlayerView(PlayerView view) {
        if (mMediaPlayer != null) {
            view.setPlayer(mMediaPlayer);
        }
    }

    @Override
    public void setSurface(Surface surface) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setVideoSurface(surface);
        }
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        if (holder == null)
            setSurface(null);
        else
            setSurface(holder.getSurface());
    }

    @Override
    public void setVolume(float leftVolume, float rightVolume) {
        if (mMediaPlayer != null)
            mMediaPlayer.setVolume((leftVolume + rightVolume) / 2);
    }

    @Override
    public void setLooping(boolean isLooping) {
        if (mMediaPlayer != null)
            mMediaPlayer.setRepeatMode(isLooping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
    }

    @Override
    public void setOptions() {
        //准备好就开始播放
        mMediaPlayer.setPlayWhenReady(true);
    }

    @Override
    public float getSpeed() {
        if (mSpeedPlaybackParameters != null) {
            return mSpeedPlaybackParameters.speed;
        }
        return 1f;
    }

    @Override
    public void setSpeed(float speed) {
        PlaybackParameters playbackParameters = new PlaybackParameters(speed);
        mSpeedPlaybackParameters = playbackParameters;
        if (mMediaPlayer != null) {
            mMediaPlayer.setPlaybackParameters(playbackParameters);
        }
    }

    private boolean unsupported() {
        return TrafficStats.getUidRxBytes(App.getInstance().getApplicationInfo().uid) == TrafficStats.UNSUPPORTED;
    }

    @Override
    public long getTcpSpeed() {
        if (mAppContext == null || unsupported()) {
            return 0;
        }
        return PlayerUtils.getNetSpeed(mAppContext);
    }

    @Override
    public void onTracksChanged(Tracks tracks) {
        if (trackNameProvider == null)
            trackNameProvider = new ExoTrackNameProvider(mAppContext.getResources());
        if (tracks != null && tracks.containsType(C.TRACK_TYPE_VIDEO)) {
            hasVideoTrack = true;
        }
    }

    @Override
    public void onRenderedFirstFrame() {
        videoFrameRendered = true;
        PlaybackPerfLog.event("exo_first_frame", "positionMs=" + getCurrentPosition()
                + " durationMs=" + getDuration());
    }

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        // Record before checking the listener so detached listeners cannot hide early transitions.
        String stateName;
        switch (playbackState) {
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
                        + " preparing=" + mIsPreparing
                        + " playWhenReady=" + (mMediaPlayer != null && mMediaPlayer.getPlayWhenReady())
                        + " listenerPresent=" + (mPlayerEventListener != null)
                        + " videoTrack=" + hasVideoTrack
                        + " firstFrame=" + videoFrameRendered);
        if (mPlayerEventListener == null) return;
        if (mIsPreparing) {
            if (playbackState == Player.STATE_READY) {
                mPlayerEventListener.onPrepared();
                // BaseVideoView may apply its last polled position in onPrepared(); apply the
                // exact position captured at the error afterward so the retry cannot restart at 0.
                if (retrySeekPositionMs != C.TIME_UNSET) {
                    long resumePositionMs = retrySeekPositionMs;
                    retrySeekPositionMs = C.TIME_UNSET;
                    if (resumePositionMs > 0 && mMediaPlayer != null) {
                        mMediaPlayer.seekTo(resumePositionMs);
                        PlaybackPerfLog.event("exo_internal_retry_resume", "positionMs=" + resumePositionMs);
                    }
                }
                mPlayerEventListener.onInfo(MEDIA_INFO_RENDERING_START, 0);
                mIsPreparing = false;
            }
            return;
        }
        switch (playbackState) {
            case Player.STATE_BUFFERING:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
                break;
            case Player.STATE_READY:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
                break;
            case Player.STATE_ENDED:
                PlaybackPerfLog.event("exo_completion_callback",
                        "positionMs=" + getCurrentPosition()
                                + " durationMs=" + getDuration()
                                + " playWhenReady=" + mMediaPlayer.getPlayWhenReady()
                                + " mediaItemCount=" + mMediaPlayer.getMediaItemCount());
                mPlayerEventListener.onCompletion();
                break;
            case Player.STATE_IDLE:
                break;
        }
    }
    /** Logs exception class names only; never exposes URLs, headers, or exception messages. */
    private static String causeTypeChain(Throwable error) {
        StringBuilder chain = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 6) {
            if (depth > 0) chain.append('>');
            chain.append(current.getClass().getSimpleName());
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        return chain.toString();
    }
    private static String httpFailureSummary(Throwable error) {
        HttpDataSource.HttpDataSourceException firstHttpFailure = null;
        HttpDataSource.InvalidResponseCodeException responseFailure = null;
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 8) {
            if (current instanceof HttpDataSource.HttpDataSourceException
                    && firstHttpFailure == null) {
                firstHttpFailure = (HttpDataSource.HttpDataSourceException) current;
            }
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                responseFailure = (HttpDataSource.InvalidResponseCodeException) current;
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
            depth++;
        }
        if (firstHttpFailure == null) return "httpStatus=unavailable";

        HttpDataSource.HttpDataSourceException requestFailure =
                responseFailure != null ? responseFailure : firstHttpFailure;
        StringBuilder summary = new StringBuilder()
                .append("type=").append(firstHttpFailure.type);
        if (requestFailure.dataSpec != null) {
            summary.append(",method=").append(requestFailure.dataSpec.httpMethod)
                    .append(",position=").append(requestFailure.dataSpec.position)
                    .append(",length=").append(requestFailure.dataSpec.length)
                    .append(",uri_fp=").append(uriFingerprint(
                            requestFailure.dataSpec.uri == null
                                    ? "" : requestFailure.dataSpec.uri.toString()));
        }
        if (responseFailure != null) {
            summary.append(",responseCode=").append(responseFailure.responseCode)
                    .append(",contentType=").append(safeHeader(responseFailure.headerFields, "Content-Type"))
                    .append(",contentLength=").append(safeHeader(responseFailure.headerFields, "Content-Length"))
                    .append(",contentRange=").append(safeHeader(responseFailure.headerFields, "Content-Range"))
                    .append(",acceptRanges=").append(safeHeader(responseFailure.headerFields, "Accept-Ranges"));
        } else {
            summary.append(",responseCode=unavailable");
        }
        return summary.toString();
    }

    /** Hashes the complete URI so signed query parameters and credentials never enter diagnostics. */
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

    private static String safeHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) return "unavailable";
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                String value = entry.getValue().get(0);
                if (value == null) return "empty";
                return value.replaceAll("[^A-Za-z0-9_./;=,+ -]", "_")
                        .substring(0, Math.min(80, value.length()));
            }
        }
        return "absent";
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        errorCode = error.errorCode;
        String rootMsg = PlayerHelper.getRootCauseMessage(error);
        lastErrorMessage = rootMsg != null ? rootMsg : String.valueOf(error.getMessage());
        PlaybackPerfLog.event("exo_player_error",
                "errorCode=" + error.errorCode
                        + " positionMs=" + getCurrentPosition()
                        + " durationMs=" + getDuration()
                        + " retryCount=" + retriedTimes
                        + " proxyConfigured=" + !Hawk.get(HawkConfig.PROXY_SERVER, "").isEmpty()
                        + " causeTypes=" + causeTypeChain(error)
                        + " httpFailure=" + httpFailureSummary(error));
        Log.e("tag--", "Exo error=" + error.errorCode + " msg=" + lastErrorMessage);
        final long retryPositionMs = Math.max(0L, getCurrentPosition());
        // 解码/渲染/音轨兼容错误不原地空转重试，立即上抛给 PlayFragment 触发内核降级
        if (PlaybackCompatProfile.isCompatibilityError(errorCode, lastErrorMessage)) {
            if (mPlayerEventListener != null) {
                mPlayerEventListener.onError(error.errorCode, lastErrorMessage);
            }
            return;
        }
        if (!internalRetryEnabled) {
            PlaybackPerfLog.event("exo_internal_retry",
                    "disabled=true owner=unified_adapter positionMs=" + retryPositionMs);
            if (mPlayerEventListener != null) {
                mPlayerEventListener.onError(error.errorCode, lastErrorMessage);
            }
            return;
        }
        String proxyServer = Hawk.get(HawkConfig.PROXY_SERVER, "");
        if ("".equals(proxyServer)) {
            if (!internalDirectRetryEnabled) {
                PlaybackPerfLog.event("exo_internal_retry",
                        "disabled=true mode=direct owner=host_adapter positionMs=" + retryPositionMs);
                if (mPlayerEventListener != null) {
                    mPlayerEventListener.onError(error.errorCode, lastErrorMessage);
                }
                return;
            }
            if (retriedTimes == 0) {
                retriedTimes = 1;
                PlaybackPerfLog.event("exo_internal_retry",
                        "retryCount=" + retriedTimes + " mode=direct"
                                + " positionMs=" + retryPositionMs
                                + " durationMs=" + getDuration());
                retrySeekPositionMs = retryPositionMs;
                setDataSource(path, headers);
                prepareAsync();
                start();
            } else {
                if (mPlayerEventListener != null) {
                    mPlayerEventListener.onError(error.errorCode, lastErrorMessage);
                }
            }
            return;
        }
        String[] proxyServers = proxyServer.split("\\s+|,|;|，");
        if (retriedTimes > proxyServers.length - 1) {
            if (mPlayerEventListener != null) {
                mPlayerEventListener.onError(error.errorCode, PlayerHelper.getRootCauseMessage(error));
            }
            return;
        }
        String[] ps = proxyServers[retriedTimes].split(":");
        if (ps.length != 2) {
            if (mPlayerEventListener != null) {
                mPlayerEventListener.onError(error.errorCode, PlayerHelper.getRootCauseMessage(error));
            }
            return;
        }
        try {
            mMediaSourceHelper.setSocksProxy(ps[0], Integer.parseInt(ps[1]));
            retriedTimes++;
            PlaybackPerfLog.event("exo_internal_retry",
                    "retryCount=" + retriedTimes + " mode=proxy"
                            + " positionMs=" + retryPositionMs
                            + " durationMs=" + getDuration());
            retrySeekPositionMs = retryPositionMs;
            setDataSource(path, headers);
            prepareAsync();
            start();
        } catch (Exception e) {
            if (mPlayerEventListener != null) {
                mPlayerEventListener.onError(error.errorCode, PlayerHelper.getRootCauseMessage(error));
            }
            return;
        }
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onVideoSizeChanged(videoSize.width, videoSize.height);
            if (videoSize.unappliedRotationDegrees > 0) {
                mPlayerEventListener.onInfo(MEDIA_INFO_VIDEO_ROTATION_CHANGED, videoSize.unappliedRotationDegrees);
            }
        }
    }
}
