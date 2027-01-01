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
package org.jackhuang.hmcl.web.codex;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;

/// Unpacks the bundled Codex Web 工作台 host (`/codex-web/host/` in the jar —
/// the vendored, patched codex-webui-lite build: one esbuild server bundle
/// plus the Vite `dist/`) into the data directory and materialises a
/// per-instance launch directory.
///
/// The host is fully self-contained (the server bundle only uses `node:*`
/// builtins; `sharp`/`vite` stay lazy and unbundled), so materialisation is a
/// plain file copy — no `node_modules`, no npm at launch time. The layout
/// mirrors the upstream build: `server/codex-web-host.mjs` beside `dist/`,
/// because the server resolves its web root as `../dist` from its own file.
///
/// Security contract, same as the Pi host materialisation: never write through
/// a symlink (`requireNotSymlink`), stage-then-atomic-move for the shared
/// unpack, and a temp-file-plus-atomic-rename `.revision` so an agent-planted
/// link is replaced as a directory entry instead of being followed.
@NotNullByDefault
public final class CodexWebRuntime {

    private static final String RESOURCE_ROOT = "/codex-web/host/";
    private static final String ENTRY = "server/codex-web-host.mjs";

    private CodexWebRuntime() {
    }

    /// Materialises the host for one instance and returns the entry script.
    ///
    /// @param dataDir the panel data directory (shared unpack cache)
    /// @param home    the instance home (the launch directory's parent)
    public static Path materialize(Path dataDir, Path home) throws IOException {
        JsonObject manifest = readManifest();
        JsonArray files = manifest.getAsJsonArray("files");
        String revision = manifest.has("revision") && manifest.get("revision").isJsonPrimitive()
                ? manifest.get("revision").getAsString()
                : Integer.toHexString(files.toString().hashCode());

        Path shared = dataDir.resolve("brands").resolve("codex").resolve("web-host").resolve(safe(revision));
        if (!Files.isRegularFile(shared.resolve(".complete"))) {
            unpack(shared, files);
        }

        Path launchDir = home.resolve(".hdsl-codex").resolve("web-host");
        requireNotSymlink(home.resolve(".hdsl-codex"));
        requireNotSymlink(launchDir);
        Privileges.prepareAgentDirectory(home.resolve(".hdsl-codex"), Privileges.AGENT_SHARED_DIRECTORY);
        Privileges.prepareAgentDirectory(launchDir, Privileges.AGENT_SHARED_DIRECTORY);

        Path revisionFile = launchDir.resolve(".revision");
        String existingRevision = Files.isRegularFile(revisionFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(revisionFile, StandardCharsets.UTF_8).trim() : "";
        if (!revision.equals(existingRevision)
                || !Files.isRegularFile(launchDir.resolve(ENTRY), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                Path dest = launchDir.resolve(name);
                // dist/assets/… 的每一级父目录都不能是软链：只查立即父目录会
                // 漏掉「dist 本身是软链」的穿越。
                for (Path dir = dest.getParent(); dir != null && !dir.equals(launchDir); dir = dir.getParent()) {
                    requireNotSymlink(dir);
                }
                Files.createDirectories(dest.getParent());
                Files.deleteIfExists(dest);
                Files.copy(shared.resolve(name), dest);
                Privileges.handToAgent(dest, Privileges.AGENT_SHARED_FILE);
            }
            writeRevisionAtomic(revisionFile, revision + "\n");
        }

        Path entry = launchDir.resolve(ENTRY);
        if (!Files.isRegularFile(entry)) {
            throw new IOException("Codex Web host entry is missing at " + entry);
        }
        return entry;
    }

    private static void requireNotSymlink(Path path) throws IOException {
        if (path != null && Files.isSymbolicLink(path)) {
            throw new IOException("refusing to materialize the Codex Web host through symbolic link: " + path);
        }
    }

    /// Writes via a fresh temp file + atomic rename so an agent-planted
    /// `.revision` symlink is replaced as a directory entry and never followed.
    private static void writeRevisionAtomic(Path revisionFile, String content) throws IOException {
        Path tmp = Files.createTempFile(revisionFile.getParent(), ".revision-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Privileges.handToAgent(tmp, Privileges.AGENT_SHARED_FILE);
            try {
                Files.move(tmp, revisionFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, revisionFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static JsonObject readManifest() throws IOException {
        try (InputStream in = CodexWebRuntime.class.getResourceAsStream(RESOURCE_ROOT + "manifest.json")) {
            if (in == null) {
                throw new IOException("this panel jar does not bundle the Codex Web host (/codex-web/host); "
                        + "build brands/codex-webui first (npm ci && npm run build:host)");
            }
            JsonElement parsed = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject() || !parsed.getAsJsonObject().has("files")) {
                throw new IOException("invalid Codex Web host manifest");
            }
            return parsed.getAsJsonObject();
        }
    }

    private static void unpack(Path target, JsonArray files) throws IOException {
        Path staging = target.resolveSibling(target.getFileName() + ".tmp-" + ProcessHandle.current().pid());
        try {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                try (InputStream in = CodexWebRuntime.class.getResourceAsStream(RESOURCE_ROOT + name)) {
                    if (in == null) {
                        throw new IOException("missing jar resource " + RESOURCE_ROOT + name);
                    }
                    Path dest = staging.resolve(name);
                    Files.createDirectories(dest.getParent());
                    Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.writeString(staging.resolve(".complete"), "ok\n", StandardCharsets.UTF_8);
            Files.createDirectories(target.getParent());
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicOrNonEmpty) {
                if (!Files.isRegularFile(target.resolve(".complete"))) {
                    deleteTree(target);
                    try {
                        Files.move(staging, target);
                    } catch (IOException moveFailed) {
                        if (!Files.isRegularFile(target.resolve(".complete"))) {
                            throw moveFailed;
                        }
                    }
                }
            }
        } finally {
            deleteTree(staging);
        }
    }

    /// Manifest entries are relative paths (`dist/assets/app.js`); reject
    /// anything that could escape the target directory.
    private static String safe(String name) throws IOException {
        if (name.isBlank() || name.contains("\\") || name.startsWith("/")
                || name.contains("../") || name.contains("/..") || name.equals("..")) {
            throw new IOException("unsafe Codex Web host file name: " + name);
        }
        return name;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path item : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }
}
