package com.qilin.fongmimedia3compat;

import android.content.Context;

import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.ui.PlayerView;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory;

/**
 * Compile-time compatibility probe only. It does not create a player
 * or change QilinTV playback behavior.
 */
public final class Media3CompatibilityProbe {
    private Media3CompatibilityProbe() {}

    public static Class<?>[] referencedApi(Context context) {
        DefaultRenderersFactory renderers = new NextRenderersFactory(context);
        return new Class<?>[] {
            MediaItem.class,
            DefaultLoadControl.class,
            ExoPlayer.class,
            HlsMediaSource.Factory.class,
            OkHttpDataSource.Factory.class,
            PlayerView.class,
            renderers.getClass()
        };
    }
}
