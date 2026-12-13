/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import app.morphe.extension.shared.Logger;

/**
 * Entry point called from {@link app.morphe.extension.youtube.addon.AddOnManager#registerAddOns()}.
 */
@SuppressWarnings("unused")
public final class YandexVotAddOn {

    private YandexVotAddOn() {}

    /** Injection point. */
    public static void register() {
        try {
            YandexVotSettings.init();
            // Button first, so its state-change callback is registered before the
            // manager can report any state change.
            YandexVotButton.registerAddOn();
            YandexVotManager.registerAddOn();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexVotAddOn register failure", ex);
        }
    }
}
