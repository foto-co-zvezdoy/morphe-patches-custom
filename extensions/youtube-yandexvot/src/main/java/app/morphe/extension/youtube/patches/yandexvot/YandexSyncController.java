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
        /**
         * True only when this HARD_SEEK replaces a RESUME_AFTER_BUFFERING: the dub
         * is currently paused for buffering, so the caller must also restart it
         * after a successful seek. Failed seeks (see the player) must not start it.
         */
        final boolean resumeAfterSeek;

        Decision(DecisionType type, float speed, long targetPositionMs, long driftMs) {
            this(type, speed, targetPositionMs, driftMs, false);
        }

        Decision(DecisionType type, float speed, long targetPositionMs, long driftMs,
                 boolean resumeAfterSeek) {
            this.type = type;
            this.speed = speed;
            this.targetPositionMs = targetPositionMs;
            this.driftMs = driftMs;
            this.resumeAfterSeek = resumeAfterSeek;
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
    /**
     * A user seek with drift beyond this bypasses the 3 s hard-seek cooldown
     * (the user visibly jumped far away; waiting out the cooldown would leave
     * the dub playing the wrong segment for seconds). Drift-driven hard seeks
     * keep the full cooldown.
     */
    static final long USER_SEEK_COOLDOWN_BYPASS_DRIFT_MS = 5_000L;
    private static final float SPEED_CHANGE_EPSILON = 0.001f;

    private boolean hasLastVideoPos;
    private long lastVideoPosMs;
    private long lastTickNowMs;
    /** Base speed seen on the previous tick (range-based user-seek detection). */
    private boolean hasLastBaseSpeed;
    private float lastBaseSpeed = 1.0f;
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
        hasLastBaseSpeed = false;
        lastBaseSpeed = 1.0f;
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
     * Enters the buffering-paused state on behalf of the manager's freeze
     * watchdog (which polls positions directly when video-time ticks stop
     * arriving). This controller remains the single source of truth for the
     * buffering-paused flag: the manager keeps no mirror of it, and the next
     * movement tick emits the matching RESUME decision through here.
     *
     * @return true only on the transition into the paused state
     */
    boolean enterBufferingPause(long videoPosMs, long nowMs) {
        if (bufferingPaused) return false;
        bufferingPaused = true;
        bufferingPausedVideoPosMs = videoPosMs;
        // Anchor freeze detection at the watchdog's observation so a later
        // resume measurement does not reuse a stale change timestamp.
        lastVideoChangeNowMs = nowMs;
        return true;
    }

    /**
     * Forgets the last hard-seek time. Used when the player refuses/fails a seek
     * (e.g. target at or beyond the dub duration): a failed seek must not burn
     * the cooldown, decided by the caller from the seek result (item 20 choice:
     * boolean result + this explicit clear, documented at the call site).
     */
    void clearHardSeekCooldown() {
        hasLastHardSeek = false;
        lastHardSeekNowMs = 0L;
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
        // The base speed may have changed mid-interval (the user picked a new
        // speed): expected playback delta is a range between the previous and
        // current base speeds, and a tick that changed speed is not trusted
        // for user-seek detection at all (see below).
        boolean baseSpeedChanged = !hasLastBaseSpeed
                || Math.abs(base - lastBaseSpeed) > SPEED_CHANGE_EPSILON;
        double unexplainedJumpMs = unexplainedJumpMs(actualDeltaMs, elapsedMs,
                hasLastBaseSpeed ? lastBaseSpeed : base, base);
        double userSeekThresholdMs = userSeekThresholdMs(elapsedMs,
                hasLastBaseSpeed ? lastBaseSpeed : base, base);

        // Publish tracking for the next tick before any return below.
        if (!hasLastVideoPos || videoMoved) {
            lastDistinctVideoPosMs = videoPosMs;
            lastVideoChangeNowMs = nowMs;
        }
        hasLastVideoPos = true;
        lastVideoPosMs = videoPosMs;
        lastTickNowMs = nowMs;
        hasLastBaseSpeed = true;
        lastBaseSpeed = base;

        if (!videoPlaying) {
            // User-paused (or not started): nothing to sync, and the baseline
            // above keeps the paused wall-time from looking like a seek later.
            bufferingPaused = false;
            emitSpeed(base, nowMs, true);
            return new Decision(DecisionType.NORMAL, base, -1L, driftMs);
        }

        // Resume from our own buffering pause as soon as the video moves again.
        // The same tick evaluates drift: a dub that fell far behind while
        // buffering gets one hard seek together with the resume instead of
        // resuming at the stale position first (resumeAfterSeek tells the
        // caller to restart the paused dub after the seek).
        if (bufferingPaused && videoPosMs != bufferingPausedVideoPosMs) {
            bufferingPaused = false;
            if (Math.abs(driftMs) > HARD_SEEK_THRESHOLD_MS && hardSeekCooldownElapsed(nowMs)) {
                return hardSeek(videoPosMs, driftMs, base, nowMs, true);
            }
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
        // Skipped on ticks where the base speed changed (the range above is
        // already generous there, and a speed pick must not look like a seek),
        // and only hard-seeks when the dub is actually displaced by more than
        // the deadband; a far user seek (|drift| > 5 s) bypasses the cooldown.
        boolean userSeekCooldownBypass = Math.abs(driftMs) > USER_SEEK_COOLDOWN_BYPASS_DRIFT_MS;
        if (dubPlaying && !bufferingPaused && !baseSpeedChanged
                && elapsedMs <= MAX_USER_SEEK_DETECT_GAP_MS
                && Math.abs(driftMs) > DEADBAND_MS
                && Math.abs(unexplainedJumpMs) > userSeekThresholdMs
                && (userSeekCooldownBypass || hardSeekCooldownElapsed(nowMs))) {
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
        return hardSeek(videoPosMs, driftMs, base, nowMs, false);
    }

    private Decision hardSeek(long videoPosMs, long driftMs, float base, long nowMs,
                              boolean resumeAfterSeek) {
        hasLastHardSeek = true;
        lastHardSeekNowMs = nowMs;
        emitSpeed(base, nowMs, true);
        return new Decision(DecisionType.HARD_SEEK, base, videoPosMs, driftMs, resumeAfterSeek);
    }

    /**
     * Signed part of {@code actualDeltaMs} that playback at any speed between
     * the previous and current base speed cannot explain over {@code elapsedMs}:
     * 0 inside [{@code elapsed*min}, {@code elapsed*max}], otherwise the distance
     * to the nearest bound. Pure, for the user-seek regression tests.
     */
    static double unexplainedJumpMs(long actualDeltaMs, long elapsedMs,
                                    float lastBaseSpeed, float currentBaseSpeed) {
        float last = clampSpeed(lastBaseSpeed);
        float current = clampSpeed(currentBaseSpeed);
        double low = elapsedMs * (double) Math.min(last, current);
        double high = elapsedMs * (double) Math.max(last, current);
        if (actualDeltaMs > high) return actualDeltaMs - high;
        if (actualDeltaMs < low) return actualDeltaMs - low;
        return 0.0;
    }

    /**
     * User-seek detection threshold: at least {@link #USER_SEEK_JUMP_MS}, scaled
     * by 20% of the largest explainable playback delta so high speeds (8x over
     * a 2 s tick gap explains 16 s of movement) do not false-trigger on jitter.
     */
    static double userSeekThresholdMs(long elapsedMs, float lastBaseSpeed, float currentBaseSpeed) {
        float last = clampSpeed(lastBaseSpeed);
        float current = clampSpeed(currentBaseSpeed);
        double expectedMaxDeltaMs = elapsedMs * (double) Math.max(last, current);
        return Math.max((double) USER_SEEK_JUMP_MS, 0.2 * expectedMaxDeltaMs);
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
