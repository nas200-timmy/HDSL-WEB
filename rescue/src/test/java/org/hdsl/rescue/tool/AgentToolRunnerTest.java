/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The dropped file-tool helper: one JSON request in, one JSON response out.
///
/// The panel spawns `AgentToolRunner` through setpriv so the JVM is already
/// uid 1000; these tests call [#AgentToolRunner.handle] in-process, which
/// exercises the same request/response and file-state hand-over code.
class AgentToolRunnerTest {

    @TempDir
    Path workspace;

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    private static JsonObject request(String workspace, String tool, JsonObject args, JsonObject fileStates) {
        JsonObject req = new JsonObject();
        req.addProperty("workspace", workspace);
        req.addProperty("tool", tool);
        if (args != null) {
            req.add("args", args);
        }
        if (fileStates != null) {
            req.add("fileStates", fileStates);
        }
        return req;
    }

    private static JsonObject run(JsonObject request) {
        return JsonParser.parseString(AgentToolRunner.handle(request.toString())).getAsJsonObject();
    }

    @Test
    void writeReadAndEditHandOverFileStatesAcrossCalls() throws Exception {
        JsonObject written = run(request(workspace.toString(), "Write",
                args("path", "docs/a.txt", "content", "hello\nworld\n"), null));
        assertTrue(written.get("ok").getAsBoolean(), written.toString());
        assertEquals("hello\nworld\n", Files.readString(workspace.resolve("docs/a.txt")));
        assertTrue(written.getAsJsonObject("fileStates")
                .has(workspace.resolve("docs/a.txt").toAbsolutePath().normalize().toString()),
                "the write records the new fingerprint for the next call");

        JsonObject read = run(request(workspace.toString(), "Read",
                args("path", "docs/a.txt"), null));
        assertTrue(read.get("ok").getAsBoolean(), read.toString());
        assertTrue(read.get("output").getAsString().contains("hello"));
        JsonObject states = read.getAsJsonObject("fileStates");
        String key = workspace.resolve("docs/a.txt").toAbsolutePath().normalize().toString();
        assertTrue(states.has(key));
        assertEquals(Files.size(workspace.resolve("docs/a.txt")), states.getAsJsonObject(key).get("size").getAsLong());

        // The edit is rejected without the session's fingerprint...
        JsonObject stale = run(request(workspace.toString(), "Edit",
                args("path", "docs/a.txt", "old_string", "hello", "new_string", "bye"), null));
        assertFalse(stale.get("ok").getAsBoolean());
        assertTrue(stale.get("error").getAsString().contains("stale_file"), stale.toString());

        // ...and succeeds when the parent passes the state the helper returned.
        JsonObject edited = run(request(workspace.toString(), "Edit",
                args("path", "docs/a.txt", "old_string", "hello", "new_string", "bye"), states));
        assertTrue(edited.get("ok").getAsBoolean(), edited.toString());
        assertEquals("bye\nworld\n", Files.readString(workspace.resolve("docs/a.txt")));
        assertNotNull(edited.getAsJsonObject("fileStates").get(key));
    }

    @Test
    void grepAndGlobRunThroughTheHelper() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/One.java"), "class One { String needle = \"x\"; }\n");
        Files.writeString(workspace.resolve("src/Two.txt"), "other\n");

        JsonObject grep = run(request(workspace.toString(), "Grep",
                args("pattern", "needle", "glob", "*.java"), null));
        assertTrue(grep.get("ok").getAsBoolean(), grep.toString());
        assertTrue(grep.get("output").getAsString().contains("src/One.java:1:"), grep.toString());

        JsonObject glob = run(request(workspace.toString(), "Glob",
                args("pattern", "**/*.txt"), null));
        assertTrue(glob.get("ok").getAsBoolean(), glob.toString());
        assertTrue(glob.get("output").getAsString().contains("src/Two.txt"), glob.toString());
    }

    @Test
    void pathsOutsideTheWorkspaceAndUnknownToolsAreRefused() {
        JsonObject escaped = run(request(workspace.toString(), "Read",
                args("path", "/etc/hostname"), null));
        assertFalse(escaped.get("ok").getAsBoolean());

        JsonObject unknown = run(request(workspace.toString(), "Bash",
                args("command", "id"), null));
        assertFalse(unknown.get("ok").getAsBoolean());
        assertTrue(unknown.get("error").getAsString().contains("unsupported tool"), unknown.toString());
    }

    @Test
    void malformedRequestsAnswerWithAnErrorInsteadOfCrashing() {
        JsonObject broken = JsonParser.parseString(AgentToolRunner.handle("not json")).getAsJsonObject();
        assertFalse(broken.get("ok").getAsBoolean());
        assertNotNull(broken.get("error"));

        JsonObject missing = JsonParser.parseString(AgentToolRunner.handle("{}")).getAsJsonObject();
        assertFalse(missing.get("ok").getAsBoolean());
    }

    /// The real entry point the panel spawns: the request goes in on stdin and
    /// exactly one JSON object comes out on stdout.
    @Test
    void mainReadsARequestFromStdinAndPrintsOneJsonResponse() throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add("org.hdsl.rescue.tool.AgentToolRunner");
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        JsonObject req = request(workspace.toString(), "Write",
                args("path", "cli.txt", "content", "from stdin"), null);
        p.getOutputStream().write(req.toString().getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), "stderr: " + err);
        JsonObject response = JsonParser.parseString(out).getAsJsonObject();
        assertTrue(response.get("ok").getAsBoolean(), out);
        assertEquals("from stdin", Files.readString(workspace.resolve("cli.txt")));
    }
}
