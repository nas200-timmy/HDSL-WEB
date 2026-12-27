package org.hdsl.studio.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jetbrains.annotations.Nullable;

/** Small key-value store for instance preferences (default models, UI choices). */
public final class SettingsStore {

    private final Db db;

    public SettingsStore(Db db) {
        this.db = db;
    }

    public @Nullable String get(String key) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT value FROM setting WHERE key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public void put(String key, String value) throws SQLException {
        db.writeLock().lock();
        try {
            int updated;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "UPDATE setting SET value = ? WHERE key = ?")) {
                ps.setString(1, value);
                ps.setString(2, key);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO setting(key, value) VALUES(?,?)")) {
                    ps.setString(1, key);
                    ps.setString(2, value);
                    ps.executeUpdate();
                }
            }
        } finally {
            db.writeLock().unlock();
        }
    }
}
