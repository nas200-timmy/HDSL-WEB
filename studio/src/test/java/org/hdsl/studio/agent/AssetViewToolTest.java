package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import org.hdsl.studio.Identity;
import org.hdsl.studio.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** asset_view 要能按 assetId / jobId 看图片与视频（视频给首帧缩略图）。 */
class AssetViewToolTest {

    @TempDir
    Path dir;

    Db db;
    AssetViewTool tool;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        tool = new AssetViewTool(db);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private void insertAsset(String id, String kind, String jobId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path, mime,"
                        + " prompt, model, provider, source, created_at)"
                        + " VALUES(?,NULL,?,'u1',?,?,?,?,?,?,'placeholder','generated',?)")) {
            ps.setString(1, id);
            ps.setString(2, jobId);
            ps.setString(3, kind);
            ps.setString(4, id + "-sha");
            ps.setString(5, id + ".bin");
            ps.setString(6, "video".equals(kind) ? "video/mp4" : "image/png");
            ps.setString(7, "测试提示词");
            ps.setString(8, "placeholder-1");
            ps.setLong(9, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private void insertJob(String id, String state) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO job(id, project_id, owner_id, actor, kind, provider, model,"
                        + " request_json, state, client_request_id, created_at)"
                        + " VALUES(?,NULL,'u1','agent','T2I','placeholder','placeholder-1',"
                        + "'{}',?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, state);
            ps.setString(3, "req-" + id);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private JsonObject run(JsonObject args) throws Exception {
        return tool.execute(new Tool.ToolContext(new Identity("u1", "admin"), null), args);
    }

    @Test
    void imageIsAttachedForVision() throws Exception {
        insertAsset("img-1", "image", null);
        JsonObject args = new JsonObject();
        args.addProperty("assetId", "img-1");
        JsonObject out = run(args);
        assertEquals("img-1", out.get("attachAssetId").getAsString());
        assertEquals("image", out.get("kind").getAsString());
    }

    @Test
    void videoAttachesItsPosterFrame() throws Exception {
        insertAsset("vid-1", "video", null);
        JsonObject args = new JsonObject();
        args.addProperty("assetId", "vid-1");
        JsonObject out = run(args);
        assertEquals("vid-1", out.get("attachAssetId").getAsString());
        assertEquals("video", out.get("kind").getAsString());
        assertEquals("thumb", out.get("detail").getAsString());
        assertTrue(out.get("note").getAsString().contains("首帧"));
    }

    @Test
    void jobIdLooksUpTheNewestProducedAsset() throws Exception {
        insertJob("job-1", "DONE");
        insertAsset("out-1", "image", "job-1");
        JsonObject args = new JsonObject();
        args.addProperty("jobId", "job-1");
        JsonObject out = run(args);
        assertEquals("out-1", out.get("assetId").getAsString());
        assertEquals("job-1", out.get("jobId").getAsString());
        assertEquals("out-1", out.get("attachAssetId").getAsString());
    }

    @Test
    void pendingJobExplainsWhyThereIsNoProductYet() throws Exception {
        insertJob("job-2", "AWAITING_APPROVAL");
        JsonObject args = new JsonObject();
        args.addProperty("jobId", "job-2");
        JsonObject out = run(args);
        assertEquals("AWAITING_APPROVAL", out.get("jobState").getAsString());
        assertTrue(out.get("note").getAsString().contains("批准"));
        assertFalse(out.has("attachAssetId"));
    }
}
