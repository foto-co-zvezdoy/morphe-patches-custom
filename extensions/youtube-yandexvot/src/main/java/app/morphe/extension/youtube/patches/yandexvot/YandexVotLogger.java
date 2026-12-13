/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import android.util.Log;

import androidx.annotation.Nullable;

import java.net.URI;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Logger;

/**
 * In-memory ring-buffer logger (last 200 lines with [HH:mm:ss.SSS] timestamps)
 * for diagnosing Yandex VOT requests, audio downloads, transcoding, and uploads.
 * URLs and secret-looking parameters are redacted before anything is stored or
 * printed, because the dump can be copied to the clipboard by the user.
 */
final class YandexVotLogger {

    private static final int MAX_LINES = 200;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s\"'<>]+");
    private static final Pattern SECRET_PARAM_PATTERN = Pattern.compile(
            "(?i)(access_token|oauth_token|token|signature|sig|secret|expires|auth|key)=[^&\\s]+");
    private static final Pattern OAUTH_SCHEME_PATTERN = Pattern.compile("(?i)\\bOAuth\\s+\\S+");

    private static final Deque<String> buffer = new ArrayDeque<>(MAX_LINES);

    private YandexVotLogger() {}

    static synchronized void log(String message) {
        String safeMessage = redact(message);
        String line = "[" + LocalTime.now().format(TIME_FMT) + "] " + safeMessage;
        if (buffer.size() >= MAX_LINES) {
            buffer.removeFirst();
        }
        buffer.addLast(line);
        Logger.printInfo(() -> "YandexVOT: " + safeMessage);
    }

    static synchronized void log(String message, Throwable t) {
        log(message + "\n" + Log.getStackTraceString(t));
    }

    static synchronized String dump() {
        if (buffer.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : buffer) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line);
        }
        return sb.toString();
    }

    static synchronized void clear() {
        buffer.clear();
    }

    /**
     * Redacts signed/dynamic URLs (keeps scheme and host only, so diagnostics stay
     * readable) and secret-looking query parameters or OAuth tokens. Pure.
     */
    static String redact(@Nullable String message) {
        if (message == null) return "";
        // URLs first: their whole query (including any secret in it) is dropped,
        // and a "<redacted>" placeholder inside a URL would break URL matching.
        Matcher urlMatcher = URL_PATTERN.matcher(message);
        StringBuffer sb = new StringBuffer();
        while (urlMatcher.find()) {
            urlMatcher.appendReplacement(sb, Matcher.quoteReplacement(redactUrl(urlMatcher.group())));
        }
        urlMatcher.appendTail(sb);
        String result = SECRET_PARAM_PATTERN.matcher(sb.toString())
                .replaceAll("$1=<redacted>");
        return OAUTH_SCHEME_PATTERN.matcher(result).replaceAll("OAuth <redacted>");
    }

    private static String redactUrl(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme != null && host != null) {
                return scheme + "://" + host + "/<redacted>";
            }
        } catch (Exception ignored) {
            // Fall through to the fully redacted form below.
        }
        return "<redacted-url>";
    }
}
