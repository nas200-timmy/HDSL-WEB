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
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/// Lists the Pi sessions that live under one instance's home.
///
/// Pi stores sessions as JSONL under `~/.pi/agent/sessions/--<cwd>--/<file>.jsonl`.
/// The first line is a header (id, cwd, timestamp); later lines are a tree of
/// entries, where a `session_info` entry carries the display name and the first
/// user message is the fallback label. The RPC process owns the *active*
/// session; this class only reads the directory so the browser can offer the
/// same history the TUI sees.
@NotNullByDefault
public final class PiSessionStore {

    /// One row for the session list.
    ///
    /// @param path      absolute `.jsonl` path, handed back to `switch_session`
    /// @param id        the session UUID from the header
    /// @param name      the display name, or a snippet of the first prompt
    /// @param cwd       the working directory the session was started in
    /// @param updatedAt file mtime in epoch milliseconds, for sorting
    public record Session(String path, String id, String name, String cwd, long updatedAt) {
    }

    private static final String SESSIONS = "sessions";
    private static final int MAX_SESSIONS = 200;
    private static final int MAX_LINES = 400;
    private static final int SNIPPET = 80;

    private PiSessionStore() {
    }

    /// The session directory for an instance home.
    public static Path directory(Path home) {
        return home.resolve(".pi").resolve("agent").resolve(SESSIONS);
    }

    /// Lists the newest sessions, newest first.
    ///
    /// @param home the instance home
    /// @return the rows, never `null`
    public static List<Session> list(Path home) {
        Path root = directory(home);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 2)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .forEach(files::add);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        files.sort(Comparator.comparingLong(PiSessionStore::modified).reversed());
        List<Session> sessions = new ArrayList<>();
        for (Path file : files) {
            if (sessions.size() >= MAX_SESSIONS) {
                break;
            }
            Session session = read(file);
            if (session != null) {
                sessions.add(session);
            }
        }
        return sessions;
    }

    /// Whether a path handed back by the browser is a session file of this home.
    ///
    /// @param home the instance home
    /// @param file the claimed path
    /// @return whether it resolves inside the session directory
    public static boolean owns(Path home, String file) {
        try {
            Path root = directory(home).toRealPath();
            Path target = Path.of(file).toRealPath();
            return target.startsWith(root) && target.getFileName().toString().endsWith(".jsonl");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static long modified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static @Nullable Session read(Path file) {
        String id = "";
        String cwd = "";
        String name = "";
        String firstPrompt = "";
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int lines = 0;
            while ((line = reader.readLine()) != null && lines++ < MAX_LINES) {
                if (line.isBlank()) {
                    continue;
                }
                JsonObject entry;
                try {
                    JsonElement parsed = JsonParser.parseString(line);
                    if (!parsed.isJsonObject()) {
                        continue;
                    }
                    entry = parsed.getAsJsonObject();
                } catch (RuntimeException e) {
                    continue;
                }
                String type = string(entry, "type");
                if ("session".equals(type)) {
                    id = string(entry, "id");
                    cwd = string(entry, "cwd");
                } else if ("session_info".equals(type)) {
                    name = string(entry, "name");
                } else if ("message".equals(type) && firstPrompt.isEmpty()) {
                    String snippet = userSnippet(entry);
                    if (!snippet.isEmpty()) {
                        firstPrompt = snippet;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        String label = !name.isBlank() ? name : !firstPrompt.isBlank() ? firstPrompt
                : file.getFileName().toString().replaceFirst("\\.jsonl$", "");
        return new Session(file.toAbsolutePath().toString(), id, label, cwd, modified(file));
    }

    private static String userSnippet(JsonObject entry) {
        JsonElement message = entry.get("message");
        if (message == null || !message.isJsonObject()) {
            return "";
        }
        JsonObject object = message.getAsJsonObject();
        if (!"user".equals(string(object, "role"))) {
            return "";
        }
        JsonElement content = object.get("content");
        String text = "";
        if (content != null && content.isJsonPrimitive()) {
            text = content.getAsString();
        } else if (content != null && content.isJsonArray()) {
            JsonArray blocks = content.getAsJsonArray();
            for (JsonElement block : blocks) {
                if (block.isJsonObject()
                        && "text".equals(string(block.getAsJsonObject(), "type"))) {
                    text = string(block.getAsJsonObject(), "text");
                    break;
                }
            }
        }
        text = text.replaceAll("\\s+", " ").strip();
        return text.length() <= SNIPPET ? text : text.substring(0, SNIPPET) + "…";
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }
}
