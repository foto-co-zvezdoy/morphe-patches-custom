/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.addon.AddOnApi;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Tracks watched time per calendar day (YYYY-MM-DD), resets automatically at midnight,
 * keeps 14 days of history in SharedPreferences, and shows a reminder toast when the
 * configured daily limit is reached.
 * <p>
 * Credit is primarily based on the playback-position delta reported by
 * {@link AddOnApi#addVideoTimeListener} divided by the current playback speed
 * ({@link VideoInformation#getPlaybackSpeed()}), so sought-over content and buffering do not
 * count as watched. If position callbacks stop arriving while the state stays PLAYING
 * (for example casting/spoofing without position updates), the periodic tick falls back to
 * capped wall-clock time so tracking does not stall.
 */
public final class DailyWatchTracker {

    private static final String PREFS_NAME = "morphe_smart_utils_watch_stats";
    private static final String KEY_DAY_PREFIX = "day_";
    private static final String KEY_LIMIT_NOTIFIED_DATE = "limit_notified_date";
    private static final String KEY_LIMIT_NOTIFIED_HOURS = "limit_notified_hours";

    private static final int RETENTION_DAYS = 14;
    private static final long TICK_INTERVAL_MS = 1_000L;
    private static final long PERSIST_INTERVAL_MS = 10_000L;
    private static final long MAX_TICK_DELTA_MS = 2_500L;
    /** Position callbacks older than this are treated as absent; the tick uses the wall-clock fallback. */
    private static final long POSITION_CALLBACK_STALE_MS = 3_000L;

    private static final Object LOCK = new Object();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Map<String, Long> historySeconds = new HashMap<>();

    private static volatile boolean initialized;
    private static boolean loaded;
    private static boolean lifecycleRegistered;
    private static boolean playing;
    /** Whether a tick runnable is currently queued; guarded by {@link #LOCK}. */
    private static boolean tickScheduled;

    private static String currentDateKey = "";
    private static long todaySeconds;
    private static long subSecondMs;
    private static long lastTickRealtimeMs;
    private static long lastPersistRealtimeMs;

    /** Last playback position reported by the video-time listener, or -1 when unknown. */
    private static long lastVideoPositionMs = -1L;
    private static long lastVideoTimeRealtimeMs;
    private static long lastVideoTimeCallbackRealtimeMs;

    private static String limitNotifiedDate = "";
    private static int limitNotifiedHours;

    private static final Application.ActivityLifecycleCallbacks LIFECYCLE_CALLBACKS =
            new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {}

                @Override
                public void onActivityStarted(@NonNull Activity activity) {}

                @Override
                public void onActivityResumed(@NonNull Activity activity) {}

                @Override
                public void onActivityPaused(@NonNull Activity activity) {
                    persistOnActivityPaused();
                }

                @Override
                public void onActivityStopped(@NonNull Activity activity) {}

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {}

                @Override
                public void onActivityDestroyed(@NonNull Activity activity) {}
            };

    private static final Runnable TICK_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            try {
                synchronized (LOCK) {
                    tickScheduled = false;
                    if (!SmartUtilsSettings.isEnabled()) {
                        // Master switch turned off while the loop was queued: stop the loop
                        // and clear playing, so the next PLAYING transition is not swallowed
                        // by the early return in onVideoStateChanged.
                        playing = false;
                        return;
                    }
                    if (!playing) return;
                    tickLocked();
                    tickScheduled = true;
                    MAIN_HANDLER.postDelayed(this, TICK_INTERVAL_MS);
                }
            } catch (Throwable ex) {
                // A failing tick must never kill the loop: log and keep the loop going.
                Logger.printException(() -> "DailyWatchTracker tick failure", ex);
                synchronized (LOCK) {
                    tickScheduled = false;
                    if (!SmartUtilsSettings.isEnabled()) {
                        playing = false;
                    } else if (playing) {
                        tickScheduled = true;
                        MAIN_HANDLER.postDelayed(this, TICK_INTERVAL_MS);
                    }
                }
            }
        }
    };

    private DailyWatchTracker() {}

    static void init() {
        if (initialized) return;
        initialized = true;
        ensureLoaded();
        try {
            AddOnApi.addVideoStateListener(DailyWatchTracker::onVideoStateChanged);
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker video-state listener registration failure", ex);
        }
        try {
            AddOnApi.addVideoTimeListener(DailyWatchTracker::onVideoTimeChanged);
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker video-time listener registration failure", ex);
        }
        try {
            Utils.runOnMainThreadNowOrLater(() -> {
                registerLifecycleCallbacks();
                if (VideoState.getCurrent() == VideoState.PLAYING) {
                    onVideoStateChanged(VideoState.PLAYING);
                }
            });
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker main-thread init failure", ex);
        }
    }

    private static void registerLifecycleCallbacks() {
        if (lifecycleRegistered) return;
        Context context = Utils.getContext();
        if (context == null) return;
        Context appContext = context.getApplicationContext();
        if (appContext instanceof Application app) {
            try {
                app.registerActivityLifecycleCallbacks(LIFECYCLE_CALLBACKS);
                lifecycleRegistered = true;
            } catch (Throwable ex) {
                Logger.printException(() -> "DailyWatchTracker lifecycle registration failure", ex);
            }
        }
    }

    private static void persistOnActivityPaused() {
        try {
            synchronized (LOCK) {
                ensureLoadedLocked();
                // Only the wall-clock fallback may credit here; when position callbacks are
                // fresh they own crediting and a wall delta would double-count the interval.
                if (playing && SmartUtilsSettings.isEnabled() && !isPositionCallbackFreshLocked()) {
                    accumulateWallDeltaLocked(SystemClock.elapsedRealtime());
                }
                persistCurrentDayLocked(true);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker persist on activity pause failure", ex);
        }
    }

    private static void onVideoStateChanged(@Nullable VideoState state) {
        boolean nowPlaying = state == VideoState.PLAYING;
        synchronized (LOCK) {
            ensureLoadedLocked();
            // No eager roll here: the pause branch below credits its wall delta through
            // accumulateWallDeltaLocked, which splits the delta at midnight before rolling.

            if (!SmartUtilsSettings.isEnabled()) {
                if (playing) {
                    rollDateIfNeededLocked();
                    playing = false;
                    tickScheduled = false;
                    MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
                    persistCurrentDayLocked(true);
                }
                return;
            }

            if (nowPlaying == playing) return;

            if (nowPlaying) {
                rollDateIfNeededLocked();
                playing = true;
                long now = SystemClock.elapsedRealtime();
                lastVideoPositionMs = -1L;
                lastVideoTimeRealtimeMs = now;
                lastVideoTimeCallbackRealtimeMs = 0L;
                if (lastPersistRealtimeMs == 0L) {
                    lastPersistRealtimeMs = now;
                }
                // (Re)start the tick with a fresh baseline: any stale lastTick from before
                // a pause/disable must not credit a phantom delta after this PLAYING.
                tickScheduled = false;
                MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
                ensureTickLocked(now);
            } else {
                if (!isPositionCallbackFreshLocked()) {
                    accumulateWallDeltaLocked(SystemClock.elapsedRealtime());
                } else {
                    rollDateIfNeededLocked();
                }
                playing = false;
                lastTickRealtimeMs = 0L;
                lastVideoPositionMs = -1L;
                lastVideoTimeCallbackRealtimeMs = 0L;
                tickScheduled = false;
                MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
                persistCurrentDayLocked(true);
            }
        }
    }

    /**
     * Video-time listener (usually once per second): credits the position delta divided by the
     * current playback speed. Wall-clock fallback only runs in the tick when these callbacks stop.
     */
    private static void onVideoTimeChanged(long videoTimeMs) {
        try {
            synchronized (LOCK) {
                ensureLoadedLocked();
                rollDateIfNeededLocked();
                long now = SystemClock.elapsedRealtime();

                if (!SmartUtilsSettings.isEnabled()) {
                    lastVideoPositionMs = videoTimeMs;
                    lastVideoTimeRealtimeMs = now;
                    return;
                }

                if (!playing) {
                    // The tick clears playing when it discovers the master switch is off.
                    // If video is in fact playing now (re-enabled without a PLAYING
                    // transition), revive tracking from this callback and restart the
                    // tick loop with a fresh baseline instead of crediting the disabled
                    // gap (or a phantom wall delta from a stale lastTick).
                    boolean actuallyPlaying = false;
                    try {
                        actuallyPlaying = VideoState.getCurrent() == VideoState.PLAYING;
                    } catch (Throwable ex) {
                        Logger.printException(() -> "Failed to read video state on re-enable", ex);
                    }
                    lastVideoPositionMs = videoTimeMs;
                    lastVideoTimeRealtimeMs = now;
                    if (!actuallyPlaying) return;
                    playing = true;
                    lastVideoTimeCallbackRealtimeMs = now;
                    if (lastPersistRealtimeMs == 0L) {
                        lastPersistRealtimeMs = now;
                    }
                    tickScheduled = false;
                    MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
                    ensureTickLocked(now);
                    return;
                }

                if (lastVideoPositionMs >= 0L && videoTimeMs >= 0L && lastVideoTimeRealtimeMs > 0L) {
                    long wallDeltaMs = now - lastVideoTimeRealtimeMs;
                    float speed = 1.0f;
                    try {
                        speed = VideoInformation.getPlaybackSpeed();
                    } catch (Throwable ex) {
                        Logger.printException(() -> "Failed to read playback speed", ex);
                    }
                    long creditMs = WatchTimeMath.creditedMs(lastVideoPositionMs, videoTimeMs, wallDeltaMs, speed);
                    if (creditMs > 0L) {
                        addCreditLocked(creditMs);
                    }
                }
                lastVideoPositionMs = videoTimeMs;
                lastVideoTimeRealtimeMs = now;
                lastVideoTimeCallbackRealtimeMs = now;
                lastTickRealtimeMs = now;
                maybePersistLocked(now);
                // Restart the tick loop if it died (e.g. it stopped while disabled);
                // ensureTickLocked resets lastTick to now, so no phantom delta is credited.
                if (!tickScheduled) {
                    ensureTickLocked(now);
                }
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker video-time handling failure", ex);
        }
    }

    /**
     * Queues the tick runnable if it is not queued already. On every (re)start the wall-clock
     * baseline is reset to {@code now}, so a stale {@code lastTickRealtimeMs} left over from a
     * disabled/paused stretch cannot credit a phantom delta (capped at 2.5s) afterwards.
     */
    private static void ensureTickLocked(long now) {
        if (tickScheduled) return;
        tickScheduled = true;
        lastTickRealtimeMs = now;
        MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
        MAIN_HANDLER.postDelayed(TICK_RUNNABLE, TICK_INTERVAL_MS);
    }

    private static void tickLocked() {
        long now = SystemClock.elapsedRealtime();
        if (isPositionCallbackFreshLocked()) {
            rollDateIfNeededLocked();
            // Position listener is driving credit; keep the wall-clock baseline in sync
            // so the fallback below cannot double-count the same interval later.
            lastTickRealtimeMs = now;
            maybePersistLocked(now);
            return;
        }
        // First stale tick: fresh ticks above kept advancing lastTick without crediting, so
        // the interval since the last position callback would be lost. Rewind the wall
        // baseline to that callback; accumulateWallDeltaLocked then credits it (capped) and
        // re-syncs both baselines to now, so nothing is credited twice. No eager roll here:
        // accumulateWallDeltaLocked splits the delta at midnight before rolling.
        if (lastVideoTimeCallbackRealtimeMs > 0L && lastVideoTimeRealtimeMs > 0L
                && lastVideoTimeRealtimeMs < lastTickRealtimeMs) {
            lastTickRealtimeMs = lastVideoTimeRealtimeMs;
        }
        accumulateWallDeltaLocked(now);
    }

    private static boolean isPositionCallbackFreshLocked() {
        return lastVideoTimeCallbackRealtimeMs > 0L
                && SystemClock.elapsedRealtime() - lastVideoTimeCallbackRealtimeMs <= POSITION_CALLBACK_STALE_MS;
    }

    private static void accumulateWallDeltaLocked(long now) {
        long delta = 0L;
        if (lastTickRealtimeMs > 0L) {
            delta = Math.min(Math.max(0L, now - lastTickRealtimeMs), MAX_TICK_DELTA_MS);
        }
        if (delta <= 0L) {
            rollDateIfNeededLocked();
        } else {
            // Split the delta at the local midnight boundary: the part before midnight is
            // credited to the old day before rolling, the remainder to the new day.
            LocalDateTime intervalEnd = LocalDateTime.now();
            LocalDate todayAtEnd = intervalEnd.toLocalDate();
            long msIntoDayAtStart = intervalEnd.minusNanos(delta * 1_000_000L)
                    .toLocalTime().toNanoOfDay() / 1_000_000L;
            long[] parts = WatchTimeMath.splitDeltaAtMidnight(delta, msIntoDayAtStart);
            long beforeMidnightMs = parts[0];
            long afterMidnightMs = parts[1];
            boolean previousDayIsCurrent = currentDateKey.equals(
                    WatchTimeMath.dayKey(todayAtEnd.minusDays(1)));
            if (afterMidnightMs > 0L && previousDayIsCurrent) {
                addCreditLocked(beforeMidnightMs);
                rollDateIfNeededLocked();
                addCreditLocked(afterMidnightMs);
            } else {
                rollDateIfNeededLocked();
                addCreditLocked(delta);
            }
        }
        lastTickRealtimeMs = now;
        // Keep the position-callback wall baseline in sync: when callbacks resume after a
        // silent stretch, their wall delta must start from this fallback credit, not from
        // the last callback, or the silent interval would be credited twice.
        lastVideoTimeRealtimeMs = now;
        maybePersistLocked(now);
    }

    private static void maybePersistLocked(long now) {
        if (lastPersistRealtimeMs == 0L) {
            lastPersistRealtimeMs = now;
        }
        if (now - lastPersistRealtimeMs >= PERSIST_INTERVAL_MS) {
            lastPersistRealtimeMs = now;
            persistCurrentDayLocked(false);
        }
    }

    private static void addCreditLocked(long creditMs) {
        if (creditMs <= 0L) return;
        subSecondMs += creditMs;
        if (subSecondMs >= 1_000L) {
            long addedSeconds = subSecondMs / 1_000L;
            subSecondMs %= 1_000L;
            todaySeconds += addedSeconds;
            historySeconds.put(currentDateKey, todaySeconds);
            checkDailyLimitLocked();
        }
    }

    private static void checkDailyLimitLocked() {
        int limitHours = SmartUtilsSettings.getDailyLimitHours();
        if (limitHours <= 0) return;

        long limitSeconds = limitHours * 3600L;
        if (todaySeconds < limitSeconds) return;

        // Suppress only a repeat for the exact same limit: lowering the limit below an
        // already-notified higher one must still remind once the (lower) limit is passed.
        if (currentDateKey.equals(limitNotifiedDate) && limitNotifiedHours == limitHours) {
            return;
        }

        limitNotifiedDate = currentDateKey;
        limitNotifiedHours = limitHours;
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            // Rare path: commit synchronously so the notified flag survives process death.
            prefs.edit()
                    .putString(KEY_LIMIT_NOTIFIED_DATE, limitNotifiedDate)
                    .putInt(KEY_LIMIT_NOTIFIED_HOURS, limitNotifiedHours)
                    .commit();
        }

        final String durationStr = formatDuration(todaySeconds);
        MAIN_HANDLER.post(() ->
                Utils.showToastShort(str("morphe_smart_utils_daily_limit_toast", durationStr))
        );
    }

    public static long getTodaySeconds() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            if (playing && SmartUtilsSettings.isEnabled()) {
                if (!isPositionCallbackFreshLocked()) {
                    accumulateWallDeltaLocked(SystemClock.elapsedRealtime());
                } else {
                    rollDateIfNeededLocked();
                }
            } else {
                rollDateIfNeededLocked();
            }
            return todaySeconds;
        }
    }

    public static long getYesterdaySeconds() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            rollDateIfNeededLocked();
            String yesterdayKey = WatchTimeMath.dayKey(LocalDate.now().minusDays(1));
            Long value = historySeconds.get(yesterdayKey);
            return value != null ? value : 0L;
        }
    }

    public static String getTodayAndYesterdaySummary() {
        long today = getTodaySeconds();
        long yesterday = getYesterdaySeconds();
        return str(
                "morphe_smart_utils_stats_summary",
                formatDuration(today),
                formatDuration(yesterday)
        );
    }

    public static String getLast7DaysReport() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            if (playing && SmartUtilsSettings.isEnabled()) {
                if (!isPositionCallbackFreshLocked()) {
                    accumulateWallDeltaLocked(SystemClock.elapsedRealtime());
                } else {
                    rollDateIfNeededLocked();
                }
            } else {
                rollDateIfNeededLocked();
            }

            LocalDate today = LocalDate.now();
            StringBuilder sb = new StringBuilder();
            long total7Days = 0L;

            for (int i = 0; i < 7; i++) {
                LocalDate date = today.minusDays(i);
                String key = WatchTimeMath.dayKey(date);
                long sec = historySeconds.getOrDefault(key, 0L);
                total7Days += sec;

                if (i > 0) sb.append('\n');
                if (i == 0) {
                    sb.append(str("morphe_smart_utils_day_today", key, formatDuration(sec)));
                } else if (i == 1) {
                    sb.append(str("morphe_smart_utils_day_yesterday", key, formatDuration(sec)));
                } else {
                    sb.append(key).append(": ").append(formatDuration(sec));
                }
            }

            sb.append("\n\n").append(str("morphe_smart_utils_total_7_days", formatDuration(total7Days)));
            return sb.toString();
        }
    }

    public static String formatDuration(long totalSeconds) {
        long[] hoursMinutes = WatchTimeMath.hoursMinutes(totalSeconds);
        return str("morphe_smart_utils_duration_hm", hoursMinutes[0], hoursMinutes[1]);
    }

    private static void ensureLoaded() {
        synchronized (LOCK) {
            ensureLoadedLocked();
        }
    }

    private static void ensureLoadedLocked() {
        if (loaded) {
            // Lifecycle registration may have failed earlier for lack of a context; retry.
            if (!lifecycleRegistered) registerLifecycleCallbacks();
            return;
        }

        currentDateKey = WatchTimeMath.dayKey(LocalDate.now());
        SharedPreferences prefs = getPrefs();
        // Context/prefs not ready yet: stay unloaded so a later call retries instead of
        // losing the stored history for the whole session.
        if (prefs == null) return;

        try {
            Map<String, ?> all = prefs.getAll();
            LocalDate cutoff = LocalDate.now().minusDays(RETENTION_DAYS - 1);
            SharedPreferences.Editor cleanupEditor = null;

            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                if (!key.startsWith(KEY_DAY_PREFIX)) continue;
                String dateStr = key.substring(KEY_DAY_PREFIX.length());
                try {
                    LocalDate parsed = LocalDate.parse(dateStr);
                    if (parsed.isBefore(cutoff)) {
                        if (cleanupEditor == null) cleanupEditor = prefs.edit();
                        cleanupEditor.remove(key);
                        continue;
                    }
                    Object val = entry.getValue();
                    if (val instanceof Number num) {
                        historySeconds.put(dateStr, Math.max(0L, num.longValue()));
                    }
                } catch (Exception ex) {
                    Logger.printDebug(() -> "Removing broken watch stats key " + key + ": " + ex.getMessage());
                    if (cleanupEditor == null) cleanupEditor = prefs.edit();
                    cleanupEditor.remove(key);
                }
            }

            if (cleanupEditor != null) {
                cleanupEditor.commit();
            }

            todaySeconds = historySeconds.getOrDefault(currentDateKey, 0L);
            limitNotifiedDate = prefs.getString(KEY_LIMIT_NOTIFIED_DATE, "");
            limitNotifiedHours = prefs.getInt(KEY_LIMIT_NOTIFIED_HOURS, 0);
            // Only a fully successful load marks the tracker loaded; a failed parse stays
            // unloaded so a later call can retry instead of keeping half-loaded state.
            loaded = true;
        } catch (Exception ex) {
            Logger.printException(() -> "Failed to load watch stats", ex);
            return;
        }
        // Retry lifecycle registration here too: at init the context may still have been null.
        registerLifecycleCallbacks();
    }

    private static void rollDateIfNeededLocked() {
        LocalDate today = LocalDate.now();
        if (!WatchTimeMath.isNewDay(currentDateKey, today)) return;

        persistCurrentDayLocked(true);
        currentDateKey = WatchTimeMath.dayKey(today);
        todaySeconds = historySeconds.getOrDefault(currentDateKey, 0L);
        // subSecondMs is deliberately carried over: the sub-second remainder is not whole
        // seconds of the old day yet, so discarding it at midnight would lose watch time.
        lastVideoPositionMs = -1L;
        limitNotifiedDate = "";
        limitNotifiedHours = 0;

        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            LocalDate cutoff = today.minusDays(RETENTION_DAYS - 1);
            SharedPreferences.Editor editor = prefs.edit();
            for (String key : new ArrayList<>(historySeconds.keySet())) {
                try {
                    if (LocalDate.parse(key).isBefore(cutoff)) {
                        historySeconds.remove(key);
                        editor.remove(KEY_DAY_PREFIX + key);
                    }
                } catch (Exception ex) {
                    Logger.printDebug(() -> "Removing broken watch stats key " + key + ": " + ex.getMessage());
                    historySeconds.remove(key);
                    editor.remove(KEY_DAY_PREFIX + key);
                }
            }
            editor.remove(KEY_LIMIT_NOTIFIED_DATE);
            editor.remove(KEY_LIMIT_NOTIFIED_HOURS);
            editor.commit();
        }
    }

    private static void persistCurrentDayLocked(boolean useCommit) {
        if (currentDateKey.isEmpty()) return;
        historySeconds.put(currentDateKey, todaySeconds);
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            SharedPreferences.Editor editor = prefs.edit()
                    .putLong(KEY_DAY_PREFIX + currentDateKey, todaySeconds);
            if (useCommit) {
                editor.commit();
            } else {
                editor.apply();
            }
        }
    }

    @Nullable
    private static SharedPreferences getPrefs() {
        try {
            Context context = Utils.getContext();
            if (context == null) return null;
            Context appContext = context.getApplicationContext();
            return (appContext != null ? appContext : context)
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ex) {
            Logger.printDebug(() -> "Failed to open watch stats preferences: " + ex.getMessage());
            return null;
        }
    }
}
