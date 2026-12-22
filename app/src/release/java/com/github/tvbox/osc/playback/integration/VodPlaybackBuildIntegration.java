package com.github.tvbox.osc.playback.integration;

import android.app.Activity;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.player.controller.VodController;

import java.util.HashMap;

/** Release builds deliberately retain the original Doikki playback path. */
public final class VodPlaybackBuildIntegration {
    public interface Callback {
        void onFirstFrame();
        void onCompleted();
        void onFallback(long positionMs, String reason);
    }

    public boolean tryStart(
            @NonNull Activity activity,
            @NonNull MyVideoView videoView,
            @NonNull VodController controller,
            @NonNull String url,
            @Nullable HashMap<String, String> headers,
            @NonNull String contentId,
            @NonNull String sourceId,
            @NonNull String variantId,
            long startPositionMs,
            @NonNull Callback callback) {
        return false;
    }

    public boolean isEngineActive() { return false; }

    public long currentPositionMs() { return -1L; }

    public boolean onHostPause() { return false; }
    public boolean onHostResume() { return false; }

    public boolean onStartWatchdog() { return false; }

    public void release() { }
}
