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
    public void clampPitchCapsAtTwo() {
        assertEquals(2.0f, YandexDubAudioPlayer.clampPitch(16.0f), 0.0f);
        assertEquals(2.0f, YandexDubAudioPlayer.clampPitch(2.0f), 0.0f);
        assertEquals(1.5f, YandexDubAudioPlayer.clampPitch(1.5f), 0.0f);
        assertEquals(0.5f, YandexDubAudioPlayer.clampPitch(0.1f), 0.0f);
        assertEquals(1.0f, YandexDubAudioPlayer.clampPitch(0.0f), 0.0f);
        assertEquals(1.0f, YandexDubAudioPlayer.clampPitch(Float.NaN), 0.0f);
    }

    @Test
    public void unsetSentinelForcesFirstPlaybackParamsApplication() {
        // Regression: playUrl used to seed currentSpeed/currentPitch with the
        // live values, so the first setPlaybackParameters in onPrepared was
        // de-duplicated away and never applied. The -1 sentinel must count as
        // changed for any desired value.
        assertTrue(YandexDubAudioPlayer.playbackValueChanged(
                YandexDubAudioPlayer.UNSET_PLAYBACK_VALUE, 1.0f));
        assertTrue(YandexDubAudioPlayer.playbackParamsChanged(
                YandexDubAudioPlayer.UNSET_PLAYBACK_VALUE,
                YandexDubAudioPlayer.UNSET_PLAYBACK_VALUE, 1.0f, 1.0f));
        assertTrue(YandexDubAudioPlayer.playbackParamsChanged(
                YandexDubAudioPlayer.UNSET_PLAYBACK_VALUE, 1.0f, 1.0f, 1.0f));
        // Applied values de-duplicate normally.
        assertFalse(YandexDubAudioPlayer.playbackParamsChanged(1.0f, 1.0f, 1.0f, 1.0f));
        assertFalse(YandexDubAudioPlayer.playbackValueChanged(1.0f, 1.005f));
        assertTrue(YandexDubAudioPlayer.playbackValueChanged(1.0f, 1.02f));
        assertFalse(YandexDubAudioPlayer.playbackValueChanged(1.0f, 1.0f));
        // Pitch-only change is a change (applied in its own guarded step).
        assertTrue(YandexDubAudioPlayer.playbackParamsChanged(1.5f, 1.0f, 1.5f, 1.2f));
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
        // The broad .googleapis.com suffix is no longer trusted for dub media.
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url(
                "https://storage.googleapis.com/audio.mp3"));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url("https://user@api.browser.yandex.ru/a.mp3"));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url(null));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url(""));
        assertFalse(YandexDubAudioPlayer.isAllowedMp3Url("not a url"));
    }

    @Test
    public void duckWatchdogNeverClearsWhilePlaying() {
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(true, false, 0, true));
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(true, false, 10_000, true));
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(true, false, 10_000, false));
    }

    @Test
    public void duckWatchdogNeverClearsWhileBuffering() {
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(false, true, 10_000, true));
    }

    @Test
    public void duckWatchdogNeverClearsBeforeFirstPlay() {
        // Startup jitter: the dub has not been observed playing yet.
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(false, false, 10_000, false));
    }

    @Test
    public void duckWatchdogClearsOnlyAfterThresholdOfSilentTicks() {
        int silent = 0;
        for (int i = 1; i <= 10; i++) {
            silent = YandexDubAudioPlayer.nextDuckSilentTickCount(false, false, silent);
            assertFalse("tick " + i + " is within the threshold",
                    YandexDubAudioPlayer.shouldClearDuckForWatchdog(false, false, silent, true));
        }
        silent = YandexDubAudioPlayer.nextDuckSilentTickCount(false, false, silent);
        assertTrue("11th consecutive silent tick exceeds the 10-tick threshold",
                YandexDubAudioPlayer.shouldClearDuckForWatchdog(false, false, silent, true));
    }

    @Test
    public void duckWatchdogCounterResetsOnResumeAndBuffering() {
        int silent = 0;
        for (int i = 0; i < 8; i++) {
            silent = YandexDubAudioPlayer.nextDuckSilentTickCount(false, false, silent);
        }
        assertEquals(8, silent);

        // Playback resumes: counter resets, a fresh full threshold is needed.
        silent = YandexDubAudioPlayer.nextDuckSilentTickCount(true, false, silent);
        assertEquals(0, silent);
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(false, false, silent, true));

        for (int i = 0; i < 8; i++) {
            silent = YandexDubAudioPlayer.nextDuckSilentTickCount(false, false, silent);
        }
        // Buffering also resets (existing freeze semantics keep the duck).
        silent = YandexDubAudioPlayer.nextDuckSilentTickCount(false, true, silent);
        assertEquals(0, silent);
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(false, true, silent, true));
    }

    @Test
    public void watchdogRestartAfterPlayerSoundsAgain() {
        // Regression: the watchdog used to remove the tick callbacks forever,
        // so ducking never restarted when the player sounded again. The pure
        // restart predicate must fire exactly for cleared + playing + !buffering.
        assertTrue(YandexDubAudioPlayer.shouldRestartDuckAfterWatchdog(true, true, false));
        assertFalse(YandexDubAudioPlayer.shouldRestartDuckAfterWatchdog(false, true, false));
        assertFalse(YandexDubAudioPlayer.shouldRestartDuckAfterWatchdog(true, false, false));
        assertFalse(YandexDubAudioPlayer.shouldRestartDuckAfterWatchdog(true, true, true));
    }

    @Test
    public void seekGraceSuppressesWatchdogClear() {
        // ~1s grace after a seek: silent ticks must not clear the duck.
        assertTrue(YandexDubAudioPlayer.isWithinSeekGrace(10_500L, 10_000L));
        assertFalse(YandexDubAudioPlayer.isWithinSeekGrace(11_500L, 10_000L));
        assertFalse(YandexDubAudioPlayer.isWithinSeekGrace(10_500L, -1L));
        assertFalse(YandexDubAudioPlayer.shouldClearDuckForWatchdog(
                false, false, 1_000, true, 10_500L, 10_000L));
        assertTrue(YandexDubAudioPlayer.shouldClearDuckForWatchdog(
                false, false, 1_000, true, 12_000L, 10_000L));
    }

    @Test
    public void bufferingEndSynthesisShiftIsCapped() {
        assertEquals(0L, YandexDubAudioPlayer.cappedBufferingShiftMs(-5L));
        assertEquals(1_200L, YandexDubAudioPlayer.cappedBufferingShiftMs(1_200L));
        assertEquals(5_000L, YandexDubAudioPlayer.cappedBufferingShiftMs(60_000L));
    }
}
