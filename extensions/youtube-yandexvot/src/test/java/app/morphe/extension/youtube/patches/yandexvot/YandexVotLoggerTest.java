/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class YandexVotLoggerTest {

    @Test
    public void redactSignedUrlKeepsHostOnly() {
        String redacted = YandexVotLogger.redact(
                "GET https://rr1---sn.googlevideo.com/videoplayback?expire=123&sig=SECRET&ip=1.2.3.4 done");
        assertEquals("GET https://rr1---sn.googlevideo.com/<redacted> done", redacted);
        assertFalse(redacted.contains("SECRET"));
    }

    @Test
    public void redactSecretParamsAndOAuthScheme() {
        String redacted = YandexVotLogger.redact(
                "access_token=y0_secret token=abc OAuth y0_hidden");
        assertFalse(redacted.contains("y0_secret"));
        assertFalse(redacted.contains("y0_hidden"));
        assertEquals("access_token=<redacted> token=<redacted> OAuth <redacted>", redacted);
    }

    @Test
    public void redactLeavesPlainTextAlone() {
        assertEquals("Chunk 2/5 uploaded in 120 ms",
                YandexVotLogger.redact("Chunk 2/5 uploaded in 120 ms"));
        assertEquals("", YandexVotLogger.redact(null));
        assertEquals("", YandexVotLogger.redact(""));
    }
}
