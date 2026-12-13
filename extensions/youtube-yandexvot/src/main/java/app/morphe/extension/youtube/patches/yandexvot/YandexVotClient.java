/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import app.morphe.extension.shared.Utils;

/**
 * HTTP client for Yandex voice-over-translation (VOT) protocol.
 * Supports both anonymous standard voices and OAuth-authenticated lively neural voices.
 * <p>
 * Only a {@code STATUS_FINISHED} reply with a non-empty, allowed HTTPS URL is
 * reported as success; partial content keeps polling and is never handed to the
 * caller (and therefore never cached).
 */
final class YandexVotClient {

    static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/150.0.0.0 YaBrowser/26.8.0.0 Safari/537.36";

    private static final String HOST = "https://api.browser.yandex.ru";
    private static final String PATH_SESSION_CREATE = "/session/create";
    private static final String PATH_TRANSLATE = "/video-translation/translate";
    private static final String COMPONENT_VERSION = "26.10.0.1796";
    private static final String HMAC_KEY = "bt8xH3VOlb4mqf0nqAibnDOoiPlXsisf";
    private static final String SEC_CH_UA =
            "\"Not;A=Brand\";v=\"8\", \"Chromium\";v=\"150\", \"YaBrowser\";v=\"26.10\", \"Yowser\";v=\"2.5\"";
    private static final String SEC_CH_UA_FULL =
            "\"Not;A=Brand\";v=\"8.0.0.0\", \"Chromium\";v=\"150.0.7871.1796\", \"YaBrowser\";v=\"26.10.0.1796\", \"Yowser\";v=\"2.5\"";

    private static final int STATUS_FAILED = 0;
    private static final int STATUS_FINISHED = 1;
    private static final int STATUS_WAITING = 2;
    private static final int STATUS_LONG_WAITING = 3;
    private static final int STATUS_PART_CONTENT = 5;
    private static final int STATUS_AUDIO_REQUESTED = 6;
    private static final int STATUS_SESSION_REQUIRED = 7;

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 25_000;
    private static final long POLL_FIRST_MS = 2_000L;
    private static final long POLL_MAX_MS = 4_000L;
    private static final long MAX_POLL_BUDGET_MS = 180_000L;
    private static final long DEFAULT_SESSION_TTL_SEC = 3_600L;
    private static final long NETWORK_RETRY_BASE_MS = 2_000L;
    private static final long NETWORK_RETRY_MAX_MS = 15_000L;
    /** Protobuf replies are tiny; anything past this is not a Yandex reply. */
    static final long MAX_RESPONSE_BYTES = 16L * 1024L * 1024L;

    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    interface TranslationCallback {
        /**
         * @param actuallyLively the voice that really produced the URL: false
         *                       when a lively request fell back to standard
         *                       voices, so callers cache/playback-key the URL
         *                       under the voice that actually made it.
         */
        void onSuccess(String mp3Url, boolean actuallyLively);
        void onAudioRequested();
        void onFallbackNotice(String message);
        void onError(String message);
    }

    static final class Session {
        final String uuid;
        final String secretKey;
        final long expiresAtMs;

        Session(String uuid, String secretKey, long expiresAtMs) {
            this.uuid = uuid;
            this.secretKey = secretKey;
            this.expiresAtMs = expiresAtMs;
        }

        boolean isValid() {
            return System.currentTimeMillis() < expiresAtMs;
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Morphe-YandexVOT");
        t.setDaemon(true);
        return t;
    });

    private final Object sessionLock = new Object();
    @Nullable
    private Session cachedSession;
    @Nullable
    private Future<?> activeTask;
    @Nullable
    private AtomicBoolean activeCancelFlag;
    @Nullable
    private volatile HttpURLConnection activeConnection;

    synchronized void cancelActive() {
        if (activeCancelFlag != null) {
            activeCancelFlag.set(true);
            activeCancelFlag = null;
        }
        // Interrupting alone does not unblock a socket read; disconnecting does.
        HttpURLConnection conn = activeConnection;
        if (conn != null) {
            // Cleanup only: disconnecting the cancelled connection (best effort;
            // the interrupted task also observes the cancel flag).
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
        YandexAudioUploader.disconnectActive();
        if (activeTask != null) {
            activeTask.cancel(true);
            activeTask = null;
        }
    }

    synchronized void requestTranslation(
            Context context,
            String videoId,
            double durationSec,
            TranslationCallback callback
    ) {
        cancelActive();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        activeCancelFlag = cancelled;
        final String oauthToken = YandexVotSettings.getSanitizedOAuthToken();
        activeTask = executor.submit(() -> runTranslationLoop(context, videoId, durationSec, oauthToken, cancelled, callback));
    }

    private void runTranslationLoop(
            Context context,
            String videoId,
            double durationSec,
            String oauthToken,
            AtomicBoolean cancelled,
            TranslationCallback callback
    ) {
        try {
            final String videoUrl = "https://www.youtube.com/watch?v=" + videoId;
            final double safeDuration = durationSec > 0.0 ? durationSec : 60.0;
            long deadlineMs = System.currentTimeMillis() + MAX_POLL_BUDGET_MS;

            final boolean fallbackStandard = YandexVotSettings.YANDEX_VOT_FALLBACK_STANDARD.get();
            boolean lively = !oauthToken.isEmpty();

            if (!lively && !fallbackStandard) {
                callback.onError(str("morphe_yandex_vot_lively_unavailable"));
                return;
            }

            boolean firstRequest = true;
            boolean sessionRetried = false;
            boolean audioUploaded = false;
            long pollDelayMs = POLL_FIRST_MS;
            int networkRetryAttempt = 0;

            while (!cancelled.get() && !Thread.currentThread().isInterrupted()) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    callback.onError(str("morphe_yandex_vot_error_timeout"));
                    return;
                }
                final int status;
                final String url;
                final String translationId;
                final String message;

                try {
                    Session session = getOrCreateSession();
                    byte[] body = encodeTranslateRequest(videoUrl, safeDuration, firstRequest, lively);
                    byte[] replyBytes = sendProtobuf("POST", PATH_TRANSLATE, body, session, lively ? oauthToken : null);
                    YandexProto.DecodedMessage reply = YandexProto.decode(replyBytes);
                    networkRetryAttempt = 0;

                    status = (int) reply.getLong(4, STATUS_FAILED);
                    url = reply.getString(1);
                    translationId = reply.getString(7);
                    message = reply.getString(9);
                    YandexVotLogger.log("Yandex reply: status=" + status
                            + ", lively=" + lively
                            + ", first=" + firstRequest
                            + ", tid=" + (translationId != null ? translationId : "none")
                            + (message != null && !message.isEmpty() ? ", msg=" + message : ""));
                } catch (IOException ex) {
                    if (cancelled.get()) return;
                    if (lively && !audioUploaded) {
                        if (!fallbackStandard) {
                            callback.onError(str("morphe_yandex_vot_lively_unavailable"));
                            return;
                        }
                        YandexVotLogger.log("Lively request error, falling back to standard: " + ex.getMessage());
                        callback.onFallbackNotice(str("morphe_yandex_vot_fallback_notice"));
                        lively = false;
                        firstRequest = true;
                        sessionRetried = false;
                        pollDelayMs = POLL_FIRST_MS;
                        continue;
                    }
                    if (!isRetryableNetworkError(ex)) {
                        throw ex;
                    }
                    YandexVotLogger.log("Translate request network error, retrying: " + ex.getMessage());
                    long backoffMs = networkBackoffMs(networkRetryAttempt++);
                    if (!sleepBackoff(backoffMs, deadlineMs, cancelled)) {
                        if (!cancelled.get() && System.currentTimeMillis() >= deadlineMs) {
                            callback.onError(str("morphe_yandex_vot_error_timeout"));
                        }
                        return;
                    }
                    continue;
                }

                if (cancelled.get()) return;

                if (status == STATUS_PART_CONTENT) {
                    // Partial content is not a finished dub: keep polling for the
                    // finished URL instead of playing or caching a partial one.
                    firstRequest = false;
                    YandexVotLogger.log("Partial content received, waiting for finished translation");
                    if (!sleepBackoff(pollDelayMs, deadlineMs, cancelled)) {
                        if (!cancelled.get() && System.currentTimeMillis() >= deadlineMs) {
                            callback.onError(str("morphe_yandex_vot_error_timeout"));
                        }
                        return;
                    }
                    pollDelayMs = Math.min(POLL_MAX_MS, (long) (pollDelayMs * 1.5));
                    continue;
                }

                if (status == STATUS_FINISHED) {
                    if (url == null || url.isEmpty()) {
                        callback.onError(str("morphe_yandex_vot_error_empty_url"));
                    } else if (!YandexDubAudioPlayer.isAllowedMp3Url(url)) {
                        callback.onError(str("morphe_yandex_vot_error_invalid_url"));
                    } else {
                        callback.onSuccess(url, lively);
                    }
                    return;
                }

                if (status == STATUS_SESSION_REQUIRED && !sessionRetried) {
                    invalidateSession();
                    sessionRetried = true;
                    continue;
                }

                if (status == STATUS_AUDIO_REQUESTED) {
                    if (lively && !audioUploaded) {
                        if (!fallbackStandard) {
                            callback.onError(str("morphe_yandex_vot_lively_unavailable"));
                            return;
                        }
                        YandexVotLogger.log("Lively voice requested audio, falling back to standard flow");
                        callback.onFallbackNotice(str("morphe_yandex_vot_fallback_notice"));
                        lively = false;
                        firstRequest = true;
                        sessionRetried = false;
                        pollDelayMs = POLL_FIRST_MS;
                        continue;
                    }
                    if (!audioUploaded) {
                        YandexVotLogger.log("Proceeding with Yandex WAV upload");

                        if (translationId == null || translationId.isEmpty()) {
                            callback.onError(str("morphe_yandex_vot_error_audio_request"));
                            return;
                        }
                        callback.onAudioRequested();
                        YandexAudioUploader.uploadVideoAudio(
                                context,
                                videoId,
                                videoUrl,
                                translationId,
                                new YandexAudioUploader.SessionProvider() {
                                    @Override
                                    public Session getSession() throws IOException {
                                        return getOrCreateSession();
                                    }

                                    @Override
                                    public byte[] putProtobufStreaming(String path, long contentLength,
                                                                       YandexProto.BodyWriter writer,
                                                                       Session s) throws IOException {
                                        return sendProtobufStreaming(path, contentLength, writer, s);
                                    }
                                },
                                cancelled
                        );
                        if (cancelled.get()) return;
                        audioUploaded = true;
                        firstRequest = false;
                        pollDelayMs = POLL_FIRST_MS;
                        deadlineMs = System.currentTimeMillis() + MAX_POLL_BUDGET_MS;
                        Utils.runOnMainThread(() -> {
                            if (!cancelled.get()) {
                                Utils.showToastShort(str("morphe_yandex_vot_step_dubbing"));
                            }
                        });
                        if (!sleepBackoff(pollDelayMs, deadlineMs, cancelled)) {
                            // Never vanish silently after a finished upload: a
                            // non-cancelled failure here is the overall timeout.
                            if (!cancelled.get()) {
                                callback.onError(str("morphe_yandex_vot_error_timeout"));
                            }
                            return;
                        }
                        continue;
                    }

                    firstRequest = false;
                    if (!sleepBackoff(pollDelayMs, deadlineMs, cancelled)) {
                        if (!cancelled.get() && System.currentTimeMillis() >= deadlineMs) {
                            callback.onError(str("morphe_yandex_vot_error_timeout"));
                        }
                        return;
                    }
                    pollDelayMs = Math.min(POLL_MAX_MS, (long) (pollDelayMs * 1.5));
                    continue;
                }

                if (status == STATUS_WAITING || status == STATUS_LONG_WAITING) {
                    firstRequest = false;
                    if (!sleepBackoff(pollDelayMs, deadlineMs, cancelled)) {
                        if (!cancelled.get() && System.currentTimeMillis() >= deadlineMs) {
                            callback.onError(str("morphe_yandex_vot_error_timeout"));
                        }
                        return;
                    }
                    pollDelayMs = Math.min(POLL_MAX_MS, (long) (pollDelayMs * 1.5));
                    continue;
                }

                // Instant fallback to standard voice on any failure when lively voice was requested.
                if (lively && !audioUploaded) {
                    if (!fallbackStandard) {
                        callback.onError(str("morphe_yandex_vot_lively_unavailable"));
                        return;
                    }
                    YandexVotLogger.log("Lively status=" + status + ", falling back to standard voice");
                    callback.onFallbackNotice(str("morphe_yandex_vot_fallback_notice"));
                    lively = false;
                    firstRequest = true;
                    sessionRetried = false;
                    pollDelayMs = POLL_FIRST_MS;
                    continue;
                }

                // Server-provided message text is logged (redacted) above, not shown
                // to the user; the toast maps the status code to a localized string.
                callback.onError(str("morphe_yandex_vot_error_status", String.valueOf(status)));
                return;
            }
        } catch (Throwable t) {
            if (!cancelled.get()) {
                YandexVotLogger.log("requestTranslation failure", t);
                callback.onError(userVisibleError(t));
            }
        }
    }

    /** Maps an internal failure to a localized, URL-free user message. */
    private static String userVisibleError(Throwable t) {
        String msg = t.getMessage();
        String httpCode = httpCodeOf(msg);
        if (httpCode != null) {
            return str("morphe_yandex_vot_error_server", httpCode);
        }
        return str("morphe_yandex_vot_error_network");
    }

    @Nullable
    private static String httpCodeOf(@Nullable String msg) {
        if (msg == null) return null;
        int index = msg.indexOf("HTTP ");
        if (index < 0) return null;
        int start = index + "HTTP ".length();
        int end = start;
        while (end < msg.length() && Character.isDigit(msg.charAt(end))) {
            end++;
        }
        return end > start ? msg.substring(start, end) : null;
    }

    /** Network-class failures (timeouts, resets, 5xx/408/429) retry; client errors do not. */
    private static boolean isRetryableNetworkError(IOException ex) {
        String code = httpCodeOf(ex.getMessage());
        if (code == null) return true;
        int statusCode;
        try {
            statusCode = Integer.parseInt(code);
        } catch (NumberFormatException parseEx) {
            YandexVotLogger.log("Unparsable HTTP status in error message, treating as retryable", parseEx);
            return true;
        }
        return statusCode >= 500 || statusCode == 408 || statusCode == 429;
    }

    static long networkBackoffMs(int attempt) {
        long backoff = NETWORK_RETRY_BASE_MS << Math.min(Math.max(attempt, 0), 3);
        return Math.min(NETWORK_RETRY_MAX_MS, backoff);
    }

    /**
     * Sleeps up to the requested backoff, bounded by the overall deadline.
     *
     * @return false when cancelled/interrupted or the deadline was reached
     */
    private static boolean sleepBackoff(long backoffMs, long deadlineMs, AtomicBoolean cancelled) {
        long remainingMs = deadlineMs - System.currentTimeMillis();
        if (remainingMs <= 0L) return false;
        try {
            Thread.sleep(Math.min(backoffMs, remainingMs));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !cancelled.get() && !Thread.currentThread().isInterrupted();
    }

    private Session getOrCreateSession() throws IOException {
        synchronized (sessionLock) {
            if (cachedSession != null && cachedSession.isValid()) {
                return cachedSession;
            }
            String uuid = randomUuid32();
            YandexProto.Encoder enc = new YandexProto.Encoder();
            enc.writeStringField(1, uuid);
            enc.writeStringField(2, "video-translation");
            byte[] replyBytes = sendProtobuf("POST", PATH_SESSION_CREATE, enc.toByteArray(), null, null);
            YandexProto.DecodedMessage reply = YandexProto.decode(replyBytes);

            String secretKey = reply.getString(1);
            if (secretKey == null || secretKey.isEmpty()) {
                throw new IOException("Empty secretKey in /session/create response");
            }
            long expiresSec = reply.getLong(2, DEFAULT_SESSION_TTL_SEC);
            long ttlMs = Math.max(60L, expiresSec - 60L) * 1_000L;
            cachedSession = new Session(uuid, secretKey, System.currentTimeMillis() + ttlMs);
            return cachedSession;
        }
    }

    private void invalidateSession() {
        synchronized (sessionLock) {
            cachedSession = null;
        }
    }

    private static byte[] encodeTranslateRequest(
            String videoUrl,
            double durationSec,
            boolean firstRequest,
            boolean lively
    ) {
        YandexProto.Encoder enc = new YandexProto.Encoder();
        enc.writeStringField(3, videoUrl);
        enc.writeBoolField(5, firstRequest);
        enc.writeDoubleField(6, durationSec);
        enc.writeBoolField(7, true);
        // Lively voices require a concrete source language (map 'auto' -> 'en' for ru output).
        enc.writeStringField(8, lively ? "en" : "auto");
        enc.writeStringField(14, "ru");
        enc.writeBoolField(15, true);
        enc.writeVarintField(16, 2L);
        if (lively) {
            enc.writeBoolField(18, true);
        }
        return enc.toByteArray();
    }

    private byte[] sendProtobuf(
            String method,
            String path,
            byte[] body,
            @Nullable Session session,
            @Nullable String oauthToken
    ) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(HOST + path);
            conn = (HttpURLConnection) url.openConnection();
            activeConnection = conn;
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setFixedLengthStreamingMode(body.length);

            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/x-protobuf");
            conn.setRequestProperty("Accept-Language", "en");
            conn.setRequestProperty("Content-Type", "application/x-protobuf");
            conn.setRequestProperty("Sec-Fetch-Mode", "no-cors");
            conn.setRequestProperty("Pragma", "no-cache");
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("sec-ch-ua", SEC_CH_UA);
            conn.setRequestProperty("sec-ch-ua-full-version-list", SEC_CH_UA_FULL);
            conn.setRequestProperty("Vtrans-Signature", hmacSha256Hex(body));

            if (session != null) {
                String token = session.uuid + ":" + path + ":" + COMPONENT_VERSION;
                String tokenSig = hmacSha256Hex(token.getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Sec-Vtrans-Sk", session.secretKey);
                conn.setRequestProperty("Sec-Vtrans-Token", tokenSig + ":" + token);
            }

            if (oauthToken != null && !oauthToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "OAuth " + oauthToken);
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }

            try (InputStream is = conn.getInputStream()) {
                return readCappedBody(is, MAX_RESPONSE_BYTES);
            }
        } finally {
            if (activeConnection == conn) {
                activeConnection = null;
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * PUTs a streamed protobuf body without materializing it in memory. The
     * request is HMAC-signed over the whole body, so the repeatable
     * {@link YandexProto.BodyWriter} runs twice: once into a hashing stream to
     * compute the signature, then once into the connection itself. The WAV part
     * is re-read from its file for the second pass instead of being copied.
     */
    private byte[] sendProtobufStreaming(
            String path,
            long contentLength,
            YandexProto.BodyWriter writer,
            @Nullable Session session
    ) throws IOException {
        HttpURLConnection conn = null;
        try {
            Mac mac = newMac();
            OutputStream hashing = new OutputStream() {
                @Override
                public void write(int b) {
                    mac.update((byte) b);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    mac.update(b, off, len);
                }
            };
            writer.writeTo(hashing);
            hashing.flush();
            String signature = toLowerHex(mac.doFinal());

            URL url = new URL(HOST + path);
            conn = (HttpURLConnection) url.openConnection();
            activeConnection = conn;
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setFixedLengthStreamingMode(contentLength);

            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/x-protobuf");
            conn.setRequestProperty("Accept-Language", "en");
            conn.setRequestProperty("Content-Type", "application/x-protobuf");
            conn.setRequestProperty("Sec-Fetch-Mode", "no-cors");
            conn.setRequestProperty("Pragma", "no-cache");
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("sec-ch-ua", SEC_CH_UA);
            conn.setRequestProperty("sec-ch-ua-full-version-list", SEC_CH_UA_FULL);
            conn.setRequestProperty("Vtrans-Signature", signature);

            if (session != null) {
                String token = session.uuid + ":" + path + ":" + COMPONENT_VERSION;
                String tokenSig = hmacSha256Hex(token.getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Sec-Vtrans-Sk", session.secretKey);
                conn.setRequestProperty("Sec-Vtrans-Token", tokenSig + ":" + token);
            }

            try (OutputStream os = conn.getOutputStream()) {
                writer.writeTo(os);
            }

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }

            try (InputStream is = conn.getInputStream()) {
                return readCappedBody(is, MAX_RESPONSE_BYTES);
            }
        } finally {
            if (activeConnection == conn) {
                activeConnection = null;
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * Reads a response body up to {@code maxBytes}; exceeding the cap is an
     * {@link IOException} instead of an unbounded in-memory accumulation.
     */
    static byte[] readCappedBody(InputStream in, long maxBytes) throws IOException {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            long total = 0L;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Response body exceeds " + maxBytes + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static Mac newMac() throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HMAC_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac;
        } catch (Exception ex) {
            throw new IOException("HMAC-SHA256 init failed", ex);
        }
    }

    private static String toLowerHex(byte[] raw) {
        char[] hex = new char[raw.length * 2];
        for (int i = 0; i < raw.length; i++) {
            int v = raw[i] & 0xFF;
            hex[i * 2] = HEX_LOWER[v >>> 4];
            hex[i * 2 + 1] = HEX_LOWER[v & 0x0F];
        }
        return new String(hex);
    }

    private static String hmacSha256Hex(byte[] data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec keySpec = new SecretKeySpec(HMAC_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(keySpec);
            byte[] raw = mac.doFinal(data);
            char[] hex = new char[raw.length * 2];
            for (int i = 0; i < raw.length; i++) {
                int v = raw[i] & 0xFF;
                hex[i * 2] = HEX_LOWER[v >>> 4];
                hex[i * 2 + 1] = HEX_LOWER[v & 0x0F];
            }
            return new String(hex);
        } catch (Exception ex) {
            throw new IOException("HMAC-SHA256 failed", ex);
        }
    }

    private static String randomUuid32() {
        char[] chars = new char[32];
        for (int i = 0; i < 32; i++) {
            chars[i] = HEX_UPPER[RANDOM.nextInt(16)];
        }
        return new String(chars);
    }
}
