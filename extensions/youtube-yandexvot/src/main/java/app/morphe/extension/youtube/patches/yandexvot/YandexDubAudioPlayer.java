/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.net.URI;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.patches.PlayerVolumePatch;
import app.morphe.extension.youtube.patches.VideoInformation;

/**
 * Wrapper around {@link MediaPlayer} for streaming the Yandex translated MP3,
 * synchronized with the YouTube player (position, speed and pitch).
 * <p>
 * Dynamic ducking of the original audio is driven from here: while the dub plays,
 * a {@link YandexDuckController} is ticked every {@link #DUCK_TICK_MS} with the RMS
 * level of the dub at the dub playback position (from the frontier
 * {@link YandexLevelMapBuilder}) and the resulting multiplier is applied through
 * the canonical {@link PlayerVolumePatch} duck channel. The mute channel is never
 * touched. Seek and speed changes do not reset the controller: the level index is
 * positional, and its timestamps are wall-clock based.
 */
final class YandexDubAudioPlayer {

    interface ErrorCallback {
        void onError(String message);
    }

    private static final int DUCK_TICK_MS = 25;
    private static final float DUCK_APPLY_EPSILON = 0.001f;
    private static final float MAX_PLAYBACK_SPEED = 8.0f;
    private static final float MIN_PLAYBACK_SPEED = 0.25f;

    private final Handler duckHandler = new Handler(Looper.getMainLooper());
    private final YandexDuckController duckController = new YandexDuckController();
    private final AtomicBoolean duckCallFailureLogged = new AtomicBoolean(false);
    private final AtomicBoolean duckTickFailureLogged = new AtomicBoolean(false);

    @Nullable
    private MediaPlayer mediaPlayer;
    private int generation;
    private boolean prepared;
    private boolean shouldPlay;
    private boolean buffering;
    private long bufferingStartMs;
    private float currentSpeed = 1.0f;
    private float currentPitch = 1.0f;
    @Nullable
    private Runnable onPlaybackStartedCallback;
    @Nullable
    private Runnable onCompletionCallback;
    private boolean firstStartNotified;
    private float lastAppliedDuckMultiplier = 1.0f;
    private int duckTickGeneration = -1;
    @Nullable
    private YandexLevelMapBuilder levelMapBuilder;

    private final Runnable duckTickRunnable = this::duckTick;

    void playUrl(
            Context context,
            String mp3Url,
            boolean startImmediately,
            @Nullable Runnable onPlaybackStarted,
            @Nullable Runnable onCompletion,
            ErrorCallback errorCallback
    ) {
        Utils.verifyOnMainThread();
        release();

        final int gen = ++generation;
        this.prepared = false;
        this.shouldPlay = startImmediately;
        this.buffering = false;
        this.bufferingStartMs = 0L;
        this.currentSpeed = clampSpeed(VideoInformation.getPlaybackSpeed());
        this.currentPitch = clampPitch(VideoInformation.getPlaybackAudioPitch());
        this.onPlaybackStartedCallback = onPlaybackStarted;
        this.onCompletionCallback = onCompletion;
        this.firstStartNotified = false;

        if (!isAllowedMp3Url(mp3Url)) {
            YandexVotLogger.log("Refusing to play dub from a disallowed URL");
            errorCallback.onError(str("morphe_yandex_vot_error_invalid_url"));
            return;
        }

        MediaPlayer player = new MediaPlayer();
        this.mediaPlayer = player;

        try {
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());

            Map<String, String> headers = Collections.singletonMap("User-Agent", YandexVotClient.USER_AGENT);
            player.setDataSource(context, Uri.parse(mp3Url), headers);

            // Build the RMS map in parallel with prepare: streaming decode of the same URL.
            YandexLevelMapBuilder builder = new YandexLevelMapBuilder();
            levelMapBuilder = builder;
            builder.buildAsync(mp3Url, headers);

            player.setOnInfoListener((mp, what, extra) -> {
                if (gen != generation || mediaPlayer != mp) return false;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    buffering = true;
                    bufferingStartMs = SystemClock.uptimeMillis();
                    YandexVotLogger.log("DubPlayer buffering START");
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    onBufferingEnd();
                    YandexVotLogger.log("DubPlayer buffering END");
                }
                return false;
            });

            player.setOnPreparedListener(mp -> {
                if (gen != generation || mediaPlayer != mp) return;
                prepared = true;
                try {
                    mp.setVolume(1.0f, 1.0f);
                } catch (IllegalStateException ignored) {}
                setPlaybackParameters(
                        VideoInformation.getPlaybackSpeed(),
                        VideoInformation.getPlaybackAudioPitch()
                );
                // Query live video position at the exact moment buffering finishes to eliminate startup lag.
                long liveVideoTimeMs = Math.max(0L, VideoInformation.getVideoTime());
                if (liveVideoTimeMs > 0L) {
                    seekInternal(mp, liveVideoTimeMs, "onPrepared initial sync");
                }
                if (shouldPlay) {
                    startInternal(mp, "onPrepared shouldPlay=true");
                }
            });

            player.setOnCompletionListener(mp -> {
                if (gen != generation || mediaPlayer != mp) return;
                YandexVotLogger.log("DubPlayer onCompletion -> stop ducking");
                shouldPlay = false;
                stopDuckingAndClear();
                cancelLevelMapBuilder();
                Runnable completion = onCompletionCallback;
                if (completion != null) {
                    completion.run();
                }
            });

            player.setOnErrorListener((mp, what, extra) -> {
                if (gen != generation || mediaPlayer != mp) return true;
                YandexVotLogger.log("DubPlayer error what=" + what + " extra=" + extra);
                release();
                errorCallback.onError(str("morphe_yandex_vot_error_playback",
                        String.valueOf(what), String.valueOf(extra)));
                return true;
            });

            player.prepareAsync();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer playUrl failure", ex);
            release();
            errorCallback.onError(str("morphe_yandex_vot_error_playback",
                    "0", ex.getClass().getSimpleName()));
        }
    }

    void start(String reason) {
        Utils.verifyOnMainThread();
        YandexVotLogger.log("DubPlayer.start() called: " + reason);
        shouldPlay = true;
        MediaPlayer mp = mediaPlayer;
        if (mp != null && prepared) {
            startInternal(mp, reason);
        }
    }

    void pause(String reason) {
        Utils.verifyOnMainThread();
        YandexVotLogger.log("DubPlayer.pause() called: " + reason);
        shouldPlay = false;
        stopDuckingAndClear();
        MediaPlayer mp = mediaPlayer;
        if (mp != null && prepared) {
            try {
                if (mp.isPlaying()) {
                    mp.pause();
                }
            } catch (Throwable ex) {
                Logger.printException(() -> "YandexDubAudioPlayer pause failure", ex);
            }
        }
    }

    void seekTo(long positionMs, String reason) {
        Utils.verifyOnMainThread();
        long target = Math.max(0L, positionMs);
        MediaPlayer mp = mediaPlayer;
        if (mp != null && prepared) {
            seekInternal(mp, target, reason);
        }
    }

    boolean isPlaying() {
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !prepared) return false;
        try {
            return mp.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }

    void setPlaybackSpeed(float speed) {
        setPlaybackParameters(speed, VideoInformation.getPlaybackAudioPitch());
    }

    void setPlaybackParameters(float speed, float pitch) {
        Utils.verifyOnMainThread();
        float clampedSpeed = clampSpeed(speed);
        float clampedPitch = clampPitch(pitch);
        boolean changed = Math.abs(clampedSpeed - currentSpeed) >= 0.01f
                || Math.abs(clampedPitch - currentPitch) >= 0.01f;
        currentSpeed = clampedSpeed;
        currentPitch = clampedPitch;
        MediaPlayer mp = mediaPlayer;
        if (changed && mp != null && prepared) {
            applySpeedInternal(mp, clampedSpeed, clampedPitch);
        }
    }

    long getCurrentPositionMs() {
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !prepared) return -1L;
        try {
            return mp.getCurrentPosition();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    void release() {
        Utils.verifyOnMainThread();
        generation++;
        prepared = false;
        shouldPlay = false;
        buffering = false;
        stopDuckingAndClear();
        cancelLevelMapBuilder();
        duckHandler.removeCallbacksAndMessages(null);
        duckTickGeneration = -1;

        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        onPlaybackStartedCallback = null;
        onCompletionCallback = null;
        firstStartNotified = false;
        if (mp != null) {
            try {
                mp.reset();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void startInternal(MediaPlayer mp, String reason) {
        try {
            mp.setVolume(1.0f, 1.0f);
            if (!mp.isPlaying()) {
                mp.start();
                YandexVotLogger.log("DubPlayer MediaPlayer.start() executed: " + reason);
            }
            startDucking();
            if (!firstStartNotified) {
                firstStartNotified = true;
                Runnable cb = onPlaybackStartedCallback;
                if (cb != null) {
                    cb.run();
                }
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer startInternal failure", ex);
        }
    }

    /**
     * (Re)starts dynamic ducking: the controller is reset (attack from 1.0) and the
     * tick loop begins. The target duck is re-read from settings on every tick, so
     * a mid-playback settings change only rebases a running ramp.
     */
    private void startDucking() {
        duckTickFailureLogged.set(false);
        duckController.setTargetDuck(YandexVotSettings.getDuckVolumeFraction());
        duckController.start();
        lastAppliedDuckMultiplier = 1.0f;
        duckTickGeneration = generation;
        duckHandler.removeCallbacks(duckTickRunnable);
        duckHandler.post(duckTickRunnable);
    }

    private void stopDuckingAndClear() {
        duckHandler.removeCallbacks(duckTickRunnable);
        duckController.stopAndClear();
        duckTickGeneration = -1;
        lastAppliedDuckMultiplier = 1.0f;
        clearDuckMultiplier();
    }

    private void duckTick() {
        if (duckTickGeneration != generation || mediaPlayer == null || !prepared || !shouldPlay) {
            return;
        }
        duckHandler.postDelayed(duckTickRunnable, DUCK_TICK_MS);
        try {
            if (buffering) {
                // Frozen during buffering: keep the last multiplier, do not clear it.
                return;
            }
            // The dub position drives the level index; an unknown position skips the
            // tick entirely (neither silence nor window 0).
            long positionMs = getCurrentPositionMs();
            if (positionMs < 0L) {
                return;
            }
            duckController.setTargetDuck(YandexVotSettings.getDuckVolumeFraction());
            int level = levelAtPosition(positionMs);
            float multiplier = duckController.update(SystemClock.uptimeMillis(), level);
            if (Math.abs(multiplier - lastAppliedDuckMultiplier) > DUCK_APPLY_EPSILON) {
                lastAppliedDuckMultiplier = multiplier;
                applyDuckMultiplier(multiplier);
            }
        } catch (Throwable ex) {
            // The next tick is already scheduled; skip this one instead of
            // crashing the main thread from a Handler runnable.
            if (duckTickFailureLogged.compareAndSet(false, true)) {
                Logger.printException(() -> "YandexDubAudioPlayer duckTick failure", ex);
            }
        }
    }

    private int levelAtPosition(long positionMs) {
        YandexLevelMapBuilder builder = levelMapBuilder;
        if (builder == null) {
            return YandexLevelMapBuilder.UNKNOWN;
        }
        return builder.levelAtPosition(positionMs);
    }

    private void onBufferingEnd() {
        buffering = false;
        long startMs = bufferingStartMs;
        bufferingStartMs = 0L;
        if (startMs > 0L && duckController.isPlaying()) {
            // Shift the controller anchors by the buffered duration so its
            // wall-clock ballistics resume where playback paused instead of jumping.
            duckController.shiftTimelineBy(SystemClock.uptimeMillis() - startMs);
        }
    }

    private void cancelLevelMapBuilder() {
        YandexLevelMapBuilder builder = levelMapBuilder;
        levelMapBuilder = null;
        if (builder != null) {
            builder.cancel();
        }
    }

    private void applyDuckMultiplier(float multiplier) {
        try {
            PlayerVolumePatch.setDuckMultiplier(multiplier);
        } catch (Throwable ex) {
            if (duckCallFailureLogged.compareAndSet(false, true)) {
                Logger.printException(() -> "PlayerVolumePatch setDuckMultiplier failure", ex);
            }
        }
    }

    private void clearDuckMultiplier() {
        try {
            PlayerVolumePatch.clearDuckMultiplier();
        } catch (Throwable ex) {
            if (duckCallFailureLogged.compareAndSet(false, true)) {
                Logger.printException(() -> "PlayerVolumePatch clearDuckMultiplier failure", ex);
            }
        }
    }

    private static void seekInternal(MediaPlayer mp, long positionMs, String reason) {
        try {
            int duration = mp.getDuration();
            if (duration > 0 && positionMs >= duration) {
                return;
            }
            YandexVotLogger.log("DubPlayer.seekTo(" + positionMs + "ms): " + reason);
            mp.seekTo((int) Math.min(Integer.MAX_VALUE, positionMs));
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer seekInternal failure", ex);
        }
    }

    private static void applySpeedInternal(MediaPlayer mp, float speed, float pitch) {
        try {
            PlaybackParams params = mp.getPlaybackParams();
            params.setSpeed(speed);
            params.setPitch(pitch);
            mp.setPlaybackParams(params);
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexDubAudioPlayer setPlaybackParams failure", ex);
        }
    }

    static float clampSpeed(float speed) {
        if (Float.isNaN(speed) || speed <= 0f) return 1.0f;
        return Math.max(MIN_PLAYBACK_SPEED, Math.min(MAX_PLAYBACK_SPEED, speed));
    }

    static float clampPitch(float pitch) {
        if (Float.isNaN(pitch) || pitch <= 0f) return 1.0f;
        return Math.max(MIN_PLAYBACK_SPEED, Math.min(MAX_PLAYBACK_SPEED, pitch));
    }

    /**
     * Yandex dub URLs are dynamic server-provided values: only HTTPS URLs on
     * Yandex (or Google storage) hosts are handed to the player and the level
     * analyzer. Anything else is rejected instead of being followed blindly.
     */
    static boolean isAllowedMp3Url(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            URI uri = new URI(url);
            if (uri.getUserInfo() != null) return false;
            String scheme = uri.getScheme();
            if (scheme == null || !scheme.equalsIgnoreCase("https")) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            return lowerHost.equals("yandex.ru")
                    || lowerHost.endsWith(".yandex.ru")
                    || lowerHost.endsWith(".ya.ru")
                    || lowerHost.endsWith(".yandex.net")
                    || lowerHost.endsWith(".yandex.com")
                    || lowerHost.endsWith(".yandexcloud.net")
                    || lowerHost.endsWith(".yastatic.net")
                    || lowerHost.endsWith(".googlevideo.com")
                    || lowerHost.endsWith(".googleapis.com");
        } catch (Throwable ignored) {
            return false;
        }
    }
}
