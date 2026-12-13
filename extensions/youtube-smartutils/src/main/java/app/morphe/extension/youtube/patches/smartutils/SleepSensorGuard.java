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
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.addon.AddOnApi;
import app.morphe.extension.youtube.shared.PlayerType;
import app.morphe.extension.youtube.shared.ShortsPlayerState;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Monitors accelerometer motion and screen touch activity while a regular video is playing.
 * If the device stays still and untouched for the configured timeout, smoothly fades volume
 * to 0 over 10 seconds, pauses playback, restores the original volume, and shows a short toast.
 * <p>
 * Player policy: Shorts (including a Short playing over a regular video) and inline feed
 * previews ({@code INLINE_MINIMAL}) are excluded, as is VR fullscreen. Monitoring otherwise
 * continues without a foreground/resumed gate (background playback and PiP included), except
 * that background/PiP monitoring yields while the system battery saver is on or the battery
 * is nearly empty and not charging.
 * <p>
 * The idle baseline is set at init / first monitoring start only. PLAYING transitions and
 * sensor (un)registration on foreground return never reset it (audio/media-key resumes without
 * touch therefore still fade out); touch and windowed motion are the activity signals.
 * After a fade, the pause is verified about 2 seconds later: if playback is still running,
 * the volume is restored and a fresh monitoring cycle starts instead of ending monitoring.
 */
@SuppressWarnings("unused")
public final class SleepSensorGuard {

    private static final float ACCEL_DELTA_THRESHOLD_MS2 = 0.35f;
    /** Motion counts as activity only with this many above-threshold samples inside the window. */
    private static final long MOTION_WINDOW_MS = 10_000L;
    private static final int MOTION_MIN_EVENTS = 5;
    private static final int LOW_BATTERY_PERCENT = 15;

    private static final long FADE_DURATION_MS = 10_000L;
    private static final long FADE_TICK_MS = 200L;
    private static final long MONITOR_LOOP_INTERVAL_MS = 1_000L;
    private static final long FADE_VERIFY_DELAY_MS = 2_000L;

    private static final String VOLUME_PREFS_NAME = "morphe_smart_utils_sleep_guard";
    private static final String KEY_SAVED_VOLUME = "saved_volume";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Set<Activity> resumedActivities =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final MotionActivityWindow motionWindow =
            new MotionActivityWindow(MOTION_WINDOW_MS, MOTION_MIN_EVENTS);

    private static volatile boolean initialized;
    private static volatile boolean initScheduled;
    private static boolean lifecycleRegistered;
    private static boolean sensorRegistered;
    private static boolean isPlaying;
    /** Whether the previous evaluation saw an excluded player type (Shorts/preview/VR/NONE). */
    private static boolean prevExcludedPlayerType;

    private static boolean hasLastAccel;
    private static float lastX;
    private static float lastY;
    private static float lastZ;
    private static long lastActivityRealtimeMs;
    private static boolean idleBaselineInitialized;

    private static boolean isFading;
    private static long fadeStartRealtimeMs;
    private static int savedOriginalVolume = -1;
    private static int lastAppliedFadeVolume = -1;
    private static boolean pendingVolumeRestore;
    private static boolean pauseVerificationPending;

    private static boolean monitorLoopActive;
    private static boolean playerTypeLookupFailedLogged;
    private static boolean batteryLookupFailedLogged;

    @Nullable
    private static SensorManager sensorManager;
    @Nullable
    private static Sensor accelerometer;

    private static final SensorEventListener SENSOR_LISTENER = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event == null || event.sensor == null
                    || event.sensor.getType() != Sensor.TYPE_ACCELEROMETER
                    || event.values == null || event.values.length < 3) {
                return;
            }
            float x = event.values[0];
            float y = event.values[1];
            float z = event.values[2];

            if (!hasLastAccel) {
                lastX = x;
                lastY = y;
                lastZ = z;
                hasLastAccel = true;
                return;
            }

            float dx = x - lastX;
            float dy = y - lastY;
            float dz = z - lastZ;
            lastX = x;
            lastY = y;
            lastZ = z;

            double deltaAccel = Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz);
            if (deltaAccel >= ACCEL_DELTA_THRESHOLD_MS2
                    && motionWindow.record(SystemClock.elapsedRealtime())) {
                onUserOrMotionActivity();
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            // No-op.
        }
    };

    private static final Application.ActivityLifecycleCallbacks LIFECYCLE_CALLBACKS =
            new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {}

                @Override
                public void onActivityStarted(@NonNull Activity activity) {}

                @Override
                public void onActivityResumed(@NonNull Activity activity) {
                    resumedActivities.add(activity);
                    evaluateMonitoringState();
                }

                @Override
                public void onActivityPaused(@NonNull Activity activity) {
                    resumedActivities.remove(activity);
                    evaluateMonitoringState();
                }

                @Override
                public void onActivityStopped(@NonNull Activity activity) {
                    resumedActivities.remove(activity);
                    evaluateMonitoringState();
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {}

                @Override
                public void onActivityDestroyed(@NonNull Activity activity) {
                    resumedActivities.remove(activity);
                    evaluateMonitoringState();
                }
            };

    private static final Runnable MONITOR_LOOP_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            monitorLoopActive = false;
            try {
                evaluateMonitoringState();
                // ensureMonitorLoop inside evaluateMonitoringState already reposted this loop
                // while conditions hold; if it could not, nothing more is scheduled.
            } catch (Throwable ex) {
                Logger.printException(() -> "SleepSensorGuard monitor loop failure", ex);
                if (isPlaying && SmartUtilsSettings.isEnabled()
                        && SmartUtilsSettings.getSleepTimeoutMinutes() > 0) {
                    ensureMonitorLoop();
                }
            }
        }
    };

    private static final Runnable FADE_TICK_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            try {
                if (!isFading) return;

                if (!SmartUtilsSettings.isEnabled() || !isPlaying || !shouldMonitorNow()) {
                    cancelFadeAndRestoreVolume();
                    evaluateMonitoringState();
                    return;
                }

                long elapsed = SystemClock.elapsedRealtime() - fadeStartRealtimeMs;
                if (elapsed >= FADE_DURATION_MS) {
                    finishFadeOut();
                    return;
                }

                if (savedOriginalVolume > 0) {
                    float fraction = 1.0f - ((float) elapsed / (float) FADE_DURATION_MS);
                    int targetVol = Math.max(0, Math.min(savedOriginalVolume, Math.round(savedOriginalVolume * fraction)));
                    if (targetVol != lastAppliedFadeVolume) {
                        setStreamVolumeSafe(targetVol);
                        lastAppliedFadeVolume = targetVol;
                    }
                }
            } catch (Throwable ex) {
                Logger.printException(() -> "SleepSensorGuard fade tick failure", ex);
            }
            if (isFading) {
                MAIN_HANDLER.postDelayed(this, FADE_TICK_MS);
            }
        }
    };

    private static final Runnable VERIFY_PAUSE_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            if (!pauseVerificationPending) return;
            pauseVerificationPending = false;
            try {
                boolean stillPlaying = VideoState.getCurrent() == VideoState.PLAYING;
                if (stillPlaying) {
                    // The pause did not take effect: restore the volume and restart a full
                    // monitoring cycle instead of dropping monitoring altogether.
                    Logger.printDebug(() -> "Auto-sleep pause did not pause playback; restarting monitoring cycle");
                    restoreSavedVolumeNow();
                    lastActivityRealtimeMs = SystemClock.elapsedRealtime();
                    idleBaselineInitialized = true;
                } else {
                    if (pendingVolumeRestore) {
                        restoreSavedVolumeNow();
                    }
                    Utils.showToastShort(str("morphe_smart_utils_sleep_paused_toast"));
                }
            } catch (Throwable ex) {
                Logger.printException(() -> "SleepSensorGuard pause verification failure", ex);
                // evaluateMonitoringState below may immediately start a fresh fade because
                // the idle baseline is old; restore first so that fade cannot persist the
                // already-lowered (0) volume as the "original" volume, and reset the idle
                // baseline like the still-playing branch above so no immediate fade starts.
                restoreSavedVolumeNow();
                lastActivityRealtimeMs = SystemClock.elapsedRealtime();
                idleBaselineInitialized = true;
            }
            evaluateMonitoringState();
        }
    };

    private SleepSensorGuard() {}

    static void init() {
        if (initialized || initScheduled) return;
        try {
            initScheduled = true;
            Utils.runOnMainThreadNowOrLater(() -> {
                if (initOnMainThread()) {
                    initialized = true;
                } else {
                    // Body failed (already logged): allow a later init() call to retry.
                    initScheduled = false;
                }
            });
        } catch (Throwable ex) {
            initScheduled = false;
            Logger.printException(() -> "SleepSensorGuard main-thread init failure", ex);
        }
    }

    private static boolean initOnMainThread() {
        try {
            registerLifecycleCallbacksIfNeeded();

            restorePersistedVolumeIfNeeded();

            Activity currentActivity = Utils.getActivity();
            if (currentActivity != null && !currentActivity.isFinishing() && !currentActivity.isDestroyed()) {
                Window window = currentActivity.getWindow();
                if (window != null && window.getDecorView().getWindowVisibility() == View.VISIBLE) {
                    resumedActivities.add(currentActivity);
                }
            }

            try {
                AddOnApi.addVideoStateListener(SleepSensorGuard::onVideoStateChanged);
            } catch (Throwable ex) {
                Logger.printException(() -> "SleepSensorGuard video-state listener registration failure", ex);
            }
            isPlaying = VideoState.getCurrent() == VideoState.PLAYING;
            // The one baseline reset at init; first monitoring start only sets it if init raced it.
            lastActivityRealtimeMs = SystemClock.elapsedRealtime();
            idleBaselineInitialized = true;
            evaluateMonitoringState();
            return true;
        } catch (Throwable ex) {
            Logger.printException(() -> "SleepSensorGuard initOnMainThread failure", ex);
            return false;
        }
    }

    /**
     * Registers the activity lifecycle callbacks if a context is available yet. Called from
     * init and retried from {@link #evaluateMonitoringState()} for the case where the context
     * was still null at init time.
     */
    private static void registerLifecycleCallbacksIfNeeded() {
        if (lifecycleRegistered) return;
        Context context = Utils.getContext();
        if (context == null) return;
        Context appContext = context.getApplicationContext();
        if (appContext instanceof Application app) {
            try {
                app.registerActivityLifecycleCallbacks(LIFECYCLE_CALLBACKS);
                lifecycleRegistered = true;
            } catch (Throwable ex) {
                Logger.printException(() -> "SleepSensorGuard lifecycle registration failure", ex);
            }
        }
    }

    /**
     * Injection point from MainActivity.dispatchTouchEvent(MotionEvent).
     */
    public static void onTouchEvent(@Nullable MotionEvent event) {
        if (event == null) return;
        // Hot hook (fires for every MOVE): a disabled patch must do no work here.
        if (!SmartUtilsSettings.isEnabled()) return;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN
                || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onUserOrMotionActivity();
            } else {
                MAIN_HANDLER.post(SleepSensorGuard::onUserOrMotionActivity);
            }
        }
    }

    private static void onUserOrMotionActivity() {
        lastActivityRealtimeMs = SystemClock.elapsedRealtime();
        idleBaselineInitialized = true;
        if (pauseVerificationPending) {
            cancelPauseVerification();
        }
        if (isFading) {
            cancelFadeAndRestoreVolume();
        }
    }

    private static void onVideoStateChanged(@Nullable VideoState state) {
        Utils.runOnMainThreadNowOrLater(() -> handleVideoStateChanged(state));
    }

    private static void handleVideoStateChanged(@Nullable VideoState state) {
        boolean nowPlaying = state == VideoState.PLAYING;
        if (isPlaying == nowPlaying) return;
        isPlaying = nowPlaying;

        if (!isPlaying && pendingVolumeRestore) {
            restoreSavedVolumeNow();
        }
        // Deliberately no idle-baseline reset here: a PLAYING transition must not
        // grant a fresh timeout (see class docs).
        evaluateMonitoringState();
    }

    /**
     * @return whether all feature gates (excluding the idle timeout itself) currently pass.
     */
    private static boolean shouldMonitorNow() {
        if (!SmartUtilsSettings.isEnabled() || !isPlaying) return false;
        if (SmartUtilsSettings.getSleepTimeoutMinutes() <= 0) return false;
        if (isExcludedPlayerType()) return false;
        boolean foreground = !resumedActivities.isEmpty();
        // Background/PiP monitoring has no resumed gate, but yields to battery conservation.
        return foreground || !isBatteryConservationNeeded();
    }

    /**
     * Excludes Shorts and inline feed previews (and VR): auto-sleep must not pause those,
     * and a Short playing over a regular video (NONE/HIDDEN) must not fade the regular video.
     */
    private static boolean isExcludedPlayerType() {
        try {
            if (ShortsPlayerState.isOpen()) return true;
            PlayerType playerType = PlayerType.getCurrent();
            return playerType != null
                    && (playerType.isNoneOrHidden()
                    || playerType == PlayerType.INLINE_MINIMAL
                    || playerType == PlayerType.VIRTUAL_REALITY_FULLSCREEN);
        } catch (Throwable ex) {
            if (!playerTypeLookupFailedLogged) {
                playerTypeLookupFailedLogged = true;
                Logger.printException(() -> "Failed to read player type for auto-sleep policy", ex);
            }
            return false;
        }
    }

    private static boolean isBatteryConservationNeeded() {
        try {
            Context context = Utils.getContext();
            if (context == null) return false;
            Context appContext = context.getApplicationContext();
            Context serviceContext = appContext != null ? appContext : context;

            Object powerService = serviceContext.getSystemService(Context.POWER_SERVICE);
            if (powerService instanceof PowerManager powerManager && powerManager.isPowerSaveMode()) {
                return true;
            }

            Object batteryService = serviceContext.getSystemService(Context.BATTERY_SERVICE);
            if (batteryService instanceof BatteryManager batteryManager) {
                int capacity = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (capacity >= 0 && capacity <= LOW_BATTERY_PERCENT) {
                    Intent batteryStatus = serviceContext.registerReceiver(
                            null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                    boolean charging = batteryStatus != null
                            && batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1) != BatteryManager.BATTERY_STATUS_DISCHARGING
                            && batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1) != BatteryManager.BATTERY_STATUS_NOT_CHARGING;
                    if (!charging) return true;
                }
            }
            return false;
        } catch (Throwable ex) {
            if (!batteryLookupFailedLogged) {
                batteryLookupFailedLogged = true;
                Logger.printException(() -> "Failed to evaluate battery state for auto-sleep policy", ex);
            }
            return false;
        }
    }

    private static void evaluateMonitoringState() {
        // Context may have been null at init; retry lifecycle registration.
        registerLifecycleCallbacksIfNeeded();

        boolean excludedNow = isExcludedPlayerType();
        if (prevExcludedPlayerType && !excludedNow) {
            // Returning from an excluded player (Shorts/preview/VR/NONE): the idle time
            // spent there must not count towards the timeout, so reset the baseline via
            // the existing first-monitoring-start path below.
            idleBaselineInitialized = false;
        }
        prevExcludedPlayerType = excludedNow;

        boolean shouldMonitor = shouldMonitorNow();

        if (!shouldMonitor) {
            if (isFading) {
                cancelFadeAndRestoreVolume();
            }
            unregisterSensor();
            motionWindow.clear();
        } else {
            if (!idleBaselineInitialized) {
                // First monitoring start only; sensor registration itself never resets the baseline.
                lastActivityRealtimeMs = SystemClock.elapsedRealtime();
                idleBaselineInitialized = true;
            }
            if (!sensorRegistered) {
                registerSensor();
            }
            if (!isFading && !pauseVerificationPending) {
                int timeoutMin = SmartUtilsSettings.getSleepTimeoutMinutes();
                long idleMs = SystemClock.elapsedRealtime() - lastActivityRealtimeMs;
                if (timeoutMin > 0 && idleMs >= timeoutMin * 60_000L) {
                    startFadeOut();
                }
            }
        }

        if (isPlaying && SmartUtilsSettings.isEnabled()
                && SmartUtilsSettings.getSleepTimeoutMinutes() > 0) {
            ensureMonitorLoop();
        }
    }

    private static void ensureMonitorLoop() {
        if (monitorLoopActive) return;
        monitorLoopActive = true;
        MAIN_HANDLER.removeCallbacks(MONITOR_LOOP_RUNNABLE);
        MAIN_HANDLER.postDelayed(MONITOR_LOOP_RUNNABLE, MONITOR_LOOP_INTERVAL_MS);
    }

    private static void registerSensor() {
        if (sensorRegistered) return;
        Context context = Utils.getContext();
        if (context == null) return;

        Context appContext = context.getApplicationContext();
        Context svcContext = appContext != null ? appContext : context;

        try {
            if (sensorManager == null) {
                Object svc = svcContext.getSystemService(Context.SENSOR_SERVICE);
                if (svc instanceof SensorManager sm) {
                    sensorManager = sm;
                    accelerometer = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                }
            }
            if (sensorManager != null && accelerometer != null) {
                sensorRegistered = sensorManager.registerListener(
                        SENSOR_LISTENER,
                        accelerometer,
                        SensorManager.SENSOR_DELAY_NORMAL,
                        MAIN_HANDLER
                );
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to register accelerometer listener", ex);
            sensorRegistered = false;
        }
    }

    private static void unregisterSensor() {
        if (!sensorRegistered) return;
        sensorRegistered = false;
        hasLastAccel = false;
        if (sensorManager != null) {
            try {
                sensorManager.unregisterListener(SENSOR_LISTENER);
            } catch (Throwable ex) {
                Logger.printException(() -> "Failed to unregister accelerometer listener", ex);
            }
        }
    }

    private static void startFadeOut() {
        if (isFading) return;
        // Never read the current (possibly already fading-lowered) volume as the original:
        // restore any stale saved volume first. evaluateMonitoringState already blocks a
        // new fade while restoring/verifying, this guards every other path.
        if (pendingVolumeRestore || savedOriginalVolume >= 0) {
            restoreSavedVolumeNow();
        }
        AudioManager am = getAudioManager();
        if (am != null && !am.isVolumeFixed()) {
            try {
                savedOriginalVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            } catch (Throwable ex) {
                Logger.printException(() -> "Failed to read stream volume", ex);
                savedOriginalVolume = -1;
            }
        } else {
            savedOriginalVolume = -1;
        }
        // Persist before the fade lowers anything, so a process death mid-fade can be undone on init.
        persistSavedVolume(savedOriginalVolume);
        lastAppliedFadeVolume = savedOriginalVolume;
        isFading = true;
        fadeStartRealtimeMs = SystemClock.elapsedRealtime();
        MAIN_HANDLER.removeCallbacks(FADE_TICK_RUNNABLE);
        MAIN_HANDLER.postDelayed(FADE_TICK_RUNNABLE, FADE_TICK_MS);
    }

    private static void finishFadeOut() {
        if (savedOriginalVolume > 0) {
            setStreamVolumeSafe(0);
        }
        isFading = false;
        MAIN_HANDLER.removeCallbacks(FADE_TICK_RUNNABLE);

        pendingVolumeRestore = savedOriginalVolume >= 0;
        pauseVerificationPending = true;
        sendMediaPause();
        // Keep monitoring (sensor + loop) alive until the verification below:
        // evaluateMonitoringState blocks a new fade while verification is pending.
        MAIN_HANDLER.postDelayed(VERIFY_PAUSE_RUNNABLE, FADE_VERIFY_DELAY_MS);
        evaluateMonitoringState();
    }

    private static void cancelPauseVerification() {
        pauseVerificationPending = false;
        MAIN_HANDLER.removeCallbacks(VERIFY_PAUSE_RUNNABLE);
        if (pendingVolumeRestore) {
            restoreSavedVolumeNow();
        }
    }

    private static void cancelFadeAndRestoreVolume() {
        isFading = false;
        MAIN_HANDLER.removeCallbacks(FADE_TICK_RUNNABLE);
        cancelPauseVerification();
        restoreSavedVolumeNow();
    }

    private static void restoreSavedVolumeNow() {
        pendingVolumeRestore = false;
        if (savedOriginalVolume >= 0) {
            setStreamVolumeSafe(savedOriginalVolume);
            savedOriginalVolume = -1;
            lastAppliedFadeVolume = -1;
        }
        clearPersistedSavedVolume();
    }

    private static void persistSavedVolume(int volume) {
        if (volume < 0) return;
        SharedPreferences prefs = getVolumePrefs();
        if (prefs == null) return;
        try {
            prefs.edit().putInt(KEY_SAVED_VOLUME, volume).commit();
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to persist saved volume", ex);
        }
    }

    private static void clearPersistedSavedVolume() {
        SharedPreferences prefs = getVolumePrefs();
        if (prefs == null) return;
        try {
            // Rare path: commit synchronously so the cleared volume survives process death.
            prefs.edit().remove(KEY_SAVED_VOLUME).commit();
        } catch (Throwable ex) {
            Logger.printDebug(() -> "Failed to clear persisted saved volume: " + ex.getMessage());
        }
    }

    /**
     * Undoes a fade interrupted by process death: if a saved volume was persisted at fade
     * start and never cleared, restore it once on init.
     */
    private static void restorePersistedVolumeIfNeeded() {
        SharedPreferences prefs = getVolumePrefs();
        if (prefs == null) return;
        try {
            int persistedVolume = prefs.getInt(KEY_SAVED_VOLUME, -1);
            if (persistedVolume >= 0) {
                savedOriginalVolume = persistedVolume;
                restoreSavedVolumeNow();
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to restore persisted volume", ex);
        }
    }

    @Nullable
    private static SharedPreferences getVolumePrefs() {
        try {
            Context context = Utils.getContext();
            if (context == null) return null;
            Context appContext = context.getApplicationContext();
            return (appContext != null ? appContext : context)
                    .getSharedPreferences(VOLUME_PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ex) {
            Logger.printDebug(() -> "Failed to open sleep guard preferences: " + ex.getMessage());
            return null;
        }
    }

    private static void setStreamVolumeSafe(int volume) {
        AudioManager am = getAudioManager();
        if (am == null || am.isVolumeFixed()) return;
        try {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int clamped = Math.max(0, Math.min(max, volume));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
        } catch (Throwable ex) {
            Logger.printDebug(() -> "Failed to set stream volume: " + ex.getMessage());
        }
    }

    private static void sendMediaPause() {
        AudioManager am = getAudioManager();
        if (am == null) return;
        try {
            long now = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to dispatch KEYCODE_MEDIA_PAUSE", ex);
        }
    }

    @Nullable
    private static AudioManager getAudioManager() {
        Context context = Utils.getContext();
        if (context == null) return null;
        Context appContext = context.getApplicationContext();
        Object svc = (appContext != null ? appContext : context).getSystemService(Context.AUDIO_SERVICE);
        return svc instanceof AudioManager ? (AudioManager) svc : null;
    }
}
