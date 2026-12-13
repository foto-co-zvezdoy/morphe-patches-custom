/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.spoof.ClientType;
import app.morphe.extension.shared.spoof.requests.VisitorIdRequester;

/**
 * Fetches the lightest YouTube audio stream, transcodes it to 16 kHz mono 16-bit PCM WAV
 * using built-in {@link MediaExtractor} and {@link MediaCodec}, and uploads it to Yandex
 * using the chunked {@code partialAudioInfo} protocol.
 */
final class YandexAudioUploader {

    private static final String PLAYER_ENDPOINT = "https://youtubei.googleapis.com/youtubei/v1/player";
    private static final String PATH_AUDIO_UPLOAD = "/video-translation/audio";

    private static final int TARGET_SAMPLE_RATE = 16_000;
    private static final int UPLOAD_MIN_PART_BYTES = 5_295_308;
    private static final int DOWNLOAD_RANGE_BYTES = 2 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final long CODEC_TIMEOUT_US = 10_000L;
    private static final int MAX_UPLOAD_RETRIES = 3;
    private static final int MAX_DOWNLOAD_RETRIES = 2;
    private static final long MAX_DOWNLOAD_BYTES = 1L << 30;
    private static final long DOWNLOAD_DEADLINE_MS = 15L * 60L * 1000L;
    private static final long DOWNLOAD_BACKOFF_BASE_MS = 500L;
    private static final long DOWNLOAD_BACKOFF_MAX_MS = 8_000L;
    private static final long UPLOAD_BACKOFF_BASE_MS = 1_000L;
    private static final long UPLOAD_BACKOFF_MAX_MS = 16_000L;
    private static final long STALL_TIMEOUT_MS = 30_000L;
    private static final long TEMP_FILE_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final int UPLOAD_STREAM_BUFFER_BYTES = 256 * 1024;
    /** Player JSON replies are far smaller; past this the body is not a reply. */
    private static final long MAX_PLAYER_RESPONSE_BYTES = 16L * 1024L * 1024L;
    /** Decoder EOS grace: wall-clock budget for a final TRY_AGAIN_LATER stall. */
    private static final long DECODER_EOS_TIMEOUT_MS = 5_000L;

    @Nullable
    private static volatile HttpURLConnection activeConnection;

    /** Disconnects the in-flight download/query connection, unblocking its read on cancel. */
    static void disconnectActive() {
        HttpURLConnection conn = activeConnection;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Throwable ex) {
                YandexVotLogger.log("disconnectActive failure", ex);
            }
        }
    }

    private static final ClientType[] CANDIDATE_CLIENTS = {
            ClientType.VISIONOS_1_06,
            ClientType.VISIONOS_1_02,
            ClientType.VISIONOS_1_03,
            ClientType.ANDROID_VR_DASH
    };

    interface SessionProvider {
        YandexVotClient.Session getSession() throws IOException;

        /**
         * PUTs a protobuf request body streamed from {@code writer} (invoked
         * once for signing, once for sending) instead of a materialized byte
         * array, so a ~5 MB upload part is never held in memory in copies.
         */
        byte[] putProtobufStreaming(String path, long contentLength,
                                    YandexProto.BodyWriter writer,
                                    YandexVotClient.Session session) throws IOException;
    }

    private static final class AudioStreamInfo {
        final String url;
        final String userAgent;
        final String mimeType;
        final int bitrate;
        final long contentLength;
        /** Audio track id of the format (e.g. "en.4"), or empty when the response carries none. */
        final String audioTrackId;
        /** 0 = original track, 1 = no track info (single-track response), 2 = a dubbed track. */
        final int audioTrackTier;
        final boolean drc;

        AudioStreamInfo(String url, String userAgent, String mimeType, int bitrate, long contentLength,
                        String audioTrackId, int audioTrackTier, boolean drc) {
            this.url = url;
            this.userAgent = userAgent;
            this.mimeType = mimeType;
            this.bitrate = bitrate;
            this.contentLength = contentLength;
            this.audioTrackId = audioTrackId;
            this.audioTrackTier = audioTrackTier;
            this.drc = drc;
        }
    }

    private static final class DownloadChunkResult {
        long bytesWritten;
        boolean restarted;
    }

    private static final class ChunkState {
        boolean restarted;
        long effectiveStart;
    }

    private static final class IncompleteUploadException extends IOException {
        IncompleteUploadException(String message) {
            super(message);
        }
    }

    private YandexAudioUploader() {}

    /**
     * Temp-file name component for a video id: anything outside
     * {@code [A-Za-z0-9_-]} becomes '_', so a hostile/malformed id can never
     * escape the cache directory or collide with another file kind.
     */
    static String sanitizeVideoIdForFile(@Nullable String videoId) {
        if (videoId == null) return "";
        return videoId.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    static void uploadVideoAudio(
            Context context,
            String videoId,
            String videoUrl,
            String translationId,
            SessionProvider sessionProvider,
            AtomicBoolean cancelled
    ) throws IOException {
        checkCancelled(cancelled);

        File cacheDir = context.getCacheDir();
        int swept = sweepStaleTempFiles(cacheDir, System.currentTimeMillis(), TEMP_FILE_MAX_AGE_MS);
        if (swept > 0) {
            YandexVotLogger.log("Swept " + swept + " stale Yandex VOT temp file(s)");
        }
        String suffix = sanitizeVideoIdForFile(videoId) + "_" + System.currentTimeMillis();
        File srcFile = new File(cacheDir, "yandex_vot_src_" + suffix + ".tmp");
        File wavFile = new File(cacheDir, "yandex_vot_wav_" + suffix + ".wav");

        try {
            showStepToast(cancelled, str("morphe_yandex_vot_step_download"));
            long tDown = System.currentTimeMillis();
            downloadWithClientFallback(videoId, srcFile, cancelled);
            YandexVotLogger.log("Audio downloaded: " + srcFile.length() + " bytes in "
                    + (System.currentTimeMillis() - tDown) + " ms");
            checkCancelled(cancelled);

            showStepToast(cancelled, str("morphe_yandex_vot_step_transcode"));
            long tDec = System.currentTimeMillis();
            transcodeToWav16kMono(srcFile, wavFile, cancelled);
            YandexVotLogger.log("WAV encoded: " + wavFile.length() + " bytes in "
                    + (System.currentTimeMillis() - tDec) + " ms");
            // Source file is no longer needed once WAV is ready.
            deleteQuietly(srcFile);
            checkCancelled(cancelled);

            uploadWavInParts(wavFile, videoUrl, translationId, sessionProvider, cancelled);
        } finally {
            deleteQuietly(srcFile);
            deleteQuietly(wavFile);
        }
    }

    private static void downloadWithClientFallback(
            String videoId,
            File destFile,
            AtomicBoolean cancelled
    ) throws IOException {
        IOException lastError = null;
        for (ClientType clientType : CANDIDATE_CLIENTS) {
            checkCancelled(cancelled);
            AudioStreamInfo stream = queryPlayerAudioWithRetry(videoId, clientType);
            if (stream == null) {
                YandexVotLogger.log("No audio stream for " + videoId + " via " + clientType.name());
                continue;
            }
            try {
                YandexVotLogger.log("Downloading audio for " + videoId + " via " + clientType.name()
                        + " (" + stream.mimeType + ", " + (stream.bitrate / 1000) + " kbps, size=" + stream.contentLength
                        + (stream.audioTrackId.isEmpty() ? "" : ", audioTrack=" + stream.audioTrackId) + ")");
                downloadToFile(stream, destFile, cancelled);
                return;
            } catch (IOException ex) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    throw ex;
                }
                lastError = ex;
                deleteQuietly(destFile);
                YandexVotLogger.log("Download failed via " + clientType.name() + ": " + ex.getMessage());
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        throw new IOException("No downloadable YouTube audio stream found");
    }

    @Nullable
    private static AudioStreamInfo queryPlayerAudioWithRetry(String videoId, ClientType clientType) {
        AudioStreamInfo info = queryPlayerAudio(videoId, clientType, true);
        if (info != null) {
            return info;
        }
        return queryPlayerAudio(videoId, clientType, false);
    }

    @Nullable
    private static AudioStreamInfo queryPlayerAudio(
            String videoId,
            ClientType clientType,
            boolean checkPcm2Attestation
    ) {
        HttpURLConnection conn = null;
        try {
            String visitorId = VisitorIdRequester.getVisitorId(clientType, null);

            JSONObject client = new JSONObject();
            client.put("deviceMake", clientType.deviceMake);
            client.put("deviceModel", clientType.deviceModel);
            client.put("clientName", clientType.clientName);
            client.put("clientVersion", clientType.clientVersion);
            if (Utils.isNotEmpty(visitorId)) {
                client.put("visitorData", visitorId);
            }
            client.put("osName", clientType.osName);
            client.put("osVersion", clientType.osVersion);
            if (Utils.isNotEmpty(clientType.androidSdkVersion)) {
                client.put("androidSdkVersion", clientType.androidSdkVersion);
            }
            if (Utils.isNotEmpty(clientType.clientPlatform)) {
                client.put("platform", clientType.clientPlatform);
            }
            client.put("hl", "en");
            client.put("gl", "US");

            JSONObject contextObj = new JSONObject();
            contextObj.put("client", client);

            JSONObject payload = new JSONObject();
            payload.put("context", contextObj);
            payload.put("videoId", videoId);
            payload.put("contentCheckOk", true);
            payload.put("racyCheckOk", true);

            String userAgent = clientType.getUserAgent();
            conn = (HttpURLConnection) new URL(PLAYER_ENDPOINT).openConnection();
            activeConnection = conn;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", userAgent);
            conn.setRequestProperty("X-YouTube-Client-Name", String.valueOf(clientType.id));
            conn.setRequestProperty("X-YouTube-Client-Version", clientType.clientVersion);
            conn.setRequestProperty("X-GOOG-API-FORMAT-VERSION", "2");
            if (Utils.isNotEmpty(visitorId)) {
                conn.setRequestProperty("X-Goog-Visitor-Id", visitorId);
            }

            byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }

            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }

            String jsonText;
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                long totalRead = 0L;
                int read;
                while ((read = is.read(buf)) != -1) {
                    totalRead += read;
                    if (totalRead > MAX_PLAYER_RESPONSE_BYTES) {
                        throw new IOException("Player response exceeds "
                                + MAX_PLAYER_RESPONSE_BYTES + " bytes");
                    }
                    out.write(buf, 0, read);
                }
                jsonText = out.toString(StandardCharsets.UTF_8.name());
            }

            JSONObject root = new JSONObject(jsonText);
            JSONObject streamingData = root.optJSONObject("streamingData");
            if (streamingData == null) return null;

            AudioStreamInfo best = pickLightestAudio(streamingData.optJSONArray("adaptiveFormats"), userAgent);
            if (best == null) {
                best = pickLightestAudio(streamingData.optJSONArray("formats"), userAgent);
            }
            if (best == null) return null;

            if (checkPcm2Attestation
                    && clientType.clientName.equals(ClientType.VISIONOS_1_02.clientName)
                    && "yes".equals(Uri.parse(best.url).getQueryParameter("pcm2"))) {
                YandexVotLogger.log("VisitorId in pcm2 A/B test, discarding for " + clientType.name());
                VisitorIdRequester.discardVisitorId(clientType, false);
                return null;
            }

            return best;
        } catch (Throwable ex) {
            YandexVotLogger.log("queryPlayerAudio failed (" + clientType.name() + ")", ex);
            return null;
        } finally {
            if (activeConnection == conn) {
                activeConnection = null;
            }
            if (conn != null) conn.disconnect();
        }
    }

    @Nullable
    private static AudioStreamInfo pickLightestAudio(@Nullable JSONArray formats, String userAgent) {
        if (formats == null) return null;
        AudioStreamInfo best = null;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject fmt = formats.optJSONObject(i);
            if (fmt == null) continue;
            String mime = fmt.optString("mimeType", "");
            if (!mime.startsWith("audio/")) continue;
            String url = fmt.optString("url", "");
            if (url.isEmpty()) continue;
            if (!isAllowedDownloadUrl(url)) {
                YandexVotLogger.log("Skipping audio format with disallowed URL host=" + hostOf(url));
                continue;
            }
            int bitrate = fmt.optInt("bitrate", Integer.MAX_VALUE);
            long contentLength = -1L;
            String clStr = fmt.optString("contentLength", "");
            if (!clStr.isEmpty()) {
                try {
                    contentLength = Long.parseLong(clStr);
                } catch (NumberFormatException ex) {
                    YandexVotLogger.log("Unparsable contentLength in player format, "
                            + "treating size as unknown", ex);
                }
            }
            String audioTrackId = audioTrackIdOf(fmt);
            AudioStreamInfo candidate = new AudioStreamInfo(url, userAgent, mime, bitrate, contentLength,
                    audioTrackId, audioTrackTier(audioTrackId), isDrcStreamUrl(url));
            if (best == null || isPreferredAudioCandidate(
                    candidate.audioTrackTier, candidate.mimeType.startsWith("audio/mp4"), candidate.drc, candidate.bitrate,
                    best.audioTrackTier, best.mimeType.startsWith("audio/mp4"), best.drc, best.bitrate)) {
                best = candidate;
            }
        }
        return best;
    }

    /** The id of the format's audio track ("en.4" for the original), or empty when absent. */
    private static String audioTrackIdOf(JSONObject format) {
        JSONObject audioTrack = format.optJSONObject("audioTrack");
        return audioTrack != null ? audioTrack.optString("id", "") : "";
    }

    /**
     * Preference tier of an audio track id, mirroring the host original-audio
     * rule (see ForceOriginalAudioPatch and CastStreams): the original track id
     * ends with ".4". The player-selected track is not exposed to add-ons, so
     * the source for translation is pinned to the original track here instead
     * of taking whichever dub happens to be the lightest stream.
     * 0 = original, 1 = no track info, 2 = a dubbed track.
     */
    static int audioTrackTier(@Nullable String audioTrackId) {
        if (audioTrackId == null || audioTrackId.isEmpty()) return 1;
        return audioTrackId.endsWith(".4") ? 0 : 2;
    }

    /** True for dynamic-range-compressed streams (xtags "drc=1", possibly URL-encoded). */
    static boolean isDrcStreamUrl(@Nullable String url) {
        return url != null && (url.contains("drc=1") || url.contains("drc%3D1"));
    }

    /**
     * Whether a candidate beats the current best: original track before
     * unknown/dubbed, MP4 container first, non-DRC first, then bitrate.
     * Pure primitives, so the ordering is unit-testable without a player
     * response.
     */
    static boolean isPreferredAudioCandidate(int tierA, boolean mp4A, boolean drcA, int bitrateA,
                                             int tierB, boolean mp4B, boolean drcB, int bitrateB) {
        if (tierA != tierB) return tierA < tierB;
        if (mp4A != mp4B) return mp4A;
        if (drcA != drcB) return !drcA;
        return bitrateA < bitrateB;
    }

    private static void downloadToFile(
            AudioStreamInfo stream,
            File destFile,
            AtomicBoolean cancelled
    ) throws IOException {
        long totalKnown = stream.contentLength;
        long downloaded = 0L;
        long deadlineMs = System.currentTimeMillis() + DOWNLOAD_DEADLINE_MS;

        try (FileOutputStream fos = new FileOutputStream(destFile)) {
            while (true) {
                checkCancelled(cancelled);
                if (System.currentTimeMillis() >= deadlineMs) {
                    throw new IOException("Audio download deadline exceeded");
                }
                if (totalKnown > 0L && downloaded >= totalKnown) {
                    return;
                }

                IOException chunkErr = null;
                boolean finishedAll = false;
                for (int attempt = 0; attempt <= MAX_DOWNLOAD_RETRIES; attempt++) {
                    checkCancelled(cancelled);
                    if (System.currentTimeMillis() >= deadlineMs) {
                        throw new IOException("Audio download deadline exceeded");
                    }
                    long requestedStart = downloaded;
                    long rangeEnd = rangeEndFor(requestedStart, totalKnown, DOWNLOAD_RANGE_BYTES);
                    long expectedChunkBytes = rangeEnd - requestedStart + 1L;
                    ChunkState state = new ChunkState();
                    state.effectiveStart = requestedStart;
                    try {
                        DownloadChunkResult result = downloadRangeHop(
                                stream.url,
                                stream.userAgent,
                                requestedStart,
                                rangeEnd,
                                buildRangeHeader(requestedStart, rangeEnd),
                                fos,
                                cancelled,
                                deadlineMs,
                                totalKnown,
                                state
                        );
                        downloaded = result.restarted
                                ? result.bytesWritten
                                : downloaded + result.bytesWritten;
                        if (downloaded > MAX_DOWNLOAD_BYTES) {
                            throw new IOException("Audio download exceeds maximum size");
                        }
                        if (totalKnown > 0L && downloaded > totalKnown) {
                            throw new IOException("Audio download larger than declared content length");
                        }
                        finishedAll = result.restarted
                                || result.bytesWritten == 0L
                                || (totalKnown > 0L && downloaded >= totalKnown)
                                || (totalKnown <= 0L && result.bytesWritten < expectedChunkBytes);
                        chunkErr = null;
                        break;
                    } catch (IOException ex) {
                        chunkErr = ex;
                        // Roll the file back to the start of this chunk (or to zero
                        // when the server ignored Range and restarted the body), so
                        // a retry can never duplicate partially written bytes.
                        truncateTo(fos, state.effectiveStart);
                        if (state.restarted) {
                            downloaded = 0L;
                        }
                        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                            throw ex;
                        }
                        if (isFatalDownloadError(ex)) {
                            throw ex;
                        }
                        YandexVotLogger.log("Range chunk retry (" + downloaded + "): " + ex.getMessage());
                        if (attempt < MAX_DOWNLOAD_RETRIES) {
                            sleepBeforeRetry(attempt, DOWNLOAD_BACKOFF_BASE_MS, DOWNLOAD_BACKOFF_MAX_MS,
                                    cancelled, deadlineMs);
                        }
                    }
                }
                if (chunkErr != null) {
                    throw new IOException(chunkErr.getMessage() + " (at " + downloaded + " bytes)", chunkErr);
                }
                if (finishedAll) {
                    return;
                }
            }
        }
    }

    /**
     * Downloads a single Range (following redirects). A 206 response is validated
     * against its Content-Range header; a 200 response means the server ignored
     * Range, so the file is truncated and the full body is streamed instead.
     */
    private static DownloadChunkResult downloadRangeHop(
            String fileUrl,
            String userAgent,
            long requestedStart,
            long rangeEnd,
            String rangeHeader,
            FileOutputStream fos,
            AtomicBoolean cancelled,
            long deadlineMs,
            long totalKnown,
            ChunkState state
    ) throws IOException {
        String currentUrl = fileUrl;
        for (int hop = 0; hop < 5; hop++) {
            checkCancelled(cancelled);
            if (!isAllowedDownloadUrl(currentUrl)) {
                throw new IOException("Disallowed audio download URL");
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                activeConnection = conn;
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setRequestProperty("Range", rangeHeader);

                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        throw new IOException("Redirect without Location header");
                    }
                    currentUrl = new URL(new URL(currentUrl), location).toString();
                    continue;
                }

                if (code == HttpURLConnection.HTTP_OK) {
                    // Server ignored Range and returns the full body: restart the
                    // file from zero instead of appending a duplicate prefix.
                    long declaredLength = conn.getContentLengthLong();
                    if (totalKnown > 0L && declaredLength >= 0L && declaredLength != totalKnown) {
                        throw new IOException("Content-Length mismatch for full download");
                    }
                    state.restarted = true;
                    state.effectiveStart = 0L;
                    fos.getChannel().truncate(0L);
                    fos.getChannel().position(0L);
                    long written = streamBody(conn, fos, cancelled, deadlineMs, 0L);
                    if (totalKnown > 0L && written != totalKnown) {
                        throw new IOException("Full download size mismatch");
                    }
                    DownloadChunkResult result = new DownloadChunkResult();
                    result.bytesWritten = written;
                    result.restarted = true;
                    return result;
                }

                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("Audio download HTTP " + code);
                }

                long[] contentRange = parseContentRange(conn.getHeaderField("Content-Range"));
                if (contentRange == null) {
                    throw new IOException("Invalid or missing Content-Range header");
                }
                if (contentRange[0] != requestedStart
                        || contentRange[1] < requestedStart
                        || contentRange[1] > rangeEnd
                        || (contentRange[2] >= 0L && totalKnown > 0L && contentRange[2] != totalKnown)) {
                    throw new IOException("Content-Range mismatch");
                }
                long expectedChunkBytes = contentRange[1] - contentRange[0] + 1L;
                fos.getChannel().position(requestedStart);
                long written = streamBody(conn, fos, cancelled, deadlineMs, requestedStart);
                if (written != expectedChunkBytes) {
                    throw new IOException("Short Content-Range body");
                }
                DownloadChunkResult result = new DownloadChunkResult();
                result.bytesWritten = written;
                result.restarted = false;
                return result;
            } finally {
                if (activeConnection == conn) {
                    activeConnection = null;
                }
                if (conn != null) conn.disconnect();
            }
        }
        throw new IOException("Too many redirects downloading audio");
    }

    private static long streamBody(
            HttpURLConnection conn,
            FileOutputStream fos,
            AtomicBoolean cancelled,
            long deadlineMs,
            long baseOffset
    ) throws IOException {
        long written = 0L;
        try (InputStream is = conn.getInputStream()) {
            byte[] buf = new byte[16 * 1024];
            int read;
            while ((read = is.read(buf)) != -1) {
                checkCancelled(cancelled);
                if (System.currentTimeMillis() >= deadlineMs) {
                    throw new IOException("Audio download deadline exceeded");
                }
                fos.write(buf, 0, read);
                written += read;
                if (baseOffset + written > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("Audio download exceeds maximum size");
                }
            }
        }
        return written;
    }

    private static void truncateTo(FileOutputStream fos, long length) throws IOException {
        fos.getChannel().truncate(length);
        fos.getChannel().position(length);
    }

    private static boolean isFatalDownloadError(IOException ex) {
        String msg = ex.getMessage();
        if (msg == null) return false;
        return msg.contains("HTTP 403")
                || msg.contains("HTTP 404")
                || msg.contains("HTTP 410")
                || msg.contains("exceeds maximum")
                || msg.contains("deadline exceeded")
                || msg.contains("Disallowed");
    }

    /** Parses {@code bytes <start>-<end>/<total>} (total -1 for {@code *}); null when invalid. */
    @Nullable
    static long[] parseContentRange(@Nullable String header) {
        if (header == null) return null;
        String trimmed = header.trim();
        if (!trimmed.startsWith("bytes ")) return null;
        String rest = trimmed.substring("bytes ".length()).trim();
        int slashIndex = rest.indexOf('/');
        if (slashIndex < 0) return null;
        String rangePart = rest.substring(0, slashIndex).trim();
        String totalPart = rest.substring(slashIndex + 1).trim();
        int dashIndex = rangePart.indexOf('-');
        if (dashIndex < 0) return null;
        try {
            long start = Long.parseLong(rangePart.substring(0, dashIndex).trim());
            long end = Long.parseLong(rangePart.substring(dashIndex + 1).trim());
            long total = "*".equals(totalPart) ? -1L : Long.parseLong(totalPart);
            if (start < 0L || end < start || (total >= 0L && end >= total)) return null;
            return new long[]{start, end, total};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String buildRangeHeader(long start, long endInclusive) {
        return "bytes=" + start + "-" + endInclusive;
    }

    static long rangeEndFor(long downloaded, long totalKnown, long chunkBytes) {
        long end = downloaded + chunkBytes - 1L;
        if (totalKnown > 0L) {
            end = Math.min(end, totalKnown - 1L);
        }
        return end;
    }

    static long backoffMs(int attempt, long baseMs, long maxMs) {
        int shift = Math.min(Math.max(attempt, 0), 30);
        long backoff = baseMs << shift;
        if (backoff < 0L) backoff = Long.MAX_VALUE;
        return Math.min(maxMs, backoff);
    }

    private static void sleepBeforeRetry(
            int attempt,
            long baseMs,
            long maxMs,
            AtomicBoolean cancelled,
            long deadlineMs
    ) throws IOException {
        checkCancelled(cancelled);
        long remainingMs = deadlineMs - System.currentTimeMillis();
        if (remainingMs <= 0L) {
            throw new IOException("Audio download deadline exceeded");
        }
        sleepQuietlyInterrupted(Math.min(backoffMs(attempt, baseMs, maxMs), remainingMs), cancelled);
    }

    private static void sleepBeforeRetry(
            int attempt,
            long baseMs,
            long maxMs,
            AtomicBoolean cancelled
    ) throws IOException {
        checkCancelled(cancelled);
        sleepQuietlyInterrupted(backoffMs(attempt, baseMs, maxMs), cancelled);
    }

    private static void sleepQuietlyInterrupted(long sleepMs, AtomicBoolean cancelled) throws IOException {
        try {
            Thread.sleep(sleepMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Cancelled");
        }
        checkCancelled(cancelled);
    }

    /**
     * Dynamic download URLs come from player responses and redirects: only HTTPS
     * URLs on googlevideo CDN hosts are followed (media streams for this feature
     * are served from there; no other Google suffix is trusted).
     */
    static boolean isAllowedDownloadUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            URI uri = new URI(url);
            if (uri.getUserInfo() != null) return false;
            String scheme = uri.getScheme();
            if (scheme == null || !scheme.equalsIgnoreCase("https")) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            // Media URLs come from player responses (googlevideo CDN hosts);
            // the player endpoint itself is a fixed constant, not media, so no
            // broad .googleapis.com/.google.com suffix is followed here.
            String lowerHost = host.toLowerCase(Locale.ROOT);
            return lowerHost.equals("googlevideo.com")
                    || lowerHost.endsWith(".googlevideo.com");
        } catch (Exception ex) {
            YandexVotLogger.log("Rejected malformed audio download URL", ex);
            return false;
        }
    }

    private static String hostOf(String url) {
        try {
            String host = new URI(url).getHost();
            return host != null ? host : "<unknown>";
        } catch (Exception ex) {
            YandexVotLogger.log("Could not parse host of skipped media URL", ex);
            return "<unknown>";
        }
    }

    /** Deletes stale Yandex VOT temp files left behind by crashed/cancelled uploads. */
    static int sweepStaleTempFiles(@Nullable File dir, long nowMs, long maxAgeMs) {
        if (dir == null) return 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int deleted = 0;
        for (File file : files) {
            if (file == null || !file.isFile()) continue;
            String name = file.getName();
            boolean isTemp = name.startsWith("yandex_vot_src_") || name.startsWith("yandex_vot_wav_");
            if (isTemp && nowMs - file.lastModified() > maxAgeMs) {
                //noinspection ResultOfMethodCallIgnored
                if (file.delete()) {
                    deleted++;
                }
            }
        }
        return deleted;
    }

    static boolean shouldShowUploadProgress(int partIndex, int totalParts) {
        return partIndex == 0 || partIndex == totalParts - 1 || (partIndex + 1) % 5 == 0;
    }


    private static void transcodeToWav16kMono(
            File srcFile,
            File wavFile,
            AtomicBoolean cancelled
    ) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        BufferedOutputStream bos = null;

        try {
            extractor.setDataSource(srcFile.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    inputFormat = fmt;
                    break;
                }
            }
            if (trackIndex < 0 || inputFormat == null) {
                throw new IOException("No audio track in downloaded file");
            }
            extractor.selectTrack(trackIndex);

            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null) {
                throw new IOException("Missing audio MIME type");
            }
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : 0L;
            int sampleRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44_100;
            int channelCount = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
            if (inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING);
            }

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            bos = new BufferedOutputStream(new FileOutputStream(wavFile, false), 65_536);
            // Reserve 44 bytes for RIFF/WAVE header.
            bos.write(new byte[44]);

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            boolean outputFormatLogged = false;
            long eosStallSinceMs = -1L;
            int nextProgressPct = 25;
            long totalDataBytes = 0L;
            long lastProgressMs = System.currentTimeMillis();

            // Continuous linear resampler state across decoder buffers.
            double step = (double) sampleRate / TARGET_SAMPLE_RATE;
            double srcPos = 0.0;
            short prevSample = 0;
            boolean hasPrevSample = false;

            byte[] outChunk = new byte[65_536];
            int outChunkPos = 0;

            while (!outputDone) {
                checkCancelled(cancelled);
                boolean madeProgress = false;

                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US);
                    if (inIndex >= 0) {
                        madeProgress = true;
                        ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                codec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    madeProgress = true;
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        step = (double) sampleRate / TARGET_SAMPLE_RATE;
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    outputFormatLogged = true;
                    YandexVotLogger.log("Decoder output format: rate=" + sampleRate
                            + ", channels=" + channelCount + ", pcmEncoding=" + pcmEncoding);
                } else if (outIndex >= 0) {
                    madeProgress = true;
                    if (!outputFormatLogged) {
                        outputFormatLogged = true;
                        try {
                            MediaFormat outFmt = codec.getOutputFormat();
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                                step = (double) sampleRate / TARGET_SAMPLE_RATE;
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                            }
                        } catch (IllegalStateException ex) {
                            YandexVotLogger.log("Decoder output format not ready yet, "
                                    + "keeping input format", ex);
                        }
                        YandexVotLogger.log("Decoder output format: rate=" + sampleRate
                                + ", channels=" + channelCount + ", pcmEncoding=" + pcmEncoding);
                    }
                    ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset);
                        outBuf.limit(bufferInfo.offset + bufferInfo.size);
                        outBuf.order(ByteOrder.LITTLE_ENDIAN);

                        boolean isFloat = (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT);
                        int bytesPerSample = isFloat ? 4 : 2;
                        int ch = Math.max(1, channelCount);
                        int frames = bufferInfo.size / (bytesPerSample * ch);

                        if (frames > 0) {
                            short[] mono = new short[frames];
                            if (isFloat) {
                                for (int f = 0; f < frames; f++) {
                                    float sum = 0.0f;
                                    for (int c = 0; c < ch; c++) {
                                        sum += outBuf.getFloat();
                                    }
                                    float avg = Math.max(-1.0f, Math.min(1.0f, sum / ch));
                                    mono[f] = (short) Math.round(avg * 32767.0f);
                                }
                            } else if (ch == 1) {
                                for (int f = 0; f < frames; f++) {
                                    mono[f] = outBuf.getShort();
                                }
                            } else {
                                for (int f = 0; f < frames; f++) {
                                    int sum = 0;
                                    for (int c = 0; c < ch; c++) {
                                        sum += outBuf.getShort();
                                    }
                                    mono[f] = (short) (sum / ch);
                                }
                            }

                            if (sampleRate == TARGET_SAMPLE_RATE) {
                                for (int f = 0; f < frames; f++) {
                                    short s = mono[f];
                                    outChunk[outChunkPos++] = (byte) (s & 0xFF);
                                    outChunk[outChunkPos++] = (byte) ((s >>> 8) & 0xFF);
                                    if (outChunkPos == outChunk.length) {
                                        bos.write(outChunk, 0, outChunkPos);
                                        totalDataBytes += outChunkPos;
                                        outChunkPos = 0;
                                    }
                                }
                            } else {
                                // Gentle 3-tap low-pass filter before downsampling to avoid aliasing speech.
                                if (sampleRate > TARGET_SAMPLE_RATE * 1.5 && frames >= 3) {
                                    short p = hasPrevSample ? prevSample : mono[0];
                                    for (int f = 0; f < frames - 1; f++) {
                                        short cur = mono[f];
                                        short nxt = mono[f + 1];
                                        mono[f] = (short) ((p + (cur << 1) + nxt) >> 2);
                                        p = cur;
                                    }
                                }
                                while (srcPos < frames - 1) {
                                    int idx0 = (int) Math.floor(srcPos);
                                    double frac = srcPos - idx0;
                                    short s0;
                                    short s1;
                                    if (idx0 < 0) {
                                        s0 = hasPrevSample ? prevSample : mono[0];
                                        s1 = mono[0];
                                    } else {
                                        s0 = mono[idx0];
                                        s1 = mono[idx0 + 1];
                                    }
                                    short outSample = (short) Math.round(s0 + (s1 - s0) * frac);
                                    outChunk[outChunkPos++] = (byte) (outSample & 0xFF);
                                    outChunk[outChunkPos++] = (byte) ((outSample >>> 8) & 0xFF);
                                    if (outChunkPos == outChunk.length) {
                                        bos.write(outChunk, 0, outChunkPos);
                                        totalDataBytes += outChunkPos;
                                        outChunkPos = 0;
                                    }
                                    srcPos += step;
                                }
                                srcPos -= frames;
                                prevSample = mono[frames - 1];
                                hasPrevSample = true;
                            }
                        }
                    }

                    if (durationUs > 0L && bufferInfo.presentationTimeUs > 0L && nextProgressPct <= 75) {
                        int pct = (int) ((bufferInfo.presentationTimeUs * 100L) / durationUs);
                        if (pct >= nextProgressPct) {
                            YandexVotLogger.log("Decoding progress: " + nextProgressPct + "% (" + totalDataBytes + " bytes)");
                            nextProgressPct += 25;
                        }
                    }

                    codec.releaseOutputBuffer(outIndex, false);
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }

                if (madeProgress) {
                    eosStallSinceMs = -1L;
                    lastProgressMs = System.currentTimeMillis();
                } else {
                    if (System.currentTimeMillis() - lastProgressMs > STALL_TIMEOUT_MS) {
                        throw new IOException("Transcode stalled: no decoder progress");
                    }
                    if (inputDone && outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // EOS grace is a wall-clock budget, not an iteration
                        // count: dequeue cadence varies with device load.
                        long eosNowMs = System.currentTimeMillis();
                        if (eosStallSinceMs < 0L) {
                            eosStallSinceMs = eosNowMs;
                        } else if (eosNowMs - eosStallSinceMs > DECODER_EOS_TIMEOUT_MS) {
                            YandexVotLogger.log("Decoder EOS timeout ("
                                    + DECODER_EOS_TIMEOUT_MS + "ms wall clock), finishing WAV");
                            outputDone = true;
                        }
                    }
                }
            }

            if (outChunkPos > 0) {
                bos.write(outChunk, 0, outChunkPos);
                totalDataBytes += outChunkPos;
            }
            bos.flush();
            bos.close();
            bos = null;

            if (totalDataBytes <= 0L) {
                throw new IOException("Decoded PCM audio is empty");
            }

            try (RandomAccessFile raf = new RandomAccessFile(wavFile, "rw")) {
                writeWavHeader(raf, totalDataBytes, TARGET_SAMPLE_RATE);
            }
        } finally {
            // Cleanup only below: close/stop/release failures must never mask
            // the transcode result, so they are deliberately not logged.
            if (bos != null) {
                try {
                    bos.close();
                } catch (IOException ignored) {}
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {}
                try {
                    codec.release();
                } catch (Throwable ignored) {}
            }
            try {
                extractor.release();
            } catch (Throwable ignored) {}
        }
    }

    private static void writeWavHeader(RandomAccessFile raf, long dataLen, int sampleRate) throws IOException {
        byte[] header = new byte[44];
        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
        bb.putInt(4, (int) Math.min(0xFFFFFFFFL, 36L + dataLen));
        header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
        header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
        bb.putInt(16, 16); // fmt chunk size
        bb.putShort(20, (short) 1); // PCM
        bb.putShort(22, (short) 1); // mono
        bb.putInt(24, sampleRate);
        bb.putInt(28, sampleRate * 2); // byte rate
        bb.putShort(32, (short) 2); // block align
        bb.putShort(34, (short) 16); // bits per sample
        header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
        bb.putInt(40, (int) Math.min(0xFFFFFFFFL, dataLen));

        raf.seek(0L);
        raf.write(header);
    }

    private static void uploadWavInParts(
            File wavFile,
            String videoUrl,
            String translationId,
            SessionProvider sessionProvider,
            AtomicBoolean cancelled
    ) throws IOException {
        long totalBytes = wavFile.length();
        if (totalBytes <= 0L) {
            throw new IOException("WAV file is empty");
        }
        int totalParts = Math.max(1, (int) ((totalBytes + UPLOAD_MIN_PART_BYTES - 1L) / UPLOAD_MIN_PART_BYTES));
        String fileId = "random-nvt-" + UUID.randomUUID();
        YandexVotLogger.log("Uploading WAV in " + totalParts + " part(s), total=" + totalBytes + " bytes");

        try (RandomAccessFile raf = new RandomAccessFile(wavFile, "r")) {
            for (int i = 0; i < totalParts; i++) {
                checkCancelled(cancelled);
                if (shouldShowUploadProgress(i, totalParts)) {
                    showStepToast(cancelled, str("morphe_yandex_vot_step_upload", i + 1, totalParts));
                }
                uploadSinglePart(raf, i, totalParts, totalBytes, fileId, videoUrl, translationId, sessionProvider, cancelled);
            }
        }
    }

    private static void uploadSinglePart(
            RandomAccessFile raf,
            int partIndex,
            int totalParts,
            long totalBytes,
            String fileId,
            String videoUrl,
            String translationId,
            SessionProvider sessionProvider,
            AtomicBoolean cancelled
    ) throws IOException {
        boolean isLast = (partIndex == totalParts - 1);
        long offset = (long) partIndex * UPLOAD_MIN_PART_BYTES;
        long partLenLong = Math.min(UPLOAD_MIN_PART_BYTES, totalBytes - offset);
        int partLen = (int) partLenLong;

        // The whole request (nested chunk -> partialInfo -> req) is written
        // straight to the signing/connection streams: headers first (lengths
        // are derivable from partLenLong, see uploadRequestLen), then the WAV
        // part in bounded chunks. No intermediate toByteArray copies of the
        // 5 MB part are materialized (peak was 16-21 MB with three copies).
        YandexProto.BodyWriter writer = uploadBodyWriter(raf, offset, partLenLong,
                partIndex, totalParts, isLast, fileId, videoUrl, translationId, cancelled);
        long requestLen = uploadRequestLen(partIndex, totalParts, isLast,
                fileId, videoUrl, translationId, partLenLong);

        IOException lastErr = null;
        for (int attempt = 0; attempt < MAX_UPLOAD_RETRIES; attempt++) {
            checkCancelled(cancelled);
            try {
                YandexVotClient.Session session = sessionProvider.getSession();
                byte[] replyBytes = sessionProvider.putProtobufStreaming(
                        PATH_AUDIO_UPLOAD, requestLen, writer, session);
                YandexVotLogger.log("Chunk " + (partIndex + 1) + "/" + totalParts
                        + " uploaded (HTTP 200, " + partLen + " bytes, reply=" + replyBytes.length + " bytes)");
                if (isLast && replyBytes.length > 0) {
                    YandexProto.DecodedMessage reply = YandexProto.decode(replyBytes);
                    if (reply.hasField(2)) {
                        throw new IncompleteUploadException(
                                str("morphe_yandex_vot_error_incomplete_upload"));
                    }
                }
                return;
            } catch (IncompleteUploadException ex) {
                throw ex;
            } catch (IOException ex) {
                lastErr = ex;
                YandexVotLogger.log("Upload part " + (partIndex + 1) + "/" + totalParts
                        + " attempt " + (attempt + 1) + " failed: " + ex.getMessage());
                String msg = ex.getMessage();
                if (msg != null && (msg.contains("HTTP 400") || msg.contains("HTTP 401"))) {
                    throw ex;
                }
                if (attempt < MAX_UPLOAD_RETRIES - 1) {
                    sleepBeforeRetry(attempt, UPLOAD_BACKOFF_BASE_MS, UPLOAD_BACKOFF_MAX_MS, cancelled);
                }
            }
        }
        throw lastErr;
    }


    /**
     * Builds the repeatable streaming body for one upload part:
     * req{1=translationId, 2=videoUrl, 4=partialInfo{1=chunk{2=WAV part},
     * 2=totalParts (last only), 3=fileId, 4=1}}. Each invocation seeks the WAV
     * file back to the part offset, so retries and the client's sign-then-send
     * double pass re-read the identical bytes.
     */
    static YandexProto.BodyWriter uploadBodyWriter(
            RandomAccessFile raf,
            long offset,
            long partLenLong,
            int partIndex,
            int totalParts,
            boolean isLast,
            String fileId,
            String videoUrl,
            String translationId,
            AtomicBoolean cancelled
    ) {
        long chunkLen = uploadChunkLen(partIndex, partLenLong);
        long partialLen = uploadPartialInfoLen(partIndex, totalParts, isLast, fileId, partLenLong);
        return out -> {
            synchronized (raf) {
                YandexProto.writeStringField(out, 1, translationId);
                YandexProto.writeStringField(out, 2, videoUrl);
                YandexProto.writeBytesFieldHeader(out, 4, partialLen);
                YandexProto.writeBytesFieldHeader(out, 1, chunkLen);
                if (partIndex > 0) {
                    YandexProto.writeVarintField(out, 1, partIndex);
                }
                YandexProto.writeBytesFieldHeader(out, 2, partLenLong);
                raf.seek(offset);
                long remaining = partLenLong;
                byte[] streamBuffer = new byte[UPLOAD_STREAM_BUFFER_BYTES];
                while (remaining > 0L) {
                    checkCancelled(cancelled);
                    int read = raf.read(streamBuffer, 0,
                            (int) Math.min(streamBuffer.length, remaining));
                    if (read < 0) {
                        throw new IOException("Unexpected end of WAV file during upload");
                    }
                    out.write(streamBuffer, 0, read);
                    remaining -= read;
                }
                if (isLast) {
                    YandexProto.writeVarintField(out, 2, totalParts);
                }
                YandexProto.writeStringField(out, 3, fileId);
                YandexProto.writeVarintField(out, 4, 1L);
            }
        };
    }

    /** Length of the audioChunk message for one part (pure arithmetic). */
    static long uploadChunkLen(int partIndex, long partLenLong) {
        long len = 0L;
        if (partIndex > 0) {
            len += tagSize(1, 0) + YandexProto.varintSize(partIndex);
        }
        len += tagSize(2, 2) + YandexProto.varintSize(partLenLong) + partLenLong;
        return len;
    }

    /** Length of the partialInfo message wrapping one chunk (pure arithmetic). */
    static long uploadPartialInfoLen(int partIndex, int totalParts, boolean isLast,
                                     String fileId, long partLenLong) {
        long len = tagSize(1, 2)
                + YandexProto.varintSize(uploadChunkLen(partIndex, partLenLong))
                + uploadChunkLen(partIndex, partLenLong);
        if (isLast) {
            len += tagSize(2, 0) + YandexProto.varintSize(totalParts);
        }
        len += stringFieldLen(3, fileId);
        len += tagSize(4, 0) + YandexProto.varintSize(1L);
        return len;
    }

    /** Total length of the upload request body, i.e. the Content-Length to send. */
    static long uploadRequestLen(int partIndex, int totalParts, boolean isLast,
                                 String fileId, String videoUrl, String translationId,
                                 long partLenLong) {
        long partialLen = uploadPartialInfoLen(partIndex, totalParts, isLast, fileId, partLenLong);
        return stringFieldLen(1, translationId)
                + stringFieldLen(2, videoUrl)
                + tagSize(4, 2)
                + YandexProto.varintSize(partialLen)
                + partialLen;
    }

    private static int tagSize(int fieldNumber, int wireType) {
        return YandexProto.varintSize(((long) fieldNumber << 3) | wireType);
    }

    private static long stringFieldLen(int fieldNumber, String value) {
        int utf8Len = value.getBytes(StandardCharsets.UTF_8).length;
        return (long) tagSize(fieldNumber, 2) + YandexProto.varintSize(utf8Len) + utf8Len;
    }

    private static void showStepToast(AtomicBoolean cancelled, String message) {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) return;
        Utils.runOnMainThread(() -> {
            if (!cancelled.get()) {
                Utils.showToastShort(message);
            }
        });
    }

    private static void checkCancelled(AtomicBoolean cancelled) throws IOException {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            throw new IOException("Cancelled");
        }
    }

    private static void deleteQuietly(@Nullable File file) {
        // Cleanup only: temp-file deletion at the end of an upload must never
        // mask the upload result.
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }
}
