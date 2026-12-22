package com.github.tvbox.osc.playback.contract;

import org.junit.Before;
import org.junit.Test;

import xyz.doikki.videoplayer.player.VideoView;

import static org.junit.Assert.*;

public class PlaybackStateMapperTest {
    private PlaybackStateMapper mapper;

    @Before public void setUp() {
        mapper = new PlaybackStateMapper();
        mapper.resetForNewItem();
    }

    private PlaybackSnapshot snapshot(PlaybackSnapshot.State state, boolean playing) {
        return new PlaybackSnapshot(state, 1000L, 2000L, 10000L, playing);
    }

    @Test public void readyDispatchesPreparedOnceAndWaitsForFirstFrame() {
        PlaybackStateMapper.Transition first = mapper.map(snapshot(PlaybackSnapshot.State.READY, false));
        PlaybackStateMapper.Transition repeated = mapper.map(snapshot(PlaybackSnapshot.State.READY, false));
        assertEquals(VideoView.STATE_PREPARED, first.legacyState());
        assertTrue(first.shouldDispatchPrepared());
        assertFalse(first.shouldDispatchFirstFrame());
        assertFalse(repeated.shouldDispatchPrepared());
    }

    @Test public void firstFrameIsIndependentAndPauseResumeDoesNotRepeatIt() {
        mapper.map(snapshot(PlaybackSnapshot.State.READY, false));
        PlaybackStateMapper.Transition frame = mapper.onFirstFrame(snapshot(PlaybackSnapshot.State.READY, true));
        assertEquals(VideoView.STATE_PLAYING, frame.legacyState());
        assertTrue(frame.shouldDispatchFirstFrame());
        PlaybackStateMapper.Transition paused = mapper.map(snapshot(PlaybackSnapshot.State.READY, false));
        PlaybackStateMapper.Transition resumed = mapper.map(snapshot(PlaybackSnapshot.State.READY, true));
        assertEquals(VideoView.STATE_PAUSED, paused.legacyState());
        assertEquals(VideoView.STATE_PLAYING, resumed.legacyState());
        assertFalse(paused.shouldDispatchFirstFrame());
        assertFalse(resumed.shouldDispatchFirstFrame());
    }

    @Test public void endedDispatchesOnlyOnce() {
        PlaybackStateMapper.Transition first = mapper.map(snapshot(PlaybackSnapshot.State.ENDED, false));
        PlaybackStateMapper.Transition repeated = mapper.map(snapshot(PlaybackSnapshot.State.ENDED, false));
        assertTrue(first.shouldDispatchCompleted());
        assertFalse(repeated.shouldDispatchCompleted());
        assertEquals(VideoView.STATE_PLAYBACK_COMPLETED, repeated.legacyState());
    }

    @Test public void errorCallbackAndSnapshotShareOneGate() {
        PlaybackStateMapper.Transition callback = mapper.onError(snapshot(PlaybackSnapshot.State.READY, false));
        PlaybackStateMapper.Transition state = mapper.map(snapshot(PlaybackSnapshot.State.ERROR, false));
        assertTrue(callback.shouldDispatchError());
        assertFalse(state.shouldDispatchError());
        assertEquals(VideoView.STATE_ERROR, state.legacyState());
    }

    @Test public void releasedMapsToIdleWithoutErrorOrCompletion() {
        PlaybackStateMapper.Transition released = mapper.map(snapshot(PlaybackSnapshot.State.RELEASED, false));
        assertEquals(VideoView.STATE_IDLE, released.legacyState());
        assertFalse(released.shouldDispatchError());
        assertFalse(released.shouldDispatchCompleted());
    }

    @Test public void selectingNextItemResetsOneShotEvents() {
        mapper.map(snapshot(PlaybackSnapshot.State.READY, false));
        mapper.onFirstFrame(snapshot(PlaybackSnapshot.State.READY, true));
        mapper.map(snapshot(PlaybackSnapshot.State.ENDED, false));
        mapper.resetForNewItem();
        PlaybackStateMapper.Transition next = mapper.map(snapshot(PlaybackSnapshot.State.READY, false));
        assertTrue(next.shouldDispatchPrepared());
        assertFalse(next.shouldDispatchFirstFrame());
        assertTrue(mapper.map(snapshot(PlaybackSnapshot.State.ENDED, false)).shouldDispatchCompleted());
    }
}
