package com.github.tvbox.osc.playback.engine;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.extractor.DefaultExtractorsFactory;

import com.github.tvbox.osc.playback.contract.PlaybackEngine;
import com.github.tvbox.osc.playback.contract.PlaybackListener;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.util.PlaybackRequestFingerprint;
import com.github.tvbox.osc.playback.buffer.BufferUpstreamDataSourceFactory;
import com.qilin.buffer.core.BufferStream;
import com.qilin.buffer.repository.BufferRepository;
import com.github.tvbox.osc.BuildConfig;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodRequest;
import com.qilin.playback.engine.vod.TaskCallScope;

import java.io.File;
import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;

/**
 * Media3-specific implementation of the host contract.
 * Debug builds reach this adapter from PlayFragment through the conservative VOD format
 * admission gate. Release builds retain the original Doikki playback path.
 */
@UnstableApi
public final class Media3VodEngineAdapter implements PlaybackEngine {
    private static final String TAG = "QilinVodEngineAdapter";
    private static final long CACHE_LIMIT_BYTES = 512L * 1024L * 1024L;
    private static final long LEASE_CLEANUP_TIMEOUT_MS = 5_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleCache cache;
    private final VodPlaybackReadCoordinator readCoordinator;
    private final BufferUpstreamDataSourceFactory bufferUpstreamFactory;
    private final OkHttpClient httpClient;
    @Nullable private TaskCallScope adaptiveCallScope;
    private final ExoPlayer player;
    private final AtomicBoolean releaseStarted = new AtomicBoolean(false);

    private final PlaybackBufferDiagnostics bufferDiagnostics = new PlaybackBufferDiagnostics();
    @Nullable private PlaybackListener listener;
    @Nullable private PlaybackRequest activeRequest;
    @Nullable private String lastSafeError;
    private int lastErrorCode;
    @Nullable private String lastErrorCodeName;

    public Media3VodEngineAdapter(Context context, @Nullable PlaybackListener listener) {
        requireMainThread();
        Context appContext = context.getApplicationContext();
        this.listener = listener;

        File cacheDirectory = new File(appContext.getCacheDir(), "qilin-vod-engine-cache");
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
            throw new IllegalStateException("Unable to create isolated VOD cache directory");
        }
        cache = new SimpleCache(
                cacheDirectory,
                new LeastRecentlyUsedCacheEvictor(CACHE_LIMIT_BYTES),
                new StandaloneDatabaseProvider(appContext));

        httpClient = new OkHttpClient.Builder().build();
        BufferRepository bufferRepository = new BufferRepository(
                BufferRepository.Policy.defaults(), System::currentTimeMillis);
        bufferUpstreamFactory = new BufferUpstreamDataSourceFactory(
                bufferRepository, httpClient);
        readCoordinator = new VodPlaybackReadCoordinator(
                cache, httpClient, LEASE_CLEANUP_TIMEOUT_MS, bufferUpstreamFactory);

        QilinVodMediaSourceFactory sourceFactory = new QilinVodMediaSourceFactory(
                readCoordinator,
                bufferUpstreamFactory,
                new DefaultExtractorsFactory(),
                mediaItem -> createEngineRequest(mediaItem),
                () -> adaptiveCallScope);

        player = new ExoPlayer.Builder(appContext)
                .setMediaSourceFactory(sourceFactory)
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) clearLastError();
                if (BuildConfig.DEBUG) {
                    PlaybackBufferDiagnostics.Event event =
                            bufferDiagnostics.onPlaybackStateChanged(
                                    state,
                                    SystemClock.elapsedRealtime(),
                                    player.getCurrentPosition(),
                                    player.getBufferedPosition());
                    if (event != null) Log.i(TAG, event.toLogLine());
                    if (state == Player.STATE_ENDED) {
                        Log.i(TAG, bufferDiagnostics.summary().toLogLine());
                    }
                }
                dispatchSnapshot();
            }

            @Override
            public void onTimelineChanged(
                    androidx.media3.common.Timeline timeline, int reason) {
                PlaybackRequest active = activeRequest;
                if (active != null
                        && active.format() != PlaybackRequest.Format.PROGRESSIVE_MP4
                        && player.isCurrentMediaItemLive()
                        && lastSafeError == null) {
                    rejectLiveAdaptiveMedia();
                }
                dispatchSnapshot();
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                if (BuildConfig.DEBUG) logTrackSelection(tracks);
                dispatchSnapshot();
            }

            @Override
            public void onRenderedFirstFrame() {
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, "VIDEO_FIRST_FRAME_RENDERED"
                            + " position_ms=" + player.getCurrentPosition());
                }
                PlaybackListener current = listener;
                if (current != null && !releaseStarted.get()) current.onFirstFrameRendered();
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, "VIDEO_SIZE"
                            + " width=" + videoSize.width
                            + " height=" + videoSize.height
                            + " unapplied_rotation=" + videoSize.unappliedRotationDegrees
                            + " pixel_ratio=" + videoSize.pixelWidthHeightRatio);
                }
                dispatchSnapshot();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                dispatchSnapshot();
            }

            @Override
            public void onPositionDiscontinuity(
                    Player.PositionInfo oldPosition,
                    Player.PositionInfo newPosition,
                    int reason) {
                dispatchSnapshot();
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                lastErrorCode = error.errorCode;
                lastErrorCodeName = error.getErrorCodeName();
                lastSafeError = redact(error.getMessage());
                PlaybackListener current = listener;
                if (current != null) {
                    current.onError(lastErrorCode, lastErrorCodeName, lastSafeError);
                }
                dispatchSnapshot();
            }
        });
    }

    private void logTrackSelection(Tracks tracks) {
        for (int groupIndex = 0; groupIndex < tracks.getGroups().size(); groupIndex++) {
            Tracks.Group group = tracks.getGroups().get(groupIndex);
            int trackType = group.getType();
            String typeName = trackType == C.TRACK_TYPE_VIDEO ? "video"
                    : trackType == C.TRACK_TYPE_AUDIO ? "audio" : "other";
            for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                androidx.media3.common.Format format = group.getTrackFormat(trackIndex);
                Log.i(TAG, "TRACK_SELECTION"
                        + " type=" + typeName
                        + " selected=" + group.isTrackSelected(trackIndex)
                        + " supported=" + group.isTrackSupported(trackIndex)
                        + " mime=" + format.sampleMimeType
                        + " codecs=" + format.codecs
                        + " size=" + format.width + "x" + format.height
                        + " bitrate=" + format.bitrate
                        + " frame_rate=" + format.frameRate);
            }
        }
    }

    @Override
    public void setListener(@Nullable PlaybackListener listener) {
        requireUsable();
        this.listener = listener;
        dispatchSnapshot();
    }

    @Override
    public void prepare(PlaybackRequest request) {
        requireUsable();
        if (request == null) throw new NullPointerException("request");
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "REQUEST_FINGERPRINT stage=ENGINE_PREPARE"
                    + " url_fp=" + PlaybackRequestFingerprint.url(request.uri().toString())
                    + " headers_fp=" + PlaybackRequestFingerprint.headers(request.headers())
                    + " identity_fp=" + PlaybackRequestFingerprint.identity(
                            request.contentId(), request.sourceId(), request.variantId()));
        }
        if (adaptiveCallScope != null) adaptiveCallScope.finish();
        adaptiveCallScope = new TaskCallScope(httpClient);
        bufferDiagnostics.reset();
        activeRequest = request;
        clearLastError();
        MediaItem.Builder itemBuilder = new MediaItem.Builder()
                .setMediaId(request.contentId() + ":" + request.sourceId() + ":" + request.variantId())
                .setUri(Uri.parse(request.uri().toString()));
        if (request.format() == PlaybackRequest.Format.HLS) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8);
        } else if (request.format() == PlaybackRequest.Format.DASH) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD);
        }
        MediaItem item = itemBuilder.build();
        player.setMediaItem(item);
        // PlayWhenReady belongs to the player, not the MediaItem. Explicitly
        // stop the previous item before preparing its replacement so a prior
        // episode's autoplay state cannot start the new item ahead of the
        // host's restore-seek and explicit start sequence.
        player.pause();
        player.prepare();
        dispatchSnapshot();
    }

    @Override public void play() { requireUsable(); player.play(); dispatchSnapshot(); }
    @Override public void pause() { requireUsable(); player.pause(); dispatchSnapshot(); }

    @Override
    public void setPlaybackSpeed(float speed) {
        requireUsable();
        if (Float.isNaN(speed) || Float.isInfinite(speed) || speed <= 0.0f) {
            throw new IllegalArgumentException("speed must be finite and > 0");
        }
        player.setPlaybackSpeed(speed);
        dispatchSnapshot();
    }

    @Override
    public float playbackSpeed() {
        requireUsable();
        return player.getPlaybackParameters().speed;
    }

    @Override
    public void seekTo(long positionMs) {
        requireUsable();
        if (positionMs < 0L) throw new IllegalArgumentException("positionMs must be >= 0");
        player.seekTo(positionMs);
        dispatchSnapshot();
    }

    @Override public void stop() { requireUsable(); player.stop(); dispatchSnapshot(); }

    @Override
    public void attachSurface(Surface surface) {
        requireUsable();
        if (surface == null || !surface.isValid()) {
            throw new IllegalArgumentException("A valid host-owned Surface is required");
        }
        player.setVideoSurface(surface);
    }

    @Override public void clearSurface() { requireUsable(); player.clearVideoSurface(); }

    @Override
    public PlaybackSnapshot snapshot() {
        requireUsable();
        return snapshotInternal();
    }

    @Override
    public void release() {
        requireMainThread();
        if (!releaseStarted.compareAndSet(false, true)) return;

        activeRequest = null;
        TaskCallScope oldAdaptiveScope = adaptiveCallScope;
        adaptiveCallScope = null;
        if (oldAdaptiveScope != null) oldAdaptiveScope.finish();
        Throwable playerReleaseFailure = null;
        try {
            player.clearVideoSurface();
        } catch (Throwable failure) {
            playerReleaseFailure = failure;
        }
        try {
            player.release();
        } catch (Throwable failure) {
            if (playerReleaseFailure == null) playerReleaseFailure = failure;
            else playerReleaseFailure.addSuppressed(failure);
        }
        final Throwable initialReleaseFailure = playerReleaseFailure;

        readCoordinator.shutdown().whenComplete((ignored, failure) -> {
            Throwable cleanupFailure = initialReleaseFailure;
            if (failure != null) {
                if (cleanupFailure == null) cleanupFailure = failure;
                else cleanupFailure.addSuppressed(failure);
            }
            try {
                bufferUpstreamFactory.close();
            } catch (Throwable bufferFailure) {
                if (cleanupFailure == null) cleanupFailure = bufferFailure;
                else cleanupFailure.addSuppressed(bufferFailure);
            }
            try {
                cache.release();
            } catch (Throwable cacheFailure) {
                if (cleanupFailure == null) cleanupFailure = cacheFailure;
                else cleanupFailure.addSuppressed(cacheFailure);
            }
            final Throwable completedFailure = cleanupFailure;
            mainHandler.post(() -> {
                if (completedFailure != null) {
                    Log.e(TAG, "Engine cleanup completed with an error",
                            completedFailure instanceof Exception
                                    ? (Exception) completedFailure
                                    : new RuntimeException(completedFailure));
                }
                PlaybackListener current = listener;
                listener = null;
                if (current != null) current.onReleased();
            });
        });
    }

    private VodRequest createEngineRequest(MediaItem mediaItem) {
        PlaybackRequest request = activeRequest;
        if (request == null || mediaItem.localConfiguration == null) {
            throw new IllegalStateException("No active VOD request is bound to this item");
        }
        URI itemUri = URI.create(mediaItem.localConfiguration.uri.toString());
        if (!request.uri().equals(itemUri)) {
            throw new IllegalStateException("Media item does not match the active host request");
        }

        VodRequest.Builder builder = VodRequest.builder(
                "qilin-tv-vod",
                request.contentId(),
                request.sourceId(),
                request.variantId(),
                request.uri()).headers(request.headers());
        if (request.representationRevision() != null) {
            builder.representationRevision(request.representationRevision());
        }
        return builder.build();
    }

    private PlaybackSnapshot snapshotInternal() {
        int state = player.getPlaybackState();
        PlaybackSnapshot.State mapped;
        if (lastSafeError != null) {
            mapped = PlaybackSnapshot.State.ERROR;
        } else {
            switch (state) {
                case Player.STATE_IDLE: mapped = PlaybackSnapshot.State.IDLE; break;
                case Player.STATE_BUFFERING: mapped = PlaybackSnapshot.State.BUFFERING; break;
                case Player.STATE_READY: mapped = PlaybackSnapshot.State.READY; break;
                case Player.STATE_ENDED: mapped = PlaybackSnapshot.State.ENDED; break;
                default: mapped = PlaybackSnapshot.State.IDLE; break;
            }
        }
        long duration = player.getDuration();
        if (duration == C.TIME_UNSET || duration < 0L) duration = -1L;
        return new PlaybackSnapshot(
                mapped,
                Math.max(0L, player.getCurrentPosition()),
                Math.max(0L, player.getBufferedPosition()),
                duration,
                player.isPlaying(),
                player.getPlayWhenReady(),
                player.getPlaybackParameters().speed,
                Math.max(0, player.getVideoSize().width),
                Math.max(0, player.getVideoSize().height));
    }

    private void dispatchSnapshot() {
        PlaybackListener current = listener;
        if (current != null && !releaseStarted.get()) current.onSnapshotChanged(snapshotInternal());
    }

    private void rejectLiveAdaptiveMedia() {
        lastErrorCode = -1;
        lastErrorCodeName = "LIVE_MANIFEST_NOT_SUPPORTED";
        lastSafeError = "Live manifests are not admitted by the VOD playback route";
        // The enclosing timeline callback publishes the ERROR snapshot. Avoid
        // invoking the fallback listener before stop(), which could release player.
        player.stop();
    }

    private void clearLastError() {
        lastSafeError = null;
        lastErrorCode = 0;
        lastErrorCodeName = null;
    }

    private void requireUsable() {
        requireMainThread();
        if (releaseStarted.get()) throw new IllegalStateException("Playback engine has been released");
    }

    private static void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("PlaybackEngine controls must run on the main thread");
        }
    }

    private static String redact(@Nullable String message) {
        if (message == null || message.trim().isEmpty()) return "Playback failed";
        return message.replaceAll("https?://\\S+", "[source-url-redacted]");
    }
}
