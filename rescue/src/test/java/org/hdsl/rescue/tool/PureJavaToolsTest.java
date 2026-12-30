/*
 * HDSL Rescue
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
/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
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

import static org.junit.jupiter.api.Assertions.*;

class PureJavaToolsTest {

    @TempDir
    Path workspace;

    private ToolContext ctx() {
        return new DefaultToolContext(workspace, () -> false, null);
    }

    private static JsonObject args(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            String k = (String) kv[i];
            Object v = kv[i + 1];
            if (v instanceof Boolean b) o.addProperty(k, b);
            else if (v instanceof Integer n) o.addProperty(k, n);
            else o.addProperty(k, (String) v);
        }
        return o;
    }

    @Test
    void jsonEditGetsSetsAndRemovesWithBackup() throws Exception {
        Path f = workspace.resolve("config.json");
        Files.writeString(f, "{\"server\":{\"port\":8080,\"host\":\"0.0.0.0\"},\"items\":[{\"name\":\"a\"}]}");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "config.json"), c);

        String got = new JsonEditTool().execute(args("path", "config.json", "key", "server.port"), c);
        assertTrue(got.contains("8080"), got);

        new JsonEditTool().execute(args("path", "config.json", "action", "set", "key", "server.port", "value", "3080"), c);
        new JsonEditTool().execute(args("path", "config.json", "action", "set", "key", "server.host",
                "value", "127.0.0.1", "valueRaw", true), c);
        new JsonEditTool().execute(args("path", "config.json", "action", "remove", "key", "items[0].name"), c);
        String text = Files.readString(f);
        assertTrue(text.contains("\"port\": 3080"), text);
        assertTrue(text.contains("127.0.0.1"), text);
        assertFalse(text.contains("\"name\": \"a\""), text);

        // 未 Read 的文件拒绝修改
        assertThrows(ToolException.class, () -> new JsonEditTool().execute(
                args("path", "other.json", "action", "set", "key", "x", "value", "1"), c));
    }

    @Test
    void archiveTarGzAndZipRoundTripAndZipSlipIsBlocked() throws Exception {
        Files.writeString(workspace.resolve("a.txt"), "hello-a");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("sub/b.txt"), "hello-b");
        ToolContext c = ctx();

        for (String name : new String[]{"pack.tar.gz", "pack.zip"}) {
            new ArchiveTool().execute(args("action", "create", "archive", name, "sources", "a.txt,sub"), c);
            String listed = new ArchiveTool().execute(args("action", "list", "archive", name), c);
            assertTrue(listed.contains("a.txt") && listed.contains("sub/b.txt"), listed);
            String outDir = name + "-out";
            new ArchiveTool().execute(args("action", "extract", "archive", name, "dest", outDir), c);
            assertEquals("hello-a", Files.readString(workspace.resolve(outDir + "/a.txt")));
            assertEquals("hello-b", Files.readString(workspace.resolve(outDir + "/sub/b.txt")));
        }

        // 手工构造 Zip Slip 条目（../evil.txt）必须被拒绝且目录外不落文件
        Path evilZip = workspace.resolve("evil.zip");
        try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(evilZip))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("../evil.txt"));
            zos.write("bad".getBytes());
            zos.closeEntry();
        }
        assertThrows(ToolException.class, () -> new ArchiveTool().execute(
                args("action", "extract", "archive", "evil.zip", "dest", "safe"), c));
        assertFalse(Files.exists(workspace.resolveSibling("evil.txt")));
    }

    @Test
    void patchAppliesHunksAndRejectsMismatchAtomically() throws Exception {
        Path f = workspace.resolve("code.txt");
        Files.writeString(f, "one\ntwo\nthree\nfour\nfive\n");
        ToolContext c = ctx();
        new ReadFileTool().execute(args("path", "code.txt"), c);

        String diff = "@@ -2,3 +2,3 @@\n two\n-three\n+THREE\n four\n";
        new PatchTool().execute(args("path", "code.txt", "patch", diff), c);
        assertEquals("one\ntwo\nTHREE\nfour\nfive\n", Files.readString(f));

        // 不匹配的补丁不能改动文件内容
        String bad = "@@ -2,2 +2,2 @@\n two\n-WRONG\n+NEW\n";
        assertThrows(ToolException.class, () -> new PatchTool().execute(
                args("path", "code.txt", "patch", bad), c));
        assertEquals("one\ntwo\nTHREE\nfour\nfive\n", Files.readString(f));
    }

    @Test
    void copyDirBacksUpAndRefusesNestedDest() throws Exception {
        Files.createDirectories(workspace.resolve("cfg/nested"));
        Files.writeString(workspace.resolve("cfg/a.txt"), "cfg-a");
        Files.writeString(workspace.resolve("cfg/nested/b.txt"), "cfg-b");
        ToolContext c = ctx();
        new CopyDirTool().execute(args("source", "cfg", "dest", "cfg-backup"), c);
        assertEquals("cfg-a", Files.readString(workspace.resolve("cfg-backup/a.txt")));
        assertEquals("cfg-b", Files.readString(workspace.resolve("cfg-backup/nested/b.txt")));

        assertThrows(ToolException.class, () -> new CopyDirTool().execute(
                args("source", "cfg", "dest", "cfg/inner"), c));
    }

    @Test
    void netInfoAndEnvProfileWorkWithoutExternalCommands() throws Exception {
        ToolContext c = ctx();
        String out = new NetInfoTool().execute(args("ports", "1", "processFilter", "java"), c);
        assertTrue(out.contains("\"port\":1"), out);
        assertTrue(out.contains("free") || out.contains("in_use"), out);

        String env = EnvProfile.summary(workspace);
        assertTrue(env.contains("运行环境") || env.contains("shell="), env);
        assertTrue(env.contains("纯 Java 兜底"), env);
    }

    @Test
    void powerShellEncodedCommandRoundTripsQuotesDollarAndBackticks() {
        String ps = "Write-Output \"hello world\"; $x = \"ComSpec=$env:ComSpec\"; `n";
        String encoded = RunCommandTool.powerShellEncodedCommand(ps);
        assertEquals(ps, RunCommandTool.decodePowerShellEncodedCommand(encoded));
    }
}
