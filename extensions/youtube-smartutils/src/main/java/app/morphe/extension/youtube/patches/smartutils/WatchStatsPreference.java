/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.preference.Preference;
import android.util.AttributeSet;

/**
 * Preference item that displays today's and yesterday's watch duration in its summary
 * and shows a 7-day breakdown dialog when clicked.
 * <p>
 * The summary is set exactly once per attach (and once when the dialog closes);
 * it is not recomputed through a {@code getSummary()} override on every framework read.
 */
@SuppressWarnings({"deprecation", "unused"})
public class WatchStatsPreference extends Preference {

    {
        SmartUtilsSettings.init();
        setOnPreferenceClickListener(pref -> {
            if (!SmartUtilsSettings.isEnabled()) return true;
            show7DaySummaryDialog();
            return true;
        });
    }

    public WatchStatsPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public WatchStatsPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public WatchStatsPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public WatchStatsPreference(Context context) {
        super(context);
    }

    @Override
    protected void onAttachedToHierarchy(android.preference.PreferenceManager preferenceManager) {
        super.onAttachedToHierarchy(preferenceManager);
        updateSummary();
    }

    private void updateSummary() {
        setSummary(SmartUtilsSettings.isEnabled()
                ? DailyWatchTracker.getTodayAndYesterdaySummary()
                : str("morphe_smart_utils_stats_disabled"));
    }

    private void show7DaySummaryDialog() {
        if (!SmartUtilsSettings.isEnabled()) return;
        Context context = getContext();
        if (context == null) return;
        if (context instanceof Activity activity && (activity.isFinishing() || activity.isDestroyed())) {
            return;
        }

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(str("morphe_smart_utils_stats_dialog_title"))
                .setMessage(DailyWatchTracker.getLast7DaysReport())
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnDismissListener(dismissed -> updateSummary());
        dialog.show();
    }
}
