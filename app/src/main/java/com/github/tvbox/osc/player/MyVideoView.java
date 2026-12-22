package com.github.tvbox.osc.player;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.base.App;

import master.flame.danmaku.controller.DrawHandler;
import master.flame.danmaku.danmaku.model.BaseDanmaku;
import master.flame.danmaku.danmaku.model.DanmakuTimer;
import master.flame.danmaku.ui.widget.DanmakuView;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.VideoView;
import xyz.doikki.videoplayer.player.ProgressManager;

public class MyVideoView extends VideoView implements DrawHandler.Callback {
    private DanmakuView danmuView;
    private int legacyRenderVisibility = View.VISIBLE;
    private boolean legacyRenderHidden;

    public MyVideoView(@NonNull Context context) {
        super(context, null);
    }

    public MyVideoView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs, 0);
    }

    public MyVideoView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public AbstractPlayer getMediaPlayer() {
        return mMediaPlayer;
    }

    public int[] getVideoSize(){
        return mVideoSize;
    }

    @Override
    public void seekTo(long pos) {
        super.seekTo(pos);
        if (haveDanmu()) danmuView.seekTo(pos);
    }

    @Override
    public void resume() {
        super.resume();
        if (haveDanmu()) danmuView.resume();
    }

    @Override
    public void start() {
        super.start();
        if (haveDanmu()) danmuView.resume();
    }

    @Override
    public void pause() {
        super.pause();
        if (haveDanmu()) danmuView.pause();
    }

    @Override
    public void stopPlay() {
        super.stopPlay();
        if (haveDanmu()) danmuView.stop();
    }

    @Override
    public void release() {
        restoreLegacyRenderViewAfterEngine();
        super.release();
        if (haveDanmu()) danmuView.release();
    }


    /**
     * Release only the legacy Doikki player/render target while retaining this
     * view, its controller child, and the DanmakuView owned by this subclass.
     *
     * The caller must capture the legacy playback position before invoking
     * this method because BaseVideoView.release() resets its internal position.
     */
    /**
     * Release Doikki and its danmaku view without allowing its stale position
     * to overwrite the newer Media3 fallback position already persisted by the host.
     */
    public void releaseWithoutSavingProgress() {
        restoreLegacyRenderViewAfterEngine();
        ProgressManager previousManager = mProgressManager;
        mProgressManager = null;
        try {
            super.release();
            if (haveDanmu()) danmuView.release();
        } finally {
            mProgressManager = previousManager;
        }
    }

    public void releaseLegacyPlayerPreservingDanmaku() {
        restoreLegacyRenderViewAfterEngine();
        super.release();
    }

    /**
     * Keep the Doikki player instance alive for fallback while preventing its
     * old render view from covering the Debug Media3 output.
     */
    public void hideLegacyRenderViewForEngine() {
        if (mRenderView == null || mRenderView.getView() == null) return;
        if (!legacyRenderHidden) {
            legacyRenderVisibility = mRenderView.getView().getVisibility();
            legacyRenderHidden = true;
        }
        mRenderView.getView().setVisibility(View.INVISIBLE);
    }

    /** Restore the retained Doikki render target when Media3 is abandoned. */
    public void restoreLegacyRenderViewAfterEngine() {
        if (!legacyRenderHidden) return;
        if (mRenderView != null && mRenderView.getView() != null) {
            mRenderView.getView().setVisibility(legacyRenderVisibility);
        }
        legacyRenderHidden = false;
        legacyRenderVisibility = View.VISIBLE;
    }

    /**
     * Insert a host-owned TextureView below the existing controller inside
     * Doikki's player container. This keeps controller controls above video
     * while the separate DanmakuView remains an overlay above both.
     */
    public void attachEngineTextureView(@NonNull TextureView textureView) {
        if (textureView == null) throw new NullPointerException("textureView");
        if (textureView.getParent() != null) {
            throw new IllegalStateException("Engine TextureView already has a parent");
        }
        int controllerIndex = mVideoController == null
                ? mPlayerContainer.getChildCount()
                : mPlayerContainer.indexOfChild(mVideoController);
        if (controllerIndex < 0) controllerIndex = mPlayerContainer.getChildCount();
        mPlayerContainer.addView(
                textureView,
                controllerIndex,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public void detachEngineTextureView(@NonNull TextureView textureView) {
        if (textureView != null && textureView.getParent() == mPlayerContainer) {
            mPlayerContainer.removeView(textureView);
        }
    }

    /** Verifies the engine view stays below the controller and retains the independent danmaku layer. */
    public boolean isEngineOverlayStructureIntact(@NonNull TextureView textureView) {
        if (textureView.getParent() != mPlayerContainer
                || mVideoController == null
                || mVideoController.getParent() != mPlayerContainer
                || danmuView == null
                || getParent() == null
                || danmuView.getParent() != getParent()) {
            return false;
        }
        int textureIndex = mPlayerContainer.indexOfChild(textureView);
        int controllerIndex = mPlayerContainer.indexOfChild(mVideoController);
        ViewGroup outerParent = (ViewGroup) getParent();
        return textureIndex >= 0
                && controllerIndex > textureIndex
                && outerParent.indexOfChild(danmuView) > outerParent.indexOfChild(this);
    }


    private boolean haveDanmu() {
        return danmuView != null && danmuView.isPrepared();
    }

    public void setDanmuView(DanmakuView view) {
        view.setCallback(this);
        danmuView = view;
    }
    public DanmakuView getDanmuView() {
        return danmuView;
    }

    public void pauseDanmakuForEngine() {
        if (haveDanmu()) danmuView.pause();
    }

    public void resumeDanmakuForEngine() {
        if (haveDanmu()) danmuView.resume();
    }

    @Override
    public void prepared() {
        App.post(() -> {
            if (danmuView == null) return;
            if (isPlaying() && danmuView.isPrepared()) danmuView.start(getCurrentPosition());
        });
    }

    @Override
    public void updateTimer(DanmakuTimer timer) {

    }

    @Override
    public void danmakuShown(BaseDanmaku danmaku) {

    }

    @Override
    public void drawingFinished() {

    }
}
