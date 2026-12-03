package org.hdsl.studio.provider;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.jetbrains.annotations.Nullable;

/**
 * Media-provider keys (docs/studio.md §4.1 密钥池）：multiple keys per provider,
 * AES-GCM at rest, only the tail is ever echoed. Table provider_key with
 * id 'media:<provider>' rows (LLM keys use 'llm:<profile>').
 */
public final class ProviderKeys {

    public record Entry(String id, String provider, String label, @Nullable String baseUrl,
                        String keyTail, String status) {}

    private final Db db;
    private final KeyVault vault;

    public ProviderKeys(Db db, KeyVault vault) {
        this.db = db;
        this.vault = vault;
    }

    public void add(String provider, String apiKey, @Nullable String baseUrl,
                    @Nullable String label) throws Exception {
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                // 同一个 key 再保存一次不是错误：尾号做主键，按 id 覆盖。
                "INSERT INTO provider_key(id, provider, label, key_enc, key_tail, base_url,"
                        + " priority, status, created_at) VALUES(?,?,?,?,?,?,0,'ok',?)"
                        + " ON CONFLICT(id) DO UPDATE SET key_enc=excluded.key_enc,"
                        + " key_tail=excluded.key_tail, base_url=excluded.base_url,"
                        + " label=excluded.label, status='ok'")) {
            ps.setString(1, "media:" + provider + ":" + KeyVault.tail(apiKey));
            ps.setString(2, provider);
            ps.setString(3, label != null ? label : "");
            ps.setString(4, vault.seal(apiKey));
            ps.setString(5, KeyVault.tail(apiKey));
            ps.setString(6, baseUrl);
            ps.setLong(7, System.currentTimeMillis());
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
    }

    public List<Entry> list(String provider) throws Exception {
        List<Entry> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, provider, label, base_url, key_tail, status FROM provider_key"
                        + " WHERE id LIKE 'media:' || ? || ':%' ORDER BY created_at")) {
            ps.setString(1, provider);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Entry(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6)));
                }
            }
        }
        return out;
    }

    public void remove(String id) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "DELETE FROM provider_key WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    /** First usable key (key pool rotation comes with real load, §4.1). */
    public record Resolved(String apiKey, @Nullable String baseUrl) {}

    public @Nullable Resolved resolve(String provider) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT key_enc, base_url FROM provider_key WHERE id LIKE 'media:' || ? || ':%'"
                        + " AND status = 'ok' ORDER BY priority, created_at LIMIT 1")) {
            ps.setString(1, provider);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? new Resolved(vault.open(rs.getString(1)), rs.getString(2))
                        : null;
            }
        }
    }
}
