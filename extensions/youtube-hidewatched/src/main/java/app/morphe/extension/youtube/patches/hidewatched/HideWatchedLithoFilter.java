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
     * waiting for the navigation bar latch. The Litho layout thread pool is forced to a single
     * thread by the Litho filter patch, so no synchronization is needed for this cache.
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

    @Nullable
    private Boolean cachedNavDecision;
    private long cachedNavDecisionRealtimeMs;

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

        String videoId = BufferPhraseFilter.extractVideoIdFromBuffer(buffer);
        if (videoId == null) {
            videoId = extractVideoIdFromBuffer(buffer);
        }
        if (videoId != null) {
            return WatchedVideosTracker.isWatched(videoId);
        }

        // Fallback only when no video ID could be read from the card: a thumbnail progress
        // marker means the video was (partly) watched even without an ID to look up.
        return watchedProgressMarkers.check(buffer).isFiltered();
    }

    // Cheap state first, the potentially blocking navigation-button lookup absolutely last.
    // Decisions that do not depend on the element itself are cached briefly (see
    // NAV_DECISION_CACHE_TTL_MS); the unknown-tab fallback below depends on the element, so
    // it is deliberately not cached and may not reuse another element's result.
    private boolean isActiveForFeedContext(ContextInterface contextInterface) {
        Boolean cached = cachedNavDecision;
        if (cached != null
                && SystemClock.elapsedRealtime() - cachedNavDecisionRealtimeMs < NAV_DECISION_CACHE_TTL_MS) {
            return cached;
        }

        final boolean active;
        if (PlayerType.getCurrent().isMaximizedOrFullscreen()) {
            // Related videos under the player are treated as recommendations.
            active = true;
        } else if (NavigationBar.isSearchBarBehindShortsPlayer()) {
            // Search results behind the Shorts player are not showing the search bar, but are
            // still search results, so they follow the in-search setting.
            active = HideWatchedSettings.HIDE_WATCHED_IN_SEARCH.get();
        } else if (NavigationBar.isSearchBarActive()) {
            active = HideWatchedSettings.HIDE_WATCHED_IN_SEARCH.get();
        } else if (NavigationBar.isBackButtonVisible()) {
            // Never hide inside subpages opened from tabs (e.g., Playlists, History, Watch Later, Channel lists).
            active = false;
        } else {
            NavigationBar.NavigationButton selectedNavButton =
                    NavigationBar.NavigationButton.getSelectedNavigationButton(contextInterface);
            if (selectedNavButton == null) {
                return contextInterface.isHomeFeedOrRelatedVideo();
            }
            // Never hide in Library (History / Playlists), Watch Later, Series, or Notifications.
            active = selectedNavButton == NavigationBar.NavigationButton.HOME
                    || selectedNavButton == NavigationBar.NavigationButton.SUBSCRIPTIONS;
        }

        cachedNavDecision = active;
        // Stamp after computing: the navigation lookup above may block for up to ~120ms, and
        // that waiting time must not eat into the cache lifetime.
        cachedNavDecisionRealtimeMs = SystemClock.elapsedRealtime();
        return active;
    }

    /**
     * Generalized fallback scan for a video ID in a thumbnail URL path segment:
     * {@code /vi/<id>/}, {@code /vi_webp/<id>/} or any other {@code /vi_<word>/<id>/} variant.
     * The canonical {@link BufferPhraseFilter#extractVideoIdFromBuffer(byte[])} only covers the
     * {@code https://i.ytimg.com/vi/} prefix, so buffers with other hosts/suffixes land here.
     * Pure helper: byte array in, video ID (validated with
     * {@link BaseVideoInformation#isVideoId(byte[], int)}) out.
     */
    @Nullable
    static String extractVideoIdFromBuffer(@Nullable byte[] buffer) {
        if (buffer == null) return null;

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
            // Require a path boundary (or end of buffer) after the ID, so IDs embedded in
            // longer query tokens are not mistaken for thumbnail URLs.
            if (idStart + idLength < len && buffer[idStart + idLength] != '/') {
                continue;
            }
            if (!BaseVideoInformation.isVideoId(buffer, idStart)) {
                continue;
            }
            return new String(buffer, idStart, idLength, StandardCharsets.US_ASCII);
        }
        return null;
    }

    private static boolean isWordByte(byte b) {
        return (b >= 'A' && b <= 'Z')
                || (b >= 'a' && b <= 'z')
                || (b >= '0' && b <= '9')
                || b == '_';
    }
}
