/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import static java.lang.Boolean.TRUE;
import static app.morphe.extension.shared.settings.Setting.parent;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.StringSetting;

/**
 * Settings for the Smart Utils add-on.
 * <p>
 * Every feature setting is a child of {@link #ENABLED} via {@code parent(...)}, so the preferences
 * are disabled in Morphe settings while the master switch is off, and every hook checks
 * {@link #isEnabled()} first (a disabled add-on must do nothing).
 */
public final class SmartUtilsSettings {

    public static final BooleanSetting ENABLED =
            new BooleanSetting("morphe_smart_utils_enabled", TRUE);

    public static final StringSetting DAILY_LIMIT_HOURS =
            new StringSetting("morphe_smart_utils_daily_limit_hours", "0", parent(ENABLED));

    public static final StringSetting SLEEP_TIMEOUT_MINUTES =
            new StringSetting("morphe_smart_utils_sleep_timeout", "25", parent(ENABLED));

    public static final BooleanSetting SANITIZE_LINKS =
            new BooleanSetting("morphe_smart_utils_sanitize_links", TRUE, parent(ENABLED));

    private SmartUtilsSettings() {}

    static void init() {
        // Ensures settings are registered on add-on load.
    }

    static boolean isEnabled() {
        try {
            return ENABLED.get();
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to read Smart Utils master setting", ex);
            return false;
        }
    }

    static int getDailyLimitHours() {
        try {
            int hours = Integer.parseInt(DAILY_LIMIT_HOURS.get().trim());
            return Math.max(0, Math.min(24, hours));
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to read daily limit setting", ex);
            return 0;
        }
    }

    static int getSleepTimeoutMinutes() {
        try {
            int minutes = Integer.parseInt(SLEEP_TIMEOUT_MINUTES.get().trim());
            return Math.max(0, Math.min(1440, minutes));
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to read sleep timeout setting", ex);
            return 25;
        }
    }

    static boolean isLinkSanitizerEnabled() {
        try {
            return ENABLED.get() && SANITIZE_LINKS.get();
        } catch (Throwable ex) {
            Logger.printException(() -> "Failed to read link sanitizer setting", ex);
            return false;
        }
    }
}
