package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import org.hdsl.studio.Identity;
import org.hdsl.studio.auth.LoginRateLimit;
import org.hdsl.studio.auth.Passwords;
import org.hdsl.studio.auth.Sessions;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/** Local accounts: first-run setup, login (rate-limited), logout, whoami. */
public final class AuthServlet extends HttpServlet {

    private final Db db;
    private final Sessions sessions;
    private final LoginRateLimit rateLimit;
    private final boolean localAccounts;

    public AuthServlet(Db db, Sessions sessions, LoginRateLimit rateLimit, boolean localAccounts) {
        this.db = db;
        this.sessions = sessions;
        this.rateLimit = rateLimit;
        this.localAccounts = localAccounts;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        Identity identity = (Identity) req.getAttribute("identity");
        JsonObject o = new JsonObject();
        o.addProperty("authenticated", identity != null);
        o.addProperty("name", identity != null ? identity.name() : null);
        o.addProperty("setupRequired", localAccounts && userCount() == 0);
        o.addProperty("managed", !localAccounts);
        Json.ok(res, o);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (!localAccounts) {
            // managed 模式：认证在面板侧，本地账号接口整体关闭。
            Json.error(res, 403, "invalid_params", "managed 模式没有本地账号");
            return;
        }
        switch (req.getPathInfo() == null ? "" : req.getPathInfo()) {
            case "/setup" -> setup(req, res);
            case "/login" -> login(req, res);
            case "/logout" -> logout(req, res);
            case "/password" -> changePassword(req, res);
            default -> Json.error(res, 404, "invalid_params", "未知接口");
        }
    }

    /** First-run only: creates the admin account. Refuses once any user exists. */
    private void setup(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (userCount() > 0) {
            Json.error(res, 403, "invalid_params", "已初始化，setup 关闭");
            return;
        }
        JsonObject body = Json.body(req);
        String username = text(body, "username", 1, 64);
        String password = text(body, "password", 8, 256);
        if (username == null || password == null) {
            Json.error(res, 400, "invalid_params", "用户名 1–64 字符，密码至少 8 位");
            return;
        }
        try {
            String userId = UUID.randomUUID().toString();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "INSERT INTO user(id, username, password_hash, created_at) VALUES(?,?,?,?)")) {
                ps.setString(1, userId);
                ps.setString(2, username);
                ps.setString(3, Passwords.hash(password.toCharArray()));
                ps.setLong(4, System.currentTimeMillis());
                ps.executeUpdate();
            }
            sessions.create(userId, res);
            Json.created(res, me(userId, username));
        } catch (Exception e) {
            Json.error(res, 500, "internal", "初始化失败");
        }
    }

    private void login(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String addr = req.getRemoteAddr();
        long lockedFor = rateLimit.lockedFor(addr);
        if (lockedFor > 0) {
            // Refused before PBKDF2 (docs/studio.md §1.2).
            Json.error(res, 429, "rate_limited", "尝试过多，请 " + (lockedFor / 60000 + 1) + " 分钟后再试");
            return;
        }
        JsonObject body = Json.body(req);
        String username = body.has("username") ? body.get("username").getAsString() : "";
        String password = body.has("password") ? body.get("password").getAsString() : "";
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, password_hash FROM user WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && Passwords.verify(password.toCharArray(), rs.getString(2))) {
                    rateLimit.onSuccess(addr);
                    sessions.create(rs.getString(1), res);
                    Json.ok(res, me(rs.getString(1), username));
                    return;
                }
            }
            rateLimit.onFailure(addr);
            Json.error(res, 401, "unauthorized", "用户名或密码不对");
        } catch (Exception e) {
            Json.error(res, 500, "internal", "登录失败");
        }
    }

    private void logout(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try {
            sessions.destroy(req, res);
        } catch (Exception ignored) {
        }
        Json.ok(res, new JsonObject());
    }

    /** Password change for the signed-in local account (STANDALONE only). */
    private void changePassword(HttpServletRequest req, HttpServletResponse res) throws IOException {
        Identity identity = (Identity) req.getAttribute("identity");
        if (identity == null) {
            Json.error(res, 401, "unauthorized", "未登录");
            return;
        }
        JsonObject body = Json.body(req);
        String oldPass = body.has("oldPassword") ? body.get("oldPassword").getAsString() : "";
        String newPass = text(body, "newPassword", 8, 256);
        if (newPass == null) {
            Json.error(res, 400, "invalid_params", "新密码至少 8 位");
            return;
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT password_hash FROM user WHERE id = ?")) {
            ps.setString(1, identity.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !Passwords.verify(oldPass.toCharArray(), rs.getString(1))) {
                    Json.error(res, 401, "unauthorized", "当前密码不对");
                    return;
                }
            }
            try (PreparedStatement upd = db.conn().prepareStatement(
                    "UPDATE user SET password_hash = ? WHERE id = ?")) {
                upd.setString(1, Passwords.hash(newPass.toCharArray()));
                upd.setString(2, identity.id());
                upd.executeUpdate();
            }
            // 改密码即踢掉其它会话：本机没登录的旧浏览器不能继续用。
            sessions.revokeOthers(identity.id(), req);
            Json.ok(res, new JsonObject());
        } catch (Exception e) {
            Json.error(res, 500, "internal", "修改失败");
        }
    }

    private int userCount() {
        try (PreparedStatement ps = db.conn().prepareStatement("SELECT COUNT(*) FROM user");
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (Exception e) {
            return 1; // fail closed: a broken db must not open setup
        }
    }

    private static JsonObject me(String id, String username) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("name", username);
        return o;
    }

    private static String text(JsonObject body, String key, int min, int max) {
        if (!body.has(key)) return null;
        String v = body.get(key).getAsString();
        return v.length() >= min && v.length() <= max ? v : null;
    }
}
