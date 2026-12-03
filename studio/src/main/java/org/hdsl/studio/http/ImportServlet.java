package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;
import org.hdsl.studio.util.PngMeta;

/**
 * POST /api/import — 批量导入外部图（multipart）。内嵌配方解析回填（§2.7）；
 * source=uploaded。上传素材记 audit（审核双端之前的最小留痕，§2.13）。
 *
 * Multipart 需要在注册处开配置：见 StudioServer 里的 MULTIPART_CONFIG。
 */
public final class ImportServlet extends HttpServlet {

    public static final MultipartConfigElement MULTIPART_CONFIG =
            new MultipartConfigElement((String) null, 512L * 1024 * 1024,
                    1024L * 1024 * 1024, 8 * 1024 * 1024);

    private final Db db;
    private final ArtifactStore store;

    public ImportServlet(Db db, ArtifactStore store) {
        this.db = db;
        this.store = store;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res)
            throws IOException, ServletException {
        Identity identity = (Identity) req.getAttribute("identity");
        List<JsonObject> imported = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Part part : req.getParts()) {
            if (!"files".equals(part.getName())) continue;
            String mime = part.getContentType() != null ? part.getContentType() : "image/png";
            if (!mime.startsWith("image/")) {
                skipped.add(part.getSubmittedFileName() + "（不是图片）");
                continue;
            }
            byte[] bytes = part.getInputStream().readAllBytes();
            try {
                imported.add(importOne(bytes, mime, identity));
            } catch (Exception e) {
                org.hdsl.studio.server.Log.error("[studio] import failed for "
                        + part.getSubmittedFileName(), e);
                skipped.add(part.getSubmittedFileName() + "（导入失败）");
            }
        }
        JsonObject out = new JsonObject();
        out.add("imported", com.google.gson.JsonParser.parseString(
                Json.GSON.toJson(imported)));
        out.add("skipped", com.google.gson.JsonParser.parseString(Json.GSON.toJson(skipped)));
        Json.ok(res, out);
    }

    private JsonObject importOne(byte[] bytes, String mime, Identity identity)
            throws Exception {
        ArtifactStore.Stored stored = store.put(bytes, mime);
        // 内容寻址：同一张图只存一份，重复导入直接返回已有素材（§5）。
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id FROM asset WHERE sha256 = ?")) {
            ps.setString(1, stored.sha256());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    JsonObject existing = new JsonObject();
                    existing.addProperty("id", rs.getString(1));
                    existing.addProperty("sha256", stored.sha256());
                    existing.addProperty("deduplicated", true);
                    return existing;
                }
            }
        }
        PngMeta.Recipe recipe = PngMeta.extract(bytes);

        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path, thumb_path, mime, width, height, dominant_color, phash, prompt, negative_prompt, model, provider, seed, params_json, source, created_at) VALUES(?,?,NULL,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'uploaded',?)")) {
            ps.setString(1, id);
            ps.setString(2, null);
            ps.setString(3, identity.id());
            ps.setString(4, "image");
            ps.setString(5, stored.sha256());
            ps.setString(6, stored.relPath());
            ps.setString(7, stored.relThumbPath());
            ps.setString(8, mime);
            if (stored.width() != null) ps.setInt(9, stored.width()); else ps.setNull(9, 0);
            if (stored.height() != null) ps.setInt(10, stored.height()); else ps.setNull(10, 0);
            ps.setString(11, stored.dominantColor());
            if (stored.phash() != null) ps.setLong(12, stored.phash()); else ps.setNull(12, 0);
            ps.setString(13, recipe != null ? recipe.prompt() : null);
            ps.setString(14, recipe != null ? recipe.negativePrompt() : null);
            ps.setString(15, recipe != null ? recipe.model() : null);
            ps.setString(16, null);
            if (recipe != null && recipe.seed() != null) {
                ps.setLong(17, recipe.seed());
            } else {
                ps.setNull(17, 0);
            }
            ps.setString(18, recipe != null && recipe.rawJson() != null ? recipe.rawJson() : null);
            ps.setLong(19, now);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
        audit(identity, id, recipe != null);

        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("sha256", stored.sha256());
        o.addProperty("recipeParsed", recipe != null);
        return o;
    }

    private void audit(Identity identity, String assetId, boolean recipeParsed) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,?,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, identity.id());
            ps.setString(3, "asset.import");
            ps.setString(4, assetId);
            ps.setString(5, "{\"recipeParsed\":" + recipeParsed + "}");
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }
}
