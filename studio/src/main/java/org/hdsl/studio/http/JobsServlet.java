package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.Identity;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobException;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.server.Json;

/**
 * /api/jobs — create (idempotent via clientRequestId), list, get, cancel,
 * approve/reject, delete/purge (docs/studio.md §6).
 *
 * <p>删除只针对终态任务（运行中的任务必须先取消）：删的是 job 记录，
 * 产出的素材保留在素材库里，只解除 job_id 关联。
 */
public final class JobsServlet extends HttpServlet {

    private final JobEngine engine;

    public JobsServlet(JobEngine engine) {
        this.engine = engine;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try {
            String id = pathId(req);
            if (id != null) {
                JobView job = engine.get(id);
                if (job == null) {
                    Json.error(res, 404, "invalid_params", "任务不存在");
                    return;
                }
                Json.ok(res, job);
                return;
            }
            String state = req.getParameter("state");
            int limit = Math.min(200, intParam(req, "limit", 100));
            Json.ok(res, engine.list(state, limit));
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String id = pathId(req);
        if (id == null) {
            Json.error(res, 400, "invalid_params", "缺少任务 id");
            return;
        }
        try {
            engine.delete(id);
            JsonObject o = new JsonObject();
            o.addProperty("deleted", 1);
            Json.ok(res, o);
        } catch (JobException e) {
            // 运行中/排队中的任务不能直接删：job_not_terminal，先取消再删。
            Json.error(res, 400, e.code(), e.getMessage());
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "删除任务失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        Identity identity = (Identity) req.getAttribute("identity");
        String id = pathId(req);
        try {
            // /sweep 与 /purge 先于 id 分支判断——否则会被当成任务 id
            if ("/sweep".equals(req.getPathInfo())) {
                sweep(req, res, identity);
                return;
            }
            if ("/purge".equals(req.getPathInfo())) {
                purge(req, res);
                return;
            }
            if (id != null) {
                switch (action(req)) {
                    case "cancel" -> engine.cancel(id);
                    case "approve" -> engine.approve(id, identity.id());
                    case "reject" -> engine.reject(id, identity.id());
                    default -> {
                        Json.error(res, 404, "invalid_params", "未知操作");
                        return;
                    }
                }
                Json.ok(res, engine.get(id));
                return;
            }
            create(req, res, identity);
        } catch (JobException e) {
            Json.error(res, 400, e.code(), e.getMessage());
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "任务操作失败");
        }
    }

    /** POST /api/jobs/sweep：seed 连续扫，原子入队（§2.10）。 */
    private void sweep(HttpServletRequest req, HttpServletResponse res, Identity identity)
            throws IOException, JobException, SQLException {
        JsonObject body = Json.body(req);
        String sweepId = body.has("sweepId") ? body.get("sweepId").getAsString() : null;
        if (sweepId == null || sweepId.isBlank()) {
            Json.error(res, 400, "invalid_params", "缺少 sweepId（幂等键）");
            return;
        }
        JsonObject params = body.has("params") ? body.getAsJsonObject("params") : new JsonObject();
        int seedFrom = body.has("seedFrom") ? body.get("seedFrom").getAsInt() : 0;
        int count = body.has("count") ? body.get("count").getAsInt() : 4;
        var views = engine.sweep(
                body.has("projectId") && !body.get("projectId").isJsonNull()
                        ? body.get("projectId").getAsString() : null,
                identity.id(),
                body.has("actor") ? body.get("actor").getAsString() : "user",
                body.get("kind").getAsString(),
                body.get("provider").getAsString(),
                body.get("model").getAsString(),
                params, seedFrom, count, sweepId);
        Json.created(res, views);
    }

    /** POST /api/jobs/purge：{states:[...]} 或 {ids:[...]}，返回删除数量。 */
    private void purge(HttpServletRequest req, HttpServletResponse res)
            throws IOException, JobException, SQLException {
        JsonObject body = Json.body(req);
        List<String> ids = stringList(body, "ids");
        List<String> states = stringList(body, "states");
        int deleted = engine.purge(ids, states);
        JsonObject o = new JsonObject();
        o.addProperty("deleted", deleted);
        Json.ok(res, o);
    }

    private static List<String> stringList(JsonObject body, String key) {
        if (!body.has(key) || body.get(key).isJsonNull()) return null;
        JsonArray arr = body.getAsJsonArray(key);
        List<String> out = new ArrayList<>();
        for (var el : arr) {
            if (!el.isJsonNull()) out.add(el.getAsString());
        }
        return out;
    }

    private void create(HttpServletRequest req, HttpServletResponse res, Identity identity)
            throws IOException, JobException, SQLException {
        JsonObject body = Json.body(req);
        String clientRequestId = body.has("clientRequestId")
                ? body.get("clientRequestId").getAsString() : null;
        if (clientRequestId == null || clientRequestId.isBlank()) {
            // Without the idempotency key a retry would double-spend (§8).
            Json.error(res, 400, "invalid_params", "缺少 clientRequestId（幂等键）");
            return;
        }
        String kind = body.get("kind").getAsString();
        String provider = body.get("provider").getAsString();
        String model = body.get("model").getAsString();
        JsonObject params = body.has("params") ? body.getAsJsonObject("params") : new JsonObject();
        String projectId = body.has("projectId") && !body.get("projectId").isJsonNull()
                ? body.get("projectId").getAsString() : null;
        String actor = body.has("actor") ? body.get("actor").getAsString() : "user";

        List<MediaProvider.Reference> references = new ArrayList<>();
        if (body.has("references")) {
            for (var el : body.getAsJsonArray("references")) {
                JsonObject r = el.getAsJsonObject();
                references.add(new MediaProvider.Reference(
                        r.get("assetId").getAsString(),
                        r.get("role").getAsString(),
                        r.has("weight") ? r.get("weight").getAsDouble() : 1.0,
                        r.has("sort") ? r.get("sort").getAsInt() : 0));
            }
        }
        JobView job = engine.submit(projectId, identity.id(), actor, kind, provider, model,
                params, references, clientRequestId);
        Json.created(res, job);
    }

    private static String pathId(HttpServletRequest req) {
        String p = req.getPathInfo();
        if (p == null || p.equals("/")) return null;
        String[] parts = p.split("/");
        return parts.length >= 2 ? parts[1] : null;
    }

    private static String action(HttpServletRequest req) {
        String[] parts = req.getPathInfo().split("/");
        return parts.length >= 3 ? parts[2] : "";
    }

    private static int intParam(HttpServletRequest req, String name, int def) {
        String v = req.getParameter(name);
        return v == null ? def : Integer.parseInt(v);
    }
}
