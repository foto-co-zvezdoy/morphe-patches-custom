/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.preference.Preference;
import android.util.AttributeSet;

import app.morphe.extension.shared.Utils;

/**
 * Preference button that clears the {@link YandexVotLogger} ring buffer.
 */
@SuppressWarnings({"deprecation", "unused"})
public class YandexClearLogsPreference extends Preference {

    {
        setOnPreferenceClickListener(pref -> {
            YandexVotLogger.clear();
            Utils.showToastShort(str("morphe_yandex_vot_logs_cleared"));
            return true;
        });
    }

    public YandexClearLogsPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public YandexClearLogsPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public YandexClearLogsPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public YandexClearLogsPreference(Context context) {
        super(context);
    }
}
