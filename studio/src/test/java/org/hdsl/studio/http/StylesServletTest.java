package org.hdsl.studio.http;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.hdsl.studio.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 风格/角色卡接口：CRUD、参考图角色、内置预设可停用不可删。 */
class StylesServletTest {

    @TempDir
    Path dir;

    Db db;
    StylesServlet styles;
    StylesServlet characters;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        styles = StylesServlet.styles(db);
        characters = StylesServlet.characters(db);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private record Result(int status, JsonElement body) {
        JsonObject object() {
            return body.getAsJsonObject();
        }

        JsonArray array() {
            return body.getAsJsonArray();
        }
    }

    private Result call(StylesServlet servlet, String method, String path, String body)
            throws Exception {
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
            case "GET" -> servlet.doGet(req, res);
            case "POST" -> servlet.doPost(req, res);
            case "PUT" -> servlet.doPut(req, res);
            case "DELETE" -> servlet.doDelete(req, res);
            default -> throw new IllegalArgumentException(method);
        }
        String text = out.toString().strip();
        JsonElement parsed = text.isEmpty() ? new JsonObject() : JsonParser.parseString(text);
        return new Result(status.get(), parsed);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == void.class || type == Void.class) return null;
        return null;
    }

    @Test
    void styleCrudRoundtripKeepsReferenceRoles() throws Exception {
        Result created = call(styles, "POST", null, """
                {"name":"测试水彩","description":"柔和","positive":"水彩，纸纹",
                 "negative":"模糊","references":[{"assetId":"a-style","role":"style"},
                 {"assetId":"a-subject","role":"subject"}],
                 "defaultSize":"1024x1536","defaultQuality":"draft","enabled":true}
                """);
        assertEquals(201, created.status(), created.body().toString());
        JsonObject obj = created.object();
        assertEquals("style", obj.get("kind").getAsString());
        assertFalse(obj.get("builtin").getAsBoolean());
        assertEquals("水彩，纸纹", obj.get("positive").getAsString());
        assertEquals(2, obj.getAsJsonArray("references").size());
        assertEquals("subject", obj.getAsJsonArray("references").get(1)
                .getAsJsonObject().get("role").getAsString());
        String id = obj.get("id").getAsString();

        Result list = call(styles, "GET", null, null);
        assertEquals(200, list.status());
        assertTrue(list.array().size() >= 1);

        Result one = call(styles, "GET", "/" + id, null);
        assertEquals(200, one.status());
        assertEquals("测试水彩", one.object().get("name").getAsString());

        Result updated = call(styles, "PUT", "/" + id, """
                {"name":"测试厚涂","positive":"厚涂","enabled":false}
                """);
        assertEquals(200, updated.status());
        assertEquals("测试厚涂", updated.object().get("name").getAsString());
        assertEquals("厚涂", updated.object().get("positive").getAsString());
        assertFalse(updated.object().get("enabled").getAsBoolean());
        assertEquals(2, updated.object().getAsJsonArray("references").size(),
                "未提交的参考图不应被清空");

        Result deleted = call(styles, "DELETE", "/" + id, null);
        assertEquals(200, deleted.status());
        assertEquals(404, call(styles, "GET", "/" + id, null).status());
    }

    @Test
    void characterCrudAndAliasesRoundtrip() throws Exception {
        Result created = call(characters, "POST", null, """
                {"name":"小雨","aliases":["阿雨","小雨酱"],"appearance":"银色短发，蓝瞳",
                 "description":"原创角色","references":[{"assetId":"asset-1","role":"subject"}]}
                """);
        assertEquals(201, created.status(), created.body().toString());
        JsonObject obj = created.object();
        assertEquals("character", obj.get("kind").getAsString());
        assertEquals(2, obj.getAsJsonArray("aliases").size());
        assertEquals("银色短发，蓝瞳", obj.get("appearance").getAsString());
        String id = obj.get("id").getAsString();

        Result updated = call(characters, "PUT", "/" + id,
                "{\"aliases\":\"新别名\",\"enabled\":false}");
        assertEquals(200, updated.status());
        assertEquals("新别名", updated.object().getAsJsonArray("aliases").get(0).getAsString());
        assertFalse(updated.object().get("enabled").getAsBoolean());

        assertEquals(200, call(characters, "DELETE", "/" + id, null).status());
        assertEquals(404, call(characters, "GET", "/" + id, null).status());
    }

    @Test
    void builtinPresetsCanBeDisabledButNotDeleted() throws Exception {
        Result list = call(styles, "GET", null, null);
        assertEquals(200, list.status());
        assertEquals(4, list.array().size(), "迁移应播种 4 条内置预设");

        JsonObject preset = null;
        for (JsonElement item : list.array()) {
            JsonObject o = item.getAsJsonObject();
            if ("preset-anime-sheet".equals(o.get("id").getAsString())) preset = o;
        }
        assertNotNull(preset);
        assertTrue(preset.get("builtin").getAsBoolean());
        assertTrue(preset.get("enabled").getAsBoolean());
        assertTrue(preset.get("positive").getAsString().contains("三视图"));
        assertTrue(preset.get("negative").getAsString().contains("3D 渲染感"));
        assertEquals("1536x1024", preset.get("defaultSize").getAsString());

        String id = preset.get("id").getAsString();
        Result deleted = call(styles, "DELETE", "/" + id, null);
        assertEquals(409, deleted.status());
        assertEquals("builtin_locked", deleted.object().get("error").getAsString());

        Result disabled = call(styles, "PUT", "/" + id, "{\"enabled\":false}");
        assertEquals(200, disabled.status());
        assertFalse(disabled.object().get("enabled").getAsBoolean());
        // 停用后仍然存在，内置标记不丢。
        Result after = call(styles, "GET", "/" + id, null);
        assertEquals(200, after.status());
        assertTrue(after.object().get("builtin").getAsBoolean());
    }

    @Test
    void rejectsKindMismatchAndMissingName() throws Exception {
        Result wrongKind = call(styles, "POST", null,
                "{\"name\":\"错表\",\"kind\":\"character\"}");
        assertEquals(400, wrongKind.status());
        assertEquals("invalid_params", wrongKind.object().get("error").getAsString());

        Result noName = call(characters, "POST", null, "{\"description\":\"没名字\"}");
        assertEquals(400, noName.status());
    }

    @Test
    void oldDeletePathStillWorksForUserProfiles() throws Exception {
        Result created = call(styles, "POST", null, "{\"name\":\"旧删除入口\"}");
        String id = created.object().get("id").getAsString();
        Result deleted = call(styles, "POST", "/" + id + "/delete", "{}");
        assertEquals(200, deleted.status());
        assertEquals(404, call(styles, "GET", "/" + id, null).status());
    }
}
