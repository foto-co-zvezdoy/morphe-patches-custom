/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class LinkSanitizerTest {

    @Test
    public void removesSiIsPpFeatureAndUtmParameters() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&t=42",
                LinkSanitizer.sanitizeUrl(
                        "https://www.youtube.com/watch?v=abc123&si=xyz&is=abc&pp=1&feature=youtu.be&t=42&utm_source=x&utm_medium=y"));
    }

    @Test
    public void removesAllParametersAndKeepsFragment() {
        assertEquals(
                "https://youtu.be/abc123#frag",
                LinkSanitizer.sanitizeUrl("https://youtu.be/abc123?si=xyz#frag"));
    }

    @Test
    public void preservesUsefulParametersOrderDuplicatesAndEncoding() {
        assertEquals(
                "https://www.youtube.com/watch?v=a%20b&list=PL1&list=PL2&t=1%3A30",
                LinkSanitizer.sanitizeUrl(
                        "https://www.youtube.com/watch?v=a%20b&utm_campaign=z&list=PL1&list=PL2&t=1%3A30"));
    }

    @Test
    public void trackingParameterNamesAreCaseInsensitive() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&SI=xyz&UTM_SOURCE=x"));
    }

    @Test
    public void hostCheckIsCaseInsensitive() {
        assertEquals(
                "https://WWW.YouTube.COM/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://WWW.YouTube.COM/watch?v=abc123&si=xyz"));
    }

    @Test
    public void nonYouTubeUrlsAreUnchanged() {
        assertEquals(
                "https://example.com/watch?v=abc123&si=xyz",
                LinkSanitizer.sanitizeUrl("https://example.com/watch?v=abc123&si=xyz"));
        assertEquals(
                "https://notyoutube.com/watch?v=abc123&si=xyz",
                LinkSanitizer.sanitizeUrl("https://notyoutube.com/watch?v=abc123&si=xyz"));
    }

    @Test
    public void musicSubdomainIsSanitized() {
        assertEquals(
                "https://music.youtube.com/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://music.youtube.com/watch?v=abc123&si=xyz"));
    }

    @Test
    public void htmlEscapedQueryIsUnderstoodAndReEscaped() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&amp;t=42",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&amp;si=xyz&amp;t=42"));
    }

    @Test
    public void urlWithoutTrackingParametersIsUnchanged() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&t=42",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&t=42"));
    }

    @Test
    public void sanitizeTextReplacesUrlInsideSentence() {
        assertEquals(
                "Watch https://youtu.be/abc123?t=42 now.",
                LinkSanitizer.sanitizeText("Watch https://youtu.be/abc123?si=xyz&t=42 now."));
    }

    @Test
    public void sanitizeTextKeepsTrailingPunctuationOutsideUrl() {
        assertEquals(
                "(see https://youtu.be/abc123)",
                LinkSanitizer.sanitizeText("(see https://youtu.be/abc123?si=xyz)"));
    }

    @Test
    public void sanitizeTextHandlesHtmlHrefWithAmpersandEntity() {
        assertEquals(
                "<a href=\"https://www.youtube.com/watch?v=abc123&amp;t=42\">video</a>",
                LinkSanitizer.sanitizeText(
                        "<a href=\"https://www.youtube.com/watch?v=abc123&amp;si=xyz&amp;t=42\">video</a>"));
    }

    @Test
    public void sanitizeTextHandlesUrlAfterHtmlTag() {
        assertEquals(
                "<p>https://youtu.be/abc123</p>",
                LinkSanitizer.sanitizeText("<p>https://youtu.be/abc123?pp=1</p>"));
    }

    @Test
    public void sanitizeTextDoesNotMatchUrlGluedToWord() {
        assertEquals(
                "ahttps://youtu.be/abc123?si=xyz",
                LinkSanitizer.sanitizeText("ahttps://youtu.be/abc123?si=xyz"));
    }

    @Test
    public void sanitizeTextLeavesNonYouTubeTextAlone() {
        assertEquals(
                "see https://example.com/?si=xyz please",
                LinkSanitizer.sanitizeText("see https://example.com/?si=xyz please"));
    }

    @Test
    public void shortsAndPlaylistUrlsKeepUsefulParameters() {
        assertEquals(
                "https://www.youtube.com/shorts/abc123",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/shorts/abc123?si=xyz&feature=share"));
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&list=PL42&index=3",
                LinkSanitizer.sanitizeUrl(
                        "https://www.youtube.com/watch?v=abc123&list=PL42&si=xyz&index=3&utm_source=share"));
    }

    @Test
    public void uppercaseSchemeAndValuelessTrackingParameterAreHandled() {
        assertEquals(
                "HTTPS://www.youtube.com/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("HTTPS://www.youtube.com/watch?v=abc123&si"));
    }

    @Test
    public void sanitizeTextReplacesEveryUrlInText() {
        assertEquals(
                "a https://youtu.be/one b https://www.youtube.com/watch?v=two c",
                LinkSanitizer.sanitizeText(
                        "a https://youtu.be/one?si=x b https://www.youtube.com/watch?v=two&pp=1 c"));
    }

    @Test
    public void htmlEscapedUrlWithoutTrackingParametersIsUnchanged() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&amp;t=42",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&amp;t=42"));
        assertEquals(
                "<p>https://www.youtube.com/watch?v=abc123&amp;t=42</p>",
                LinkSanitizer.sanitizeText("<p>https://www.youtube.com/watch?v=abc123&amp;t=42</p>"));
    }

    @Test
    public void questionMarkInsideFragmentIsNotAQuery() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123#frag?si=xyz",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123#frag?si=xyz"));
    }

    @Test
    public void queryAndFragmentAreBothPreserved() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&t=10#chapter-1",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&si=xyz&t=10#chapter-1"));
    }

    @Test
    public void percentEncodedTrackingParameterNameIsRemoved() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&%73i=xyz&utm%5Fsource=x"));
    }

    @Test
    public void lookalikeHostsAreUnchanged() {
        assertEquals(
                "https://youtube.com.evil.com/watch?v=abc123&si=xyz",
                LinkSanitizer.sanitizeUrl("https://youtube.com.evil.com/watch?v=abc123&si=xyz"));
        assertEquals(
                "https://www.youtube.com.evil.com/watch?v=abc123&si=xyz",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com.evil.com/watch?v=abc123&si=xyz"));
    }

    @Test
    public void portAndUserInfoArePreservedWhileSanitizing() {
        assertEquals(
                "https://www.youtube.com:8443/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com:8443/watch?v=abc123&si=xyz"));
        assertEquals(
                "https://user@www.youtube.com/watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://user@www.youtube.com/watch?v=abc123&si=xyz"));
    }

    @Test
    public void uppercaseHostInTextIsSanitized() {
        assertEquals(
                "go https://WWW.YOUTUBE.COM/watch?v=abc123 now",
                LinkSanitizer.sanitizeText("go https://WWW.YOUTUBE.COM/watch?v=abc123&si=xyz now"));
    }

    @Test
    public void trailingDotHostIsSanitizedAndPreserved() {
        assertEquals(
                "https://www.youtube.com./watch?v=abc123",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com./watch?v=abc123&si=xyz"));
    }

    @Test
    public void brokenPercentEncodingInParameterNameIsKeptWithoutCrashing() {
        // "%zz" is not valid percent-encoding: the name is kept as-is and the parameter stays,
        // while the real tracker parameter is still removed.
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&%zz=1",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&%zz=1&si=xyz"));
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&%zz",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&%zz&si=xyz"));
    }

    @Test
    public void uppercaseHtmlAmpersandEntityIsUnderstoodAndReEscaped() {
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&amp;t=42",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&AMP;si=xyz&AMP;t=42"));
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&amp;t=42",
                LinkSanitizer.sanitizeUrl("https://www.youtube.com/watch?v=abc123&Amp;si=xyz&aMP;t=42"));
        assertEquals(
                "<a href=\"https://www.youtube.com/watch?v=abc123&amp;t=42\">video</a>",
                LinkSanitizer.sanitizeText(
                        "<a href=\"https://www.youtube.com/watch?v=abc123&AMP;si=xyz&AMP;t=42\">video</a>"));
    }

    @Test
    public void fragmentAmpersandIsNotReEncodedWhenTrackerRemovedFromHtmlQuery() {
        // Only the query segment is re-encoded to &amp;; a plain & in the fragment stays plain.
        assertEquals(
                "https://www.youtube.com/watch?v=abc123&amp;t=42#chapter&section",
                LinkSanitizer.sanitizeUrl(
                        "https://www.youtube.com/watch?v=abc123&amp;si=xyz&amp;t=42#chapter&section"));
        assertEquals(
                "https://www.youtube.com/watch?v=abc123#chapter&section",
                LinkSanitizer.sanitizeUrl(
                        "https://www.youtube.com/watch?v=abc123&amp;si=xyz#chapter&section"));
        assertEquals(
                "<a href=\"https://www.youtube.com/watch?v=abc123&amp;t=42#chapter&section\">video</a>",
                LinkSanitizer.sanitizeText(
                        "<a href=\"https://www.youtube.com/watch?v=abc123&amp;si=xyz&amp;t=42#chapter&section\">video</a>"));
    }

    @Test
    public void nullAndEmptyArePreserved() {
        assertNull(LinkSanitizer.sanitizeUrl(null));
        assertEquals("", LinkSanitizer.sanitizeUrl(""));
        assertNull(LinkSanitizer.sanitizeText(null));
        assertEquals("", LinkSanitizer.sanitizeText(""));
    }
}
