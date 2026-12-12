package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.agent.ShellTool;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.SettingsStore;
import org.hdsl.studio.server.Json;

/**
 * GET  /api/agent/policy  — agent 权限（shell 模式/白名单/超时）
 * POST /api/agent/policy  — 保存；立即生效（工具执行时读设置）
 * GET  /api/audit         — 最近审计（agent.shell / 审批等）
 */
public final class AgentPolicyServlet extends HttpServlet {

    private final SettingsStore settings;
    private final Db db;
    private final org.hdsl.studio.agent.ToolRegistry tools;

    public AgentPolicyServlet(SettingsStore settings, Db db,
                              org.hdsl.studio.agent.ToolRegistry tools) {
        this.settings = settings;
        this.db = db;
        this.tools = tools;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        boolean auditPath = "/audit".equals(path)
                || req.getServletPath().endsWith("/audit");
        try {
            if ("/tools".equals(path)) {
                JsonArray out = new JsonArray();
                String disabled = str("agent.disabledTools", "");
                for (var tool : tools.all()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", tool.name());
                    o.addProperty("description", tool.description());
                    o.addProperty("costsMoney", tool.costsMoney());
                    o.addProperty("enabled", !disabled.contains(tool.name()));
                    out.add(o);
                }
                JsonObject o = new JsonObject();
                o.add("tools", out);
                Json.ok(res, o);
                return;
            }
            if (auditPath) {
                int limit = intParam(req, "limit", 50);
                JsonArray out = new JsonArray();
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "SELECT action, subject, detail_json, created_at FROM audit"
                                + " ORDER BY created_at DESC LIMIT ?")) {
                    ps.setInt(1, Math.max(1, Math.min(200, limit)));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            JsonObject o = new JsonObject();
                            o.addProperty("action", rs.getString(1));
                            o.addProperty("subject", rs.getString(2));
                            o.addProperty("detail", rs.getString(3));
                            o.addProperty("createdAt", rs.getLong(4));
                            out.add(o);
                        }
                    }
                }
                JsonObject o = new JsonObject();
                o.add("entries", out);
                Json.ok(res, o);
                return;
            }
            JsonObject o = new JsonObject();
            o.addProperty("shellMode", str(ShellTool.MODE_KEY, "off"));
            o.addProperty("allowlist", str(ShellTool.ALLOW_KEY, ""));
            o.addProperty("timeoutSeconds", str(ShellTool.TIMEOUT_KEY, "20"));
            o.addProperty("disabledTools", str("agent.disabledTools", ""));
            o.addProperty("approvalMode", str("agent.shell.approval", "sensitive"));
            o.addProperty("sandboxMode", str(ShellTool.SANDBOX_KEY, ShellTool.SANDBOX_WORKSPACE));
            o.addProperty("workspace", "instance workspace");
            o.addProperty("shellRuntime", ShellTool.detectRuntime().name());
            Json.ok(res, o);
        } catch (Exception e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try {
            JsonObject body = Json.body(req);
            if (body.has("shellMode")) {
                String mode = body.get("shellMode").getAsString();
                if (!"off".equals(mode) && !"allowlist".equals(mode) && !"all".equals(mode)) {
                    Json.error(res, 400, "invalid_params", "模式只能是 off/allowlist/all");
                    return;
                }
                settings.put(ShellTool.MODE_KEY, mode);
            }
            if (body.has("allowlist")) {
                settings.put(ShellTool.ALLOW_KEY, body.get("allowlist").getAsString());
            }
            if (body.has("timeoutSeconds")) {
                settings.put(ShellTool.TIMEOUT_KEY,
                        String.valueOf(body.get("timeoutSeconds").getAsInt()));
            }
            if (body.has("sandboxMode")) {
                String mode = body.get("sandboxMode").getAsString();
                if (!ShellTool.SANDBOX_WORKSPACE.equals(mode)
                        && !ShellTool.SANDBOX_ALL.equals(mode)) {
                    Json.error(res, 400, "invalid_params",
                            "工作区沙箱只能是 workspace/all");
                    return;
                }
                settings.put(ShellTool.SANDBOX_KEY, mode);
            }
            if (body.has("approvalMode")) {
                String mode = body.get("approvalMode").getAsString();
                if (!"sensitive".equals(mode) && !"always".equals(mode) && !"never".equals(mode)) {
                    Json.error(res, 400, "invalid_params", "审批模式只能是 sensitive/always/never");
                    return;
                }
                settings.put("agent.shell.approval", mode);
            }
            if (body.has("disabledTools")) {
                var el = body.get("disabledTools");
                String csv;
                if (el.isJsonArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (var item : el.getAsJsonArray()) {
                        if (sb.length() > 0) sb.append(',');
                        sb.append(item.getAsString().strip());
                    }
                    csv = sb.toString();
                } else {
                    csv = el.getAsString();
                }
                settings.put("agent.disabledTools", csv);
            }
            Json.ok(res, new JsonObject());
        } catch (Exception e) {
            Json.error(res, 500, "internal", "保存失败");
        }
    }

    private String str(String key, String def) {
        try {
            String v = settings.get(key);
            return v == null || v.isBlank() ? def : v;
        } catch (Exception e) {
            return def;
        }
    }

    private static int intParam(HttpServletRequest req, String name, int def) {
        try {
            String v = req.getParameter(name);
            return v == null ? def : Integer.parseInt(v);
        } catch (Exception e) {
            return def;
        }
    }
}
