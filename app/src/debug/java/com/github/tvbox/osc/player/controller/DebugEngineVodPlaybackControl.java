package com.github.tvbox.osc.player.controller;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.contract.PlaybackStateMapper;

/**
 * Debug-only bridge from the Media3 host port to the existing Qilin VOD controller.
 *
 * The engine owns media state; this bridge owns controller-facing progress
 * polling and maps engine events into the existing Qilin UI callbacks.
 */
public final class DebugEngineVodPlaybackControl
        implements VodPlaybackControl, PlaybackControlPort.Listener {
    private static final long PROGRESS_INTERVAL_MS = 500L;

    private final BaseController controller;
    private final PlaybackControlPort port;
    @Nullable private final MyVideoView videoView;
    private boolean firstFrameRendered;
    private final boolean dispatchLegacyCallbacks;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final PlaybackStateMapper stateMapper = new PlaybackStateMapper();

    private boolean progressStarted;
    private int requestedScreenScaleType;

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            if (!progressStarted) return;
            final PlaybackSnapshot snapshot;
            try {
                snapshot = port.snapshot();
            } catch (IllegalStateException releasedOrUnavailable) {
                // Port release is asynchronous. A queued progress tick may race
                // with engine shutdown; stop polling instead of crashing the host.
                stopProgress();
                return;
            }
            dispatch(snapshot, stateMapper.map(snapshot));
            if (snapshot.isPlaying()
                    || snapshot.state() == PlaybackSnapshot.State.BUFFERING) {
                mainHandler.postDelayed(this, PROGRESS_INTERVAL_MS);
            } else {
                progressStarted = false;
            }
        }
    };

    public DebugEngineVodPlaybackControl(
            @NonNull BaseController controller,
            @NonNull PlaybackControlPort port) {
        this(controller, port, null);
    }

    public DebugEngineVodPlaybackControl(
            @NonNull BaseController controller,
            @NonNull PlaybackControlPort port,
            @Nullable MyVideoView videoView) {
        this(controller, port, videoView, true);
    }

    public DebugEngineVodPlaybackControl(
            @NonNull BaseController controller,
            @NonNull PlaybackControlPort port,
            @Nullable MyVideoView videoView,
            boolean dispatchLegacyCallbacks) {
        if (controller == null) throw new NullPointerException("controller");
        if (port == null) throw new NullPointerException("port");
        this.controller = controller;
        this.port = port;
        this.videoView = videoView;
        this.dispatchLegacyCallbacks = dispatchLegacyCallbacks;
        port.setListener(this);
        controller.bindPlaybackControl(this);
    }

    @Override
    public boolean dispatchesLegacyCallbacks() {
        return dispatchLegacyCallbacks;
    }

    /** Begin a new item and publish the legacy PREPARING state before prepare. */
    public void prepare(@NonNull PlaybackRequest request) {
        stateMapper.resetForNewItem();
        firstFrameRendered = false;
        controller.dispatchPlaybackSnapshot(
                xyz.doikki.videoplayer.player.VideoView.STATE_PREPARING, 0L, 0L);
        port.prepare(request);
    }

    /** Release is asynchronous; callers must wait for onReleased before reuse. */
    public void release() {
        stopProgress();
        port.release();
    }

    /** Read by the Debug TextureView host when applying its scale transform. */
    public int requestedScreenScaleType() {
        return requestedScreenScaleType;
    }

    @Override
    public void onSnapshotChanged(@NonNull PlaybackSnapshot snapshot) {
        dispatch(snapshot, stateMapper.map(snapshot));
        if (snapshot.isPlaying() || snapshot.state() == PlaybackSnapshot.State.BUFFERING) {
            startProgress();
        } else if (snapshot.state() == PlaybackSnapshot.State.ENDED
                || snapshot.state() == PlaybackSnapshot.State.ERROR
                || snapshot.state() == PlaybackSnapshot.State.IDLE) {
            stopProgress();
        }
    }

    @Override
    public void onFirstFrameRendered() {
        PlaybackSnapshot snapshot = port.snapshot();
        firstFrameRendered = true;
        if (videoView != null && videoView.getDanmuView() != null
                && videoView.getDanmuView().isPrepared()) {
            videoView.getDanmuView().start(snapshot.positionMs());
        }
        dispatch(snapshot, stateMapper.onFirstFrame(snapshot));
    }

    @Override
    public void onError(int errorCode, String errorCodeName, String safeMessage) {
        PlaybackSnapshot snapshot = port.snapshot();
        dispatch(snapshot, stateMapper.onError(snapshot));
    }

    @Override
    public void onReleased() {
        stopProgress();
    }

    private void dispatch(PlaybackSnapshot snapshot, PlaybackStateMapper.Transition transition) {
        controller.dispatchPlaybackSnapshot(
                transition.legacyState(), snapshot.durationMs(), snapshot.positionMs());
    }

    @Override public void start() {
        port.play();
        if (firstFrameRendered && videoView != null) videoView.resumeDanmakuForEngine();
        startProgress();
    }

    @Override public void pause() {
        port.pause();
        if (firstFrameRendered && videoView != null) videoView.pauseDanmakuForEngine();
        dispatchCurrentSnapshot();
    }
    @Override public void togglePlay() { if (isPlaying()) pause(); else start(); }
    @Override public boolean isPlaying() { return port.snapshot().isPlaying(); }
    @Override public long getDuration() { return Math.max(0L, port.snapshot().durationMs()); }
    @Override public long getCurrentPosition() { return Math.max(0L, port.snapshot().positionMs()); }

    @Override
    public void seekTo(long positionMs) {
        long position = Math.max(0L, positionMs);
        port.seekTo(position);
        if (firstFrameRendered && videoView != null
                && videoView.getDanmuView() != null && videoView.getDanmuView().isPrepared()) {
            videoView.getDanmuView().seekTo(position);
        }
        dispatchCurrentSnapshot();
    }

    @Override
    public int getBufferedPercentage() {
        PlaybackSnapshot snapshot = port.snapshot();
        long duration = snapshot.durationMs();
        if (duration <= 0L) return 0;
        long buffered = Math.max(0L, snapshot.bufferedPositionMs());
        return (int) Math.max(0L, Math.min(100L, buffered * 100L / duration));
    }

    @Override public void setSpeed(float speed) { port.setPlaybackSpeed(speed); }
    @Override public float getSpeed() { return port.playbackSpeed(); }

    /** Throughput is not yet exposed by the Media3 host port. */
    @Override public long getTcpSpeed() { return 0L; }

    @Override
    public int[] getVideoSize() {
        PlaybackSnapshot snapshot = port.snapshot();
        return new int[] { snapshot.videoWidth(), snapshot.videoHeight() };
    }

    @Override public void setScreenScaleType(int scaleType) {
        requestedScreenScaleType = scaleType;
    }

    @Override
    public void startProgress() {
        if (progressStarted) return;
        progressStarted = true;
        mainHandler.removeCallbacks(progressTick);
        mainHandler.post(progressTick);
    }

    @Override
    public void stopProgress() {
        progressStarted = false;
        mainHandler.removeCallbacks(progressTick);
    }

    @Override public void startFadeOut() { controller.startFadeOut(); }
    @Override public void stopFadeOut() { controller.stopFadeOut(); }

    private void dispatchCurrentSnapshot() {
        PlaybackSnapshot snapshot = port.snapshot();
        dispatch(snapshot, stateMapper.map(snapshot));
    }
}
