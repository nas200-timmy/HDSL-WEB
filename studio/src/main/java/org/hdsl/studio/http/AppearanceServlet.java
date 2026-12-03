package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.hdsl.studio.config.StudioConfig;
import org.hdsl.studio.db.SettingsStore;
import org.hdsl.studio.server.Json;

/**
 * 外观：登录页/工作表背景图（docs/studio.md §9.5 的「外观」例外）。
 *
 * <p>GET /api/appearance/background —— 未登录也可读（登录页要它），
 * 所以 GateFilter 对这条 GET 放行；文件固定名、无路径拼接，不存在穿越。
 * POST /api/appearance/background —— multipart 上传（需登录）。
 * POST /api/appearance/remove —— 删掉，回到内置插画。
 */
public final class AppearanceServlet extends HttpServlet {

    private static final String MIME_KEY = "appearance.mime";
    private static final long MAX_BYTES = 12L * 1024 * 1024;

    private final Path dataRoot;
    private final SettingsStore settings;

    public AppearanceServlet(StudioConfig config, SettingsStore settings) {
        this.dataRoot = config.data();
        this.settings = settings;
    }

    private Path backgroundFile() {
        return dataRoot.resolve("appearance").resolve("background.bin");
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!"/background".equals(path)) {
            Json.error(res, 404, "invalid_params", "未知接口");
            return;
        }
        Path file = backgroundFile();
        if (!Files.isRegularFile(file)) {
            Json.error(res, 404, "invalid_params", "没有自定义背景");
            return;
        }
        String mime;
        try {
            mime = settings.get(MIME_KEY);
        } catch (Exception e) {
            mime = null;
        }
        res.setContentType(mime == null ? "image/jpeg" : mime);
        res.setHeader("Cache-Control", "no-cache");
        res.setContentLengthLong(Files.size(file));
        try (InputStream in = Files.newInputStream(file)) {
            in.transferTo(res.getOutputStream());
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        try {
            if ("/remove".equals(path)) {
                Files.deleteIfExists(backgroundFile());
                settings.put(MIME_KEY, "");
                Json.ok(res, new JsonObject());
                return;
            }
            if (!"/background".equals(path)) {
                Json.error(res, 404, "invalid_params", "未知接口");
                return;
            }
            jakarta.servlet.http.Part part = req.getPart("file");
            if (part == null || part.getSize() == 0) {
                Json.error(res, 400, "invalid_params", "没有文件");
                return;
            }
            if (part.getSize() > MAX_BYTES) {
                Json.error(res, 400, "invalid_params", "图片不能超过 12 MB");
                return;
            }
            String mime = part.getContentType() == null ? "" : part.getContentType();
            if (!mime.startsWith("image/")) {
                Json.error(res, 400, "invalid_params", "只接受图片");
                return;
            }
            Path dir = backgroundFile().getParent();
            Files.createDirectories(dir);
            try (InputStream in = part.getInputStream()) {
                Files.copy(in, backgroundFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            settings.put(MIME_KEY, mime);
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("size", part.getSize());
            Json.ok(res, o);
        } catch (Exception e) {
            Json.error(res, 500, "internal", "保存失败：" + e.getMessage());
        }
    }
}
