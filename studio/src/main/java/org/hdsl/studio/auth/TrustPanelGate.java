package org.hdsl.studio.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.hdsl.studio.AuthGate;
import org.hdsl.studio.Identity;
import org.jetbrains.annotations.Nullable;

/**
 * MANAGED mode (docs/studio.md §1.2): the request must arrive from loopback
 * (the panel proxies on the same host) AND carry the launch token in
 * X-Studio-Token. The token exists only in process memory and the panel's
 * environment — never on disk, never in logs.
 */
public final class TrustPanelGate implements AuthGate {

    private final byte[] expectedToken;

    public TrustPanelGate(String launchToken) {
        this.expectedToken = launchToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public @Nullable Identity authenticate(HttpServletRequest req) {
        if (!isLoopback(req.getRemoteAddr())) return null;
        String token = req.getHeader("X-Studio-Token");
        if (token == null) return null;
        if (!MessageDigest.isEqual(expectedToken, token.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        return Identity.PANEL;
    }

    private static boolean isLoopback(String addr) {
        return "127.0.0.1".equals(addr) || "::1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr);
    }
}
