package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.asset.AttachmentTypes;
import org.hdsl.studio.asset.VideoThumb;
import org.hdsl.studio.server.Json;

/**
 * /api/assets — search (q/kind/board/favorite/rating/color), file and thumb
 * download, meta update (favorite/rating/tags), multipart upload for the
 * composer's attachments, recycle bin via deleted_at (docs/studio.md §5/§6).
 *
 * <p>视频没有现成缩略图时，/thumb 用 ffmpeg 抽首帧并缓存；ffmpeg 不存在
 * 回 415，前端退回 &lt;video&gt; 元素自己显示首帧。
 */
public final class AssetsServlet extends HttpServlet {

    private static final Duration FFMPEG_TIMEOUT = Duration.ofSeconds(20);

    private final org.hdsl.studio.db.Db db;
    private final ArtifactStore store;

    public AssetsServlet(org.hdsl.studio.db.Db db, ArtifactStore store) {
        this.db = db;
        this.store = store;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String id = pathId(req);
        try {
            if (id != null) {
                String action = action(req);
                switch (action) {
                    case "file" -> sendFile(req, res, id, false);
                    case "thumb" -> sendFile(req, res, id, true);
                    case "lineage" -> lineage(res, id);
                    case "similar" -> similar(req, res, id);
                    default -> getOne(res, id);
                }
                return;
            }
            list(req, res);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res)
            throws IOException, ServletException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        // 输入条附件：multipart 上传落到资产目录，返回素材（assetId 即 id）。
        if ("/upload".equals(path) || "/upload/".equals(path)) {
            upload(req, res);
            return;
        }
        String id = pathId(req);
        if (id == null) {
            Json.error(res, 404, "invalid_params", "未知接口");
            return;
        }
        JsonObject body = Json.body(req);
        try {
            switch (action(req)) {
                case "meta" -> updateMeta(res, id, body);
                case "delete" -> softDelete(res, id);
                case "restore" -> restore(res, id);
                default -> Json.error(res, 404, "invalid_params", "未知操作");
            }
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "更新失败");
        }
    }

    /**
     * POST /api/assets/upload（multipart，字段名 file）— 图片 / 视频 / 音频 / 文本都收。
     * 内容寻址：同一份内容已在库里就直接返回旧素材，不重复落盘。
     */
    private void upload(HttpServletRequest req, HttpServletResponse res)
            throws IOException, ServletException {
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
        String mime = AttachmentTypes.mimeOf(part.getSubmittedFileName(), part.getContentType());
        if (mime == null) {
            Json.error(res, 415, "unsupported_media_type", "只支持图片、视频或音频文件");
            return;
        }
        byte[] bytes = part.getInputStream().readAllBytes();
        if (bytes.length == 0) {
            Json.error(res, 400, "invalid_params", "文件为空");
            return;
        }
        try {
            ArtifactStore.Stored stored = store.put(bytes, mime);
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT id, kind, mime FROM asset WHERE sha256 = ? AND deleted_at IS NULL")) {
                ps.setString(1, stored.sha256());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        Json.ok(res, uploadedJson(rs.getString(1), rs.getString(2),
                                rs.getString(3), stored, true));
                        return;
                    }
                }
            }
            String id = UUID.randomUUID().toString();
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
            audit(identity, id);
            Json.ok(res, uploadedJson(id, kind, mime, stored, false));
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "保存素材失败");
        } catch (IOException e) {
            Json.error(res, 500, "internal", "写入素材文件失败");
        }
    }

    private static JsonObject uploadedJson(String id, String kind, String mime,
                                           ArtifactStore.Stored stored, boolean deduplicated) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("assetId", id);
        o.addProperty("kind", kind);
        o.addProperty("mime", mime);
        o.addProperty("width", stored.width());
        o.addProperty("height", stored.height());
        o.addProperty("deduplicated", deduplicated);
        return o;
    }

    private void audit(Identity identity, String assetId) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,NULL,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, identity.id());
            ps.setString(3, "asset.upload");
            ps.setString(4, assetId);
            ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    private void list(HttpServletRequest req, HttpServletResponse res)
            throws SQLException, IOException {
        StringBuilder sql = new StringBuilder("SELECT * FROM asset WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (!"1".equals(req.getParameter("trash"))) {
            sql.append(" AND deleted_at IS NULL");
        } else {
            sql.append(" AND deleted_at IS NOT NULL");
        }
        String q = req.getParameter("q");
        if (q != null && !q.isBlank()) {
            sql.append(" AND (prompt LIKE ? OR tags_json LIKE ?)");
            args.add("%" + q + "%");
            args.add("%" + q + "%");
        }
        String kind = req.getParameter("kind");
        if (kind != null && !kind.isBlank()) {
            sql.append(" AND kind = ?");
            args.add(kind);
        } else {
            // 输入条的长文本附件也存进 asset（kind=text）以便按 id 引用；它们不是
            // 作品，默认不进素材库列表。
            sql.append(" AND kind != 'text'");
        }
        if ("1".equals(req.getParameter("favorite"))) {
            sql.append(" AND favorite = 1");
        }
        String job = req.getParameter("job");
        if (job != null && !job.isBlank()) {
            sql.append(" AND job_id = ?");
            args.add(job);
        }
        String rating = req.getParameter("rating");
        if (rating != null) {
            sql.append(" AND rating >= ?");
            args.add(Integer.parseInt(rating));
        }
        String color = req.getParameter("color");
        if (color != null) {
            sql.append(" AND dominant_color = ?");
            args.add(color);
        }
        String board = req.getParameter("board");
        if (board != null) {
            // smart 板 = 保存的搜索规则，现查现算；normal 板 = 成员子查询（§5）
            String boardKind = null;
            String rule = null;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT kind, rule_json FROM board WHERE id = ?")) {
                ps.setString(1, board);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        boardKind = rs.getString(1);
                        rule = rs.getString(2);
                    }
                }
            }
            if ("smart".equals(boardKind) && rule != null) {
                org.hdsl.studio.asset.SmartBoard.appendRule(rule, sql, args);
            } else {
                sql.append(" AND id IN (SELECT asset_id FROM board_asset WHERE board_id = ?)");
                args.add(board);
            }
        }
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        args.add(Math.min(500, intParam(req, "limit", 200)));
        args.add(intParam(req, "offset", 0));

        try (PreparedStatement ps = db.conn().prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            List<JsonObject> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs));
            }
            Json.ok(res, out);
        }
    }

    /** 相似图（§2.12）：aHash 汉明距离，默认阈值 10；目标缺 phash 时现场补算。 */
    private void similar(HttpServletRequest req, HttpServletResponse res, String id)
            throws SQLException, IOException {
        Long target = null;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT phash, path, mime FROM asset WHERE id = ? AND deleted_at IS NULL")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    Json.error(res, 404, "invalid_params", "素材不存在");
                    return;
                }
                target = rs.getObject(1) != null ? rs.getLong(1) : null;
                if (target == null && rs.getString(3).startsWith("image/")) {
                    // 老数据没有 phash：现场补算并回写
                    java.nio.file.Path file = store.resolve(rs.getString(2));
                    if (java.nio.file.Files.exists(file)) {
                        var img = javax.imageio.ImageIO.read(file.toFile());
                        if (img != null) {
                            target = org.hdsl.studio.asset.ArtifactStore.aHash(img);
                            try (PreparedStatement up = db.conn().prepareStatement(
                                    "UPDATE asset SET phash = ? WHERE id = ?")) {
                                up.setLong(1, target);
                                up.setString(2, id);
                                up.executeUpdate();
                            }
                        }
                    }
                }
            }
        }
        if (target == null) {
            Json.ok(res, new java.util.ArrayList<>());
            return;
        }
        int threshold = 10;
        if (req.getParameter("threshold") != null) {
            threshold = Integer.parseInt(req.getParameter("threshold"));
        }
        List<JsonObject> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM asset WHERE phash IS NOT NULL AND id != ?"
                        + " AND deleted_at IS NULL")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int dist = Long.bitCount(rs.getLong("phash") ^ target);
                    if (dist <= threshold) {
                        JsonObject o = row(rs);
                        o.addProperty("distance", dist);
                        out.add(o);
                    }
                }
            }
        }
        out.sort((a, b) -> Integer.compare(a.get("distance").getAsInt(),
                b.get("distance").getAsInt()));
        Json.ok(res, out);
    }

    private void getOne(HttpServletResponse res, String id) throws SQLException, IOException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM asset WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    Json.error(res, 404, "invalid_params", "素材不存在");
                    return;
                }
                Json.ok(res, row(rs));
            }
        }
    }

    /** 血缘（§5 关键点 2）：父链 + 直接子代，前后各一跳，可逐级走下去。 */
    private void lineage(HttpServletResponse res, String id) throws SQLException, IOException {
        JsonObject out = new JsonObject();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM asset WHERE id = (SELECT parent_asset_id FROM asset"
                        + " WHERE id = ?) AND deleted_at IS NULL")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                out.add("parent", rs.next() ? row(rs) : null);
            }
        }
        com.google.gson.JsonArray children = new com.google.gson.JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM asset WHERE parent_asset_id = ? AND deleted_at IS NULL"
                        + " ORDER BY created_at")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) children.add(row(rs));
            }
        }
        out.add("children", children);
        Json.ok(res, out);
    }

    private void sendFile(HttpServletRequest req, HttpServletResponse res, String id, boolean thumb)
            throws SQLException, IOException {
        String rel;
        String thumbRel;
        String mime;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT path, thumb_path, mime FROM asset"
                        + " WHERE id = ? AND deleted_at IS NULL")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    res.sendError(404);
                    return;
                }
                rel = rs.getString(1);
                thumbRel = rs.getString(2);
                mime = rs.getString(3);
            }
        }
        Path file = store.resolve(rel);
        if (!file.startsWith(store.root()) || !Files.exists(file)) {
            res.sendError(404);
            return;
        }
        String type;
        Path payload;
        if (!thumb) {
            payload = file;
            type = mime;
        } else if (thumbRel != null && Files.exists(store.resolve(thumbRel))) {
            payload = store.resolve(thumbRel);
            type = "image/png";
        } else if (mime != null && mime.startsWith("video/")) {
            // 视频没有随上传生成缩略图（ffmpeg 可能不在），按需抽首帧并缓存。
            ThumbResult generated = videoThumb(id, file);
            if (generated.path() == null) {
                // 没有 ffmpeg → 415；前端 onError 后退回 <video> 自己显示首帧。
                // 有 ffmpeg 但抽帧失败 → 404（这个视频确实没有可用的缩略图）。
                res.sendError(generated.noFfmpeg() ? 415 : 404);
                return;
            }
            payload = generated.path();
            type = "image/png";
        } else {
            res.sendError(404);
            return;
        }
        res.setContentType(type);
        res.setHeader("Cache-Control", "private, max-age=31536000, immutable");
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setContentLengthLong(Files.size(payload));
        try (OutputStream out = res.getOutputStream()) {
            Files.copy(payload, out);
        }
    }

    private record ThumbResult(Path path, boolean noFfmpeg) {}

    /** 视频首帧缩略图：缓存到 assets/.thumbs/ffmpeg/&lt;assetId&gt;.png，并回写 thumb_path。 */
    private ThumbResult videoThumb(String assetId, Path video) throws SQLException {
        Path cacheDir = store.root().resolve(".thumbs/ffmpeg");
        Path cached = cacheDir.resolve(assetId + ".png");
        try {
            if (Files.isRegularFile(cached) && Files.size(cached) > 0) {
                return new ThumbResult(cached, false);
            }
            Files.createDirectories(cacheDir);
            Path temp = Files.createTempFile(store.root().resolve(".thumbs"), "video-", ".png");
            try {
                VideoThumb.Status status = VideoThumb.extract(video, temp, FFMPEG_TIMEOUT);
                if (status == VideoThumb.Status.NO_FFMPEG) {
                    return new ThumbResult(null, true);
                }
                if (status != VideoThumb.Status.OK) return new ThumbResult(null, false);
                // 同名并发请求：文件系统层面的原子替换，谁后到谁赢，内容一样。
                Files.move(temp, cached, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "UPDATE asset SET thumb_path = ? WHERE id = ?")) {
                ps.setString(1, ".thumbs/ffmpeg/" + assetId + ".png");
                ps.setString(2, assetId);
                ps.executeUpdate();
            }
            return new ThumbResult(cached, false);
        } catch (IOException e) {
            return new ThumbResult(null, false);
        }
    }

    private void updateMeta(HttpServletResponse res, String id, JsonObject body)
            throws SQLException, IOException {
        List<String> sets = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        if (body.has("favorite")) {
            sets.add("favorite = ?");
            args.add(body.get("favorite").getAsBoolean() ? 1 : 0);
        }
        if (body.has("rating")) {
            sets.add("rating = ?");
            args.add(Math.max(0, Math.min(5, body.get("rating").getAsInt())));
        }
        if (body.has("tags")) {
            sets.add("tags_json = ?");
            args.add(body.getAsJsonArray("tags").toString());
        }
        if (sets.isEmpty()) {
            Json.error(res, 400, "invalid_params", "没有要更新的字段");
            return;
        }
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE asset SET " + String.join(", ", sets) + " WHERE id = ?")) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            ps.setString(args.size() + 1, id);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
        getOne(res, id);
    }

    private void softDelete(HttpServletResponse res, String id) throws SQLException, IOException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE asset SET deleted_at = ? WHERE id = ?")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, id);
            ps.executeUpdate();
        }
        Json.ok(res, new JsonObject());
    }

    private void restore(HttpServletResponse res, String id) throws SQLException, IOException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE asset SET deleted_at = NULL WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
        Json.ok(res, new JsonObject());
    }

    private static JsonObject row(ResultSet rs) throws SQLException {
        JsonObject o = new JsonObject();
        o.addProperty("id", rs.getString("id"));
        o.addProperty("kind", rs.getString("kind"));
        o.addProperty("sha256", rs.getString("sha256"));
        o.addProperty("mime", rs.getString("mime"));
        o.addProperty("width", (Integer) rs.getObject("width"));
        o.addProperty("height", (Integer) rs.getObject("height"));
        o.addProperty("durationMs", (Integer) rs.getObject("duration_ms"));
        o.addProperty("dominantColor", rs.getString("dominant_color"));
        o.addProperty("prompt", rs.getString("prompt"));
        o.addProperty("negativePrompt", rs.getString("negative_prompt"));
        o.addProperty("model", rs.getString("model"));
        o.addProperty("provider", rs.getString("provider"));
        o.addProperty("seed", rs.getObject("seed") != null ? rs.getLong("seed") : null);
        o.addProperty("paramsJson", rs.getString("params_json"));
        o.addProperty("parentAssetId", rs.getString("parent_asset_id"));
        o.addProperty("source", rs.getString("source"));
        o.addProperty("rating", rs.getInt("rating"));
        o.addProperty("favorite", rs.getInt("favorite") == 1);
        o.addProperty("tags", rs.getString("tags_json"));
        o.addProperty("createdAt", rs.getLong("created_at"));
        return o;
    }

    private static String pathId(HttpServletRequest req) {
        String p = req.getPathInfo();
        if (p == null || p.equals("/")) return null;
        String[] parts = p.split("/");
        return parts.length >= 2 ? parts[1] : null;
    }

    private static String action(HttpServletRequest req) {
        String[] parts = req.getPathInfo() != null ? req.getPathInfo().split("/") : new String[0];
        return parts.length >= 3 ? parts[2] : "";
    }

    private static int intParam(HttpServletRequest req, String name, int def) {
        String v = req.getParameter(name);
        return v == null ? def : Integer.parseInt(v);
    }
}
