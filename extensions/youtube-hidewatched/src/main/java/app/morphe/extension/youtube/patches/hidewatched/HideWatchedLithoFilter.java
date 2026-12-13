/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Predicate;

import app.morphe.extension.shared.StringTrieSearch;
import app.morphe.extension.shared.patches.BaseVideoInformation;
import app.morphe.extension.shared.patches.components.BufferAsciiStrings;
import app.morphe.extension.shared.patches.components.BufferPhraseFilter;
import app.morphe.extension.shared.patches.components.ByteArrayFilterGroup;
import app.morphe.extension.shared.patches.components.ByteArrayFilterGroupList;
import app.morphe.extension.shared.patches.components.ContextInterface;
import app.morphe.extension.shared.patches.components.Filter;
import app.morphe.extension.shared.patches.components.StringFilterGroup;
import app.morphe.extension.youtube.shared.NavigationBar;
import app.morphe.extension.youtube.shared.PlayerType;

/**
 * Litho filter that hides watched video cards from recommendations and feeds
 * without leaving empty gaps.
 */
@SuppressWarnings("unused")
public final class HideWatchedLithoFilter extends Filter {

    /**
     * How long a navigation decision is reused. One layout pass filters many elements and the
     * underlying navigation state cannot change during it, while
     * {@code NavigationButton.getSelectedNavigationButton()} can block the layout thread
     * waiting for the navigation bar latch.
     */
    private static final long NAV_DECISION_CACHE_TTL_MS = 100L;

    private final StringFilterGroup startsWithFilter = new StringFilterGroup(
            HideWatchedSettings.HIDE_WATCHED_ENABLED,
            "home_video_with_context.e",
            "search_video_with_context.e",
            "video_with_context.e",
            "related_video_with_context.e",
            "video_lockup_with_attachment.e",
            "compact_video.e",
            "lockup.e",
            "inline_shorts",
            "shorts_video_cell",
            "shorts_pivot_item.e"
    );

    private final StringFilterGroup containsFilter = new StringFilterGroup(
            HideWatchedSettings.HIDE_WATCHED_ENABLED,
            "modern_type_shelf_header_content.e",
            "shorts_lockup_cell.e",
            "video_card.e"
    );

    // playlist_* and library shelves are excluded on purpose: those items are explicit user
    // queues (playlists, Watch Later, history, the half-finished library shelf) the user opened
    // deliberately, unlike passive recommendations. Hiding them there would be surprising.
    private final StringTrieSearch exceptions = new StringTrieSearch(
            "metadata.e",
            "thumbnail.e",
            "avatar.e",
            "overflow_button.e",
            "library_recent_shelf",
            "playlist_panel",
            "playlist_video",
            "playlist_entry",
            "compact_playlist"
    );

    private final ByteArrayFilterGroupList watchedProgressMarkers = new ByteArrayFilterGroupList();

    // Two cache slots keyed by ContextInterface.isHomeFeedOrRelatedVideo() (slot 0 = false,
    // slot 1 = true), guarded by navCacheLock. Only the blocking navigation-button result is
    // cached: while going back, getSelectedNavigationButton(contextInterface) returns a
    // different button for home-feed elements than for others, so decisions for different
    // keys must never share a slot. The lock is only held for the short slot reads/writes;
    // the blocking lookup itself runs outside it.
    private final Object navCacheLock = new Object();
    private final boolean[] navCacheValid = new boolean[2];
    private final boolean[] navCacheDecision = new boolean[2];
    private final long[] navCacheRealtimeMs = new long[2];

    public HideWatchedLithoFilter() {
        addPathCallbacks(startsWithFilter, containsFilter);

        watchedProgressMarkers.addAll(
                new ByteArrayFilterGroup(
                        HideWatchedSettings.HIDE_WATCHED_ENABLED,
                        "thumbnail_overlay_progress_bar.e",
                        "watch_progress",
                        "resume_playback"
                )
        );
    }

    @Override
    public boolean isFiltered(ContextInterface contextInterface,
                              String identifier,
                              String accessibility,
                              CharSequence path,
                              byte[] buffer,
                              BufferAsciiStrings asciiStrings,
                              StringFilterGroup matchedGroup,
                              FilterContentType contentType,
                              int contentIndex) {
        // Cheapest checks first: the buffer is not touched until every cheap gate passed.
        if (contentIndex != 0 && matchedGroup == startsWithFilter) {
            return false;
        }

        if (!HideWatchedSettings.HIDE_WATCHED_ENABLED.get()) {
            return false;
        }

        if (path != null && exceptions.matches(path)) {
            return false;
        }

        if (buffer == null || buffer.length == 0) {
            return false;
        }

        if (!isActiveForFeedContext(contextInterface)) {
            return false;
        }

        // A card is hidden when any video id readable from its buffer is in the watched
        // database. When no readable id is watched (including when an id was read but is
        // not watched), thumbnail progress markers are still checked as a fallback: a
        // progress bar means the video was (partly) watched even without a database hit.
        List<String> candidates = extractVideoIdCandidatesFromBuffer(buffer);
        if (anyCandidateWatched(candidates, WatchedVideosTracker::isWatched)) {
            return true;
        }

        return watchedProgressMarkers.check(buffer).isFiltered();
    }

    // Cheap state first, the potentially blocking navigation-button lookup absolutely last.
    // The cheap branches run on every call and their results are never cached; only the
    // navigation-button result of the last branch is cached, keyed by
    // isHomeFeedOrRelatedVideo() (see the cache fields above).
    private boolean isActiveForFeedContext(ContextInterface contextInterface) {
        if (PlayerType.getCurrent().isMaximizedOrFullscreen()) {
            // Related videos under the player are treated as recommendations.
            return true;
        } else if (NavigationBar.isSearchBarBehindShortsPlayer()) {
            // Search results behind the Shorts player are not showing the search bar, but are
            // still search results, so they follow the in-search setting.
            return HideWatchedSettings.HIDE_WATCHED_IN_SEARCH.get();
        } else if (NavigationBar.isSearchBarActive()) {
            return HideWatchedSettings.HIDE_WATCHED_IN_SEARCH.get();
        } else if (NavigationBar.isBackButtonVisible()) {
            // Never hide inside subpages opened from tabs (e.g., Playlists, History, Watch Later, Channel lists).
            return false;
        }

        final boolean homeFeedKey = contextInterface != null
                && contextInterface.isHomeFeedOrRelatedVideo();
        final int slot = homeFeedKey ? 1 : 0;
        final long nowMs = SystemClock.elapsedRealtime();
        synchronized (navCacheLock) {
            if (navCacheValid[slot] && nowMs - navCacheRealtimeMs[slot] < NAV_DECISION_CACHE_TTL_MS) {
                return navCacheDecision[slot];
            }
        }

        NavigationBar.NavigationButton selectedNavButton = contextInterface != null
                ? NavigationBar.NavigationButton.getSelectedNavigationButton(contextInterface)
                : NavigationBar.NavigationButton.getSelectedNavigationButton();
        // Never hide in Library (History / Playlists), Watch Later, Series, or Notifications.
        // An unknown tab falls back to the same key the cache slot is stored under.
        final boolean active = selectedNavButton == null
                ? homeFeedKey
                : selectedNavButton == NavigationBar.NavigationButton.HOME
                        || selectedNavButton == NavigationBar.NavigationButton.SUBSCRIPTIONS;

        synchronized (navCacheLock) {
            navCacheValid[slot] = true;
            navCacheDecision[slot] = active;
            // Stamp after computing: the navigation lookup above may block for up to ~120ms, and
            // that waiting time must not eat into the cache lifetime.
            navCacheRealtimeMs[slot] = SystemClock.elapsedRealtime();
        }
        return active;
    }

    /**
     * Pure decision used by {@link #isFiltered}: true when any candidate id is watched.
     */
    static boolean anyCandidateWatched(Collection<String> candidates,
                                       Predicate<String> watchedPredicate) {
        for (String candidate : candidates) {
            if (watchedPredicate.test(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Collects every distinct video id readable from the buffer: the canonical
     * {@code https://i.ytimg.com/vi/<id>} candidate(s) of
     * {@link BufferPhraseFilter#extractVideoIdFromBuffer(byte[])} plus the boundary-aware
     * fallback candidates of {@code /vi(?:_\w+)?/<id>}. A candidate only counts when a valid
     * id boundary follows it (end of buffer, or a byte that cannot be part of a video id),
     * so an id embedded in a longer token is never mistaken for a thumbnail id. For the
     * canonical candidate the boundary is checked manually against its occurrence in the
     * buffer, because the canonical extractor does not check the following byte.
     */
    static List<String> extractVideoIdCandidatesFromBuffer(@Nullable byte[] buffer) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        if (buffer == null) {
            return new ArrayList<>(candidates);
        }

        String canonVideoId = BufferPhraseFilter.extractVideoIdFromBuffer(buffer);
        if (canonVideoId != null && hasCanonIdBoundaryOccurrence(buffer, canonVideoId)) {
            candidates.add(canonVideoId);
        }
        candidates.addAll(collectFallbackVideoIds(buffer));
        return new ArrayList<>(candidates);
    }

    private static boolean hasCanonIdBoundaryOccurrence(byte[] buffer, String canonVideoId) {
        final byte[] idBytes = canonVideoId.getBytes(StandardCharsets.US_ASCII);
        final int idLength = idBytes.length;
        for (int i = 0; i <= buffer.length - idLength; i++) {
            boolean matches = true;
            for (int j = 0; j < idLength; j++) {
                if (buffer[i + j] != idBytes[j]) {
                    matches = false;
                    break;
                }
            }
            if (matches && hasVideoIdBoundaryAfter(buffer, i + idLength)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure boundary check: an id must be followed by the end of the buffer or by a byte
     * that is not a video id character ({@code [A-Za-z0-9_-]}).
     */
    static boolean hasVideoIdBoundaryAfter(@Nullable byte[] buffer, int idEnd) {
        return buffer != null && idEnd >= 0
                && (idEnd >= buffer.length || !isVideoIdByte(buffer[idEnd]));
    }

    /**
     * Generalized fallback scan for video ids in thumbnail URL path segments:
     * {@code /vi/<id>/}, {@code /vi_webp/<id>}, {@code /vi_lc/<id>} or any other
     * {@code /vi_<word>/<id>/} variant. The canonical
     * {@link BufferPhraseFilter#extractVideoIdFromBuffer(byte[])} only covers the
     * {@code https://i.ytimg.com/vi/} prefix, so buffers with other hosts/suffixes land here.
     * Pure helper: byte array in, boundary-validated video ids (see
     * {@link BaseVideoInformation#isVideoId(byte[], int)}) out.
     */
    @Nullable
    static String extractVideoIdFromBuffer(@Nullable byte[] buffer) {
        if (buffer == null) return null;

        List<String> fallbackIds = collectFallbackVideoIds(buffer);
        return fallbackIds.isEmpty() ? null : fallbackIds.get(0);
    }

    private static List<String> collectFallbackVideoIds(byte[] buffer) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();

        final int len = buffer.length;
        final int idLength = BaseVideoInformation.VIDEO_ID_LENGTH;
        for (int i = 0; i <= len - 4; i++) {
            if (buffer[i] != '/' || buffer[i + 1] != 'v' || buffer[i + 2] != 'i') {
                continue;
            }

            int idStart = -1;
            if (buffer[i + 3] == '/') {
                idStart = i + 4;
            } else if (buffer[i + 3] == '_') {
                int j = i + 4;
                int wordStart = j;
                while (j < len && isWordByte(buffer[j])) {
                    j++;
                }
                if (j > wordStart && j < len && buffer[j] == '/') {
                    idStart = j + 1;
                }
            }

            if (idStart < 0 || idStart + idLength > len) {
                continue;
            }
            // Require an id boundary after the id (end of buffer or a byte that cannot be
            // part of a video id), so ids embedded in longer tokens are not mistaken for
            // thumbnail URLs, while query strings directly after the id still count.
            if (!hasVideoIdBoundaryAfter(buffer, idStart + idLength)) {
                continue;
            }
            if (!BaseVideoInformation.isVideoId(buffer, idStart)) {
                continue;
            }
            ids.add(new String(buffer, idStart, idLength, StandardCharsets.US_ASCII));
        }
        return new ArrayList<>(ids);
    }

    private static boolean isWordByte(byte b) {
        return (b >= 'A' && b <= 'Z')
                || (b >= 'a' && b <= 'z')
                || (b >= '0' && b <= '9')
                || b == '_';
    }

    private static boolean isVideoIdByte(byte b) {
        return (b >= 'A' && b <= 'Z')
                || (b >= 'a' && b <= 'z')
                || (b >= '0' && b <= '9')
                || b == '-'
                || b == '_';
    }
}
