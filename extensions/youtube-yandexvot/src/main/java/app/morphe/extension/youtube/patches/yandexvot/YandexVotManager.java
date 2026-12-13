/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.media.AudioManager;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;

import androidx.annotation.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import app.morphe.extension.shared.sponsorblock.SegmentPlaybackController;
import java.util.concurrent.CopyOnWriteArraySet;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.addon.AddOnApi;
import app.morphe.extension.youtube.cast.CastMenuLounge;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.shared.PlayerType;
import app.morphe.extension.youtube.shared.ShortsPlayerState;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Coordinates Yandex cloud voice-over translation lifecycle via {@link AddOnApi}.
 * Dynamic ducking itself is owned by {@link YandexDubAudioPlayer} and routed
 * through its pause/start/release calls; this class only manages session state.
 */
public final class YandexVotManager {

    public enum State {
        OFF,
        LOADING,
        ACTIVE
    }

    private static final long INITIAL_SYNC_DELAY_MS = 1_000L;
    private static final long INITIAL_SYNC_THRESHOLD_MS = 450L;
    // Hard-seek / drift / freeze thresholds live in YandexSyncController:
    // drift up to its HARD_SEEK_THRESHOLD_MS is corrected by playback speed
    // only (no audible seekTo gaps), beyond it one rate-limited seek is made.

    /** Yandex rejects or stalls on very long uploads; cap the supported video length. */
    static final long MAX_VIDEO_DURATION_MS = 4L * 60L * 60L * 1000L;
    /** Translated-audio URLs expire server-side; do not reuse them indefinitely. */
    private static final long MP3_URL_CACHE_TTL_MS = 55L * 60L * 1000L;

    private static final YandexVotClient client = new YandexVotClient();
    private static final YandexDubAudioPlayer audioPlayer = new YandexDubAudioPlayer();
    private static final YandexSyncController syncController = new YandexSyncController();
    private static final Map<String, CachedMp3Url> mp3UrlCache = new ConcurrentHashMap<>();
    private static final Set<Runnable> stateCallbacks = new CopyOnWriteArraySet<>();

    private static volatile State state = State.OFF;
    @Nullable
    private static volatile String currentVideoId;
    private static volatile boolean pausedByYandex;
    private static volatile boolean pendingAutoPause;
    /** Dub was paused by the sync controller because YouTube is buffering. */
    private static volatile boolean autoPausedByBuffering;
    private static long lastVideoTimeMs = -1L;
    private static int playbackGeneration;
    private static boolean initialSyncCheckPending;

    private static final class CachedMp3Url {
        final String url;
        final long expiresAtMs;

        CachedMp3Url(String url, long expiresAtMs) {
            this.url = url;
            this.expiresAtMs = expiresAtMs;
        }

        boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs;
        }
    }

    private YandexVotManager() {}

    static void registerAddOn() {
        AddOnApi.addNewVideoStartedListener(() -> {
            try {
                currentVideoId = null;
                lastVideoTimeMs = -1L;
                if (state != State.OFF) {
                    Utils.runOnMainThread(() -> stopAndReset(false));
                }
            } catch (Throwable ex) {
                Logger.printException(() -> "newVideoStarted listener failure", ex);
            }
        });
        AddOnApi.addVideoIdListener(YandexVotManager::newVideoLoaded);
        AddOnApi.addVideoTimeListener(YandexVotManager::videoTimeChanged);
        AddOnApi.addVideoStateListener(YandexVotManager::onVideoStateChanged);
    }

    public static State getState() {
        return state;
    }

    public static void addStateChangeCallback(Runnable callback) {
        stateCallbacks.add(callback);
    }

    private static void newVideoLoaded(@Nullable String videoId) {
        try {
            if (!YandexVotSettings.YANDEX_VOT_ENABLED.get()) {
                stopIfActiveOnMainThread();
                return;
            }
            if (videoId == null || videoId.isEmpty()) {
                currentVideoId = null;
                return;
            }
            if (Objects.equals(currentVideoId, videoId)) return;

            currentVideoId = videoId;
            Utils.runOnMainThread(() -> {
                stopAndReset(false);
                if (!YandexVotSettings.YANDEX_VOT_AUTO_ENABLE.get()) return;
                if (!Objects.equals(currentVideoId, videoId)) return;
                String unsupported = unsupportedReasonMessage();
                if (unsupported != null) {
                    YandexVotLogger.log("Auto-translate skipped for unsupported video");
                    return;
                }
                startTranslationForVideo(videoId);
            });
        } catch (Throwable ex) {
            Logger.printException(() -> "newVideoLoaded failure", ex);
        }
    }

    private static void videoTimeChanged(long videoTimeMs) {
        try {
            if (!YandexVotSettings.YANDEX_VOT_ENABLED.get()) {
                stopIfActiveOnMainThread();
                return;
            }
            if (state != State.ACTIVE) return;

            if (PlayerType.getCurrent().isNoneOrHidden()) {
                // No regular player (Short playing or nothing open): the session is over.
                currentVideoId = null;
                stopAndReset(false);
                return;
            }

            if (videoTimeMs <= 0L) {
                return;
            }
            // Deliberately also feed unchanged positions: the sync controller
            // needs repeated same-position ticks to detect YouTube buffering.
            lastVideoTimeMs = videoTimeMs;

            float baseSpeed = VideoInformation.getPlaybackSpeed();
            float pitch = VideoInformation.getPlaybackAudioPitch();

            long playerPos = audioPlayer.getCurrentPositionMs();
            if (playerPos < 0L && !autoPausedByBuffering) {
                // Dub position unknown (not prepared yet): skip sync this tick.
                audioPlayer.setPlaybackParameters(baseSpeed, pitch);
                return;
            }

            boolean videoPlaying = VideoState.getCurrent() == VideoState.PLAYING;
            boolean dubPlaying = audioPlayer.isPlaying();
            // While auto-paused for buffering the dub reports not-playing, but
            // ticks must still reach the controller so it can emit the resume
            // when the video position moves again.
            YandexSyncController.Decision decision = syncController.onTick(
                    videoTimeMs, playerPos, baseSpeed, videoPlaying, dubPlaying,
                    SystemClock.uptimeMillis());
            applySyncDecision(decision, pitch);
        } catch (Throwable ex) {
            Logger.printException(() -> "videoTimeChanged failure", ex);
        }
    }

    /**
     * Applies one sync-controller decision. Speed correction goes through the
     * player's de-duplicating {@code setPlaybackParameters}; a hard seek is
     * the rare controller-approved case, and the buffering pause/resume pair
     * mirrors the controller's own buffering-paused state in
     * {@link #autoPausedByBuffering} (only our own pause is auto-resumed).
     */
    private static void applySyncDecision(YandexSyncController.Decision decision, float pitch) {
        switch (decision.type) {
            case NORMAL:
            case CORRECT:
                audioPlayer.setPlaybackParameters(decision.speed, pitch);
                break;
            case HARD_SEEK:
                audioPlayer.setPlaybackParameters(decision.speed, pitch);
                audioPlayer.seekTo(decision.targetPositionMs,
                        "sync HARD_SEEK drift=" + decision.driftMs + "ms");
                break;
            case PAUSE_FOR_BUFFERING:
                YandexVotLogger.log("Sync: YouTube buffering freeze detected, pausing dub");
                audioPlayer.setPlaybackParameters(decision.speed, pitch);
                autoPausedByBuffering = true;
                audioPlayer.pause("sync PAUSE_FOR_BUFFERING");
                break;
            case RESUME_AFTER_BUFFERING:
                YandexVotLogger.log("Sync: video moving again, resuming dub");
                audioPlayer.setPlaybackParameters(decision.speed, pitch);
                if (autoPausedByBuffering) {
                    autoPausedByBuffering = false;
                    audioPlayer.start("sync RESUME_AFTER_BUFFERING");
                }
                break;
            default:
                break;
        }
    }

    private static void onVideoStateChanged(VideoState videoState) {
        try {
            if (!YandexVotSettings.YANDEX_VOT_ENABLED.get()) {
                stopIfActiveOnMainThread();
                return;
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "onVideoStateChanged settings failure", ex);
            return;
        }
        if (state == State.LOADING) {
            if (pendingAutoPause && videoState == VideoState.PLAYING) {
                Utils.runOnMainThread(() -> {
                    try {
                        if (state == State.LOADING && pendingAutoPause) {
                            pendingAutoPause = false;
                            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                        }
                    } catch (Throwable ex) {
                        Logger.printException(() -> "onVideoStateChanged pendingAutoPause failure", ex);
                    }
                });
            }
            return;
        }
        if (state != State.ACTIVE) return;
        Utils.runOnMainThread(() -> {
          try {
            if (state != State.ACTIVE) return;
            switch (videoState) {
                case PLAYING:
                    audioPlayer.setPlaybackParameters(
                            VideoInformation.getPlaybackSpeed(),
                            VideoInformation.getPlaybackAudioPitch()
                    );
                    // No seek here anymore: an unconditional seekTo on every
                    // resume caused an audible gap mid-word. Re-baseline the
                    // sync controller at the live position instead; drift
                    // accumulated while paused is corrected by speed on the
                    // following ticks (hard seek only beyond its threshold).
                    syncController.rebase(
                            Math.max(0L, VideoInformation.getVideoTime()),
                            SystemClock.uptimeMillis());
                    autoPausedByBuffering = false;
                    audioPlayer.start("VideoState.PLAYING");
                    break;
                case PAUSED:
                    autoPausedByBuffering = false;
                    audioPlayer.pause("VideoState.PAUSED");
                    break;
                case RECOVERABLE_ERROR:
                    // Transient player error: pause the dub (clearing the duck) but
                    // keep the session so a following PLAYING resumes it.
                    autoPausedByBuffering = false;
                    audioPlayer.pause("VideoState.RECOVERABLE_ERROR");
                    break;
                case ENDED:
                case UNRECOVERABLE_ERROR:
                    YandexVotLogger.log("stopAndReset due to VideoState." + videoState);
                    stopAndReset(false);
                    break;
                default:
                    break;
            }
          } catch (Throwable ex) {
              Logger.printException(() -> "onVideoStateChanged failure", ex);
          }
        });
    }

    public static void toggle() {
      try {
        Utils.verifyOnMainThread();
        if (!YandexVotSettings.YANDEX_VOT_ENABLED.get()) return;

        if (state == State.LOADING || state == State.ACTIVE) {
            stopAndReset(true);
            return;
        }

        String videoId = currentVideoId;
        if (videoId == null || videoId.isEmpty()) {
            videoId = VideoInformation.getVideoId();
            currentVideoId = videoId;
        }
        if (videoId == null || videoId.isEmpty()) {
            Utils.showToastShort(str("morphe_yandex_vot_no_video"));
            return;
        }

        String unsupported = unsupportedReasonMessage();
        if (unsupported != null) {
            currentVideoId = null;
            Utils.showToastShort(unsupported);
            return;
        }

        startTranslationForVideo(videoId);
      } catch (Throwable ex) {
          Logger.printException(() -> "YandexVotManager toggle failure", ex);
      }
    }

    /**
     * Why the current video cannot be dubbed, as a localized message, or null when
     * it can. Covers the cases the add-on API can actually observe: live streams,
     * Shorts, ads, casting and missing/excessive duration. (The player-selected
     * audio track is not exposed to add-ons - VideoInformation has no audio-track
     * getter - so there is no player-side guard; instead the download side in
     * YandexAudioUploader prefers the original track of multi-audio videos.)
     */
    @Nullable
    private static String unsupportedReasonMessage() {
        try {
            if (VideoInformation.isLiveStream()) {
                return str("morphe_yandex_vot_error_unsupported_live");
            }
            if (ShortsPlayerState.isOpen() || VideoInformation.lastVideoIdIsShort()) {
                return str("morphe_yandex_vot_error_unsupported_shorts");
            }
            long lengthMs = VideoInformation.getVideoLength();
            if (isUnknownDuration(lengthMs)) {
                return str("morphe_yandex_vot_error_unknown_duration");
            }
            if (isTooLongDuration(lengthMs)) {
                return str("morphe_yandex_vot_error_too_long");
            }
            if (isAdShowing()) {
                return str("morphe_yandex_vot_error_unsupported_ad");
            }
            if (CastMenuLounge.isConnected()) {
                return str("morphe_yandex_vot_error_unsupported_cast");
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexVotManager unsupported check failure", ex);
        }
        return null;
    }

    private static boolean isAdShowing() {
        try {
            return SegmentPlaybackController.isAdProgressTextVisible();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexVotManager ad check failure", ex);
            return false;
        }
    }

    static boolean isUnknownDuration(long lengthMs) {
        return lengthMs <= 0L;
    }

    static boolean isTooLongDuration(long lengthMs) {
        return lengthMs > MAX_VIDEO_DURATION_MS;
    }

    private static void stopIfActiveOnMainThread() {
        if (state == State.OFF) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopAndReset(false);
        } else {
            Utils.runOnMainThread(() -> stopAndReset(false));
        }
    }

    private static String cacheKeyFor(String videoId) {
        boolean lively = !YandexVotSettings.getSanitizedOAuthToken().isEmpty();
        return videoId + "|" + (lively ? "lively" : "std");
    }

    @Nullable
    private static String getCachedMp3Url(String cacheKey) {
        CachedMp3Url cached = mp3UrlCache.get(cacheKey);
        if (cached == null) return null;
        if (cached.isExpired(System.currentTimeMillis())) {
            mp3UrlCache.remove(cacheKey, cached);
            return null;
        }
        return cached.url;
    }

    private static void startTranslationForVideo(String videoId) {
        Utils.verifyOnMainThread();
        Context context = Utils.getContext();
        if (context == null) return;

        String cacheKey = cacheKeyFor(videoId);
        String cachedUrl = getCachedMp3Url(cacheKey);
        if (cachedUrl != null) {
            startPlayback(videoId, cachedUrl, false, cacheKey);
            return;
        }

        pausedByYandex = false;
        pendingAutoPause = false;
        setState(State.LOADING);
        Utils.showToastShort(str("morphe_yandex_vot_loading"));

        double durationSec = VideoInformation.getVideoLength() / 1000.0;
        client.requestTranslation(context, videoId, durationSec, new YandexVotClient.TranslationCallback() {
            @Override
            public void onSuccess(String mp3Url) {
                // Only finished translations reach this callback (never partial
                // content), and they are cached with a TTL; see YandexVotClient.
                mp3UrlCache.put(cacheKey,
                        new CachedMp3Url(mp3Url, System.currentTimeMillis() + MP3_URL_CACHE_TTL_MS));
                Utils.runOnMainThread(() -> {
                    if (!Objects.equals(currentVideoId, videoId) || state != State.LOADING) {
                        return;
                    }
                    boolean wasPausedByUs = pausedByYandex;
                    if (wasPausedByUs) {
                        Utils.showToastShort(str("morphe_yandex_vot_ready"));
                    }
                    startPlayback(videoId, mp3Url, wasPausedByUs, cacheKey);
                    if (wasPausedByUs) {
                        resumeYouTubeIfPausedByUs();
                    }
                });
            }

            @Override
            public void onAudioRequested() {
                Utils.runOnMainThread(() -> {
                    if (!Objects.equals(currentVideoId, videoId) || state != State.LOADING) return;
                    pauseYouTubeForTranslation();
                    Utils.showToastShort(str("morphe_yandex_vot_preparing"));
                });
            }

            @Override
            public void onFallbackNotice(String message) {
                Utils.runOnMainThread(() -> {
                    if (!Objects.equals(currentVideoId, videoId)) return;
                    if (message != null && !message.isEmpty()) {
                        Utils.showToastShort(message);
                    }
                });
            }

            @Override
            public void onError(String message) {
                mp3UrlCache.remove(cacheKey);
                Utils.runOnMainThread(() -> {
                    if (!Objects.equals(currentVideoId, videoId)) return;
                    stopAndReset(false);
                    String userMessage = message != null && !message.isEmpty()
                            ? message
                            : str("morphe_yandex_vot_error_network");
                    Utils.showToastShort(str("morphe_yandex_vot_error", userMessage));
                });
            }
        });
    }

    private static void startPlayback(String videoId, String mp3Url, boolean forcePlay, String cacheKey) {
        Utils.verifyOnMainThread();
        Context context = Utils.getContext();
        if (context == null) {
            stopAndReset(false);
            return;
        }

        if (!YandexDubAudioPlayer.isAllowedMp3Url(mp3Url)) {
            mp3UrlCache.remove(cacheKey);
            stopAndReset(false);
            Utils.showToastShort(str("morphe_yandex_vot_error_invalid_url"));
            return;
        }

        String unsupported = unsupportedReasonMessage();
        if (unsupported != null) {
            YandexVotLogger.log("Playback aborted: video became unsupported while loading");
            stopAndReset(false);
            return;
        }

        setState(State.ACTIVE);
        syncController.reset();
        autoPausedByBuffering = false;
        final int sessionGen = ++playbackGeneration;
        initialSyncCheckPending = true;
        boolean isPlaying = forcePlay || VideoState.getCurrent() == VideoState.PLAYING;

        audioPlayer.playUrl(
                context,
                mp3Url,
                cacheKey,
                isPlaying,
                () -> {
                    if (state != State.ACTIVE || sessionGen != playbackGeneration) return;
                    Utils.runOnMainThreadDelayed(() -> performInitialSyncCheck(sessionGen), INITIAL_SYNC_DELAY_MS);
                },
                () -> Utils.runOnMainThread(() -> {
                    if (!Objects.equals(currentVideoId, videoId)) return;
                    stopAndReset(false);
                }),
                errorMsg -> {
                    mp3UrlCache.remove(cacheKey);
                    Utils.runOnMainThread(() -> {
                        if (!Objects.equals(currentVideoId, videoId)) return;
                        stopAndReset(false);
                        Utils.showToastShort(str("morphe_yandex_vot_error", errorMsg));
                    });
                }
        );
    }

    private static void performInitialSyncCheck(int sessionGen) {
        if (state != State.ACTIVE || sessionGen != playbackGeneration || !initialSyncCheckPending) {
            return;
        }
        initialSyncCheckPending = false;
        if (!audioPlayer.isPlaying()) return;

        long liveTime = VideoInformation.getVideoTime();
        long playerPos = audioPlayer.getCurrentPositionMs();
        if (liveTime > 0L && playerPos >= 0L) {
            long diff = Math.abs(liveTime - playerPos);
            if (diff > INITIAL_SYNC_THRESHOLD_MS) {
                // Route through the sync controller (one decision, no direct
                // seek): moderate drift is speed-corrected, and only drift
                // beyond its hard-seek threshold seeks - at most once here.
                float pitch = VideoInformation.getPlaybackAudioPitch();
                YandexSyncController.Decision decision = syncController.onTick(
                        liveTime, playerPos, VideoInformation.getPlaybackSpeed(),
                        true, true, SystemClock.uptimeMillis());
                applySyncDecision(decision, pitch);
            }
        }
    }

    private static void stopAndReset(boolean resumeIfPausedByUs) {
        Utils.verifyOnMainThread();
        // Each step is guarded so a failure cannot skip the duck-clearing
        // release or leave the state stuck non-OFF on any exit path.
        try {
            client.cancelActive();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexVotManager cancelActive failure", ex);
        }
        try {
            audioPlayer.release();
        } catch (Throwable ex) {
            Logger.printException(() -> "YandexVotManager audioPlayer release failure", ex);
        }
        syncController.reset();
        autoPausedByBuffering = false;
        lastVideoTimeMs = -1L;
        playbackGeneration++;
        initialSyncCheckPending = false;
        if (resumeIfPausedByUs) {
            resumeYouTubeIfPausedByUs();
        } else {
            pausedByYandex = false;
            pendingAutoPause = false;
        }
        setState(State.OFF);
    }

    private static void pauseYouTubeForTranslation() {
        VideoState current = VideoState.getCurrent();
        if (current == VideoState.PLAYING) {
            pausedByYandex = true;
            pendingAutoPause = false;
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        } else if (current == VideoState.NEW) {
            pausedByYandex = true;
            pendingAutoPause = true;
        } else {
            // Already paused by the user (or in another state): do not claim the
            // pause, so resuming later must not play over the user's own pause.
            pausedByYandex = false;
            pendingAutoPause = false;
        }
    }

    private static void resumeYouTubeIfPausedByUs() {
        if (!pausedByYandex) return;
        pausedByYandex = false;
        pendingAutoPause = false;
        if (VideoState.getCurrent() == VideoState.PAUSED) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        }
    }

    private static void sendMediaKey(int keyCode) {
        Context context = Utils.getContext();
        if (context == null) return;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            long now = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        }
    }

    private static void setState(State newState) {
        if (state == newState) return;
        state = newState;
        for (Runnable callback : stateCallbacks) {
            try {
                callback.run();
            } catch (Throwable ex) {
                Logger.printException(() -> "YandexVotManager state callback failure", ex);
            }
        }
    }
}
