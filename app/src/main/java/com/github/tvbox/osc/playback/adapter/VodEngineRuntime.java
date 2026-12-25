package com.github.tvbox.osc.playback.adapter;

import android.content.Context;

import androidx.media3.exoplayer.source.MediaSource;

import com.qilin.playback.engine.media3.VodMediaSourceFactory;
import com.qilin.playback.engine.media3.VodPlaybackLifecycleListener;
import com.qilin.playback.engine.vod.VodRequest;

import java.util.Map;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;

/** App-side bridge to the process-wide Engine read coordinator and shared buffer. */
final class VodEngineRuntime {
    private VodEngineRuntime() { }

    static VodRequest createRequest(Context context, String url, Map<String, String> headers) {
        return ExoMediaSourceHelper.getInstance(context).createVodRequest(url, headers);
    }

    static VodMediaSourceFactory createMediaSourceFactory(
            Context context, VodRequest request, VodPlaybackLifecycleListener lifecycleListener) {
        return ExoMediaSourceHelper.getInstance(context)
                .createVodMediaSourceFactory(request, lifecycleListener);
    }
}
