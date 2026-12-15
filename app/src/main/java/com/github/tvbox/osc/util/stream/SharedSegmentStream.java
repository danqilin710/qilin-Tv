package com.github.tvbox.osc.util.stream;

import com.github.tvbox.osc.util.PlaybackPerfLog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单生产者—多消费者内存分块流，供探源下载线程边下边测 SPS、同时供 ExoPlayer 零重复拉流接管首片。
 *
 * <p>两级内存上限：
 * <ul>
 *     <li>无活跃播放器 Reader（{@code activeReaders == 0}）时，写入超过 {@code idleLimit}（默认 4MB）返回 false 通知生产者早停；</li>
 *     <li>有活跃 Reader 接管（{@code activeReaders > 0}）时，放行流式转发直至 {@code activeLimit}（默认 48MB）；</li>
 *     <li>{@link #end()} 完成后在对象内部保留完整字节，消除“刚下完、下一毫秒播放器打开”的竞态空读。</li>
 * </ul>
 */
public final class SharedSegmentStream {

    public static final int DEFAULT_IDLE_LIMIT = 4 * 1024 * 1024;
    public static final int DEFAULT_ACTIVE_LIMIT = 48 * 1024 * 1024;

    private final String url;
    private final String finalUrl;
    private final String contentType;
    private final long contentLength;
    private final int idleLimit;
    private final int activeLimit;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition dataAvailable = lock.newCondition();

    private final List<byte[]> chunks = new ArrayList<>();
    private final List<Integer> chunkOffsets = new ArrayList<>();
    private int totalWritten = 0;
    private byte[] completedBytes = null;

    private int activeReaders = 0;
    private boolean completed = false;
    private boolean failed = false;
    private Throwable failureCause = null;
    private Runnable cancelHook = null;

    public SharedSegmentStream(String url, String finalUrl, String contentType, long contentLength) {
        this(url, finalUrl, contentType, contentLength, DEFAULT_IDLE_LIMIT, DEFAULT_ACTIVE_LIMIT);
    }

    public SharedSegmentStream(String url, String finalUrl, String contentType, long contentLength,
                               int idleLimit, int activeLimit) {
        this.url = url;
        this.finalUrl = (finalUrl == null || finalUrl.isEmpty()) ? url : finalUrl;
        this.contentType = contentType == null ? "" : contentType;
        this.contentLength = contentLength;
        this.idleLimit = idleLimit;
        this.activeLimit = Math.max(idleLimit, activeLimit);
    }

    public String getUrl() {
        return url;
    }

    public String getFinalUrl() {
        return finalUrl;
    }

    public String getContentType() {
        return contentType;
    }

    public long getContentLength() {
        return contentLength;
    }

    public void setCancelHook(Runnable hook) {
        lock.lock();
        try {
            this.cancelHook = hook;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 生产者写入一段新到达的字节。
     *
     * @return {@code true} 继续下载；{@code false} 超过当前内存上限或流已中止，生产者应立即停止。
     */
    public boolean write(byte[] buf, int off, int len) {
        if (len <= 0) return true;
        lock.lock();
        try {
            if (completed || failed) return false;
            int limit = activeReaders > 0 ? activeLimit : idleLimit;
            if (totalWritten + len > limit) {
                failed = true;
                failureCause = new IOException("shared stream limit exceeded: " + limit);
                dataAvailable.signalAll();
                return false;
            }
            byte[] copy = new byte[len];
            System.arraycopy(buf, off, copy, 0, len);
            chunkOffsets.add(totalWritten);
            chunks.add(copy);
            totalWritten += len;
            dataAvailable.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 生产者正常结束下载。返回体积 <= idleLimit 时的完整字节数组（供写入 WarmMediaCache），否则返回 null。 */
    public byte[] end() {
        lock.lock();
        try {
            if (completed || failed) return completedBytes;
            completed = true;
            if (totalWritten <= idleLimit) {
                completedBytes = flattenLocked();
                chunks.clear();
                chunkOffsets.clear();
            }
            dataAvailable.signalAll();
            return completedBytes;
        } finally {
            lock.unlock();
        }
    }

    /** 生产者异常中断。 */
    public void fail(Throwable cause) {
        lock.lock();
        try {
            if (completed || failed) return;
            failed = true;
            failureCause = cause != null ? cause : new IOException("shared stream failed");
            dataAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** 外部取消（如并发探源落败）。 */
    public void abort() {
        Runnable hook;
        lock.lock();
        try {
            hook = this.cancelHook;
            if (!completed && !failed) {
                failed = true;
                failureCause = new IOException("shared stream aborted");
                dataAvailable.signalAll();
            }
        } finally {
            lock.unlock();
        }
        if (hook != null) {
            try {
                hook.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isFailed() {
        lock.lock();
        try {
            return failed;
        } finally {
            lock.unlock();
        }
    }

    public boolean isCompleted() {
        lock.lock();
        try {
            return completed;
        } finally {
            lock.unlock();
        }
    }

    public int getTotalWritten() {
        lock.lock();
        try {
            return totalWritten;
        } finally {
            lock.unlock();
        }
    }

    /** Diagnostic snapshot only; does not alter producer or Reader state. */
    public int getActiveReaderCount() {
        lock.lock();
        try {
            return activeReaders;
        } finally {
            lock.unlock();
        }
    }

    /** 打开一个消费者 Reader；若流在打开前已失败则直接返回 null。 */
    public Reader openReader() {
        lock.lock();
        try {
            if (failed && !completed) {
                return null;
            }
            activeReaders++;
            PlaybackPerfLog.event("shared_stream_reader_open", "readers=" + activeReaders + ",bytesReady=" + totalWritten);
            return new Reader();
        } finally {
            lock.unlock();
        }
    }

    private byte[] flattenLocked() {
        byte[] out = new byte[totalWritten];
        int pos = 0;
        for (byte[] chunk : chunks) {
            System.arraycopy(chunk, 0, out, pos, chunk.length);
            pos += chunk.length;
        }
        return out;
    }

    public final class Reader implements AutoCloseable {
        private int readPos = 0;
        private int chunkIdx = 0;
        private boolean closed = false;

        public int read(byte[] dst, int off, int len) throws IOException {
            if (len == 0) return 0;
            lock.lock();
            try {
                if (closed) return -1;
                while (readPos >= totalWritten) {
                    if (completed) {
                        return -1;
                    }
                    if (failed) {
                        throw failureCause instanceof IOException
                                ? (IOException) failureCause
                                : new IOException("shared stream error", failureCause);
                    }
                    try {
                        dataAvailable.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while reading shared stream", e);
                    }
                    if (closed) return -1;
                }

                // 若已完成且有扁平缓存数组，直接拷贝
                if (completedBytes != null) {
                    int avail = completedBytes.length - readPos;
                    if (avail <= 0) return -1;
                    int toCopy = Math.min(len, avail);
                    System.arraycopy(completedBytes, readPos, dst, off, toCopy);
                    readPos += toCopy;
                    return toCopy;
                }

                // 定位到当前 readPos 所在的 chunk
                while (chunkIdx < chunks.size()) {
                    int cStart = chunkOffsets.get(chunkIdx);
                    byte[] cData = chunks.get(chunkIdx);
                    int cEnd = cStart + cData.length;
                    if (readPos >= cEnd) {
                        chunkIdx++;
                        continue;
                    }
                    int inChunk = readPos - cStart;
                    int toCopy = Math.min(len, cData.length - inChunk);
                    System.arraycopy(cData, inChunk, dst, off, toCopy);
                    readPos += toCopy;
                    if (readPos == cEnd) {
                        chunkIdx++;
                    }
                    return toCopy;
                }
                return -1;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (closed) return;
                closed = true;
                if (activeReaders > 0) {
                    activeReaders--;
                }
                dataAvailable.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }
}
