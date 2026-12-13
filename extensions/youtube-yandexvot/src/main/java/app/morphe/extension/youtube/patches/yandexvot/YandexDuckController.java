/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

/**
 * Pure ballistics for dynamic ducking of the original audio while the Yandex dub
 * plays. No Android dependencies; driven by {@link #update(long, int)} with a
 * monotonic millisecond clock and the RMS level (0..255) of the dub at the current
 * dub playback position, or -1 when the level is not known yet (the RMS map
 * frontier has not reached the position). Unknown is treated as speech, i.e. the
 * static target duck is the fallback and no release to full volume happens while
 * the dub keeps playing.
 * <p>
 * Every ramp is normalized by its own duration: it interpolates linearly from the
 * value at ramp start to the target over exactly its nominal time. Speech starts
 * or continues an attack to the target duck over {@link #ATTACK_MS}. Silence holds
 * the multiplier (an interrupted attack freezes at its partial value) until
 * {@link #HOLD_MS} after the last speech tick, then releases linearly to 1.0 over
 * {@link #RELEASE_MS}, anchored at {@code lastSpeech + HOLD_MS} rather than at the
 * tick that notices the hold expired, so a single large time jump integrates
 * through hold and release exactly once. Speech during release starts a new attack
 * from the current value.
 */
final class YandexDuckController {

    /**
     * Speech threshold on the 0..255 RMS byte scale (about -30 dBFS). TTS pauses in
     * the dub are near digital silence (MP3 artifacts stay at 1-2), while speech is
     * well above that, so a low threshold separates the two reliably.
     */
    static final int SPEECH_THRESHOLD = 8;

    static final long ATTACK_MS = 120L;
    static final long HOLD_MS = 500L;
    static final long RELEASE_MS = 350L;

    enum Phase {
        IDLE,
        ATTACK,
        HOLD,
        DUCKED,
        RELEASE
    }

    private float targetDuck;
    private boolean playing;
    private Phase phase = Phase.IDLE;
    private float current = 1.0f;

    private float attackFrom = 1.0f;
    private long attackStartMs;
    private float frozenValue = 1.0f;
    private float releaseFrom = 1.0f;
    private long lastSpeechMs;
    private long lastNowMs;
    private boolean hasSpeech;

    /**
     * Sets the attack target (the static duck level). A changed target rebases a
     * running attack (or a ducked steady state) from the current value over a full
     * {@link #ATTACK_MS}; in hold/silence the held value is left untouched and the
     * new target applies to the next attack. Setting the same value is a no-op and
     * never restarts a ramp, so callers may set it on every tick.
     */
    void setTargetDuck(float targetDuck) {
        final float clamped = clamp01(targetDuck);
        if (clamped == this.targetDuck) return;
        final boolean wasActiveDuck = phase == Phase.ATTACK || phase == Phase.DUCKED;
        // Evaluate the current ramp value under the OLD target before switching.
        final float rebasedFrom = wasActiveDuck && playing ? evaluateAt(lastNowMs) : current;
        this.targetDuck = clamped;
        if (wasActiveDuck && playing) {
            attackFrom = rebasedFrom;
            attackStartMs = lastNowMs;
            phase = Phase.ATTACK;
            current = attackFrom;
        }
    }

    float getTargetDuck() {
        return targetDuck;
    }

    /** (Re)starts ducking for playback: idle at full volume, attack from 1.0 on speech. */
    void start() {
        playing = true;
        resetState();
    }

    /** Stops and clears: back to idle at 1.0, also used on pause/release. Idempotent. */
    void stopAndClear() {
        playing = false;
        resetState();
    }

    /** Instantly back to 1.0 from any state. Idempotent. */
    void clear() {
        stopAndClear();
    }

    /** Resets the ballistics to idle without changing the playing intent. */
    void reset() {
        resetState();
    }

    boolean isPlaying() {
        return playing;
    }

    Phase getPhase() {
        return phase;
    }

    float currentMultiplier() {
        return playing ? current : 1.0f;
    }

    /**
     * Shifts all time anchors by {@code deltaMs}. Used when ticking was suspended
     * (dub buffering): the wall clock kept running while playback did not, so
     * anchors move forward by the paused duration and ramp progress is preserved
     * instead of jumping.
     */
    void shiftTimelineBy(long deltaMs) {
        if (deltaMs == 0L) return;
        attackStartMs += deltaMs;
        if (hasSpeech) {
            lastSpeechMs += deltaMs;
        }
        lastNowMs += deltaMs;
    }

    // Wall-clock ballistics are intentional even when the dub rate != 1: attack/release are perceived in real time.
    /**
     * Advances the ballistics to {@code nowMs} for the given dub level.
     *
     * @param levelByte RMS level 0..255 (values above 255 are clamped), or -1 when
     *                  unknown (treated as speech)
     * @return the multiplier to apply now (1.0 when not playing)
     */
    float update(long nowMs, int levelByte) {
        lastNowMs = nowMs;
        if (!playing) {
            phase = Phase.IDLE;
            current = 1.0f;
            return current;
        }

        final int level = levelByte > 255 ? 255 : levelByte;
        final boolean speech = level < 0 || level >= SPEECH_THRESHOLD;
        if (speech) {
            if (phase == Phase.ATTACK && nowMs - attackStartMs >= ATTACK_MS) {
                phase = Phase.DUCKED;
                current = targetDuck;
            } else if (phase == Phase.ATTACK) {
                // Continue the running attack with its original anchors.
                current = evaluateAt(nowMs);
            } else if (phase == Phase.DUCKED) {
                // Stay ducked at the target; nothing to ramp.
                current = targetDuck;
            } else {
                attackFrom = evaluateAt(nowMs);
                attackStartMs = nowMs;
                phase = Phase.ATTACK;
                current = attackFrom;
            }
            lastSpeechMs = nowMs;
            hasSpeech = true;
            return current;
        }

        // Silence.
        if (!hasSpeech || phase == Phase.IDLE) {
            phase = Phase.IDLE;
            current = 1.0f;
            return current;
        }

        if (phase != Phase.HOLD && phase != Phase.RELEASE) {
            // Speech just ended: freeze the multiplier reached at the last speech tick.
            frozenValue = evaluateAt(lastSpeechMs);
            phase = Phase.HOLD;
        }

        if (phase == Phase.HOLD && nowMs - lastSpeechMs > HOLD_MS) {
            phase = Phase.RELEASE;
            releaseFrom = frozenValue;
        }

        current = evaluateAt(nowMs);
        if (phase == Phase.RELEASE && nowMs - lastSpeechMs >= HOLD_MS + RELEASE_MS) {
            phase = Phase.IDLE;
            current = 1.0f;
        }
        return current;
    }

    /** Same as {@link #update(long, int)}; kept as the tick alias used by the player loop. */
    float tick(long nowMs, int levelByte) {
        return update(nowMs, levelByte);
    }

    private float evaluateAt(long nowMs) {
        switch (phase) {
            case ATTACK: {
                float progress = progress(nowMs - attackStartMs, ATTACK_MS);
                return attackFrom + (targetDuck - attackFrom) * progress;
            }
            case DUCKED:
                return targetDuck;
            case HOLD:
                return frozenValue;
            case RELEASE: {
                float progress = progress(nowMs - lastSpeechMs - HOLD_MS, RELEASE_MS);
                return releaseFrom + (1.0f - releaseFrom) * progress;
            }
            case IDLE:
            default:
                return 1.0f;
        }
    }

    private void resetState() {
        phase = Phase.IDLE;
        current = 1.0f;
        attackFrom = 1.0f;
        attackStartMs = 0L;
        frozenValue = 1.0f;
        releaseFrom = 1.0f;
        lastSpeechMs = 0L;
        lastNowMs = 0L;
        hasSpeech = false;
    }

    private static float progress(long elapsedMs, long durationMs) {
        if (elapsedMs <= 0L) return 0.0f;
        if (elapsedMs >= durationMs) return 1.0f;
        return elapsedMs / (float) durationMs;
    }

    private static float clamp01(float value) {
        if (Float.isNaN(value) || value < 0.0f) return 0.0f;
        return Math.min(1.0f, value);
    }
}
