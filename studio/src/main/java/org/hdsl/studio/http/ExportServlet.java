package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/**
 * GET /api/export?ids=a,b,c — zip 打包导出：命名模板 + manifest.json
 * （每个产物的完整配方随包走，§5/§2.14）。
 */
public final class ExportServlet extends HttpServlet {

    private final Db db;
    private final ArtifactStore store;

    public ExportServlet(Db db, ArtifactStore store) {
        this.db = db;
        this.store = store;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        List<String> ids = new ArrayList<>();
        if (req.getParameter("ids") != null) {
            for (String id : req.getParameter("ids").split(",")) {
                if (!id.isBlank()) ids.add(id.strip());
            }
        }
        if (ids.isEmpty()) {
            Json.error(res, 400, "invalid_params", "缺少 ids");
            return;
        }
        if (ids.size() > 200) {
            Json.error(res, 400, "invalid_params", "一次最多导出 200 个");
            return;
        }

        res.setContentType("application/zip");
        res.setHeader("Content-Disposition",
                "attachment; filename=\"hdsl-studio-export-"
                        + new SimpleDateFormat("yyyyMMdd-HHmm").format(new Date()) + ".zip\"");
        try (OutputStream os = res.getOutputStream(); ZipOutputStream zip = new ZipOutputStream(os)) {
            JsonArray manifest = new JsonArray();
            int index = 1;
            for (String id : ids) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "SELECT * FROM asset WHERE id = ? AND deleted_at IS NULL")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) continue;
                        Path file = store.resolve(rs.getString("path"));
                        if (!Files.exists(file)) continue;
                        String prompt8 = rs.getString("prompt") != null
                                ? rs.getString("prompt").replaceAll("[^\\p{L}\\p{N}]+", "")
                                : "";
                        prompt8 = prompt8.length() > 8 ? prompt8.substring(0, 8) : prompt8;
                        String ext = rs.getString("path")
                                .substring(rs.getString("path").lastIndexOf('.'));
                        String name = String.format("%03d-%s-%s%s", index++,
                                rs.getObject("seed") != null
                                        ? "seed" + rs.getLong("seed") : "upload",
                                prompt8, ext);
                        zip.putNextEntry(new ZipEntry(name));
                        Files.copy(file, zip);
                        zip.closeEntry();

                        JsonObject entry = new JsonObject();
                        entry.addProperty("file", name);
                        entry.addProperty("prompt", rs.getString("prompt"));
                        entry.addProperty("negativePrompt", rs.getString("negative_prompt"));
                        entry.addProperty("model", rs.getString("model"));
                        entry.addProperty("provider", rs.getString("provider"));
                        entry.addProperty("seed", rs.getObject("seed") != null
                                ? rs.getLong("seed") : null);
                        entry.addProperty("paramsJson", rs.getString("params_json"));
                        entry.addProperty("markedAi", rs.getInt("marked_ai") == 1);
                        entry.addProperty("source", rs.getString("source"));
                        entry.addProperty("createdAt", rs.getLong("created_at"));
                        manifest.add(entry);
                    }
                }
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(Json.GSON.toJson(manifest).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (Exception e) {
            if (!res.isCommitted()) Json.error(res, 500, "internal", "导出失败");
        }
    }
}
