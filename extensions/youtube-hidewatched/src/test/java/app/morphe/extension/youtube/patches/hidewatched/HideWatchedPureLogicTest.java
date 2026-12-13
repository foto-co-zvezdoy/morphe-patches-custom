/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

/**
 * JVM unit tests for the pure logic of the Hide Watched add-on: position-delta/threshold
 * calculation, video ID extraction from a raw buffer, and threshold parsing/clamping.
 */
public class HideWatchedPureLogicTest {

    // region computePositionDeltaMs

    @Test
    public void positionDeltaFirstTickHasNoBaseline() {
        assertEquals(0L, WatchedVideosTracker.computePositionDeltaMs(-1L, 5_000L));
    }

    @Test
    public void positionDeltaCountsNormalPlaybackAdvance() {
        assertEquals(1_500L, WatchedVideosTracker.computePositionDeltaMs(1_000L, 2_500L));
    }

    @Test
    public void positionDeltaCountsFastPlaybackAdvance() {
        // About 1s of real ticks at 4x speed advances the position by about 4s.
        assertEquals(4_000L, WatchedVideosTracker.computePositionDeltaMs(10_000L, 14_000L));
    }

    @Test
    public void positionDeltaClampsForwardSeek() {
        assertEquals(WatchedVideosTracker.MAX_POSITION_DELTA_MS,
                WatchedVideosTracker.computePositionDeltaMs(1_000L, 61_000L));
    }

    @Test
    public void positionDeltaIgnoresBackwardSeekAndRestart() {
        assertEquals(0L, WatchedVideosTracker.computePositionDeltaMs(5_000L, 1_000L));
        assertEquals(0L, WatchedVideosTracker.computePositionDeltaMs(5_000L, 0L));
    }

    @Test
    public void positionDeltaIgnoresUnchangedAndInvalidPositions() {
        assertEquals(0L, WatchedVideosTracker.computePositionDeltaMs(3_000L, 3_000L));
        assertEquals(0L, WatchedVideosTracker.computePositionDeltaMs(3_000L, -1L));
        assertEquals(0L, WatchedVideosTracker.computePositionDeltaMs(-5L, -1L));
    }

    // endregion

    // region parseThresholdSeconds

    @Test
    public void thresholdParsesPlainValues() {
        assertEquals(0, WatchedVideosTracker.parseThresholdSeconds("0"));
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds("15"));
        assertEquals(30, WatchedVideosTracker.parseThresholdSeconds(" 30 "));
        assertEquals(60, WatchedVideosTracker.parseThresholdSeconds("60"));
    }

    @Test
    public void thresholdDefaultsOnNullBlankAndGarbage() {
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds(null));
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds(""));
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds("abc"));
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds("1.5"));
    }

    @Test
    public void thresholdIsClampedToZeroTo600() {
        assertEquals(0, WatchedVideosTracker.parseThresholdSeconds("-5"));
        assertEquals(600, WatchedVideosTracker.parseThresholdSeconds("600"));
        assertEquals(600, WatchedVideosTracker.parseThresholdSeconds("9999"));
    }

    // endregion

    // region extractVideoIdFromBuffer

    @Test
    public void extractFindsPlainViThumbnailId() {
        byte[] buffer = bytes("xx https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg yy");
        assertEquals("dQw4w9WgXcQ", HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractFindsViWebpThumbnailId() {
        byte[] buffer = bytes("prefix/vi_webp/abc123XYZ-_/default.webp suffix");
        assertEquals("abc123XYZ-_", HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractFindsOtherViSuffixThumbnailId() {
        byte[] buffer = bytes("/vi_maxres/abc123XYZ-_");
        assertEquals("abc123XYZ-_", HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractRejectsInvalidVideoIdCharacters() {
        byte[] buffer = bytes("/vi/!!!!!!!!!!!/hq.jpg");
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractRejectsIdWithoutPathBoundary() {
        // 12 valid ID characters: the ID is embedded in a longer token, not a thumbnail path.
        byte[] buffer = bytes("/vi/abc123XYZ-_more/hq.jpg");
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractReturnsNullWhenAbsentTruncatedOrNull() {
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(bytes("no thumbnail here")));
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(bytes("/vi/abc")));
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(null));
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(new byte[0]));
    }

    @Test
    public void extractRejectsEmptyViSuffixWord() {
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(bytes("/vi_/abc123XYZ-_/x")));
    }

    @Test
    public void extractRejectsIdFollowedByQuery() {
        // Only a path boundary or the end of the buffer may follow the ID.
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(bytes("/vi/abc123XYZ-_?sqp=1")));
    }

    @Test
    public void extractFindsSecondCandidateAfterInvalidFirst() {
        byte[] buffer = bytes("/vi/!!!!!!!!!!!/x prefix/vi_webp/abc123XYZ-_/y");
        assertEquals("abc123XYZ-_", HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    // endregion

    // region computeCreditableDeltaMs

    @Test
    public void creditableCountsNormalAdvanceBeyondFrontier() {
        assertEquals(1_500L, WatchedVideosTracker.computeCreditableDeltaMs(1_000L, 2_500L, 1_000L));
        assertEquals(4_000L, WatchedVideosTracker.computeCreditableDeltaMs(10_000L, 14_000L, 10_000L));
    }

    @Test
    public void creditableIgnoresReplayBelowFrontier() {
        // Seeking back and replaying already credited span must not count again.
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(1_000L, 2_500L, 10_000L));
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(8_000L, 10_000L, 10_000L));
    }

    @Test
    public void creditableCountsOnlyPartBeyondFrontierWhenCrossing() {
        assertEquals(1_000L, WatchedVideosTracker.computeCreditableDeltaMs(9_000L, 11_000L, 10_000L));
    }

    @Test
    public void creditableIgnoresForwardSeek() {
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(1_000L, 61_000L, 1_000L));
    }

    @Test
    public void creditableIgnoresBackwardSeekAndShortsLoop() {
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(5_000L, 1_000L, 5_000L));
        // Shorts loop: position wraps from the end back to the start.
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(59_000L, 1_000L, 60_000L));
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(59_000L, 0L, 60_000L));
    }

    @Test
    public void creditableIgnoresFirstTickAndInvalidPositions() {
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(-1L, 5_000L, -1L));
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(3_000L, -1L, 3_000L));
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(-5L, -1L, -1L));
    }

    @Test
    public void creditableCountsAdvanceWhenFrontierUnknown() {
        assertEquals(2_000L, WatchedVideosTracker.computeCreditableDeltaMs(1_000L, 3_000L, -1L));
    }

    // endregion

    // region parseThresholdSeconds (additional cases)

    @Test
    public void thresholdClampsValuesAboveIntRange() {
        assertEquals(600, WatchedVideosTracker.parseThresholdSeconds("9999999999"));
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds("   "));
        assertEquals(30, WatchedVideosTracker.parseThresholdSeconds("+30"));
    }

    // endregion

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
