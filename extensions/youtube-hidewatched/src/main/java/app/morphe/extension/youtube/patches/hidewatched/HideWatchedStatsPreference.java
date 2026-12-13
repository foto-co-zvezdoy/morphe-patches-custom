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
import android.view.View;

import app.morphe.extension.shared.Utils;

/**
 * Preference item that displays the number of tracked watched videos and clears the database
 * after user confirmation.
 */
@SuppressWarnings({"deprecation", "unused"})
public class HideWatchedStatsPreference extends Preference {

    private static final long SUMMARY_REFRESH_DELAY_MS = 500L;

    private boolean attachedToHierarchy;
    private boolean summaryRefreshScheduled;
    private View watchedView;

    private final Handler refreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = () -> {
        summaryRefreshScheduled = false;
        if (!attachedToHierarchy) return;
        updateSummary();
        scheduleSummaryRefresh();
    };
    private final View.OnAttachStateChangeListener viewAttachListener =
            new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (v == watchedView) {
                        watchedView = null;
                        onDetachedFromHierarchy();
                    }
                }
            };

    {
        HideWatchedSettings.init();
        WatchedVideosTracker.init();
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
        attachedToHierarchy = true;
        // WatchedVideosTracker.init() is idempotent (listener registration is guarded and the
        // disk load fast-paths once loaded, retrying after a failed load), so calling it here
        // as well as from the add-on keeps the count correct when the settings screen is the
        // first entry point.
        HideWatchedSettings.init();
        WatchedVideosTracker.init();
        updateSummary();
        scheduleSummaryRefresh();
    }

    @Override
    protected void onBindView(View view) {
        super.onBindView(view);
        updateSummary();
        if (view != watchedView) {
            if (watchedView != null) {
                watchedView.removeOnAttachStateChangeListener(viewAttachListener);
            }
            watchedView = view;
            view.addOnAttachStateChangeListener(viewAttachListener);
        }
        scheduleSummaryRefresh();
    }

    // The framework Preference has no hierarchy-detach callback, so view detach (registered
    // in onBindView) funnels into this method: it stops the summary refresh chain.
    protected void onDetachedFromHierarchy() {
        attachedToHierarchy = false;
        summaryRefreshScheduled = false;
        refreshHandler.removeCallbacks(refreshRunnable);
    }

    // The database loads asynchronously; refresh repeatedly until it has loaded instead of
    // showing the initial (empty) in-memory count forever if the load takes longer than one
    // retry. A single guarded chain is kept: repeated attaches/binds never spawn parallel
    // chains, and the chain ends once loaded or when detached from the hierarchy.
    private void scheduleSummaryRefresh() {
        if (!attachedToHierarchy || summaryRefreshScheduled) return;
        if (WatchedVideosTracker.isLoaded()) {
            updateSummary();
            return;
        }
        summaryRefreshScheduled = true;
        refreshHandler.postDelayed(refreshRunnable, SUMMARY_REFRESH_DELAY_MS);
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
