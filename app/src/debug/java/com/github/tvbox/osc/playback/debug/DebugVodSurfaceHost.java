package com.github.tvbox.osc.playback.debug;

import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.playback.contract.PlaybackControlPort;

/** Debug-only TextureView and Surface owner for one VOD playback session. */
public final class DebugVodSurfaceHost
        implements TextureView.SurfaceTextureListener, DebugVodPlaybackSessionCoordinator.SurfaceHost {
    public interface Listener {
        void onSurfaceAttached();
        void onSurfaceAttachFailed(@NonNull RuntimeException failure);
    }

    private final MyVideoView videoView;
    private final PlaybackControlPort port;
    private final TextureView textureView;

    @Nullable private Surface surface;
    @Nullable private SurfaceTexture attachedTexture;
    @Nullable private Listener listener;
    @Nullable private RuntimeException surfaceAttachFailure;
    private boolean disposed;
    private boolean resumeAfterLifecyclePause;

    public DebugVodSurfaceHost(
            @NonNull MyVideoView videoView,
            @NonNull PlaybackControlPort port) {
        this(videoView, port, null);
    }

    public DebugVodSurfaceHost(
            @NonNull MyVideoView videoView,
            @NonNull PlaybackControlPort port,
            @Nullable Listener listener) {
        if (videoView == null) throw new NullPointerException("videoView");
        if (port == null) throw new NullPointerException("port");
        this.videoView = videoView;
        this.port = port;
        this.listener = listener;
        textureView = new TextureView(videoView.getContext());
        textureView.setOpaque(false);
        textureView.setSurfaceTextureListener(this);

        // Do not call MyVideoView.release(): that also releases DanmakuView.
        videoView.releaseLegacyPlayerPreservingDanmaku();
        videoView.attachEngineTextureView(textureView);
    }

    public TextureView textureView() {
        return textureView;
    }

    @Nullable
    public RuntimeException surfaceAttachFailure() {
        return surfaceAttachFailure;
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    /** Checks that the TextureView, controller child and outer danmaku overlay remain attached. */
    public boolean isOverlayStructureIntact() {
        return !disposed && videoView.isEngineOverlayStructureIntact(textureView);
    }

    @Override
    public void onSurfaceTextureAvailable(
            @NonNull SurfaceTexture surfaceTexture, int width, int height) {
        if (disposed) return;
        // TextureView may report the same live texture more than once.
        if (attachedTexture == surfaceTexture && surface != null && surface.isValid()) return;

        clearAndReleaseSurface();
        Surface next = new Surface(surfaceTexture);
        try {
            port.attachSurface(next);
            surface = next;
            attachedTexture = surfaceTexture;
            surfaceAttachFailure = null;
        } catch (RuntimeException failure) {
            next.release();
            attachedTexture = null;
            reportSurfaceFailure(failure);
            return;
        }

        Listener current = listener;
        if (current != null) current.onSurfaceAttached();
        resumeIfReady();
    }

    @Override
    public void onSurfaceTextureSizeChanged(
            @NonNull SurfaceTexture surfaceTexture, int width, int height) {
        // TextureView manages buffer dimensions; the Surface identity is unchanged.
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surfaceTexture) {
        if (attachedTexture == surfaceTexture) {
            pauseIfPlaying();
            clearAndReleaseSurface();
        }
        return true;
    }

    @Override
    public void onHostPause() {
        pauseIfPlaying();
    }

    @Override
    public void onHostResume() {
        resumeIfReady();
    }

    @Override
    public void dispose() {
        if (disposed) return;
        disposed = true;
        resumeAfterLifecyclePause = false;
        textureView.setSurfaceTextureListener(null);
        try {
            clearAndReleaseSurface();
        } finally {
            // Even if clearSurface reports an error, never leave a detached host child behind.
            videoView.detachEngineTextureView(textureView);
        }
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surfaceTexture) {
        // No per-frame work belongs on the UI thread.
    }

    private void pauseIfPlaying() {
        if (disposed || resumeAfterLifecyclePause) return;
        try {
            if (port.snapshot().isPlaying()) {
                resumeAfterLifecyclePause = true;
                port.pause();
                videoView.pauseDanmakuForEngine();
            }
        } catch (IllegalStateException ignored) {
            // The coordinator may already be releasing this session.
        }
    }

    private void resumeIfReady() {
        if (disposed || !resumeAfterLifecyclePause) return;
        Surface current = surface;
        if (current == null || !current.isValid()) return;
        resumeAfterLifecyclePause = false;
        try {
            port.play();
            videoView.resumeDanmakuForEngine();
        } catch (IllegalStateException failure) {
            reportSurfaceFailure(failure);
        }
    }

    private void clearAndReleaseSurface() {
        Surface current = surface;
        surface = null;
        attachedTexture = null;
        if (current == null) return;
        try {
            port.clearSurface();
        } catch (IllegalStateException ignored) {
            // Engine release clears its output before releasing the player.
        } catch (RuntimeException failure) {
            reportSurfaceFailure(failure);
        } finally {
            current.release();
        }
    }

    private void reportSurfaceFailure(@NonNull RuntimeException failure) {
        surfaceAttachFailure = failure;
        Listener current = listener;
        if (current != null) current.onSurfaceAttachFailed(failure);
    }
}
