/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;
import static app.morphe.extension.shared.settings.Setting.parent;

import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.StringSetting;

/**
 * Settings for Hide Watched Videos add-on.
 */
public final class HideWatchedSettings {

    // No rebootApp argument: the filter and tracker re-check get() on every call,
    // so toggling this setting takes effect without restarting the app.
    public static final BooleanSetting HIDE_WATCHED_ENABLED =
            new BooleanSetting("morphe_hide_watched_enabled", TRUE);

    public static final StringSetting HIDE_WATCHED_THRESHOLD =
            new StringSetting("morphe_hide_watched_threshold", "15", parent(HIDE_WATCHED_ENABLED));

    public static final BooleanSetting HIDE_WATCHED_IN_SEARCH =
            new BooleanSetting("morphe_hide_watched_in_search", FALSE, parent(HIDE_WATCHED_ENABLED));

    private HideWatchedSettings() {}

    static void init() {
        // Ensures settings are registered on add-on load.
    }

    static int getThresholdSeconds() {
        // The pure parser lives in WatchedVideosTracker so it stays unit-testable without
        // initializing the Android-backed settings registry in a plain JVM test.
        return WatchedVideosTracker.parseThresholdSeconds(HIDE_WATCHED_THRESHOLD.get());
    }
}
