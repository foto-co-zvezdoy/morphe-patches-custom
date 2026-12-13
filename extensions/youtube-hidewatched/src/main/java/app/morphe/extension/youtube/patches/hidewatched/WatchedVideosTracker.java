/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.math.BigInteger;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.BaseVideoInformation;
import app.morphe.extension.youtube.addon.AddOnApi;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Tracks watched video IDs via {@link AddOnApi} and persists them to a compact file in {@code filesDir}.
 * Supports 20,000+ entries with automatic eviction of the oldest records.
 * <p>
 * A video counts as watched once its playback <em>position</em> has advanced by the configured
 * threshold while playing (real elapsed time is never used, so pausing and buffering cannot
 * inflate the amount), or once playback reaches the end ({@link VideoState#ENDED}). Only
 * forward progress beyond the furthest position already credited counts: replaying a span
 * after seeking back or after a Shorts loop, and forward seeks themselves, add nothing.
 * Shorts follow the same rule: reaching the end/loop marks the Short watched, while swiping
 * away early only stashes the credited progress so swiping back can resume counting.
 * Live streams are never tracked.
 */
public final class WatchedVideosTracker {

    private static final String STORAGE_FILE_NAME = "morphe_watched_videos.dat";
    private static final int MAX_ENTRIES = 25_000;

    /**
     * Floor for the per-tick creditable delta cap (see {@link #computeMaxDeltaMs(long, float)}).
     * Video-time ticks arrive about once per second, so at 1x a legitimate delta is about
     * 1 second; the 5 second floor also absorbs delayed or coalesced ticks at low speeds.
     * At higher playback speeds the cap scales with the expected advance instead, so the
     * roughly 8 second delta of one legitimate tick at 8x is credited, while a forward seek
     * (a delta far above the expected advance for the elapsed wall time) still credits 0.
     */
    static final long MAX_POSITION_DELTA_MS = 5_000L;

    private static final int DEFAULT_THRESHOLD_SECONDS = 15;
    private static final int MAX_THRESHOLD_SECONDS = 600;

    private static final int MAX_PENDING_ENTRIES = 32;
    private static final long SAVE_COALESCE_DELAY_MS = 500L;

    // Every piece of mutable state below is guarded by LOCK. AddOnApi listeners run on the main
    // thread, isWatched()/getCount() may run on Litho layout threads and only read under LOCK,
    // and asynchronous disk load/save merge or snapshot under LOCK.
    private static final Object LOCK = new Object();
    private static final LinkedHashSet<String> watchedIds = new LinkedHashSet<>(1024);
    private static final LinkedHashMap<String, PendingProgress> pendingProgress =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PendingProgress> eldest) {
                    return size() > MAX_PENDING_ENTRIES;
                }
            };
    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "morphe-hidewatched-io");
        thread.setDaemon(true);
        return thread;
    });

    // Written only under LOCK, read without it as a fast path in isWatched().
    private static volatile boolean loadedFromDisk;

    private static boolean listenersRegistered; // Guarded by LOCK.
    private static boolean saveScheduled; // Guarded by LOCK.
    private static long saveRequestId; // Guarded by LOCK, invalidates queued delayed saves.
    private static long saveEpoch; // Guarded by LOCK, invalidates queued saves on clear().
    private static boolean saveDirty; // Guarded by LOCK, in-memory IDs not yet persisted.
    private static long saveGeneration; // Guarded by LOCK, bumped whenever saveDirty is set.

    @Nullable
    private static String currentVideoId; // Guarded by LOCK.
    // Video id remembered by onNewVideoStarted() while currentVideoId is cleared; a following
    // onVideoIdChanged() with this id restores the stashed progress of the restarted video.
    @Nullable
    private static String startedVideoId; // Guarded by LOCK.
    private static boolean currentVideoRecorded; // Guarded by LOCK.
    private static long accumulatedWatchMs; // Guarded by LOCK.
    // Furthest playback position already credited or skipped to, per current video. -1 = none.
    private static long maxPositionMs = -1L; // Guarded by LOCK.
    private static long lastPositionMs = -1L; // Guarded by LOCK, -1 = no baseline tick yet.
    private static long lastTickUptimeMs = -1L; // Guarded by LOCK, -1 = no baseline tick yet.
    private static boolean playing; // Guarded by LOCK.
    // Set while disabled (or on a disabled-to-enabled transition); the first playing tick after
    // enabling only establishes a fresh baseline instead of crediting or recording that tick.
    private static boolean baselineAfterEnablePending; // Guarded by LOCK.
    private static boolean lastObservedEnabled; // Guarded by LOCK.
    private static boolean lastObservedEnabledKnown; // Guarded by LOCK.

    /** Credited progress stashed when switching away from a video, restored on return. */
    private static final class PendingProgress {
        final long accumulatedMs;
        final long maxPositionMs;

        PendingProgress(long accumulatedMs, long maxPositionMs) {
            this.accumulatedMs = accumulatedMs;
            this.maxPositionMs = maxPositionMs;
        }
    }

    private WatchedVideosTracker() {}

    static void init() {
        ioExecutor.execute(WatchedVideosTracker::ensureLoaded);
        registerListeners();
    }

    private static void registerListeners() {
        synchronized (LOCK) {
            if (listenersRegistered) return;
            listenersRegistered = true;
        }

        try {
            AddOnApi.addNewVideoStartedListener(WatchedVideosTracker::onNewVideoStarted);
            AddOnApi.addVideoStateListener(WatchedVideosTracker::onVideoStateChanged);
            AddOnApi.addVideoIdListener(WatchedVideosTracker::onVideoIdChanged);
            AddOnApi.addVideoTimeListener(WatchedVideosTracker::onVideoTimeChanged);
            synchronized (LOCK) {
                seedCurrentVideoLocked();
            }
        } catch (Throwable ex) {
            // Allow a later ensureInitialized() retry to register again instead of
            // staying half-registered forever.
            synchronized (LOCK) {
                listenersRegistered = false;
            }
            if (ex instanceof Error) throw (Error) ex;
            if (ex instanceof RuntimeException) throw (RuntimeException) ex;
            throw new RuntimeException(ex);
        }
    }

    // Must be called with LOCK held. The add-on usually loads before playback starts, but if it
    // loads while a video is already playing, seed the current video and state so its ticks and
    // a following ENDED are not missed until the next video change.
    private static void seedCurrentVideoLocked() {
        playing = VideoState.getCurrent() == VideoState.PLAYING;
        lastPositionMs = -1L;
        lastTickUptimeMs = -1L;
        accumulatedWatchMs = 0L;
        maxPositionMs = -1L;
        currentVideoId = null;
        startedVideoId = null;
        currentVideoRecorded = false;
        baselineAfterEnablePending = false;
        lastObservedEnabled = false;
        lastObservedEnabledKnown = false;
        try {
            String videoId = VideoInformation.getVideoId();
            if (videoId != null && !videoId.isEmpty()) {
                currentVideoId = videoId;
                currentVideoRecorded = watchedIds.contains(videoId);
            }
            // If playback already ended before this tracker registered, record the finished
            // video now instead of missing its ENDED event. Before the disk load finishes the
            // save is deferred via saveDirty (see ensureLoaded()); live streams are excluded.
            if (VideoState.getCurrent() == VideoState.ENDED
                    && currentVideoId != null && !currentVideoId.isEmpty()
                    && !currentVideoRecorded
                    && HideWatchedSettings.HIDE_WATCHED_ENABLED.get()
                    && !isLiveStreamSafe()) {
                recordLocked(currentVideoId);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to seed current video id", ex);
        }
    }

    private static void onNewVideoStarted() {
        synchronized (LOCK) {
            // The video ID is not known yet at this point, and the same video may be starting
            // again (replay, reopen, seek to start). Stash the credited progress of the old
            // video and clear the current id, so ticks or an ENDED arriving before the id
            // notification cannot be attributed to the previous video. The remembered
            // startedVideoId lets onVideoIdChanged() restore this video in the same-id case;
            // if no id notification follows, the tick/ENDED reconciliation against
            // VideoInformation.getVideoId() applies it instead.
            if (currentVideoId != null && !currentVideoRecorded
                    && (accumulatedWatchMs > 0L || maxPositionMs >= 0L)) {
                pendingProgress.put(currentVideoId,
                        new PendingProgress(accumulatedWatchMs, maxPositionMs));
            }
            if (currentVideoId != null) {
                startedVideoId = currentVideoId;
            }
            currentVideoId = null;
            currentVideoRecorded = false;
            accumulatedWatchMs = 0L;
            maxPositionMs = -1L;
            lastPositionMs = -1L;
            lastTickUptimeMs = -1L;
        }
    }

    // Must be called with LOCK held. Switches the tracked video, stashing the previous video's
    // credited progress for a possible return and restoring the new video's stashed progress.
    private static void applyVideoIdLocked(String videoId) {
        if (Objects.equals(currentVideoId, videoId)) {
            return;
        }

        if (currentVideoId != null && !currentVideoRecorded
                && (accumulatedWatchMs > 0L || maxPositionMs >= 0L)) {
            pendingProgress.put(currentVideoId,
                    new PendingProgress(accumulatedWatchMs, maxPositionMs));
        }

        currentVideoId = videoId;
        currentVideoRecorded = watchedIds.contains(videoId);
        PendingProgress pending = pendingProgress.remove(videoId);
        accumulatedWatchMs = pending != null ? pending.accumulatedMs : 0L;
        maxPositionMs = pending != null ? pending.maxPositionMs : -1L;
        lastPositionMs = -1L;
        lastTickUptimeMs = -1L;
        baselineAfterEnablePending = false;
        // The playing flag is deliberately kept: swiping between Shorts does not fire a new
        // PLAYING state, and the new Short must keep counting. Deliberately no recording
        // here, not even for a threshold of 0: a video is only recorded on the first
        // playback tick while playing (see onVideoTimeChanged()).
    }

    // Pure decision for unit tests: apply the player-reported id only when it is a real,
    // different id than the one currently tracked.
    static boolean shouldApplyActualVideoId(@Nullable String currentVideoId,
                                            @Nullable String actualVideoId) {
        return actualVideoId != null && !actualVideoId.isEmpty()
                && !Objects.equals(currentVideoId, actualVideoId);
    }

    // Pure decision for unit tests: a restarted video is recognised when no video is current
    // and the incoming id is the one remembered by onNewVideoStarted().
    static boolean isSameStartedVideoId(@Nullable String startedVideoId,
                                        @Nullable String currentVideoId,
                                        @Nullable String incomingVideoId) {
        return currentVideoId == null && startedVideoId != null
                && Objects.equals(startedVideoId, incomingVideoId);
    }

    // Must be called with LOCK held. Listener order is not guaranteed: the player may already
    // report a different video than the id listener delivered, so ticks and ENDED are first
    // reconciled with VideoInformation.getVideoId() before being attributed.
    private static void reconcileCurrentVideoIdLocked() {
        final String actualVideoId;
        try {
            actualVideoId = VideoInformation.getVideoId();
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to reconcile current video id", ex);
            return;
        }
        if (shouldApplyActualVideoId(currentVideoId, actualVideoId)) {
            startedVideoId = null;
            applyVideoIdLocked(actualVideoId);
        }
    }

    // Must be called with LOCK held. Reads the enabled setting once and remembers it, so a
    // disabled-to-enabled transition observed here (tick or PLAYING) arms the baseline-only
    // first playing tick of the threshold handling in onVideoTimeChanged().
    private static boolean observeEnabledLocked() {
        final boolean enabled = HideWatchedSettings.HIDE_WATCHED_ENABLED.get();
        if (lastObservedEnabledKnown && !lastObservedEnabled && enabled) {
            baselineAfterEnablePending = true;
        }
        lastObservedEnabled = enabled;
        lastObservedEnabledKnown = true;
        return enabled;
    }

    private static void onVideoStateChanged(@Nullable VideoState state) {
        if (state == null) return;

        boolean flush = false;
        synchronized (LOCK) {
            switch (state) {
                case PLAYING -> {
                    playing = true;
                    // Re-baseline on resume so the paused span is never counted.
                    lastPositionMs = -1L;
                    lastTickUptimeMs = -1L;
                    if (!observeEnabledLocked()) {
                        baselineAfterEnablePending = true;
                    }
                }
                case ENDED -> {
                    // Attribute the finished playback to the video the player actually
                    // finished, which may differ from the last id notification received.
                    reconcileCurrentVideoIdLocked();
                    playing = false;
                    lastPositionMs = -1L;
                    lastTickUptimeMs = -1L;
                    // Playback reached the end (for a Short: its end/loop), so the whole video
                    // was watched regardless of the accumulated position. Live streams are
                    // never recorded.
                    if (!isLiveStreamSafe() && currentVideoId != null && !currentVideoId.isEmpty()
                            && !currentVideoRecorded && HideWatchedSettings.HIDE_WATCHED_ENABLED.get()) {
                        recordLocked(currentVideoId);
                    }
                    flush = true;
                }
                case PAUSED -> {
                    playing = false;
                    lastPositionMs = -1L;
                    lastTickUptimeMs = -1L;
                    flush = true;
                }
                default -> {
                    playing = false;
                    lastPositionMs = -1L;
                    lastTickUptimeMs = -1L;
                }
            }
        }

        if (flush) {
            flushSave();
        }
    }

    private static void onVideoIdChanged(@Nullable String videoId) {
        if (videoId == null || videoId.isEmpty()) return;

        synchronized (LOCK) {
            if (isSameStartedVideoId(startedVideoId, currentVideoId, videoId)) {
                // The video that onNewVideoStarted() cleared is starting again: restore it
                // (and the progress stashed at that point) as the current video.
                startedVideoId = null;
                applyVideoIdLocked(videoId);
                return;
            }
            if (Objects.equals(currentVideoId, videoId)) {
                // The ID listener can fire more than once for the same video; keep counting.
                startedVideoId = null;
                return;
            }

            startedVideoId = null;
            applyVideoIdLocked(videoId);
        }
    }

    private static void onVideoTimeChanged(long videoTimeMs) {
        synchronized (LOCK) {
            // Attribute this tick to the video the player is actually playing, which may
            // differ from the last id notification received (or from the video cleared by
            // onNewVideoStarted() whose id notification has not arrived yet).
            reconcileCurrentVideoIdLocked();

            String videoId = currentVideoId;
            if (videoId == null || videoId.isEmpty()) {
                lastPositionMs = -1L;
                lastTickUptimeMs = -1L;
                return;
            }
            final long tickUptimeMs = SystemClock.elapsedRealtime();
            // The enabled gate comes before the live check: while disabled only the baseline
            // is kept fresh (and the after-enable baseline is armed), nothing else runs.
            if (!observeEnabledLocked()) {
                // Keep the baseline fresh so time spent disabled is not counted after enabling.
                lastPositionMs = videoTimeMs;
                lastTickUptimeMs = tickUptimeMs;
                baselineAfterEnablePending = true;
                return;
            }
            if (isLiveStreamSafe()) {
                // Live streams are never tracked.
                lastPositionMs = -1L;
                lastTickUptimeMs = -1L;
                return;
            }
            if (!playing) return;
            if (currentVideoRecorded || watchedIds.contains(videoId)) {
                currentVideoRecorded = true;
                baselineAfterEnablePending = false;
                lastPositionMs = videoTimeMs;
                lastTickUptimeMs = tickUptimeMs;
                return;
            }
            if (baselineAfterEnablePending) {
                // First playing tick after a disabled-to-enabled transition: only set the
                // baseline (and frontier). In particular a threshold of 0 must not record
                // on this tick; it records on the next playing tick like any open.
                baselineAfterEnablePending = false;
                lastPositionMs = videoTimeMs;
                lastTickUptimeMs = tickUptimeMs;
                if (videoTimeMs >= 0L && videoTimeMs > maxPositionMs) {
                    maxPositionMs = videoTimeMs;
                }
                return;
            }

            final long elapsedWallMs = lastTickUptimeMs >= 0L ? tickUptimeMs - lastTickUptimeMs : 0L;
            final long maxDeltaMs = computeMaxDeltaMs(elapsedWallMs, getPlaybackSpeedSafe());
            accumulatedWatchMs += computeCreditableDeltaMs(lastPositionMs, videoTimeMs,
                    maxPositionMs, maxDeltaMs);
            if (videoTimeMs >= 0L && videoTimeMs > maxPositionMs) {
                maxPositionMs = videoTimeMs;
            }
            lastPositionMs = videoTimeMs;
            lastTickUptimeMs = tickUptimeMs;

            final long thresholdMs = HideWatchedSettings.getThresholdSeconds() * 1000L;
            if (thresholdMs <= 0L || accumulatedWatchMs >= thresholdMs) {
                // A threshold of 0 records on this first playing tick, never on ID change.
                recordLocked(videoId);
            }
        }
    }

    private static float getPlaybackSpeedSafe() {
        try {
            return VideoInformation.getPlaybackSpeed();
        } catch (Throwable ex) {
            Logger.printException(() -> "getPlaybackSpeed failure", ex);
            return Float.NaN;
        }
    }

    /**
     * Pure per-tick delta cap derived from the wall time since the previous tick and the
     * current playback speed: at {@code elapsedWallMs * playbackSpeed} the position is
     * expected to advance by exactly that much, so a legitimate tick is credited while a
     * forward seek (a delta far above the expected advance) is not.
     * <p>
     * The cap is {@code max(5000, expected * 1.5 + 1000)}. The 5000ms floor covers ordinary
     * 1x ticks (about 1 second apart) plus delayed or coalesced ticks at low speeds, and is
     * also the fallback for an unknown speed (NaN, non-positive or infinite). The 1.5 factor
     * absorbs the speed reported at tick time differing from the speed held during the
     * interval (speed changes and ramps), and the additive 1000ms absorbs one tick of
     * callback timing jitter, which matters most on short intervals. At 8x and a 1 second
     * interval the cap is 13000ms, so the legitimate roughly 8000ms delta is credited while
     * even a 60 second seek in that interval stays far above the cap and credits 0.
     */
    static long computeMaxDeltaMs(long elapsedWallMs, float playbackSpeed) {
        if (Float.isNaN(playbackSpeed) || Float.isInfinite(playbackSpeed) || playbackSpeed <= 0f) {
            return MAX_POSITION_DELTA_MS;
        }
        final long elapsed = Math.max(0L, elapsedWallMs);
        final double expectedMs = (double) elapsed * (double) playbackSpeed;
        final double capMs = Math.max((double) MAX_POSITION_DELTA_MS, expectedMs * 1.5 + 1000.0);
        return capMs >= (double) Long.MAX_VALUE ? Long.MAX_VALUE : (long) capMs;
    }

    /**
     * Pure credited-delta calculation: how much of this tick counts towards the threshold.
     * Only forward progress beyond {@code maxPositionMs} (the furthest position already
     * credited or skipped to for this video) counts, so replaying a span after seeking back
     * or after a Shorts loop cannot inflate the accumulated amount, and a forward seek
     * (a jump larger than {@code maxDeltaMs}, computed by
     * {@link #computeMaxDeltaMs(long, float)} from the elapsed wall time and playback speed)
     * credits nothing at all. A tick that crosses the frontier credits only the part beyond it.
     *
     * @return Credited playback advance for this tick, or 0 for the first tick (no baseline),
     *         invalid positions, backward movement, loops and forward seeks.
     */
    static long computeCreditableDeltaMs(long previousPositionMs, long currentPositionMs,
                                         long maxPositionMs, long maxDeltaMs) {
        if (previousPositionMs < 0L || currentPositionMs < 0L) {
            return 0L;
        }
        long delta = currentPositionMs - previousPositionMs;
        if (delta <= 0L || delta > maxDeltaMs) {
            return 0L; // Backward seek/loop restart, or a forward seek.
        }
        if (maxPositionMs < 0L) {
            return delta;
        }
        long beyondFrontierMs = currentPositionMs - maxPositionMs;
        return beyondFrontierMs <= 0L ? 0L : Math.min(delta, beyondFrontierMs);
    }

    /**
     * Pure, null-safe threshold parsing shared by the settings accessor and unit tests.
     *
     * @return The threshold in seconds, clamped to 0..600, or 15 (the default) for
     *         null/blank/unparseable input.
     */
    static int parseThresholdSeconds(@Nullable String raw) {
        if (raw == null) {
            return DEFAULT_THRESHOLD_SECONDS;
        }
        try {
            // Parse as BigInteger so values above the long range (e.g. a corrupted or hand
            // edited preference) clamp to the maximum instead of falling back to the default.
            BigInteger seconds = new BigInteger(raw.trim());
            if (seconds.signum() < 0) {
                return 0;
            }
            return seconds.compareTo(BigInteger.valueOf(MAX_THRESHOLD_SECONDS)) > 0
                    ? MAX_THRESHOLD_SECONDS
                    : seconds.intValue();
        } catch (NumberFormatException ex) {
            return DEFAULT_THRESHOLD_SECONDS;
        }
    }

    /**
     * Pure stored-id validation for one database line: trims the line and keeps it only when
     * it is a valid video id; empty and invalid lines are skipped instead of being loaded.
     *
     * @return The trimmed video id, or {@code null} when the line must be skipped.
     */
    @Nullable
    static String normalizeStoredVideoId(@Nullable String line) {
        if (line == null) {
            return null;
        }
        final String trimmed = line.trim();
        return trimmed.isEmpty() || !BaseVideoInformation.isVideoId(trimmed) ? null : trimmed;
    }

    public static boolean isWatched(@Nullable String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        // Never block a Litho layout thread on disk IO: the database loads asynchronously
        // from init(), and until then nothing is reported as watched.
        if (!loadedFromDisk) return false;
        synchronized (LOCK) {
            return watchedIds.contains(videoId);
        }
    }

    // Must be called with LOCK held. Callers gate on the enabled setting and live state.
    private static void recordLocked(String videoId) {
        pendingProgress.remove(videoId);

        boolean isCurrent = Objects.equals(currentVideoId, videoId);
        if (watchedIds.contains(videoId)) {
            // Pure re-order to the tail so LRU order stays accurate. The file is intentionally
            // not rewritten for a re-order alone; the next real change persists the new order.
            watchedIds.remove(videoId);
            watchedIds.add(videoId);
            if (isCurrent) {
                currentVideoRecorded = true;
                accumulatedWatchMs = 0L;
                maxPositionMs = -1L;
            }
            return;
        }

        watchedIds.add(videoId);
        while (watchedIds.size() > MAX_ENTRIES) {
            Iterator<String> it = watchedIds.iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }

        if (isCurrent) {
            currentVideoRecorded = true;
            accumulatedWatchMs = 0L;
            maxPositionMs = -1L;
        }
        saveDirty = true;
        saveGeneration++;
        scheduleSaveLocked();
    }

    public static boolean isLoaded() {
        return loadedFromDisk;
    }

    public static int getCount() {
        // No disk IO here either: before the asynchronous initial load this returns the
        // in-memory size, and the (much later) settings UI re-reads it once loaded.
        synchronized (LOCK) {
            return watchedIds.size();
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            loadedFromDisk = true;
            watchedIds.clear();
            pendingProgress.clear();
            currentVideoRecorded = false;
            startedVideoId = null;
            baselineAfterEnablePending = false;
            lastObservedEnabledKnown = false;
            accumulatedWatchMs = 0L;
            maxPositionMs = -1L;
            lastPositionMs = -1L;
            lastTickUptimeMs = -1L;
            saveDirty = false;
            saveGeneration++;
            saveEpoch++;
            saveScheduled = false;
        }
        ioExecutor.execute(() -> {
            try {
                File file = getStorageFile();
                if (file != null && file.exists() && !file.delete()) {
                    Logger.printDebug(() -> "Failed to delete watched videos file");
                }
            } catch (Exception ex) {
                Logger.printException(() -> "Failed to clear watched videos file", ex);
            }
        });
    }

    private static void ensureLoaded() {
        ensureLoadedInternal(true);
    }

    // loadedFromDisk is only set after the file resolved and read successfully. On any
    // failure the load stays pending: already accumulated in-memory ids are kept untouched
    // and the next ensureLoaded()/saveNow() retries instead of overwriting an unread
    // database. scheduleSaveIfDirty is false when called from saveNow(), which is about to
    // write the merged snapshot itself.
    private static void ensureLoadedInternal(boolean scheduleSaveIfDirty) {
        if (loadedFromDisk) return;

        List<String> diskEntries = new ArrayList<>();
        final File file;
        try {
            file = getStorageFile();
        } catch (Exception ex) {
            Logger.printException(() -> "Failed to resolve watched videos file", ex);
            return;
        }
        if (file == null) return;
        if (file.exists()) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String storedId = normalizeStoredVideoId(line);
                    if (storedId != null) {
                        diskEntries.add(storedId);
                    }
                }
            } catch (Exception ex) {
                Logger.printException(() -> "Failed to load watched videos", ex);
                return;
            }
        }

        synchronized (LOCK) {
            if (loadedFromDisk) return;
            loadedFromDisk = true;
            if (!diskEntries.isEmpty()) {
                // Preserve any IDs recorded in memory prior to initial load completion at the tail.
                List<String> inMemory = watchedIds.isEmpty() ? null : new ArrayList<>(watchedIds);
                watchedIds.clear();
                watchedIds.addAll(diskEntries);
                if (inMemory != null) {
                    for (String id : inMemory) {
                        watchedIds.remove(id);
                        watchedIds.add(id);
                    }
                }
                while (watchedIds.size() > MAX_ENTRIES) {
                    Iterator<String> it = watchedIds.iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    } else {
                        break;
                    }
                }
            }
            if (saveDirty && scheduleSaveIfDirty) {
                // IDs recorded before the load finished could not be scheduled for saving
                // yet; persist them now that the disk state is known.
                scheduleSaveLocked();
            }
        }
    }

    // Must be called with LOCK held.
    private static void scheduleSaveLocked() {
        if (saveScheduled || !loadedFromDisk) return;
        saveScheduled = true;
        final long requestId = ++saveRequestId;
        final long epoch = saveEpoch;
        ioExecutor.execute(() -> {
            try {
                // Small coalescing delay so rapid updates batch into a single write.
                Thread.sleep(SAVE_COALESCE_DELAY_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            synchronized (LOCK) {
                if (requestId != saveRequestId) return;
                saveScheduled = false;
            }
            saveNow(epoch);
        });
    }

    private static void flushSave() {
        final long epoch;
        synchronized (LOCK) {
            // Nothing new to persist: do not rewrite the whole file on every pause/end.
            // When not loaded yet saveNow() retries the load first (and then saves the
            // merged ids), so a failed earlier load is not lost.
            if (!saveDirty) return;
            // Invalidate any queued delayed save; this immediate one supersedes it.
            saveRequestId++;
            saveScheduled = false;
            epoch = saveEpoch;
        }
        ioExecutor.execute(() -> saveNow(epoch));
    }

    private static void saveNow(long epoch) {
        // Retry a failed initial load before writing, so an unread database is never
        // overwritten with only the in-memory ids.
        if (!loadedFromDisk) {
            ensureLoadedInternal(false);
        }
        File file = getStorageFile();
        if (file == null) return;

        List<String> snapshot;
        final long snapshotGeneration;
        synchronized (LOCK) {
            // Never overwrite the file before the initial load finished, and never resurrect
            // the file from a save queued before clear().
            if (!loadedFromDisk || epoch != saveEpoch) return;
            snapshot = new ArrayList<>(watchedIds);
            snapshotGeneration = saveGeneration;
        }

        File parent = file.getParentFile();
        if (parent == null) return;

        File tempFile = new File(parent, STORAGE_FILE_NAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tempFile, false);
             BufferedWriter writer = new BufferedWriter(
                     new OutputStreamWriter(fos, StandardCharsets.UTF_8))) {
            for (String id : snapshot) {
                writer.write(id);
                writer.newLine();
            }
            writer.flush();
            fos.getFD().sync();
        } catch (Exception ex) {
            Logger.printException(() -> "Failed to write watched videos temp file", ex);
            deleteTempQuietly(tempFile);
            return;
        }

        // Atomic rename only: the target file is never deleted first, so a crash mid-save
        // cannot lose the previous database.
        if (!tempFile.renameTo(file)) {
            Logger.printException(() -> "Could not rename watched videos temp file");
            deleteTempQuietly(tempFile);
            return;
        }

        syncDirectory(parent);

        synchronized (LOCK) {
            // Only clear the dirty flag if nothing new was recorded while writing; a failed
            // write above returns earlier and leaves the flag set for the next flush.
            if (snapshotGeneration == saveGeneration) {
                saveDirty = false;
            }
        }
    }

    private static void syncDirectory(File directory) {
        try (FileChannel channel = FileChannel.open(directory.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (Exception ex) {
            // The rename already landed; directory sync is durability best-effort (and not
            // supported on every filesystem), so a failure here must not alarm on every save.
            Logger.printDebug(() -> "Failed to sync watched videos directory: " + ex);
        }
    }

    private static void deleteTempQuietly(File tempFile) {
        try {
            if (tempFile.exists() && !tempFile.delete()) {
                Logger.printDebug(() -> "Failed to delete watched videos temp file");
            }
        } catch (Exception ex) {
            Logger.printException(() -> "Failed to delete watched videos temp file", ex);
        }
    }

    private static boolean isLiveStreamSafe() {
        try {
            return VideoInformation.isLiveStream();
        } catch (Throwable ex) {
            Logger.printException(() -> "isLiveStream failure", ex);
            return false;
        }
    }

    @Nullable
    private static File getStorageFile() {
        Context context = Utils.getContext();
        if (context == null) return null;
        Context appContext = context.getApplicationContext();
        return new File((appContext != null ? appContext : context).getFilesDir(), STORAGE_FILE_NAME);
    }
}
