/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;
import static app.morphe.extension.shared.settings.Setting.parent;

import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.StringSetting;

/**
 * Settings for Yandex voice-over translation add-on.
 */
public final class YandexVotSettings {

    public static final BooleanSetting YANDEX_VOT_ENABLED =
            new BooleanSetting("morphe_yandex_vot_enabled", TRUE, true);

    public static final BooleanSetting YANDEX_VOT_AUTO_ENABLE =
            new BooleanSetting("morphe_yandex_vot_auto_enable", FALSE, parent(YANDEX_VOT_ENABLED));

    public static final StringSetting YANDEX_VOT_DUCK_VOLUME =
            new StringSetting("morphe_yandex_vot_duck_volume", "0", parent(YANDEX_VOT_ENABLED));

    public static final StringSetting YANDEX_VOT_OAUTH_TOKEN =
            new StringSetting("morphe_yandex_vot_oauth_token", "", parent(YANDEX_VOT_ENABLED));

    public static final BooleanSetting YANDEX_VOT_FALLBACK_STANDARD =
            new BooleanSetting("morphe_yandex_vot_fallback_standard", TRUE, parent(YANDEX_VOT_ENABLED));

    private YandexVotSettings() {}

    static void init() {
        // Ensures settings are registered on add-on load.
    }

    static float getDuckVolumeFraction() {
        return YandexTokenUtils.duckFractionFromPercent(YANDEX_VOT_DUCK_VOLUME.get());
    }

    static String getSanitizedOAuthToken() {
        try {
            return sanitizeOAuthToken(YANDEX_VOT_OAUTH_TOKEN.get());
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexVotSettings getSanitizedOAuthToken failure", ex);
            return "";
        }
    }

    static String sanitizeOAuthToken(@Nullable String raw) {
        return YandexTokenUtils.sanitizeOAuthToken(raw);
    }
}
