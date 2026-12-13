package com.github.tvbox.osc.util;

import androidx.media3.exoplayer.source.SampleQueue;
import androidx.media3.exoplayer.source.SampleStream;

import java.lang.reflect.Array;
import java.lang.reflect.Field;

/**
 * Read-only snapshot of the actual Media3 HLS SampleQueue behind an HlsSampleStream.
 * Reflection is limited to locating the queue and reading its unread timestamp window.
 */
final class PlaybackSampleQueueProbe {
    private PlaybackSampleQueueProbe() {}

    static Snapshot capture(SampleStream stream, long sampledAtNs) {
        try {
            Object current = stream;
            Object wrapper = null;
            Object queueIndexValue = null;
            for (int depth = 0; depth < 4 && current != null; depth++) {
                wrapper = readOptionalField(current, "sampleStreamWrapper");
                queueIndexValue = readOptionalField(current, "sampleQueueIndex");
                if (wrapper != null && queueIndexValue instanceof Integer) break;
                Object next = readOptionalField(current, "stream");
                if (next == null || next == current) break;
                current = next;
            }
            if (wrapper == null || !(queueIndexValue instanceof Integer)) {
                return Snapshot.unsupported("not_hls_sample_stream", sampledAtNs);
            }

            int queueIndex = (Integer) queueIndexValue;
            Object queues = readField(wrapper, "sampleQueues");
            if (queues == null || !queues.getClass().isArray()
                    || queueIndex < 0 || queueIndex >= Array.getLength(queues)) {
                return Snapshot.unsupported("queue_unavailable", sampledAtNs);
            }
            Object candidate = Array.get(queues, queueIndex);
            if (!(candidate instanceof SampleQueue)) {
                return Snapshot.unsupported("queue_type_unavailable", sampledAtNs);
            }

            SampleQueue queue = (SampleQueue) candidate;
            synchronized (queue) {
                int readIndex = queue.getReadIndex();
                int writeIndex = queue.getWriteIndex();
                int remaining = writeIndex - readIndex;
                if (remaining < 0 || remaining > 100000) {
                    return Snapshot.unsupported("invalid_queue_indices", sampledAtNs);
                }
                if (remaining == 0) {
                    return new Snapshot(true, "ok", readIndex, writeIndex, 0,
                            -1L, -1L, 0L, sampledAtNs);
                }

                long[] timesUs = (long[]) readField(queue, "timesUs");
                int firstIndex = readIntField(queue, "relativeFirstIndex");
                int readPosition = readIntField(queue, "readPosition");
                int length = readIntField(queue, "length");
                int capacity = readIntField(queue, "capacity");
                if (timesUs == null || capacity <= 0 || timesUs.length < capacity
                        || readPosition < 0 || length < readPosition
                        || length - readPosition != remaining) {
                    return Snapshot.unsupported("timestamp_window_unavailable", sampledAtNs);
                }

                long minUs = Long.MAX_VALUE;
                long maxUs = Long.MIN_VALUE;
                for (int i = readPosition; i < length; i++) {
                    int relative = (firstIndex + i) % capacity;
                    long timeUs = timesUs[relative];
                    minUs = Math.min(minUs, timeUs);
                    maxUs = Math.max(maxUs, timeUs);
                }
                long durationUs = maxUs >= minUs ? maxUs - minUs : -1L;
                if (durationUs < 0L) durationUs = -1L;
                return new Snapshot(true, "ok", readIndex, writeIndex, remaining,
                        minUs, maxUs, durationUs, sampledAtNs);
            }
        } catch (Throwable ignored) {
            return Snapshot.unsupported("reflection_unavailable", sampledAtNs);
        }
    }

    private static Object readOptionalField(Object target, String name) throws Exception {
        try {
            return readField(target, name);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    private static Object readField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static int readIntField(Object target, String name) throws Exception {
        Object value = readField(target, name);
        if (!(value instanceof Integer)) throw new IllegalStateException("field_not_int");
        return (Integer) value;
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    static final class Snapshot {
        final boolean supported;
        final String status;
        final int readIndex;
        final int writeIndex;
        final int remainingSamples;
        final long unreadMinTimeUs;
        final long unreadMaxTimeUs;
        final long unreadTimestampSpanUs;
        final long sampledAtNs;

        Snapshot(boolean supported, String status, int readIndex, int writeIndex,
                 int remainingSamples, long unreadMinTimeUs, long unreadMaxTimeUs,
                 long unreadTimestampSpanUs, long sampledAtNs) {
            this.supported = supported;
            this.status = status;
            this.readIndex = readIndex;
            this.writeIndex = writeIndex;
            this.remainingSamples = remainingSamples;
            this.unreadMinTimeUs = unreadMinTimeUs;
            this.unreadMaxTimeUs = unreadMaxTimeUs;
            this.unreadTimestampSpanUs = unreadTimestampSpanUs;
            this.sampledAtNs = sampledAtNs;
        }

        static Snapshot unsupported(String status, long sampledAtNs) {
            return new Snapshot(false, status, -1, -1, -1,
                    -1L, -1L, -1L, sampledAtNs);
        }
    }
}
