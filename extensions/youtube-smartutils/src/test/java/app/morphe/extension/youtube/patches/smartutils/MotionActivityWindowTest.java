/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MotionActivityWindowTest {

    private static final long WINDOW_MS = 10_000L;
    private static final int MIN_EVENTS = 5;

    @Test
    public void singleJoltIsNotActivityButBurstIs() {
        MotionActivityWindow window = new MotionActivityWindow(WINDOW_MS, MIN_EVENTS);

        assertFalse(window.record(1_000L));
        assertFalse(window.record(1_500L));
        assertFalse(window.record(2_000L));
        assertFalse(window.record(2_500L));
        assertTrue(window.record(3_000L));
    }

    @Test
    public void sparseEventsNeverReachThresholdInAnyWindow() {
        MotionActivityWindow window = new MotionActivityWindow(WINDOW_MS, MIN_EVENTS);

        // One event every 3 seconds: at most 4 fall into any 10s window.
        for (int i = 0; i < 20; i++) {
            assertFalse(window.record(i * 3_000L));
        }
        assertFalse(window.isActive(19 * 3_000L));
    }

    @Test
    public void eventsExpireFromWindow() {
        MotionActivityWindow window = new MotionActivityWindow(WINDOW_MS, MIN_EVENTS);

        for (int i = 0; i < MIN_EVENTS; i++) {
            window.record(1_000L + i * 100L);
        }
        assertTrue(window.isActive(2_000L));
        // Past the window, the old burst no longer counts.
        assertFalse(window.isActive(2_000L + WINDOW_MS + 1L));
    }

    @Test
    public void laterBurstAfterExpiryNeedsFullCountAgain() {
        MotionActivityWindow window = new MotionActivityWindow(WINDOW_MS, MIN_EVENTS);

        for (int i = 0; i < MIN_EVENTS; i++) {
            window.record(1_000L + i * 100L);
        }
        long later = 1_000L + WINDOW_MS + 5_000L;
        assertFalse(window.record(later));
        assertFalse(window.record(later + 100L));
        assertFalse(window.record(later + 200L));
        assertFalse(window.record(later + 300L));
        assertTrue(window.record(later + 400L));
    }

    @Test
    public void eventsExactlyAtWindowEdgeStillCount() {
        MotionActivityWindow window = new MotionActivityWindow(WINDOW_MS, MIN_EVENTS);
        for (int i = 0; i < MIN_EVENTS; i++) {
            window.record(i * 100L);
        }
        // Oldest event sits exactly at now - window: still inside.
        assertTrue(window.isActive(WINDOW_MS));
        // One millisecond later it expires and the burst drops below the threshold.
        assertFalse(window.isActive(WINDOW_MS + 1L));
    }

    @Test
    public void clearForgetsEvents() {
        MotionActivityWindow window = new MotionActivityWindow(WINDOW_MS, MIN_EVENTS);

        for (int i = 0; i < MIN_EVENTS; i++) {
            window.record(1_000L + i * 100L);
        }
        assertTrue(window.isActive(2_000L));

        window.clear();
        assertFalse(window.isActive(2_000L));
    }
}
