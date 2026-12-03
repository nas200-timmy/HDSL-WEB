package org.hdsl.studio.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.hdsl.studio.Identity;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.util.Hashes;
import org.jetbrains.annotations.Nullable;

/**
 * Server-side sessions: the cookie carries a random token, the table keeps only
 * its SHA-256. HttpOnly + SameSite=Strict, Secure whenever TLS is on
 * (docs/studio.md §1.2).
 */
public final class Sessions {

    public static final String COOKIE = "st_session";
    private static final long TTL_MS = 30L * 24 * 3600 * 1000; // 30 days

    private final Db db;
    private final boolean secureCookie;

    public Sessions(Db db, boolean secureCookie) {
        this.db = db;
        this.secureCookie = secureCookie;
    }

    public String create(String userId, HttpServletResponse res) throws SQLException {
        String token = Hashes.randomToken();
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO session(token_hash, user_id, created_at, expires_at) VALUES(?,?,?,?)")) {
            ps.setString(1, Hashes.sha256Hex(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            ps.setString(2, userId);
            ps.setLong(3, now);
            ps.setLong(4, now + TTL_MS);
            ps.executeUpdate();
        }
        Cookie c = new Cookie(COOKIE, token);
        c.setHttpOnly(true);
        c.setSecure(secureCookie);
        c.setPath("/");
        c.setAttribute("SameSite", "Strict");
        c.setMaxAge((int) (TTL_MS / 1000));
        res.addCookie(c);
        return token;
    }

    public @Nullable Identity resolve(HttpServletRequest req) throws SQLException {
        if (req.getCookies() == null) return null;
        for (Cookie c : req.getCookies()) {
            if (!COOKIE.equals(c.getName())) continue;
            String hash = Hashes.sha256Hex(c.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT u.id, u.username FROM session s JOIN user u ON u.id = s.user_id"
                            + " WHERE s.token_hash = ? AND s.expires_at > ?")) {
                ps.setString(1, hash);
                ps.setLong(2, System.currentTimeMillis());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return new Identity(rs.getString(1), rs.getString(2));
                }
            }
        }
        return null;
    }

    /** Deletes every session of this user except the one on this request. */
    public void revokeOthers(String userId, HttpServletRequest req) throws SQLException {
        String keep = null;
        if (req.getCookies() != null) {
            for (Cookie c : req.getCookies()) {
                if (COOKIE.equals(c.getName())) {
                    keep = Hashes.sha256Hex(
                            c.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
        try (PreparedStatement ps = db.conn().prepareStatement(keep == null
                ? "DELETE FROM session WHERE user_id = ?"
                : "DELETE FROM session WHERE user_id = ? AND token_hash <> ?")) {
            ps.setString(1, userId);
            if (keep != null) ps.setString(2, keep);
            ps.executeUpdate();
        }
    }

    public void destroy(HttpServletRequest req, HttpServletResponse res) throws SQLException {
        if (req.getCookies() != null) {
            for (Cookie c : req.getCookies()) {
                if (!COOKIE.equals(c.getName())) continue;
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "DELETE FROM session WHERE token_hash = ?")) {
                    ps.setString(1, Hashes.sha256Hex(
                            c.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    ps.executeUpdate();
                }
            }
        }
        Cookie c = new Cookie(COOKIE, "");
        c.setPath("/");
        c.setMaxAge(0);
        c.setHttpOnly(true);
        c.setAttribute("SameSite", "Strict");
        res.addCookie(c);
    }
}
