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

    /// A key as it is stored, decrypted. Only the migration path reads this:
    /// the UI and the API never see more than [Entry].
    public record Stored(String provider, String apiKey, @Nullable String baseUrl,
                         @Nullable String label, long createdAt) {}

    /// A key source that lives outside the instance (the panel, in managed
    /// mode). Returning null means "no key for this provider here"; the local
    /// table is then used, which keeps standalone Studio working.
    @FunctionalInterface
    public interface Remote {
        @Nullable Resolved resolve(String provider) throws Exception;
    }

    private final Db db;
    private final KeyVault vault;
    private volatile @Nullable Remote remote;

    public ProviderKeys(Db db, KeyVault vault) {
        this.db = db;
        this.vault = vault;
    }

    /// Points key resolution at the panel-owned store. Null restores the
    /// standalone behaviour (local table only).
    public void setRemote(@Nullable Remote remote) {
        this.remote = remote;
    }

    public void add(String provider, String apiKey, @Nullable String baseUrl,
                    @Nullable String label) throws Exception {
        db.writeLock().lock();
        String id = "media:" + provider + ":" + KeyVault.tail(apiKey);
        String labelText = label != null ? label : "";
        String keyEnc = vault.seal(apiKey);
        String keyTail = KeyVault.tail(apiKey);
        long now = System.currentTimeMillis();
        try {
            int updated;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "UPDATE provider_key SET key_enc=?, key_tail=?, base_url=?, label=?, status='ok'"
                            + " WHERE id=?")) {
                ps.setString(1, keyEnc);
                ps.setString(2, keyTail);
                ps.setString(3, baseUrl);
                ps.setString(4, labelText);
                ps.setString(5, id);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO provider_key(id, provider, label, key_enc, key_tail, base_url,"
                                + " priority, status, created_at) VALUES(?,?,?,?,?,?,0,'ok',?)")) {
                    ps.setString(1, id);
                    ps.setString(2, provider);
                    ps.setString(3, labelText);
                    ps.setString(4, keyEnc);
                    ps.setString(5, keyTail);
                    ps.setString(6, baseUrl);
                    ps.setLong(7, now);
                    ps.executeUpdate();
                }
            }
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
        Remote source = remote;
        if (source != null) {
            try {
                Resolved fromPanel = source.resolve(provider);
                if (fromPanel != null) return fromPanel;
            } catch (Exception e) {
                org.hdsl.studio.server.Log.warn(
                        "[studio] panel media key unavailable for " + provider + ": " + e.getMessage());
            }
        }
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

    /// Every locally stored media key, decrypted, for the one-time push to the
    /// panel. Managed instances keep resolving from the panel afterwards; the
    /// rows stay as a standalone fallback.
    public List<Stored> exportAll() {
        List<Stored> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT provider, key_enc, base_url, label, created_at FROM provider_key"
                        + " WHERE id LIKE 'media:%' ORDER BY created_at")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Stored(rs.getString(1), vault.open(rs.getString(2)),
                            rs.getString(3), rs.getString(4), rs.getLong(5)));
                }
            }
        } catch (Exception e) {
            org.hdsl.studio.server.Log.warn("[studio] cannot export local media keys: " + e.getMessage());
        }
        return out;
    }
}
