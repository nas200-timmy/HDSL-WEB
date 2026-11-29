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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PiSessionStoreTest {

    private static Path session(Path home, String project, String name, String content) throws IOException {
        Path directory = PiSessionStore.directory(home).resolve(project);
        Files.createDirectories(directory);
        Path file = directory.resolve(name + ".jsonl");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void readsTheNameAndTheFirstPrompt(@TempDir Path home) throws IOException {
        Path named = session(home, "--work--", "a", """
                {"type":"session","version":3,"id":"id-a","timestamp":"2026-01-01T00:00:00Z","cwd":"/work"}
                {"type":"message","id":"1","parentId":null,"timestamp":"2026-01-01T00:00:01Z","message":{"role":"user","content":"first question","timestamp":1}}
                {"type":"session_info","id":"2","parentId":"1","timestamp":"2026-01-01T00:00:02Z","name":"Named session"}
                """);
        session(home, "--work--", "b", """
                {"type":"session","version":3,"id":"id-b","timestamp":"2026-01-01T00:00:00Z","cwd":"/work"}
                {"type":"message","id":"1","parentId":null,"timestamp":"2026-01-01T00:00:01Z","message":{"role":"user","content":"fallback label","timestamp":1}}
                """);

        List<PiSessionStore.Session> sessions = PiSessionStore.list(home);
        assertEquals(2, sessions.size());
        PiSessionStore.Session first = sessions.stream()
                .filter(session -> session.id().equals("id-a")).findFirst().orElseThrow();
        assertEquals("Named session", first.name());
        assertEquals("/work", first.cwd());
        assertTrue(PiSessionStore.owns(home, named.toString()));

        PiSessionStore.Session second = sessions.stream()
                .filter(session -> session.id().equals("id-b")).findFirst().orElseThrow();
        assertEquals("fallback label", second.name());
    }

    @Test
    void refusesFilesOutsideTheSessionDirectory(@TempDir Path home) throws IOException {
        Path outside = home.resolve("outside.jsonl");
        Files.writeString(outside, "{}", StandardCharsets.UTF_8);
        assertFalse(PiSessionStore.owns(home, outside.toString()));
        assertFalse(PiSessionStore.owns(home, home.resolve("no-such.jsonl").toString()));
    }

    @Test
    void anEmptyHomeHasNoSessions(@TempDir Path home) {
        assertTrue(PiSessionStore.list(home).isEmpty());
    }
}
