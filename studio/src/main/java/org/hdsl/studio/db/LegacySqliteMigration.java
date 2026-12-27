package org.hdsl.studio.db;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/**
 * One-time migration of a legacy Studio SQLite {@code studio.db} (+ {@code -wal})
 * into a fresh pure-Java H2 database file ({@code studio.mv.db}).
 *
 * <p>Everything is read by {@link SqliteLegacyReader} (pure JDK, no SQLite native
 * library). Rows are loaded into a temporary H2 file with the full current schema,
 * then atomically moved to the canonical {@code .mv.db} path. The original SQLite
 * files are never modified and are kept as a backup.
 */
final class LegacySqliteMigration {

    private static final Logger LOG = Logger.getLogger(LegacySqliteMigration.class.getName());

    private LegacySqliteMigration() {
    }

    static boolean migrateIfPresent(Path legacyDb, Path legacyWal, Path h2Base, Path canonical) {
        Path tempBase = Path.of(h2Base.toString() + "-migrating");
        Path tempMv = Path.of(tempBase.toString() + ".mv.db");
        Path tempTrace = Path.of(tempBase.toString() + ".trace.db");
        try {
            try {
                Files.deleteIfExists(tempMv);
                Files.deleteIfExists(tempTrace);
            } catch (java.io.IOException ignored) {
            }

            SqliteLegacyReader.ExtractionResult extracted =
                    SqliteLegacyReader.extract(legacyDb, legacyWal);
            Map<String, SqliteLegacyReader.TableData> legacyTables = new LinkedHashMap<>();
            for (var t : extracted.tables()) {
                legacyTables.put(t.name().toLowerCase(Locale.ROOT), t);
            }

            int legacyVersion = extracted.userVersion() > 0 ? extracted.userVersion() : 1;
            try (Connection conn = openTempH2(tempBase)) {
                Db.migrateSchema(conn);

                Map<String, String> h2Tables = new LinkedHashMap<>();
                Map<String, Map<String, String>> h2ColumnsByUpper = new HashMap<>();
                try (Statement st = conn.createStatement();
                        ResultSet rs = st.executeQuery(
                                "SELECT TABLE_NAME, COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                                        + " WHERE TABLE_SCHEMA = CURRENT_SCHEMA")) {
                    while (rs.next()) {
                        String t = rs.getString(1);
                        if (t.equalsIgnoreCase("studio_meta")) continue;
                        String tKey = t.toLowerCase(Locale.ROOT);
                        h2Tables.putIfAbsent(tKey, t);
                        h2ColumnsByUpper.computeIfAbsent(tKey, k -> new HashMap<>())
                                .put(rs.getString(2).toUpperCase(Locale.ROOT), rs.getString(2));
                    }
                }

                boolean auto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET REFERENTIAL_INTEGRITY FALSE");
                    for (String h2Table : h2Tables.values()) {
                        st.execute("DELETE FROM " + quoteIdent(h2Table));
                    }

                    int totalRows = 0;
                    for (Map.Entry<String, Map<String, String>> entry : h2ColumnsByUpper.entrySet()) {
                        String tKey = entry.getKey();
                        SqliteLegacyReader.TableData data = legacyTables.get(tKey);
                        if (data == null || data.rows().isEmpty()) continue;
                        String h2Table = h2Tables.get(tKey);
                        Map<String, String> available = entry.getValue();

                        List<String> targetCols = new ArrayList<>();
                        List<Integer> sourceIdx = new ArrayList<>();
                        for (int i = 0; i < data.columns().size(); i++) {
                            String col = data.columns().get(i);
                            String h2Col = available.get(col.toUpperCase(Locale.ROOT));
                            if (h2Col != null) {
                                targetCols.add(h2Col);
                                sourceIdx.add(i);
                            }
                        }
                        if (targetCols.isEmpty()) continue;

                        StringBuilder sql = new StringBuilder("INSERT INTO ").append(quoteIdent(h2Table)).append(" (");
                        for (int i = 0; i < targetCols.size(); i++) {
                            if (i > 0) sql.append(',');
                            sql.append(quoteIdent(targetCols.get(i)));
                        }
                        sql.append(") VALUES (");
                        sql.append("?,".repeat(targetCols.size()));
                        sql.setLength(sql.length() - 1);
                        sql.append(')');

                        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                            int batch = 0;
                            for (Object[] row : data.rows()) {
                                if (row.length < data.columns().size()) {
                                    throw new SQLException("truncated row in legacy table " + data.name());
                                }
                                for (int c = 0; c < sourceIdx.size(); c++) {
                                    ps.setObject(c + 1, row[sourceIdx.get(c)]);
                                }
                                ps.addBatch();
                                if (++batch >= 500) {
                                    ps.executeBatch();
                                    batch = 0;
                                }
                            }
                            if (batch > 0) ps.executeBatch();
                        }
                        totalRows += data.rows().size();
                    }
                    st.execute("SET REFERENTIAL_INTEGRITY TRUE");
                    conn.commit();
                    conn.setAutoCommit(auto);
                    LOG.info("[studio] Migrated legacy SQLite studio.db into temporary H2 (" + totalRows
                            + " rows, WAL frames applied=" + extracted.walFramesApplied() + ")");

                    // Replay version-gated steps from the legacy schema version up to current.
                    Db.setUserVersion(conn, legacyVersion);
                    Db.migrateSchema(conn);
                } catch (Exception e) {
                    try { conn.rollback(); } catch (SQLException ignored) {
                    }
                    try (Statement st = conn.createStatement()) {
                        st.execute("SET REFERENTIAL_INTEGRITY TRUE");
                    } catch (SQLException ignored) {
                    }
                    conn.setAutoCommit(true);
                    throw e;
                }
            }

            try {
                Files.move(tempMv, canonical, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempMv, canonical, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.deleteIfExists(tempTrace);
            LOG.info("[studio] Legacy SQLite migration complete; H2 file at " + canonical
                    + " (original studio.db kept untouched)");
            return true;
        } catch (Throwable e) {
            try { Files.deleteIfExists(tempMv); } catch (Exception ignored) {
            }
            try { Files.deleteIfExists(tempTrace); } catch (Exception ignored) {
            }
            LOG.warning("[studio] Legacy SQLite migration failed; starting a fresh H2 database "
                    + "(original studio.db kept untouched): " + e);
            return false;
        }
    }

    private static Connection openTempH2(Path base) throws SQLException {
        try {
            Class.forName("org.h2.Driver");
        } catch (ClassNotFoundException e) {
            throw new SQLException("H2 driver not found", e);
        }
        String url = Db.h2Url(base);
        return DriverManager.getConnection(url, "sa", "");
    }

    private static String quoteIdent(String s) {
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}
