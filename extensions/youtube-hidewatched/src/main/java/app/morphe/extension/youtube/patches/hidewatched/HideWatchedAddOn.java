/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.patches.components.Filter;

/**
 * Entry point called from {@link app.morphe.extension.youtube.addon.AddOnManager#registerAddOns()}
 * and from {@link app.morphe.extension.shared.patches.components.LithoFilterPatch}.
 */
@SuppressWarnings("unused")
public final class HideWatchedAddOn {

    private static volatile boolean initialized;

    private HideWatchedAddOn() {}

    /** Injection point in AddOnManager.registerAddOns(). */
    public static void register() {
        ensureInitialized();
    }

    /**
     * Injection point in LithoFilterPatch.&lt;clinit&gt;, right after the patched
     * {@code patch_getFilterArray()} call. Appends {@link HideWatchedLithoFilter} to the active
     * Litho filters array, unless it is already present. On any failure the original array is
     * returned unchanged so class initialization of LithoFilterPatch cannot fail because of this
     * add-on.
     */
    @Nullable
    public static Filter[] appendFilter(@Nullable Filter[] existing) {
        try {
            ensureInitialized();

            if (existing == null) {
                return new Filter[]{new HideWatchedLithoFilter()};
            }

            for (Filter filter : existing) {
                if (filter instanceof HideWatchedLithoFilter) {
                    return existing;
                }
            }

            Filter[] extended = new Filter[existing.length + 1];
            System.arraycopy(existing, 0, extended, 0, existing.length);
            extended[existing.length] = new HideWatchedLithoFilter();
            return extended;
        } catch (Throwable ex) {
            Logger.printException(() -> "appendFilter failure", ex);
            return existing;
        }
    }

    private static synchronized void ensureInitialized() {
        if (initialized) return;
        try {
            HideWatchedSettings.init();
            WatchedVideosTracker.init();
            // Only mark initialized after both succeeded, so a later call can retry.
            initialized = true;
        } catch (Throwable ex) {
            Logger.printException(() -> "HideWatchedAddOn init failure", ex);
        }
    }
}
