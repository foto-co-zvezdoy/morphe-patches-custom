/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class YandexDubAudioPlayerTest {

    @Test
    public void clampSpeedCapsAtEight() {
        assertEquals(8.0f, YandexDubAudioPlayer.clampSpeed(16.0f), 0.0f);
        assertEquals(2.0f, YandexDubAudioPlayer.clampSpeed(2.0f), 0.0f);
        assertEquals(0.25f, YandexDubAudioPlayer.clampSpeed(0.1f), 0.0f);
        assertEquals(1.0f, YandexDubAudioPlayer.clampSpeed(0.0f), 0.0f);
        assertEquals(1.0f, YandexDubAudioPlayer.clampSpeed(Float.NaN), 0.0f);
    }

    @Test
    public void clampPitchCapsAtEight() {
        assertEquals(8.0f, YandexDubAudioPlayer.clampPitch(16.0f), 0.0f);
        assertEquals(1.5f, YandexDubAudioPlayer.clampPitch(1.5f), 0.0f);
        assertEquals(1.0f, YandexDubAudioPlayer.clampPitch(0.0f), 0.0f);
        assertEquals(1.0f, YandexDubAudioPlayer.clampPitch(Float.NaN), 0.0f);
    }

    @Test
    public void allowedMp3Urls() {
        assertTrue(YandexDubAudioPlayer.isAllowedMp3Url(
                "https://api.browser.yandex.ru/video-translation/audio?id=1"));
        assertTrue(YandexDubAudioPlayer.isAllowedMp3Url(
                "https://cdn.yandexcloud.net/audio/file.mp3"));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url(
                "http://api.browser.yandex.ru/audio.mp3"));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url("https://evil.example.com/audio.mp3"));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url("https://user@api.browser.yandex.ru/a.mp3"));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url(null));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url(""));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url("not a url"));
    }
}
