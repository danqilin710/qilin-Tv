package com.github.tvbox.osc.playback.controller;

import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import xyz.doikki.videoplayer.player.VideoView;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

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

    private long session() {
        return adapter.currentSessionId();
    }

    private long releaseAndBeginNextSession() {
        long oldSession = session();
        assertTrue(adapter.onSessionReleaseStarted(oldSession));
        assertTrue(adapter.onSessionReleased(oldSession));
        return adapter.beginNewSession();
    }

    @Test
    public void repeatedReadyDispatchesPreparedOnlyOnce() {
        adapter.onSnapshotChanged(session(), snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(session(), snapshot(PlaybackSnapshot.State.READY, false));

        assertEquals(1, listener.preparedCount);
        assertEquals(0, listener.playStartedCount);
        assertEquals(VideoView.STATE_PREPARED, listener.lastState);
    }

    @Test
    public void pauseAndResumeAfterFirstFrameDoNotRepeatPlayStarted() {
        long id = session();
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(id, snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.READY, true));

        assertEquals(1, listener.preparedCount);
        assertEquals(1, listener.playStartedCount);
        assertEquals(VideoView.STATE_PLAYING, listener.lastState);
    }

    @Test
    public void errorCallbackAndErrorSnapshotDispatchErrReplayOnce() {
        long id = session();
        adapter.onError(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.ERROR, false));

        assertEquals(1, listener.errReplayCount);
        assertEquals(VideoView.STATE_ERROR, listener.lastState);
    }

    @Test
    public void repeatedEndedDispatchesPlayNextOnce() {
        long id = session();
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.ENDED, false));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(1, listener.playNextCount);
        assertEquals(Boolean.TRUE, listener.lastRemoveProgress);
        assertEquals(VideoView.STATE_PLAYBACK_COMPLETED, listener.lastState);
    }

    @Test
    public void newMediaItemInSameSessionAllowsOneShotEventsAgain() {
        long id = session();
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(id, snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.ENDED, false));

        adapter.onNewItem();
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(id, snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(2, listener.preparedCount);
        assertEquals(2, listener.playStartedCount);
        assertEquals(2, listener.playNextCount);
    }

    @Test
    public void cannotBeginNewMediaItemWhileSessionIsReleasing() {
        long id = session();
        assertTrue(adapter.onSessionReleaseStarted(id));
        assertThrows(IllegalStateException.class, () -> adapter.onNewItem());
    }

    @Test
    public void newSessionAllowsEachOneShotEventAgain() {
        long first = session();
        adapter.onSnapshotChanged(first, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(first, snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onError(first, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(first, snapshot(PlaybackSnapshot.State.ENDED, false));

        long second = releaseAndBeginNextSession();
        assertTrue(second > first);
        adapter.onSnapshotChanged(second, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onFirstFrameRendered(second, snapshot(PlaybackSnapshot.State.READY, true));
        adapter.onError(second, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(second, snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(2, listener.preparedCount);
        assertEquals(2, listener.playStartedCount);
        assertEquals(2, listener.errReplayCount);
        assertEquals(2, listener.playNextCount);
    }

    @Test
    public void staleReadyFromPreviousSessionIsIgnored() {
        long oldSession = session();
        long newSession = releaseAndBeginNextSession();

        adapter.onSnapshotChanged(oldSession, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(newSession, snapshot(PlaybackSnapshot.State.READY, false));

        assertEquals(1, listener.preparedCount);
        assertEquals(VideoView.STATE_PREPARED, listener.lastState);
    }

    @Test
    public void staleErrorFromPreviousSessionIsIgnored() {
        long oldSession = session();
        long newSession = releaseAndBeginNextSession();

        adapter.onError(oldSession, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(oldSession, snapshot(PlaybackSnapshot.State.ERROR, false));
        adapter.onError(newSession, snapshot(PlaybackSnapshot.State.READY, false));

        assertEquals(1, listener.errReplayCount);
        assertEquals(VideoView.STATE_ERROR, listener.lastState);
    }

    @Test
    public void staleEndedFromPreviousSessionIsIgnored() {
        long oldSession = session();
        long newSession = releaseAndBeginNextSession();

        adapter.onSnapshotChanged(oldSession, snapshot(PlaybackSnapshot.State.ENDED, false));
        adapter.onSnapshotChanged(newSession, snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(1, listener.playNextCount);
        assertEquals(VideoView.STATE_PLAYBACK_COMPLETED, listener.lastState);
    }

    @Test
    public void callbacksAreIgnoredAsSoonAsReleaseStarts() {
        long id = session();
        assertTrue(adapter.onSessionReleaseStarted(id));

        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onError(id, snapshot(PlaybackSnapshot.State.READY, false));
        adapter.onSnapshotChanged(id, snapshot(PlaybackSnapshot.State.ENDED, false));

        assertEquals(0, listener.preparedCount);
        assertEquals(0, listener.errReplayCount);
        assertEquals(0, listener.playNextCount);
    }

    @Test
    public void cannotBeginNextSessionBeforeReleaseCompletes() {
        long oldSession = session();
        assertThrows(IllegalStateException.class, () -> adapter.beginNewSession());

        assertTrue(adapter.onSessionReleaseStarted(oldSession));
        assertThrows(IllegalStateException.class, () -> adapter.beginNewSession());

        assertTrue(adapter.onSessionReleased(oldSession));
        long newSession = adapter.beginNewSession();
        assertTrue(newSession > oldSession);
    }

    @Test
    public void releaseAcknowledgementMustMatchActiveSessionAndBeUnique() {
        long id = session();
        assertFalse(adapter.onSessionReleased(id));
        assertFalse(adapter.onSessionReleaseStarted(id + 1));
        assertTrue(adapter.onSessionReleaseStarted(id));
        assertFalse(adapter.onSessionReleased(id + 1));
        assertTrue(adapter.onSessionReleased(id));
        assertFalse(adapter.onSessionReleased(id));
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
