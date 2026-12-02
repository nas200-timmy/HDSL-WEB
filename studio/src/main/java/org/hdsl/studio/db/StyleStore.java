package org.hdsl.studio.db;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * 风格档案 / 角色卡的读写（docs/studio.md §5）。
 *
 * <p>两张表（{@code style_profile}/{@code character}）用同一套列，接口按
 * {@code kind} 区分：{@code style} 的参考图默认 role=style，{@code character}
 * 默认 role=subject。参考图角色只有这两种——生成侧的 {@code references}
 * 原样接收，不做二次翻译。
 */
public final class StyleStore {

    public static final String STYLE = "style";
    public static final String CHARACTER = "character";

    public static final String ROLE_STYLE = "style";
    public static final String ROLE_SUBJECT = "subject";

    private static final String COLUMNS = "id, name, description, prompt_fragment,"
            + " negative_fragment, refs_json, params_override_json, aliases_json,"
            + " appearance, default_size, default_quality, enabled, builtin, created_at";

    /** 一条参考图：assetId + role（style|subject）。 */
    public record Ref(String assetId, String role) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("assetId", assetId);
            o.addProperty("role", role);
            return o;
        }
    }

    /** 风格档案或角色卡的完整视图；kind 由查询的表决定。 */
    public record Profile(String id, String kind, String name, String description,
                          String positive, String negative, List<Ref> references,
                          List<String> aliases, String appearance, String defaultSize,
                          String defaultQuality, boolean enabled, boolean builtin,
                          String paramsOverrideJson, long createdAt) {

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("kind", kind);
            o.addProperty("name", name);
            o.addProperty("description", description);
            o.addProperty("positive", positive);
            o.addProperty("negative", negative);
            JsonArray refs = new JsonArray();
            JsonArray ids = new JsonArray();
            for (Ref ref : references) {
                refs.add(ref.toJson());
                ids.add(ref.assetId());
            }
            o.add("references", refs);
            o.add("referenceAssetIds", ids);
            JsonArray aliasArr = new JsonArray();
            for (String alias : aliases) aliasArr.add(alias);
            o.add("aliases", aliasArr);
            o.addProperty("appearance", appearance);
            o.addProperty("defaultSize", defaultSize);
            o.addProperty("defaultQuality", defaultQuality);
            o.addProperty("enabled", enabled);
            o.addProperty("builtin", builtin);
            try {
                o.add("paramsOverride", JsonParser.parseString(
                        paramsOverrideJson == null || paramsOverrideJson.isBlank()
                                ? "{}" : paramsOverrideJson));
            } catch (RuntimeException e) {
                o.add("paramsOverride", new JsonObject());
            }
            o.addProperty("createdAt", createdAt);
            return o;
        }
    }

    public enum DeleteResult { DELETED, NOT_FOUND, BUILTIN_LOCKED }

    private final Db db;

    public StyleStore(Db db) {
        this.db = db;
    }

    public List<Profile> list(String kind) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM " + table(kind)
                + " ORDER BY builtin DESC, created_at DESC";
        List<Profile> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(read(rs, kind));
        }
        return out;
    }

    public @Nullable Profile get(String kind, String id) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT " + COLUMNS + " FROM " + table(kind) + " WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? read(rs, kind) : null;
            }
        }
    }

    /**
     * 按 id、名称或别名取档案（agent 的「点名使用」入口）。名称/别名不区分
     * 英文大小写；中文按原样匹配。
     */
    public @Nullable Profile resolve(String kind, String idOrName) throws SQLException {
        String key = idOrName == null ? "" : idOrName.strip();
        if (key.isEmpty()) return null;
        Profile byId = get(kind, key);
        if (byId != null) return byId;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT " + COLUMNS + " FROM " + table(kind) + " WHERE name = ? COLLATE NOCASE")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return read(rs, kind);
            }
        }
        if (!CHARACTER.equals(kind)) return null;
        // 角色别名：表很小，逐行比对即可（aliases_json 是用户输入，不拼 SQL）。
        for (Profile p : list(CHARACTER)) {
            for (String alias : p.aliases()) {
                if (alias.equalsIgnoreCase(key)) return p;
            }
        }
        return null;
    }

    public Profile create(String kind, JsonObject body) throws SQLException {
        String id = UUID.randomUUID().toString();
        String name = name(body, kind);
        String description = text(body, "description", "");
        String positive = firstText(body, "", "positive", "promptFragment", "prompt");
        String negative = firstText(body, "", "negative", "negativeFragment", "negativePrompt");
        List<Ref> refs = references(body, kind);
        List<String> aliases = aliases(body);
        String appearance = text(body, "appearance", "");
        String defaultSize = text(body, "defaultSize", "");
        String defaultQuality = quality(text(body, "defaultQuality", ""));
        String params = params(body);
        boolean enabled = !body.has("enabled") || body.get("enabled").getAsBoolean();

        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO " + table(kind) + "(" + COLUMNS + ") VALUES("
                        + "?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            int i = 1;
            ps.setString(i++, id);
            ps.setString(i++, name);
            ps.setString(i++, description);
            ps.setString(i++, positive);
            ps.setString(i++, negative);
            ps.setString(i++, refsJson(refs));
            ps.setString(i++, params);
            ps.setString(i++, aliasesJson(aliases));
            ps.setString(i++, appearance);
            ps.setString(i++, defaultSize);
            ps.setString(i++, defaultQuality);
            ps.setInt(i++, enabled ? 1 : 0);
            ps.setInt(i++, 0); // builtin 只能由迁移/预设播种写入
            ps.setLong(i, System.currentTimeMillis());
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
        return get(kind, id);
    }

    /** 局部更新：只改请求里出现的字段；builtin/id 不可由请求改写。 */
    public @Nullable Profile update(String kind, String id, JsonObject body) throws SQLException {
        Profile current = get(kind, id);
        if (current == null) return null;

        String name = body.has("name") ? name(body, kind) : current.name();
        String description = body.has("description")
                ? text(body, "description", "") : current.description();
        String positive = body.has("positive") || body.has("promptFragment") || body.has("prompt")
                ? firstText(body, "", "positive", "promptFragment", "prompt") : current.positive();
        String negative = body.has("negative") || body.has("negativeFragment")
                || body.has("negativePrompt")
                ? firstText(body, "", "negative", "negativeFragment", "negativePrompt")
                : current.negative();
        List<Ref> refs = body.has("references") || body.has("referenceAssetIds")
                ? references(body, kind) : current.references();
        List<String> aliases = body.has("aliases") ? aliases(body) : current.aliases();
        String appearance = body.has("appearance")
                ? text(body, "appearance", "") : current.appearance();
        String defaultSize = body.has("defaultSize")
                ? text(body, "defaultSize", "") : current.defaultSize();
        String defaultQuality = body.has("defaultQuality")
                ? quality(text(body, "defaultQuality", "")) : current.defaultQuality();
        String params = body.has("paramsOverride") ? params(body) : current.paramsOverrideJson();
        boolean enabled = body.has("enabled")
                ? body.get("enabled").getAsBoolean() : current.enabled();

        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE " + table(kind) + " SET name=?, description=?, prompt_fragment=?,"
                        + " negative_fragment=?, refs_json=?, params_override_json=?,"
                        + " aliases_json=?, appearance=?, default_size=?, default_quality=?,"
                        + " enabled=? WHERE id=?")) {
            ps.setString(1, name);
            ps.setString(2, description);
            ps.setString(3, positive);
            ps.setString(4, negative);
            ps.setString(5, refsJson(refs));
            ps.setString(6, params);
            ps.setString(7, aliasesJson(aliases));
            ps.setString(8, appearance);
            ps.setString(9, defaultSize);
            ps.setString(10, defaultQuality);
            ps.setInt(11, enabled ? 1 : 0);
            ps.setString(12, id);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
        return get(kind, id);
    }

    /** 内置预设可停用不可删：DELETE 前先看 builtin。 */
    public DeleteResult delete(String kind, String id) throws SQLException {
        Profile current = get(kind, id);
        if (current == null) return DeleteResult.NOT_FOUND;
        if (current.builtin()) return DeleteResult.BUILTIN_LOCKED;
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "DELETE FROM " + table(kind) + " WHERE id = ? AND builtin = 0")) {
            ps.setString(1, id);
            ps.executeUpdate();
            return DeleteResult.DELETED;
        } finally {
            db.writeLock().unlock();
        }
    }

    public static String table(String kind) {
        if (STYLE.equals(kind)) return "style_profile";
        if (CHARACTER.equals(kind)) return "character";
        throw new IllegalArgumentException("kind 只能是 style 或 character");
    }

    private static Profile read(ResultSet rs, String kind) throws SQLException {
        return new Profile(
                rs.getString("id"),
                kind,
                rs.getString("name"),
                rs.getString("description") == null ? "" : rs.getString("description"),
                rs.getString("prompt_fragment") == null ? "" : rs.getString("prompt_fragment"),
                rs.getString("negative_fragment") == null ? "" : rs.getString("negative_fragment"),
                parseRefs(rs.getString("refs_json"), defaultRole(kind)),
                parseAliases(rs.getString("aliases_json")),
                rs.getString("appearance") == null ? "" : rs.getString("appearance"),
                rs.getString("default_size") == null ? "" : rs.getString("default_size"),
                rs.getString("default_quality") == null ? "" : rs.getString("default_quality"),
                rs.getInt("enabled") == 1,
                rs.getInt("builtin") == 1,
                rs.getString("params_override_json") == null
                        ? "{}" : rs.getString("params_override_json"),
                rs.getLong("created_at"));
    }

    private static String defaultRole(String kind) {
        return CHARACTER.equals(kind) ? ROLE_SUBJECT : ROLE_STYLE;
    }

    private static String name(JsonObject body, String kind) {
        String name = body.has("name") && !body.get("name").isJsonNull()
                ? body.get("name").getAsString().strip() : "";
        if (name.isEmpty() || name.length() > 64) {
            throw new IllegalArgumentException((CHARACTER.equals(kind) ? "角色名" : "风格名")
                    + "必填且 ≤64 字");
        }
        return name;
    }

    private static String text(JsonObject body, String key, String fallback) {
        if (!body.has(key) || body.get(key).isJsonNull()) return fallback;
        JsonElement el = body.get(key);
        return el.isJsonPrimitive() ? el.getAsString().strip() : fallback;
    }

    private static String firstText(JsonObject body, String fallback, String... keys) {
        for (String key : keys) {
            if (body.has(key) && !body.get(key).isJsonNull()) {
                JsonElement el = body.get(key);
                if (el.isJsonPrimitive()) return el.getAsString().strip();
            }
        }
        return fallback;
    }

    private static String quality(String value) {
        String q = value == null ? "" : value.strip();
        if (q.isEmpty() || "draft".equals(q) || "final".equals(q)) return q;
        throw new IllegalArgumentException("默认档位只能是 draft 或 final");
    }

    private static String params(JsonObject body) {
        if (body.has("paramsOverride") && body.get("paramsOverride").isJsonObject()) {
            return body.getAsJsonObject("paramsOverride").toString();
        }
        return "{}";
    }

    private static String refsJson(List<Ref> refs) {
        JsonArray arr = new JsonArray();
        for (Ref ref : refs) arr.add(ref.toJson());
        return arr.toString();
    }

    private static String aliasesJson(List<String> aliases) {
        JsonArray arr = new JsonArray();
        for (String alias : aliases) arr.add(alias);
        return arr.toString();
    }

    /** 参考图既接受完整对象（带 role），也接受旧接口的纯 assetId 数组。 */
    static List<Ref> references(JsonObject body, String kind) {
        JsonElement el = body.has("references") ? body.get("references")
                : body.has("referenceAssetIds") ? body.get("referenceAssetIds") : null;
        return parseRefs(el, defaultRole(kind));
    }

    static List<Ref> parseRefs(@Nullable JsonElement el, String defaultRole) {
        List<Ref> out = new ArrayList<>();
        if (el == null || !el.isJsonArray()) return out;
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (JsonElement item : el.getAsJsonArray()) {
            String assetId;
            String role = defaultRole;
            if (item.isJsonPrimitive()) {
                assetId = item.getAsString();
            } else if (item.isJsonObject()) {
                JsonObject o = item.getAsJsonObject();
                assetId = firstText(o, "", "assetId", "id");
                String rawRole = firstText(o, "", "role").toLowerCase(Locale.ROOT);
                if (!rawRole.isEmpty()) {
                    if (!ROLE_STYLE.equals(rawRole) && !ROLE_SUBJECT.equals(rawRole)) {
                        throw new IllegalArgumentException("参考图 role 只能是 style 或 subject");
                    }
                    role = rawRole;
                }
            } else {
                continue;
            }
            assetId = assetId == null ? "" : assetId.strip();
            if (assetId.isEmpty() || !seen.add(assetId)) continue;
            out.add(new Ref(assetId, role));
        }
        return out;
    }

    private static List<Ref> parseRefs(@Nullable String json, String defaultRole) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return parseRefs(JsonParser.parseString(json), defaultRole);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    static List<String> aliases(JsonObject body) {
        if (!body.has("aliases") || body.get("aliases").isJsonNull()) return List.of();
        JsonElement el = body.get("aliases");
        List<String> out = new ArrayList<>();
        if (el.isJsonArray()) {
            for (JsonElement item : el.getAsJsonArray()) {
                if (item.isJsonPrimitive()) addAlias(out, item.getAsString());
            }
        } else if (el.isJsonPrimitive()) {
            for (String alias : el.getAsString().split("[,，、\\s]+")) addAlias(out, alias);
        }
        return out;
    }

    private static List<String> parseAliases(@Nullable String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonArray()) return List.of();
            List<String> out = new ArrayList<>();
            for (JsonElement item : el.getAsJsonArray()) {
                if (item.isJsonPrimitive()) addAlias(out, item.getAsString());
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static void addAlias(List<String> out, String raw) {
        String alias = raw == null ? "" : raw.strip();
        if (alias.isEmpty() || alias.length() > 32) return;
        for (String existing : out) {
            if (existing.equalsIgnoreCase(alias)) return;
        }
        if (out.size() < 20) out.add(alias);
    }
}
