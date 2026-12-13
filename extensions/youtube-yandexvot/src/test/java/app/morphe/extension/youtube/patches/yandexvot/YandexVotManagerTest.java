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
}
