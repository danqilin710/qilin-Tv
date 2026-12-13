package xyz.doikki.videoplayer.exo;

import androidx.annotation.VisibleForTesting;
import androidx.annotation.Nullable;
import androidx.media3.common.DataReader;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.Format;
import androidx.media3.common.util.Assertions;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor;
import androidx.media3.exoplayer.hls.WebvttExtractor;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp3.Mp3Extractor;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.ts.Ac3Extractor;
import androidx.media3.extractor.ts.Ac4Extractor;
import androidx.media3.extractor.ts.AdtsExtractor;

import com.google.androidx.media3.exoplayer.extractor.ts.MyTsExtractor;
import com.github.tvbox.osc.util.PlaybackTraceLog;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

@UnstableApi
/**
 * 作者：By 15968
 * 日期：On 2021/10/6
 * 时间：At 19:16
 */

public class MyBundledHlsMediaChunkExtractor implements HlsMediaChunkExtractor {
    private static final PositionHolder POSITION_HOLDER = new PositionHolder();
    private static final AtomicLong TRACK_OUTPUT_IDS = new AtomicLong();
    private static final AtomicLong EXTRACTOR_READ_IDS = new AtomicLong();
    @VisibleForTesting
    final Extractor extractor;
    private final Format masterPlaylistFormat;
    private final TimestampAdjuster timestampAdjuster;

    public MyBundledHlsMediaChunkExtractor(Extractor extractor, Format masterPlaylistFormat, TimestampAdjuster timestampAdjuster) {
        this.extractor = extractor;
        this.masterPlaylistFormat = masterPlaylistFormat;
        this.timestampAdjuster = timestampAdjuster;
    }

    @Override
    public void init(ExtractorOutput extractorOutput) {
        extractor.init(new TracingExtractorOutput(extractorOutput));
    }

    /**
     * Observes sample metadata at the ExtractorOutput -> TrackOutput boundary.
     * All payload and metadata calls are forwarded unchanged to the real TrackOutput.
     */
    private static final class TracingExtractorOutput implements ExtractorOutput {
        private final ExtractorOutput delegate;

        TracingExtractorOutput(ExtractorOutput delegate) {
            this.delegate = delegate;
        }

        @Override
        public TrackOutput track(int id, int type) {
            TrackOutput output = delegate.track(id, type);
            return new TracingTrackOutput(output, id, type, TRACK_OUTPUT_IDS.incrementAndGet());
        }

        @Override
        public void endTracks() {
            delegate.endTracks();
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            delegate.seekMap(seekMap);
        }
    }

    private static final class TracingTrackOutput implements TrackOutput {
        private final TrackOutput delegate;
        private final int trackId;
        private final int trackType;
        private final long outputId;
        private long sampleSequence;
        private long sampleDataBytes;
        private long sampleDataCalls;

        TracingTrackOutput(TrackOutput delegate, int trackId, int trackType, long outputId) {
            this.delegate = delegate;
            this.trackId = trackId;
            this.trackType = trackType;
            this.outputId = outputId;
        }

        @Override
        public void format(Format format) {
            delegate.format(format);
            PlaybackTraceLog.event("sample_format",
                    "trackId=" + trackId
                            + " trackType=" + trackType
                            + " outputId=" + outputId
                            + " sampleMimeType=" + format.sampleMimeType
                            + " width=" + format.width
                            + " height=" + format.height
                            + " channelCount=" + format.channelCount
                            + " sampleRate=" + format.sampleRate);
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart)
                throws IOException {
            int result = delegate.sampleData(input, length, allowEndOfInput, sampleDataPart);
            if (result > 0) {
                sampleDataBytes += result;
                sampleDataCalls++;
            }
            return result;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            delegate.sampleData(data, length, sampleDataPart);
            if (length > 0) {
                sampleDataBytes += length;
                sampleDataCalls++;
            }
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset,
                                   @Nullable TrackOutput.CryptoData cryptoData) {
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData);
            long sequence = ++sampleSequence;
            long forwardedDataBytes = sampleDataBytes;
            long forwardedDataCalls = sampleDataCalls;
            sampleDataBytes = 0;
            sampleDataCalls = 0;
            PlaybackTraceLog.event("sample_metadata_forwarded",
                    "trackId=" + trackId
                            + " trackType=" + trackType
                            + " outputId=" + outputId
                            + " seq=" + sequence
                            + " timeUs=" + timeUs
                            + " size=" + size
                            + " offset=" + offset
                            + " sampleDataBytes=" + forwardedDataBytes
                            + " sampleDataCalls=" + forwardedDataCalls
                            + " flags=" + flags);
            PlaybackTraceLog.recordProducedSample(trackType, timeUs);
        }
    }

    @Override
    public boolean read(ExtractorInput extractorInput) throws IOException {
        long readId = EXTRACTOR_READ_IDS.incrementAndGet();
        long startedNs = PlaybackTraceLog.nowNs();
        long positionBefore = extractorInput.getPosition();
        long inputLength = extractorInput.getLength();
        int result = Integer.MIN_VALUE;
        String error = "none";
        try {
            result = this.extractor.read(extractorInput, POSITION_HOLDER);
            return result == Extractor.RESULT_CONTINUE;
        } catch (IOException e) {
            error = e.getClass().getSimpleName();
            e.printStackTrace();
            if (e instanceof androidx.media3.common.ParserException) {
                return false;
            }
            throw e;
        } finally {
            long positionAfter = extractorInput.getPosition();
            PlaybackTraceLog.event("extractor_read",
                    "readId=" + readId
                            + " extractor=" + extractor.getClass().getSimpleName()
                            + " positionBefore=" + positionBefore
                            + " positionAfter=" + positionAfter
                            + " bytesAdvanced=" + Math.max(0L, positionAfter - positionBefore)
                            + " inputLength=" + inputLength
                            + " result=" + result
                            + " elapsedNs=" + Math.max(0L, PlaybackTraceLog.nowNs() - startedNs)
                            + " error=" + error);
        }
    }

    public boolean isPackedAudioExtractor() {
        return extractor instanceof AdtsExtractor
                || extractor instanceof Ac3Extractor
                || extractor instanceof Ac4Extractor
                || extractor instanceof Mp3Extractor;
    }

    @Override
    public boolean isReusable() {
        return extractor instanceof MyTsExtractor || extractor instanceof FragmentedMp4Extractor;
    }

    @Override
    public HlsMediaChunkExtractor recreate() {
        Assertions.checkState(!isReusable());
        Extractor newExtractorInstance;
        if (extractor instanceof WebvttExtractor) {
            newExtractorInstance = new WebvttExtractor(masterPlaylistFormat.language, timestampAdjuster);
        } else if (extractor instanceof AdtsExtractor) {
            newExtractorInstance = new AdtsExtractor();
        } else if (extractor instanceof Ac3Extractor) {
            newExtractorInstance = new Ac3Extractor();
        } else if (extractor instanceof Ac4Extractor) {
            newExtractorInstance = new Ac4Extractor();
        } else if (extractor instanceof Mp3Extractor) {
            newExtractorInstance = new Mp3Extractor();
        } else {
            throw new IllegalStateException(
                    "Unexpected extractor type for recreation: " + extractor.getClass().getSimpleName());
        }
        return new MyBundledHlsMediaChunkExtractor(
                newExtractorInstance, masterPlaylistFormat, timestampAdjuster);
    }

    public void onTruncatedSegmentParsed() {
        this.extractor.seek(0L, 0L);
    }

}