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

import java.io.File;
import java.nio.file.Files;

public class YandexDubCacheTest {

    private static File writeSized(File dir, String name, int bytes) throws Exception {
        File file = new File(dir, name);
        Files.write(file.toPath(), new byte[bytes]);
        return file;
    }

    @Test
    public void sha256HexIsDeterministic() {
        // NIST vector for the empty string.
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                YandexDubCache.sha256Hex(""));
        assertEquals(YandexDubCache.sha256Hex("abc"), YandexDubCache.sha256Hex("abc"));
        assertFalse(YandexDubCache.sha256Hex("abc").equals(YandexDubCache.sha256Hex("abd")));
    }

    @Test
    public void cacheFileNameIsHashedAndSanitized() throws Exception {
        File dir = Files.createTempDirectory("dubcache").toFile();
        File byKey = YandexDubCache.cacheFileFor(dir, "../../evil|std", "https://x/y.mp3?u=1");
        assertEquals(dir, byKey.getParentFile());
        assertTrue(byKey.getName().startsWith(YandexDubCache.FILE_PREFIX));
        assertTrue(byKey.getName().endsWith(YandexDubCache.FILE_SUFFIX));
        assertFalse(byKey.getName().contains("/"));
        assertFalse(byKey.getName().contains(".."));

        // Same key -> same file; URL is only a fallback basis.
        assertEquals(byKey, YandexDubCache.cacheFileFor(dir, "../../evil|std", "https://other/z.mp3"));
        assertEquals(YandexDubCache.cacheFileFor(dir, null, "https://x/y.mp3"),
                YandexDubCache.cacheFileFor(dir, "", "https://x/y.mp3"));
        assertFalse(YandexDubCache.cacheFileFor(dir, null, "https://x/y.mp3")
                .equals(YandexDubCache.cacheFileFor(dir, null, "https://x/z.mp3")));
    }

    @Test
    public void tempFileIsGenerationTaggedSibling() throws Exception {
        File dir = Files.createTempDirectory("dubcache").toFile();
        File cache = YandexDubCache.cacheFileFor(dir, "vid|std", null);
        File temp = YandexDubCache.tempFileFor(cache, 7L);
        assertEquals(dir, temp.getParentFile());
        assertTrue(temp.getName().startsWith(cache.getName()));
        assertTrue(temp.getName().contains(".7.part"));
        assertFalse(temp.equals(YandexDubCache.tempFileFor(cache, 8L)));
    }

    @Test
    public void validityRequiresMoreThanMinBytes() throws Exception {
        File dir = Files.createTempDirectory("dubcache").toFile();
        assertFalse(YandexDubCache.isValidCacheFile(null));
        assertFalse(YandexDubCache.isValidCacheFile(new File(dir, "missing.mp3")));
        assertFalse(YandexDubCache.isValidCacheFile(
                writeSized(dir, "empty.mp3", 0)));
        assertFalse(YandexDubCache.isValidCacheFile(
                writeSized(dir, "exact.mp3", (int) YandexDubCache.MIN_VALID_BYTES)));
        assertTrue(YandexDubCache.isValidCacheFile(
                writeSized(dir, "big.mp3", (int) YandexDubCache.MIN_VALID_BYTES + 1)));
    }

    @Test
    public void sweepDeletesStaleFilesAndKeepsFreshOnes() throws Exception {
        File dir = Files.createTempDirectory("dubcache").toFile();
        long now = System.currentTimeMillis();
        File oldMp3 = writeSized(dir, "yandex_vot_dub_old.mp3", 100);
        File freshMp3 = writeSized(dir, "yandex_vot_dub_fresh.mp3", 100);
        File oldPart = writeSized(dir, "yandex_vot_dub_x.mp3.3.part", 100);
        File freshPart = writeSized(dir, "yandex_vot_dub_y.mp3.4.part", 100);
        File unrelated = writeSized(dir, "keep.txt", 100);
        assertTrue(oldMp3.setLastModified(now - YandexDubCache.MAX_AGE_MS - 1_000L));
        assertTrue(oldPart.setLastModified(now - YandexDubCache.STALE_PART_AGE_MS - 1_000L));

        int deleted = YandexDubCache.sweep(dir, now);

        assertEquals(2, deleted);
        assertFalse(oldMp3.exists());
        assertFalse(oldPart.exists());
        assertTrue(freshMp3.exists());
        assertTrue(freshPart.exists());
        assertTrue(unrelated.exists());
    }

    @Test
    public void sweepKeepsOnlyFiveMostRecentMp3s() throws Exception {
        File dir = Files.createTempDirectory("dubcache").toFile();
        long now = System.currentTimeMillis();
        File[] files = new File[7];
        for (int i = 0; i < files.length; i++) {
            files[i] = writeSized(dir, "yandex_vot_dub_" + i + ".mp3", 100);
            // i=0 oldest, i=6 newest.
            assertTrue(files[i].setLastModified(now - (files.length - i) * 10_000L));
        }

        int deleted = YandexDubCache.sweep(dir, now);

        assertEquals(2, deleted);
        assertFalse(files[0].exists());
        assertFalse(files[1].exists());
        for (int i = 2; i < files.length; i++) {
            assertTrue(files[i].exists());
        }
    }

    @Test
    public void mp3SignatureCheckAcceptsId3AndFrameSyncOnly() {
        // Regression (cache poisoning): error pages must never pass as MP3.
        assertTrue(YandexDubCache.hasMp3Signature(
                new byte[]{'I', 'D', '3', 4, 0}, 5));
        assertTrue(YandexDubCache.hasMp3Signature(
                new byte[]{(byte) 0xFF, (byte) 0xFB, (byte) 0x90}, 3));
        assertTrue(YandexDubCache.hasMp3Signature(
                new byte[]{(byte) 0xFF, (byte) 0xF3}, 2));
        assertFalse(YandexDubCache.hasMp3Signature(
                "<html>404</html>".getBytes(), 5));
        assertFalse(YandexDubCache.hasMp3Signature(
                new byte[]{'I', 'D'}, 2));
        assertFalse(YandexDubCache.hasMp3Signature(
                new byte[]{(byte) 0xFF, 0x10}, 2));
        assertFalse(YandexDubCache.hasMp3Signature(new byte[0], 0));
        assertFalse(YandexDubCache.hasMp3Signature(null, 3));
    }

    @Test
    public void byteCapEvictsOldestUntilFit() {
        long mb = 1024L * 1024L;
        long[] sizes = {600L * mb, 600L * mb, 100L * mb};
        assertEquals(1, YandexDubCache.countEvictionsForByteCap(
                sizes, YandexDubCache.MAX_TOTAL_BYTES));
        assertEquals(0, YandexDubCache.countEvictionsForByteCap(
                new long[]{100L * mb, 100L * mb}, YandexDubCache.MAX_TOTAL_BYTES));
        assertEquals(1, YandexDubCache.countEvictionsForByteCap(
                new long[]{2L * YandexDubCache.MAX_TOTAL_BYTES, 1L, 1L},
                YandexDubCache.MAX_TOTAL_BYTES));
        assertEquals(0, YandexDubCache.countEvictionsForByteCap(null, 10L));
    }
}
