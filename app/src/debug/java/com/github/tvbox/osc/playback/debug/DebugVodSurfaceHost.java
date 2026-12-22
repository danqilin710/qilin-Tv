package com.github.tvbox.osc.playback.debug;

import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;

/** Debug-only TextureView and Surface owner for one VOD playback session. */
public final class DebugVodSurfaceHost
        implements TextureView.SurfaceTextureListener, DebugVodPlaybackSessionCoordinator.SurfaceHost {
    private static final String TAG = "QilinVodSurfaceHost";
    public interface Listener {
        void onSurfaceAttached();
        void onSurfaceAttachFailed(@NonNull RuntimeException failure);
    }

    private final MyVideoView videoView;
    private final PlaybackControlPort port;
    private TextureView textureView;

    @Nullable private Surface surface;
    @Nullable private SurfaceTexture attachedTexture;
    @Nullable private Listener listener;
    @Nullable private RuntimeException surfaceAttachFailure;
    private boolean disposed;
    private boolean resumeAfterLifecyclePause;
    private boolean hostPaused;
    private boolean legacyPlayerReleased;
    private int surfaceAttachCount;
    private int surfaceReleaseCount;
    private int lastTransformVideoWidth;
    private int lastTransformVideoHeight;
    private int lastTransformViewWidth;
    private int lastTransformViewHeight;
    private int hostPauseCount;
    private int hostResumeCount;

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
        textureView = createTextureView();

        // Keep Doikki alive until the new Engine has accepted a valid Surface.
        videoView.attachEngineTextureView(textureView);
        Log.i(TAG, "overlay_structure_intact="
                + videoView.isEngineOverlayStructureIntact(textureView));
    }

    public TextureView textureView() {
        return textureView;
    }

    @Nullable
    public RuntimeException surfaceAttachFailure() {
        return surfaceAttachFailure;
    }

    public boolean isSurfaceAttached() {
        return surface != null && surface.isValid();
    }

    public boolean wasLegacyPlayerReleased() {
        return legacyPlayerReleased;
    }

    public int surfaceAttachCount() {
        return surfaceAttachCount;
    }

    public int surfaceReleaseCount() {
        return surfaceReleaseCount;
    }

    public int hostPauseCount() {
        return hostPauseCount;
    }

    public int hostResumeCount() {
        return hostResumeCount;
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
            surfaceAttachCount++;
            surfaceAttachFailure = null;
            Log.i(TAG, "surface_attached count=" + surfaceAttachCount
                    + " texture=" + System.identityHashCode(surfaceTexture));

            // Keep the paused Doikki player alive as a Debug-only fallback.
            // Surface attachment is not proof that Media3 can decode the media.
        } catch (RuntimeException failure) {
            if (surface == next) {
                // attachSurface succeeded but legacy handoff failed; undo the new binding.
                clearAndReleaseSurface();
            } else {
                next.release();
            }
            attachedTexture = null;
            reportSurfaceFailure(failure);
            return;
        }

        Listener current = listener;
        if (current != null) {
            try {
                current.onSurfaceAttached();
            } catch (RuntimeException callbackFailure) {
                reportSurfaceFailure(callbackFailure);
            }
        }
        resumeIfReady();
    }

    @Override
    public void onSurfaceTextureSizeChanged(
            @NonNull SurfaceTexture surfaceTexture, int width, int height) {
        // TextureView manages buffer dimensions; the Surface identity is unchanged.
        applyVideoAspectFit();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surfaceTexture) {
        Log.i(TAG, "surface_destroyed texture=" + System.identityHashCode(surfaceTexture));
        if (attachedTexture == surfaceTexture) {
            pauseIfPlaying();
            clearAndReleaseSurface();
        }
        return true;
    }

    @Override
    public void onHostPause() {
        hostPaused = true;
        hostPauseCount++;
        Log.i(TAG, "activity_pause count=" + hostPauseCount);
        pauseIfPlaying();
    }

    @Override
    public void onHostResume() {
        hostPaused = false;
        hostResumeCount++;
        Log.i(TAG, "activity_resume count=" + hostResumeCount);
        resumeIfReady();
    }

    @Override
    public void dispose() {
        if (disposed) return;
        disposed = true;
        resumeAfterLifecyclePause = false;
        Log.i(TAG, "host_dispose attached=" + isSurfaceAttached()
                + " attachCount=" + surfaceAttachCount
                + " releaseCount=" + surfaceReleaseCount);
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
        // Apply only when video or view dimensions change; no per-frame matrix churn.
        applyVideoAspectFit();
    }

    public void recreateTextureViewForTest() {
        if (disposed) return;
        pauseIfPlaying();
        clearAndReleaseSurface();
        TextureView oldView = textureView;
        videoView.detachEngineTextureView(oldView);
        oldView.setSurfaceTextureListener(null);
        resetVideoAspectFitCache();
        TextureView replacement = createTextureView();
        textureView = replacement;
        videoView.attachEngineTextureView(replacement);
        Log.i(TAG, "texture_view_recreated");
    }

    public String diagnostics() {
        return "surfaceAttach=" + surfaceAttachCount
                + " surfaceRelease=" + surfaceReleaseCount
                + " activityPause=" + hostPauseCount
                + " activityResume=" + hostResumeCount
                + " surfaceAttached=" + isSurfaceAttached()
                + " legacyReleased=" + legacyPlayerReleased
                + " overlayIntact=" + isOverlayStructureIntact();
    }

    private TextureView createTextureView() {
        TextureView view = new TextureView(videoView.getContext());
        view.setOpaque(true);
        view.setSurfaceTextureListener(this);
        view.addOnLayoutChangeListener((changed, left, top, right, bottom,
                                        oldLeft, oldTop, oldRight, oldBottom) -> applyVideoAspectFit());
        return view;
    }

    /**
     * Keep the decoded video aspect ratio inside the host viewport.
     * The TextureView itself remains full-size so the controller overlay and
     * touch target are unchanged; only the video texture is letterboxed.
     */
    private void applyVideoAspectFit() {
        TextureView view = textureView;
        if (view == null) return;
        int viewWidth = view.getWidth();
        int viewHeight = view.getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) return;

        PlaybackSnapshot snapshot;
        try {
            snapshot = port.snapshot();
        } catch (RuntimeException unavailable) {
            return;
        }
        int videoWidth = snapshot.videoWidth();
        int videoHeight = snapshot.videoHeight();
        if (videoWidth <= 0 || videoHeight <= 0) return;

        if (videoWidth == lastTransformVideoWidth
                && videoHeight == lastTransformVideoHeight
                && viewWidth == lastTransformViewWidth
                && viewHeight == lastTransformViewHeight) {
            return;
        }

        float videoAspect = (float) videoWidth / (float) videoHeight;
        float viewAspect = (float) viewWidth / (float) viewHeight;
        float scaleX = 1.0f;
        float scaleY = 1.0f;
        if (videoAspect < viewAspect) {
            scaleX = videoAspect / viewAspect;
        } else if (videoAspect > viewAspect) {
            scaleY = viewAspect / videoAspect;
        }

        Matrix transform = new Matrix();
        transform.setScale(scaleX, scaleY, viewWidth / 2.0f, viewHeight / 2.0f);
        view.setTransform(transform);

        lastTransformVideoWidth = videoWidth;
        lastTransformVideoHeight = videoHeight;
        lastTransformViewWidth = viewWidth;
        lastTransformViewHeight = viewHeight;
        Log.i(TAG, "video_aspect_fit video=" + videoWidth + "x" + videoHeight
                + " viewport=" + viewWidth + "x" + viewHeight
                + " scaleX=" + scaleX + " scaleY=" + scaleY);
    }

    private void resetVideoAspectFitCache() {
        lastTransformVideoWidth = 0;
        lastTransformVideoHeight = 0;
        lastTransformViewWidth = 0;
        lastTransformViewHeight = 0;
    }

    private void pauseIfPlaying() {
        if (disposed || resumeAfterLifecyclePause) return;
        try {
            PlaybackSnapshot snapshot = port.snapshot();
            if (snapshot.isPlayWhenReady()
                    && (snapshot.state() == PlaybackSnapshot.State.BUFFERING
                        || snapshot.state() == PlaybackSnapshot.State.READY)) {
                resumeAfterLifecyclePause = true;
                port.pause();
                videoView.pauseDanmakuForEngine();
            }
        } catch (IllegalStateException ignored) {
            // The coordinator may already be releasing this session.
        }
    }

    private void resumeIfReady() {
        if (disposed || hostPaused || !resumeAfterLifecyclePause) return;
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
            surfaceReleaseCount++;
            Log.i(TAG, "surface_released count=" + surfaceReleaseCount);
        }
    }

    private void reportSurfaceFailure(@NonNull RuntimeException failure) {
        surfaceAttachFailure = failure;
        Listener current = listener;
        if (current != null) {
            try {
                current.onSurfaceAttachFailed(failure);
            } catch (RuntimeException callbackFailure) {
                Log.e(TAG, "Surface failure listener threw", callbackFailure);
            }
        }
    }
}
