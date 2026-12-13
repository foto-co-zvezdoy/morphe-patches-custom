/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import java.util.ArrayDeque;
import java.util.Queue;

/**
 * Sliding-window motion activity detector (pure Java, no Android APIs).
 * <p>
 * A single accelerometer jolt no longer counts as user activity: activity is
 * reported only once at least {@code minEvents} above-threshold samples were
 * recorded within the last {@code windowMs} milliseconds.
 */
final class MotionActivityWindow {

    private final long windowMs;
    private final int minEvents;
    private final Queue<Long> eventTimesMs = new ArrayDeque<>();

    MotionActivityWindow(long windowMs, int minEvents) {
        this.windowMs = Math.max(1L, windowMs);
        this.minEvents = Math.max(1, minEvents);
    }

    /**
     * Records an above-threshold motion sample at {@code eventTimeMs}.
     *
     * @return whether the window now reports activity.
     */
    boolean record(long eventTimeMs) {
        prune(eventTimeMs);
        eventTimesMs.add(eventTimeMs);
        return eventTimesMs.size() >= minEvents;
    }

    /**
     * @return whether at least {@code minEvents} samples fall inside the window ending at {@code nowMs}.
     */
    boolean isActive(long nowMs) {
        prune(nowMs);
        return eventTimesMs.size() >= minEvents;
    }

    int size() {
        return eventTimesMs.size();
    }

    void clear() {
        eventTimesMs.clear();
    }

    private void prune(long nowMs) {
        long cutoff = nowMs - windowMs;
        while (!eventTimesMs.isEmpty() && eventTimesMs.peek() < cutoff) {
            eventTimesMs.poll();
        }
    }
}
