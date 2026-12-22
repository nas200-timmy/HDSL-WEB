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
import org.hdsl.rescue.core.PackageManager;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The `pkg` tool's action logic, driven through a fake command runner.
class PackageToolTest {

    private static final PackageManager.Distro DEBIAN =
            new PackageManager.Distro("debian", "13", "Debian GNU/Linux 13 (trixie)");

    private static final class FakeRunner implements PackageTool.Runner {
        final List<List<String>> calls = new ArrayList<>();
        final Function<List<String>, PackageTool.RunResult> handler;

        FakeRunner(Function<List<String>, PackageTool.RunResult> handler) {
            this.handler = handler;
        }

        @Override
        public PackageTool.RunResult run(List<String> argv, long timeoutSeconds) {
            calls.add(List.copyOf(argv));
            return handler.apply(argv);
        }

        List<String> last() {
            return calls.get(calls.size() - 1);
        }
    }

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    private static JsonObject arrayArgs(String action, String key, String... values) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (String v : values) {
            arr.add(v);
        }
        o.add(key, arr);
        return o;
    }

    private static PackageManager apt() {
        return new PackageManager(PackageManager.Kind.APT, "/usr/bin/apt-get",
                "/usr/bin/apt-cache", "/usr/bin/dpkg-query", DEBIAN);
    }

    private static PackageTool tool(PackageManager pm, FakeRunner runner, Path fsRoot) {
        return new PackageTool(true, () -> Optional.ofNullable(pm), runner, fsRoot);
    }

    private static ToolContext ctx(Path workspace) {
        return new DefaultToolContext(workspace, () -> false);
    }

    @Test
    void refusesToRunWhenThePanelIsNotRoot(@TempDir Path workspace) {
        PackageTool tool = new PackageTool(false, Optional::empty,
                (argv, timeout) -> new PackageTool.RunResult(0, "", false), Path.of("/"));
        ToolException e = assertThrows(ToolException.class, () -> tool.execute(args("action", "detect"), ctx(workspace)));
        assertTrue(e.getMessage().contains("root"), e.getMessage());
        assertTrue(tool.mutates());
        assertEquals("pkg", tool.name());
    }

    @Test
    void detectReportsDistroManagerVersionSourcesAndMirrors(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Files.createDirectories(fsRoot.resolve("etc/apt/sources.list.d"));
        Files.writeString(fsRoot.resolve("etc/apt/sources.list.d/debian.sources"),
                "Types: deb\nURIs: http://deb.debian.org/debian\n");
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(0, "apt 3.0.11 (amd64)\n", false));
        String out = tool(apt(), runner, fsRoot).execute(args("action", "detect"), ctx(workspace));
        assertTrue(out.contains("Debian GNU/Linux 13 (trixie)"), out);
        assertTrue(out.contains("包管理器: apt"), out);
        assertTrue(out.contains("版本: apt 3.0.11 (amd64)"), out);
        assertTrue(out.contains("debian.sources"), out);
        assertTrue(out.contains("mirrors.tuna.tsinghua.edu.cn"), out);
        assertEquals(List.of("/usr/bin/apt-get", "--version"), runner.last());
    }

    @Test
    void noSupportedManagerIsAnActionableError(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Files.createDirectories(fsRoot.resolve("etc"));
        Files.writeString(fsRoot.resolve("etc/os-release"), "ID=busybox\nPRETTY_NAME=\"Tiny\"\n");
        PackageTool tool = new PackageTool(true, Optional::empty,
                (argv, timeout) -> new PackageTool.RunResult(0, "", false), fsRoot);
        ToolException e = assertThrows(ToolException.class, () -> tool.execute(args("action", "search", "query", "nodejs"), ctx(workspace)));
        assertTrue(e.getMessage().contains("未检测到受支持的包管理器"), e.getMessage());
        assertTrue(e.getMessage().contains("busybox"), e.getMessage());
    }

    @Test
    void searchInfoStatusAndVerifyRunTheirFixedCommands(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        FakeRunner runner = new FakeRunner(argv -> {
            String joined = String.join(" ", argv);
            if (joined.startsWith("/usr/bin/apt-cache search")) {
                return new PackageTool.RunResult(0, "nodejs - evented I/O for V8\n", false);
            }
            if (joined.startsWith("/usr/bin/apt-cache show")) {
                return new PackageTool.RunResult(0, "Package: gcc\nVersion: 14\n", false);
            }
            if (joined.startsWith("/usr/bin/dpkg-query")) {
                if (argv.get(argv.size() - 1).equals("gcc")) {
                    return new PackageTool.RunResult(0, "install ok installed\t14.2\n", false);
                }
                return new PackageTool.RunResult(1, "dpkg-query: no packages found matching " + argv.get(argv.size() - 1), false);
            }
            return new PackageTool.RunResult(0, "", false);
        });
        PackageTool tool = tool(apt(), runner, fsRoot);

        String search = tool.execute(args("action", "search", "query", "nodejs"), ctx(workspace));
        assertTrue(search.contains("$ /usr/bin/apt-cache search nodejs"), search);
        assertTrue(search.contains("evented I/O"), search);

        String info = tool.execute(arrayArgs("info", "packages", "gcc"), ctx(workspace));
        assertTrue(info.contains("Package: gcc"), info);

        String status = tool.execute(arrayArgs("status", "packages", "gcc"), ctx(workspace));
        assertTrue(status.contains("install ok installed"), status);

        String verify = tool.execute(arrayArgs("verify", "packages", "gcc", "missing-pkg"), ctx(workspace));
        assertTrue(verify.contains("gcc: 已安装 — install ok installed"), verify);
        assertTrue(verify.contains("missing-pkg: 未安装"), verify);

        JsonObject withBinary = arrayArgs("verify", "packages", "gcc");
        com.google.gson.JsonArray bins = new com.google.gson.JsonArray();
        bins.add("definitely-not-a-real-binary-xyz");
        withBinary.add("binaries", bins);
        String binaryVerify = tool.execute(withBinary, ctx(workspace));
        assertTrue(binaryVerify.contains("definitely-not-a-real-binary-xyz: 未找到"), binaryVerify);

        ToolException empty = assertThrows(ToolException.class,
                () -> tool.execute(args("action", "verify"), ctx(workspace)));
        assertTrue(empty.getMessage().contains("at least one package"), empty.getMessage());
    }

    @Test
    void installAutoRefreshesEmptyAptListsThenVerifiesTheResult(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Files.createDirectories(fsRoot.resolve("var/lib/apt/lists"));
        FakeRunner runner = new FakeRunner(argv -> {
            String joined = String.join(" ", argv);
            if (joined.equals("/usr/bin/apt-get update")) {
                return new PackageTool.RunResult(0, "Hit:1 http://deb.debian.org/debian trixie InRelease\n", false);
            }
            if (joined.startsWith("/usr/bin/apt-get install")) {
                return new PackageTool.RunResult(0, "Setting up nodejs (18.19) ...\n", false);
            }
            if (joined.startsWith("/usr/bin/dpkg-query")) {
                return new PackageTool.RunResult(0, "install ok installed\t18.19\n", false);
            }
            return new PackageTool.RunResult(0, "", false);
        });
        JsonObject req = arrayArgs("install", "packages", "nodejs");
        com.google.gson.JsonArray bins = new com.google.gson.JsonArray();
        bins.add("definitely-not-a-real-binary-xyz");
        req.add("binaries", bins);
        String out = tool(apt(), runner, fsRoot).execute(req, ctx(workspace));

        assertEquals(List.of("/usr/bin/apt-get", "update"), runner.calls.get(0),
                "an empty apt index is refreshed before installing");
        assertEquals(List.of("/usr/bin/apt-get", "install", "-y", "--no-install-recommends", "nodejs"),
                runner.calls.get(1));
        assertTrue(out.contains("先自动刷新"), out);
        assertTrue(out.contains("安装后检查"), out);
        assertTrue(out.contains("nodejs: 已安装 — install ok installed"), out);
        assertTrue(out.contains("definitely-not-a-real-binary-xyz: 未找到"), out);
        assertTrue(out.contains("容器可写层"), out);
    }

    @Test
    void failedInstallExplainsToRefreshTheIndex(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Files.createDirectories(fsRoot.resolve("var/lib/apt/lists"));
        Files.writeString(fsRoot.resolve("var/lib/apt/lists/partial"), "non-empty marker");
        FakeRunner runner = new FakeRunner(argv -> {
            if (argv.contains("install")) {
                return new PackageTool.RunResult(100, "E: Unable to locate package nodejs\n", false);
            }
            return new PackageTool.RunResult(0, "", false);
        });
        String out = tool(apt(), runner, fsRoot).execute(arrayArgs("install", "packages", "nodejs"), ctx(workspace));
        assertEquals(1, runner.calls.size(), "index was not empty, so only the install command ran");
        assertTrue(out.contains("(exit 100)"), out);
        assertTrue(out.contains("安装未成功"), out);
        assertTrue(out.contains("pkg action=update"), out);
    }

    @Test
    void invalidPackageNamesNeverReachTheRunner(@TempDir Path fsRoot, @TempDir Path workspace) {
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(0, "", false));
        ToolException e = assertThrows(ToolException.class,
                () -> tool(apt(), runner, fsRoot).execute(arrayArgs("install", "packages", "-rf"), ctx(workspace)));
        assertTrue(e.getMessage().contains("invalid package name"), e.getMessage());
        assertTrue(runner.calls.isEmpty(), "no command ran");
    }

    @Test
    void removeReportsWhatIsLeft(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        FakeRunner runner = new FakeRunner(argv -> {
            if (argv.contains("remove")) {
                return new PackageTool.RunResult(0, "Removing nodejs ...\n", false);
            }
            return new PackageTool.RunResult(1, "dpkg-query: no packages found matching nodejs", false);
        });
        String out = tool(apt(), runner, fsRoot).execute(arrayArgs("remove", "packages", "nodejs"), ctx(workspace));
        assertEquals(List.of("/usr/bin/apt-get", "remove", "-y", "nodejs"), runner.calls.get(0));
        assertTrue(out.contains("卸载后检查"), out);
        assertTrue(out.contains("nodejs: 未安装"), out);
    }

    @Test
    void sourcesListShowsFilesAndMirrors(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Files.createDirectories(fsRoot.resolve("etc/apt/sources.list.d"));
        Files.writeString(fsRoot.resolve("etc/apt/sources.list.d/debian.sources"),
                "Types: deb\nURIs: http://deb.debian.org/debian\nSuites: trixie\n");
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(0, "", false));
        String out = tool(apt(), runner, fsRoot).execute(args("action", "sources_list"), ctx(workspace));
        assertTrue(out.contains("debian.sources"), out);
        assertTrue(out.contains("URIs: http://deb.debian.org/debian"), out);
        assertTrue(out.contains("可用镜像:"), out);
    }

    @Test
    void sourcesSetMirrorRewritesBacksUpAndRefreshes(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Path source = fsRoot.resolve("etc/apt/sources.list.d/debian.sources");
        Files.createDirectories(source.getParent());
        String original = "Types: deb\nURIs: http://deb.debian.org/debian\nSuites: trixie\n";
        Files.writeString(source, original);
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(0, "Hit:1\n", false));

        String out = tool(apt(), runner, fsRoot).execute(
                args("action", "sources_set_mirror", "mirror", "https://mirrors.tuna.tsinghua.edu.cn/"), ctx(workspace));

        assertTrue(out.contains("镜像主机改为 mirrors.tuna.tsinghua.edu.cn"), out);
        assertTrue(out.contains("软件源刷新成功"), out);
        assertTrue(Files.readString(source).contains("URIs: http://mirrors.tuna.tsinghua.edu.cn/debian"), Files.readString(source));
        assertEquals(List.of("/usr/bin/apt-get", "update"), runner.last());

        // The previous content sits in the workspace backup directory.
        try (var backups = Files.list(workspace.resolve(".rescue/root-backups"))) {
            List<Path> files = backups.filter(p -> p.getFileName().toString().endsWith("debian.sources")).toList();
            assertEquals(1, files.size());
            assertEquals(original, Files.readString(files.get(0)));
        }
    }

    @Test
    void sourcesSetMirrorRollsBackWhenRefreshFails(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        Path source = fsRoot.resolve("etc/apt/sources.list.d/debian.sources");
        Files.createDirectories(source.getParent());
        String original = "Types: deb\nURIs: http://deb.debian.org/debian\nSuites: trixie\n";
        Files.writeString(source, original);
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(100,
                "Err:1 http://mirrors.aliyun.com/debian trixie InRelease\n  Could not connect\n", false));

        String out = tool(apt(), runner, fsRoot).execute(
                args("action", "sources_set_mirror", "mirror", "mirrors.aliyun.com"), ctx(workspace));

        assertTrue(out.contains("已自动还原"), out);
        assertEquals(original, Files.readString(source), "the source file went back to its original bytes");
    }

    @Test
    void sourcesSetMirrorRefusesBadMirrorOrUnrewritableFiles(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(0, "", false));
        PackageTool tool = tool(apt(), runner, fsRoot);
        ToolException bad = assertThrows(ToolException.class, () -> tool.execute(
                args("action", "sources_set_mirror", "mirror", "mirrors.example.com/path"), ctx(workspace)));
        assertTrue(bad.getMessage().contains("mirror is required"), bad.getMessage());

        Path source = fsRoot.resolve("etc/apt/sources.list.d/debian.sources");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "Types: deb\nSuites: trixie\n");
        ToolException none = assertThrows(ToolException.class, () -> tool.execute(
                args("action", "sources_set_mirror", "mirror", "mirrors.aliyun.com"), ctx(workspace)));
        assertTrue(none.getMessage().contains("没有可改写的源文件"), none.getMessage());
        assertTrue(runner.calls.isEmpty(), "no update ran");
    }

    @Test
    void unknownActionIsRejected(@TempDir Path fsRoot, @TempDir Path workspace) {
        FakeRunner runner = new FakeRunner(argv -> new PackageTool.RunResult(0, "", false));
        ToolException e = assertThrows(ToolException.class,
                () -> tool(apt(), runner, fsRoot).execute(args("action", "upgrade-everything"), ctx(workspace)));
        assertTrue(e.getMessage().contains("unknown action"), e.getMessage());
    }

    @Test
    void homebrewRunsWithoutPanelRootAndRefusesRootPanel(@TempDir Path fsRoot, @TempDir Path workspace) throws Exception {
        PackageManager brew = new PackageManager(PackageManager.Kind.BREW, "/opt/homebrew/bin/brew",
                new PackageManager.Distro("macos", "", "macOS"));
        List<List<String>> ran = new java.util.ArrayList<>();
        PackageTool asUser = new PackageTool(false, () -> java.util.Optional.of(brew),
                (argv, timeout) -> { ran.add(argv); return new PackageTool.RunResult(0, "brew 4.4", false); }, fsRoot);
        String out = asUser.execute(args("action", "search", "query", "node"), ctx(workspace));
        assertFalse(ran.isEmpty());
        assertEquals(List.of("/opt/homebrew/bin/brew", "search", "--quiet", "node"), ran.get(0));

        PackageTool asRoot = new PackageTool(true, () -> java.util.Optional.of(brew),
                (argv, timeout) -> { throw new AssertionError("brew must not run as root"); }, fsRoot);
        ToolException e = assertThrows(ToolException.class, () -> asRoot.execute(args("action", "install", "packages", "node"), ctx(workspace)));
        assertTrue(e.getMessage().contains("拒绝以 root"), e.getMessage());

        ToolException mirror = assertThrows(ToolException.class, () -> asUser.execute(
                args("action", "sources_set_mirror", "mirror", "mirrors.tuna.tsinghua.edu.cn"), ctx(workspace)));
        assertTrue(mirror.getMessage().contains("HOMEBREW"), mirror.getMessage());
    }
}
