package com.github.tvbox.osc.playback.debug;

import android.view.Surface;

import com.github.tvbox.osc.playback.contract.PlaybackControlPort;
import com.github.tvbox.osc.playback.contract.PlaybackRequest;
import com.github.tvbox.osc.playback.contract.PlaybackSnapshot;
import com.github.tvbox.osc.playback.controller.DebugVodControllerEventAdapter;

import org.junit.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DebugVodPlaybackSessionCoordinatorTest {
    @Test
    public void replacementIsCreatedOnlyAfterRealPortReleaseCallback() {
        RecordingEvents events = new RecordingEvents();
        DebugVodControllerEventAdapter adapter = new DebugVodControllerEventAdapter(events);
        FakeFactory factory = new FakeFactory();
        DebugVodPlaybackSessionCoordinator coordinator =
                new DebugVodPlaybackSessionCoordinator(factory, adapter, null);

        coordinator.startOrReplace();
        FakePort first = factory.ports.get(0);
        long firstId = coordinator.currentSessionId();
        assertEquals(1, factory.ports.size());

        coordinator.startOrReplace();
        assertEquals(1, first.releaseCalls);
        assertTrue(coordinator.isReleasePending());
        assertEquals("No second port before onReleased", 1, factory.ports.size());

        first.completeRelease();

        assertEquals(2, factory.ports.size());
        assertTrue(coordinator.currentSessionId() > firstId);
        assertNotNull(coordinator.currentPort());
        assertFalse(coordinator.isReleasePending());
    }

    @Test
    public void oldPortCallbacksAreIgnoredAfterReplacement() {
        RecordingEvents events = new RecordingEvents();
        DebugVodControllerEventAdapter adapter = new DebugVodControllerEventAdapter(events);
        FakeFactory factory = new FakeFactory();
        DebugVodPlaybackSessionCoordinator coordinator =
                new DebugVodPlaybackSessionCoordinator(factory, adapter, null);

        coordinator.startOrReplace();
        FakePort first = factory.ports.get(0);
        coordinator.startOrReplace();
        first.completeRelease();
        FakePort second = factory.ports.get(1);

        first.snapshot = createSnapshot(PlaybackSnapshot.State.READY, false);
        first.emitSnapshot();
        second.snapshot = createSnapshot(PlaybackSnapshot.State.READY, false);
        second.emitSnapshot();

        assertEquals(1, events.preparedCount);
    }

    @Test
    public void terminalReleaseDoesNotCreateReplacement() {
        RecordingEvents events = new RecordingEvents();
        DebugVodControllerEventAdapter adapter = new DebugVodControllerEventAdapter(events);
        FakeFactory factory = new FakeFactory();
        DebugVodPlaybackSessionCoordinator coordinator =
                new DebugVodPlaybackSessionCoordinator(factory, adapter, null);

        coordinator.startOrReplace();
        FakePort first = factory.ports.get(0);
        coordinator.release();
        first.completeRelease();

        assertEquals(1, factory.ports.size());
        assertNull(coordinator.currentPort());
        assertFalse(coordinator.isReleasePending());
    }

    private static PlaybackSnapshot createSnapshot(
            PlaybackSnapshot.State state, boolean playing) {
        return new PlaybackSnapshot(state, 0L, 0L, 10_000L, playing);
    }

    private static final class RecordingEvents
            implements DebugVodControllerEventAdapter.Listener {
        int preparedCount;
        @Override public void onStateChanged(int legacyState) { }
        @Override public void prepared() { preparedCount++; }
        @Override public void playStarted() { }
        @Override public void playNext(boolean removeProgress) { }
        @Override public void errReplay() { }
    }

    private static final class FakeFactory
            implements DebugVodPlaybackSessionCoordinator.PortFactory {
        final List<FakePort> ports = new ArrayList<>();
        @Override
        public PlaybackControlPort create() {
            FakePort port = new FakePort();
            ports.add(port);
            return port;
        }
    }

    private static final class FakePort implements PlaybackControlPort {
        Listener listener;
        int releaseCalls;
        PlaybackSnapshot snapshot = createSnapshot(PlaybackSnapshot.State.IDLE, false);

        @Override public void setListener(Listener listener) { this.listener = listener; }
        @Override public void prepare(PlaybackRequest request) { }
        @Override public void play() { }
        @Override public void pause() { }
        @Override public void seekTo(long positionMs) { }
        @Override public void setPlaybackSpeed(float speed) { }
        @Override public float playbackSpeed() { return 1.0f; }
        @Override public void stop() { }
        @Override public void attachSurface(Surface surface) { }
        @Override public void clearSurface() { }
        @Override public PlaybackSnapshot snapshot() { return snapshot; }
        @Override public void release() { releaseCalls++; }

        void completeRelease() {
            if (listener != null) listener.onReleased();
        }

        void emitSnapshot() {
            if (listener != null) listener.onSnapshotChanged(snapshot);
        }
    }
}
