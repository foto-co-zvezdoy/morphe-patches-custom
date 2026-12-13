/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertFalse;

/**
 * Pure RMS window math and positional indexing of {@link YandexLevelMapBuilder}.
 * Energy is over all channel samples: byte = clamp(round(sqrt(sumSq/n)*255/32768)).
 */
public class YandexLevelMapBuilderTest {

    private static int levelOf(short[] samples) {
        return YandexLevelMapBuilder.rmsLevelByte(samples) & 0xFF;
    }

    private static short[] constant(int value, int count) {
        short[] samples = new short[count];
        Arrays.fill(samples, (short) value);
        return samples;
    }

    @Test
    public void zerosAreZero() {
        assertEquals(0, levelOf(new short[2400]));
        assertEquals(0, levelOf(new short[0]));
    }

    @Test
    public void constantHalfScaleIs128() {
        assertEquals(128, levelOf(constant(16384, 800)));
    }

    @Test
    public void constantFullScaleIs255() {
        assertEquals(255, levelOf(constant(32767, 800)));
        assertEquals(255, levelOf(constant(-32768, 800)));
    }

    @Test
    public void sineIsRmsNotPeak() {
        // Amplitude 16384 over 10 whole periods in 2400 samples: RMS = 16384/sqrt(2).
        short[] samples = new short[2400];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) Math.round(16384.0 * Math.sin(2.0 * Math.PI * 10.0 * i / samples.length));
        }
        assertEquals(90, levelOf(samples));
    }

    @Test
    public void singleImpulseDecaysByRms() {
        short[] samples = new short[2400];
        samples[1234] = 32767;
        int level = levelOf(samples);
        assertEquals(5, level);
        assertTrue("single impulse must stay below the speech threshold",
                level < YandexDuckController.SPEECH_THRESHOLD);
    }

    @Test
    public void stereoEnergyUsesAllChannels() {
        // Interleaved L=16384, R=0: energy halved versus mono constant 16384.
        short[] samples = new short[2400];
        for (int i = 0; i < samples.length; i += 2) {
            samples[i] = 16384;
            samples[i + 1] = 0;
        }
        assertEquals(90, levelOf(samples));
    }

    @Test
    public void windowIndexForPosition() {
        assertEquals(0, YandexLevelMapBuilder.windowIndexForPosition(0L, 10));
        assertEquals(0, YandexLevelMapBuilder.windowIndexForPosition(49L, 10));
        assertEquals(1, YandexLevelMapBuilder.windowIndexForPosition(50L, 10));
        assertEquals(9, YandexLevelMapBuilder.windowIndexForPosition(499L, 10));
        assertEquals(YandexLevelMapBuilder.UNKNOWN,
                YandexLevelMapBuilder.windowIndexForPosition(500L, 10));
        assertEquals(YandexLevelMapBuilder.UNKNOWN,
                YandexLevelMapBuilder.windowIndexForPosition(-1L, 10));
        assertEquals(YandexLevelMapBuilder.UNKNOWN,
                YandexLevelMapBuilder.windowIndexForPosition(0L, 0));
    }

    @Test
    public void buildAsyncDoesNotStartCancelled() throws Exception {
        // Regression: buildAsync() cancels previous work (setting the flag)
        // and must reset it, otherwise analyze() exits at its first loop
        // check and no RMS windows are ever published.
        YandexLevelMapBuilder builder = new YandexLevelMapBuilder();
        Field field = YandexLevelMapBuilder.class.getDeclaredField("cancelled");
        field.setAccessible(true);
        AtomicBoolean cancelled = (AtomicBoolean) field.get(builder);

        builder.buildAsync("https://api.browser.yandex.ru/audio.mp3", null);
        try {
            assertFalse("a fresh build must not start cancelled", cancelled.get());
        } finally {
            builder.cancel();
        }
        assertTrue("cancel() must set the flag", cancelled.get());
    }

    @Test
    public void stallDetectionUsesTimeoutBoundary() {
        assertFalse(YandexLevelMapBuilder.isStalled(29_000L, 0L,
                YandexLevelMapBuilder.STALL_TIMEOUT_MS));
        assertFalse(YandexLevelMapBuilder.isStalled(30_000L, 0L,
                YandexLevelMapBuilder.STALL_TIMEOUT_MS));
        assertTrue(YandexLevelMapBuilder.isStalled(30_001L, 0L,
                YandexLevelMapBuilder.STALL_TIMEOUT_MS));
    }

    @Test
    public void windowSamplesForRate() {
        assertEquals(2205, YandexLevelMapBuilder.windowSamplesForRate(44100));
        assertEquals(2400, YandexLevelMapBuilder.windowSamplesForRate(48000));
        assertEquals(800, YandexLevelMapBuilder.windowSamplesForRate(16000));
        assertEquals(1, YandexLevelMapBuilder.windowSamplesForRate(0));
    }
}
