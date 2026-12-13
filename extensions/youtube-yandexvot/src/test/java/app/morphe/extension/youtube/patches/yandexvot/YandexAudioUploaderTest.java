/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

public class YandexAudioUploaderTest {

    @Test
    public void parseContentRangeValid() {
        assertArrayEquals(new long[]{0L, 2097151L, 5000000L},
                YandexAudioUploader.parseContentRange("bytes 0-2097151/5000000"));
        assertArrayEquals(new long[]{2097152L, 4194303L, -1L},
                YandexAudioUploader.parseContentRange("bytes 2097152-4194303/*"));
    }

    @Test
    public void parseContentRangeInvalid() {
        assertNull(YandexAudioUploader.parseContentRange(null));
        assertNull(YandexAudioUploader.parseContentRange(""));
        assertNull(YandexAudioUploader.parseContentRange("items 0-1/2"));
        assertNull(YandexAudioUploader.parseContentRange("bytes 5-2/10"));
        assertNull(YandexAudioUploader.parseContentRange("bytes 0-10/10"));
        assertNull(YandexAudioUploader.parseContentRange("bytes abc-def/10"));
    }

    @Test
    public void rangeHelpers() {
        assertEquals("bytes=100-199", YandexAudioUploader.buildRangeHeader(100L, 199L));
        assertEquals(2097151L, YandexAudioUploader.rangeEndFor(0L, 5000000L, 2097152L));
        assertEquals(4999999L, YandexAudioUploader.rangeEndFor(4000000L, 5000000L, 2097152L));
        assertEquals(9999999L, YandexAudioUploader.rangeEndFor(8000000L, -1L, 2000000L));
    }

    @Test
    public void backoffGrowsAndCaps() {
        assertEquals(500L, YandexAudioUploader.backoffMs(0, 500L, 8000L));
        assertEquals(1000L, YandexAudioUploader.backoffMs(1, 500L, 8000L));
        assertEquals(2000L, YandexAudioUploader.backoffMs(2, 500L, 8000L));
        assertEquals(8000L, YandexAudioUploader.backoffMs(10, 500L, 8000L));
        assertEquals(500L, YandexAudioUploader.backoffMs(-3, 500L, 8000L));
    }

    @Test
    public void uploadProgressToastNotOnEveryPart() {
        assertTrue(YandexAudioUploader.shouldShowUploadProgress(0, 12));
        assertFalse(YandexAudioUploader.shouldShowUploadProgress(1, 12));
        assertFalse(YandexAudioUploader.shouldShowUploadProgress(3, 12));
        assertTrue(YandexAudioUploader.shouldShowUploadProgress(4, 12));
        assertTrue(YandexAudioUploader.shouldShowUploadProgress(11, 12));
        assertTrue(YandexAudioUploader.shouldShowUploadProgress(0, 1));
    }

    @Test
    public void allowedDownloadUrls() {
        assertTrue(YandexAudioUploader.isAllowedDownloadUrl(
                "https://rr1---sn-x.googlevideo.com/videoplayback?expire=1"));
        assertTrue(YandexAudioUploader.isAllowedDownloadUrl(
                "https://googlevideo.com/videoplayback"));
        // Media allowlist narrowed to googlevideo hosts: the broad
        // .googleapis.com/.google.com suffixes (and ytimg) are no longer
        // followed for media; the player endpoint is a fixed constant and is
        // never gated through this allowlist.
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl(
                "https://www.youtubei.googleapis.com/youtubei/v1/player"));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl(
                "https://storage.googleapis.com/videoplayback"));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl(
                "https://i.ytimg.com/vi/x/hqdefault.jpg"));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl(
                "http://rr1---sn-x.googlevideo.com/videoplayback"));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl("https://evil.example.com/file"));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl("https://user@rr1.googlevideo.com/x"));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl(null));
        assertFalse(YandexAudioUploader.isAllowedDownloadUrl(""));
    }

    @Test
    public void audioTrackTierPrefersOriginalSuffix() {
        // Original track ids end with ".4" (host ForceOriginalAudioPatch rule).
        assertEquals(0, YandexAudioUploader.audioTrackTier("en.4"));
        assertEquals(0, YandexAudioUploader.audioTrackTier("en-US.4"));
        assertEquals(2, YandexAudioUploader.audioTrackTier("ru.3"));
        assertEquals(2, YandexAudioUploader.audioTrackTier("de.10"));
        // No track info (single-track responses): middle tier, unchanged behavior.
        assertEquals(1, YandexAudioUploader.audioTrackTier(""));
        assertEquals(1, YandexAudioUploader.audioTrackTier(null));
    }

    @Test
    public void drcStreamUrlDetection() {
        assertTrue(YandexAudioUploader.isDrcStreamUrl(
                "https://rr1.googlevideo.com/videoplayback?xtags=drc=1&foo=bar"));
        assertTrue(YandexAudioUploader.isDrcStreamUrl(
                "https://rr1.googlevideo.com/videoplayback?xtags=drc%3D1%3Afoo"));
        assertFalse(YandexAudioUploader.isDrcStreamUrl(
                "https://rr1.googlevideo.com/videoplayback?xtags=lang%3Den"));
        assertFalse(YandexAudioUploader.isDrcStreamUrl(null));
        assertFalse(YandexAudioUploader.isDrcStreamUrl(""));
    }

    @Test
    public void audioCandidatePreferenceOrdering() {
        // Original track (tier 0) beats a dubbed MP4 (tier 2) at any bitrate.
        assertTrue(YandexAudioUploader.isPreferredAudioCandidate(
                0, false, false, 200, 2, true, false, 50));
        // Unknown tier (1, single-track responses) beats dubbed (2).
        assertTrue(YandexAudioUploader.isPreferredAudioCandidate(
                1, false, false, 200, 2, true, false, 50));
        // Same tier: MP4 container wins over other containers.
        assertTrue(YandexAudioUploader.isPreferredAudioCandidate(
                1, true, false, 200, 1, false, false, 50));
        // Same tier/container: non-DRC wins even at a higher bitrate.
        assertTrue(YandexAudioUploader.isPreferredAudioCandidate(
                1, true, false, 200, 1, true, true, 50));
        // Otherwise the lighter stream wins; equal candidates are not preferred.
        assertTrue(YandexAudioUploader.isPreferredAudioCandidate(
                1, true, false, 50, 1, true, false, 200));
        assertFalse(YandexAudioUploader.isPreferredAudioCandidate(
                1, true, false, 50, 1, true, false, 50));
        assertFalse(YandexAudioUploader.isPreferredAudioCandidate(
                2, true, false, 50, 0, false, false, 200));
    }

    @Test
    public void sweepStaleTempFiles() throws Exception {
        File dir = Files.createTempDirectory("yandexvot-sweep").toFile();
        try {
            long now = System.currentTimeMillis();
            File staleSrc = writeFile(dir, "yandex_vot_src_old.tmp", now - 48L * 3600L * 1000L);
            File freshWav = writeFile(dir, "yandex_vot_wav_new.wav", now);
            File other = writeFile(dir, "unrelated.txt", now - 48L * 3600L * 1000L);

            int deleted = YandexAudioUploader.sweepStaleTempFiles(dir, now, 24L * 3600L * 1000L);
            assertEquals(1, deleted);
            assertFalse(staleSrc.exists());
            assertTrue(freshWav.exists());
            assertTrue(other.exists());
        } finally {
            File[] remaining = dir.listFiles();
            if (remaining != null) {
                for (File file : remaining) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    @Test
    public void sanitizeVideoIdForFileName() {
        assertEquals("abcDEF123_-", YandexAudioUploader.sanitizeVideoIdForFile("abcDEF123_-"));
        assertEquals("a_b_c_d", YandexAudioUploader.sanitizeVideoIdForFile("a/b.c d"));
        assertEquals("______", YandexAudioUploader.sanitizeVideoIdForFile("../../"));
        assertEquals("", YandexAudioUploader.sanitizeVideoIdForFile(null));
        assertEquals("", YandexAudioUploader.sanitizeVideoIdForFile(""));
    }

    @Test
    public void streamedUploadBodyMatchesDeclaredLengthAndContent() throws Exception {
        // Regression for the no-copies streaming upload: the declared request
        // length (Content-Length for the connection) must equal the bytes the
        // BodyWriter actually emits, and the nested protobuf must carry the
        // exact WAV part bytes.
        File dir = Files.createTempDirectory("yandexvot-upload").toFile();
        File wav = new File(dir, "part.wav");
        byte[] wavBytes = new byte[10_000];
        for (int i = 0; i < wavBytes.length; i++) {
            wavBytes[i] = (byte) (i * 31);
        }
        Files.write(wav.toPath(), wavBytes);
        try (RandomAccessFile raf = new RandomAccessFile(wav, "r")) {
            int partIndex = 1;
            int totalParts = 3;
            boolean isLast = false;
            long offset = 2_500L;
            long partLen = 4_000L;
            YandexProto.BodyWriter writer = YandexAudioUploader.uploadBodyWriter(
                    raf, offset, partLen, partIndex, totalParts, isLast,
                    "random-nvt-test-id", "https://www.youtube.com/watch?v=abc",
                    "tid-123", new AtomicBoolean(false));

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writer.writeTo(out);
            long declared = YandexAudioUploader.uploadRequestLen(partIndex, totalParts, isLast,
                    "random-nvt-test-id", "https://www.youtube.com/watch?v=abc",
                    "tid-123", partLen);
            assertEquals(declared, (long) out.size());

            // Repeatable (sign-then-send / retry): a second pass is identical.
            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            writer.writeTo(out2);
            assertArrayEquals(out.toByteArray(), out2.toByteArray());

            YandexProto.DecodedMessage req = YandexProto.decode(out.toByteArray());
            assertEquals("tid-123", req.getString(1));
            YandexProto.DecodedMessage partial = YandexProto.decode(req.getBytes(4));
            YandexProto.DecodedMessage chunk = YandexProto.decode(partial.getBytes(1));
            assertEquals(1L, chunk.getLong(1, -1L));
            byte[] expectedPart = Arrays.copyOfRange(wavBytes, (int) offset, (int) (offset + partLen));
            assertArrayEquals(expectedPart, chunk.getBytes(2));
            assertEquals("random-nvt-test-id", partial.getString(3));
            assertEquals(1L, partial.getLong(4, -1L));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            wav.delete();
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    @Test
    public void streamedUploadBodyLastPartCarriesTotalParts() throws Exception {
        File dir = Files.createTempDirectory("yandexvot-upload-last").toFile();
        File wav = new File(dir, "last.wav");
        byte[] wavBytes = "0123456789".getBytes(StandardCharsets.UTF_8);
        Files.write(wav.toPath(), wavBytes);
        try (RandomAccessFile raf = new RandomAccessFile(wav, "r")) {
            YandexProto.BodyWriter writer = YandexAudioUploader.uploadBodyWriter(
                    raf, 0L, wavBytes.length, 2, 3, true,
                    "file-1", "https://www.youtube.com/watch?v=x", "tid-9",
                    new AtomicBoolean(false));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writer.writeTo(out);
            assertEquals(YandexAudioUploader.uploadRequestLen(2, 3, true,
                            "file-1", "https://www.youtube.com/watch?v=x", "tid-9", wavBytes.length),
                    (long) out.size());
            YandexProto.DecodedMessage partial = YandexProto.decode(
                    YandexProto.decode(out.toByteArray()).getBytes(4));
            assertEquals(3L, partial.getLong(2, -1L));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            wav.delete();
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    private static File writeFile(File dir, String name, long lastModified) throws Exception {
        File file = new File(dir, name);
        try (FileWriter writer = new FileWriter(file)) {
            writer.write("x");
        }
        assertTrue(file.setLastModified(lastModified));
        return file;
    }
}
