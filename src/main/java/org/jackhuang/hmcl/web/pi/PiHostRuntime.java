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
package org.jackhuang.hmcl.web.pi;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/// Unpacks the bundled pi-desktop Agent Host (`/pi-web/host/` in the jar) into
/// the data directory and materialises a per-instance launch directory whose
/// `node_modules` points at the Pi SDK already installed for that release.
///
/// Keeping `@earendil-works/*` on the release's own `node_modules` means the
/// panel jar carries only ~2 MB of host code instead of a second 200 MB SDK.
@NotNullByDefault
final class PiHostRuntime {

    private static final String RESOURCE_ROOT = "/pi-web/host/";
    private static final String[] BUNDLED_FILES = {
            "manifest.json",
            "pi-host.mjs",
            "plugin-worker.mjs",
            "managed-process-worker.mjs",
            "mcp-stdio-launcher.mjs",
            "mcp-runtime-fixture.mjs",
    };

    private PiHostRuntime() {
    }

    static Path materialize(Path dataDir, Path home, Path packageDir) throws IOException {
        JsonObject manifest = readManifest();
        JsonArray files = manifest.getAsJsonArray("files");
        String revision = manifest.has("revision") && manifest.get("revision").isJsonPrimitive()
                ? manifest.get("revision").getAsString()
                : Integer.toHexString(files.toString().hashCode());

        Path shared = dataDir.resolve("brands").resolve("pi-web").resolve("host").resolve(safe(revision));
        if (!Files.isRegularFile(shared.resolve(".complete"))) {
            unpack(shared, files);
        }

        Path launchDir = home.resolve(".hdsl-pi").resolve("host");
        Privileges.prepareAgentDirectory(home.resolve(".hdsl-pi"), Privileges.AGENT_SHARED_DIRECTORY);
        Privileges.prepareAgentDirectory(launchDir, Privileges.AGENT_SHARED_DIRECTORY);
        // Copy (not symlink) the .mjs files: Node resolves realpath() on the entry
        // and its chunks, and would otherwise look for node_modules next to the
        // shared cache instead of the instance's linked node_modules.
        Path revisionFile = launchDir.resolve(".revision");
        String existingRevision = Files.isRegularFile(revisionFile)
                ? Files.readString(revisionFile, StandardCharsets.UTF_8).trim() : "";
        if (!revision.equals(existingRevision) || !Files.isRegularFile(launchDir.resolve("pi-host.mjs"))) {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                if (!name.endsWith(".mjs")) {
                    continue;
                }
                Path dest = launchDir.resolve(name);
                Files.deleteIfExists(dest);
                Files.copy(shared.resolve(name), dest);
                Privileges.handToAgent(dest, Privileges.AGENT_SHARED_FILE);
            }
            Files.writeString(revisionFile, revision + "\n", StandardCharsets.UTF_8);
            Privileges.handToAgent(revisionFile, Privileges.AGENT_SHARED_FILE);
        }
        Path modules = launchDir.resolve("node_modules");
        Path releaseModules = packageDir.resolve("node_modules");
        if (!Files.isDirectory(modules)) {
            linkDirectory(releaseModules, modules);
        }
        Path entry = launchDir.resolve("pi-host.mjs");
        if (!Files.isRegularFile(entry)) {
            throw new IOException("Pi Agent Host entry is missing at " + entry);
        }
        return entry;
    }

    private static JsonObject readManifest() throws IOException {
        try (InputStream in = PiHostRuntime.class.getResourceAsStream(RESOURCE_ROOT + "manifest.json")) {
            if (in == null) {
                throw new IOException("this panel jar does not bundle the Pi Agent Host (/pi-web/host)");
            }
            JsonElement parsed = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject() || !parsed.getAsJsonObject().has("files")) {
                throw new IOException("invalid Pi Agent Host manifest");
            }
            return parsed.getAsJsonObject();
        }
    }

    private static void unpack(Path target, JsonArray files) throws IOException {
        Path staging = target.resolveSibling(target.getFileName() + ".tmp-" + ProcessHandle.current().pid());
        try {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                try (InputStream in = PiHostRuntime.class.getResourceAsStream(RESOURCE_ROOT + name)) {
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

    private static String safe(String name) throws IOException {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new IOException("unsafe Pi host file name: " + name);
        }
        return name;
    }

    private static void linkDirectory(Path source, Path target) throws IOException {
        try {
            Files.createSymbolicLink(target, source);
            return;
        } catch (IOException | UnsupportedOperationException symlinkFailed) {
            if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
                try {
                    Process mklink = new ProcessBuilder("cmd", "/c", "mklink", "/J",
                            target.toString(), source.toString())
                            .redirectErrorStream(true)
                            .start();
                    if (mklink.waitFor(10, TimeUnit.SECONDS) && mklink.exitValue() == 0
                            && Files.isDirectory(target)) {
                        return;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // Fall through to the copy below.
                }
            }
            Logger.LOG.info("Pi host: linking node_modules failed, copying SDK modules into " + target);
            copyTree(source, target);
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (var walk = Files.walk(source)) {
            for (Path item : walk.toList()) {
                Path dest = target.resolve(source.relativize(item).toString());
                if (Files.isDirectory(item)) {
                    Files.createDirectories(dest);
                } else if (Files.isRegularFile(item)) {
                    Files.createDirectories(dest.getParent());
                    Files.copy(item, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path item : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (Files.isSymbolicLink(item)) {
                    Files.deleteIfExists(item);
                } else {
                    Files.deleteIfExists(item);
                }
            }
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
