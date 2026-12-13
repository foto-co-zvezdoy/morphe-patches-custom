/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.preference.Preference;
import android.util.AttributeSet;

import app.morphe.extension.shared.Utils;

/**
 * Preference item that displays the number of tracked watched videos and clears the database
 * after user confirmation.
 */
@SuppressWarnings({"deprecation", "unused"})
public class HideWatchedStatsPreference extends Preference {

    private static final long SUMMARY_REFRESH_DELAY_MS = 500L;

    // The database loads asynchronously; refresh repeatedly until it has loaded instead of
    // showing the initial (empty) in-memory count forever if the load takes longer than one
    // retry. The load always completes, so this loop terminates.
    private void refreshSummaryUntilLoaded() {
        updateSummary();
        if (!WatchedVideosTracker.isLoaded()) {
            new Handler(Looper.getMainLooper()).postDelayed(this::refreshSummaryUntilLoaded,
                    SUMMARY_REFRESH_DELAY_MS);
        }
    }

    {
        HideWatchedSettings.init();
        updateSummary();
        setOnPreferenceClickListener(pref -> {
            showClearConfirmationDialog();
            return true;
        });
    }

    public HideWatchedStatsPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public HideWatchedStatsPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public HideWatchedStatsPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public HideWatchedStatsPreference(Context context) {
        super(context);
    }

    @Override
    protected void onAttachedToHierarchy(android.preference.PreferenceManager preferenceManager) {
        super.onAttachedToHierarchy(preferenceManager);
        updateSummary();
        if (!WatchedVideosTracker.isLoaded()) {
            new Handler(Looper.getMainLooper()).postDelayed(this::refreshSummaryUntilLoaded,
                    SUMMARY_REFRESH_DELAY_MS);
        }
    }

    private void updateSummary() {
        int count = WatchedVideosTracker.getCount();
        setSummary(str("morphe_hide_watched_stats_summary", count));
    }

    private void showClearConfirmationDialog() {
        Context context = getContext();
        if (context == null) return;
        if (context instanceof Activity activity && (activity.isFinishing() || activity.isDestroyed())) {
            return;
        }

        int count = WatchedVideosTracker.getCount();
        new AlertDialog.Builder(context)
                .setTitle(str("morphe_hide_watched_clear_dialog_title"))
                .setMessage(str("morphe_hide_watched_clear_dialog_message", count))
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    WatchedVideosTracker.clear();
                    updateSummary();
                    Utils.showToastShort(str("morphe_hide_watched_cleared_toast"));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
