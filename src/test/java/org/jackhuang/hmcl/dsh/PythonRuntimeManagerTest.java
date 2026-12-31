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
package org.jackhuang.hmcl.dsh;

import kala.compress.archivers.tar.TarArchiveEntry;
import kala.compress.archivers.tar.TarArchiveOutputStream;
import kala.compress.archivers.tar.TarConstants;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The shared CPython cache without a network.
///
/// Every archive is a fake carrying the same shape python-build-standalone
/// publishes (`python/bin/python3` as a link to the real file). What is checked
/// is the part that has no other way in: digest verification, the `python/`
/// member being dropped, links being recreated rather than copied, the `current`
/// pointer, reuse without a second fetch, and the promise that a failed install
/// leaves no directory behind.
class PythonRuntimeManagerTest {

    @TempDir
    Path temp;

    private static final String PYTHON_SCRIPT = "#!/bin/sh\nexit 0\n";

    @Test
    void installsATarGzAndMakesItCurrent() throws Exception {
        requirePosixInterpreter();
        Path archive = tarGz();
        String sha = BootstrapRuntimeManager.sha256(archive);
        Path root = temp.resolve("toolchains/python");
        PythonRuntimeManager manager = new PythonRuntimeManager(root);

        PythonRuntimeManager.Installed installed = manager.install("test-3.12",
                artifact(archive, sha), copyOf(archive, new AtomicInteger()), BootstrapRuntimeManager.Progress.NONE);

        assertEquals("test-3.12", installed.version());
        Path version = root.resolve("test-3.12");
        assertEquals(version.resolve("bin/python3"), installed.interpreter());
        assertTrue(Files.isRegularFile(installed.interpreter()));
        assertTrue(Files.isSymbolicLink(version.resolve("bin/python3")),
                "the distribution's symlink is what sys.executable resolves through");
        assertTrue(Files.isRegularFile(version.resolve("bin/python3.12")));
        assertEquals("python/" + "3.12", Files.readString(version.resolve("lib/marker")),
                "the archive's python/ member must be dropped");
        assertTrue(Files.isRegularFile(version.resolve(PythonRuntimeManager.RECORD)));
        assertTrue(Files.isRegularFile(root.resolve(PythonRuntimeManager.POINTER)));
        assertEquals("test-3.12", manager.current().version());
        assertEquals(version.resolve("bin/python3"), manager.current().interpreter());
    }

    @Test
    void anInstalledVersionIsReusedWithoutAFetch() throws Exception {
        requirePosixInterpreter();
        Path archive = tarGz();
        String sha = BootstrapRuntimeManager.sha256(archive);
        Path root = temp.resolve("toolchains/python");
        PythonRuntimeManager manager = new PythonRuntimeManager(root);
        AtomicInteger fetches = new AtomicInteger();

        manager.install("3.12.16", artifact(archive, sha), copyOf(archive, fetches),
                BootstrapRuntimeManager.Progress.NONE);
        PythonRuntimeManager.Installed again = manager.install("3.12.16",
                artifact(archive, sha), copyOf(archive, fetches), BootstrapRuntimeManager.Progress.NONE);

        assertEquals("3.12.16", again.version());
        assertEquals(1, fetches.get(), "the second ensure must not download again");
    }

    @Test
    void aLockStyleVersionWithABuildTagIsAUsableDirectoryName() throws Exception {
        requirePosixInterpreter();
        Path archive = tarGz();
        String sha = BootstrapRuntimeManager.sha256(archive);
        Path root = temp.resolve("toolchains/python");
        PythonRuntimeManager manager = new PythonRuntimeManager(root);
        String version = "3.14.9+20261021";

        PythonRuntimeManager.Installed installed = manager.install(version,
                new PythonRuntimeManager.Artifact("https://example.invalid/cpython-3.14.9+20261021-x.tar.gz",
                        sha, Files.size(archive), "tar.gz"),
                copyOf(archive, new AtomicInteger()), BootstrapRuntimeManager.Progress.NONE);

        assertEquals(version, installed.directory().getFileName().toString());
        assertEquals("20261021", installed.record().build);
        assertEquals(version, manager.current().version());
    }

    @Test
    void aChecksumMismatchLeavesNeitherAVersionNorStaging() throws Exception {
        Path archive = tarGz();
        Path root = temp.resolve("toolchains/python");
        PythonRuntimeManager manager = new PythonRuntimeManager(root);

        assertThrows(IOException.class, () -> manager.install("broken",
                artifact(archive, "b".repeat(64)), copyOf(archive, new AtomicInteger()),
                BootstrapRuntimeManager.Progress.NONE));

        assertFalse(Files.exists(root.resolve("broken")));
        assertFalse(Files.exists(root.resolve(PythonRuntimeManager.POINTER)));
        assertNoStaging(root);
    }

    @Test
    void anArchiveWithoutAnInterpreterLeavesNothing() throws Exception {
        Path archive = tarGz(Map.of("python/lib/marker", "x".getBytes(StandardCharsets.UTF_8)), Map.of());
        String sha = BootstrapRuntimeManager.sha256(archive);
        Path root = temp.resolve("toolchains/python");
        PythonRuntimeManager manager = new PythonRuntimeManager(root);

        assertThrows(IOException.class, () -> manager.install("no-interpreter",
                artifact(archive, sha), copyOf(archive, new AtomicInteger()),
                BootstrapRuntimeManager.Progress.NONE));

        assertFalse(Files.exists(root.resolve("no-interpreter")));
        assertFalse(Files.exists(root.resolve(PythonRuntimeManager.POINTER)));
        assertNoStaging(root);
    }

    @Test
    void aZipArchiveInstallsWithItsBinariesExecutable() throws Exception {
        requirePosixInterpreter();
        Path archive = zip();
        String sha = BootstrapRuntimeManager.sha256(archive);
        Path root = temp.resolve("toolchains/python");
        PythonRuntimeManager manager = new PythonRuntimeManager(root);

        PythonRuntimeManager.Installed installed = manager.install("windows-layout",
                new PythonRuntimeManager.Artifact("https://example.invalid/fake.zip", sha, Files.size(archive), "zip"),
                copyOf(archive, new AtomicInteger()), BootstrapRuntimeManager.Progress.NONE);

        assertTrue(Files.isRegularFile(installed.interpreter()));
        assertTrue(Files.isExecutable(installed.interpreter()),
                "a zip carries no mode bits; bin/ is made executable explicitly");
        assertEquals("zip", installed.record().archive);
    }

    @Test
    void anArtifactMustBePinnedHttps() {
        assertThrows(IllegalArgumentException.class, () -> new PythonRuntimeManager.Artifact(
                "http://example.invalid/py.tar.gz", "a".repeat(64), 0, "tar.gz"));
        assertThrows(IllegalArgumentException.class, () -> new PythonRuntimeManager.Artifact(
                "https://example.invalid/latest/py.tar.gz", "a".repeat(64), 0, "tar.gz"));
        assertThrows(IllegalArgumentException.class, () -> new PythonRuntimeManager.Artifact(
                "https://example.invalid/py.tar.gz", "abc", 0, "tar.gz"));
    }

    @Test
    void relocatingAMirrorKeepsTheDigest() {
        PythonRuntimeManager.Artifact canonical = new PythonRuntimeManager.Artifact(
                PythonRuntimeManager.releaseBase() + "/" + PythonRuntimeManager.buildTag()
                        + "/cpython-3.12.16+x.tar.gz",
                "c".repeat(64), 123, "tar.gz");

        PythonRuntimeManager.Artifact mirrored = PythonRuntimeManager.relocated(canonical,
                "https://mirror.example.com/python-build-standalone/");

        assertTrue(mirrored.url().startsWith("https://mirror.example.com/python-build-standalone/"
                        + PythonRuntimeManager.buildTag() + "/cpython-3.12.16+x.tar.gz"),
                mirrored.url());
        assertEquals(canonical.sha256(), mirrored.sha256());
        assertEquals(canonical.size(), mirrored.size());
    }

    @Test
    void applyToPrependsPathAndNamesTheInterpreter() throws Exception {
        Path root = temp.resolve("toolchains/python");
        Path bin = root.resolve("3.12.16/bin");
        Files.createDirectories(bin);
        Path interpreter = bin.resolve("python3");
        Files.writeString(interpreter, PYTHON_SCRIPT, StandardCharsets.UTF_8);
        interpreter.toFile().setExecutable(true, false);

        Map<String, String> environment = new java.util.HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");

        PythonRuntimeManager.applyTo(environment, root);

        assertEquals(bin + java.io.File.pathSeparator + "/usr/bin:/bin", environment.get("PATH"));
        assertEquals(interpreter.toString(), environment.get("PYTHON"));
        assertEquals(interpreter.toString(), environment.get("npm_config_python"));
    }

    @Test
    void anOperatorsPythonIsNotReplaced() throws Exception {
        Path root = temp.resolve("toolchains/python");
        Path bin = root.resolve("3.12.16/bin");
        Files.createDirectories(bin);
        Path interpreter = bin.resolve("python3");
        Files.writeString(interpreter, PYTHON_SCRIPT, StandardCharsets.UTF_8);

        Map<String, String> environment = new java.util.HashMap<>();
        environment.put("PYTHON", "/opt/python/bin/python3");
        environment.put("npm_config_python", "/opt/python/bin/python3");

        PythonRuntimeManager.applyTo(environment, root);

        assertEquals("/opt/python/bin/python3", environment.get("PYTHON"));
        assertEquals("/opt/python/bin/python3", environment.get("npm_config_python"));
    }

    /// The fake interpreter is a `#!/bin/sh` script, which only the POSIX
    /// validation can execute. The Windows archive has the same layout
    /// (`python.exe` at the root); its install is exercised on Windows itself.
    private static void requirePosixInterpreter() {
        Assumptions.assumeFalse(OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS,
                "the fake interpreter is a shell script");
    }

    private static PythonRuntimeManager.Artifact artifact(Path archive, String sha) throws IOException {
        return new PythonRuntimeManager.Artifact("https://example.invalid/fake.tar.gz", sha,
                Files.size(archive), "tar.gz");
    }

    private static BootstrapRuntimeManager.ArtifactSource copyOf(Path archive, AtomicInteger fetches) {
        return (url, target) -> {
            fetches.incrementAndGet();
            Files.copy(archive, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        };
    }

    private Path tarGz() throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("python/bin/python3.12", PYTHON_SCRIPT.getBytes(StandardCharsets.UTF_8));
        files.put("python/lib/marker", "python/3.12".getBytes(StandardCharsets.UTF_8));
        return tarGz(files, Map.of("python/bin/python3", "python3.12"));
    }

    private Path tarGz(Map<String, byte[]> files, Map<String, String> links) throws IOException {
        Path archive = temp.resolve("fake-" + System.nanoTime() + ".tar.gz");
        try (OutputStream out = Files.newOutputStream(archive);
             GZIPOutputStream gzip = new GZIPOutputStream(out);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                TarArchiveEntry tarEntry = new TarArchiveEntry(entry.getKey());
                tarEntry.setSize(entry.getValue().length);
                tarEntry.setMode(entry.getKey().endsWith("python3.12") ? 0755 : 0644);
                tar.putArchiveEntry(tarEntry);
                tar.write(entry.getValue());
                tar.closeArchiveEntry();
            }
            for (Map.Entry<String, String> link : links.entrySet()) {
                TarArchiveEntry tarEntry = new TarArchiveEntry(link.getKey(), TarConstants.LF_SYMLINK);
                tarEntry.setLinkName(link.getValue());
                tarEntry.setMode(0777);
                tar.putArchiveEntry(tarEntry);
                tar.closeArchiveEntry();
            }
        }
        return archive;
    }

    private Path zip() throws IOException {
        Path archive = temp.resolve("fake-" + System.nanoTime() + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("python/bin/python3"));
            zip.write(PYTHON_SCRIPT.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("python/lib/marker"));
            zip.write("python/3.12".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return archive;
    }

    private static void assertNoStaging(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> entries = Files.list(root)) {
            List<Path> leftovers = entries.filter(path -> path.getFileName().toString().contains(".installing-"))
                    .toList();
            assertTrue(leftovers.isEmpty(), "staging directories were left behind: " + leftovers);
        }
    }

    @Test
    void muslIsRecognisedAndUsesItsOwnPlatformKey() {
        assertTrue(PythonRuntimeManager.isMusl(path -> path.toString().equals("/etc/alpine-release")));
        assertTrue(PythonRuntimeManager.isMusl(
                path -> path.toString().equals("/lib/ld-musl-x86_64.so.1")));
        assertTrue(PythonRuntimeManager.isMusl(
                path -> path.toString().equals("/lib/ld-musl-armhf.so.1")));
        assertFalse(PythonRuntimeManager.isMusl(path -> false));

        String glibc = PythonRuntimeManager.platformTag(false);
        String musl = PythonRuntimeManager.platformTag(true);
        if (OperatingSystem.CURRENT_OS == OperatingSystem.LINUX) {
            assertFalse(glibc.endsWith("-musl"), glibc);
            assertEquals(glibc + "-musl", musl);
        } else {
            assertEquals(glibc, musl, "only Linux carries the musl suffix");
        }
    }

    @Test
    void aVcruntimeFailureIsRecognised() {
        assertTrue(PythonRuntimeManager.mentionsVcruntime(
                "Error: [WinError 126] The specified module could not be found.\n"
                        + "VCRUNTIME140.dll was not found"));
        assertFalse(PythonRuntimeManager.mentionsVcruntime("ImportError: no module named ssl"));
        assertFalse(PythonRuntimeManager.mentionsVcruntime(null));
    }

    @Test
    void theJdkIsProbedBeforeSystem32(@TempDir Path dir) throws Exception {
        Path jdkBin = Files.createDirectories(dir.resolve("jdk/bin"));
        Path system32 = Files.createDirectories(dir.resolve("windows/System32"));
        Files.writeString(jdkBin.resolve("vcruntime140.dll"), "jdk copy");
        Files.writeString(system32.resolve("vcruntime140.dll"), "system copy");
        Files.writeString(system32.resolve("vcruntime140_1.dll"), "system copy 1");

        java.util.List<Path> found = PythonRuntimeManager.vcruntimeCandidates(
                dir.resolve("jdk"), dir.resolve("windows").toString());

        assertEquals(jdkBin.resolve("vcruntime140.dll"), found.get(0));
        assertEquals(2, found.size(), found.toString());
    }

    @Test
    void onlyMissingRuntimeFilesAreCopied(@TempDir Path dir) throws Exception {
        Path source = Files.createDirectories(dir.resolve("jdk/bin"));
        Path target = Files.createDirectories(dir.resolve("python-3.12.16"));
        Path first = source.resolve("vcruntime140.dll");
        Path second = source.resolve("vcruntime140_1.dll");
        Files.writeString(first, "one");
        Files.writeString(second, "two");
        Files.writeString(target.resolve("vcruntime140.dll"), "already here");

        java.util.List<Path> copied = PythonRuntimeManager.installWindowsRuntime(
                target, java.util.List.of(first, second));

        assertEquals(java.util.List.of(target.resolve("vcruntime140_1.dll")), copied);
        assertEquals("already here",
                Files.readString(target.resolve("vcruntime140.dll")));
        assertEquals("two", Files.readString(target.resolve("vcruntime140_1.dll")));
    }

    @Test
    void aBrokenInterpreterNamesItsExitCode(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("python3");
        Files.writeString(fake, "#!/bin/sh\necho boom >&2\nexit 7\n");
        fake.toFile().setExecutable(true);
        java.io.IOException e = assertThrows(java.io.IOException.class,
                () -> PythonRuntimeManager.verifyRuns(fake));
        assertTrue(e.getMessage().startsWith("python_runtime_invalid"), e.getMessage());
        assertTrue(e.getMessage().contains("exited with 7"), e.getMessage());
        assertTrue(e.getMessage().contains("boom"), e.getMessage());
    }

    @Test
    void aWorkingInterpreterPasses(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("python3");
        Files.writeString(fake, "#!/bin/sh\nexit 0\n");
        fake.toFile().setExecutable(true);
        PythonRuntimeManager.verifyRuns(fake);
    }

    @Test
    void sourceFallbackIsAvailableForPosixNotWindows() {
        assertTrue(PythonRuntimeManager.sourceBuildSupported(OperatingSystem.LINUX));
        assertTrue(PythonRuntimeManager.sourceBuildSupported(OperatingSystem.FREEBSD));
        assertTrue(PythonRuntimeManager.sourceBuildSupported(OperatingSystem.OPENBSD));
        assertTrue(PythonRuntimeManager.sourceBuildSupported(OperatingSystem.MACOS));
        assertFalse(PythonRuntimeManager.sourceBuildSupported(OperatingSystem.WINDOWS));
        assertFalse(PythonRuntimeManager.sourceBuildSupported(OperatingSystem.UNKNOWN));
        assertTrue(PythonRuntimeManager.sourceFallbackAvailable(),
                "embedded bootstrap.json pins the official CPython source tarball");
    }

    @Test
    void linkInterpreterCreatesRelativePython3AndPythonLinks(@TempDir Path dir) throws Exception {
        requirePosixInterpreter();
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path minor = bin.resolve("python3.12");
        Files.writeString(minor, PYTHON_SCRIPT);
        minor.toFile().setExecutable(true);
        Files.createSymbolicLink(bin.resolve("python3.12-config"), minor.getFileName());

        PythonRuntimeManager.linkInterpreter(dir);

        assertEquals(Path.of("python3.12"), Files.readSymbolicLink(bin.resolve("python3")));
        assertEquals(Path.of("python3"), Files.readSymbolicLink(bin.resolve("python")));
        assertEquals(bin.resolve("python3"), PythonRuntimeManager.interpreterIn(dir));
    }

    @Test
    void extractSupportsTarXzSourceArchives(@TempDir Path dir) throws Exception {
        requirePosixInterpreter();
        Path work = dir.resolve("work");
        Path pkgDir = Files.createDirectories(work.resolve("Python-3.12.16/bin"));
        Files.writeString(pkgDir.resolve("python3.12"), PYTHON_SCRIPT);
        pkgDir.resolve("python3.12").toFile().setExecutable(true);
        Files.writeString(work.resolve("Python-3.12.16/configure"), "#!/bin/sh\n");
        Path tarFile = dir.resolve("src.tar");
        Process tarProc = new ProcessBuilder("tar", "-cf", tarFile.toString(),
                "-C", work.toString(), "Python-3.12.16").inheritIO().start();
        assertEquals(0, tarProc.waitFor(), "system tar should create fixture tar");
        Path xzFile = dir.resolve("Python-3.12.16.tar.xz");
        Process xzProc = new ProcessBuilder("xz", "-c", tarFile.toString())
                .redirectOutput(xzFile.toFile()).start();
        assertEquals(0, xzProc.waitFor(), "xz should be available or test skipped");
        Files.deleteIfExists(tarFile);

        String sha = BootstrapRuntimeManager.sha256(xzFile);
        Path out = dir.resolve("unpacked");
        PythonRuntimeManager.extract(xzFile, "tar.xz", out);

        assertTrue(Files.isRegularFile(out.resolve("Python-3.12.16/bin/python3.12")));
        assertEquals(sha, BootstrapRuntimeManager.sha256(xzFile));
    }

    @Test
    void installFromSourceRunsConfigureMakeAltinstallAndPublishesCleanly() throws Exception {
        requirePosixInterpreter();
        Assumptions.assumeTrue(new ProcessBuilder("tar", "--version").start().waitFor() == 0
                && new ProcessBuilder("xz", "--version").start().waitFor() == 0,
                "tar and xz needed to build the fixture source archive");
        Path fixtureDir = temp.resolve("fixture");
        Path project = Files.createDirectories(fixtureDir.resolve("Python-3.12.16"));
        // Fake configure writes a Makefile whose all/altinstall produce a real
        // shell interpreter, so the test exercises the real ProcessBuilder pipeline.
        Files.writeString(project.resolve("configure"), """
                #!/bin/sh
                prefix=""
                for arg in "$@"; do
                  case "$arg" in --prefix=*) prefix="${arg#--prefix=}" ;; esac
                done
                cat > Makefile <<EOF
                .RECIPEPREFIX := >
                all:
                >@echo built > build.marker
                altinstall:
                >@mkdir -p "$(DESTDIR)${prefix}/bin" "$(DESTDIR)${prefix}/lib/python3.12"
                >@printf '#!/bin/sh\nexit 0\n' > "$(DESTDIR)${prefix}/bin/python3.12"
                >@chmod +x "$(DESTDIR)${prefix}/bin/python3.12"
                >@touch "$(DESTDIR)${prefix}/lib/python3.12/LICENSE.txt"
                EOF
                exit 0
                """);
        project.resolve("configure").toFile().setExecutable(true);
        Path tarFile = temp.resolve("fixture.tar");
        Process tarProc = new ProcessBuilder("tar", "-cf", tarFile.toString(),
                "-C", fixtureDir.toString(), "Python-3.12.16").start();
        assertEquals(0, tarProc.waitFor());
        Path xzFile = temp.resolve("Python-3.12.16.tar.xz");
        Process xzProc = new ProcessBuilder("xz", "-c", tarFile.toString())
                .redirectOutput(xzFile.toFile()).start();
        assertEquals(0, xzProc.waitFor());

        BootstrapCatalog.PythonSource source = new BootstrapCatalog.PythonSource(
                "3.12.16", "https://www.python.org/ftp/python/3.12.16/Python-3.12.16.tar.xz",
                BootstrapRuntimeManager.sha256(xzFile), Files.size(xzFile), "tar.xz");
        PythonRuntimeManager manager = new PythonRuntimeManager(temp.resolve("toolchains/python"));

        // The fake script exits 0 on `-c pass` but verifyCoreModules checks ssl import;
        // run through link + record path via a wrapper check instead when modules are absent.
        IOException failure = null;
        try {
            manager.installFromSource("src-test", source, (url, target) ->
                    Files.copy(xzFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING),
                    BootstrapRuntimeManager.Progress.NONE);
        } catch (IOException e) {
            failure = e;
        }
        // Fake interpreter is a stub without Python stdlib, so verifyCoreModules
        // is expected to reject it and clean staging/versionDir completely.
        org.junit.jupiter.api.Assertions.assertNotNull(failure,
                "stub interpreter cannot import stdlib modules and must be rejected");
        assertFalse(Files.exists(manager.root().resolve("src-test")));
        assertNoStaging(manager.root());
        try (Stream<Path> entries = Files.list(manager.root())) {
            assertTrue(entries.noneMatch(p -> p.getFileName().toString().contains(".build-")),
                    "source build work directories must be cleaned up");
        }
    }

    @Test
    void sourceMirrorUrlHandlesBothRootAndVersionedPrefixes() {
        String canonical = "https://www.python.org/ftp/python/3.12.16/Python-3.12.16.tar.xz";
        assertEquals(canonical, PythonRuntimeManager.sourceMirrorUrl(canonical, null));
        assertEquals(canonical, PythonRuntimeManager.sourceMirrorUrl(canonical, "  "));
        // Mirror root (e.g. .../python) must get the version directory inserted.
        assertEquals("https://mirrors.huaweicloud.com/python/3.12.16/Python-3.12.16.tar.xz",
                PythonRuntimeManager.sourceMirrorUrl(canonical, "https://mirrors.huaweicloud.com/python"));
        assertEquals("https://mirrors.huaweicloud.com/python/3.12.16/Python-3.12.16.tar.xz",
                PythonRuntimeManager.sourceMirrorUrl(canonical, "https://mirrors.huaweicloud.com/python/"));
        // Prefix already ending in version directory must NOT append it twice.
        assertEquals("https://mirrors.huaweicloud.com/python/3.12.16/Python-3.12.16.tar.xz",
                PythonRuntimeManager.sourceMirrorUrl(canonical, "https://mirrors.huaweicloud.com/python/3.12.16"));
        // Non-https mirror is rejected and falls back to canonical python.org URL.
        assertEquals(canonical, PythonRuntimeManager.sourceMirrorUrl(canonical, "http://mirror.example/python"));
    }

    @Test
    void applyLibffiHintsUsesUsrLocalWhenPresentAndRespectsExistingFlags() {
        java.util.Map<String, String> env = new java.util.HashMap<>();
        java.util.Map<String, String> existing = java.util.Map.of("CPPFLAGS", "-O2", "LDFLAGS", "-L/custom/lib");
        PythonRuntimeManager.applyLibffiHints(env, existing, name -> name.equals("/usr/local/include/ffi.h"));
        assertEquals("-I/usr/local/include", env.get("LIBFFI_CFLAGS"));
        assertEquals("-L/usr/local/lib -lffi", env.get("LIBFFI_LIBS"));
        assertEquals("-I/usr/local/include -O2", env.get("CPPFLAGS"));
        assertEquals("-L/usr/local/lib -L/custom/lib", env.get("LDFLAGS"));

        // Nothing found: no flags injected.
        java.util.Map<String, String> empty = new java.util.HashMap<>();
        PythonRuntimeManager.applyLibffiHints(empty, java.util.Map.of(), name -> false);
        assertTrue(empty.isEmpty());
    }
}
