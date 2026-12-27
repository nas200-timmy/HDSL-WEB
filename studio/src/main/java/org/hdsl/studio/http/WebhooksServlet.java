package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.server.Json;
import org.hdsl.studio.server.Log;

/**
 * /api/webhooks/{provider}（docs/studio.md §2.4/§6）：回调必然重复——
 * 验签 + 去重表 + 幂等，重复投递返回 200 且不再处理。
 *
 * 轮询是兜底线（JobEngine 每 500ms 一拍），webhook 的价值是**快**：
 * 失败秒级落态，成功触发立即重查而不是等下一拍。
 */
public final class WebhooksServlet extends HttpServlet {

    private final Db db;
    private final JobEngine engine;

    public WebhooksServlet(Db db, JobEngine engine) {
        this.db = db;
        this.engine = engine;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String provider = req.getPathInfo() != null && req.getPathInfo().length() > 1
                ? req.getPathInfo().substring(1) : "";
        if (provider.isBlank()) {
            Json.error(res, 404, "invalid_params", "未知供应商");
            return;
        }
        String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        // svix 风格验签（§2.9：HMAC over "{id}.{timestamp}.{body}"，300 秒容差）。
        // 没配密钥（provider_key 里 webhook:<provider> 行）时不验签，但照样去重。
        if (!verifyIfConfigured(req, provider, body)) {
            Json.error(res, 401, "unauthorized", "webhook 验签失败");
            return;
        }

        JsonObject payload;
        try {
            payload = JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            Json.error(res, 400, "invalid_params", "body 不是 JSON");
            return;
        }
        String requestId = payload.has("request_id") ? payload.get("request_id").getAsString()
                : req.getHeader("svix-id");
        if (requestId == null) {
            Json.error(res, 400, "invalid_params", "缺 request_id");
            return;
        }

        // 去重表：同一 request_id 的同一状态只处理一次（§2.4 官方原话就是必然重复）
        String status = payload.has("status") ? payload.get("status").getAsString() : "UNKNOWN";
        if (!firstSeen(requestId, status)) {
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("deduplicated", true);
            Json.ok(res, o);
            return;
        }

        engine.onWebhook(requestId, status, payload);
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        Json.ok(res, o);
    }

    /** @return true = 第一次见，该处理 */
    private boolean firstSeen(String requestId, String status) throws IOException {
        try {
            db.writeLock().lock();
            try {
                int attempt = 1;
                try (PreparedStatement q = db.conn().prepareStatement(
                        "SELECT COUNT(*) FROM webhook_event WHERE request_id = ?")) {
                    q.setString(1, requestId);
                    try (ResultSet rs = q.executeQuery()) {
                        if (rs.next()) attempt = rs.getInt(1) + 1;
                    }
                }
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO webhook_event(request_id, kind, attempt, received_at)"
                                + " VALUES(?,?,?,?)")) {
                    ps.setString(1, requestId);
                    ps.setString(2, status);
                    ps.setInt(3, attempt);
                    ps.setLong(4, System.currentTimeMillis());
                    ps.executeUpdate();
                    return true;
                } catch (java.sql.SQLIntegrityConstraintViolationException conflict) {
                    return false; // 主键已存在 = 重复投递
                }
            } finally {
                db.writeLock().unlock();
            }
        } catch (SQLException e) {
            Log.warn("[studio] webhook dedup write failed: " + e.getMessage());
            return false; // 写不进去宁可不处理，也不重复出图（§2.4）
        }
    }

    private boolean verifyIfConfigured(HttpServletRequest req, String provider, String body) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT key_enc FROM provider_key WHERE id = ?")) {
            ps.setString(1, "webhook:" + provider);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return true; // 没配密钥：不验签但去重（见类注释）
            }
        } catch (SQLException e) {
            return false;
        }
        // 密钥已配置时的完整验签：svix-id / svix-timestamp / svix-signature
        try {
            String id = req.getHeader("svix-id");
            String ts = req.getHeader("svix-timestamp");
            String sig = req.getHeader("svix-signature");
            if (id == null || ts == null || sig == null) return false;
            long timestamp = Long.parseLong(ts);
            if (Math.abs(System.currentTimeMillis() / 1000 - timestamp) > 300) return false;
            String secret;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT key_enc FROM provider_key WHERE id = ?")) {
                ps.setString(1, "webhook:" + provider);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    // webhook 密钥不走 KeyVault（它是对称验签密钥，运营粘贴进来）
                    secret = rs.getString(1);
                }
            }
            String signed = id + "." + ts + "." + body;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = java.util.Base64.getEncoder()
                    .encodeToString(mac.doFinal(signed.getBytes(StandardCharsets.UTF_8)));
            for (String candidate : sig.split(" ")) {
                String v = candidate.startsWith("v1,") ? candidate.substring(3) : candidate;
                if (java.security.MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        v.getBytes(StandardCharsets.UTF_8))) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            Log.warn("[studio] webhook verify error: " + e.getMessage());
            return false;
        }
    }
}
