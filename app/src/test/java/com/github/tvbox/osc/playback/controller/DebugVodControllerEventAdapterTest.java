package com.github.tvbox.osc.playback.controller;

import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import xyz.doikki.videoplayer.player.VideoView;

import static org.junit.Assert.assertEquals;

public class DebugVodControllerEventAdapterTest {
    private RecordingListener listener;
    private DebugVodControllerEventAdapter adapter;

    @Before
    public void setUp() {
        listener = new RecordingListener();
        adapter = new DebugVodControllerEventAdapter(listener);
    }

    private PlaybackSnapshot snapshot(PlaybackSnapshot.State state, boolean playing) {
        return new PlaybackSnapshot(state, 1000L, 2000L, 10000L, playing);
    }

    @Test
    public void repeatedReadyDispatchesPreparedOnlyOnce() {
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, false));

        assertEquals(1, listener.preparedCount);
        assertEquals(0, listener.playStartedCount);
        assertEquals(VideoView.STATE_PREPARED, listener.lastState);
    }

    @Test
    public void pauseAndResumeAfterFirstFrameDoNotRepeatPlayStarted() {
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, true));

        assertEquals(1, listener.preparedCount);
        assertEquals(1, listener.playStartedCount);
        assertEquals(VideoView.STATE_PLAYING, listener.lastState);
    }

    @Test
    public void errorCallbackAndErrorSnapshotDispatchErrReplayOnce() {
        adapter.onError(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.ERROR, false));

        assertEquals(1, listener.errReplayCount);
        assertEquals(VideoView.STATE_ERROR, listener.lastState);
    }

    @Test
    public void repeatedEndedDispatchesPlayNextOnce() {
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.ENDED, false));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(1, listener.playNextCount);
        assertEquals(Boolean.TRUE, listener.lastRemoveProgress);
        assertEquals(VideoView.STATE_PLAYBACK_COMPLETED, listener.lastState);
    }

    @Test
    public void newItemAllowsEachOneShotEventAgain() {
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onError(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.ENDED, false));

        adapter.resetForNewItem();
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onError(snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(2, listener.preparedCount);
        assertEquals(2, listener.playStartedCount);
        assertEquals(2, listener.errReplayCount);
        assertEquals(2, listener.playNextCount);
    }

    private static final class RecordingListener
            implements DebugVodControllerEventAdapter.Listener {
        int lastState = VideoView.STATE_IDLE;
        int preparedCount;
        int playStartedCount;
        int playNextCount;
        int errReplayCount;
        Boolean lastRemoveProgress;
        final List<Integer> states = new ArrayList<>();

        @Override
        public void onStateChanged(int legacyState) {
            lastState = legacyState;
            states.add(legacyState);
        }

        @Override
        public void prepared() {
            preparedCount++;
        }

        @Override
        public void playStarted() {
            playStartedCount++;
        }

        @Override
        public void playNext(boolean removeProgress) {
            playNextCount++;
            lastRemoveProgress = removeProgress;
        }

        @Override
        public void errReplay() {
            errReplayCount++;
        }
    }
}
