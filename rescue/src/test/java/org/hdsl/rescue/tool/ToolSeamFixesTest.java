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

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import org.hdsl.rescue.core.AgentLoop;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.core.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolSeamFixesTest {

    @TempDir
    Path dir;

    @Test
    void hostWithoutCompactorOrArchiveDoesNotAdvertiseThemInSchemas() throws Exception {
        Method m = AgentLoop.class.getDeclaredMethod("visibleToolsForHost", List.class, SessionRuntime.class);
        m.setAccessible(true);
        List<Tool> bare = (List<Tool>) m.invoke(null, CommonTools.registry().all(), new SessionRuntime());
        assertFalse(bare.stream().anyMatch(t -> t.name().equals("CompactContext")));
        assertFalse(bare.stream().anyMatch(t -> t.name().equals("RecallContext")));
        assertTrue(bare.stream().anyMatch(t -> t.name().equals("Read")));

        SessionRuntime full = new SessionRuntime();
        full.setContextCompactor(r -> { });
        full.setContextArchive((q, from, count) ->
                new SessionRuntime.ArchivePage(0, 0, from, List.of()));
        List<Tool> wired = (List<Tool>) m.invoke(null, CommonTools.registry().all(), full);
        assertTrue(wired.stream().anyMatch(t -> t.name().equals("CompactContext")));
    }

    @Test
    void tarArchivePreservesExecutableBitAndDoesNotMaterialisePaxOrSymlinkAsRegularFiles() throws Exception {
        if (!Files.getFileStore(dir).supportsFileAttributeView("posix")) return;
        Path bin = Files.createDirectories(dir.resolve("src")).resolve("run.sh");
        Files.writeString(bin, "#!/bin/sh\necho hi\n");
        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxr-xr-x"));

        ToolContext ctx = new DefaultToolContext(dir, () -> false);
        ArchiveTool archive = new ArchiveTool();
        JsonObject create = new JsonObject();
        create.addProperty("action", "create");
        create.addProperty("archive", "pack.tar.gz");
        create.addProperty("sources", "src/run.sh");
        archive.execute(create, ctx);

        JsonObject extract = new JsonObject();
        extract.addProperty("action", "extract");
        extract.addProperty("archive", "pack.tar.gz");
        extract.addProperty("dest", "out");
        archive.execute(extract, ctx);

        Path unpacked = dir.resolve("out/run.sh");
        assertTrue(Files.exists(unpacked));
        assertTrue(Files.isExecutable(unpacked), "tar must preserve executable mode 0755");

        // 系统 python tarfile 会生成带 PAX/软链头的 tar，确认解包不会把软链/PAX 头写成文件
        Path trickyTar = dir.resolve("tricky.tar");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3"))
                || Files.isExecutable(Path.of("/usr/local/bin/python3")));
        new ProcessBuilder("python3", "-c",
                "import tarfile; t=tarfile.open(r'" + trickyTar + "','w'); import io; i=tarfile.TarInfo('link'); i.type=tarfile.SYMTYPE; i.linkname='target'; t.addfile(i); t.close()"
        ).inheritIO().start().waitFor();
        JsonObject ex2 = new JsonObject();
        ex2.addProperty("action", "extract");
        ex2.addProperty("archive", "tricky.tar");
        ex2.addProperty("dest", "out2");
        archive.execute(ex2, ctx);
        assertFalse(Files.exists(dir.resolve("out2/link")), "symlink entries must not become empty regular files");
    }

    @Test
    void copyDirOverwriteRequiresFreshReadAndRecordsWrittenState() throws Exception {
        Path src = Files.writeString(dir.resolve("a.txt"), "new-data");
        Path dst = Files.writeString(dir.resolve("b.txt"), "old-data");
        ToolContext ctx = new DefaultToolContext(dir, () -> false);
        CopyDirTool tool = new CopyDirTool();
        JsonObject args = new JsonObject();
        args.addProperty("source", "a.txt");
        args.addProperty("dest", "b.txt");
        args.addProperty("overwrite", true);
        ToolException ex = assertThrows(ToolException.class, () -> tool.execute(args, ctx));
        assertTrue(ex.getMessage().contains("not_read"), ex.getMessage());
        // 用 Read 工具读一次后再覆盖则成功
        JsonObject readArgs = new JsonObject();
        readArgs.addProperty("path", "b.txt");
        new ReadFileTool().execute(readArgs, ctx);
        tool.execute(args, ctx);
        assertEquals("new-data", Files.readString(dst));
    }
}
