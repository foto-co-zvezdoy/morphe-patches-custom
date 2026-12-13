/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import java.time.LocalDate;

/**
 * Pure arithmetic for {@link DailyWatchTracker} (no Android APIs), so it can be unit tested on the JVM.
 */
final class WatchTimeMath {

    /** Playback speeds outside this range are treated as unknown and clamped. */
    private static final float MIN_SPEED = 0.1f;
    private static final float MAX_SPEED = 16.0f;

    /**
     * Tolerance for a forward position jump before it is treated as a seek:
     * twice the position advance expected from the wall-clock delta, plus slack for callback jitter.
     */
    private static final long SEEK_SLACK_MS = 2_000L;

    private static final long DAY_MS = 86_400_000L;

    private WatchTimeMath() {}

    static float clampSpeed(float speed) {
        if (Float.isNaN(speed) || Float.isInfinite(speed) || speed <= 0.0f) {
            return 1.0f;
        }
        return Math.max(MIN_SPEED, Math.min(MAX_SPEED, speed));
    }

    /**
     * Converts a playback-position delta into credited watch time.
     * <p>
     * The position delta already includes the playback speed, so it is divided by the speed to get
     * wall-clock-equivalent seconds. A backward jump (seek back, new video, stall) credits nothing.
     * A forward jump far beyond what could have been played in the wall-clock delta is a seek:
     * only the wall-clock delta itself is credited, so skipped content is not counted as watched.
     *
     * @return credited milliseconds, never negative.
     */
    static long creditedMs(long previousPositionMs, long newPositionMs, long wallDeltaMs, float speed) {
        if (previousPositionMs < 0L || newPositionMs < 0L || wallDeltaMs <= 0L) {
            return 0L;
        }
        long positionDeltaMs = newPositionMs - previousPositionMs;
        if (positionDeltaMs <= 0L) {
            return 0L;
        }
        float clampedSpeed = clampSpeed(speed);
        double expectedAdvanceMs = (double) wallDeltaMs * clampedSpeed;
        if ((double) positionDeltaMs > expectedAdvanceMs * 2.0 + SEEK_SLACK_MS) {
            return wallDeltaMs;
        }
        return (long) ((double) positionDeltaMs / clampedSpeed);
    }

    /**
     * Splits a duration into {@code [hours, minutes]} for display formatting.
     */
    static long[] hoursMinutes(long totalSeconds) {
        long clamped = Math.max(0L, totalSeconds);
        long totalMinutes = clamped / 60L;
        return new long[]{totalMinutes / 60L, totalMinutes % 60L};
    }

    static String dayKey(LocalDate date) {
        return date.toString();
    }

    /**
     * @return whether {@code today} falls on a different calendar day than {@code currentDayKey}.
     */
    static boolean isNewDay(String currentDayKey, LocalDate today) {
        return currentDayKey == null || !dayKey(today).equals(currentDayKey);
    }

    /**
     * Splits a watch-time delta at the local midnight boundary.
     *
     * @param deltaMs    duration to split, clamped to zero when negative.
     * @param msIntoDayMs milliseconds already elapsed in the local day at the start of the
     *                    interval; normalized into {@code [0, DAY_MS)}.
     * @return {@code [beforeMidnightMs, afterMidnightMs]}; the first element is credited to
     * the day the interval started in, the second to the following day.
     */
    static long[] splitDeltaAtMidnight(long deltaMs, long msIntoDayMs) {
        long delta = Math.max(0L, deltaMs);
        long intoDay = msIntoDayMs % DAY_MS;
        if (intoDay < 0L) intoDay += DAY_MS;
        long remainingTodayMs = DAY_MS - intoDay;
        if (delta <= remainingTodayMs) {
            return new long[]{delta, 0L};
        }
        return new long[]{remainingTodayMs, delta - remainingTodayMs};
    }
}
