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
 * 外观：登录页/工作表背景图 + 聊天头像（docs/studio.md §9.5 的「外观」例外）。
 *
 * <p>GET /api/appearance/background —— 未登录也可读（登录页要它），
 * 所以 GateFilter 对这条 GET 放行；文件固定名、无路径拼接，不存在穿越。
 * POST /api/appearance/background —— multipart 上传（需登录）。
 * POST /api/appearance/remove —— 删掉，回到内置插画。
 *
 * <p>头像是同一套办法，两个人：{@code assistant}（美术 agent）与 {@code user}（你）。
 * GET /api/appearance/avatar/{who} 也要放行给未登录——{@code <img>} 带不了鉴权头，
 * 与背景图同理；文件内容只是头像，且实例本身已经在面板的会话后面。
 * GET /api/appearance/state 回报「设没设 + 版本号」，前端据此决定画图片还是画默认图标。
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

    /// 头像只认这两个人，路径里没有用户输入的片段，不存在穿越。
    private static boolean knownWho(String who) {
        return "assistant".equals(who) || "user".equals(who);
    }

    private Path avatarFile(String who) {
        return dataRoot.resolve("appearance").resolve("avatar-" + who + ".bin");
    }

    private String avatarMimeKey(String who) {
        return "appearance.avatar." + who + ".mime";
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if ("/state".equals(path)) {
            JsonObject o = new JsonObject();
            o.addProperty("background", Files.isRegularFile(backgroundFile()));
            JsonObject avatars = new JsonObject();
            for (String who : new String[]{"assistant", "user"}) {
                Path file = avatarFile(who);
                JsonObject entry = new JsonObject();
                entry.addProperty("set", Files.isRegularFile(file));
                // 版本号给 <img> 做 cache busting：换了头像 URL 才变，浏览器才会重取。
                entry.addProperty("version", Files.isRegularFile(file)
                        ? Files.getLastModifiedTime(file).toMillis() : 0L);
                avatars.add(who, entry);
            }
            o.add("avatars", avatars);
            Json.ok(res, o);
            return;
        }
        if (path.startsWith("/avatar/")) {
            String who = path.substring("/avatar/".length());
            if (!knownWho(who)) {
                Json.error(res, 404, "invalid_params", "未知接口");
                return;
            }
            Path avatar = avatarFile(who);
            if (!Files.isRegularFile(avatar)) {
                Json.error(res, 404, "invalid_params", "没有自定义头像");
                return;
            }
            String mime;
            try {
                mime = settings.get(avatarMimeKey(who));
            } catch (Exception e) {
                mime = null;
            }
            res.setContentType(mime == null || mime.isBlank() ? "image/png" : mime);
            // 头像换了 URL 上的 ?v= 会变，这里可以放心让浏览器缓存。
            res.setHeader("Cache-Control", "max-age=31536000, immutable");
            res.setContentLengthLong(Files.size(avatar));
            try (InputStream in = Files.newInputStream(avatar)) {
                in.transferTo(res.getOutputStream());
            }
            return;
        }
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
            if (path.startsWith("/avatar/")) {
                String rest = path.substring("/avatar/".length());
                boolean remove = rest.endsWith("/remove");
                String who = remove ? rest.substring(0, rest.length() - "/remove".length()) : rest;
                if (!knownWho(who)) {
                    Json.error(res, 404, "invalid_params", "未知接口");
                    return;
                }
                Path avatar = avatarFile(who);
                if (remove) {
                    Files.deleteIfExists(avatar);
                    settings.put(avatarMimeKey(who), "");
                    Json.ok(res, new JsonObject());
                    return;
                }
                jakarta.servlet.http.Part avatarPart = req.getPart("file");
                if (avatarPart == null || avatarPart.getSize() == 0) {
                    Json.error(res, 400, "invalid_params", "没有文件");
                    return;
                }
                // 裁剪后是 256×256 PNG，几十 KB；2 MB 已经很宽松。
                if (avatarPart.getSize() > 2L * 1024 * 1024) {
                    Json.error(res, 400, "invalid_params", "头像不能超过 2 MB");
                    return;
                }
                String avatarMime = avatarPart.getContentType() == null
                        ? "" : avatarPart.getContentType();
                if (!avatarMime.startsWith("image/")) {
                    Json.error(res, 400, "invalid_params", "只接受图片");
                    return;
                }
                Files.createDirectories(avatar.getParent());
                try (InputStream in = avatarPart.getInputStream()) {
                    Files.copy(in, avatar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                settings.put(avatarMimeKey(who), avatarMime);
                JsonObject done = new JsonObject();
                done.addProperty("ok", true);
                done.addProperty("version", Files.getLastModifiedTime(avatar).toMillis());
                Json.ok(res, done);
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
