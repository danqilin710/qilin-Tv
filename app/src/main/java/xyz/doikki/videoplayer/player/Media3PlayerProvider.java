package xyz.doikki.videoplayer.player;

import androidx.media3.common.Player;

/** Exposes the Media3 Player owned by a standalone playback engine. */
public interface Media3PlayerProvider {
    Player getMedia3Player();
}
