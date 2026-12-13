/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.patches.PlayerVolumePatch;
import app.morphe.extension.youtube.patches.VideoInformation;

/**
 * Wrapper around {@link MediaPlayer} for the Yandex translated MP3, downloaded
 * to a local cache file first (streaming playback of the URL made network
 * underruns freeze/lag the dub while YouTube played on, and forced the level
 * map builder to stream the same URL a second time), synchronized with the
 * YouTube player (position, speed and pitch).
 * <p>
 * Dynamic ducking of the original audio is driven from here: while the dub plays,
 * a {@link YandexDuckController} is ticked every {@link #DUCK_TICK_MS} with the RMS
 * level of the dub at the dub playback position (from the frontier
 * {@link YandexLevelMapBuilder}) and the resulting multiplier is applied through
 * the canonical {@link PlayerVolumePatch} duck channel. The mute channel is never
 * touched. Seek and speed changes do not reset the controller: the level index is
 * positional, and its timestamps are wall-clock based.
 */
final class YandexDubAudioPlayer {

    interface ErrorCallback {
        void onError(String message);
    }

    private static final int DUCK_TICK_MS = 25;
    private static final float DUCK_APPLY_EPSILON = 0.001f;
    /**
     * Duck watchdog threshold in ticks: 10 ticks at {@link #DUCK_TICK_MS} is
     * ~250ms of the dub silently not playing after it had been playing.
     * Shorter stalls must not flap the duck; longer ones mean the player is
     * stuck (focus/noisy/output loss) and the ducked-to-silence original
     * must be restored instead of leaving total silence.
     */
    private static final int DUCK_WATCHDOG_THRESHOLD_TICKS = 10;
    private static final float MAX_PLAYBACK_SPEED = 8.0f;
    private static final float MIN_PLAYBACK_SPEED = 0.25f;
    private static final float MAX_PLAYBACK_PITCH = 2.0f;
    private static final float MIN_PLAYBACK_PITCH = 0.5f;
    /** Sentinel for "no speed/pitch applied yet": forces the first application. */
    static final float UNSET_PLAYBACK_VALUE = -1f;
    private static final float PLAYBACK_PARAM_CHANGE_EPSILON = 0.01f;
    private static final int DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 30_000;
    private static final int DOWNLOAD_BUFFER_BYTES = 8192;
    private static final int MAX_REDIRECT_HOPS = 5;
    /** Hard cap for one dub download (also bounded by usable cache space). */
    private static final long MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L;
    /** Duck watchdog grace after a seek: positions need ~1s to settle. */
    private static final long SEEK_GRACE_MS = 1_000L;
    /** Cap for a synthesized buffering-END timeline shift. */
    private static final long BUFFERING_END_SYNTHESIS_CAP_MS = 5_000L;

    private final Handler duckHandler = new Handler(Looper.getMainLooper());
    private final YandexDuckController duckController = new YandexDuckController();
    private final AtomicBoolean duckCallFailureLogged = new AtomicBoolean(false);
    private final AtomicBoolean duckTickFailureLogged = new AtomicBoolean(false);
    private final AtomicBoolean playerStateQueryFailureLogged = new AtomicBoolean(false);

    @Nullable
    private MediaPlayer mediaPlayer;
    /** Also read by the download thread, hence volatile. */
    private volatile int generation;
    private boolean prepared;
    private boolean shouldPlay;
    private boolean buffering;
    private long bufferingStartMs;
    /** Last successfully applied speed; {@link #UNSET_PLAYBACK_VALUE} until then. */
    private float currentSpeed = UNSET_PLAYBACK_VALUE;
    /** Last successfully applied pitch; {@link #UNSET_PLAYBACK_VALUE} until then. */
    private float currentPitch = UNSET_PLAYBACK_VALUE;
    /** Uptime of the last successful seekTo, or -1 when none (watchdog grace). */
    private long lastSeekUptimeMs = -1L;
    private boolean startFailureEscalated;
    /** True when {@link #currentCacheFile} was a cache hit (poison eviction). */
    private boolean currentFileWasCacheHit;
    @Nullable
    private ErrorCallback errorCallback;
    @Nullable
    private Runnable onPlaybackStartedCallback;
    @Nullable
    private Runnable onCompletionCallback;
    private boolean firstStartNotified;
    private float lastAppliedDuckMultiplier = 1.0f;
    private int duckTickGeneration = -1;
    private int duckSilentTicks;
    private boolean duckHasPlayed;
    private boolean duckWatchdogCleared;
    @Nullable
    private YandexLevelMapBuilder levelMapBuilder;

    // Download state (cache file on disk). The completed cache file is kept
    // across release(); only an in-progress temp file is ever deleted.
    @Nullable
    private ExecutorService downloadExecutor;
    @Nullable
    private Future<?> downloadFuture;
    @Nullable
    private AtomicBoolean downloadCancelled;
    @Nullable
    private volatile HttpURLConnection downloadConnection;
    @Nullable
    private File downloadingTempFile;
    @Nullable
    private File currentCacheFile;

    private final Runnable duckTickRunnable = this::duckTick;

    void playUrl(
            Context context,
            String mp3Url,
            @Nullable String cacheKey,
            boolean startImmediately,
            @Nullable Runnable onPlaybackStarted,
            @Nullable Runnable onCompletion,
            ErrorCallback errorCallback
    ) {
        Utils.verifyOnMainThread();
        release();

        final int gen = ++generation;
        this.prepared = false;
        this.shouldPlay = startImmediately;
        this.buffering = false;
        this.bufferingStartMs = 0L;
        // Sentinel, not live values: the first setPlaybackParameters in
        // onPrepared must really apply instead of being de-duplicated away.
        this.currentSpeed = UNSET_PLAYBACK_VALUE;
        this.currentPitch = UNSET_PLAYBACK_VALUE;
        this.lastSeekUptimeMs = -1L;
        this.startFailureEscalated = false;
        this.currentFileWasCacheHit = false;
        this.errorCallback = errorCallback;
        this.playerStateQueryFailureLogged.set(false);
        this.onPlaybackStartedCallback = onPlaybackStarted;
        this.onCompletionCallback = onCompletion;
        this.firstStartNotified = false;

        if (!isAllowedMp3Url(mp3Url)) {
            YandexVotLogger.log("Refusing to play dub from a disallowed URL");
            errorCallback.onError(str("morphe_yandex_vot_error_invalid_url"));
            return;
        }

        File cacheDir = context.getCacheDir();
        if (cacheDir == null) {
            YandexVotLogger.log("DubPlayer: no cache dir available");
            errorCallback.onError(str("morphe_yandex_vot_error_network"));
            return;
        }
        File cacheFile = YandexDubCache.cacheFileFor(cacheDir, cacheKey, mp3Url);
        File tempFile = YandexDubCache.tempFileFor(cacheFile, gen);
        currentCacheFile = cacheFile;
        downloadingTempFile = tempFile;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        downloadCancelled = cancelled;

        // Once-per-session sweep also on the cache-hit path (the download path
        // sweeps again on its worker); age/count/byte caps keep the cache bounded.
        int swept = YandexDubCache.sweep(cacheDir, System.currentTimeMillis());
        if (swept > 0) {
            YandexVotLogger.log("DubPlayer cache sweep deleted " + swept + " file(s)");
        }

        if (YandexDubCache.isValidCacheFile(cacheFile)) {
            // Already downloaded (e.g. same video revisited): play with no network.
            currentFileWasCacheHit = true;
            YandexVotLogger.log("DubPlayer cache hit: " + cacheFile.getName());
            startPlayerWithFile(cacheFile, gen, errorCallback);
        } else {
            startDownload(cacheDir, cacheFile, tempFile, mp3Url, gen, cancelled, errorCallback);
        }
    }

    private void startPlayerWithFile(File cacheFile, int gen, ErrorCallback errorCallback) {
        MediaPlayer player = new MediaPlayer();
        this.mediaPlayer = player;

        try {
            // USAGE_MEDIA (not USAGE_ASSISTANCE_NAVIGATION_GUIDANCE): the dub
            // must land in the media stream so it follows media volume and
            // routes to A2DP/wired headphones like any media playback. The
            // navigation-guidance usage can be routed to a speech/SCO path
            // instead, which is silent on some Bluetooth headsets.
            // No audio focus is requested (as before): the dub is meant to
            // play simultaneously with the ducked original, and an exclusive
            // focus request would pause/mute YouTube; USAGE_MEDIA alone gives
            // the correct routing.
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());

            player.setDataSource(cacheFile.getAbsolutePath());

            // Build the RMS map in parallel with prepare, from the same local
            // file: one network pass total instead of two concurrent streams.
            YandexLevelMapBuilder builder = new YandexLevelMapBuilder();
            levelMapBuilder = builder;
            builder.buildAsyncFromFile(cacheFile.getAbsolutePath());

            player.setOnInfoListener((mp, what, extra) -> {
                if (gen != generation || mediaPlayer != mp) return false;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    buffering = true;
                    bufferingStartMs = SystemClock.uptimeMillis();
                    YandexVotLogger.log("DubPlayer buffering START");
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    onBufferingEnd();
                    YandexVotLogger.log("DubPlayer buffering END");
                }
                return false;
            });

            player.setOnPreparedListener(mp -> {
                if (gen != generation || mediaPlayer != mp) return;
                prepared = true;
                try {
                    mp.setVolume(1.0f, 1.0f);
                } catch (Throwable ex) {
                    Logger.printException(() -> "YandexDubAudioPlayer setVolume failure", ex);
                }
                setPlaybackParameters(
                        VideoInformation.getPlaybackSpeed(),
                        VideoInformation.getPlaybackAudioPitch()
                );
                // Query live video position at the exact moment buffering finishes to eliminate startup lag.
                long liveVideoTimeMs = Math.max(0L, VideoInformation.getVideoTime());
                if (liveVideoTimeMs > 0L) {
                    seekInternal(mp, liveVideoTimeMs, "onPrepared initial sync");
                }
                if (shouldPlay) {
                    startInternal(mp, "onPrepared shouldPlay=true");
                }
            });

            player.setOnCompletionListener(mp -> {
                if (gen != generation || mediaPlayer != mp) return;
                YandexVotLogger.log("DubPlayer onCompletion -> stop ducking");
                shouldPlay = false;
                stopDuckingAndClear();
                cancelLevelMapBuilder();
                Runnable completion = onCompletionCallback;
                if (completion != null) {
                    completion.run();
                }
            });

            player.setOnErrorListener((mp, what, extra) -> {
                if (gen != generation || mediaPlayer != mp) return true;
                YandexVotLogger.log("DubPlayer error what=" + what + " extra=" + extra);
                // A cache-hit file that cannot even prepare is poisoned: delete
                // it (before release() clears the reference) so the next visit
                // downloads a fresh copy instead of failing forever.
                deleteCurrentCacheFileIfCacheHit("onError");
                release();
                errorCallback.onError(str("morphe_yandex_vot_error_playback",
                        String.valueOf(what), String.valueOf(extra)));
                return true;
            });

            player.prepareAsync();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer playUrl failure", ex);
            deleteCurrentCacheFileIfCacheHit("prepare failure");
            release();
            errorCallback.onError(str("morphe_yandex_vot_error_playback",
                    "0", ex.getClass().getSimpleName()));
        }
    }

    /**
     * Deletes the current cache file when it was a cache hit that just failed to
     * prepare/play (poisoned entry). Must run before {@link #release()}, which
     * clears {@link #currentCacheFile}. Fresh downloads are kept: their bytes were
     * signature- and size-checked before the rename.
     */
    private void deleteCurrentCacheFileIfCacheHit(String reason) {
        if (!currentFileWasCacheHit) return;
        currentFileWasCacheHit = false;
        File file = currentCacheFile;
        if (file != null && file.exists() && file.delete()) {
            YandexVotLogger.log("DubPlayer deleted cache-hit file after " + reason
                    + ": " + file.getName());
        }
    }

    /**
     * Downloads the dub on a dedicated daemon thread (never the main thread),
     * streamed into the generation-tagged temp file and atomically renamed to
     * the cache file on success. Cancellation (release / new video) sets the
     * flag, disconnects the connection and deletes only the temp file; a
     * completed cache file is never touched here.
     */
    private void startDownload(File cacheDir, File cacheFile, File tempFile, String mp3Url,
                               int gen, AtomicBoolean cancelled, ErrorCallback errorCallback) {
        ExecutorService exec = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Morphe-YandexVOT-DubDownload");
            thread.setDaemon(true);
            return thread;
        });
        downloadExecutor = exec;
        downloadFuture = exec.submit(() -> {
            boolean success;
            try {
                YandexDubCache.sweep(cacheDir, System.currentTimeMillis());
                success = downloadToTemp(mp3Url, tempFile, cacheFile, gen, cancelled);
            } catch (Throwable ex) {
                if (!cancelled.get()) {
                    Logger.printException(() -> "YandexDubAudioPlayer download failure", ex);
                }
                success = false;
            } finally {
                exec.shutdown();
            }
            if (cancelled.get() || gen != generation) {
                return;
            }
            final boolean downloadSuccess = success;
            // Hand the result back to the main thread; MediaPlayer setup and
            // all existing listeners/callbacks stay main-thread confined.
            duckHandler.post(() -> {
                if (cancelled.get() || gen != generation) return;
                downloadingTempFile = null;
                if (downloadSuccess) {
                    startPlayerWithFile(cacheFile, gen, errorCallback);
                } else {
                    YandexVotLogger.log("DubPlayer download failed");
                    release();
                    errorCallback.onError(str("morphe_yandex_vot_error_network"));
                }
            });
        });
    }

    /**
     * Streams {@code mp3Url} into {@code tempFile} and renames it onto
     * {@code cacheFile}. Returns false (temp deleted) on any network error,
     * size mismatch against Content-Length, or cancellation.
     */
    private boolean downloadToTemp(String mp3Url, File tempFile, File cacheFile,
                                    int gen, AtomicBoolean cancelled) {
        HttpURLConnection conn = null;
        boolean success = false;
        boolean streamed = false;
        long written = 0L;
        long expected = -1L;
        // First bytes are retained for the MP3 signature check before rename.
        byte[] header = new byte[3];
        int headerLen = 0;
        String currentUrl = mp3Url;
        try {
            // One download is capped at 512 MB and at the space actually usable
            // in the cache directory (0 = unknown media state: keep the 512 MB cap).
            File parent = tempFile.getParentFile();
            long usableSpace = parent != null ? parent.getUsableSpace() : 0L;
            long downloadCap = usableSpace > 0L
                    ? Math.min(MAX_DOWNLOAD_BYTES, usableSpace)
                    : MAX_DOWNLOAD_BYTES;
            YandexVotLogger.log("DubPlayer download start: " + tempFile.getName());
            // Manual redirect hops (same pattern as the uploader): automatic
            // following would silently leave the allowlist, so every hop URL is
            // re-validated and only a final strict 200 is accepted.
            for (int hop = 0; hop < MAX_REDIRECT_HOPS; hop++) {
                if (cancelled.get() || gen != generation || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                if (!isAllowedMp3Url(currentUrl)) {
                    YandexVotLogger.log("DubPlayer download refused disallowed redirect URL");
                    return false;
                }
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                downloadConnection = conn;
                conn.setConnectTimeout(DOWNLOAD_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(DOWNLOAD_READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", YandexVotClient.USER_AGENT);
                conn.setInstanceFollowRedirects(false);
                if (cancelled.get() || gen != generation || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        YandexVotLogger.log("DubPlayer download redirect without Location");
                        return false;
                    }
                    currentUrl = new URL(new URL(currentUrl), location).toString();
                    // Cleanup only: disconnecting the finished hop connection.
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                    if (downloadConnection == conn) {
                        downloadConnection = null;
                    }
                    conn = null;
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    YandexVotLogger.log("DubPlayer download HTTP " + code);
                    return false;
                }
                expected = conn.getContentLengthLong();
                if (expected > downloadCap) {
                    YandexVotLogger.log("DubPlayer download exceeds cap: content-length="
                            + expected + " cap=" + downloadCap);
                    return false;
                }
                byte[] buffer = new byte[DOWNLOAD_BUFFER_BYTES];
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new FileOutputStream(tempFile)) {
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        if (cancelled.get() || gen != generation || Thread.currentThread().isInterrupted()) {
                            return false;
                        }
                        if (read > 0) {
                            if (headerLen < header.length) {
                                int copy = Math.min(read, header.length - headerLen);
                                System.arraycopy(buffer, 0, header, headerLen, copy);
                                headerLen += copy;
                            }
                            out.write(buffer, 0, read);
                            written += read;
                            if (written > downloadCap) {
                                YandexVotLogger.log("DubPlayer download exceeds cap at "
                                        + written + " bytes");
                                return false;
                            }
                        }
                    }
                    out.flush();
                }
                streamed = true;
                break;
            }
            if (!streamed) {
                YandexVotLogger.log("DubPlayer download too many redirects");
                return false;
            }
            if (cancelled.get() || gen != generation || Thread.currentThread().isInterrupted()) {
                return false;
            }
            if (written <= 0L || (expected >= 0L && written != expected)) {
                YandexVotLogger.log("DubPlayer download size mismatch: written=" + written
                        + " expected=" + expected);
                return false;
            }
            // Poison guard: an HTML/JSON error body must never become the cache
            // file (it would be replayed as "valid" on every later visit).
            if (!YandexDubCache.hasMp3Signature(header, headerLen)) {
                YandexVotLogger.log("DubPlayer download rejected: not an MP3 signature");
                return false;
            }
            // Re-check cancellation immediately before the rename (a cancel that
            // landed during the final checks must not publish this generation),
            // then rename without pre-deleting: renameTo replaces the target on
            // the same filesystem atomically.
            if (cancelled.get() || gen != generation || Thread.currentThread().isInterrupted()) {
                return false;
            }
            if (!tempFile.renameTo(cacheFile)) {
                return false;
            }
            success = true;
            YandexVotLogger.log("DubPlayer download done: " + written + " bytes");
            return true;
        } catch (Throwable ex) {
            if (!cancelled.get() && gen == generation) {
                Logger.printException(() -> "YandexDubAudioPlayer downloadToTemp failure", ex);
            }
            return false;
        } finally {
            if (downloadConnection == conn) {
                downloadConnection = null;
            }
            if (conn != null) {
                // Cleanup only: disconnecting a finished/abandoned connection.
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
            if (!success) {
                // Only the partial temp file: never the completed cache file.
                // Cleanup only: deleting the partial download.
                try {
                    tempFile.delete();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    void start(String reason) {
        Utils.verifyOnMainThread();
        YandexVotLogger.log("DubPlayer.start() called: " + reason);
        shouldPlay = true;
        MediaPlayer mp = mediaPlayer;
        if (mp != null && prepared) {
            startInternal(mp, reason);
        }
    }

    void pause(String reason) {
        Utils.verifyOnMainThread();
        YandexVotLogger.log("DubPlayer.pause() called: " + reason);
        shouldPlay = false;
        stopDuckingAndClear();
        MediaPlayer mp = mediaPlayer;
        if (mp != null && prepared) {
            try {
                if (mp.isPlaying()) {
                    mp.pause();
                }
            } catch (Throwable ex) {
                Logger.printException(() -> "YandexDubAudioPlayer pause failure", ex);
            }
        }
    }

    /**
     * Seeks the dub. Returns whether the seek was actually issued: a target at
     * or beyond a known duration is refused (returns false, warning logged) so
     * callers can decide - e.g. the manager clears the sync cooldown for a
     * refused seek instead of silently burning it, and never resumes a dub
     * whose resume-seek failed.
     */
    boolean seekTo(long positionMs, String reason) {
        Utils.verifyOnMainThread();
        long target = Math.max(0L, positionMs);
        MediaPlayer mp = mediaPlayer;
        if (mp != null && prepared) {
            return seekInternal(mp, target, reason);
        }
        return false;
    }

    boolean isPlaying() {
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !prepared) return false;
        try {
            return mp.isPlaying();
        } catch (Throwable ex) {
            logPlayerStateQueryFailureOnce("isPlaying", ex);
            return false;
        }
    }

    /**
     * Applies speed and pitch to the prepared player. Speed and pitch are
     * applied in separate guarded steps and the remembered values are updated
     * only after the corresponding step succeeded, so a pitch failure can
     * neither block the speed change nor mark the pitch as applied. When the
     * player is not prepared yet nothing is remembered (the sentinel/last good
     * values stay), and the next call (e.g. from onPrepared) retries.
     */
    void setPlaybackParameters(float speed, float pitch) {
        Utils.verifyOnMainThread();
        float clampedSpeed = clampSpeed(speed);
        float clampedPitch = clampPitch(pitch);
        boolean speedChanged = playbackValueChanged(currentSpeed, clampedSpeed);
        boolean pitchChanged = playbackValueChanged(currentPitch, clampedPitch);
        if (!speedChanged && !pitchChanged) return;
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !prepared) return;
        if (speedChanged && applySpeedInternal(mp, clampedSpeed)) {
            currentSpeed = clampedSpeed;
        }
        if (pitchChanged && applyPitchInternal(mp, clampedPitch)) {
            currentPitch = clampedPitch;
        }
    }

    long getCurrentPositionMs() {
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !prepared) return -1L;
        try {
            return mp.getCurrentPosition();
        } catch (Throwable ex) {
            logPlayerStateQueryFailureOnce("getCurrentPosition", ex);
            return -1L;
        }
    }

    /**
     * Logs a player state-query failure at most once per playUrl session: these
     * queries run on every sync tick, and a wedged player would otherwise flood
     * the log (and the ring buffer) with the same stack trace.
     */
    private void logPlayerStateQueryFailureOnce(String query, Throwable ex) {
        if (playerStateQueryFailureLogged.compareAndSet(false, true)) {
            Logger.printException(() -> "YandexDubAudioPlayer " + query + " failure", ex);
        }
    }

    void release() {
        Utils.verifyOnMainThread();
        generation++;
        cancelDownload();
        prepared = false;
        shouldPlay = false;
        buffering = false;
        stopDuckingAndClear();
        cancelLevelMapBuilder();
        duckHandler.removeCallbacksAndMessages(null);
        duckTickGeneration = -1;

        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        onPlaybackStartedCallback = null;
        onCompletionCallback = null;
        firstStartNotified = false;
        currentSpeed = UNSET_PLAYBACK_VALUE;
        currentPitch = UNSET_PLAYBACK_VALUE;
        lastSeekUptimeMs = -1L;
        errorCallback = null;
        startFailureEscalated = false;
        currentFileWasCacheHit = false;
        if (mp != null) {
            // Cleanup only: reset/release of a discarded player must not mask
            // the release path, so failures here are deliberately not logged.
            try {
                mp.reset();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Cancels an in-flight download: flags and disconnects it (a blocked socket
     * read does not respond to interruption alone), interrupts the worker and
     * deletes only the partial temp file. A completed cache file in
     * {@link #currentCacheFile} is deliberately kept for the next visit.
     */
    private void cancelDownload() {
        AtomicBoolean cancelled = downloadCancelled;
        downloadCancelled = null;
        if (cancelled != null) {
            cancelled.set(true);
        }
        HttpURLConnection conn = downloadConnection;
        downloadConnection = null;
        if (conn != null) {
            // Cleanup only: disconnecting the cancelled download connection.
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
        Future<?> task = downloadFuture;
        downloadFuture = null;
        if (task != null) {
            task.cancel(true);
        }
        ExecutorService exec = downloadExecutor;
        downloadExecutor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        File temp = downloadingTempFile;
        downloadingTempFile = null;
        currentCacheFile = null;
        if (temp != null) {
            // Cleanup only: deleting the partial temp download.
            try {
                temp.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private void startInternal(MediaPlayer mp, String reason) {
        try {
            mp.setVolume(1.0f, 1.0f);
            if (!mp.isPlaying()) {
                mp.start();
                YandexVotLogger.log("DubPlayer MediaPlayer.start() executed: " + reason);
            }
        } catch (Throwable ex) {
            // A failed start must never leave ducking running (or a stale duck
            // applied) over a silent dub. Escalate to the session error callback
            // exactly once per playUrl: repeated resume attempts on a wedged
            // player must surface one user-visible playback error, not spam.
            Logger.printException(() -> "YandexDubAudioPlayer startInternal failure", ex);
            stopDuckingAndClear();
            escalateStartFailureOnce(ex);
            return;
        }
        try {
            startDucking();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer startDucking failure", ex);
            stopDuckingAndClear();
            return;
        }
        try {
            if (!firstStartNotified) {
                firstStartNotified = true;
                Runnable cb = onPlaybackStartedCallback;
                if (cb != null) {
                    cb.run();
                }
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer startInternal callback failure", ex);
        }
    }

    private void escalateStartFailureOnce(Throwable ex) {
        if (startFailureEscalated) return;
        startFailureEscalated = true;
        ErrorCallback callback = errorCallback;
        if (callback != null) {
            callback.onError(str("morphe_yandex_vot_error_playback",
                    "0", ex.getClass().getSimpleName()));
        }
    }

    /**
     * (Re)starts dynamic ducking: the controller is reset (attack from 1.0) and the
     * tick loop begins. The target duck is re-read from settings on every tick, so
     * a mid-playback settings change only rebases a running ramp.
     */
    private void startDucking() {
        duckTickFailureLogged.set(false);
        duckController.setTargetDuck(YandexVotSettings.getDuckVolumeFraction());
        duckController.start();
        lastAppliedDuckMultiplier = 1.0f;
        duckSilentTicks = 0;
        // Not "has played" until a tick actually observes playback: this is
        // what keeps the watchdog from firing during startup jitter.
        duckHasPlayed = false;
        duckWatchdogCleared = false;
        duckTickGeneration = generation;
        duckHandler.removeCallbacks(duckTickRunnable);
        duckHandler.post(duckTickRunnable);
    }

    private void stopDuckingAndClear() {
        duckHandler.removeCallbacks(duckTickRunnable);
        duckController.stopAndClear();
        duckTickGeneration = -1;
        duckSilentTicks = 0;
        duckHasPlayed = false;
        duckWatchdogCleared = false;
        lastAppliedDuckMultiplier = 1.0f;
        clearDuckMultiplier();
    }

    /**
     * Watchdog duck clear that keeps the tick loop alive: the loop is posted
     * again at the top of every tick while {@link #shouldPlay}, so removing
     * callbacks here (as stopDuckingAndClear does) would strand the session
     * without ducking until the next explicit start. Instead the controller is
     * cleared now and a later tick that observes the player sounding again
     * restarts ducking via {@link #startDucking()} (controller reset included).
     */
    private void clearDuckForWatchdog() {
        duckController.stopAndClear();
        duckSilentTicks = 0;
        duckHasPlayed = false;
        duckWatchdogCleared = true;
        lastAppliedDuckMultiplier = 1.0f;
        clearDuckMultiplier();
    }

    private void duckTick() {
        if (duckTickGeneration != generation || mediaPlayer == null || !prepared || !shouldPlay) {
            return;
        }
        duckHandler.postDelayed(duckTickRunnable, DUCK_TICK_MS);
        long nowMs = SystemClock.uptimeMillis();
        // Buffering can outlast the player event (a lost END would otherwise
        // freeze the duck timeline forever): synthesize the END once the stall
        // exceeds the cap, shifting the controller timeline by at most the cap.
        if (buffering && bufferingStartMs > 0L
                && nowMs - bufferingStartMs > BUFFERING_END_SYNTHESIS_CAP_MS) {
            long shiftMs = cappedBufferingShiftMs(nowMs - bufferingStartMs);
            buffering = false;
            bufferingStartMs = 0L;
            if (duckController.isPlaying()) {
                duckController.shiftTimelineBy(shiftMs);
            }
            YandexVotLogger.log("Duck buffering END synthesized (capped shift "
                    + shiftMs + "ms)");
        }
        try {
            // Watchdog: the tick loop is gated by shouldPlay/prepared, not by
            // the player actually sounding. If the player silently stopped
            // (output lost, focus, start failure) the duck must be cleared
            // instead of leaving the original muted under a silent dub. The
            // loop itself keeps running while shouldPlay (see
            // clearDuckForWatchdog), so playback resuming restarts ducking.
            MediaPlayer mp = mediaPlayer;
            boolean actuallyPlaying = mp != null && mp.isPlaying();
            boolean withinSeekGrace = isWithinSeekGrace(nowMs, lastSeekUptimeMs);
            duckSilentTicks = withinSeekGrace
                    ? 0
                    : nextDuckSilentTickCount(actuallyPlaying, buffering, duckSilentTicks);
            if (actuallyPlaying) {
                duckHasPlayed = true;
                if (shouldRestartDuckAfterWatchdog(duckWatchdogCleared, actuallyPlaying, buffering)) {
                    // The watchdog had cleared the duck; the player sounds
                    // again, so restart ducking with a reset controller.
                    // startDucking reposts the loop (removing the tick this
                    // call already scheduled), so return right after it.
                    duckWatchdogCleared = false;
                    startDucking();
                    return;
                }
                duckWatchdogCleared = false;
            }
            if (shouldClearDuckForWatchdog(actuallyPlaying, buffering,
                    duckSilentTicks, duckHasPlayed, nowMs, lastSeekUptimeMs)) {
                YandexVotLogger.log("Duck watchdog cleared duck: dub not playing");
                clearDuckForWatchdog();
                return;
            }
            if (buffering) {
                // Frozen during buffering: keep the last multiplier, do not clear it.
                return;
            }
            if (!actuallyPlaying) {
                // Briefly not sounding (below the watchdog threshold): do not
                // advance the duck ramp on a stale position.
                return;
            }
            // The dub position drives the level index; an unknown position skips the
            // tick entirely (neither silence nor window 0).
            long positionMs = getCurrentPositionMs();
            if (positionMs < 0L) {
                return;
            }
            duckController.setTargetDuck(YandexVotSettings.getDuckVolumeFraction());
            int level = levelAtPosition(positionMs);
            float multiplier = duckController.update(SystemClock.uptimeMillis(), level);
            if (Math.abs(multiplier - lastAppliedDuckMultiplier) > DUCK_APPLY_EPSILON) {
                lastAppliedDuckMultiplier = multiplier;
                applyDuckMultiplier(multiplier);
            }
        } catch (Throwable ex) {
            // The next tick is already scheduled; skip this one instead of
            // crashing the main thread from a Handler runnable.
            if (duckTickFailureLogged.compareAndSet(false, true)) {
                Logger.printException(() -> "YandexDubAudioPlayer duckTick failure", ex);
            }
        }
    }

    private int levelAtPosition(long positionMs) {
        YandexLevelMapBuilder builder = levelMapBuilder;
        if (builder == null) {
            return YandexLevelMapBuilder.UNKNOWN;
        }
        return builder.levelAtPosition(positionMs);
    }

    private void onBufferingEnd() {
        buffering = false;
        long startMs = bufferingStartMs;
        bufferingStartMs = 0L;
        if (startMs > 0L && duckController.isPlaying()) {
            // Shift the controller anchors by the buffered duration so its
            // wall-clock ballistics resume where playback paused instead of jumping.
            duckController.shiftTimelineBy(SystemClock.uptimeMillis() - startMs);
        }
    }

    private void cancelLevelMapBuilder() {
        YandexLevelMapBuilder builder = levelMapBuilder;
        levelMapBuilder = null;
        if (builder != null) {
            builder.cancel();
        }
    }

    private void applyDuckMultiplier(float multiplier) {
        try {
            PlayerVolumePatch.setDuckMultiplier(multiplier);
        } catch (Throwable ex) {
            if (duckCallFailureLogged.compareAndSet(false, true)) {
                Logger.printException(() -> "PlayerVolumePatch setDuckMultiplier failure", ex);
            }
        }
    }

    private void clearDuckMultiplier() {
        try {
            PlayerVolumePatch.clearDuckMultiplier();
        } catch (Throwable ex) {
            if (duckCallFailureLogged.compareAndSet(false, true)) {
                Logger.printException(() -> "PlayerVolumePatch clearDuckMultiplier failure", ex);
            }
        }
    }

    /**
     * Issues a seek and reports whether it was actually issued. A target at or
     * beyond a known duration is refused with a warning (returns false) rather
     * than silently swallowed; successful seeks stamp {@link #lastSeekUptimeMs}
     * so the duck watchdog grants its post-seek grace period.
     */
    private boolean seekInternal(MediaPlayer mp, long positionMs, String reason) {
        try {
            int duration = mp.getDuration();
            if (duration > 0 && positionMs >= duration) {
                YandexVotLogger.log("DubPlayer.seekTo refused beyond duration: pos="
                        + positionMs + "ms duration=" + duration + "ms (" + reason + ")");
                return false;
            }
            YandexVotLogger.log("DubPlayer.seekTo(" + positionMs + "ms): " + reason);
            mp.seekTo((int) Math.min(Integer.MAX_VALUE, positionMs));
            lastSeekUptimeMs = SystemClock.uptimeMillis();
            return true;
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer seekInternal failure", ex);
            return false;
        }
    }

    /** Applies only the speed; returns success so callers update state only then. */
    private static boolean applySpeedInternal(MediaPlayer mp, float speed) {
        try {
            PlaybackParams params = mp.getPlaybackParams();
            params.setSpeed(speed);
            mp.setPlaybackParams(params);
            return true;
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer setSpeed failure", ex);
            return false;
        }
    }

    /** Applies only the pitch; a failure here must not block the speed change. */
    private static boolean applyPitchInternal(MediaPlayer mp, float pitch) {
        try {
            PlaybackParams params = mp.getPlaybackParams();
            params.setPitch(pitch);
            mp.setPlaybackParams(params);
            return true;
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer setPitch failure", ex);
            return false;
        }
    }

    /**
     * Next consecutive silent-tick count for the duck watchdog: playing or
     * buffering resets it (buffered playback is a known, transient freeze
     * where the existing logic keeps the last duck multiplier), anything
     * else increments it.
     */
    static int nextDuckSilentTickCount(boolean actuallyPlaying, boolean buffering,
                                       int currentSilentTicks) {
        if (actuallyPlaying || buffering) return 0;
        return Math.max(0, currentSilentTicks) + 1;
    }

    /**
     * Pure watchdog decision: clear the duck only when the dub was actually
     * playing before, has now been silent for more than
     * {@link #DUCK_WATCHDOG_THRESHOLD_TICKS} consecutive ticks, and is not
     * merely buffering. Playing never clears; pre-first-play startup never
     * clears.
     */
    static boolean shouldClearDuckForWatchdog(boolean actuallyPlaying, boolean buffering,
                                              int consecutiveSilentTicks, boolean hasPlayedBefore) {
        return hasPlayedBefore && !actuallyPlaying && !buffering
                && consecutiveSilentTicks > DUCK_WATCHDOG_THRESHOLD_TICKS;
    }

    /** Watchdog decision with the post-seek grace period applied. */
    static boolean shouldClearDuckForWatchdog(boolean actuallyPlaying, boolean buffering,
                                              int consecutiveSilentTicks, boolean hasPlayedBefore,
                                              long nowMs, long lastSeekUptimeMs) {
        if (isWithinSeekGrace(nowMs, lastSeekUptimeMs)) return false;
        return shouldClearDuckForWatchdog(actuallyPlaying, buffering,
                consecutiveSilentTicks, hasPlayedBefore);
    }

    /** True while the ~1s grace after the last successful seek is running. */
    static boolean isWithinSeekGrace(long nowMs, long lastSeekUptimeMs) {
        return lastSeekUptimeMs >= 0L && nowMs >= lastSeekUptimeMs
                && nowMs - lastSeekUptimeMs < SEEK_GRACE_MS;
    }

    /**
     * Pure restart decision: after the watchdog cleared the duck, sounding
     * playback (not buffering) restarts ducking with a reset controller.
     */
    static boolean shouldRestartDuckAfterWatchdog(boolean watchdogCleared,
                                                  boolean actuallyPlaying, boolean buffering) {
        return watchdogCleared && actuallyPlaying && !buffering;
    }

    /** Timeline shift for a synthesized buffering END, capped per the contract. */
    static long cappedBufferingShiftMs(long elapsedMs) {
        return Math.min(Math.max(elapsedMs, 0L), BUFFERING_END_SYNTHESIS_CAP_MS);
    }

    /**
     * De-duplication predicate for one playback parameter: the unset sentinel
     * always counts as changed (first application), otherwise a move of at
     * least {@link #PLAYBACK_PARAM_CHANGE_EPSILON} is required.
     */
    static boolean playbackValueChanged(float currentValue, float desiredValue) {
        if (currentValue < 0f) return true;
        return Math.abs(desiredValue - currentValue) >= PLAYBACK_PARAM_CHANGE_EPSILON;
    }

    /** True when either parameter would be (re)applied by setPlaybackParameters. */
    static boolean playbackParamsChanged(float currentSpeed, float currentPitch,
                                         float desiredSpeed, float desiredPitch) {
        return playbackValueChanged(currentSpeed, desiredSpeed)
                || playbackValueChanged(currentPitch, desiredPitch);
    }

    static float clampSpeed(float speed) {
        if (Float.isNaN(speed) || speed <= 0f) return 1.0f;
        return Math.max(MIN_PLAYBACK_SPEED, Math.min(MAX_PLAYBACK_SPEED, speed));
    }

    /** Pitch is a much narrower perceptual range than speed: clamp to [0.5, 2.0]. */
    static float clampPitch(float pitch) {
        if (Float.isNaN(pitch) || pitch <= 0f) return 1.0f;
        return Math.max(MIN_PLAYBACK_PITCH, Math.min(MAX_PLAYBACK_PITCH, pitch));
    }

    /**
     * Yandex dub URLs are dynamic server-provided values: only HTTPS URLs on
     * Yandex (or Google storage) hosts are handed to the player and the level
     * analyzer. Anything else is rejected instead of being followed blindly.
     */
    static boolean isAllowedMp3Url(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            URI uri = new URI(url);
            if (uri.getUserInfo() != null) return false;
            String scheme = uri.getScheme();
            if (scheme == null || !scheme.equalsIgnoreCase("https")) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            // Deliberately no broad .googleapis.com: dub media comes from Yandex
            // hosts or googlevideo CDN hosts only.
            return lowerHost.equals("yandex.ru")
                    || lowerHost.endsWith(".yandex.ru")
                    || lowerHost.endsWith(".ya.ru")
                    || lowerHost.endsWith(".yandex.net")
                    || lowerHost.endsWith(".yandex.com")
                    || lowerHost.endsWith(".yandexcloud.net")
                    || lowerHost.endsWith(".yastatic.net")
                    || lowerHost.equals("googlevideo.com")
                    || lowerHost.endsWith(".googlevideo.com");
        } catch (Exception ex) {
            YandexVotLogger.log("Rejected malformed dub URL", ex);
            return false;
        }
    }
}
