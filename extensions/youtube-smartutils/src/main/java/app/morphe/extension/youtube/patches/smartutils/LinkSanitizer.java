/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.smartutils;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.IntentSender;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;

import androidx.annotation.Nullable;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Logger;

/**
 * Strips tracking query parameters from YouTube URLs when copied to the clipboard
 * or shared through Android Intents, preserving useful parameters such as v, t, list, index.
 * <p>
 * The URL core ({@link #sanitizeUrl(String)} / {@link #sanitizeText(String)}) is pure String
 * processing without {@code android.net.Uri}, so it can be unit tested on the JVM. It covers a
 * superset of the canonical {@code app.morphe.extension.shared.privacy.LinkSanitizer} parameters
 * ({@code si}, {@code is}, {@code feature}) plus {@code pp} and {@code utm_*}, and unlike the
 * canonical Uri-based implementation it preserves the original percent-encoding, parameter order
 * and duplicates, checks the host case-insensitively, and handles {@code &amp;} inside HTML text.
 * <p>
 * Foreign Intents are never mutated: callers pass copies owned by this class, and nested
 * chooser/clip intents are cloned before they are sanitized.
 */
@SuppressWarnings("unused")
public final class LinkSanitizer {

    // A URL may follow whitespace, a quote, '=', '>' (HTML markup) etc., but not a word/path
    // character (which would make it part of a longer token). Quotes and angle brackets are
    // excluded from the match itself, so an href="..." value stops at the closing quote.
    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_./~-])https?://[^\\s<>\"']+");

    private static final String TRAILING_PUNCTUATION = ".!?,;:)]}'\"";

    // HashSet/Arrays.asList instead of the Java 9 factory: it is not available on API 26.
    private static final Set<String> EXACT_TRACKING_PARAMS = new HashSet<>(Arrays.asList(
            "si",
            "is",
            "pp",
            "feature"
    ));

    private static final int MAX_INTENT_DEPTH = 3;

    private LinkSanitizer() {}

    /**
     * Injection point replacing {@link ClipboardManager#setPrimaryClip(ClipData)} in the
     * canonical YouTube copy-link method.
     */
    public static void setPrimaryClip(@Nullable ClipboardManager cm, @Nullable ClipData clip) {
        if (cm == null) return;
        if (clip == null) {
            try {
                cm.setPrimaryClip(null);
            } catch (RuntimeException ex) {
                Logger.printDebug(() -> "setPrimaryClip(null) failed: " + ex.getMessage());
            }
            return;
        }

        ClipData clipToWrite = clip;
        try {
            if (isSanitizerEnabled()) {
                clipToWrite = sanitizeClipData(clip);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "LinkSanitizer.setPrimaryClip sanitize failure", ex);
            clipToWrite = clip;
        }

        try {
            cm.setPrimaryClip(clipToWrite);
        } catch (RuntimeException ex) {
            Logger.printException(() -> "ClipboardManager.setPrimaryClip failure", ex);
            if (clipToWrite != clip) {
                try {
                    cm.setPrimaryClip(clip);
                } catch (RuntimeException retryEx) {
                    Logger.printDebug(() -> "Retry setPrimaryClip with original clip failed: "
                            + retryEx.getMessage());
                }
            }
        }
    }

    /**
     * Injection point replacing {@link Intent#createChooser(Intent, CharSequence)}
     * in the canonical YouTube share methods. The foreign target intent is cloned,
     * never mutated in place.
     */
    public static Intent createChooser(@Nullable Intent target, @Nullable CharSequence title) {
        try {
            if (!isSanitizerEnabled()) return Intent.createChooser(target, title);
            Intent targetCopy = copyOf(target);
            sanitizeOwnedIntent(targetCopy);
            return Intent.createChooser(targetCopy, title);
        } catch (Throwable ex) {
            Logger.printException(() -> "LinkSanitizer.createChooser failure", ex);
            return Intent.createChooser(target, title);
        }
    }

    /**
     * Injection point replacing {@link Intent#createChooser(Intent, CharSequence, IntentSender)}
     * in the canonical YouTube share methods. The foreign target intent is cloned,
     * never mutated in place.
     */
    public static Intent createChooser(@Nullable Intent target,
                                       @Nullable CharSequence title,
                                       @Nullable IntentSender sender) {
        try {
            if (!isSanitizerEnabled()) return Intent.createChooser(target, title, sender);
            Intent targetCopy = copyOf(target);
            sanitizeOwnedIntent(targetCopy);
            return Intent.createChooser(targetCopy, title, sender);
        } catch (Throwable ex) {
            Logger.printException(() -> "LinkSanitizer.createChooser failure", ex);
            return Intent.createChooser(target, title, sender);
        }
    }

    /**
     * Injection point placed right before {@code Intent.putExtra(String, String)} calls in the
     * canonical YouTube share methods. Returns the text unchanged while disabled, and the
     * original text if anything fails.
     */
    @Nullable
    public static String sanitizeForSharing(@Nullable String text) {
        if (text == null) return null;
        try {
            if (!isSanitizerEnabled()) return text;
            return sanitizeText(text);
        } catch (Throwable ex) {
            Logger.printException(() -> "LinkSanitizer.sanitizeForSharing failure", ex);
            return text;
        }
    }

    private static boolean isSanitizerEnabled() {
        return SmartUtilsSettings.isLinkSanitizerEnabled();
    }

    /**
     * Deep-copies the extras bundle on top of the Intent copy constructor: the constructor
     * alone shallow-copies the bundle, so {@code putExtra} on the copy could otherwise mutate
     * the foreign original. Nested intent values inside the bundle are still cloned again by
     * {@link #sanitizeIntentInternal} before any mutation.
     */
    @Nullable
    private static Intent copyOf(@Nullable Intent intent) {
        if (intent == null) return null;
        Intent copy = new Intent(intent);
        try {
            Bundle extras = intent.getExtras();
            if (extras != null) {
                copy.replaceExtras(new Bundle(extras));
            }
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Failed to copy intent extras: " + ex.getMessage());
        }
        return copy;
    }

    private static void sanitizeOwnedIntent(@Nullable Intent ownedIntent) {
        if (ownedIntent == null) return;
        try {
            if (isSanitizerEnabled()) {
                sanitizeIntentInternal(ownedIntent, 0);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "LinkSanitizer sanitize failure", ex);
        }
    }

    /**
     * Sanitizes an intent owned by the caller of this class (a copy). Nested intents inside
     * chooser intents are cloned again before sanitizing, so intents referenced from the
     * original foreign intent are left untouched.
     *
     * @return whether the intent changed.
     */
    private static boolean sanitizeIntentInternal(@Nullable Intent intent, int depth) {
        if (intent == null || depth > MAX_INTENT_DEPTH) return false;

        String action = intent.getAction();
        boolean isShareAction = Intent.ACTION_SEND.equals(action)
                || Intent.ACTION_SEND_MULTIPLE.equals(action)
                || Intent.ACTION_CHOOSER.equals(action)
                || Intent.ACTION_VIEW.equals(action);
        if (!isShareAction) return false;

        boolean modified = false;

        Uri data = intent.getData();
        if (data != null) {
            String raw = data.toString();
            String cleaned = sanitizeUrl(raw);
            if (!cleaned.equals(raw)) {
                intent.setDataAndType(Uri.parse(cleaned), intent.getType());
                modified = true;
            }
        }

        final Bundle extras;
        try {
            extras = intent.getExtras();
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Failed to read intent extras: " + ex.getMessage());
            return modified;
        }
        if (extras == null) return modified;

        try {
            if (extras.containsKey(Intent.EXTRA_TEXT)) {
                CharSequence extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (extraText != null) {
                    String original = extraText.toString();
                    String cleaned = sanitizeText(original);
                    if (!cleaned.equals(original)) {
                        intent.putExtra(Intent.EXTRA_TEXT, cleaned);
                        modified = true;
                    }
                }
            }
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Failed to sanitize EXTRA_TEXT: " + ex.getMessage());
        }

        try {
            if (extras.containsKey(Intent.EXTRA_HTML_TEXT)) {
                CharSequence extraHtml = intent.getCharSequenceExtra(Intent.EXTRA_HTML_TEXT);
                if (extraHtml != null) {
                    String original = extraHtml.toString();
                    String cleaned = sanitizeText(original);
                    if (!cleaned.equals(original)) {
                        intent.putExtra(Intent.EXTRA_HTML_TEXT, cleaned);
                        modified = true;
                    }
                }
            }
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Failed to sanitize EXTRA_HTML_TEXT: " + ex.getMessage());
        }

        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            try {
                if (extras.containsKey(Intent.EXTRA_TEXT)) {
                    ArrayList<CharSequence> textList = intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT);
                    if (textList != null) {
                        boolean changed = false;
                        ArrayList<CharSequence> updated = new ArrayList<>(textList.size());
                        for (CharSequence cs : textList) {
                            if (cs != null) {
                                String orig = cs.toString();
                                String cleaned = sanitizeText(orig);
                                if (!cleaned.equals(orig)) changed = true;
                                updated.add(cleaned);
                            } else {
                                updated.add(null);
                            }
                        }
                        if (changed) {
                            intent.putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, updated);
                            modified = true;
                        }
                    }
                }
            } catch (RuntimeException ex) {
                Logger.printDebug(() -> "Failed to sanitize EXTRA_TEXT list: " + ex.getMessage());
            }
        }

        if (Intent.ACTION_CHOOSER.equals(action)) {
            try {
                Intent nestedIntent = getParcelableExtraCompat(intent, Intent.EXTRA_INTENT, Intent.class);
                if (nestedIntent != null) {
                    Intent nestedCopy = copyOf(nestedIntent);
                    if (sanitizeIntentInternal(nestedCopy, depth + 1)) {
                        intent.putExtra(Intent.EXTRA_INTENT, nestedCopy);
                        modified = true;
                    }
                }
            } catch (RuntimeException ex) {
                Logger.printDebug(() -> "Failed to sanitize EXTRA_INTENT: " + ex.getMessage());
            }

            try {
                Parcelable[] initialIntents = getParcelableArrayExtraCompat(intent, Intent.EXTRA_INITIAL_INTENTS);
                if (initialIntents != null) {
                    Parcelable[] updatedIntents = null;
                    for (int i = 0; i < initialIntents.length; i++) {
                        if (initialIntents[i] instanceof Intent initialIntent) {
                            Intent initialCopy = copyOf(initialIntent);
                            if (sanitizeIntentInternal(initialCopy, depth + 1)) {
                                if (updatedIntents == null) {
                                    updatedIntents = initialIntents.clone();
                                }
                                updatedIntents[i] = initialCopy;
                            }
                        }
                    }
                    if (updatedIntents != null) {
                        intent.putExtra(Intent.EXTRA_INITIAL_INTENTS, updatedIntents);
                        modified = true;
                    }
                }
            } catch (RuntimeException ex) {
                Logger.printDebug(() -> "Failed to sanitize EXTRA_INITIAL_INTENTS: " + ex.getMessage());
            }
        }

        return modified;
    }

    @SuppressWarnings("deprecation")
    @Nullable
    private static <T extends Parcelable> T getParcelableExtraCompat(Intent intent, String key, Class<T> clazz) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(key, clazz);
        }
        Parcelable p = intent.getParcelableExtra(key);
        return clazz.isInstance(p) ? clazz.cast(p) : null;
    }

    @SuppressWarnings("deprecation")
    @Nullable
    private static Parcelable[] getParcelableArrayExtraCompat(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableArrayExtra(key, Parcelable.class);
        }
        return intent.getParcelableArrayExtra(key);
    }

    private static ClipData sanitizeClipData(ClipData clip) {
        ClipDescription description = clip.getDescription();
        if (description != null) {
            android.os.PersistableBundle extras = description.getExtras();
            if (extras != null && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) {
                return clip;
            }
        }

        int count = clip.getItemCount();
        if (count <= 0) return clip;

        boolean anyChanged = false;
        ClipData.Item[] newItems = new ClipData.Item[count];

        for (int i = 0; i < count; i++) {
            ClipData.Item item = clip.getItemAt(i);
            if (item == null) {
                // Keep the slot (as an empty item) instead of dropping positions on rebuild.
                newItems[i] = new ClipData.Item("");
                continue;
            }

            boolean itemChanged = false;

            CharSequence origText = item.getText();
            CharSequence newText = origText;
            if (origText != null) {
                String origStr = origText.toString();
                String cleanedStr = sanitizeText(origStr);
                if (!cleanedStr.equals(origStr)) {
                    newText = preserveSpans(origText, cleanedStr);
                    itemChanged = true;
                }
            }

            String origHtml = item.getHtmlText();
            String newHtml = origHtml;
            if (origHtml != null) {
                String cleanedHtml = sanitizeText(origHtml);
                if (!cleanedHtml.equals(origHtml)) {
                    newHtml = cleanedHtml;
                    itemChanged = true;
                }
            }

            Uri origUri = item.getUri();
            Uri newUri = origUri;
            if (origUri != null) {
                String origUriStr = origUri.toString();
                String cleanedUriStr = sanitizeUrl(origUriStr);
                if (!cleanedUriStr.equals(origUriStr)) {
                    newUri = Uri.parse(cleanedUriStr);
                    itemChanged = true;
                }
            }

            Intent origIntent = item.getIntent();
            Intent newIntent = origIntent;
            if (origIntent != null) {
                // Never mutate the foreign intent referenced by the original clip item.
                Intent intentCopy = copyOf(origIntent);
                if (sanitizeIntentInternal(intentCopy, 0)) {
                    newIntent = intentCopy;
                    itemChanged = true;
                }
            }

            if (itemChanged) {
                anyChanged = true;
                if (newHtml == null && newIntent == null && newUri == null) {
                    newItems[i] = new ClipData.Item(newText);
                } else {
                    newItems[i] = new ClipData.Item(newText, newHtml, newIntent, newUri);
                }
            } else {
                newItems[i] = item;
            }
        }

        if (!anyChanged) return clip;

        ClipDescription newDesc = description != null
                ? new ClipDescription(description)
                : new ClipDescription("", new String[]{ClipDescription.MIMETYPE_TEXT_PLAIN});
        ClipData result = new ClipData(newDesc, newItems[0]);
        for (int i = 1; i < count; i++) {
            result.addItem(newItems[i]);
        }
        return result;
    }

    /**
     * Copies spans from a changed spanned text onto the cleaned text, clamped to the new length
     * (span offsets can shift when tracking parameters are removed, so this is a best effort).
     */
    private static CharSequence preserveSpans(CharSequence original, String cleaned) {
        if (!(original instanceof Spanned spanned)) return cleaned;
        SpannableStringBuilder builder = new SpannableStringBuilder(cleaned);
        for (Object span : spanned.getSpans(0, original.length(), Object.class)) {
            int start = Math.min(spanned.getSpanStart(span), builder.length());
            int end = Math.min(spanned.getSpanEnd(span), builder.length());
            if (end > start) {
                builder.setSpan(span, start, end, spanned.getSpanFlags(span));
            }
        }
        return builder;
    }

    /**
     * Replaces any YouTube URLs found in {@code text} with sanitized versions.
     * Pure String processing; trailing sentence punctuation after a URL is left outside the URL.
     */
    @Nullable
    public static String sanitizeText(@Nullable String text) {
        if (text == null || text.isEmpty()) return text;
        String lower = text.toLowerCase(Locale.ROOT);
        if (!lower.contains("youtube.com") && !lower.contains("youtu.be")) {
            return text;
        }

        Matcher matcher = URL_PATTERN.matcher(text);
        StringBuilder sb = null;
        int lastEnd = 0;

        while (matcher.find()) {
            String candidate = matcher.group();
            int urlEnd = candidate.length();
            while (urlEnd > 0 && TRAILING_PUNCTUATION.indexOf(candidate.charAt(urlEnd - 1)) >= 0) {
                urlEnd--;
            }
            String urlPart = candidate.substring(0, urlEnd);
            String cleaned = sanitizeUrl(urlPart);
            if (!cleaned.equals(urlPart)) {
                if (sb == null) sb = new StringBuilder(text.length());
                sb.append(text, lastEnd, matcher.start());
                sb.append(cleaned);
                sb.append(candidate, urlEnd, candidate.length());
                lastEnd = matcher.end();
            }
        }

        if (sb == null) return text;
        sb.append(text, lastEnd, text.length());
        return sb.toString();
    }

    /**
     * Strips tracking query parameters (si, is, pp, feature, utm_*) from a single YouTube URL
     * while preserving useful parameters (v, t, list, index, etc.), their order, duplicates and
     * original encoding. Pure String processing.
     * <p>
     * An {@code &amp;} encoded query (as found in HTML) is understood and re-encoded the same way.
     */
    @Nullable
    public static String sanitizeUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) return url;
        String work = decodeHtmlAmpersands(url);
        boolean htmlEscaped = !work.equals(url);
        String result = sanitizeUrlInternal(work);
        // Nothing was stripped: return the original verbatim (still HTML-escaped),
        // instead of leaking the decoded working copy.
        if (result.equals(work)) return url;
        if (htmlEscaped) {
            result = reEncodeHtmlQuery(result);
        }
        return result;
    }

    /**
     * Decodes every case-insensitive {@code &amp;} variant ({@code &AMP;}, {@code &Amp;}, ...)
     * to {@code &} so HTML-escaped queries can be parsed as plain queries.
     */
    private static String decodeHtmlAmpersands(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int first = lower.indexOf("&amp;");
        if (first < 0) return url;
        StringBuilder sb = new StringBuilder(url.length());
        int copied = 0;
        int found = first;
        while (found >= 0) {
            sb.append(url, copied, found).append('&');
            copied = found + "&amp;".length();
            found = lower.indexOf("&amp;", copied);
        }
        sb.append(url, copied, url.length());
        return sb.toString();
    }

    /**
     * Re-encodes {@code &} separators inside the query segment only. The fragment (from the
     * first {@code #} on) is left untouched, so a plain {@code &} there stays plain.
     */
    private static String reEncodeHtmlQuery(String url) {
        int fragmentStart = url.indexOf('#');
        int queryStart = url.indexOf('?');
        if (queryStart < 0 || (fragmentStart >= 0 && fragmentStart < queryStart)) return url;
        int queryEnd = fragmentStart >= 0 ? fragmentStart : url.length();
        String head = url.substring(0, queryStart + 1);
        String query = url.substring(queryStart + 1, queryEnd);
        String fragment = fragmentStart >= 0 ? url.substring(fragmentStart) : "";
        return head + query.replace("&", "&amp;") + fragment;
    }

    private static String sanitizeUrlInternal(String url) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) return url;
        String scheme = url.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return url;

        int hostStart = schemeEnd + 3;
        int hostEnd = url.length();
        for (int i = hostStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                hostEnd = i;
                break;
            }
        }
        String hostPort = url.substring(hostStart, hostEnd);
        String host = hostPort;
        int atSign = host.lastIndexOf('@');
        if (atSign >= 0) host = host.substring(atSign + 1);
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        if (!isYouTubeHost(host)) return url;

        int fragmentStart = url.indexOf('#', hostStart);
        int queryStart = url.indexOf('?', hostStart);
        // A '?' after '#' belongs to the fragment, not to the query.
        if (queryStart < 0 || (fragmentStart >= 0 && fragmentStart < queryStart)) return url;
        int queryEnd = fragmentStart >= 0 ? fragmentStart : url.length();
        String query = url.substring(queryStart + 1, queryEnd);
        if (query.isEmpty()) return url;

        StringBuilder kept = null;
        boolean removed = false;
        for (String pair : query.split("&", -1)) {
            int eq = pair.indexOf('=');
            String name = eq >= 0 ? pair.substring(0, eq) : pair;
            if (isTrackingParameter(decodeQueryName(name))) {
                removed = true;
                continue;
            }
            if (kept == null) kept = new StringBuilder();
            if (kept.length() > 0) kept.append('&');
            kept.append(pair);
        }
        if (!removed) return url;

        StringBuilder result = new StringBuilder(url.length());
        result.append(url, 0, queryStart);
        if (kept != null && kept.length() > 0) {
            result.append('?').append(kept);
        }
        if (fragmentStart >= 0) {
            result.append(url.substring(fragmentStart));
        }
        return result.toString();
    }

    private static String decodeQueryName(String name) {
        try {
            // The (String, Charset) overload needs API 33; the name overload exists on API 26.
            return URLDecoder.decode(name, "UTF-8");
        } catch (IllegalArgumentException | UnsupportedEncodingException ex) {
            // Broken percent-encoding (e.g. "%zz"): keep the name as-is, it is not a tracker.
            return name;
        }
    }

    private static boolean isYouTubeHost(@Nullable String host) {
        if (host == null || host.isEmpty()) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".")) lower = lower.substring(0, lower.length() - 1);
        return lower.equals("youtu.be")
                || lower.equals("youtube.com")
                || lower.endsWith(".youtube.com");
    }

    private static boolean isTrackingParameter(@Nullable String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return EXACT_TRACKING_PARAMS.contains(lower) || lower.startsWith("utm_");
    }
}
