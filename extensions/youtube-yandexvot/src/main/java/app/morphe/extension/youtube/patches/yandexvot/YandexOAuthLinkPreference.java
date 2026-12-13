/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import android.content.Context;
import android.util.AttributeSet;

import app.morphe.extension.shared.settings.preference.URLLinkPreference;

/**
 * Opens Yandex OAuth authorization page in the device browser so the user can copy an OAuth token.
 */
@SuppressWarnings({"deprecation", "unused"})
public class YandexOAuthLinkPreference extends URLLinkPreference {

    {
        externalURL = "https://oauth.yandex.ru/authorize?response_type=token&client_id=1666fbe22f3749c581002a4f97b2592d";
    }

    public YandexOAuthLinkPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public YandexOAuthLinkPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public YandexOAuthLinkPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public YandexOAuthLinkPreference(Context context) {
        super(context);
    }
}
