/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Map;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Keeps MiniMax OAuth credentials readable after container rebuilds or data-directory moves.
///
/// Upstream `oauth-core` stores tokens in `<dataDir>/auth/<env>/<region>/mcode-public/auth.json`
/// with one entry in `records` whose key is:
///
///   `com.minimax.mcode.oauth.<env>.<region>` + `\0` + base64url(SHA-256(`<dataDir>/auth` + `\0mcode-public`))
///
/// Because the record key hashes the **absolute** `authHome` path, moving the data directory,
/// remounting a container volume at a different path, or moving an instance home leaves a valid
/// `auth.json` whose record key no longer matches — `getStatus()` then reports `error`, which the
/// app-server projects as `reauthentication_required` (looks exactly like a lost login).
///
/// Before launching app-server we re-point a single orphaned record key to the current path's
/// key (never touching token values), write atomically with 0600 and the original uid/gid, and
/// let the caller hand the `auth` subtree to the child's uid. Already-matching stores and
/// multi-record stores with no matching key are left untouched rather than guessing.
@NotNullByDefault
public final class MiniMaxAuthPersistence {

    private static final String CLIENT_ID = "mcode-public";

    private MiniMaxAuthPersistence() {
    }

    /// Scans `<dataDir>/auth/<env>/<region>/mcode-public/auth.json` and returns how many
    /// credential files had their record key migrated. Never throws on an individual store.
    public static int prepare(Path dataDir) {
        Path authRoot = dataDir.resolve("auth");
        if (!Files.isDirectory(authRoot)) {
            return 0;
        }
        int migrated = 0;
        try (var envDirs = Files.list(authRoot)) {
            for (Path envDir : envDirs.filter(Files::isDirectory).sorted().toList()) {
                String envName = envDir.getFileName().toString();
                try (var regionDirs = Files.list(envDir)) {
                    for (Path regionDir : regionDirs.filter(Files::isDirectory).sorted().toList()) {
                        String folderRegion = regionDir.getFileName().toString();
                        Path nsDir = regionDir.resolve(CLIENT_ID);
                        Path credFile = nsDir.resolve("auth.json");
                        if (!Files.isRegularFile(credFile, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        try {
                            String regionForService = readStateRegion(nsDir.resolve("auth-state.json"), folderRegion);
                            if (migrateCredentialKey(dataDir, envName, regionForService, credFile)) {
                                migrated++;
                            }
                        } catch (Exception e) {
                            LOG.warning("Could not reconcile MiniMax auth key at " + credFile
                                    + ": " + e.getMessage());
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOG.warning("Could not scan MiniMax auth store under " + authRoot + ": " + e.getMessage());
        }
        return migrated;
    }

    private static String readStateRegion(Path stateFile, String fallback) {
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return fallback;
        }
        try {
            JsonElement el = JsonParser.parseString(Files.readString(stateFile, StandardCharsets.UTF_8));
            if (el.isJsonObject()) {
                JsonElement r = el.getAsJsonObject().get("region");
                if (r != null && r.isJsonPrimitive()) {
                    String v = r.getAsString();
                    if (!v.isBlank()) return v;
                }
            }
        } catch (Exception ignored) {
            // Fall back to directory name.
        }
        return fallback;
    }

    private static boolean migrateCredentialKey(Path dataDir, String buildEnv, String region, Path credFile)
            throws Exception {
        String raw = Files.readString(credFile, StandardCharsets.UTF_8);
        JsonObject payload = JsonParser.parseString(raw).getAsJsonObject();
        JsonElement recordsEl = payload.get("records");
        if (recordsEl == null || !recordsEl.isJsonObject()) {
            return false;
        }
        JsonObject records = recordsEl.getAsJsonObject();
        String expectedKey = expectedRecordKey(dataDir, buildEnv, region);
        if (records.has(expectedKey) || records.entrySet().size() != 1) {
            return false;
        }
        Map.Entry<String, JsonElement> only = records.entrySet().iterator().next();
        if (only.getKey().equals(expectedKey)) {
            return false;
        }
        JsonObject newRecords = new JsonObject();
        newRecords.add(expectedKey, only.getValue());
        JsonObject newPayload = new JsonObject();
        newPayload.addProperty("schemaVersion", 1);
        newPayload.add("records", newRecords);
        writePrivateAtomicPreservingOwner(credFile, newPayload.toString());
        LOG.info("Migrated MiniMax OAuth credential record key for relocated data path ("
                + credFile.getParent() + ")");
        return true;
    }

    static String expectedRecordKey(Path dataDir, String buildEnv, String region) {
        String authHome = dataDir.resolve("auth").toAbsolutePath().normalize().toString();
        String accountHash = sha256Base64Url(authHome + "\u0000" + CLIENT_ID);
        return "com.minimax.mcode.oauth." + buildEnv + "." + region + "\u0000" + accountHash;
    }

    private static String sha256Base64Url(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void writePrivateAtomicPreservingOwner(Path target, String content) throws IOException {
        @Nullable Integer uid = null;
        @Nullable Integer gid = null;
        try {
            Object u = Files.getAttribute(target, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            Object g = Files.getAttribute(target, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            if (u instanceof Number n) uid = n.intValue();
            if (g instanceof Number n) gid = n.intValue();
        } catch (RuntimeException | IOException ignored) {
            // Non-POSIX filesystem (e.g. Windows) — skip uid/gid restore.
        }

        Path parent = target.getParent();
        Path tmp = parent.resolve(target.getFileName() + ".hdsl-" + System.nanoTime() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
                if (uid != null) {
                    Files.setAttribute(tmp, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS);
                }
                if (gid != null) {
                    Files.setAttribute(tmp, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS);
                }
            } catch (RuntimeException | IOException ignored) {
                // Non-POSIX filesystem — continue with default permissions.
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
