/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import android.content.Context;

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
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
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
     * Upper bound for one position tick. Video-time ticks arrive about once per second, so at
     * the maximum regular playback speed (4x) a legitimate delta is about 4 seconds. Anything
     * larger is a seek (or a player change) and is clamped to this value.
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
    private static boolean currentVideoRecorded; // Guarded by LOCK.
    private static long accumulatedWatchMs; // Guarded by LOCK.
    // Furthest playback position already credited or skipped to, per current video. -1 = none.
    private static long maxPositionMs = -1L; // Guarded by LOCK.
    private static long lastPositionMs = -1L; // Guarded by LOCK, -1 = no baseline tick yet.
    private static boolean playing; // Guarded by LOCK.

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
        accumulatedWatchMs = 0L;
        maxPositionMs = -1L;
        currentVideoId = null;
        currentVideoRecorded = false;
        try {
            String videoId = VideoInformation.getVideoId();
            if (videoId != null && !videoId.isEmpty()) {
                currentVideoId = videoId;
                currentVideoRecorded = watchedIds.contains(videoId);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to seed current video id", ex);
        }
    }

    private static void onNewVideoStarted() {
        synchronized (LOCK) {
            // The video ID is not known yet at this point, and the same video may be starting
            // again (replay, reopen, seek to start). Only drop the position baseline; the
            // per-video accumulation is kept and restored by onVideoIdChanged().
            lastPositionMs = -1L;
        }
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
                }
                case ENDED -> {
                    playing = false;
                    lastPositionMs = -1L;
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
                    flush = true;
                }
                default -> {
                    playing = false;
                    lastPositionMs = -1L;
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
            if (Objects.equals(currentVideoId, videoId)) {
                // The ID listener can fire more than once for the same video; keep counting.
                return;
            }

            // Remember how far the previous video got, in case it is opened again.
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
            // The playing flag is deliberately kept: swiping between Shorts does not fire a new
            // PLAYING state, and the new Short must keep counting. Deliberately no recording
            // here, not even for a threshold of 0: a video is only recorded on the first
            // playback tick while playing (see onVideoTimeChanged()).
        }
    }

    private static void onVideoTimeChanged(long videoTimeMs) {
        synchronized (LOCK) {
            String videoId = currentVideoId;
            if (videoId == null || videoId.isEmpty()) {
                lastPositionMs = -1L;
                return;
            }
            if (isLiveStreamSafe()) {
                // Live streams are never tracked.
                lastPositionMs = -1L;
                return;
            }
            if (!playing) return;
            if (!HideWatchedSettings.HIDE_WATCHED_ENABLED.get()) {
                // Keep the baseline fresh so time spent disabled is not counted after enabling.
                lastPositionMs = videoTimeMs;
                return;
            }
            if (currentVideoRecorded || watchedIds.contains(videoId)) {
                currentVideoRecorded = true;
                lastPositionMs = videoTimeMs;
                return;
            }

            accumulatedWatchMs += computeCreditableDeltaMs(lastPositionMs, videoTimeMs, maxPositionMs);
            if (videoTimeMs >= 0L && videoTimeMs > maxPositionMs) {
                maxPositionMs = videoTimeMs;
            }
            lastPositionMs = videoTimeMs;

            long thresholdMs = HideWatchedSettings.getThresholdSeconds() * 1000L;
            if (thresholdMs <= 0L || accumulatedWatchMs >= thresholdMs) {
                // A threshold of 0 records on this first playing tick, never on ID change.
                recordLocked(videoId);
            }
        }
    }

    /**
     * Pure position-delta calculation. The tracker itself credits through
     * {@link #computeCreditableDeltaMs(long, long, long)}, which additionally applies the
     * per-video position frontier; this clamped delta is kept as the shared baseline notion.
     *
     * @return The playback position advance since the previous tick, or 0 for the first tick
     *         (no baseline), a backward seek/loop restart, or invalid positions. Forward seeks
     *         are clamped to {@link #MAX_POSITION_DELTA_MS} so they cannot cross the threshold
     *         without actually watching.
     */
    static long computePositionDeltaMs(long previousPositionMs, long currentPositionMs) {
        if (previousPositionMs < 0L || currentPositionMs < 0L) {
            return 0L;
        }
        long delta = currentPositionMs - previousPositionMs;
        if (delta <= 0L) {
            return 0L;
        }
        return Math.min(delta, MAX_POSITION_DELTA_MS);
    }

    /**
     * Pure credited-delta calculation: how much of this tick counts towards the threshold.
     * Only forward progress beyond {@code maxPositionMs} (the furthest position already
     * credited or skipped to for this video) counts, so replaying a span after seeking back
     * or after a Shorts loop cannot inflate the accumulated amount, and a forward seek
     * (a jump larger than {@link #MAX_POSITION_DELTA_MS}) credits nothing at all. A tick that
     * crosses the frontier credits only the part beyond it.
     *
     * @return Credited playback advance for this tick, or 0 for the first tick (no baseline),
     *         invalid positions, backward movement, loops and forward seeks.
     */
    static long computeCreditableDeltaMs(long previousPositionMs, long currentPositionMs,
                                         long maxPositionMs) {
        if (previousPositionMs < 0L || currentPositionMs < 0L) {
            return 0L;
        }
        long delta = currentPositionMs - previousPositionMs;
        if (delta <= 0L || delta > MAX_POSITION_DELTA_MS) {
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
            // Parse as long so values above the int range clamp to the maximum instead of
            // falling back to the default.
            long seconds = Long.parseLong(raw.trim());
            return (int) Math.max(0L, Math.min((long) MAX_THRESHOLD_SECONDS, seconds));
        } catch (NumberFormatException ex) {
            return DEFAULT_THRESHOLD_SECONDS;
        }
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
            accumulatedWatchMs = 0L;
            maxPositionMs = -1L;
            lastPositionMs = -1L;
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
        if (loadedFromDisk) return;

        List<String> diskEntries = new ArrayList<>();
        File file = null;
        try {
            file = getStorageFile();
        } catch (Exception ex) {
            Logger.printException(() -> "Failed to resolve watched videos file", ex);
        }
        if (file != null && file.exists()) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        diskEntries.add(trimmed);
                    }
                }
            } catch (Exception ex) {
                Logger.printException(() -> "Failed to load watched videos", ex);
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
            if (saveDirty) {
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
            if (!saveDirty || !loadedFromDisk) return;
            // Invalidate any queued delayed save; this immediate one supersedes it.
            saveRequestId++;
            saveScheduled = false;
            epoch = saveEpoch;
        }
        ioExecutor.execute(() -> saveNow(epoch));
    }

    private static void saveNow(long epoch) {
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
            Logger.printDebug(() -> "Could not rename watched videos temp file");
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
            Logger.printException(() -> "Failed to sync watched videos directory", ex);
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
