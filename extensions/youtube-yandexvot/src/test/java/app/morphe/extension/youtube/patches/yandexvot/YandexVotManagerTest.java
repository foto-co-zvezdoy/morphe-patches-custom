/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class YandexVotManagerTest {

    @Test
    public void durationGuards() {
        assertTrue(YandexVotManager.isUnknownDuration(0L));
        assertTrue(YandexVotManager.isUnknownDuration(-1L));
        assertFalse(YandexVotManager.isUnknownDuration(1000L));

        assertFalse(YandexVotManager.isTooLongDuration(YandexVotManager.MAX_VIDEO_DURATION_MS));
        assertTrue(YandexVotManager.isTooLongDuration(YandexVotManager.MAX_VIDEO_DURATION_MS + 1L));
        assertFalse(YandexVotManager.isTooLongDuration(60L * 60L * 1000L));
    }

    @Test
    public void freezeWatchdogPausesOnlyWhilePlayingAndDubSounding() {
        // Frozen >2000ms while PLAYING with the dub sounding: pause.
        assertTrue(YandexVotManager.shouldPauseForFreezeWatchdog(
                true, true, 10_000L, 7_000L));
        // Exactly at the threshold: not yet.
        assertFalse(YandexVotManager.shouldPauseForFreezeWatchdog(
                true, true, 9_000L, 7_000L));
        // User pause (VideoState != PLAYING) must never trigger it.
        assertFalse(YandexVotManager.shouldPauseForFreezeWatchdog(
                true, false, 20_000L, 0L));
        // Dub not sounding: nothing (more) to pause.
        assertFalse(YandexVotManager.shouldPauseForFreezeWatchdog(
                false, true, 20_000L, 0L));
    }
}
