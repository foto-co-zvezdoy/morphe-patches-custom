/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.hidewatched;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * JVM unit tests for the pure logic of the Hide Watched add-on: speed-scaled
 * position-delta/threshold calculation, video ID candidate extraction from a raw buffer,
 * stored ID validation, attribution decisions, and threshold parsing/clamping.
 */
public class HideWatchedPureLogicTest {

    // region computeMaxDeltaMs

    @Test
    public void maxDeltaUsesFloorForNormalAndUnknownSpeeds() {
        // One second at 1x expects a 1000ms advance, below the 5000ms floor.
        assertEquals(5_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, 1f));
        assertEquals(5_000L, WatchedVideosTracker.computeMaxDeltaMs(0L, 8f));
        assertEquals(5_000L, WatchedVideosTracker.computeMaxDeltaMs(-1_000L, 8f));
        // Unknown speeds fall back to the floor instead of scaling the cap.
        assertEquals(5_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, 0f));
        assertEquals(5_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, Float.NaN));
        assertEquals(5_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, Float.POSITIVE_INFINITY));
    }

    @Test
    public void maxDeltaScalesWithElapsedWallTimeAndPlaybackSpeed() {
        // expected = elapsed * speed; cap = max(5000, expected * 1.5 + 1000).
        assertEquals(7_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, 4f));
        assertEquals(13_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, 8f));
        assertEquals(7_000L, WatchedVideosTracker.computeMaxDeltaMs(2_000L, 2f));
        assertEquals(16_000L, WatchedVideosTracker.computeMaxDeltaMs(10_000L, 1f));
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

    // region extractVideoIdFromBuffer (boundary-aware fallback)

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
    public void extractFindsIdFollowedByQuery() {
        // A query string directly after the id is an id boundary (not an id character).
        byte[] buffer = bytes("/vi/abc123XYZ-_?sqp=1");
        assertEquals("abc123XYZ-_", HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractRejectsFourteenCharTokenAsFalseId() {
        // 14 id characters: the first 11 must not be read as a thumbnail id.
        byte[] buffer = bytes("/vi/abc123XYZ-_abc/hq.jpg");
        assertNull(HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    @Test
    public void extractFindsSecondCandidateAfterInvalidFirst() {
        byte[] buffer = bytes("/vi/!!!!!!!!!!!/x prefix/vi_webp/abc123XYZ-_/y");
        assertEquals("abc123XYZ-_", HideWatchedLithoFilter.extractVideoIdFromBuffer(buffer));
    }

    // endregion

    // region extractVideoIdCandidatesFromBuffer

    @Test
    public void candidatesFindViLcThumbnailId() {
        byte[] buffer = bytes("xx/vi_lc/abc123XYZ-_/hq zz");
        assertTrue(HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(buffer)
                .contains("abc123XYZ-_"));
    }

    @Test
    public void candidatesFindIdFollowedByQuery() {
        byte[] buffer = bytes("/vi/abc123XYZ-_?sqp=xyz");
        assertTrue(HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(buffer)
                .contains("abc123XYZ-_"));
    }

    @Test
    public void candidatesFindCanonIdFollowedByQuery() {
        // The canonical extractor returns this id; the manual boundary check must keep it
        // because '?' cannot be part of a video id.
        byte[] buffer = bytes("https://i.ytimg.com/vi/dQw4w9WgXcQ?sqp=xyz");
        assertTrue(HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(buffer)
                .contains("dQw4w9WgXcQ"));
    }

    @Test
    public void candidatesFindIdAtBufferEnd() {
        byte[] buffer = bytes("prefix/vi/abc123XYZ-_");
        assertTrue(HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(buffer)
                .contains("abc123XYZ-_"));
    }

    @Test
    public void candidatesCollectTwoIdsAndSecondWatchedMatches() {
        byte[] buffer = bytes("/vi/abc123XYZ-_/a https://i.ytimg.com/vi/dQw4w9WgXcQ/hq.jpg");
        List<String> candidates = HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(buffer);
        assertEquals(2, candidates.size());
        assertTrue(candidates.contains("abc123XYZ-_"));
        assertTrue(candidates.contains("dQw4w9WgXcQ"));

        // Watched when ANY candidate is in the database, even only the second one.
        assertTrue(HideWatchedLithoFilter.anyCandidateWatched(candidates,
                new HashSet<>(Collections.singletonList("dQw4w9WgXcQ"))::contains));
        assertFalse(HideWatchedLithoFilter.anyCandidateWatched(candidates,
                new HashSet<>(Collections.singletonList("ZZZZZZZZZZZ"))::contains));
        assertFalse(HideWatchedLithoFilter.anyCandidateWatched(
                Collections.emptyList(), id -> true));
    }

    @Test
    public void candidatesRejectLongerTokensForCanonAndFallback() {
        // Canon candidate followed by more id characters: boundary check rejects it.
        byte[] canonBuffer = bytes("https://i.ytimg.com/vi/dQw4w9WgXcQEXTRA/hq.jpg");
        assertFalse(HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(canonBuffer)
                .contains("dQw4w9WgXcQ"));

        // 14-character fallback token yields no candidate at all.
        byte[] fallbackBuffer = bytes("/vi/abc123XYZ-_abc/hq.jpg");
        assertTrue(HideWatchedLithoFilter.extractVideoIdCandidatesFromBuffer(fallbackBuffer)
                .isEmpty());
    }

    @Test
    public void boundaryAfterIdAcceptsNonIdBytesAndBufferEndOnly() {
        assertTrue(HideWatchedLithoFilter.hasVideoIdBoundaryAfter(bytes("abc/"), 3));
        assertTrue(HideWatchedLithoFilter.hasVideoIdBoundaryAfter(bytes("abc?x"), 3));
        assertTrue(HideWatchedLithoFilter.hasVideoIdBoundaryAfter(bytes("abc"), 3));
        assertFalse(HideWatchedLithoFilter.hasVideoIdBoundaryAfter(bytes("abc-"), 3));
        assertFalse(HideWatchedLithoFilter.hasVideoIdBoundaryAfter(bytes("abc_"), 3));
        assertFalse(HideWatchedLithoFilter.hasVideoIdBoundaryAfter(bytes("abcd"), 3));
    }

    // endregion

    // region computeCreditableDeltaMs

    private static long creditableDelta(long previousPositionMs, long currentPositionMs,
                                        long maxPositionMs) {
        // One second at 1x: the pre-existing 5000ms floor cap.
        return WatchedVideosTracker.computeCreditableDeltaMs(previousPositionMs, currentPositionMs,
                maxPositionMs, WatchedVideosTracker.computeMaxDeltaMs(1_000L, 1f));
    }

    @Test
    public void creditableCountsNormalAdvanceBeyondFrontier() {
        assertEquals(1_500L, creditableDelta(1_000L, 2_500L, 1_000L));
        assertEquals(4_000L, creditableDelta(10_000L, 14_000L, 10_000L));
    }

    @Test
    public void creditableIgnoresReplayBelowFrontier() {
        // Seeking back and replaying already credited span must not count again.
        assertEquals(0L, creditableDelta(1_000L, 2_500L, 10_000L));
        assertEquals(0L, creditableDelta(8_000L, 10_000L, 10_000L));
    }

    @Test
    public void creditableCountsOnlyPartBeyondFrontierWhenCrossing() {
        assertEquals(1_000L, creditableDelta(9_000L, 11_000L, 10_000L));
    }

    @Test
    public void creditableIgnoresForwardSeek() {
        assertEquals(0L, creditableDelta(1_000L, 61_000L, 1_000L));
    }

    @Test
    public void creditableIgnoresBackwardSeekAndShortsLoop() {
        assertEquals(0L, creditableDelta(5_000L, 1_000L, 5_000L));
        // Shorts loop: position wraps from the end back to the start.
        assertEquals(0L, creditableDelta(59_000L, 1_000L, 60_000L));
        assertEquals(0L, creditableDelta(59_000L, 0L, 60_000L));
    }

    @Test
    public void creditableIgnoresFirstTickAndInvalidPositions() {
        assertEquals(0L, creditableDelta(-1L, 5_000L, -1L));
        assertEquals(0L, creditableDelta(3_000L, -1L, 3_000L));
        assertEquals(0L, creditableDelta(-5L, -1L, -1L));
    }

    @Test
    public void creditableCountsAdvanceWhenFrontierUnknown() {
        assertEquals(2_000L, creditableDelta(1_000L, 3_000L, -1L));
    }

    // endregion

    // region speed-scaled creditable delta

    @Test
    public void creditableCreditsEightfoldPlaybackSequence() {
        // Five one-second ticks at 8x each advance the position by about 8000ms and must
        // all be credited (the frontier moves with each credited tick, as in the tracker).
        long previousPositionMs = 10_000L;
        long frontierMs = 10_000L;
        long creditedMs = 0L;
        for (int i = 0; i < 5; i++) {
            long currentPositionMs = previousPositionMs + 8_000L;
            long tickCreditedMs = WatchedVideosTracker.computeCreditableDeltaMs(
                    previousPositionMs, currentPositionMs, frontierMs,
                    WatchedVideosTracker.computeMaxDeltaMs(1_000L, 8f));
            assertEquals(8_000L, tickCreditedMs);
            creditedMs += tickCreditedMs;
            frontierMs = currentPositionMs;
            previousPositionMs = currentPositionMs;
        }
        assertEquals(40_000L, creditedMs);
    }

    @Test
    public void creditableRejectsSixtySecondSeekAtNormalSpeed() {
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(1_000L, 61_000L, 1_000L,
                WatchedVideosTracker.computeMaxDeltaMs(1_000L, 1f)));
    }

    @Test
    public void creditableRejectsSixtySecondSeekAtEightSpeedInOneSecond() {
        // Even at 8x, 60000ms in one wall second is far above the 13000ms cap: a seek.
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(1_000L, 61_000L, 1_000L,
                WatchedVideosTracker.computeMaxDeltaMs(1_000L, 8f)));
    }

    @Test
    public void creditableBoundaryDeltaEqualToCapIsCreditedAboveCapIsNot() {
        long capAt4xMs = WatchedVideosTracker.computeMaxDeltaMs(1_000L, 4f);
        assertEquals(7_000L, capAt4xMs);
        assertEquals(7_000L, WatchedVideosTracker.computeCreditableDeltaMs(
                10_000L, 17_000L, 10_000L, capAt4xMs));
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(
                10_000L, 17_001L, 10_000L, capAt4xMs));

        long floorCapMs = WatchedVideosTracker.computeMaxDeltaMs(1_000L, Float.NaN);
        assertEquals(5_000L, WatchedVideosTracker.computeCreditableDeltaMs(
                0L, 5_000L, 0L, floorCapMs));
        assertEquals(0L, WatchedVideosTracker.computeCreditableDeltaMs(
                0L, 5_001L, 0L, floorCapMs));
    }

    @Test
    public void creditableCountsOnlyBeyondFrontierAtHighSpeed() {
        assertEquals(7_000L, WatchedVideosTracker.computeCreditableDeltaMs(
                9_000L, 17_000L, 10_000L, WatchedVideosTracker.computeMaxDeltaMs(1_000L, 8f)));
    }

    // endregion

    // region parseThresholdSeconds (additional cases)

    @Test
    public void thresholdClampsValuesAboveIntRange() {
        assertEquals(600, WatchedVideosTracker.parseThresholdSeconds("9999999999"));
        assertEquals(15, WatchedVideosTracker.parseThresholdSeconds("   "));
        assertEquals(30, WatchedVideosTracker.parseThresholdSeconds("+30"));
    }

    @Test
    public void thresholdClampsValuesAboveLongRangeToMaxNotDefault() {
        // Beyond Long.MAX_VALUE the value must clamp to 600 (and below Long.MIN_VALUE to 0),
        // not fall back to the 15 second default.
        assertEquals(600, WatchedVideosTracker.parseThresholdSeconds("99999999999999999999999999"));
        assertEquals(0, WatchedVideosTracker.parseThresholdSeconds("-99999999999999999999999999"));
    }

    // endregion

    // region normalizeStoredVideoId

    @Test
    public void storedIdKeepsValidTrimmedIds() {
        assertEquals("dQw4w9WgXcQ", WatchedVideosTracker.normalizeStoredVideoId("dQw4w9WgXcQ"));
        assertEquals("dQw4w9WgXcQ", WatchedVideosTracker.normalizeStoredVideoId("  dQw4w9WgXcQ  "));
        assertEquals("abc123XYZ-_", WatchedVideosTracker.normalizeStoredVideoId("abc123XYZ-_"));
    }

    @Test
    public void storedIdSkipsEmptyInvalidAndWrongLengthLines() {
        assertNull(WatchedVideosTracker.normalizeStoredVideoId(null));
        assertNull(WatchedVideosTracker.normalizeStoredVideoId(""));
        assertNull(WatchedVideosTracker.normalizeStoredVideoId("   "));
        assertNull(WatchedVideosTracker.normalizeStoredVideoId("short"));
        assertNull(WatchedVideosTracker.normalizeStoredVideoId("abc123XYZ-_x"));
        assertNull(WatchedVideosTracker.normalizeStoredVideoId("!!!!!!!!!!!"));
        assertNull(WatchedVideosTracker.normalizeStoredVideoId("abc123XYZ-?"));
    }

    // endregion

    // region attribution decisions

    @Test
    public void shouldApplyActualOnlyForNonEmptyDifferentIds() {
        assertFalse(WatchedVideosTracker.shouldApplyActualVideoId("vidAAA", "vidAAA"));
        assertTrue(WatchedVideosTracker.shouldApplyActualVideoId("vidAAA", "vidBBB"));
        assertTrue(WatchedVideosTracker.shouldApplyActualVideoId(null, "vidBBB"));
        assertFalse(WatchedVideosTracker.shouldApplyActualVideoId("vidAAA", ""));
        assertFalse(WatchedVideosTracker.shouldApplyActualVideoId("vidAAA", null));
    }

    @Test
    public void sameStartedVideoOnlyWhenCurrentClearedAndIdMatchesRemembered() {
        assertTrue(WatchedVideosTracker.isSameStartedVideoId("vidAAA", null, "vidAAA"));
        assertFalse(WatchedVideosTracker.isSameStartedVideoId("vidAAA", "vidAAA", "vidAAA"));
        assertFalse(WatchedVideosTracker.isSameStartedVideoId(null, null, "vidAAA"));
        assertFalse(WatchedVideosTracker.isSameStartedVideoId("vidAAA", null, "vidBBB"));
        assertFalse(WatchedVideosTracker.isSameStartedVideoId("vidAAA", null, null));
    }

    // endregion

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
