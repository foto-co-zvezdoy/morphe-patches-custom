/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class YandexVotClientTest {

    @Test
    public void networkBackoffGrowsExponentiallyAndCaps() {
        // Base 2000 ms, doubling, capped at 15000 ms; negative attempts clamp to the base.
        assertEquals(2000L, YandexVotClient.networkBackoffMs(0));
        assertEquals(4000L, YandexVotClient.networkBackoffMs(1));
        assertEquals(8000L, YandexVotClient.networkBackoffMs(2));
        assertEquals(15000L, YandexVotClient.networkBackoffMs(3));
        assertEquals(15000L, YandexVotClient.networkBackoffMs(10));
        assertEquals(2000L, YandexVotClient.networkBackoffMs(-1));
    }

    @Test
    public void responseBodyCapRejectsOversize() throws Exception {
        byte[] small = "hello".getBytes(StandardCharsets.UTF_8);
        assertEquals(5, YandexVotClient.readCappedBody(
                new ByteArrayInputStream(small), 16L).length);
        try {
            YandexVotClient.readCappedBody(
                    new ByteArrayInputStream(new byte[1024]), 16L);
            fail("body past the cap must be rejected");
        } catch (IOException expected) {
            // expected
        }
    }
}
