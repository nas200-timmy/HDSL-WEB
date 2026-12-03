package org.hdsl.studio.auth;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AuthTest {

    @Test
    void passwordHashRoundTrip() {
        String stored = Passwords.hash("correct horse battery staple".toCharArray());
        assertTrue(Passwords.verify("correct horse battery staple".toCharArray(), stored));
        assertFalse(Passwords.verify("wrong".toCharArray(), stored));
    }

    @Test
    void loginRateLimitLocksAfterFifteenFailures() {
        LoginRateLimit limit = new LoginRateLimit();
        String addr = "127.0.0.1";
        for (int i = 0; i < 15; i++) {
            assertEquals(0, limit.lockedFor(addr), "attempt " + i + " must not be locked yet");
            limit.onFailure(addr);
        }
        assertTrue(limit.lockedFor(addr) > 0, "15 failures → locked (§1.2)");
        limit.onSuccess(addr);
        assertEquals(0, limit.lockedFor(addr));
    }
}
