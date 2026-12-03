package org.hdsl.studio;

import jakarta.servlet.http.HttpServletRequest;
import org.jetbrains.annotations.Nullable;

/**
 * The door every /api/* request passes through, including SSE (docs/studio.md
 * §1.2). Implementations: LocalAuthGate (standalone), TrustPanelGate (managed).
 */
public interface AuthGate {

    /** @return the caller, or null when the request must be rejected with 401. */
    @Nullable Identity authenticate(HttpServletRequest req);
}
