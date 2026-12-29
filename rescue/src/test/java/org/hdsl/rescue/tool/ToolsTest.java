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
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The general file/search tools against a real workspace.
class ToolsTest {

    @TempDir
    Path workspace;

    private ToolContext ctx() {
        return new DefaultToolContext(workspace, () -> false);
    }

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    /// The host runs as root in a container while the tools act as uid 1000: a
    /// freshly written file would be owned by root and unwritable for the
    /// agent's next Edit. Both file tools therefore report each successful
    /// write (create, overwrite, edit) so the host can hand the file over.
    @Test
    void fileToolsReportEveryWriteToTheHost() throws Exception {
        List<Path> written = new ArrayList<>();
        ToolContext c = new DefaultToolContext(workspace, () -> false, null,
                argv -> argv, env -> { }, written::add);
        new WriteFileTool().execute(args("path", "a.txt", "content", "one"), c);
        new ReadFileTool().execute(args("path", "a.txt"), c);
        new EditFileTool().execute(args("path", "a.txt", "old_string", "one", "new_string", "two"), c);
        new WriteFileTool().execute(args("path", "a.txt", "content", "three"), c);

        assertEquals(3, written.size(), "create, edit, overwrite");
        for (Path p : written) {
            assertEquals(workspace.resolve("a.txt").toAbsolutePath().normalize(),
                    p.toAbsolutePath().normalize());
        }
    }

    @Test
    void writeThenReadRoundTrips() throws Exception {
        new WriteFileTool().execute(args("path", "a/b.txt", "content", "你好世界\n第二行"), ctx());
        assertTrue(Files.exists(workspace.resolve("a/b.txt")));

        String read = new ReadFileTool().execute(args("path", "a/b.txt"), ctx());
        assertTrue(read.contains("你好世界"));
        assertTrue(read.contains("第二行"));
    }

    @Test
    void writeCreatesMissingParents() throws Exception {
        new WriteFileTool().execute(args("path", "x/y/z/deep.txt", "content", "deep"), ctx());
        assertEquals("deep", Files.readString(workspace.resolve("x/y/z/deep.txt")));
    }

    @Test
    void editReplacesAUniqueString() throws Exception {
        Files.writeString(workspace.resolve("code.txt"), "int a = 1;\nint b = 2;\n");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "code.txt"), c);
        String result = new EditFileTool().execute(
                args("path", "code.txt", "old_string", "int b = 2;", "new_string", "int b = 42;"), c);
        assertTrue(result.contains("edited"));
        assertTrue(Files.readString(workspace.resolve("code.txt")).contains("int b = 42;"));
    }

    @Test
    void editRefusesANonUniqueString() throws Exception {
        Files.writeString(workspace.resolve("dup.txt"), "x = 1;\nx = 1;\n");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "dup.txt"), c);
        ToolException e = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "dup.txt", "old_string", "x = 1;",
                        "new_string", "y = 1;"), c));
        assertTrue(e.getMessage().contains("2 times") || e.getMessage().contains("unique"));
    }

    @Test
    void editRefusesAMissingString() throws Exception {
        Files.writeString(workspace.resolve("f.txt"), "hello");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "f.txt"), c);
        assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "f.txt", "old_string", "nothere",
                        "new_string", "x"), c));
    }

    @Test
    void aMissingOldStringExplainsTheNearMiss() throws Exception {
        Files.writeString(workspace.resolve("f.txt"), "line one\nline two\nline three\n");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "f.txt"), c);
        // Read's "2\t" prefix pasted into old_string is the most common mistake.
        ToolException prefixed = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "f.txt",
                        "old_string", "1\tline one\n2\tline two", "new_string", "x"), c));
        assertTrue(prefixed.getMessage().contains("line-number prefixes"), prefixed.getMessage());
        // First line matches somewhere: point at the line and show nearby content.
        ToolException drifted = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "f.txt",
                        "old_string", "line two\nWRONG", "new_string", "x"), c));
        assertTrue(drifted.getMessage().contains("line 2"), drifted.getMessage());
        assertTrue(drifted.getMessage().contains("line three"), drifted.getMessage());
    }

    @Test
    void editRequiresPriorReadAndRejectsExternalChange() throws Exception {
        Files.writeString(workspace.resolve("f.txt"), "one");
        ToolContext c = ctx();
        ToolException missing = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "f.txt", "old_string", "one",
                        "new_string", "two"), c));
        assertTrue(missing.getMessage().contains("not_read"), missing.getMessage());
        assertEquals("one", Files.readString(workspace.resolve("f.txt")));

        new ReadFileTool().execute(args("path", "f.txt"), c);
        // Simulate an external change (undo checkpoint restore, shell command, user edit...).
        Files.writeString(workspace.resolve("f.txt"), "external edit");
        ToolException stale = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "f.txt", "old_string", "external edit",
                        "new_string", "model edit"), c));
        assertTrue(stale.getMessage().contains("stale_file"), stale.getMessage());
        assertEquals("external edit", Files.readString(workspace.resolve("f.txt")));

        new ReadFileTool().execute(args("path", "f.txt"), c);
        String ok = new EditFileTool().execute(args("path", "f.txt", "old_string", "external edit",
                "new_string", "model edit"), c);
        assertTrue(ok.contains("edited"));
        assertEquals("model edit", Files.readString(workspace.resolve("f.txt")));
    }

    @Test
    void writeRequiresPriorReadForExistingFileAndUpdatesState() throws Exception {
        Files.writeString(workspace.resolve("existing.txt"), "old");
        ToolContext c = ctx();
        ToolException missing = assertThrows(ToolException.class, () ->
                new WriteFileTool().execute(args("path", "existing.txt", "content", "new"), c));
        assertTrue(missing.getMessage().contains("not_read"), missing.getMessage());
        assertEquals("old", Files.readString(workspace.resolve("existing.txt")));

        // Creating a new file is exempt; its write updates the stamp so Edit works without a re-read.
        new WriteFileTool().execute(args("path", "fresh.txt", "content", "a"), c);
        new EditFileTool().execute(args("path", "fresh.txt", "old_string", "a", "new_string", "b"), c);
        assertEquals("b", Files.readString(workspace.resolve("fresh.txt")));

        // Existing file: read first, then overwrite is allowed.
        new ReadFileTool().execute(args("path", "existing.txt"), c);
        new WriteFileTool().execute(args("path", "existing.txt", "content", "updated"), c);
        assertEquals("updated", Files.readString(workspace.resolve("existing.txt")));
        // And Edit right after Write is allowed (stamp was refreshed by our own write).
        new EditFileTool().execute(args("path", "existing.txt", "old_string", "updated",
                "new_string", "again"), c);
        assertEquals("again", Files.readString(workspace.resolve("existing.txt")));
    }

    @Test
    void editRejectsIdenticalOldAndNewStrings() throws Exception {
        Files.writeString(workspace.resolve("same.txt"), "x");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "same.txt"), c);
        ToolException e = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "same.txt", "old_string", "x",
                        "new_string", "x"), c));
        assertTrue(e.getMessage().contains("identical"), e.getMessage());
    }

    @Test
    void editAndWriteReturnAUnifiedDiffThatShowsOnlyTheChange() throws Exception {
        StringBuilder before = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            before.append("line ").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("big.txt"), before.toString());
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "big.txt"), c);

        String edited = new EditFileTool().execute(args("path", "big.txt",
                "old_string", "line 15", "new_string", "line 15 changed"), c);
        assertTrue(edited.contains("--- a/big.txt"), edited);
        assertTrue(edited.contains("@@ -12,7 +12,7 @@"), edited);
        assertTrue(edited.contains("\n-line 15\n"), edited);
        assertTrue(edited.contains("\n+line 15 changed\n"), edited);
        // Only the changed region with context — not the whole 30-line file.
        assertFalse(edited.contains("line 1\n"), edited);
        assertFalse(edited.contains("line 30\n"), edited);

        // Overwriting an existing file also yields a diff...
        String overwritten = new WriteFileTool().execute(args("path", "big.txt",
                "content", "only line\n"), c);
        assertTrue(overwritten.contains("wrote "), overwritten);
        assertTrue(overwritten.contains("--- a/big.txt"), overwritten);
        // ...while creating a brand-new file reports "created" without echoing its content.
        String created = new WriteFileTool().execute(args("path", "fresh.txt",
                "content", "one\ntwo\n"), c);
        assertTrue(created.startsWith("created "), created);
        assertFalse(created.contains("--- a/"), created);
        assertFalse(created.contains("+one"), created);
    }

    @Test
    void searchFindsContentAndFileNames() throws Exception {
        Files.writeString(workspace.resolve("Main.java"), "class Main { void panel_status() {} }");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("sub/Other.java"), "class Other {}");

        String byContent = new SearchTool().execute(args("pattern", "panel_status"), ctx());
        assertTrue(byContent.contains("Main.java"));

        String byGlob = new SearchTool().execute(args("glob", "*.java"), ctx());
        assertTrue(byGlob.contains("Main.java"));
        assertTrue(byGlob.contains("Other.java"));
    }

    @Test
    void searchSkipsDependencyDirectories() throws Exception {
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.writeString(workspace.resolve("node_modules/pkg/index.js"), "const x = 1;");
        Files.writeString(workspace.resolve("app.js"), "const y = 1;");

        String result = new SearchTool().execute(args("glob", "*.js"), ctx());
        assertTrue(result.contains("app.js"));
        assertFalse(result.contains("node_modules"));
    }

    /// The JVM may be root while the agent is uid 1000: Grep must not read a
    /// file whose mode bits deny the agent, even when some back door left it
    /// reachable. (When the dropped helper runs, the kernel enforces the same
    /// rule; this keeps the in-process fallback honest.)
    @Test
    void searchSkipsFilesTheAgentUidCannotRead() throws Exception {
        if (!Files.getFileStore(workspace).supportsFileAttributeView("posix")) {
            return;
        }
        Path locked = workspace.resolve("locked.txt");
        Files.writeString(locked, "needle hidden");
        Files.writeString(workspace.resolve("open.txt"), "needle visible");
        Files.setPosixFilePermissions(locked,
                java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        try {
            String grep = new SearchTool().execute(args("pattern", "needle"), ctx());
            assertTrue(grep.contains("open.txt"), grep);
            assertFalse(grep.contains("locked.txt"), grep);
        } finally {
            Files.setPosixFilePermissions(locked,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    @Test
    void runCommandCapturesOutput() throws Exception {
        String result = new RunCommandTool().execute(args("command", "echo rescue-test"), ctx());
        JsonObject o = com.google.gson.JsonParser.parseString(result).getAsJsonObject();
        assertEquals(0, o.get("exitCode").getAsInt());
        assertTrue(o.get("output").getAsString().contains("rescue-test"));
        assertEquals("echo rescue-test", o.get("command").getAsString());
        assertTrue(o.has("cwd"));
        assertTrue(o.has("shell"));
        assertFalse(o.get("truncated").getAsBoolean());
    }

    @Test
    void runCommandReportsExitCode() throws Exception {
        String result = new RunCommandTool().execute(args("command", "exit 3"), ctx());
        JsonObject o = com.google.gson.JsonParser.parseString(result).getAsJsonObject();
        assertEquals(3, o.get("exitCode").getAsInt());
    }

    @Test
    void pathEscapesAreRefused() throws Exception {
        ToolContext ctx = ctx();
        assertThrows(ToolException.class, () ->
                new ReadFileTool().execute(args("path", "../../etc/passwd"), ctx));
        assertThrows(ToolException.class, () ->
                new WriteFileTool().execute(args("path", "/etc/evil", "content", "x"), ctx));
    }

    /// A symlink whose link file lives inside the workspace but whose target is
    /// outside must be refused: the old `&&` combined check accepted it because
    /// the link's own path passed while the real target escaped.
    @Test
    void aSymlinkPointingOutsideTheWorkspaceIsRefused() throws Exception {
        Path outsideDir = Files.createTempDirectory("hdsl-outside");
        try {
            Path outside = Files.writeString(outsideDir.resolve("secret.txt"), "outside");
            Files.createSymbolicLink(workspace.resolve("escape.txt"), outside);
            ToolContext c = ctx();
            ToolException e = assertThrows(ToolException.class, () ->
                    new ReadFileTool().execute(args("path", "escape.txt"), c));
            assertTrue(e.getMessage().contains("escapes the workspace"), e.getMessage());
            assertThrows(ToolException.class, () ->
                    new WriteFileTool().execute(args("path", "escape.txt", "content", "x"), c));
            assertEquals("outside", Files.readString(outside));
        } finally {
            Files.deleteIfExists(workspace.resolve("escape.txt"));
        }
    }

    @Test
    void globFindsFilesByPattern() throws Exception {
        Files.writeString(workspace.resolve("afile.txt"), "x");
        String result = new GlobTool().execute(args("pattern", "*.txt"), ctx());
        assertTrue(result.contains("afile.txt"));
    }

    /// `RecallContext` reads back what a compaction dropped: search by keyword
    /// (case-insensitive) and page through the archive by index. Without a host
    /// archive it must say so instead of inventing history.
    @Test
    void recallContextSearchesAndPagesTheArchive() throws Exception {
        List<org.hdsl.rescue.core.Message> archived = List.of(
                org.hdsl.rescue.core.Message.user("旧问题：面板的 jgit 是否可用"),
                org.hdsl.rescue.core.Message.assistant("旧回答：可用", null),
                org.hdsl.rescue.core.Message.toolResult("c1", "Bash", "jgit 0.7.34 ok", false),
                org.hdsl.rescue.core.Message.user("另一条无关消息"));
        org.hdsl.rescue.core.SessionRuntime rt = new org.hdsl.rescue.core.SessionRuntime();
        rt.setContextArchive((query, from, count) -> {
            String needle = query == null ? null : query.toLowerCase(java.util.Locale.ROOT);
            List<org.hdsl.rescue.core.SessionRuntime.ArchivedMessage> hits = new ArrayList<>();
            int total = 0;
            for (int i = 0; i < archived.size(); i++) {
                var m = archived.get(i);
                boolean match = needle == null
                        || (m.content() != null && m.content().toLowerCase(java.util.Locale.ROOT).contains(needle));
                if (!match) continue;
                if (total >= from && hits.size() < count) {
                    hits.add(new org.hdsl.rescue.core.SessionRuntime.ArchivedMessage(i, m));
                }
                total++;
            }
            return new org.hdsl.rescue.core.SessionRuntime.ArchivePage(archived.size(), total, from, hits);
        });
        ToolContext c = new DefaultToolContext(workspace, () -> false, rt);

        String all = new RuntimeTools.RecallContextTool().execute(new JsonObject(), c);
        assertTrue(all.contains("共 4 条"));
        assertTrue(all.contains("#0 user"));
        assertTrue(all.contains("#2 tool (Bash)"));

        String hit = new RuntimeTools.RecallContextTool().execute(args("query", "JGIT"), c);
        assertTrue(hit.contains("匹配 \"JGIT\" 的 2 条"));
        assertTrue(hit.contains("#0 user"));
        assertTrue(hit.contains("#2 tool (Bash)"));
        assertFalse(hit.contains("#3"));

        String paged = new RuntimeTools.RecallContextTool().execute(args("from", "1", "count", "1"), c);
        assertTrue(paged.contains("#1 assistant"));
        assertFalse(paged.contains("#0 user"));
        assertTrue(paged.contains("from="));

        // Without a registered archive the tool refuses instead of guessing.
        assertThrows(ToolException.class, () ->
                new RuntimeTools.RecallContextTool().execute(new JsonObject(), ctx()));
    }

    @Test
    void recallContextSupportsReverseRoleAndAround() throws Exception {
        List<org.hdsl.rescue.core.Message> archived = List.of(
                org.hdsl.rescue.core.Message.user("早期提到 /tmp/old.txt"),
                org.hdsl.rescue.core.Message.assistant("好的", null),
                org.hdsl.rescue.core.Message.user("改成用 /tmp/middle.txt 那个文件"),
                org.hdsl.rescue.core.Message.assistant("收到", null),
                org.hdsl.rescue.core.Message.user("只看那个文件就行"));
        org.hdsl.rescue.core.SessionRuntime rt = new org.hdsl.rescue.core.SessionRuntime();
        rt.setContextArchive(new org.hdsl.rescue.core.SessionRuntime.ContextArchive() {
            public org.hdsl.rescue.core.SessionRuntime.ArchivePage search(String query, int from, int count) {
                return search(query, from, count, false, null);
            }
            public org.hdsl.rescue.core.SessionRuntime.ArchivePage search(String query, int from, int count,
                                                                          boolean reverse, String role) {
                List<org.hdsl.rescue.core.SessionRuntime.ArchivedMessage> all = new ArrayList<>();
                for (int i = 0; i < archived.size(); i++) {
                    var m = archived.get(i);
                    if (role != null && !m.role().name().equalsIgnoreCase(role)) continue;
                    all.add(new org.hdsl.rescue.core.SessionRuntime.ArchivedMessage(i, m));
                }
                if (reverse) java.util.Collections.reverse(all);
                int total = all.size();
                List<org.hdsl.rescue.core.SessionRuntime.ArchivedMessage> page =
                        all.subList(Math.min(from, total), Math.min(total, from + count));
                return new org.hdsl.rescue.core.SessionRuntime.ArchivePage(archived.size(), total, from, page);
            }
            public List<org.hdsl.rescue.core.SessionRuntime.ArchivedMessage> around(int index, int count) {
                List<org.hdsl.rescue.core.SessionRuntime.ArchivedMessage> out = new ArrayList<>();
                for (int i = Math.max(0, index - 1); i <= Math.min(archived.size() - 1, index + 1); i++) {
                    out.add(new org.hdsl.rescue.core.SessionRuntime.ArchivedMessage(i, archived.get(i)));
                }
                return out;
            }
        });
        ToolContext c = new DefaultToolContext(workspace, () -> false, rt);

        String rev = new RuntimeTools.RecallContextTool().execute(jsonOf("role", "user", "reverse", true, "count", 1), c);
        org.junit.jupiter.api.Assertions.assertTrue(rev.contains("#4 user"), rev);
        org.junit.jupiter.api.Assertions.assertFalse(rev.contains("#0 user"), rev);

        String around = new RuntimeTools.RecallContextTool().execute(jsonOf("around", 2, "count", 3), c);
        org.junit.jupiter.api.Assertions.assertTrue(around.contains("/tmp/middle.txt"), around);
        org.junit.jupiter.api.Assertions.assertTrue(around.contains("收到"), "around 必须包含上下文里的指代对象线索");
    }

    @Test
    void taskListAndWaitForReturnCompactSummariesOnly() throws Exception {
        org.hdsl.rescue.core.SessionRuntime rt = new org.hdsl.rescue.core.SessionRuntime();
        rt.tasks().start("printf 'hello-task'", workspace, 10);
        Thread.sleep(300);
        ToolContext c = new DefaultToolContext(workspace, () -> false, rt);

        String list = new RuntimeTools.TaskListTool().execute(jsonOf("active_only", false), c);
        org.junit.jupiter.api.Assertions.assertFalse(list.contains("agentId"), list);
        org.junit.jupiter.api.Assertions.assertFalse(list.contains("startedAt"), list);
        org.junit.jupiter.api.Assertions.assertTrue(list.contains("tasks"), list);

        String taskId = rt.tasks().all().get(0).id;
        String waited = new RuntimeTools.WaitForTool().execute(jsonOf("task_id", taskId, "timeout", 5), c);
        org.junit.jupiter.api.Assertions.assertTrue(waited.contains(taskId), waited);
        org.junit.jupiter.api.Assertions.assertFalse(waited.contains("kind\":\"agent"), "WaitFor 不得附带无关历史任务");
    }

    @Test
    void taskOutputIncludesLiveSubagentPhaseAndProgress() throws Exception {
        org.hdsl.rescue.core.SessionRuntime rt = new org.hdsl.rescue.core.SessionRuntime();
        rt.tasks().startAgent("inspect code", "sub-test", "explore", null, true, () -> {});
        rt.setSubagentProgress(id -> {
            JsonObject p = new JsonObject();
            p.addProperty("phase", "tool");
            p.addProperty("detail", "正在执行工具 Read");
            p.addProperty("idleMs", 42);
            return p;
        });
        ToolContext c = new DefaultToolContext(workspace, () -> false, rt);
        String out = new RuntimeTools.TaskOutputTool().execute(jsonOf("task_id", rt.tasks().all().get(0).id), c);
        org.junit.jupiter.api.Assertions.assertFalse(rt.tasks().find(rt.tasks().all().get(0).id).reportedToModel,
                "a running task must not be marked reported");
        org.junit.jupiter.api.Assertions.assertTrue(out.contains("\"phase\":\"tool\""), out);
        org.junit.jupiter.api.Assertions.assertTrue(out.contains("正在执行工具 Read"), out);
        org.junit.jupiter.api.Assertions.assertTrue(out.contains("elapsedMs"), out);
    }

    private static JsonObject jsonOf(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            Object v = kv[i + 1];
            String k = (String) kv[i];
            if (v instanceof Boolean b) o.addProperty(k, b);
            else if (v instanceof Number n) o.addProperty(k, n);
            else o.addProperty(k, (String) v);
        }
        return o;
    }

}
