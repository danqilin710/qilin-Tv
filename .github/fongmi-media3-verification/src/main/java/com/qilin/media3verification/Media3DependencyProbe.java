package com.qilin.media3verification;

import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.hls.HlsMediaSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.ui.PlayerView;

/**
 * Compile-time API probe only. It does not create a player or alter QilinTV playback.
 */
public final class Media3DependencyProbe {
    private Media3DependencyProbe() {}

    public static Class<?>[] referencedApi() {
        return new Class<?>[] {
            MediaItem.class,
            DefaultLoadControl.class,
            ExoPlayer.class,
            HlsMediaSource.Factory.class,
            OkHttpDataSource.Factory.class,
            PlayerView.class
        };
    }
}
