package org.hdsl.studio.http;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.concurrent.atomic.AtomicInteger;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** /api/jobs 删除/批量清理：终态才可删、运行中被拒、素材保留。 */
class JobsServletTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    JobsServlet servlet;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000,
                new org.hdsl.studio.moderation.ModerationService(dir));
        servlet = new JobsServlet(engine);
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private record Result(int status, JsonObject body) {
    }

    private Result call(String method, String path, String body) throws Exception {
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        AtomicInteger status = new AtomicInteger(200);
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getPathInfo" -> path;
                    case "getReader" -> new BufferedReader(new StringReader(body == null ? "" : body));
                    case "getMethod" -> method;
                    case "getAttribute" -> null;
                    case "toString" -> "request";
                    default -> defaultValue(m.getReturnType());
                });
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getWriter" -> writer;
                    case "setStatus" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "sendError" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "toString" -> "response";
                    default -> defaultValue(m.getReturnType());
                });
        switch (method) {
            case "POST" -> servlet.doPost(req, res);
            case "DELETE" -> servlet.doDelete(req, res);
            default -> throw new IllegalArgumentException(method);
        }
        String text = out.toString().strip();
        JsonObject json = text.isEmpty() ? new JsonObject()
                : JsonParser.parseString(text).getAsJsonObject();
        return new Result(status.get(), json);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }

    private void insertJob(String id, String state) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO job(id, project_id, owner_id, actor, kind, provider, model,
                    request_json, state, progress, cost_estimate, client_request_id,
                    attempts, created_at)
                VALUES(?,NULL,'u1','user','T2I','placeholder','placeholder-1','{}',?,0,0,?,0,?)""")) {
            ps.setString(1, id);
            ps.setString(2, state);
            ps.setString(3, "req-" + id);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private void insertAsset(String id, String jobId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path, mime,
                    source, created_at)
                VALUES(?,NULL,?,'u1','image',?,?,?,'generated',?)""")) {
            ps.setString(1, id);
            ps.setString(2, jobId);
            ps.setString(3, "sha-" + id);
            ps.setString(4, "files/" + id + ".png");
            ps.setString(5, "image/png");
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private int assetCount(String id) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM asset WHERE id = ?")) {
            ps.setString(1, id);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    @Test
    void deleteTerminalJobRemovesRecordButKeepsAsset() throws Exception {
        insertJob("job-done", "DONE");
        insertAsset("asset-kept", "job-done");

        Result deleted = call("DELETE", "/job-done", null);
        assertEquals(200, deleted.status(), deleted.body().toString());
        assertEquals(1, deleted.body().get("deleted").getAsInt());
        assertNull(engine.get("job-done"));
        assertEquals(1, assetCount("asset-kept"), "删任务不能删产物素材");
    }

    @Test
    void deleteRunningJobIsRejected() throws Exception {
        insertJob("job-running", "RUNNING");

        Result rejected = call("DELETE", "/job-running", null);
        assertEquals(400, rejected.status());
        assertEquals("job_not_terminal", rejected.body().get("error").getAsString());
        assertNotNull(engine.get("job-running"));
    }

    @Test
    void purgeByStatesReturnsDeletedCount() throws Exception {
        insertJob("job-done", "DONE");
        insertJob("job-failed", "FAILED");
        insertJob("job-running", "RUNNING");

        Result purged = call("POST", "/purge",
                "{\"states\":[\"DONE\",\"FAILED\"]}");
        assertEquals(200, purged.status(), purged.body().toString());
        assertEquals(2, purged.body().get("deleted").getAsInt());
        assertNull(engine.get("job-done"));
        assertNull(engine.get("job-failed"));
        assertNotNull(engine.get("job-running"));

        Result bad = call("POST", "/purge", "{\"states\":[\"RUNNING\"]}");
        assertEquals(400, bad.status());
        assertEquals("invalid_params", bad.body().get("error").getAsString());
    }
}
