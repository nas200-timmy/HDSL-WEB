package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.Identity;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.StyleStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** style_apply / character_apply 的片段合并、参考图角色，以及 character_create 落库。 */
class ReferenceToolTest {

    @TempDir
    Path dir;

    Db db;
    StyleStore store;
    ReferenceTool styleApply;
    ReferenceTool characterApply;
    CharacterCreateTool characterCreate;
    StyleCreateTool styleCreate;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        store = new StyleStore(db);
        styleApply = ReferenceTool.style(db);
        characterApply = ReferenceTool.character(db);
        characterCreate = new CharacterCreateTool(db);
        styleCreate = new StyleCreateTool(db);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private static Tool.ToolContext context() {
        return new Tool.ToolContext(new Identity("u1", "admin"), null);
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private void insertAsset(String id) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO asset(id, owner_id, kind, sha256, path, mime, source, created_at)"
                        + " VALUES(?,?,?,?,?,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, "u1");
            ps.setString(3, "image");
            ps.setString(4, "sha-" + id);
            ps.setString(5, id + ".png");
            ps.setString(6, "image/png");
            ps.setString(7, "uploaded");
            ps.setLong(8, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private JsonObject createStyle() throws Exception {
        return store.create(StyleStore.STYLE, args("""
                {"name":"赛博水彩","positive":"赛博朋克，霓虹灯",
                 "negative":"低清，模糊",
                 "references":[{"assetId":"a-style","role":"style"},
                 {"assetId":"a-subject","role":"subject"}],
                 "defaultSize":"1024x1536","defaultQuality":"final"}
                """)).toJson();
    }

    @Test
    void styleApplyMergesFragmentsAndKeepsReferenceRoles() throws Exception {
        JsonObject style = createStyle();
        JsonObject result = styleApply.execute(context(), args("""
                {"name":"赛博水彩","prompt":"雨夜街头","negativePrompt":"过曝"}
                """));
        assertNull(result.get("error"), result.toString());
        assertEquals(style.get("id").getAsString(), result.get("id").getAsString());
        assertEquals("雨夜街头，赛博朋克，霓虹灯", result.get("prompt").getAsString());
        assertEquals("过曝，低清，模糊", result.get("negativePrompt").getAsString());
        assertEquals("赛博朋克，霓虹灯", result.get("appliedPositive").getAsString());
        assertEquals("1024x1536", result.get("defaultSize").getAsString());

        JsonArray refs = result.getAsJsonArray("references");
        assertEquals(2, refs.size());
        assertEquals("style", refs.get(0).getAsJsonObject().get("role").getAsString());
        assertEquals("subject", refs.get(1).getAsJsonObject().get("role").getAsString());
        assertEquals(2, result.getAsJsonArray("referenceAssetIds").size());
    }

    @Test
    void styleApplyAcceptsIdAndDoesNotDuplicateFragment() throws Exception {
        JsonObject style = createStyle();
        String id = style.get("id").getAsString();
        JsonObject result = styleApply.execute(context(), args(
                "{\"id\":\"" + id + "\",\"prompt\":\"赛博朋克，霓虹灯\"}"));
        assertEquals("赛博朋克，霓虹灯", result.get("prompt").getAsString());
        assertEquals(2, result.getAsJsonArray("references").size());
    }

    @Test
    void disabledProfileIsRejected() throws Exception {
        JsonObject style = createStyle();
        String id = style.get("id").getAsString();
        store.update(StyleStore.STYLE, id, args("{\"enabled\":false}"));
        JsonObject result = styleApply.execute(context(), args("{\"name\":\"赛博水彩\"}"));
        assertEquals("disabled", result.get("error").getAsString());
    }

    @Test
    void unknownNameReturnsNotFound() throws Exception {
        JsonObject result = styleApply.execute(context(), args("{\"name\":\"不存在\"}"));
        assertEquals("not_found", result.get("error").getAsString());
        assertEquals(4, result.getAsJsonArray("available").size(),
                "点名失败要带可用预设清单，避免 agent 靠猜名字");
    }

    @Test
    void characterCreatePersistsAndApplyUsesAliasAppearanceAndSubjectRefs() throws Exception {
        insertAsset("asset-face-1");
        insertAsset("asset-face-2");
        JsonObject created = characterCreate.execute(context(), JsonParser.parseString("""
                {"name":"小雨","aliases":["阿雨"],"appearance":"银色短发，蓝瞳，白衬衫",
                 "description":"原创角色","defaultSize":"1024x1536",
                 "assetIds":["asset-face-1","asset-face-2"]}
                """).getAsJsonObject());
        assertNull(created.get("error"), created.toString());
        assertFalse(created.get("builtin").getAsBoolean());
        assertFalse(created.has("missingAssetIds"), created.toString());
        String id = created.get("id").getAsString();

        JsonObject loaded = characterApply.execute(context(),
                args("{\"name\":\"阿雨\",\"prompt\":\"在教室里\"}"));
        assertEquals(id, loaded.get("id").getAsString());
        assertTrue(loaded.get("prompt").getAsString().contains("在教室里"));
        assertTrue(loaded.get("prompt").getAsString().contains("银色短发"));
        assertEquals("银色短发，蓝瞳，白衬衫", loaded.get("appearance").getAsString());
        JsonArray refs = loaded.getAsJsonArray("references");
        assertEquals(2, refs.size());
        for (var ref : refs) {
            assertEquals("subject", ref.getAsJsonObject().get("role").getAsString());
        }

        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT builtin, appearance FROM character WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "character_create 必须落库");
                assertEquals(0, rs.getInt("builtin"));
                assertEquals("银色短发，蓝瞳，白衬衫", rs.getString("appearance"));
            }
        }
    }

    @Test
    void characterCreateWithoutAssetsMakesATextCardWithWarning() throws Exception {
        JsonObject created = characterCreate.execute(context(), args("""
                {"name":"无图角色","appearance":"黑发红瞳","aliases":["小黑"]}
                """));
        assertNull(created.get("error"), created.toString());
        assertFalse(created.get("builtin").getAsBoolean());
        assertEquals(0, created.getAsJsonArray("references").size());
        assertTrue(created.get("warning").getAsString().contains("没有参考图"));
        // 文字卡也能按别名取回，外观片段仍会并入 prompt。
        JsonObject applied = characterApply.execute(context(), args("{\"name\":\"小黑\"}"));
        assertEquals("黑发红瞳", applied.get("appearance").getAsString());
    }

    @Test
    void styleCreatePersistsAndIsImmediatelyApplicable() throws Exception {
        JsonObject created = styleCreate.execute(context(), args("""
                {"name":"日系赛璐璐","positive":"日系赛璐璐，干净线稿，平涂阴影",
                 "negative":"3D 渲染感，油光皮肤","defaultSize":"1536x1024",
                 "defaultQuality":"final",
                 "references":[{"assetId":"a-style","role":"style"},
                 {"assetId":"a-subject","role":"subject"}]}
                """));
        assertNull(created.get("error"), created.toString());
        String id = created.get("id").getAsString();
        assertFalse(created.get("builtin").getAsBoolean());
        assertEquals(2, created.getAsJsonArray("references").size());

        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT builtin, enabled, prompt_fragment FROM style_profile WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "style_create 必须落库");
                assertEquals(0, rs.getInt("builtin"));
                assertEquals(1, rs.getInt("enabled"));
                assertTrue(rs.getString("prompt_fragment").contains("日系赛璐璐"));
            }
        }

        JsonObject applied = styleApply.execute(context(), args(
                "{\"name\":\"日系赛璐璐\",\"prompt\":\"雨夜街头\",\"negativePrompt\":\"过曝\"}"));
        assertEquals("雨夜街头，日系赛璐璐，干净线稿，平涂阴影", applied.get("prompt").getAsString());
        assertEquals(2, applied.getAsJsonArray("references").size());
    }

    @Test
    void styleCreateWithoutReferencesWarnsButStillWorks() throws Exception {
        JsonObject created = styleCreate.execute(context(), args("""
                {"name":"纯文字水彩","positive":"水彩，纸纹"}
                """));
        assertNull(created.get("error"), created.toString());
        assertEquals(0, created.getAsJsonArray("referenceAssetIds").size());
        assertTrue(created.get("warning").getAsString().contains("没有参考图"));
        JsonObject applied = styleApply.execute(context(), args("{\"name\":\"纯文字水彩\"}"));
        assertEquals("水彩，纸纹", applied.get("prompt").getAsString());
    }
}
