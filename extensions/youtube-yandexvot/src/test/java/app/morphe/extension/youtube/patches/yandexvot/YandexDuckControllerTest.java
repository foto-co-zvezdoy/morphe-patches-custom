/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Ballistics timeline tests for {@link YandexDuckController}.
 * Speech level is at/above {@link YandexDuckController#SPEECH_THRESHOLD};
 * UNKNOWN (-1) is treated as speech (static duck fallback).
 */
public class YandexDuckControllerTest {

    private static final int SPEECH = YandexDuckController.SPEECH_THRESHOLD;
    private static final int SILENCE = 0;
    private static final float EPS = 0.001f;

    private static YandexDuckController startedAt(float targetDuck) {
        YandexDuckController controller = new YandexDuckController();
        controller.setTargetDuck(targetDuck);
        controller.start();
        return controller;
    }

    @Test
    public void silenceFromStartStaysAtFullVolume() {
        YandexDuckController controller = startedAt(0.1f);
        assertEquals(1.0f, controller.update(0L, SILENCE), EPS);
        assertEquals(1.0f, controller.update(1_000L, SILENCE), EPS);
    }

    @Test
    public void architectTimelineTargetPointOne() {
        YandexDuckController controller = startedAt(0.1f);
        assertEquals(1.0f, controller.update(1_000L, SPEECH), EPS);
        assertEquals(0.55f, controller.update(1_060L, SPEECH), EPS);
        assertEquals(0.1f, controller.update(1_120L, SPEECH), EPS);
        assertEquals(YandexDuckController.Phase.DUCKED, controller.getPhase());
        // 200 ms of silence: still held.
        assertEquals(0.1f, controller.update(1_320L, SILENCE), EPS);
        assertEquals(YandexDuckController.Phase.HOLD, controller.getPhase());
        // 500 ms of silence: hold boundary, still held.
        assertEquals(0.1f, controller.update(1_620L, SILENCE), EPS);
        // 675 ms of silence: 175 ms into the 350 ms release.
        assertEquals(0.55f, controller.update(1_795L, SILENCE), EPS);
        assertEquals(YandexDuckController.Phase.RELEASE, controller.getPhase());
        // 850 ms of silence: release complete.
        assertEquals(1.0f, controller.update(1_970L, SILENCE), EPS);
        assertEquals(YandexDuckController.Phase.IDLE, controller.getPhase());
    }

    @Test
    public void silence600SingleCallFromSteadyDuck() {
        YandexDuckController controller = startedAt(0.2f);
        controller.update(1_000L, SPEECH);
        assertEquals(0.2f, controller.update(1_120L, SPEECH), EPS);
        // One single silence tick 600 ms later: 100 ms of release, not a full jump to 1.0.
        assertEquals(0.4286f, controller.update(1_720L, SILENCE), 0.001f);
    }

    @Test
    public void speechAfterLongGapSingleCallReachesTarget() {
        YandexDuckController controller = startedAt(0.2f);
        assertEquals(1.0f, controller.update(1_000L, SPEECH), EPS);
        // One call 1000 ms later: the whole 120 ms attack has elapsed.
        assertEquals(0.2f, controller.update(2_000L, SPEECH), EPS);
    }

    @Test
    public void speechDuringReleaseReattacksFromCurrent() {
        YandexDuckController controller = startedAt(0.1f);
        controller.update(1_000L, SPEECH);
        controller.update(1_120L, SPEECH);
        assertEquals(0.55f, controller.update(1_795L, SILENCE), EPS);
        // Speech returns at 1800: the release curve value there (180/350 through
        // the release from 0.1) is the attack start, 0.5629.
        assertEquals(0.5629f, controller.update(1_800L, SPEECH), 0.001f);
        // 60 ms into the new full 120 ms attack.
        assertEquals(0.3314f, controller.update(1_860L, SPEECH), 0.001f);
        assertEquals(0.1f, controller.update(1_920L, SPEECH), EPS);
    }

    @Test
    public void interruptedAttackFreezesInHoldThenReleasesFromFrozen() {
        YandexDuckController controller = startedAt(0.1f);
        controller.update(1_000L, SPEECH);
        assertEquals(0.55f, controller.update(1_060L, SPEECH), EPS);
        // Blip ends after 60 ms of attack: frozen at the partial value during hold.
        assertEquals(0.55f, controller.update(1_070L, SILENCE), EPS);
        assertEquals(0.55f, controller.update(1_560L, SILENCE), EPS);
        // 850 ms after the last speech tick the release from the frozen value ends.
        assertEquals(1.0f, controller.update(1_910L, SILENCE), EPS);
    }

    @Test
    public void clearInstantlyRestoresAndIsIdempotent() {
        YandexDuckController controller = startedAt(0.1f);
        controller.update(1_000L, SPEECH);
        controller.update(1_120L, SPEECH);
        assertEquals(0.1f, controller.currentMultiplier(), EPS);
        controller.clear();
        assertEquals(1.0f, controller.currentMultiplier(), EPS);
        assertEquals(1.0f, controller.update(2_000L, SPEECH), EPS);
        controller.clear();
        controller.stopAndClear();
        assertEquals(1.0f, controller.currentMultiplier(), EPS);
    }

    @Test
    public void targetZeroDucksToZeroAndReleasesToOne() {
        YandexDuckController controller = startedAt(0.0f);
        controller.update(1_000L, SPEECH);
        assertEquals(0.0f, controller.update(1_120L, SPEECH), EPS);
        assertEquals(0.0f, controller.update(1_620L, SILENCE), EPS);
        assertEquals(1.0f, controller.update(1_970L, SILENCE), EPS);
    }

    @Test
    public void unknownLevelFallsBackToStaticTargetDuck() {
        YandexDuckController controller = startedAt(0.2f);
        assertEquals(1.0f, controller.update(0L, YandexLevelMapBuilder.UNKNOWN), EPS);
        assertEquals(0.6f, controller.update(60L, YandexLevelMapBuilder.UNKNOWN), EPS);
        assertEquals(0.2f, controller.update(120L, YandexLevelMapBuilder.UNKNOWN), EPS);
        // Unknown never releases to full volume while playing.
        assertEquals(0.2f, controller.update(5_000L, YandexLevelMapBuilder.UNKNOWN), EPS);
    }

    @Test
    public void thresholdBoundaryFromConstant() {
        YandexDuckController controller = startedAt(0.2f);
        controller.update(1_000L, SPEECH);
        assertEquals(0.6f, controller.update(1_060L, SPEECH), EPS);
        assertEquals(0.2f, controller.update(1_120L, SPEECH), EPS);
        // threshold-1 is silence: after 600 ms the value releases (no longer ducked).
        float afterSilence = controller.update(1_720L, SPEECH - 1);
        assertEquals(0.4286f, afterSilence, 0.001f);
        // threshold itself is speech: a new attack starts from the release-curve
        // value at that instant (0.5657 at 1780) and ramps back down.
        float speechStart = controller.update(1_780L, SPEECH);
        assertEquals(0.5657f, speechStart, 0.001f);
        float afterSpeech = controller.update(1_840L, SPEECH);
        assertTrue("threshold must behave as speech", afterSpeech < speechStart);
    }

    @Test
    public void zeroAndNegativeDtDoNotJump() {
        YandexDuckController controller = startedAt(0.2f);
        float first = controller.update(1_000L, SPEECH);
        assertEquals(first, controller.update(1_000L, SPEECH), EPS);
        // Clock going backwards is clamped by progress math: no value jump.
        assertEquals(1.0f, controller.update(900L, SPEECH), EPS);
        assertEquals(0.2f, controller.update(1_120L, SPEECH), EPS);
    }

    @Test
    public void hugeDtDoesNotOverflow() {
        YandexDuckController controller = startedAt(0.2f);
        controller.update(1_000L, SPEECH);
        assertEquals(0.2f, controller.update(1_120L, SPEECH), EPS);
        assertEquals(1.0f, controller.update(10_000_000L, SILENCE), EPS);
    }

    @Test
    public void targetChangeRebasesRampAndSameValueIsNoop() {
        YandexDuckController controller = startedAt(0.2f);
        controller.update(1_000L, SPEECH);
        // Re-setting the same target every tick must not restart the ramp.
        controller.setTargetDuck(0.2f);
        assertEquals(0.6f, controller.update(1_060L, SPEECH), EPS);
        controller.setTargetDuck(0.2f);
        assertEquals(0.2f, controller.update(1_120L, SPEECH), EPS);

        // A real change mid-attack rebases from the current value over a full 120 ms.
        YandexDuckController rebased = startedAt(0.2f);
        rebased.update(1_000L, SPEECH);
        assertEquals(0.6f, rebased.update(1_060L, SPEECH), EPS);
        rebased.setTargetDuck(0.0f);
        assertEquals(0.3f, rebased.update(1_120L, SPEECH), EPS);
        assertEquals(0.0f, rebased.update(1_180L, SPEECH), EPS);
    }

    @Test
    public void targetChangeInHoldDoesNotJerkValue() {
        YandexDuckController controller = startedAt(0.2f);
        controller.update(1_000L, SPEECH);
        controller.update(1_120L, SPEECH);
        assertEquals(0.2f, controller.update(1_320L, SILENCE), EPS);
        controller.setTargetDuck(0.0f);
        assertEquals(0.2f, controller.update(1_400L, SILENCE), EPS);
        assertEquals(1.0f, controller.update(1_970L, SILENCE), EPS);
    }

    @Test
    public void inputClamps() {
        YandexDuckController controller = new YandexDuckController();
        controller.setTargetDuck(Float.NaN);
        assertEquals(0.0f, controller.getTargetDuck(), EPS);
        controller.setTargetDuck(2.0f);
        assertEquals(1.0f, controller.getTargetDuck(), EPS);
        controller.setTargetDuck(-1.0f);
        assertEquals(0.0f, controller.getTargetDuck(), EPS);

        // Levels above 255 are clamped and behave as speech like 255.
        controller.setTargetDuck(0.2f);
        controller.start();
        controller.update(1_000L, 300);
        assertEquals(0.6f, controller.update(1_060L, 255), EPS);
    }

    @Test
    public void notPlayingAlwaysReturnsFullVolume() {
        YandexDuckController controller = new YandexDuckController();
        controller.setTargetDuck(0.1f);
        assertEquals(1.0f, controller.update(1_000L, SPEECH), EPS);
        assertEquals(1.0f, controller.currentMultiplier(), EPS);
    }

    @Test
    public void shiftTimelineByPreservesRampAcrossBuffering() {
        YandexDuckController controller = startedAt(0.2f);
        controller.update(1_000L, SPEECH);
        // Mid-attack at 60 ms, then buffering suspends ticking for 10 s.
        assertEquals(0.6f, controller.update(1_060L, SPEECH), EPS);
        controller.shiftTimelineBy(0L);
        controller.shiftTimelineBy(10_000L);
        // The attack resumes where it paused: it completes 60 ms of wall
        // clock after the (shifted) start instead of jumping to the target
        // or restarting from 1.0.
        assertEquals(0.2f, controller.update(11_120L, SPEECH), EPS);
        assertEquals(YandexDuckController.Phase.DUCKED, controller.getPhase());
        // Hold/release anchors moved with the shift too: speech ended at the
        // shifted 11_120, so 600 ms later the release is 100 ms in.
        assertEquals(0.4286f, controller.update(11_720L, SILENCE), 0.001f);
    }

    @Test
    public void seekSafetyProviderSwitchUsesWallClock() {
        // Two positional maps: index 0..3 speech, then a seek lands on a silence
        // map. Hold/release must follow wall-clock speech timing, not positions.
        byte[][] maps = {
                {(byte) 200, (byte) 200, (byte) 200, (byte) 200},
                {0, 0, 0, 0, 0, 0, 0, 0}
        };
        YandexDuckController controller = startedAt(0.1f);
        int speechMap = 0;
        long[] speechTimes = {1_000L, 1_060L, 1_120L};
        float value = 1.0f;
        for (long now : speechTimes) {
            int level = maps[speechMap][YandexLevelMapBuilder.windowIndexForPosition(now - 1_000L, maps[speechMap].length)];
            value = controller.update(now, level);
        }
        assertEquals(0.1f, value, EPS);

        // Simulated seek at wall-clock 1320: provider now reads the silence map.
        speechMap = 1;
        int silenceLevel = maps[speechMap][YandexLevelMapBuilder.windowIndexForPosition(0L, maps[speechMap].length)];
        assertEquals(0.1f, controller.update(1_320L, silenceLevel), EPS);
        silenceLevel = maps[speechMap][YandexLevelMapBuilder.windowIndexForPosition(50L, maps[speechMap].length)];
        assertEquals(0.55f, controller.update(1_795L, silenceLevel), EPS);
        assertEquals(1.0f, controller.update(1_970L, silenceLevel), EPS);
    }
}
