/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.time.LocalDate;

public class WatchTimeMathTest {

    @Test
    public void creditedMsAtNormalSpeedEqualsPositionDelta() {
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 11_000L, 1_000L, 1.0f));
    }

    @Test
    public void creditedMsDividesByPlaybackSpeed() {
        // 2x playback advances the position twice as fast; wall-equivalent credit stays 1s.
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 12_000L, 1_000L, 2.0f));
        // 0.5x playback advances half as fast.
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 10_500L, 1_000L, 0.5f));
    }

    @Test
    public void creditedMsCreditsLessWhileBuffering() {
        // Wall clock passes but the position barely moves.
        assertEquals(200L, WatchTimeMath.creditedMs(10_000L, 10_200L, 1_000L, 1.0f));
    }

    @Test
    public void creditedMsCreditsNothingOnBackwardJump() {
        assertEquals(0L, WatchTimeMath.creditedMs(11_000L, 10_000L, 1_000L, 1.0f));
        assertEquals(0L, WatchTimeMath.creditedMs(10_000L, 10_000L, 1_000L, 1.0f));
    }

    @Test
    public void creditedMsCapsForwardSeekToWallDelta() {
        // A minute-long seek forward in one wall second credits only that second.
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 70_000L, 1_000L, 1.0f));
    }

    @Test
    public void creditedMsHandlesInvalidInputs() {
        assertEquals(0L, WatchTimeMath.creditedMs(-1L, 11_000L, 1_000L, 1.0f));
        assertEquals(0L, WatchTimeMath.creditedMs(10_000L, -1L, 1_000L, 1.0f));
        assertEquals(0L, WatchTimeMath.creditedMs(10_000L, 11_000L, 0L, 1.0f));
        // Unknown speeds fall back to 1x.
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 11_000L, 1_000L, 0.0f));
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 11_000L, 1_000L, Float.NaN));
    }

    @Test
    public void creditedMsFallsBackToNormalSpeedForInvalidSpeeds() {
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 11_000L, 1_000L, Float.POSITIVE_INFINITY));
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 11_000L, 1_000L, Float.NEGATIVE_INFINITY));
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 11_000L, 1_000L, -2.0f));
        assertEquals(1.0f, WatchTimeMath.clampSpeed(Float.NaN), 0.0f);
        assertEquals(1.0f, WatchTimeMath.clampSpeed(0.0f), 0.0f);
        assertEquals(16.0f, WatchTimeMath.clampSpeed(100.0f), 0.0f);
        assertEquals(0.1f, WatchTimeMath.clampSpeed(0.01f), 0.0f);
    }

    @Test
    public void creditedMsSeekForwardAtSpeedCapsToWallDelta() {
        // At 2x a 100s jump in 1 wall second is a seek: credit is the wall second, not 50s.
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 110_000L, 1_000L, 2.0f));
        assertEquals(1_000L, WatchTimeMath.creditedMs(10_000L, 110_000L, 1_000L, Float.NaN));
    }

    @Test
    public void hoursMinutesSplitsDurations() {
        assertArrayEquals(new long[]{0L, 0L}, WatchTimeMath.hoursMinutes(0L));
        assertArrayEquals(new long[]{0L, 0L}, WatchTimeMath.hoursMinutes(59L));
        assertArrayEquals(new long[]{0L, 1L}, WatchTimeMath.hoursMinutes(60L));
        assertArrayEquals(new long[]{1L, 1L}, WatchTimeMath.hoursMinutes(3_661L));
        assertArrayEquals(new long[]{25L, 1L}, WatchTimeMath.hoursMinutes(90_061L));
    }

    @Test
    public void hoursMinutesClampsNegativeDurations() {
        assertArrayEquals(new long[]{0L, 0L}, WatchTimeMath.hoursMinutes(-3_600L));
    }

    @Test
    public void dayRolloverDetectsNewDay() {
        LocalDate today = LocalDate.of(2026, 12, 12);
        assertFalse(WatchTimeMath.isNewDay("2026-12-12", today));
        assertTrue(WatchTimeMath.isNewDay("2026-12-11", today));
        assertTrue(WatchTimeMath.isNewDay("", today));
        assertTrue(WatchTimeMath.isNewDay(null, today));
        assertEquals("2026-12-12", WatchTimeMath.dayKey(today));
    }
}
