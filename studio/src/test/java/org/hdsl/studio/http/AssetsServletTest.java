package org.hdsl.studio.http;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** /api/assets?job=：任务产物全量、按生成顺序、排除上传参考图。 */
class AssetsServletTest {

    @TempDir
    Path dir;

    Db db;
    AssetsServlet servlet;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        servlet = new AssetsServlet(db, new ArtifactStore(dir));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private record Result(int status, String body) {
    }

    private Result call(String query) throws Exception {
        Map<String, String> params = new HashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isBlank()) continue;
            String[] parts = pair.split("=", 2);
            params.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        AtomicInteger status = new AtomicInteger(200);
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getPathInfo" -> "/";
                    case "getMethod" -> "GET";
                    case "getParameter" -> params.get((String) args[0]);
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
        servlet.doGet(req, res);
        writer.flush();
        return new Result(status.get(), out.toString());
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }

    private void insertJob(String id) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO job(id, project_id, owner_id, actor, kind, provider, model,
                    request_json, state, progress, cost_estimate, client_request_id,
                    attempts, created_at)
                VALUES(?,NULL,'u1','user','T2I','placeholder','placeholder-1','{}','DONE',1,0,?,0,?)""")) {
            ps.setString(1, id);
            ps.setString(2, "req-" + id);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private void insertAsset(String id, String jobId, String source, long createdAt)
            throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path, mime,
                    source, created_at)
                VALUES(?,NULL,?,'u1','image',?,?,?,?,?)""")) {
            ps.setString(1, id);
            ps.setString(2, jobId);
            ps.setString(3, "sha-" + id);
            ps.setString(4, "files/" + id + ".png");
            ps.setString(5, "image/png");
            ps.setString(6, source);
            ps.setLong(7, createdAt);
            ps.executeUpdate();
        }
    }

    @Test
    void jobListingReturnsAllArtifactsInGenerationOrder() throws Exception {
        insertJob("job-1");
        // 故意打乱插入时间，验证接口按生成顺序返回，而不是素材库默认的倒序。
        insertAsset("shot-3", "job-1", "generated", 3000);
        insertAsset("shot-1", "job-1", "generated", 1000);
        insertAsset("shot-4", "job-1", "generated", 4000);
        insertAsset("shot-2", "job-1", "generated", 2000);
        // 上传参考图即使脏数据带了 job_id 也不能混进任务产物。
        insertAsset("upload-1", "job-1", "uploaded", 1500);
        // 别的任务的产物不能串进来。
        insertJob("job-2");
        insertAsset("other-job", "job-2", "generated", 1200);

        Result result = call("job=job-1&limit=100");
        assertEquals(200, result.status(), result.body());
        JsonArray list = JsonParser.parseString(result.body()).getAsJsonArray();
        assertEquals(4, list.size(), "n=4 的产物必须全部返回");
        assertEquals("shot-1", list.get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("shot-2", list.get(1).getAsJsonObject().get("id").getAsString());
        assertEquals("shot-3", list.get(2).getAsJsonObject().get("id").getAsString());
        assertEquals("shot-4", list.get(3).getAsJsonObject().get("id").getAsString());
        for (var el : list) {
            JsonObject asset = el.getAsJsonObject();
            assertEquals("job-1", asset.get("jobId").getAsString());
            assertEquals("generated", asset.get("source").getAsString());
        }
    }
}
