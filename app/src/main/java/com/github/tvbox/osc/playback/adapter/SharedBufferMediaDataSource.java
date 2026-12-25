package com.github.tvbox.osc.playback.adapter;

import android.content.Context;
import android.media.MediaDataSource;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;

import java.io.EOFException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;

/**
 * Random-access bridge for Android MediaPlayer.
 *
 * Each read is served by the existing WarmMediaDataSource -> LegacyExoBuffer
 * -> BufferUpstreamDataSourceFactory chain. A bounded in-memory chunk avoids
 * reopening the same range for adjacent MediaPlayer readAt() calls.
 *
 * This class is loaded reflectively only on API 23+, keeping API 21/22 safe.
 */
public final class SharedBufferMediaDataSource extends MediaDataSource {
    private static final int CHUNK_SIZE = 256 * 1024;
    private static final int READ_BUFFER_SIZE = 32 * 1024;
    private static final Pattern CONTENT_RANGE =
            Pattern.compile("bytes\\s+\\d+-\\d+/(\\d+)", Pattern.CASE_INSENSITIVE);

    private final String sourceUrl;
    private final HttpDataSource.Factory dataSourceFactory;

    private long totalSize = -1L;
    private boolean sizeProbed;
    private boolean closed;
    private long cachedChunkStart = -1L;
    private byte[] cachedChunk;
    private int cachedChunkLength;

    public SharedBufferMediaDataSource(
            @NonNull Context context,
            @NonNull String sourceUrl,
            Map<String, String> headers) {
        this.sourceUrl = sourceUrl;
        this.dataSourceFactory = ExoMediaSourceHelper.getInstance(context)
                .createSharedBufferHttpDataSourceFactory(sourceUrl, headers);
    }

    @Override
    public synchronized int readAt(long position, @NonNull byte[] buffer, int offset, int size)
            throws IOException {
        ensureOpen();
        if (position < 0L) throw new IOException("negative MediaDataSource position");
        if (offset < 0 || size < 0 || offset + size > buffer.length) {
            throw new IndexOutOfBoundsException("invalid MediaDataSource read bounds");
        }
        if (size == 0) return 0;
        if (totalSize >= 0L && position >= totalSize) return -1;

        long chunkStart = (position / CHUNK_SIZE) * CHUNK_SIZE;
        if (cachedChunkStart != chunkStart || cachedChunk == null) {
            loadChunk(chunkStart);
        }

        int chunkOffset = (int) (position - chunkStart);
        if (chunkOffset >= cachedChunkLength) return -1;
        int count = Math.min(size, cachedChunkLength - chunkOffset);
        System.arraycopy(cachedChunk, chunkOffset, buffer, offset, count);
        return count;
    }

    @Override
    public synchronized long getSize() throws IOException {
        ensureOpen();
        if (totalSize < 0L && !sizeProbed) {
            sizeProbed = true;
            probeSize();
        }
        return totalSize;
    }

    @Override
    public synchronized void close() {
        closed = true;
        cachedChunk = null;
        cachedChunkLength = 0;
        cachedChunkStart = -1L;
    }

    private void probeSize() {
        HttpDataSource source = dataSourceFactory.createDataSource();
        try {
            DataSpec spec = new DataSpec.Builder()
                    .setUri(Uri.parse(sourceUrl))
                    .setPosition(0L)
                    .setLength(1L)
                    .build();
            source.open(spec);
            updateTotalSize(source.getResponseCode(), source.getResponseHeaders(), 0L);
        } catch (IOException ignored) {
            // MediaDataSource explicitly permits -1 when the length is unknown.
        } finally {
            try {
                source.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void loadChunk(long chunkStart) throws IOException {
        byte[] bytes = new byte[CHUNK_SIZE];
        int count = 0;
        int limit = CHUNK_SIZE;
        if (totalSize >= 0L) {
            limit = (int) Math.min((long) limit, Math.max(0L, totalSize - chunkStart));
        }

        byte[] readBuffer = new byte[READ_BUFFER_SIZE];
        while (count < limit) {
            HttpDataSource source = dataSourceFactory.createDataSource();
            int sourceRead = 0;
            long sourceLimit = limit - count;
            IOException failure = null;
            try {
                long requestPosition = chunkStart + count;
                DataSpec spec = new DataSpec.Builder()
                        .setUri(Uri.parse(sourceUrl))
                        .setPosition(requestPosition)
                        .setLength(sourceLimit)
                        .build();
                long openedLength = source.open(spec);
                updateTotalSize(source.getResponseCode(), source.getResponseHeaders(), requestPosition);

                if (totalSize >= 0L) {
                    limit = (int) Math.min((long) CHUNK_SIZE,
                            Math.max(0L, totalSize - chunkStart));
                    sourceLimit = Math.min(sourceLimit, Math.max(0L, limit - count));
                }
                if (openedLength != C.LENGTH_UNSET && openedLength >= 0L) {
                    sourceLimit = Math.min(sourceLimit, openedLength);
                }

                int zeroReads = 0;
                while (sourceRead < sourceLimit) {
                    int requested = Math.min(readBuffer.length, (int) (sourceLimit - sourceRead));
                    int read = source.read(readBuffer, 0, requested);
                    if (read == C.RESULT_END_OF_INPUT) break;
                    if (read == 0) {
                        if (++zeroReads > 3) {
                            throw new IOException("MediaDataSource upstream made no progress");
                        }
                        continue;
                    }
                    zeroReads = 0;
                    System.arraycopy(readBuffer, 0, bytes, count + sourceRead, read);
                    sourceRead += read;
                }

                if (sourceRead < sourceLimit && totalSize >= 0L
                        && chunkStart + count + sourceRead < totalSize) {
                    throw new EOFException("MediaDataSource upstream ended before the advertised resource length");
                }
            } catch (HttpDataSource.InvalidResponseCodeException outOfRange) {
                if (outOfRange.responseCode != 416 || count == 0) {
                    failure = outOfRange;
                }
                // A subsequent range returning 416 is a normal EOF when the server
                // does not publish a total length and all prior bytes were delivered.
            } catch (IOException error) {
                if (count == 0 || !isRangeNotSatisfiable(error)) {
                    failure = error;
                }
            } finally {
                try {
                    source.close();
                } catch (IOException closeError) {
                    if (failure == null) failure = closeError;
                    else failure.addSuppressed(closeError);
                }
            }

            if (failure != null) throw failure;
            if (sourceRead <= 0) break;
            count += sourceRead;
            if (totalSize >= 0L && chunkStart + count >= totalSize) break;
            // Some servers cap a valid Range response below the requested length.
            // Continue from the next byte so MediaPlayer never mistakes a short 206
            // response for end-of-file.
            if (sourceRead < sourceLimit && totalSize >= 0L) break;
        }

        cachedChunkStart = chunkStart;
        cachedChunk = bytes;
        cachedChunkLength = count;
    }

    private void updateTotalSize(
            int responseCode, Map<String, List<String>> responseHeaders, long requestPosition) {
        String contentRange = firstHeader(responseHeaders, "Content-Range");
        if (contentRange != null) {
            Matcher matcher = CONTENT_RANGE.matcher(contentRange.trim());
            if (matcher.matches()) {
                try {
                    long parsed = Long.parseLong(matcher.group(1));
                    if (parsed >= 0L) totalSize = parsed;
                    return;
                } catch (NumberFormatException ignored) {
                }
            }
        }

        // Content-Length is the whole resource only when the server ignored Range
        // and returned 200 from byte zero. For 206 it is merely the requested slice.
        if (responseCode == 200 && requestPosition == 0L) {
            String contentLength = firstHeader(responseHeaders, "Content-Length");
            if (contentLength != null) {
                try {
                    long parsed = Long.parseLong(contentLength.trim());
                    if (parsed >= 0L) totalSize = parsed;
                } catch (NumberFormatException ignored) {
                }
            }
        }
    }

    private static boolean isRangeNotSatisfiable(IOException error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                return ((HttpDataSource.InvalidResponseCodeException) current).responseCode == 416;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("status 416")
                    || message.contains("code 416") || message.contains("code=416"))) {
                return true;
            }
        }
        return false;
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private void ensureOpen() throws IOException {
        if (closed) throw new IOException("MediaDataSource is closed");
    }
}
