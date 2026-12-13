/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Logger;

/**
 * Builds the RMS level map of the dubbed audio for dynamic ducking in the
 * background by decoding the locally downloaded dub file (no resampling, no
 * WAV; a URL source remains only for compatibility). The decode loop skeleton
 * is reused from the YandexAudioUploader transcode.
 * <p>
 * Frontier publication: the writer appends one level byte per {@link #WINDOW_MS}
 * window to {@link #levels} and only then publishes the new count in
 * {@link #builtWindows}. Readers therefore never see a half-written window, and
 * positions at or past the frontier report {@link #UNKNOWN}, which the duck
 * controller treats as speech (static duck) instead of silence.
 * <p>
 * Energy is accumulated over <em>all</em> channel samples (stereo interleaved, no
 * mono mixdown, which could cancel content): every sample of every channel adds
 * its square to the window accumulator.
 */
final class YandexLevelMapBuilder {

    static final int WINDOW_MS = 50;
    static final int UNKNOWN = -1;

    private static final long CODEC_TIMEOUT_US = 10_000L;
    /** Abort analysis when no new RMS window was published for this long. */
    static final long STALL_TIMEOUT_MS = 30_000L;
    private static final double FULL_SCALE = 32768.0;
    private static final int INITIAL_CAPACITY = 1024;

    /** Published level bytes; only indexes below {@link #builtWindows} are valid. */
    volatile byte[] levels = new byte[0];
    /** Number of completely published windows. Written after the window byte. */
    volatile int builtWindows;

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    @Nullable
    private ExecutorService executor;
    @Nullable
    private Future<?> future;

    YandexLevelMapBuilder() {}

    /**
     * Starts building the map for the given dub URL on a dedicated daemon thread.
     * The dub is played from the same URL by the caller, so playback stays
     * streaming and no downloaded file is needed for the analysis.
     */
    void buildAsync(String url, @Nullable Map<String, String> headers) {
        buildAsyncInternal(url, headers, null);
    }

    /**
     * Starts building the map from a locally downloaded dub file on a dedicated
     * daemon thread. This is the normal path now: the dub file is downloaded
     * once and both playback and this analysis read it from disk, so there is
     * only one network pass over the dub URL.
     */
    void buildAsyncFromFile(String filePath) {
        buildAsyncInternal(null, null, filePath);
    }

    private void buildAsyncInternal(@Nullable String url,
                                    @Nullable Map<String, String> headers,
                                    @Nullable String filePath) {
        cancelInternal();
        // cancelInternal() sets the flag; a fresh build must start un-cancelled,
        // otherwise analyze() returns at its first loop check and no windows
        // are ever published (the duck controller then only sees UNKNOWN).
        cancelled.set(false);
        levels = new byte[0];
        builtWindows = 0;

        ExecutorService exec = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Morphe-YandexVOT-LevelMap");
            thread.setDaemon(true);
            return thread;
        });
        executor = exec;
        future = exec.submit(() -> {
            try {
                analyze(url, headers, filePath);
            } finally {
                exec.shutdown();
            }
        });
    }

    /** Cancels the analysis (flag + future interrupt) without releasing resources twice. */
    void cancel() {
        cancelInternal();
    }

    private void cancelInternal() {
        cancelled.set(true);
        Future<?> task = future;
        future = null;
        if (task != null) {
            task.cancel(true);
        }
        ExecutorService exec = executor;
        executor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        // Not reset here: resetting on cancel would let a still-finishing task
        // resume publishing windows. buildAsync() resets the flag for its build.
    }

    /**
     * Level at a dub playback position in milliseconds, or {@link #UNKNOWN} when
     * the position is negative or at/past the built frontier.
     */
    int levelAtPosition(long positionMs) {
        int index = windowIndexForPosition(positionMs, builtWindows);
        if (index < 0) return UNKNOWN;
        byte[] published = levels;
        if (index >= published.length) return UNKNOWN;
        return published[index] & 0xFF;
    }

    /**
     * Pure positional index: which window a position falls into, or -1 when the
     * position is negative or not built yet. Seek-safe by construction: the index
     * depends only on the position, not on how playback got there.
     */
    static int windowIndexForPosition(long positionMs, int builtWindows) {
        if (positionMs < 0L || builtWindows <= 0) return UNKNOWN;
        long index = positionMs / WINDOW_MS;
        if (index >= builtWindows) return UNKNOWN;
        return (int) index;
    }

    private void analyze(@Nullable String url, @Nullable Map<String, String> headers,
                         @Nullable String filePath) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        // Writer-owned growable buffer; published through `levels` per window.
        byte[] buffer = new byte[INITIAL_CAPACITY];
        int written = 0;
        try {
            if (filePath != null) {
                extractor.setDataSource(filePath);
            } else if (headers != null) {
                extractor.setDataSource(url, headers);
            } else {
                extractor.setDataSource(url);
            }

            int trackIndex = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    inputFormat = format;
                    break;
                }
            }
            if (trackIndex < 0 || inputFormat == null) {
                YandexVotLogger.log("Level map: no audio track in dub stream");
                return;
            }
            extractor.selectTrack(trackIndex);

            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null) {
                YandexVotLogger.log("Level map: missing audio MIME type");
                return;
            }

            int sampleRate = formatInt(inputFormat, MediaFormat.KEY_SAMPLE_RATE, 44_100);
            int channelCount = Math.max(1, formatInt(inputFormat, MediaFormat.KEY_CHANNEL_COUNT, 1));
            int pcmEncoding = formatInt(inputFormat, MediaFormat.KEY_PCM_ENCODING,
                    AudioFormat.ENCODING_PCM_16BIT);
            long windowChannelSamples = (long) windowSamplesForRate(sampleRate) * channelCount;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            double sumSquares = 0.0;
            long sampleCount = 0L;
            int lastSeenBuiltWindows = 0;
            long lastProgressUptimeMs = SystemClock.uptimeMillis();

            while (!outputDone) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return;
                }
                // Stall watchdog (same pattern as the uploader transcode): a
                // decoder that stops publishing windows must not spin forever.
                int publishedWindows = builtWindows;
                if (publishedWindows != lastSeenBuiltWindows) {
                    lastSeenBuiltWindows = publishedWindows;
                    lastProgressUptimeMs = SystemClock.uptimeMillis();
                } else if (isStalled(SystemClock.uptimeMillis(), lastProgressUptimeMs,
                        STALL_TIMEOUT_MS)) {
                    YandexVotLogger.log("Level map stall: no new windows for "
                            + STALL_TIMEOUT_MS + "ms, aborting analysis");
                    return;
                }

                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US);
                    if (inIndex >= 0) {
                        ByteBuffer inBuffer = codec.getInputBuffer(inIndex);
                        if (inBuffer != null) {
                            int sampleSize = extractor.readSampleData(inBuffer, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIndex, 0, sampleSize,
                                        extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = codec.getOutputFormat();
                    sampleRate = formatInt(outFormat, MediaFormat.KEY_SAMPLE_RATE, sampleRate);
                    channelCount = Math.max(1,
                            formatInt(outFormat, MediaFormat.KEY_CHANNEL_COUNT, channelCount));
                    pcmEncoding = formatInt(outFormat, MediaFormat.KEY_PCM_ENCODING, pcmEncoding);
                    if (sampleCount > 0L) {
                        buffer = publishWindow(buffer, written, sumSquares, sampleCount);
                        written++;
                        sumSquares = 0.0;
                        sampleCount = 0L;
                    }
                    windowChannelSamples = (long) windowSamplesForRate(sampleRate) * channelCount;
                } else if (outIndex >= 0) {
                    ByteBuffer outBuffer = codec.getOutputBuffer(outIndex);
                    if (outBuffer != null && bufferInfo.size > 0) {
                        outBuffer.position(bufferInfo.offset);
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size);
                        outBuffer.order(ByteOrder.LITTLE_ENDIAN);

                        final boolean isFloat = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT;
                        final int bytesPerSample = isFloat ? 4 : 2;
                        final int frames = bufferInfo.size / (bytesPerSample * channelCount);
                        for (int frame = 0; frame < frames; frame++) {
                            // Accumulate every channel sample separately (no mixdown).
                            for (int channel = 0; channel < channelCount; channel++) {
                                double sample = isFloat
                                        ? outBuffer.getFloat() * FULL_SCALE
                                        : outBuffer.getShort();
                                sumSquares += sample * sample;
                                sampleCount++;
                                if (sampleCount >= windowChannelSamples) {
                                    buffer = publishWindow(buffer, written, sumSquares, sampleCount);
                                    written++;
                                    sumSquares = 0.0;
                                    sampleCount = 0L;
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            if (sampleCount > 0L) {
                buffer = publishWindow(buffer, written, sumSquares, sampleCount);
                written++;
            }
            YandexVotLogger.log("Level map built: " + written + " windows");
        } catch (Throwable ex) {
            if (!cancelled.get()) {
                Logger.printException(() -> "YandexLevelMapBuilder analyze failure", ex);
                YandexVotLogger.log("Level map analysis failed, static duck fallback", ex);
            }
        } finally {
            // Cleanup only below: stop/release failures must never mask the
            // analysis result, so they are deliberately not logged.
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            try {
                extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Publishes one finished window: grows the buffer if needed, writes the level
     * byte, republishes {@link #levels}, and only then advances
     * {@link #builtWindows} so readers never observe a partial window.
     *
     * @return the buffer to keep appending to (possibly a grown copy)
     */
    private byte[] publishWindow(byte[] buffer, int index, double sumSquares, long sampleCount) {
        byte[] target = buffer;
        if (index >= target.length) {
            byte[] grown = new byte[Math.max(target.length * 2, index + 1)];
            System.arraycopy(target, 0, grown, 0, target.length);
            target = grown;
        }
        target[index] = rmsLevelByte(sumSquares, sampleCount);
        levels = target;
        builtWindows = index + 1;
        return target;
    }

    /**
     * RMS level byte for a window of 16-bit-scale samples over all channels:
     * {@code clamp(round(sqrt(sumSquares / sampleCount) * 255 / 32768), 0, 255)},
     * stored in a signed byte (read back with {@code & 0xFF}).
     */
    static byte rmsLevelByte(double sumSquares, long sampleCount) {
        if (sampleCount <= 0L || !(sumSquares > 0.0)) {
            return 0;
        }
        double scaled = Math.sqrt(sumSquares / sampleCount) * 255.0 / FULL_SCALE;
        if (Double.isNaN(scaled) || scaled <= 0.0) {
            return 0;
        }
        long value = Math.round(scaled);
        if (value > 255L) {
            value = 255L;
        }
        return (byte) value;
    }

    /** Convenience overload over interleaved samples of all channels. */
    static byte rmsLevelByte(short[] interleavedSamples) {
        double sumSquares = 0.0;
        for (short sample : interleavedSamples) {
            double value = sample;
            sumSquares += value * value;
        }
        return rmsLevelByte(sumSquares, interleavedSamples.length);
    }

    /** Samples per channel in one window at the given sample rate. */
    static int windowSamplesForRate(int sampleRate) {
        if (sampleRate <= 0) return 1;
        return Math.max(1, (int) Math.round(sampleRate * (WINDOW_MS / 1000.0)));
    }

    /** True when no progress was observed for longer than {@code timeoutMs}. */
    static boolean isStalled(long nowMs, long lastProgressMs, long timeoutMs) {
        return timeoutMs >= 0L && nowMs - lastProgressMs > timeoutMs;
    }

    private static int formatInt(MediaFormat format, String key, int defaultValue) {
        return format.containsKey(key) ? format.getInteger(key) : defaultValue;
    }
}
