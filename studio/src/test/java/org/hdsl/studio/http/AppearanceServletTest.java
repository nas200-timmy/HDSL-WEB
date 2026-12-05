package org.hdsl.studio.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.hdsl.studio.DeploymentContext.Mode;
import org.hdsl.studio.config.StudioConfig;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.SettingsStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// 聊天头像：上传 / 读取 / 恢复默认，以及「设没设」的状态接口。
class AppearanceServletTest {

    private static final byte[] PNG = "not-really-a-png-but-bytes".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    Db db;
    AppearanceServlet servlet;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        StudioConfig config = new StudioConfig(Mode.STANDALONE, "127.0.0.1", 0, dir,
                "token", false, 2, 0, 5000);
        servlet = new AppearanceServlet(config, new SettingsStore(db));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private record Reply(int status, String contentType, byte[] bytes) {
        JsonObject json() {
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                    .getAsJsonObject();
        }
    }

    private Reply call(String method, String path, byte[] upload, String mime) throws Exception {
        StringWriter text = new StringWriter();
        PrintWriter writer = new PrintWriter(text);
        ByteArrayOutputStream binary = new ByteArrayOutputStream();
        AtomicInteger status = new AtomicInteger(200);
        StringBuilder contentType = new StringBuilder();

        Part part = upload == null ? null : (Part) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{Part.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getSize" -> (long) upload.length;
                    case "getContentType" -> mime;
                    case "getInputStream" -> new ByteArrayInputStream(upload);
                    case "toString" -> "part";
                    default -> null;
                });

        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getPathInfo" -> path;
                    case "getMethod" -> method;
                    case "getPart" -> part;
                    case "getReader" -> new BufferedReader(new StringReader(""));
                    case "getAttribute" -> null;
                    case "toString" -> "request";
                    default -> null;
                });
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getWriter" -> writer;
                    case "getOutputStream" -> new ServletOutputStream() {
                        @Override public void write(int b) {
                            binary.write(b);
                        }

                        @Override public boolean isReady() {
                            return true;
                        }

                        @Override public void setWriteListener(WriteListener listener) {}
                    };
                    case "setContentType" -> {
                        contentType.append((String) args[0]);
                        yield null;
                    }
                    case "setStatus", "sendError" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "toString" -> "response";
                    default -> null;
                });

        if ("GET".equals(method)) {
            servlet.doGet(req, res);
        } else {
            servlet.doPost(req, res);
        }
        writer.flush();
        byte[] body = binary.size() > 0
                ? binary.toByteArray()
                : text.toString().getBytes(StandardCharsets.UTF_8);
        return new Reply(status.get(), contentType.toString(), body);
    }

    @Test
    void avatarsStartUnsetAndRoundTripThroughUploadAndRemove() throws Exception {
        JsonObject state = call("GET", "/state", null, null).json();
        assertFalse(state.get("background").getAsBoolean());
        assertFalse(state.getAsJsonObject("avatars").getAsJsonObject("assistant")
                .get("set").getAsBoolean());

        Reply uploaded = call("POST", "/avatar/assistant", PNG, "image/png");
        assertEquals(200, uploaded.status());
        long version = uploaded.json().get("version").getAsLong();
        assertTrue(version > 0, "版本号给 <img> 做 cache busting，必须非 0");

        Reply served = call("GET", "/avatar/assistant", null, null);
        assertEquals(200, served.status());
        assertEquals("image/png", served.contentType());
        assertEquals(new String(PNG, StandardCharsets.UTF_8),
                new String(served.bytes(), StandardCharsets.UTF_8));

        JsonObject after = call("GET", "/state", null, null).json();
        assertTrue(after.getAsJsonObject("avatars").getAsJsonObject("assistant")
                .get("set").getAsBoolean());
        assertEquals(version, after.getAsJsonObject("avatars").getAsJsonObject("assistant")
                .get("version").getAsLong());
        // 另一个人不受影响。
        assertFalse(after.getAsJsonObject("avatars").getAsJsonObject("user")
                .get("set").getAsBoolean());

        assertEquals(200, call("POST", "/avatar/assistant/remove", null, null).status());
        assertEquals(404, call("GET", "/avatar/assistant", null, null).status());
        assertFalse(Files.exists(dir.resolve("appearance").resolve("avatar-assistant.bin")));
    }

    @Test
    void onlyTheTwoKnownPeopleAndRealImagesAreAccepted() throws Exception {
        assertEquals(404, call("POST", "/avatar/root", PNG, "image/png").status(),
                "路径里没有用户输入的片段，未知的人一律 404");
        assertEquals(404, call("GET", "/avatar/../secret", null, null).status());
        assertEquals(400, call("POST", "/avatar/user", PNG, "text/plain").status(),
                "只接受图片");
        assertEquals(400, call("POST", "/avatar/user", null, null).status(),
                "没有文件");
        assertFalse(Files.exists(dir.resolve("appearance").resolve("avatar-user.bin")));
    }
}
