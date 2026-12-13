package com.github.tvbox.osc.util;

import android.content.Context;
import android.os.Handler;

import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import androidx.media3.exoplayer.DefaultRenderersFactory;

/** DefaultRenderersFactory factory with behavior-preserving downstream observation wrappers. */
@UnstableApi
public final class PlaybackTracingDefaultRenderersFactory extends DefaultRenderersFactory {
    public PlaybackTracingDefaultRenderersFactory(Context context) { super(context); }

    @Override
    public Renderer[] createRenderers(Handler eventHandler,
                                      VideoRendererEventListener videoRendererEventListener,
                                      AudioRendererEventListener audioRendererEventListener,
                                      TextOutput textRendererOutput,
                                      MetadataOutput metadataRendererOutput) {
        Renderer[] renderers = super.createRenderers(eventHandler, videoRendererEventListener,
                audioRendererEventListener, textRendererOutput, metadataRendererOutput);
        return PlaybackTracingRenderer.wrapAll(renderers);
    }
}
