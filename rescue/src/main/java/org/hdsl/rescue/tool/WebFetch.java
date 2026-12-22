/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The HTTP fetching and HTML-to-text extraction behind `FetchURL`, in pure
/// Java (no HTML parser dependency) so it works in every environment.
///
/// The behaviour mirrors kimi code's `FetchURL`: only http(s) URLs; at most
/// 10 redirects, followed by hand so every hop is scheme-checked; a 30-second
/// total budget covering connect, redirects and the body read; a 5 MB body
/// cap; HTML pages are reduced to their main text (title kept, scripts,
/// styles, navigation and markup removed); plain text, Markdown, JSON and XML
/// are returned verbatim; and the result says which of the two it is.
@NotNullByDefault
final class WebFetch {

    /// The finished fetch: the page text (extracted or verbatim) and how it
    /// was obtained.
    record Page(String requestedUrl, String finalUrl, int status, String contentType,
                String text, boolean extracted, boolean truncated) {
    }

    /// Maximum characters returned to the model (the tool's own bound).
    static final int MAX_CHARS = 12_000;
    /// Maximum response body accepted (5 MB).
    static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 10;
    private static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0.0.0 Safari/537.36 HDSL-Rescue/1.0";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private WebFetch() {
    }

    static Page fetch(@Nullable String rawUrl) throws ToolException {
        return fetch(rawUrl, null);
    }

    static Page fetch(@Nullable String rawUrl, @Nullable org.hdsl.rescue.core.ToolContext ctx) throws ToolException {
        URI start = parseHttpUrl(rawUrl);
        long deadline = System.nanoTime() + TOTAL_TIMEOUT.toNanos();
        URI current = start;
        for (int hop = 0; ; hop++) {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                throw new ToolException("Failed to fetch URL: request timed out after "
                        + TOTAL_TIMEOUT.toSeconds() + " seconds. " + start);
            }
            Duration remaining = Duration.ofNanos(remainingNanos);
            HttpRequest request = HttpRequest.newBuilder(current)
                    .timeout(remaining)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,"
                            + "text/plain;q=0.9,application/json;q=0.8,*/*;q=0.5")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .GET()
                    .build();
            HttpResponse<InputStream> response;
            java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> pending = HTTP.sendAsync(
                    request, HttpResponse.BodyHandlers.ofInputStream());
            Runnable removePendingCancel = ctx == null ? () -> { } : ctx.onCancel(() -> pending.cancel(true));
            try {
                response = pending.get();
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof HttpTimeoutException) {
                    throw new ToolException("Failed to fetch URL: request timed out after "
                            + TOTAL_TIMEOUT.toSeconds() + " seconds. " + start);
                }
                throw new ToolException("Failed to fetch URL due to network error: " + current
                        + " — " + describe(cause));
            } catch (java.util.concurrent.CancellationException e) {
                throw new ToolException("Fetching was cancelled.");
            } catch (InterruptedException e) {
                pending.cancel(true);
                Thread.currentThread().interrupt();
                throw new ToolException("Fetching was interrupted.");
            } finally {
                removePendingCancel.run();
            }

            int status = response.statusCode();
            if (isRedirect(status)) {
                closeQuietly(response.body());
                String location = response.headers().firstValue("location").orElse(null);
                if (location == null || location.isBlank()) {
                    throw new ToolException("Failed to fetch URL: HTTP " + status
                            + " redirect without a Location header. " + current);
                }
                if (hop >= MAX_REDIRECTS) {
                    throw new ToolException("Too many redirects while fetching \"" + start
                            + "\" (limit " + MAX_REDIRECTS + ").");
                }
                URI next;
                try {
                    next = current.resolve(location.trim());
                } catch (IllegalArgumentException e) {
                    throw new ToolException("Failed to fetch URL: invalid redirect location \""
                            + location + "\" from " + current);
                }
                current = parseHttpUrl(next.toString());
                continue;
            }

            String contentTypeHeader = response.headers().firstValue("content-type").orElse("");
            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new ToolException("Failed to fetch URL. Status: " + status + ". " + current);
            }
            long declared = parseContentLength(response.headers().firstValue("content-length").orElse(null));
            if (declared > MAX_BYTES) {
                closeQuietly(response.body());
                throw new ToolException("Failed to fetch URL: response body too large ("
                        + declared + " bytes exceeds the " + (MAX_BYTES / (1024 * 1024)) + " MB limit). "
                        + current);
            }
            byte[] body;
            try (InputStream responseBody = response.body()) {
                Runnable removeBodyCancel = ctx == null ? () -> { }
                        : ctx.onCancel(() -> closeQuietly(responseBody));
                try {
                    body = readBody(responseBody, deadline, current);
                } finally {
                    removeBodyCancel.run();
                }
            } catch (java.io.IOException e) {
                throw new ToolException("Failed to fetch URL due to read error: " + describe(e));
            }
            String text = decode(body, contentTypeHeader);
            String contentType = mediaType(contentTypeHeader);
            boolean html = contentType.contains("html") || contentType.contains("xhtml");
            if (contentType.isEmpty()) {
                html = looksLikeHtml(text);
            }
            boolean textual = html
                    || contentType.startsWith("text/")
                    || contentType.equals("application/json") || contentType.endsWith("+json")
                    || contentType.equals("application/xml") || contentType.endsWith("+xml")
                    || contentType.equals("application/javascript")
                    || contentType.equals("application/x-javascript");
            if (!textual) {
                throw new ToolException("Failed to fetch URL: unsupported content type \""
                        + (contentType.isEmpty() ? "(none)" : contentType) + "\" for " + current
                        + " — FetchURL only reads HTML and text pages.");
            }
            boolean extracted = false;
            String content;
            if (html) {
                Extracted parsed = extractText(text);
                if (parsed.text().isBlank()) {
                    throw new ToolException("Failed to extract meaningful content from the page. "
                            + "The page may require JavaScript to render. " + current);
                }
                content = parsed.title() == null || parsed.title().isBlank()
                        ? parsed.text()
                        : "# " + parsed.title() + "\n\n" + parsed.text();
                extracted = true;
            } else {
                content = text.strip();
            }
            // The page is untrusted: strip control characters / bidi controls /
            // lone surrogates and defang pseudo tool-call markup so quoting it
            // in a reply can never look like a call or garble the UI. Then cap
            // the length.
            content = org.hdsl.rescue.core.UntrustedContent.defang(content);
            boolean truncated = false;
            if (content.length() > MAX_CHARS) {
                content = content.substring(0, MAX_CHARS)
                        + "\n… (output truncated, " + content.length() + " characters total)";
                truncated = true;
            }
            return new Page(start.toString(), current.toString(), status, contentTypeHeader.trim(),
                    content, extracted, truncated);
        }
    }

    /// Validates an absolute http(s) URL, with an explicit message for other
    /// schemes and for malformed input.
    static URI parseHttpUrl(@Nullable String rawUrl) throws ToolException {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ToolException("url is required");
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new ToolException("Invalid URL: \"" + trimmed + "\"");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new ToolException("Unsupported URL scheme \""
                    + (scheme == null ? "(none)" : scheme) + "\" — only http(s) URLs are supported. \""
                    + trimmed + "\"");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ToolException("Invalid URL (no host): \"" + trimmed + "\"");
        }
        return uri;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /// Reads the body under both the byte cap and the overall deadline. A
    /// watchdog closes the stream when the deadline passes so a stalled server
    /// cannot hold the turn past the limit.
    private static byte[] readBody(InputStream in, long deadlineNanos, URI url) throws ToolException {
        long remainingMs = Math.max(1, (deadlineNanos - System.nanoTime()) / 1_000_000);
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(remainingMs);
                closeQuietly(in);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "rescue-fetch-deadline");
        watchdog.setDaemon(true);
        watchdog.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            byte[] chunk = new byte[16 * 1024];
            int read;
            while ((read = in.read(chunk)) >= 0) {
                out.write(chunk, 0, read);
                if (out.size() > MAX_BYTES) {
                    throw new ToolException("Failed to fetch URL: response body too large "
                            + "(exceeds the " + (MAX_BYTES / (1024 * 1024)) + " MB limit). " + url);
                }
                if (System.nanoTime() > deadlineNanos) {
                    throw new ToolException("Failed to fetch URL: request timed out after "
                            + TOTAL_TIMEOUT.toSeconds() + " seconds. " + url);
                }
            }
        } catch (IOException e) {
            if (System.nanoTime() > deadlineNanos) {
                throw new ToolException("Failed to fetch URL: request timed out after "
                        + TOTAL_TIMEOUT.toSeconds() + " seconds. " + url);
            }
            throw new ToolException("Failed to fetch URL while reading the response: "
                    + describe(e) + " — " + url);
        } finally {
            watchdog.interrupt();
            closeQuietly(in);
        }
        return out.toByteArray();
    }

    private static long parseContentLength(@Nullable String header) {
        if (header == null || header.isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String mediaType(@Nullable String contentTypeHeader) {
        if (contentTypeHeader == null) {
            return "";
        }
        String value = contentTypeHeader.trim().toLowerCase(Locale.ROOT);
        int semi = value.indexOf(';');
        return (semi >= 0 ? value.substring(0, semi) : value).trim();
    }

    private static String decode(byte[] body, @Nullable String contentTypeHeader) {
        Charset charset = StandardCharsets.UTF_8;
        String header = contentTypeHeader == null ? "" : contentTypeHeader;
        Matcher matcher = Pattern.compile("(?i)charset\\s*=\\s*\"?([A-Za-z0-9._-]+)").matcher(header);
        if (matcher.find()) {
            try {
                charset = Charset.forName(matcher.group(1));
            } catch (RuntimeException ignored) {
                charset = StandardCharsets.UTF_8;
            }
        }
        String text = new String(body, charset);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text;
    }

    private static boolean looksLikeHtml(String text) {
        String head = text.length() > 512 ? text.substring(0, 512) : text;
        String lower = head.toLowerCase(Locale.ROOT).trim();
        return lower.startsWith("<!doctype html") || lower.startsWith("<html")
                || lower.contains("<body") || lower.contains("<head");
    }

    private static void closeQuietly(@Nullable InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    // ---------------------------------------------------------------- html text

    /// The extracted page: its title (when one was found) and the main text.
    record Extracted(@Nullable String title, String text) {
    }

    private static final Pattern COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern TITLE = Pattern.compile("(?is)<title\\b[^>]*>(.*?)</title>");
    private static final Pattern OG_TITLE = Pattern.compile(
            "(?is)<meta\\b[^>]*?(?:property|name)\\s*=\\s*[\"'](?:og:title|twitter:title)[\"'][^>]*>");
    private static final Pattern META_CONTENT = Pattern.compile(
            "(?is)<meta\\b[^>]*?content\\s*=\\s*[\"']([^\"']*)[\"'][^>]*>");
    private static final Pattern DROP_BLOCKS = Pattern.compile(
            "(?is)<(script|style|noscript|template|svg|canvas|iframe|object|embed|form|head|"
                    + "nav|footer|aside)\\b[^>]*>.*?</\\1\\s*>");
    private static final Pattern ARTICLE = Pattern.compile("(?is)<article\\b[^>]*>(.*?)</article\\s*>");
    private static final Pattern MAIN = Pattern.compile("(?is)<main\\b[^>]*>(.*?)</main\\s*>");
    private static final Pattern BODY = Pattern.compile("(?is)<body\\b[^>]*>(.*?)</body\\s*>");
    private static final Pattern H1 = Pattern.compile("(?is)<h1\\b[^>]*>(.*?)</h1\\s*>");
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern BLOCK_CLOSE = Pattern.compile(
            "(?i)</(p|div|section|article|main|header|footer|aside|nav|ul|ol|li|tr|table|h[1-6]|"
                    + "blockquote|pre|dt|dd|figcaption|figure|details|summary|form)\\s*>");
    private static final Pattern LI_OPEN = Pattern.compile("(?i)<li\\b[^>]*>");
    private static final Pattern CELL = Pattern.compile("(?i)</?(td|th)\\b[^>]*>");
    private static final Pattern HR = Pattern.compile("(?i)<hr\\b[^>]*>");
    private static final Pattern TAG = Pattern.compile("(?s)<[^>]+>");
    private static final Pattern INLINE_SPACE = Pattern.compile("[ \\t\\u00A0\\u200B\\u200C\\u200D\\uFEFF]+");
    private static final Pattern ENTITY = Pattern.compile("&(#x?[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]+);");

    private static final Map<String, String> NAMED_ENTITIES = Map.ofEntries(
            Map.entry("amp", "&"), Map.entry("lt", "<"), Map.entry("gt", ">"),
            Map.entry("quot", "\""), Map.entry("apos", "'"), Map.entry("nbsp", " "),
            Map.entry("ensp", " "), Map.entry("emsp", " "), Map.entry("thinsp", " "),
            Map.entry("mdash", "—"), Map.entry("ndash", "–"), Map.entry("hellip", "…"),
            Map.entry("copy", "©"), Map.entry("reg", "®"), Map.entry("trade", "™"),
            Map.entry("laquo", "«"), Map.entry("raquo", "»"), Map.entry("ldquo", "“"),
            Map.entry("rdquo", "”"), Map.entry("lsquo", "‘"), Map.entry("rsquo", "’"),
            Map.entry("middot", "·"), Map.entry("bull", "•"), Map.entry("times", "×"),
            Map.entry("divide", "÷"), Map.entry("deg", "°"), Map.entry("euro", "€"),
            Map.entry("pound", "£"), Map.entry("yen", "¥"), Map.entry("cent", "¢"),
            Map.entry("sect", "§"), Map.entry("para", "¶"), Map.entry("plusmn", "±"),
            Map.entry("frac12", "½"), Map.entry("frac14", "¼"), Map.entry("frac34", "¾"),
            Map.entry("sup2", "²"), Map.entry("sup3", "³"), Map.entry("micro", "µ"),
            Map.entry("iexcl", "¡"), Map.entry("iquest", "¿"), Map.entry("larr", "←"),
            Map.entry("rarr", "→"), Map.entry("uarr", "↑"), Map.entry("darr", "↓"),
            Map.entry("harr", "↔"), Map.entry("shy", ""), Map.entry("zwj", ""),
            Map.entry("zwnj", ""), Map.entry("lrm", ""), Map.entry("rlm", ""));

    /// Reduces an HTML document to its title and readable main text. Prefers
    /// `<article>`/`<main>`/`<body>` when one of them carries a reasonable
    /// amount of text, otherwise falls back to the whole document.
    static Extracted extractText(String html) {
        String title = findTitle(html);
        String cleaned = COMMENT.matcher(html).replaceAll(" ");
        cleaned = DROP_BLOCKS.matcher(cleaned).replaceAll(" ");

        String candidate = pickContainer(cleaned);
        String text = htmlToText(candidate);
        if (text.length() < 200) {
            String whole = htmlToText(cleaned);
            if (whole.length() > text.length()) {
                text = whole;
            }
        }
        if (text.isBlank() && title != null) {
            text = title;
        }
        return new Extracted(title, text);
    }

    private static @Nullable String findTitle(String html) {
        Matcher title = TITLE.matcher(html);
        if (title.find()) {
            String value = cleanInline(title.group(1));
            if (!value.isBlank()) {
                return value;
            }
        }
        Matcher og = OG_TITLE.matcher(html);
        if (og.find()) {
            Matcher content = META_CONTENT.matcher(og.group());
            if (content.find()) {
                String value = cleanInline(content.group(1));
                if (!value.isBlank()) {
                    return value;
                }
            }
        }
        Matcher h1 = H1.matcher(html);
        if (h1.find()) {
            String value = cleanInline(h1.group(1));
            if (!value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String pickContainer(String cleaned) {
        String main = firstGroup(MAIN, cleaned);
        if (main != null && !htmlToText(main).isBlank()) {
            return main;
        }
        String article = firstGroup(ARTICLE, cleaned);
        if (article != null && !htmlToText(article).isBlank()) {
            return article;
        }
        String body = firstGroup(BODY, cleaned);
        if (body != null && !htmlToText(body).isBlank()) {
            return body;
        }
        return cleaned;
    }

    private static @Nullable String firstGroup(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String htmlToText(String html) {
        String text = BR.matcher(html).replaceAll("\n");
        text = HR.matcher(text).replaceAll("\n---\n");
        text = LI_OPEN.matcher(text).replaceAll("\n- ");
        text = CELL.matcher(text).replaceAll(" ");
        text = BLOCK_CLOSE.matcher(text).replaceAll("\n");
        text = TAG.matcher(text).replaceAll(" ");
        text = decodeEntities(text);
        StringBuilder out = new StringBuilder(text.length());
        boolean lastBlank = true;
        for (String rawLine : text.split("\n")) {
            String line = INLINE_SPACE.matcher(rawLine).replaceAll(" ").trim();
            if (line.isEmpty()) {
                if (!lastBlank) {
                    out.append('\n');
                }
                lastBlank = true;
                continue;
            }
            if (out.length() > 0 && !lastBlank) {
                out.append('\n');
            }
            out.append(line);
            lastBlank = false;
        }
        return out.toString().trim();
    }

    /// Tag-stripped single line with entities decoded (for titles).
    private static String cleanInline(String raw) {
        String text = TAG.matcher(raw).replaceAll(" ");
        text = decodeEntities(text);
        return INLINE_SPACE.matcher(text).replaceAll(" ").trim();
    }

    static String decodeEntities(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        Matcher matcher = ENTITY.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        int last = 0;
        while (matcher.find()) {
            out.append(text, last, matcher.start());
            last = matcher.end();
            String name = matcher.group(1);
            String replacement = null;
            if (name.startsWith("#")) {
                try {
                    int code = name.startsWith("#x") || name.startsWith("#X")
                            ? Integer.parseInt(name.substring(2), 16)
                            : Integer.parseInt(name.substring(1));
                    if (Character.isValidCodePoint(code) && code != 0) {
                        replacement = new String(Character.toChars(code));
                    }
                } catch (NumberFormatException ignored) {
                }
            } else {
                replacement = NAMED_ENTITIES.get(name.toLowerCase(Locale.ROOT));
            }
            if (replacement != null) {
                out.append(replacement);
            } else {
                out.append(text, matcher.start(), matcher.end());
            }
        }
        out.append(text, last, text.length());
        return out.toString();
    }
}
