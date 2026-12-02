package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.http.ConversationMediaSession;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.moderation.ModerationService;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** media_model：读会话默认媒体模型，写回 conversation 字段，后续工具立即沿用。 */
class MediaModelToolTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    MediaModelTool tool;
    ConversationMediaSession session;
    Tool.ToolContext ctx;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO conversation(id, project_id, title, created_at, updated_at,"
                        + " media_provider, media_model) VALUES(?,?,?,?,?,?,?)")) {
            ps.setString(1, "conv-media");
            ps.setString(2, null);
            ps.setString(3, "测试会话");
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.setString(6, "placeholder");
            ps.setString(7, "placeholder-1");
            ps.executeUpdate();
        }
        tool = new MediaModelTool(engine);
        session = new ConversationMediaSession(db, "conv-media", "placeholder", "placeholder-1");
        ctx = new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                "placeholder", "placeholder-1", session);
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private String[] stored() throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT media_provider, media_model FROM conversation WHERE id = ?")) {
            ps.setString(1, "conv-media");
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return new String[]{rs.getString(1), rs.getString(2)};
            }
        }
    }

    @Test
    void getReturnsCurrentSessionModel() throws Exception {
        JsonObject result = tool.execute(ctx, args("{\"action\":\"get\"}"));
        assertEquals("conv-media", result.get("conversationId").getAsString());
        assertEquals("placeholder", result.get("mediaProvider").getAsString());
        assertEquals("placeholder-1", result.get("mediaModel").getAsString());
        assertTrue(result.get("configured").getAsBoolean());
        assertEquals("image", result.get("kind").getAsString());
    }

    @Test
    void setWritesConversationFieldsAndLaterToolsSeeIt() throws Exception {
        JsonObject result = tool.execute(ctx, args("""
                {"action":"set","provider":"placeholder","model":"placeholder-video"}
                """));
        assertNull(result.get("error"), result.toString());
        assertTrue(result.get("updated").getAsBoolean());
        assertEquals("placeholder-video", result.get("resolvedModel").getAsString());
        assertEquals("video", result.get("kind").getAsString());

        // DB 会话字段落库
        assertArrayEquals(new String[]{"placeholder", "placeholder-video"}, stored());
        // 同一轮后续工具从 ctx 读到新值（不是旧快照）
        assertEquals("placeholder-video", ctx.mediaModel());
        JsonObject got = tool.execute(ctx, args("{\"action\":\"get\"}"));
        assertEquals("placeholder", got.get("mediaProvider").getAsString());
        assertEquals("placeholder-video", got.get("mediaModel").getAsString());
        assertEquals("video", got.get("kind").getAsString());
    }

    @Test
    void setWithoutPairOrWithNonMediaModelChangesNothing() throws Exception {
        JsonObject partial = tool.execute(ctx, args("""
                {"action":"set","provider":"placeholder"}
                """));
        assertEquals("invalid_params", partial.get("error").getAsString());

        JsonObject wrongType = tool.execute(ctx, args("""
                {"action":"set","provider":"placeholder","model":"placeholder-tts"}
                """));
        assertEquals("invalid_params", wrongType.get("error").getAsString());
        assertArrayEquals(new String[]{"placeholder", "placeholder-1"}, stored(),
                "非法切换不能改会话字段");
    }
}
