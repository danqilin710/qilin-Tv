package com.github.tvbox.osc.playback.debug;

import android.content.Context;
import android.view.Surface;

import java.util.concurrent.CopyOnWriteArrayList;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.playback.contract.PlaybackEngine;
import com.github.tvbox.osc.playback.contract.PlaybackListener;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.engine.Media3VodEngineAdapter;

/**
 * Debug-only implementation of the host control port.
 *
 * This class deliberately contains no PlayFragment or VodController hooks.
 * It is the build-specific seam for later UI integration; callers must wait
 * for onReleased() before creating another instance that owns the shared cache.
 */
public final class DebugVodPlaybackControlPort implements PlaybackControlPort {
    private final PlaybackEngine engine;
    @Nullable private Listener listener;
    private final CopyOnWriteArrayList<Listener> observers = new CopyOnWriteArrayList<>();

    public DebugVodPlaybackControlPort(@NonNull Context context) {
        engine = new Media3VodEngineAdapter(context.getApplicationContext(),
                new PlaybackListener() {
                    @Override
                    public void onSnapshotChanged(PlaybackSnapshot snapshot) {
                        Listener current = listener;
                        if (current != null) current.onSnapshotChanged(snapshot);
                        for (Listener observer : observers) observer.onSnapshotChanged(snapshot);
                    }

                    @Override
                    public void onFirstFrameRendered() {
                        Listener current = listener;
                        if (current != null) current.onFirstFrameRendered();
                        for (Listener observer : observers) observer.onFirstFrameRendered();
                    }

                    @Override
                    public void onError(int errorCode, String errorCodeName, String safeMessage) {
                        Listener current = listener;
                        if (current != null) current.onError(errorCode, errorCodeName, safeMessage);
                        for (Listener observer : observers) observer.onError(errorCode, errorCodeName, safeMessage);
                    }

                    @Override
                    public void onReleased() {
                        Listener current = listener;
                        if (current != null) current.onReleased();
                        for (Listener observer : observers) observer.onReleased();
                    }
                });
    }

    @Override
    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void addListener(@NonNull Listener observer) {
        if (observer == null) throw new NullPointerException("observer");
        if (!observers.contains(observer)) observers.add(observer);
    }

    public void removeListener(@NonNull Listener observer) {
        observers.remove(observer);
    }

    @Override public void prepare(@NonNull PlaybackRequest request) { engine.prepare(request); }
    @Override public void play() { engine.play(); }
    @Override public void pause() { engine.pause(); }
    @Override public void seekTo(long positionMs) { engine.seekTo(positionMs); }
    @Override public void setPlaybackSpeed(float speed) { engine.setPlaybackSpeed(speed); }
    @Override public float playbackSpeed() { return engine.playbackSpeed(); }
    @Override public void stop() { engine.stop(); }
    @Override public void attachSurface(@NonNull Surface surface) { engine.attachSurface(surface); }
    @Override public void clearSurface() { engine.clearSurface(); }
    @Override public PlaybackSnapshot snapshot() { return engine.snapshot(); }
    @Override public void release() { engine.release(); }
}
