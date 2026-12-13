/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class YandexTokenUtilsTest {

    @Test
    public void sanitizePlainToken() {
        assertEquals("y0_token_ABC", YandexTokenUtils.sanitizeOAuthToken("  y0_token_ABC  "));
        assertEquals("", YandexTokenUtils.sanitizeOAuthToken(""));
        assertEquals("", YandexTokenUtils.sanitizeOAuthToken(null));
    }

    @Test
    public void sanitizeDropsOAuthPrefixAndQuotes() {
        assertEquals("tok123", YandexTokenUtils.sanitizeOAuthToken("OAuth tok123"));
        assertEquals("tok123", YandexTokenUtils.sanitizeOAuthToken("oauth tok123"));
        assertEquals("tok123", YandexTokenUtils.sanitizeOAuthToken("\"tok123\""));
        assertEquals("tok123", YandexTokenUtils.sanitizeOAuthToken("'tok123'"));
    }

    @Test
    public void sanitizeExtractsAccessTokenFromPastedUrl() {
        assertEquals("y0_extracted",
                YandexTokenUtils.sanitizeOAuthToken(
                        "https://oauth.yandex.ru/authorize?response_type=token#access_token=y0_extracted&token_type=bearer"));
        assertEquals("y0_extracted",
                YandexTokenUtils.sanitizeOAuthToken("access_token=y0_extracted&token_type=bearer"));
    }

    @Test
    public void sanitizeRemovesInnerWhitespace() {
        assertEquals("tok123", YandexTokenUtils.sanitizeOAuthToken("tok 123\n"));
    }

    @Test
    public void duckFractionFromPercent() {
        assertEquals(0.0f, YandexTokenUtils.duckFractionFromPercent("0"), 0.0f);
        assertEquals(0.15f, YandexTokenUtils.duckFractionFromPercent("15"), 0.0001f);
        assertEquals(0.20f, YandexTokenUtils.duckFractionFromPercent("99"), 0.0001f);
        assertEquals(0.0f, YandexTokenUtils.duckFractionFromPercent("-5"), 0.0f);
        assertEquals(0.0f, YandexTokenUtils.duckFractionFromPercent("abc"), 0.0f);
        assertEquals(0.0f, YandexTokenUtils.duckFractionFromPercent(null), 0.0f);
        assertEquals(0.10f, YandexTokenUtils.duckFractionFromPercent(" 10 "), 0.0001f);
    }
}
