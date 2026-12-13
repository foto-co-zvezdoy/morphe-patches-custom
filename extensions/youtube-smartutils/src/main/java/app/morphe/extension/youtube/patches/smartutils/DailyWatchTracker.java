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
            boolean shouldContinue = false;
            try {
                synchronized (LOCK) {
                    shouldContinue = playing && SmartUtilsSettings.isEnabled();
                    if (shouldContinue) {
                        tickLocked();
                    }
                }
            } catch (Throwable ex) {
                // A failing tick must never kill the loop: log and keep the guaranteed repost below.
                Logger.printException(() -> "DailyWatchTracker tick failure", ex);
                synchronized (LOCK) {
                    shouldContinue = playing;
                }
            }
            if (shouldContinue) {
                MAIN_HANDLER.postDelayed(this, TICK_INTERVAL_MS);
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
            rollDateIfNeededLocked();

            if (!SmartUtilsSettings.isEnabled()) {
                if (playing) {
                    playing = false;
                    MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
                    persistCurrentDayLocked(true);
                }
                return;
            }

            if (nowPlaying == playing) return;

            if (nowPlaying) {
                playing = true;
                long now = SystemClock.elapsedRealtime();
                lastTickRealtimeMs = now;
                lastVideoPositionMs = -1L;
                lastVideoTimeRealtimeMs = now;
                lastVideoTimeCallbackRealtimeMs = 0L;
                if (lastPersistRealtimeMs == 0L) {
                    lastPersistRealtimeMs = now;
                }
                MAIN_HANDLER.removeCallbacks(TICK_RUNNABLE);
                MAIN_HANDLER.postDelayed(TICK_RUNNABLE, TICK_INTERVAL_MS);
            } else {
                if (!isPositionCallbackFreshLocked()) {
                    accumulateWallDeltaLocked(SystemClock.elapsedRealtime());
                }
                playing = false;
                lastTickRealtimeMs = 0L;
                lastVideoPositionMs = -1L;
                lastVideoTimeCallbackRealtimeMs = 0L;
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
                if (!playing || !SmartUtilsSettings.isEnabled()) {
                    lastVideoPositionMs = videoTimeMs;
                    lastVideoTimeRealtimeMs = SystemClock.elapsedRealtime();
                    return;
                }

                long now = SystemClock.elapsedRealtime();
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
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker video-time handling failure", ex);
        }
    }

    private static void tickLocked() {
        rollDateIfNeededLocked();
        long now = SystemClock.elapsedRealtime();
        if (isPositionCallbackFreshLocked()) {
            // Position listener is driving credit; keep the wall-clock baseline in sync
            // so the fallback below cannot double-count the same interval later.
            lastTickRealtimeMs = now;
            maybePersistLocked(now);
            return;
        }
        accumulateWallDeltaLocked(now);
    }

    private static boolean isPositionCallbackFreshLocked() {
        return lastVideoTimeCallbackRealtimeMs > 0L
                && SystemClock.elapsedRealtime() - lastVideoTimeCallbackRealtimeMs <= POSITION_CALLBACK_STALE_MS;
    }

    private static void accumulateWallDeltaLocked(long now) {
        rollDateIfNeededLocked();
        if (lastTickRealtimeMs > 0L) {
            long delta = now - lastTickRealtimeMs;
            if (delta > 0L) {
                addCreditLocked(Math.min(delta, MAX_TICK_DELTA_MS));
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
            prefs.edit()
                    .putString(KEY_LIMIT_NOTIFIED_DATE, limitNotifiedDate)
                    .putInt(KEY_LIMIT_NOTIFIED_HOURS, limitNotifiedHours)
                    .apply();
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
        if (loaded) return;

        currentDateKey = WatchTimeMath.dayKey(LocalDate.now());
        SharedPreferences prefs = getPrefs();
        // Context/prefs not ready yet: stay unloaded so a later call retries instead of
        // losing the stored history for the whole session.
        if (prefs == null) return;
        loaded = true;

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
                } catch (Exception ignored) {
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
        } catch (Exception ex) {
            Logger.printException(() -> "Failed to load watch stats", ex);
        }
    }

    private static void rollDateIfNeededLocked() {
        LocalDate today = LocalDate.now();
        if (!WatchTimeMath.isNewDay(currentDateKey, today)) return;

        persistCurrentDayLocked(true);
        currentDateKey = WatchTimeMath.dayKey(today);
        todaySeconds = historySeconds.getOrDefault(currentDateKey, 0L);
        subSecondMs = 0L;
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
                } catch (Exception ignored) {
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
