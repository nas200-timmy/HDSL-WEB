/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/// A non-2xx answer from a model endpoint, kept as a typed failure so the loop
/// can back off sensibly instead of re-reading the message text.
///
/// The status code and `Retry-After` are exactly what a rate limiter sends
/// while it wants the caller to wait; retrying after 800 ms (what the loop did
/// before this type existed) only burns the remaining quota. The message text
/// stays in [IOException#getMessage] so nothing that logs or reports the
/// failure changes.
@NotNullByDefault
public final class ModelHttpException extends IOException {

    /// A server asked for a pause longer than this: the request is better
    /// failed than stalled, because a turn the user is watching is blocked.
    public static final long MAX_RETRY_AFTER_MILLIS = 120_000L;

    private final int statusCode;
    private final long retryAfterMillis;

    /// @param statusCode   the HTTP status
    /// @param detail       the (already abbreviated) response body
    /// @param retryAfter   the parsed `Retry-After` header, or null when absent
    public ModelHttpException(int statusCode, String detail, Duration retryAfter) {
        super("model endpoint answered HTTP " + statusCode + ": " + detail);
        this.statusCode = statusCode;
        this.retryAfterMillis = retryAfter == null ? -1 : Math.max(0, retryAfter.toMillis());
    }

    /// The HTTP status the endpoint answered with.
    public int statusCode() {
        return statusCode;
    }

    /// Whether the endpoint named a pause, and how long it asked for.
    public boolean hasRetryAfter() {
        return retryAfterMillis >= 0;
    }

    /// The requested pause in milliseconds, clamped to
    /// [#MAX_RETRY_AFTER_MILLIS]; 0 when none was sent.
    public long retryAfterMillis() {
        return retryAfterMillis < 0 ? 0 : Math.min(retryAfterMillis, MAX_RETRY_AFTER_MILLIS);
    }

    /// Whether waiting and asking again can plausibly succeed: rate limits,
    /// server-side faults and timeouts. A 4xx other than 408/409/429 is the
    /// request's own fault (bad key, bad model, too long) and stays failed.
    public boolean retryable() {
        if (statusCode == 408 || statusCode == 409 || statusCode == 429) {
            return true;
        }
        if (statusCode >= 500 && statusCode <= 599) {
            return true;
        }
        return false;
    }

    /// Parses an HTTP `Retry-After` value: delay-seconds, or an HTTP-date.
    ///
    /// @param raw the header value, or null
    /// @return the pause, or null when absent/unparseable (a bad header must
    ///         not turn a rate limit into a hard failure)
    public static Duration parseRetryAfter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            long seconds = Long.parseLong(value);
            if (seconds < 0) {
                return null;
            }
            return Duration.ofSeconds(seconds);
        } catch (NumberFormatException ignored) {
            // Not delay-seconds; an HTTP-date is legal too.
        }
        try {
            ZonedDateTime when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration wait = Duration.between(ZonedDateTime.now(when.getZone()), when);
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
