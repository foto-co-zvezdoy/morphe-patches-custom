/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import app.morphe.extension.shared.Logger;

/**
 * Entry point called from {@link app.morphe.extension.youtube.addon.AddOnManager#registerAddOns()}.
 */
@SuppressWarnings("unused")
public final class SmartUtilsAddOn {

    private static volatile boolean initialized;

    private SmartUtilsAddOn() {}

    /** Injection point in AddOnManager.registerAddOns(). */
    public static void register() {
        ensureInitialized();
    }

    static synchronized void ensureInitialized() {
        if (initialized) return;
        // Mark first, so a failing component cannot loop registration on every hook.
        initialized = true;
        // Each component is registered independently: one failure must not prevent the others.
        try {
            SmartUtilsSettings.init();
        } catch (Throwable ex) {
            Logger.printException(() -> "SmartUtilsSettings init failure", ex);
        }
        try {
            DailyWatchTracker.init();
        } catch (Throwable ex) {
            Logger.printException(() -> "DailyWatchTracker init failure", ex);
        }
        try {
            SleepSensorGuard.init();
        } catch (Throwable ex) {
            Logger.printException(() -> "SleepSensorGuard init failure", ex);
        }
    }
}
