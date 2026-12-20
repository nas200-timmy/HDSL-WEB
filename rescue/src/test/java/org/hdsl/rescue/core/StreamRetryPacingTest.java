/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.hdsl.rescue.model.ModelHttpException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Retry pacing: a rate limit is answered on the endpoint's schedule, not on
/// a fixed 800 ms that only spends the quota the pause was protecting.
class StreamRetryPacingTest {

    @Test
    void backoffDoublesFromOneSecondAndIsCapped() {
        assertEquals(1_000, AgentLoop.retryDelayMillis(1, null));
        assertEquals(2_000, AgentLoop.retryDelayMillis(2, null));
        assertEquals(4_000, AgentLoop.retryDelayMillis(3, null));
        assertEquals(8_000, AgentLoop.retryDelayMillis(4, null));
        assertEquals(30_000, AgentLoop.retryDelayMillis(20, null), "the cap keeps a turn responsive");
    }

    @Test
    void aRetryAfterHeaderWins() {
        ModelHttpException limited = new ModelHttpException(429, "slow down", Duration.ofSeconds(20));
        assertEquals(20_000, AgentLoop.retryDelayMillis(1, limited));
        // Even on the third attempt the endpoint's own schedule is used.
        assertEquals(20_000, AgentLoop.retryDelayMillis(3, limited));
    }

    /// A server asking for a pause longer than a watched turn can bear is
    /// clamped: better to end the turn than to sit silent for ten minutes.
    @Test
    void anAbsurdRetryAfterIsClamped() {
        ModelHttpException limited = new ModelHttpException(503, "overloaded", Duration.ofMinutes(10));
        assertEquals(ModelHttpException.MAX_RETRY_AFTER_MILLIS,
                AgentLoop.retryDelayMillis(1, limited));
        assertTrue(ModelHttpException.MAX_RETRY_AFTER_MILLIS <= 120_000);
    }

    /// A rate limit that sent no `Retry-After` still backs off exponentially.
    @Test
    void aRateLimitWithoutRetryAfterFallsBackToBackoff() {
        ModelHttpException limited = new ModelHttpException(429, "slow down", null);
        assertFalse(limited.hasRetryAfter());
        assertEquals(1_000, AgentLoop.retryDelayMillis(1, limited));
        assertEquals(4_000, AgentLoop.retryDelayMillis(3, limited));
    }

    @Test
    void retryableStatusesAreRateLimitsServerFaultsAndTimeouts() {
        assertTrue(new ModelHttpException(429, "", null).retryable());
        assertTrue(new ModelHttpException(503, "", null).retryable());
        assertTrue(new ModelHttpException(500, "", null).retryable());
        assertTrue(new ModelHttpException(408, "", null).retryable());
        assertFalse(new ModelHttpException(401, "", null).retryable(), "a bad key never recovers");
        assertFalse(new ModelHttpException(400, "", null).retryable());
        assertFalse(new ModelHttpException(413, "", null).retryable());
    }

    /// The typed failure keeps the plain message a log or a notice already
    /// showed, so nothing reading `getMessage()` has to change.
    @Test
    void messageStaysTheReadableOne() {
        ModelHttpException limited = new ModelHttpException(429, "rate limited", null);
        assertEquals("model endpoint answered HTTP 429: rate limited", limited.getMessage());
        assertEquals(429, limited.statusCode());
    }

    @Test
    void retryAfterParsesSecondsDatesAndGarbage() {
        assertEquals(Duration.ofSeconds(30), ModelHttpException.parseRetryAfter("30"));
        assertEquals(Duration.ofSeconds(0), ModelHttpException.parseRetryAfter("0"));
        assertEquals(null, ModelHttpException.parseRetryAfter("not-a-number-or-date"));
        assertEquals(null, ModelHttpException.parseRetryAfter("  "));
        // An HTTP-date in the past is "now", not a negative sleep.
        Duration past = ModelHttpException.parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT");
        assertEquals(Duration.ZERO, past);
    }

    /// A bare transport error carries no status: still retried, still backed
    /// off by attempt number.
    @Test
    void aPlainIOExceptionUsesTheBackoff() {
        IOException reset = new IOException("java.net.SocketException: connection reset");
        assertEquals(2_000, AgentLoop.retryDelayMillis(2, reset));
    }
}
