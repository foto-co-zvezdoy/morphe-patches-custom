/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure decision logic of {@link YandexSyncController}: speed-only correction
 * for moderate drift, rate-limited hard seeks, and buffering freeze handling.
 */
public class YandexSyncControllerTest {

    private static YandexSyncController.Decision tick(YandexSyncController controller,
                                                      long videoPos, long dubPos, float base,
                                                      boolean videoPlaying, boolean dubPlaying,
                                                      long nowMs) {
        return controller.onTick(videoPos, dubPos, base, videoPlaying, dubPlaying, nowMs);
    }

    @Test
    public void smallDriftWithinDeadbandIsNormalAtBase() {
        YandexSyncController controller = new YandexSyncController();
        YandexSyncController.Decision d = tick(controller, 10_100L, 10_000L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.NORMAL, d.type);
        assertEquals(1.0f, d.speed, 0.0f);
        assertEquals(-1L, d.targetPositionMs);

        YandexSyncController ahead = new YandexSyncController();
        YandexSyncController.Decision d2 = tick(ahead, 10_000L, 10_100L, 2.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.NORMAL, d2.type);
        assertEquals(2.0f, d2.speed, 0.0f);
    }

    @Test
    public void drift600CorrectsBySpeedWithoutSeek() {
        YandexSyncController behind = new YandexSyncController();
        YandexSyncController.Decision d = tick(behind, 10_600L, 10_000L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.CORRECT, d.type);
        assertEquals(-1L, d.targetPositionMs);
        assertTrue("lagging dub must speed up", d.speed > 1.0f);
        assertTrue("speedup capped at +25%", d.speed <= 1.25f);
        assertEquals(1.06f, d.speed, 0.001f);

        YandexSyncController ahead = new YandexSyncController();
        YandexSyncController.Decision d2 = tick(ahead, 10_000L, 10_600L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.CORRECT, d2.type);
        assertEquals(-1L, d2.targetPositionMs);
        assertTrue("leading dub must slow down", d2.speed < 1.0f);
        assertTrue("slowdown capped at -20%", d2.speed >= 0.8f);
        assertEquals(0.94f, d2.speed, 0.001f);
    }

    @Test
    public void drift2000CorrectsBySpeedWithoutSeek() {
        YandexSyncController behind = new YandexSyncController();
        YandexSyncController.Decision d = tick(behind, 12_000L, 10_000L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.CORRECT, d.type);
        assertEquals(-1L, d.targetPositionMs);
        assertEquals(1.20f, d.speed, 0.001f);

        YandexSyncController ahead = new YandexSyncController();
        YandexSyncController.Decision d2 = tick(ahead, 10_000L, 12_000L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.CORRECT, d2.type);
        assertEquals(-1L, d2.targetPositionMs);
        assertEquals(0.80f, d2.speed, 0.001f);
    }

    @Test
    public void driftAtThresholdCorrectsBeyondThresholdSeeks() {
        YandexSyncController at = new YandexSyncController();
        YandexSyncController.Decision d = tick(at, 12_500L, 10_000L, 1.0f, true, true, 0L);
        assertEquals("drift == 2500ms must not seek",
                YandexSyncController.DecisionType.CORRECT, d.type);
        assertEquals(1.25f, d.speed, 0.001f);

        YandexSyncController beyond = new YandexSyncController();
        YandexSyncController.Decision d2 = tick(beyond, 13_000L, 10_000L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.HARD_SEEK, d2.type);
        assertEquals(13_000L, d2.targetPositionMs);
        assertEquals(1.0f, d2.speed, 0.0f);
        assertEquals(3_000L, d2.driftMs);
    }

    @Test
    public void userSeekJumpHardSeeksOnceWithinCooldown() {
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 1.0f, true, true, 0L);
        tick(controller, 10_300L, 10_300L, 1.0f, true, true, 300L);

        YandexSyncController.Decision seek = tick(controller, 20_000L, 10_600L, 1.0f, true, true, 600L);
        assertEquals(YandexSyncController.DecisionType.HARD_SEEK, seek.type);
        assertEquals(20_000L, seek.targetPositionMs);

        // Dub applied the seek: ordinary movement afterwards must not re-seek.
        YandexSyncController.Decision after = tick(controller, 20_300L, 20_000L, 1.0f, true, true, 900L);
        assertFalse(after.type == YandexSyncController.DecisionType.HARD_SEEK);

        // A second jump inside the 3s cooldown (drift <= 5000ms, so no bypass)
        // is speed-corrected, not sought.
        YandexSyncController.Decision second = tick(controller, 24_000L, 20_300L, 1.0f, true, true, 1_200L);
        assertFalse(second.type == YandexSyncController.DecisionType.HARD_SEEK);
        assertEquals(YandexSyncController.DecisionType.CORRECT, second.type);
        assertEquals(1.25f, second.speed, 0.001f);
    }

    @Test
    public void userSeekFarBeyondCooldownBypassDriftSeeksInsideCooldown() {
        // Regression: a user seek with |drift| > 5000ms bypasses the 3s
        // cooldown (only drift-driven seeks keep it).
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 1.0f, true, true, 0L);
        YandexSyncController.Decision first = tick(controller, 20_000L, 10_300L, 1.0f, true, true, 300L);
        assertEquals(YandexSyncController.DecisionType.HARD_SEEK, first.type);

        // 300ms later (deep inside the cooldown) another far user jump.
        YandexSyncController.Decision bypass = tick(controller, 35_000L, 20_300L, 1.0f, true, true, 600L);
        assertEquals("far user seek must bypass the cooldown",
                YandexSyncController.DecisionType.HARD_SEEK, bypass.type);
        assertEquals(35_000L, bypass.targetPositionMs);
    }

    @Test
    public void speedChangeTickDoesNotTriggerUserSeek() {
        // Regression: a base-speed change mid-interval must not be mistaken
        // for a user seek. At 8x the video legitimately advances 6000ms in a
        // 2000ms gap while the recorded previous speed was 1x.
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 1.0f, true, true, 0L);
        YandexSyncController.Decision d = tick(controller, 16_000L, 16_000L, 8.0f, true, true, 2_000L);
        assertFalse("speed-change tick must not hard-seek",
                d.type == YandexSyncController.DecisionType.HARD_SEEK);
        assertEquals(-1L, d.targetPositionMs);
    }

    @Test
    public void userSeekThresholdScalesAtEightX() {
        // Pure helpers: expected delta at 8x over 2000ms is 16000ms, threshold
        // scales to max(1500, 0.2*16000) = 3200ms.
        assertEquals(3200.0,
                YandexSyncController.userSeekThresholdMs(2_000L, 8.0f, 8.0f), 0.0);
        assertEquals(1500.0,
                YandexSyncController.userSeekThresholdMs(300L, 1.0f, 1.0f), 0.0);
        // Range logic: 6000ms over 2000ms is fully explained between 1x and 8x.
        assertEquals(0.0,
                YandexSyncController.unexplainedJumpMs(6_000L, 2_000L, 1.0f, 8.0f), 0.0);
        assertEquals(2_000.0,
                YandexSyncController.unexplainedJumpMs(18_000L, 2_000L, 8.0f, 8.0f), 0.0);

        // Behavioural: 2000ms of unexplained movement at 8x stays under the
        // scaled threshold, so no user-seek hard seek fires.
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 8.0f, true, true, 0L);
        YandexSyncController.Decision d = tick(controller, 28_000L, 26_000L, 8.0f, true, true, 2_000L);
        assertFalse("sub-threshold unexplained jump at 8x must not hard-seek",
                d.type == YandexSyncController.DecisionType.HARD_SEEK);
    }

    @Test
    public void resumeAfterBufferingWithLargeDriftHardSeeksWithResume() {
        // Regression: resuming after buffering with |drift| > 2500ms must emit
        // HARD_SEEK (carrying resumeAfterSeek) in the same tick, not a plain
        // resume at the stale dub position.
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 1.0f, true, true, 0L);
        tick(controller, 10_000L, 10_500L, 1.0f, true, true, 500L);
        tick(controller, 10_000L, 11_000L, 1.0f, true, true, 1_000L);
        YandexSyncController.Decision pause =
                tick(controller, 10_000L, 11_500L, 1.0f, true, true, 2_000L);
        assertEquals(YandexSyncController.DecisionType.PAUSE_FOR_BUFFERING, pause.type);

        YandexSyncController.Decision resume =
                tick(controller, 15_000L, 11_500L, 1.0f, true, false, 3_000L);
        assertEquals(YandexSyncController.DecisionType.HARD_SEEK, resume.type);
        assertEquals(15_000L, resume.targetPositionMs);
        assertTrue("resume hard seek must tell the caller to restart the dub",
                resume.resumeAfterSeek);
        assertFalse(controller.isBufferingPaused());
    }

    @Test
    public void frozenVideoPosPausesOnceAndResumesOnMovement() {
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 1.0f, true, true, 0L);
        tick(controller, 10_000L, 10_500L, 1.0f, true, true, 500L);
        YandexSyncController.Decision atThreshold =
                tick(controller, 10_000L, 11_500L, 1.0f, true, true, 1_500L);
        assertFalse(atThreshold.type == YandexSyncController.DecisionType.PAUSE_FOR_BUFFERING);

        YandexSyncController.Decision pause =
                tick(controller, 10_000L, 12_000L, 1.0f, true, true, 2_000L);
        assertEquals(YandexSyncController.DecisionType.PAUSE_FOR_BUFFERING, pause.type);
        assertTrue(controller.isBufferingPaused());

        // Still frozen (dub now paused by the manager): no second pause.
        YandexSyncController.Decision stillFrozen =
                tick(controller, 10_000L, 12_000L, 1.0f, true, false, 2_500L);
        assertFalse(stillFrozen.type == YandexSyncController.DecisionType.PAUSE_FOR_BUFFERING);

        YandexSyncController.Decision resume =
                tick(controller, 10_300L, 12_000L, 1.0f, true, false, 3_000L);
        assertEquals(YandexSyncController.DecisionType.RESUME_AFTER_BUFFERING, resume.type);
        assertEquals(1.0f, resume.speed, 0.0f);
        assertFalse(controller.isBufferingPaused());
    }

    @Test
    public void freezeDoesNotPauseWhenVideoNotPlaying() {
        YandexSyncController controller = new YandexSyncController();
        tick(controller, 10_000L, 10_000L, 1.0f, false, false, 0L);
        YandexSyncController.Decision d = tick(controller, 10_000L, 10_000L, 1.0f, false, false, 5_000L);
        assertEquals(YandexSyncController.DecisionType.NORMAL, d.type);
        assertFalse(controller.isBufferingPaused());
    }

    @Test
    public void returnsExactlyToBaseWhenDriftClears() {
        YandexSyncController controller = new YandexSyncController();
        YandexSyncController.Decision corrected =
                tick(controller, 10_600L, 10_000L, 1.0f, true, true, 0L);
        assertEquals(YandexSyncController.DecisionType.CORRECT, corrected.type);

        YandexSyncController.Decision back =
                tick(controller, 10_900L, 10_900L, 1.0f, true, true, 300L);
        assertEquals(YandexSyncController.DecisionType.NORMAL, back.type);
        assertEquals(1.0f, back.speed, 0.0f);
    }

    @Test
    public void speedNeverExceedsClampAtBase8() {
        YandexSyncController controller = new YandexSyncController();
        YandexSyncController.Decision d = tick(controller, 12_000L, 10_000L, 8.0f, true, true, 0L);
        assertFalse(d.type == YandexSyncController.DecisionType.HARD_SEEK);
        assertEquals(8.0f, d.speed, 0.0f);

        assertEquals(8.0f, YandexSyncController.correctedSpeed(8.0f, 2_500L), 0.0f);
        assertEquals(8.0f, YandexSyncController.correctedSpeed(16.0f, 2_000L), 0.0f);
        assertEquals(6.4f, YandexSyncController.correctedSpeed(8.0f, -2_000L), 0.001f);
        assertEquals(0.25f, YandexSyncController.clampSpeed(0.1f), 0.0f);
        assertEquals(1.0f, YandexSyncController.clampSpeed(Float.NaN), 0.0f);
    }

    @Test
    public void speedChangesAreThrottledTo250ms() {
        YandexSyncController controller = new YandexSyncController();
        YandexSyncController.Decision first =
                tick(controller, 10_600L, 10_000L, 1.0f, true, true, 0L);
        assertEquals(1.06f, first.speed, 0.001f);

        // 100ms later drift grew: the stronger correction is held back.
        YandexSyncController.Decision throttled =
                tick(controller, 12_000L, 10_000L, 1.0f, true, true, 100L);
        assertEquals(1.06f, throttled.speed, 0.001f);

        YandexSyncController.Decision later =
                tick(controller, 12_300L, 10_300L, 1.0f, true, true, 400L);
        assertEquals(1.20f, later.speed, 0.001f);
    }

    @Test
    public void unknownDubPositionIsANoOp() {
        YandexSyncController controller = new YandexSyncController();
        YandexSyncController.Decision d = tick(controller, 10_000L, -1L, 1.5f, true, false, 0L);
        assertEquals(YandexSyncController.DecisionType.NORMAL, d.type);
        assertEquals(1.5f, d.speed, 0.0f);
        assertEquals(-1L, d.targetPositionMs);
    }
}
