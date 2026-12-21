package com.github.tvbox.osc.playback.debug;

import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.playback.contract.PlaybackControlPort;

/**
 * Debug-only TextureView/Surface owner for the isolated VOD engine.
 *
 * attach() must be called only after the caller has captured any legacy
 * playback position needed for rollback. It releases the old Doikki render
 * target without releasing the DanmakuView or removing the controller.
 */
public final class DebugVodSurfaceHost implements TextureView.SurfaceTextureListener, DebugVodPlaybackSessionCoordinator.SurfaceHost {
    private final MyVideoView videoView;
    private final PlaybackControlPort port;
    private final TextureView textureView;

    private Surface surface;
    @Nullable private SurfaceTexture attachedTexture;
    @Nullable private Listener listener;
    @Nullable private RuntimeException surfaceAttachFailure;
    private boolean disposed;
    private boolean resumeAfterLifecyclePause;
    private boolean resumeAfterLifecyclePause;

    public interface Listener {
        void onSurfaceAttached();

        void onSurfaceAttachFailed(@NonNull RuntimeException failure);
    }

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
        this.textureView = new TextureView(videoView.getContext());
        this.textureView.setOpaque(false);
        this.textureView.setSurfaceTextureListener(this);

        // BaseVideoView.release() removes only its render target and player;
        // calling MyVideoView.release() here would also release DanmakuView.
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

    /**
     * Detach the engine Surface before releasing the host view. Call this
     * before PlaybackControlPort.release() during normal teardown.
     */
    public void dispose() {
        if (disposed) return;
        disposed = true;
        resumeAfterLifecyclePause = false;
        textureView.setSurfaceTextureListener(null);
        try {
            clearAndReleaseSurface();
        } finally {
            videoView.detachEngineTextureView(textureView);
        }
    }

    @Override
    public void onSurfaceTextureAvailable(
            @NonNull SurfaceTexture surfaceTexture, int width, int height) {
        if (disposed) return;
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
            surfaceAttachFailure = failure;
            attachedTexture = null;
            Listener current = listener;
            if (current != null) current.onSurfaceAttachFailed(failure);
            return;
        }
        Listener current = listener;
        if (current != null) current.onSurfaceAttached();
        if (resumeAfterLifecyclePause && !disposed) {
            resumeAfterLifecyclePause = false;
            port.play();
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(
            @NonNull SurfaceTexture surfaceTexture, int width, int height) {
        // Media3 receives the same Surface; TextureView handles buffer sizing.
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surfaceTexture) {
        if (attachedTexture == surfaceTexture) clearAndReleaseSurface();
        return true;
    }

    @Override
    public void onHostPause() {
        if (disposed || resumeAfterLifecyclePause) return;
        try {
            if (port.snapshot().isPlaying()) {
                resumeAfterLifecyclePause = true;
                port.pause();
            }
        } catch (IllegalStateException ignored) {
            // The coordinator may already be releasing this session.
        }
    }

    @Override
    public void onHostResume() {
        if (disposed || !resumeAfterLifecyclePause) return;
        if (surface != null && surface.isValid()) {
            resumeAfterLifecyclePause = false;
            port.play();
        }
        // If the TextureView is being recreated, onSurfaceTextureAvailable resumes it.
    }

    public boolean isOverlayStructureIntact() {
        return !disposed && videoView.isEngineOverlayStructureIntact(textureView);
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surfaceTexture) {
        // No per-frame work belongs on the UI thread.
    }

    private void clearAndReleaseSurface() {
        Surface current = surface;
        surface = null;
        attachedTexture = null;
        if (current == null) return;
        try {
            port.clearSurface();
        } catch (IllegalStateException ignored) {
            // Engine may already be in its asynchronous release sequence.
        } catch (RuntimeException failure) {
            surfaceAttachFailure = failure;
            Listener currentListener = listener;
            if (currentListener != null) currentListener.onSurfaceAttachFailed(failure);
        } finally {
            current.release();
        }
    }
}
