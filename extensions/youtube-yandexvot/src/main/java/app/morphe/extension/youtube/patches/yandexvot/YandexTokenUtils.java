/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Pure setting-value helpers, kept free of Android/setting-class initialization
 * so they are directly unit-testable.
 */
final class YandexTokenUtils {

    private YandexTokenUtils() {}

    /** Duck volume percent setting (clamped to 0..20) as a fraction. */
    static float duckFractionFromPercent(@Nullable String raw) {
        try {
            if (raw == null) return 0.0f;
            int pct = Integer.parseInt(raw.trim());
            pct = Math.max(0, Math.min(20, pct));
            return pct / 100.0f;
        } catch (NumberFormatException ignored) {
            // Defined pure fallback (not a swallowed failure): an unparsable
            // stored percent means 0% duck volume. This runs on the settings
            // read path, so logging here would flood the log on every tick.
            return 0.0f;
        }
    }

    /**
     * Sanitizes a pasted Yandex OAuth token: extracts the value when a whole
     * redirect URL (or fragment) was pasted, drops an {@code OAuth} scheme prefix,
     * surrounding quotes and all whitespace. Pure and idempotent.
     */
    static String sanitizeOAuthToken(@Nullable String raw) {
        if (raw == null) return "";
        String token = raw.trim();

        int accessTokenIndex = token.toLowerCase(Locale.ROOT).indexOf("access_token=");
        if (accessTokenIndex >= 0) {
            token = token.substring(accessTokenIndex + "access_token=".length());
            int end = token.length();
            int ampIndex = token.indexOf('&');
            if (ampIndex >= 0) end = Math.min(end, ampIndex);
            int hashIndex = token.indexOf('#');
            if (hashIndex >= 0) end = Math.min(end, hashIndex);
            token = token.substring(0, end);
        }

        if (token.length() >= 6 && token.regionMatches(true, 0, "OAuth ", 0, 6)) {
            token = token.substring(6).trim();
        }

        if (token.length() >= 2) {
            char first = token.charAt(0);
            char last = token.charAt(token.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                token = token.substring(1, token.length() - 1);
            }
        }

        return token.replaceAll("\\s+", "");
    }
}
