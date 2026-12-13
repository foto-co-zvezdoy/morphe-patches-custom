/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import androidx.annotation.Nullable;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * On-disk cache of downloaded dub MP3s and pure helpers around it.
 * <p>
 * The cache key (video id for the player's mode, see YandexVotManager, or
 * the URL as fallback) is hashed with SHA-256 for the file name, so arbitrary
 * key/URL characters can never leak into a path. Completed downloads live at
 * {@code yandex_vot_dub_<hash>.mp3}; in-progress ones at a generation-tagged
 * {@code .part} sibling that is atomically renamed on success.
 */
final class YandexDubCache {

    static final String FILE_PREFIX = "yandex_vot_dub_";
    static final String FILE_SUFFIX = ".mp3";
    static final String PART_SUFFIX = ".part";
    /** A cached file at or below this size is treated as truncated/placeholder. */
    static final long MIN_VALID_BYTES = 10_240L;
    static final long MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L;
    /** Stale partial downloads are swept after a day. */
    static final long STALE_PART_AGE_MS = 24L * 60L * 60L * 1000L;
    static final int MAX_FILES = 5;
    /** Total-size ceiling for completed dub files (~1 GiB); oldest are evicted first. */
    static final long MAX_TOTAL_BYTES = 1L << 30;

    private YandexDubCache() {}

    static File cacheFileFor(File cacheDir, @Nullable String cacheKey, @Nullable String url) {
        String basis = cacheKey != null && !cacheKey.isEmpty() ? cacheKey : (url == null ? "" : url);
        return new File(cacheDir, FILE_PREFIX + sha256Hex(basis) + FILE_SUFFIX);
    }

    static File tempFileFor(File cacheFile, long generation) {
        return new File(cacheFile.getParentFile(),
                cacheFile.getName() + "." + generation + PART_SUFFIX);
    }

    static boolean isValidCacheFile(@Nullable File file) {
        return file != null && file.isFile() && file.length() > MIN_VALID_BYTES;
    }

    /**
     * Pure MP3 container signature check over the first bytes of a download:
     * an {@code ID3} tag header, or an MPEG frame sync ({@code 0xFF} followed by
     * a byte whose top three bits are set, {@code 0xFFE*}). Anything else (an HTML
     * error page, a JSON error body, a redirect stub) must never be renamed onto
     * the cache file, or every later visit would replay the poisoned file.
     */
    static boolean hasMp3Signature(@Nullable byte[] header, int length) {
        if (header == null) return false;
        int available = Math.min(Math.max(length, 0), header.length);
        if (available >= 3
                && header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
            return true;
        }
        return available >= 2
                && (header[0] & 0xFF) == 0xFF
                && (header[1] & 0xE0) == 0xE0;
    }

    /**
     * How many of the oldest files (sizes given oldest-first) must be evicted so
     * the remaining total fits {@code maxTotalBytes}. Pure, for sweep tests.
     */
    static int countEvictionsForByteCap(long[] sizesOldestFirst, long maxTotalBytes) {
        if (sizesOldestFirst == null) return 0;
        long total = 0L;
        for (long size : sizesOldestFirst) {
            total += Math.max(0L, size);
        }
        int evictions = 0;
        while (total > maxTotalBytes && evictions < sizesOldestFirst.length) {
            total -= Math.max(0L, sizesOldestFirst[evictions]);
            evictions++;
        }
        return evictions;
    }

    /**
     * Deletes stale downloads: partials older than a day, completed files
     * older than {@link #MAX_AGE_MS}, and then the oldest completed files
     * beyond the {@link #MAX_FILES} most recent ones.
     *
     * @return number of files deleted
     */
    static int sweep(File cacheDir, long nowMs) {
        File[] entries = cacheDir.listFiles();
        if (entries == null || entries.length == 0) return 0;
        int deleted = 0;
        List<File> completed = new ArrayList<>();
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.startsWith(FILE_PREFIX)) continue;
            if (name.endsWith(PART_SUFFIX)) {
                if (entry.lastModified() < nowMs - STALE_PART_AGE_MS && entry.delete()) {
                    deleted++;
                }
            } else if (name.endsWith(FILE_SUFFIX)) {
                if (entry.lastModified() < nowMs - MAX_AGE_MS) {
                    if (entry.delete()) deleted++;
                } else {
                    completed.add(entry);
                }
            }
        }
        if (completed.size() > MAX_FILES) {
            completed.sort(Comparator.comparingLong(File::lastModified));
            int excess = completed.size() - MAX_FILES;
            for (int i = 0; i < excess; i++) {
                if (completed.get(i).delete()) deleted++;
            }
            completed.subList(0, excess).clear();
        }
        // Byte cap: five 512 MB dubs would still be 2.5 GB, so evict oldest
        // first until the remaining completed files fit the total ceiling.
        if (!completed.isEmpty()) {
            completed.sort(Comparator.comparingLong(File::lastModified));
            long[] sizes = new long[completed.size()];
            for (int i = 0; i < sizes.length; i++) {
                sizes[i] = completed.get(i).length();
            }
            int evictions = countEvictionsForByteCap(sizes, MAX_TOTAL_BYTES);
            for (int i = 0; i < evictions; i++) {
                if (completed.get(i).delete()) deleted++;
            }
        }
        return deleted;
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 is mandated on Android/JVM; this fallback is unreachable in
            // practice, but it is logged instead of silently degrading the key.
            YandexVotLogger.log("SHA-256 unavailable, cache key falls back to hashCode", ex);
            return Integer.toHexString(input.hashCode());
        }
    }
}
