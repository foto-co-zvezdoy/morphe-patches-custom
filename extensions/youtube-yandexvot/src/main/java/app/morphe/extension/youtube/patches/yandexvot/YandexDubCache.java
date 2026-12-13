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
        } catch (NoSuchAlgorithmException ignored) {
            // SHA-256 is mandated on Android/JVM; this is only a defensive fallback.
            return Integer.toHexString(input.hashCode());
        }
    }
}
