package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.hdsl.shared.ChatAttachmentLimits;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.asset.AttachmentTypes;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;
import org.jetbrains.annotations.Nullable;

/**
 * Studio 的聊天附件接口，契约与面板 /api/chat/attachments 一致（Composer、附件
 * chip、AttachmentPreview 都按这个形状用）：
 *
 * <ul>
 *   <li>POST /api/chat/attachments — multipart 字段 file；返回
 *       {id, assetId, name, mime, kind, size, url, preview?}，id 就是素材 id</li>
 *   <li>GET  /api/chat/attachments/{id} — 原文件（图片/视频/文本预览）</li>
 *   <li>GET  /api/chat/attachments/{id}/text?offset=&amp;limit= — 文本分页</li>
 * </ul>
 *
 * <p>存储沿用 Studio 的 ArtifactStore + asset 表：这样附件本身就是素材，直出时
 * 能直接把 id 当 references 传给 JobEngine；文本附件 kind=text，默认不进素材页
 * 列表（AssetsServlet 已排除）。
 */
public final class ChatAttachmentsServlet extends HttpServlet {

    public static final MultipartConfigElement MULTIPART_CONFIG =
            new MultipartConfigElement((String) null, 512L * 1024 * 1024,
                    1024L * 1024 * 1024, 8 * 1024 * 1024);

    private final Db db;
    private final ArtifactStore store;

    public ChatAttachmentsServlet(Db db, ArtifactStore store) {
        this.db = db;
        this.store = store;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res)
            throws IOException, ServletException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!path.isEmpty() && !"/".equals(path)) {
            Json.error(res, 404, "invalid_params", "未知接口");
            return;
        }
        Identity identity = (Identity) req.getAttribute("identity");
        if (identity == null) {
            Json.error(res, 401, "unauthorized", "未登录");
            return;
        }
        Part part = null;
        for (Part candidate : req.getParts()) {
            if (candidate.getSubmittedFileName() == null) continue;
            if ("file".equals(candidate.getName()) || part == null) part = candidate;
            if ("file".equals(candidate.getName())) break;
        }
        if (part == null) {
            Json.error(res, 400, "invalid_params", "缺少文件");
            return;
        }
        String name = part.getSubmittedFileName();
        String mime = AttachmentTypes.mimeOf(name, part.getContentType());
        if (mime == null) {
            Json.error(res, 415, "attachment_refused", "不支持这个文件类型");
            return;
        }
        String kind = AttachmentTypes.kindOf(mime);
        // 与面板聊天同一套阈值（shared/ChatAttachmentLimits）：图片 20MB、
        // 其他 50MB。容器自己的 multipart 上限只防请求体过大，不代替这里。
        long max = "image".equals(kind)
                ? ChatAttachmentLimits.MAX_IMAGE_BYTES : ChatAttachmentLimits.MAX_DOCUMENT_BYTES;
        if (part.getSize() > max) {
            Json.error(res, 413, "too_large", "附件超过 " + (max / (1024 * 1024)) + " MB");
            return;
        }
        byte[] bytes = readCapped(part.getInputStream(), max);
        if (bytes == null) {
            Json.error(res, 413, "too_large", "附件超过 " + (max / (1024 * 1024)) + " MB");
            return;
        }
        if (bytes.length == 0) {
            Json.error(res, 400, "invalid_params", "文件为空");
            return;
        }
        try {
            ArtifactStore.Stored stored = store.put(bytes, mime);
            String existingId = findAssetId(stored.sha256());
            String id = existingId != null ? existingId : UUID.randomUUID().toString();
            if (existingId == null) {
                insertAsset(identity, id, stored, mime, bytes.length);
            }
            JsonObject o = attachmentJson(id, name, mime, bytes.length, bytes);
            Json.ok(res, o);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "保存附件失败");
        } catch (IOException e) {
            Json.error(res, 500, "internal", "写入附件失败");
        }
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        String[] parts = path.split("/");
        if (parts.length < 2 || parts[1].isBlank()) {
            Json.error(res, 404, "invalid_params", "未知接口");
            return;
        }
        String id = parts[1];
        try {
            if (parts.length >= 3 && "text".equals(parts[2])) {
                sendText(req, res, id);
                return;
            }
            sendFile(req, res, id);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "读取附件失败");
        }
    }

    private String findAssetId(String sha256) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id FROM asset WHERE sha256 = ? AND deleted_at IS NULL")) {
            ps.setString(1, sha256);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void insertAsset(Identity identity, String id, ArtifactStore.Stored stored,
                             String mime, int size) throws SQLException {
        String kind = AttachmentTypes.kindOf(mime);
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path,
                    thumb_path, mime, width, height, dominant_color, phash, source, created_at)
                VALUES(?,NULL,NULL,?,?,?,?,?,?,?,?,?,?,'uploaded',?)""")) {
            ps.setString(1, id);
            ps.setString(2, identity.id());
            ps.setString(3, kind);
            ps.setString(4, stored.sha256());
            ps.setString(5, stored.relPath());
            ps.setString(6, stored.relThumbPath());
            ps.setString(7, mime);
            if (stored.width() != null) ps.setInt(8, stored.width()); else ps.setNull(8, 0);
            if (stored.height() != null) ps.setInt(9, stored.height()); else ps.setNull(9, 0);
            ps.setString(10, stored.dominantColor());
            if (stored.phash() != null) ps.setLong(11, stored.phash()); else ps.setNull(11, 0);
            ps.setLong(12, System.currentTimeMillis());
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
        audit(identity, id, size);
    }

    private void audit(Identity identity, String assetId, int size) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,?,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, identity.id());
            ps.setString(3, "chat.attachment");
            ps.setString(4, assetId);
            ps.setString(5, "{\"size\":" + size + "}");
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    private JsonObject attachmentJson(String id, String name, String mime, int size, byte[] bytes) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("assetId", id);
        o.addProperty("name", name == null || name.isBlank() ? AttachmentTypes.safeFileName(id, mime) : name);
        o.addProperty("mime", mime);
        o.addProperty("kind", AttachmentTypes.kindOf(mime));
        o.addProperty("size", size);
        o.addProperty("extractStatus", "skipped");
        o.addProperty("url", "/api/chat/attachments/" + id);
        if (AttachmentTypes.isTextLike(mime) && bytes.length <= 64 * 1024) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            o.addProperty("preview", text.length() <= ChatAttachmentLimits.PREVIEW_CHARS
                    ? text : text.substring(0, ChatAttachmentLimits.PREVIEW_CHARS));
        }
        return o;
    }

    private record AssetFile(String relPath, String mime, String kind) {}

    private AssetFile loadAsset(String id) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT path, mime, kind FROM asset WHERE id = ? AND deleted_at IS NULL")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new AssetFile(rs.getString(1), rs.getString(2), rs.getString(3));
            }
        }
    }

    private void sendFile(HttpServletRequest req, HttpServletResponse res, String id)
            throws SQLException, IOException {
        AssetFile asset = loadAsset(id);
        if (asset == null) {
            res.sendError(404);
            return;
        }
        Path file = store.resolve(asset.relPath());
        if (!file.startsWith(store.root()) || !Files.isRegularFile(file)) {
            res.sendError(404);
            return;
        }
        res.setContentType(asset.mime());
        res.setHeader("Cache-Control", "private, max-age=31536000, immutable");
        res.setHeader("X-Content-Type-Options", "nosniff");
        if ("1".equals(req.getParameter("download"))) {
            res.setHeader("Content-Disposition",
                    "attachment; filename=\"" + AttachmentTypes.safeFileName(id, asset.mime()) + "\"");
        }
        res.setContentLengthLong(Files.size(file));
        try (OutputStream out = res.getOutputStream()) {
            Files.copy(file, out);
        }
    }

    private void sendText(HttpServletRequest req, HttpServletResponse res, String id)
            throws SQLException, IOException {
        AssetFile asset = loadAsset(id);
        if (asset == null) {
            Json.error(res, 404, "invalid_params", "附件不存在");
            return;
        }
        if (!AttachmentTypes.isTextLike(asset.mime())) {
            Json.error(res, 415, "not_text", "这个附件不是文本");
            return;
        }
        Path file = store.resolve(asset.relPath());
        if (!file.startsWith(store.root()) || !Files.isRegularFile(file)) {
            Json.error(res, 404, "invalid_params", "附件不存在");
            return;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        int offset = intParam(req, "offset", 0);
        int limit = Math.max(1, Math.min(ChatAttachmentLimits.TEXT_PAGE_MAX,
                intParam(req, "limit", ChatAttachmentLimits.TEXT_PAGE_DEFAULT)));
        offset = Math.max(0, Math.min(offset, text.length()));
        int end = Math.min(text.length(), offset + limit);
        JsonObject o = new JsonObject();
        o.addProperty("text", text.substring(offset, end));
        o.addProperty("offset", offset);
        o.addProperty("nextOffset", end);
        o.addProperty("hasMore", end < text.length());
        o.addProperty("charset", "UTF-8");
        o.addProperty("extracted", false);
        Json.ok(res, o);
    }

    /// 读到 max 字节为止；超过上限返回 null（不把超大文件读进堆）。
    private static byte @Nullable [] readCapped(InputStream input, long max) throws IOException {
        byte[] bytes = input.readNBytes((int) Math.min(Integer.MAX_VALUE, max + 1));
        return bytes.length > max ? null : bytes;
    }

    private static int intParam(HttpServletRequest req, String name, int def) {
        try {
            String value = req.getParameter(name);
            return value == null ? def : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
