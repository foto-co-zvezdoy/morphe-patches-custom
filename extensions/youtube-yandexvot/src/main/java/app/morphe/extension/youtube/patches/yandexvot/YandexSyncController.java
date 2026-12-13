/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

/**
 * Pure (Android-free) synchronization decision maker for the dub against the
 * YouTube video position.
 * <p>
 * The guiding rule: a {@code seekTo} on a playing MediaPlayer is audible
 * (re-buffering gap mid-word), so small and medium drift is corrected by
 * temporarily stretching/squeezing the dub playback speed instead. A hard
 * seek is reserved for drift beyond {@link #HARD_SEEK_THRESHOLD_MS} and for
 * user seeks, and is rate-limited to one per {@link #HARD_SEEK_COOLDOWN_MS}.
 * A frozen video position while the video reports PLAYING is treated as
 * YouTube buffering and pauses the dub once until the video moves again.
 * <p>
 * Correction gain is proportional to drift with an asymmetric cap: lagging
 * dub (drift &gt; 0) may speed up by up to +25% (catches up quickly and the
 * fixed-pitch time-stretch keeps it intelligible), leading dub (drift &lt; 0)
 * slows by at most -20%. The full correction is reached at 2500&nbsp;ms of
 * drift (gain 0.0001 per ms), so 600&nbsp;ms already yields a gentle 6%
 * correction. Speed changes are emitted at most once per
 * {@link #SPEED_CHANGE_MIN_INTERVAL_MS} and only when they move by at least
 * 0.01 (the dub player additionally de-duplicates).
 * <p>
 * All times are supplied by the caller ({@code nowMs}, ideally an uptime
 * clock) so the controller is deterministically unit-testable.
 */
final class YandexSyncController {

    enum DecisionType {
        NORMAL,
        CORRECT,
        HARD_SEEK,
        PAUSE_FOR_BUFFERING,
        RESUME_AFTER_BUFFERING
    }

    static final class Decision {
        final DecisionType type;
        /** Speed to apply; always clamped to [0.25, 8]. Equals base unless CORRECT. */
        final float speed;
        /** Seek target for HARD_SEEK, otherwise -1. */
        final long targetPositionMs;
        /** videoPos - dubPos at decision time (positive = dub is behind). */
        final long driftMs;

        Decision(DecisionType type, float speed, long targetPositionMs, long driftMs) {
            this.type = type;
            this.speed = speed;
            this.targetPositionMs = targetPositionMs;
            this.driftMs = driftMs;
        }

        @Override
        public String toString() {
            return type + "(speed=" + speed + ", target=" + targetPositionMs
                    + ", drift=" + driftMs + ")";
        }
    }

    static final long DEADBAND_MS = 200L;
    static final long HARD_SEEK_THRESHOLD_MS = 2_500L;
    static final long HARD_SEEK_COOLDOWN_MS = 3_000L;
    static final long USER_SEEK_JUMP_MS = 1_500L;
    static final long FREEZE_THRESHOLD_MS = 1_500L;
    static final long SPEED_CHANGE_MIN_INTERVAL_MS = 250L;
    static final float SPEED_CHANGE_MIN_DELTA = 0.01f;
    static final float MIN_SPEED = 0.25f;
    static final float MAX_SPEED = 8.0f;
    static final double MAX_SPEEDUP_FRACTION = 0.25;
    static final double MAX_SLOWDOWN_FRACTION = 0.20;
    /** Correction gain per millisecond of drift (full correction at 2500 ms). */
    static final double CORRECTION_PER_MS = 0.0001;
    /**
     * If ticks are further apart than this, the expected video delta is not
     * trusted for user-seek detection (sparse ticks, long pauses): the tick
     * only re-baselines and the drift check decides instead.
     */
    static final long MAX_USER_SEEK_DETECT_GAP_MS = 2_000L;

    private boolean hasLastVideoPos;
    private long lastVideoPosMs;
    private long lastTickNowMs;
    /** Wall time when the video position last changed (freeze detection). */
    private long lastVideoChangeNowMs;
    private long lastDistinctVideoPosMs;
    private boolean hasLastHardSeek;
    private long lastHardSeekNowMs;
    private boolean speedEmitted;
    private float lastEmittedSpeed;
    private long lastSpeedChangeNowMs;
    private boolean bufferingPaused;
    private long bufferingPausedVideoPosMs;

    /** Forgets all tracking; the next tick only establishes a baseline. */
    void reset() {
        hasLastVideoPos = false;
        lastVideoPosMs = 0L;
        lastTickNowMs = 0L;
        lastVideoChangeNowMs = 0L;
        lastDistinctVideoPosMs = 0L;
        hasLastHardSeek = false;
        lastHardSeekNowMs = 0L;
        speedEmitted = false;
        lastEmittedSpeed = 1.0f;
        lastSpeedChangeNowMs = 0L;
        bufferingPaused = false;
        bufferingPausedVideoPosMs = 0L;
    }

    /**
     * Re-baselines position tracking without emitting anything (e.g. on a
     * PLAYING transition, where wall time spent paused must not be mistaken
     * for a user seek). Speed/hard-seek cooldown state is cleared as well so
     * the next decision is computed fresh against the base speed.
     */
    void rebase(long videoPosMs, long nowMs) {
        reset();
        hasLastVideoPos = true;
        lastVideoPosMs = videoPosMs;
        lastTickNowMs = nowMs;
        lastVideoChangeNowMs = nowMs;
        lastDistinctVideoPosMs = videoPosMs;
    }

    boolean isBufferingPaused() {
        return bufferingPaused;
    }

    /**
     * Decides what to do on one video-time tick.
     *
     * @param videoPosMs current YouTube position
     * @param dubPosMs   current dub position (-1 = unknown; tick is a no-op)
     * @param baseSpeed  player playback speed before any sync correction
     * @param videoPlaying whether YouTube reports PLAYING
     * @param dubPlaying whether the dub is actually playing right now
     * @param nowMs      monotonic wall/uptime clock for this tick
     */
    Decision onTick(long videoPosMs, long dubPosMs, float baseSpeed,
                    boolean videoPlaying, boolean dubPlaying, long nowMs) {
        float base = clampSpeed(baseSpeed);
        if (videoPosMs < 0L || dubPosMs < 0L) {
            return new Decision(DecisionType.NORMAL, base, -1L, 0L);
        }
        long driftMs = videoPosMs - dubPosMs;

        boolean videoMoved = hasLastVideoPos && videoPosMs != lastDistinctVideoPosMs;
        long elapsedMs = hasLastVideoPos ? Math.max(0L, nowMs - lastTickNowMs) : 0L;
        long actualDeltaMs = hasLastVideoPos ? videoPosMs - lastVideoPosMs : 0L;
        double expectedDeltaMs = elapsedMs * (double) base;
        double unexplainedJumpMs = actualDeltaMs - expectedDeltaMs;

        // Publish tracking for the next tick before any return below.
        if (!hasLastVideoPos || videoMoved) {
            lastDistinctVideoPosMs = videoPosMs;
            lastVideoChangeNowMs = nowMs;
        }
        hasLastVideoPos = true;
        lastVideoPosMs = videoPosMs;
        lastTickNowMs = nowMs;

        if (!videoPlaying) {
            // User-paused (or not started): nothing to sync, and the baseline
            // above keeps the paused wall-time from looking like a seek later.
            bufferingPaused = false;
            emitSpeed(base, nowMs, true);
            return new Decision(DecisionType.NORMAL, base, -1L, driftMs);
        }

        // Resume from our own buffering pause as soon as the video moves again.
        if (bufferingPaused && videoPosMs != bufferingPausedVideoPosMs) {
            bufferingPaused = false;
            emitSpeed(base, nowMs, true);
            return new Decision(DecisionType.RESUME_AFTER_BUFFERING, base, -1L, driftMs);
        }

        // YouTube buffering: position frozen while supposedly playing.
        if (!bufferingPaused && dubPlaying
                && nowMs - lastVideoChangeNowMs > FREEZE_THRESHOLD_MS) {
            bufferingPaused = true;
            bufferingPausedVideoPosMs = videoPosMs;
            emitSpeed(base, nowMs, true);
            return new Decision(DecisionType.PAUSE_FOR_BUFFERING, base, -1L, driftMs);
        }

        // User seek: the video position jumped by far more than playback
        // speed over the elapsed wall time can explain, while the dub plays.
        if (dubPlaying && !bufferingPaused
                && elapsedMs <= MAX_USER_SEEK_DETECT_GAP_MS
                && Math.abs(unexplainedJumpMs) > USER_SEEK_JUMP_MS
                && hardSeekCooldownElapsed(nowMs)) {
            return hardSeek(videoPosMs, driftMs, base, nowMs);
        }

        // Large drift: the one case where a (rate-limited) hard seek is right.
        if (Math.abs(driftMs) > HARD_SEEK_THRESHOLD_MS && hardSeekCooldownElapsed(nowMs)) {
            return hardSeek(videoPosMs, driftMs, base, nowMs);
        }

        float desired = correctedSpeed(base, driftMs);
        float emitted = throttledSpeed(desired, nowMs);
        DecisionType type = Math.abs(emitted - base) < 1e-6f
                ? DecisionType.NORMAL : DecisionType.CORRECT;
        return new Decision(type, emitted, -1L, driftMs);
    }

    private Decision hardSeek(long videoPosMs, long driftMs, float base, long nowMs) {
        hasLastHardSeek = true;
        lastHardSeekNowMs = nowMs;
        emitSpeed(base, nowMs, true);
        return new Decision(DecisionType.HARD_SEEK, base, videoPosMs, driftMs);
    }

    private boolean hardSeekCooldownElapsed(long nowMs) {
        return !hasLastHardSeek || nowMs - lastHardSeekNowMs >= HARD_SEEK_COOLDOWN_MS;
    }

    /** Proportional correction per the class contract; exactly base in the deadband. */
    static float correctedSpeed(float baseSpeed, long driftMs) {
        float base = clampSpeed(baseSpeed);
        if (Math.abs(driftMs) <= DEADBAND_MS) {
            return base;
        }
        double fraction;
        if (driftMs > 0L) {
            fraction = Math.min(MAX_SPEEDUP_FRACTION, driftMs * CORRECTION_PER_MS);
        } else {
            fraction = -Math.min(MAX_SLOWDOWN_FRACTION, -driftMs * CORRECTION_PER_MS);
        }
        return clampSpeed((float) (base * (1.0 + fraction)));
    }

    /**
     * Applies the minimum-interval / minimum-delta throttle on emitted speed
     * changes. A suppressed change keeps reporting the previously emitted
     * speed so the caller re-applying it is a no-op.
     */
    private float throttledSpeed(float desired, long nowMs) {
        if (speedEmitted && Math.abs(desired - lastEmittedSpeed) < SPEED_CHANGE_MIN_DELTA) {
            return lastEmittedSpeed;
        }
        if (speedEmitted && nowMs - lastSpeedChangeNowMs < SPEED_CHANGE_MIN_INTERVAL_MS) {
            return lastEmittedSpeed;
        }
        emitSpeed(desired, nowMs, false);
        return desired;
    }

    private void emitSpeed(float speed, long nowMs, boolean force) {
        float clamped = clampSpeed(speed);
        if (!force && speedEmitted && Math.abs(clamped - lastEmittedSpeed) < SPEED_CHANGE_MIN_DELTA) {
            return;
        }
        if (!speedEmitted || Math.abs(clamped - lastEmittedSpeed) >= SPEED_CHANGE_MIN_DELTA
                || force) {
            lastEmittedSpeed = clamped;
            lastSpeedChangeNowMs = nowMs;
            speedEmitted = true;
        }
    }

    static float clampSpeed(float speed) {
        if (Float.isNaN(speed) || speed <= 0f) return 1.0f;
        return Math.max(MIN_SPEED, Math.min(MAX_SPEED, speed));
    }
}
