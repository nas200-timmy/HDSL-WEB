package org.hdsl.studio.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.sql.SQLException;
import org.hdsl.studio.AuthGate;
import org.hdsl.studio.Identity;
import org.jetbrains.annotations.Nullable;

/** STANDALONE mode: session cookie against the local account table. */
public final class LocalAuthGate implements AuthGate {

    private final Sessions sessions;

    public LocalAuthGate(Sessions sessions) {
        this.sessions = sessions;
    }

    @Override
    public @Nullable Identity authenticate(HttpServletRequest req) {
        try {
            return sessions.resolve(req);
        } catch (SQLException e) {
            return null; // a broken session store must fail closed, never open
        }
    }
}
