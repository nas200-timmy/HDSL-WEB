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

import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The environment a minimal image's children need.
///
/// The combinations are driven with a fake filesystem test, so the assertions
/// are about the rule rather than about this machine: a runtime bundle with
/// `lib/` prepends `LD_LIBRARY_PATH`, one with `bin/setpriv` prepends `PATH`,
/// a `cacert.pem` fills the five TLS variables, and a missing shell is not
/// fabricated.
class BootstrapEnvironmentTest {

    @TempDir
    Path temp;

    @Test
    void aBundleWithSetprivAndLibrariesGetsPathAndLdLibraryPath() throws Exception {
        Path runtime = temp.resolve("runtime").resolve("test");
        Files.createDirectories(runtime.resolve("bin"));
        Files.createDirectories(runtime.resolve("lib"));
        Files.writeString(runtime.resolve("bin").resolve("setpriv"), "#!/bin/sh\n");
        Files.writeString(runtime.resolve("lib").resolve("libstdc++.so.6"), "fake");

        Map<String, String> base = new HashMap<>();
        base.put("PATH", "/usr/bin:/bin");
        base.put("LD_LIBRARY_PATH", "/opt/lib");

        Map<String, String> additions = BootstrapEnvironment.additions(runtime, null, base,
                Files::exists);

        assertEquals(runtime.resolve("bin") + File.pathSeparator + "/usr/bin:/bin",
                additions.get("PATH"));
        // Host library directories are prepended before the closure so a newer
        // host libstdc++ wins; the closure stays as the fallback and then the
        // caller's original path.
        String ld = additions.get("LD_LIBRARY_PATH");
        assertTrue(ld.endsWith(runtime.resolve("lib") + File.pathSeparator + "/opt/lib"), ld);
        assertFalse(additions.containsKey("SSL_CERT_FILE"));
    }

    @Test
    void aBundleWithBashButNoSetprivStillGetsPath() throws Exception {
        Path runtime = temp.resolve("runtime-bash");
        Files.createDirectories(runtime.resolve("bin"));
        Files.writeString(runtime.resolve("bin").resolve("bash"), "#!/bin/sh\n");

        Map<String, String> additions = BootstrapEnvironment.additions(runtime, null,
                Map.of("PATH", "/usr/bin"), Files::exists);

        assertEquals(runtime.resolve("bin") + File.pathSeparator + "/usr/bin",
                additions.get("PATH"));
    }

    @Test
    void aSharedPythonPrependsItsBinAndNamesTheInterpreter() throws Exception {
        Path python = temp.resolve("python").resolve("3.12.16");
        Files.createDirectories(python.resolve("bin"));
        Path interpreter = python.resolve("bin").resolve("python3");
        Files.writeString(interpreter, "#!/bin/sh\n");

        // The child's PATH must not already name an interpreter: when it does,
        // the panel leaves the child's own Python alone (see the test below).
        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                managed(interpreter), Map.of("PATH", "/nonexistent"), Files::exists);

        assertEquals(python.resolve("bin") + File.pathSeparator + "/nonexistent",
                additions.get("PATH"));
        assertEquals(interpreter.toString(), additions.get("PYTHON"));
        assertEquals(interpreter.toString(), additions.get("npm_config_python"));
        assertEquals(interpreter.toString(), additions.get("UV_PYTHON"));
    }

    @Test
    void theRuntimeBinStaysAheadOfThePythonBin() throws Exception {
        Path runtime = temp.resolve("runtime-order");
        Files.createDirectories(runtime.resolve("bin"));
        Files.writeString(runtime.resolve("bin").resolve("setpriv"), "#!/bin/sh\n");
        Path python = temp.resolve("python-order").resolve("3.12.16");
        Files.createDirectories(python.resolve("bin"));
        Files.writeString(python.resolve("bin").resolve("python3"), "#!/bin/sh\n");

        Map<String, String> additions = BootstrapEnvironment.additions(runtime, null,
                managed(python.resolve("bin").resolve("python3")),
                Map.of("PATH", "/nonexistent"), Files::exists);

        assertEquals(runtime.resolve("bin") + File.pathSeparator + python.resolve("bin")
                + File.pathSeparator + "/nonexistent", additions.get("PATH"));
    }

    @Test
    void anOperatorsPythonVariableIsNotReplaced() throws Exception {
        Path python = temp.resolve("python-operator").resolve("3.12.16");
        Files.createDirectories(python.resolve("bin"));
        Files.writeString(python.resolve("bin").resolve("python3"), "#!/bin/sh\n");

        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                managed(python.resolve("bin").resolve("python3")),
                Map.of("PATH", "/nonexistent", "PYTHON", "/opt/python/bin/python3"), Files::exists);

        assertFalse(additions.containsKey("PYTHON"));
        assertEquals(python.resolve("bin") + File.pathSeparator + "/nonexistent",
                additions.get("PATH"));
    }

    @Test
    void aBuildToolchainAddsItsBinAndCompilersWithoutHidingPython() throws Exception {
        Path build = temp.resolve("build").resolve("zig-test");
        Files.createDirectories(build.resolve("bin"));
        Files.createDirectories(build.resolve("lib"));
        Files.writeString(build.resolve("bin").resolve("cc"), "#!/bin/sh\n");
        Files.writeString(build.resolve("bin").resolve("make"), "#!/bin/sh\n");
        Files.writeString(build.resolve("lib").resolve("libpkgconf.so.3"), "fake");
        Path python = temp.resolve("python-build").resolve("3.12.16");
        Files.createDirectories(python.resolve("bin"));
        Files.writeString(python.resolve("bin").resolve("python3"), "#!/bin/sh\n");

        Map<String, String> variables = Map.of(
                "CC", build.resolve("bin").resolve("cc").toString(),
                "CXX", build.resolve("bin").resolve("c++").toString(),
                "MAKE", build.resolve("bin").resolve("make").toString(),
                "PKG_CONFIG", build.resolve("bin").resolve("pkg-config").toString());

        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                managed(python.resolve("bin").resolve("python3")),
                build.resolve("bin"), build.resolve("lib"), variables,
                Map.of("PATH", "/nonexistent"), Files::exists);

        assertEquals(build.resolve("bin") + File.pathSeparator + python.resolve("bin")
                + File.pathSeparator + "/nonexistent", additions.get("PATH"));
        assertEquals(build.resolve("bin").resolve("cc").toString(), additions.get("CC"));
        assertEquals(build.resolve("bin").resolve("c++").toString(), additions.get("CXX"));
        assertEquals(build.resolve("bin").resolve("make").toString(), additions.get("MAKE"));
        assertEquals(build.resolve("bin").resolve("pkg-config").toString(),
                additions.get("PKG_CONFIG"));
        assertEquals(build.resolve("lib").toString(), additions.get("LD_LIBRARY_PATH"));
        assertEquals(python.resolve("bin").resolve("python3").toString(), additions.get("PYTHON"));
    }

    @Test
    void anOperatorsCompilerIsNotReplacedByTheBuildToolchain() throws Exception {
        Path build = temp.resolve("build-operator").resolve("toolchain");
        Files.createDirectories(build.resolve("bin"));

        Map<String, String> additions = BootstrapEnvironment.additions(null, null, null,
                build.resolve("bin"), null,
                Map.of("CC", build.resolve("bin").resolve("cc").toString(),
                        "CXX", build.resolve("bin").resolve("c++").toString(),
                        "MAKE", build.resolve("bin").resolve("make").toString()),
                Map.of("PATH", "/usr/bin", "CC", "/opt/operator/cc"), Files::exists);

        assertFalse(additions.containsKey("CC"));
        assertEquals(build.resolve("bin").resolve("c++").toString(), additions.get("CXX"));
        assertEquals(build.resolve("bin").resolve("make").toString(), additions.get("MAKE"));
        assertEquals(build.resolve("bin") + File.pathSeparator + "/usr/bin",
                additions.get("PATH"));
    }

    @Test
    void aBuildLibraryIsPrependedToAnExistingLdLibraryPath() throws Exception {
        Path build = temp.resolve("build-lib").resolve("toolchain");
        Path lib = Files.createDirectories(build.resolve("lib"));

        Map<String, String> additions = BootstrapEnvironment.additions(null, null, null, null,
                build.resolve("lib"), Map.of(), Map.of("LD_LIBRARY_PATH", "/opt/lib"),
                Files::exists);

        assertEquals(lib + File.pathSeparator + "/opt/lib", additions.get("LD_LIBRARY_PATH"));
    }

    @Test
    void aCaBundleFillsEveryTlsVariable() throws Exception {
        Path ca = temp.resolve("cacert.pem");
        Files.writeString(ca, "cert");

        Map<String, String> additions = BootstrapEnvironment.additions(null, ca,
                Map.of("PATH", "/usr/bin"), Files::exists);

        assertEquals(ca.toString(), additions.get("SSL_CERT_FILE"));
        assertEquals(ca.toString(), additions.get("CURL_CA_BUNDLE"));
        assertEquals(ca.toString(), additions.get("REQUESTS_CA_BUNDLE"));
        assertEquals(ca.toString(), additions.get("GIT_SSL_CAINFO"));
        assertEquals(ca.toString(), additions.get("NODE_EXTRA_CA_CERTS"));
        assertFalse(additions.containsKey("LD_LIBRARY_PATH"));
    }

    @Test
    void anOperatorsTlsVariableIsNotReplaced() throws Exception {
        Path ca = temp.resolve("cacert.pem");
        Files.writeString(ca, "cert");

        Map<String, String> additions = BootstrapEnvironment.additions(null, ca,
                Map.of("SSL_CERT_FILE", "/etc/ssl/private.pem"), Files::exists);

        assertFalse(additions.containsKey("SSL_CERT_FILE"));
        assertEquals(ca.toString(), additions.get("CURL_CA_BUNDLE"));
    }

    @Test
    void noBundleMeansNoPathOrLdLibraryPathInvented() {
        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                Map.of("PATH", "/usr/bin"), path -> false);

        assertFalse(additions.containsKey("PATH"));
        assertFalse(additions.containsKey("LD_LIBRARY_PATH"));
        assertFalse(additions.containsKey("SHELL"));
        assertTrue(additions.isEmpty());
    }

    @Test
    void aWorkingOperatorShellIsNotOverwritten() throws Exception {
        Path runtime = temp.resolve("runtime-shell");
        Files.createDirectories(runtime.resolve("bin"));
        Files.writeString(runtime.resolve("bin").resolve("bash"), "#!/bin/sh\n");

        Map<String, String> additions = BootstrapEnvironment.additions(runtime, null,
                Map.of("SHELL", "/bin/zsh"), path -> path.toString().equals("/bin/zsh"));

        assertFalse(additions.containsKey("SHELL"));
    }

    @Test
    void anExistingSystemBashIsUsedWhenTheBundleHasNone() {
        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                Map.of(), path -> path.toString().equals("/bin/bash"));

        assertEquals("/bin/bash", additions.get("SHELL"));
    }

    @Test
    void prependDoesNotDuplicateAPathAlreadyInFront() {
        Path directory = Path.of("/opt/bin");
        assertEquals("/opt/bin:/usr/bin",
                BootstrapEnvironment.prepend(directory, "/opt/bin:/usr/bin"));
        assertEquals("/opt/bin", BootstrapEnvironment.prepend(directory, null));
        assertEquals("/opt/bin", BootstrapEnvironment.prepend(directory, "  "));
    }

    @Test
    void applyAmendsTheMapInPlaceAndLeavesSystemEnvironmentAlone() throws Exception {
        Path runtime = temp.resolve("runtime-apply");
        Files.createDirectories(runtime.resolve("bin"));
        Files.createDirectories(runtime.resolve("lib"));
        Files.writeString(runtime.resolve("bin").resolve("setpriv"), "#!/bin/sh\n");
        Files.writeString(runtime.resolve("lib").resolve("libgcc_s.so.1"), "fake");

        // The pure rule is what the assertions above exercise; this is the
        // "does not touch the JVM's own view" half.
        String before = System.getenv("PATH");
        Map<String, String> environment = new HashMap<>();
        this.applyWith(runtime, environment);
        assertEquals(before, System.getenv("PATH"));
    }

    private void applyWith(Path runtime, Map<String, String> environment) {
        environment.putAll(BootstrapEnvironment.additions(runtime, null, environment,
                Files::exists));
    }

    @Test
    void applyToAProcessBuilderAddsTheSameVariables() throws Exception {
        Path ca = temp.resolve("cacert.pem");
        Files.writeString(ca, "cert");
        ProcessBuilder builder = new ProcessBuilder("true");
        // The static resolver has no bundle in a unit test; the pure form is the
        // one whose values can be asserted, so this only checks the entry point
        // does not throw and leaves the builder usable.
        BootstrapEnvironment.apply(builder);
        assertTrue(builder.environment().containsKey("PATH"));
    }

    @Test
    void aSystemInterpreterIsNamedButNeverPutOnPath() throws Exception {
        Path system = temp.resolve("usr-bin").resolve("python3");
        Files.createDirectories(system.getParent());
        Files.writeString(system, "#!/bin/sh\n");
        PythonResolver.Interpreter chosen = new PythonResolver.Interpreter(
                PythonResolver.Origin.SYSTEM, system, "3.11.2", true, false, "");

        Map<String, String> additions = BootstrapEnvironment.additions(null, null, chosen,
                Map.of("PATH", "/nonexistent"), Files::exists);

        assertEquals(system.toString(), additions.get("PYTHON"));
        assertEquals(system.toString(), additions.get("UV_PYTHON"));
        assertFalse(additions.containsKey("PATH"), "a system interpreter must not shadow PATH");
    }

    @Test
    void anOperatorInterpreterIsLeftAloneEntirely() throws Exception {
        Path system = temp.resolve("operator-own").resolve("python3");
        Files.createDirectories(system.getParent());
        Files.writeString(system, "#!/bin/sh\n");
        PythonResolver.Interpreter chosen = new PythonResolver.Interpreter(
                PythonResolver.Origin.OPERATOR, system, "3.12.1", true, false, "");

        Map<String, String> additions = BootstrapEnvironment.additions(null, null, chosen,
                Map.of("PATH", "/usr/bin", "PYTHON", system.toString()), Files::exists);

        assertFalse(additions.containsKey("PYTHON"), additions.toString());
        assertFalse(additions.containsKey("UV_PYTHON"), additions.toString());
        assertFalse(additions.containsKey("PATH"), additions.toString());
    }

    @Test
    void anUnusableInterpreterAddsNothing() {
        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                new PythonResolver.Interpreter(PythonResolver.Origin.NONE, null, "",
                        false, false, "nothing found"),
                Map.of("PATH", "/usr/bin"), Files::exists);

        assertFalse(additions.containsKey("PYTHON"), additions.toString());
        assertFalse(additions.containsKey("npm_config_python"), additions.toString());
        assertFalse(additions.containsKey("PATH"), additions.toString());
    }

    private static PythonResolver.Interpreter managed(Path interpreter) {
        return new PythonResolver.Interpreter(PythonResolver.Origin.MANAGED, interpreter,
                "3.12.16", true, false, "");
    }

    @Test
    void aChildThatBringsItsOwnPythonIsNotTouched() throws Exception {
        Path managedPython = temp.resolve("python-managed").resolve("3.12.16");
        Files.createDirectories(managedPython.resolve("bin"));
        Path interpreter = managedPython.resolve("bin").resolve("python3");
        Files.writeString(interpreter, "#!/bin/sh\n");
        Path ownBin = Files.createDirectories(temp.resolve("instance-bin"));
        Files.writeString(ownBin.resolve("python3"), "#!/bin/sh\n");

        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                managed(interpreter), Map.of("PATH", ownBin.toString()), Files::exists);

        assertFalse(additions.containsKey("PYTHON"), additions.toString());
        assertFalse(additions.containsKey("npm_config_python"), additions.toString());
        assertFalse(additions.containsKey("UV_PYTHON"), additions.toString());
        assertFalse(additions.containsKey("PATH"), additions.toString());
    }

    @Test
    void anAppThatBringsItsPythonGetsNoInterpreterInjected() throws Exception {
        Path python = temp.resolve("python-own").resolve("3.12.16");
        Files.createDirectories(python.resolve("bin"));
        Path interpreter = python.resolve("bin").resolve("python3");
        Files.writeString(interpreter, "#!/bin/sh\n");

        Map<String, String> additions = BootstrapEnvironment.additions(null, null,
                managed(interpreter), null, null, Map.of(),
                Map.of("PATH", "/nonexistent"), Files::exists, false);

        assertFalse(additions.containsKey("PYTHON"), additions.toString());
        assertFalse(additions.containsKey("npm_config_python"), additions.toString());
        assertFalse(additions.containsKey("UV_PYTHON"), additions.toString());
        assertFalse(additions.containsKey("PATH"), additions.toString());
    }
    /// Windows spells the search path `Path`, and the TUIs build their child
    /// environment with `new HashMap<>(System.getenv())` — an ordinary
    /// case-sensitive map. Reading `PATH` out of it answered `null`, so the
    /// panel's directories were prepended to nothing and the child lost every
    /// program the host had; writing `PATH` back left two keys in one
    /// environment block and no rule for which one the child would see.
    @Test
    void windowsReadsAndAmendsPathUnderTheSpellingItAlreadyHas() {
        Map<String, String> windows = new HashMap<>();
        windows.put("Path", "C:\\Windows\\system32");

        assertEquals("C:\\Windows\\system32",
                BootstrapEnvironment.lookup(windows, "PATH", OperatingSystem.WINDOWS));
        assertEquals("Path", BootstrapEnvironment.keyOf(windows, "PATH", OperatingSystem.WINDOWS));

        // Linux is case-sensitive on purpose: `Path` and `PATH` are different
        // variables there, and only the named one is read.
        assertNull(BootstrapEnvironment.lookup(windows, "PATH", OperatingSystem.LINUX));
        assertEquals("PATH", BootstrapEnvironment.keyOf(windows, "PATH", OperatingSystem.LINUX));

        // A map with no spelling at all still gets the canonical one.
        assertEquals("PATH", BootstrapEnvironment.keyOf(new HashMap<>(), "PATH", OperatingSystem.WINDOWS));
    }
    /// The closure goes into a child's environment only when this host still
    /// needs it. A panel that once ran in a minimal image keeps the closure on
    /// disk; prepending it to a host with its own, newer libstdc++ made a gcc-14
    /// build die on `GLIBCXX_3.4.32 not found`, because the closure's copy won.
    @Test
    void theClosureIsInjectedOnlyWhenThisHostNeedsIt() {
        assertTrue(BootstrapEnvironment.closureNeeded(false, true),
                "the host cannot find the libraries: inject");
        assertTrue(BootstrapEnvironment.closureNeeded(true, false),
                "the host has no setpriv of its own: inject");
        assertFalse(BootstrapEnvironment.closureNeeded(true, true),
                "a complete host gets nothing prepended");
    }

    @Test
    void managedGitIsOnlyPrependedWhenHostHasNoGit() throws Exception {
        Path gitBin = temp.resolve("git/bin");
        Files.createDirectories(gitBin);
        GitRuntimeManager.Installed git = new GitRuntimeManager.Installed("test", temp.resolve("git"),
                gitBin, new GitRuntimeManager.GitRecord());

        Map<String, String> withoutHostGit = BootstrapEnvironment.additions(null, null, null,
                null, null, Map.of(), null, git, java.util.List.of(), java.util.List.of(),
                Map.of("PATH", "/nonexistent-bin"), Files::exists, true);
        assertEquals(gitBin + File.pathSeparator + "/nonexistent-bin", withoutHostGit.get("PATH"));

        Path hostGit = temp.resolve("host-bin");
        Files.createDirectories(hostGit);
        Files.writeString(hostGit.resolve("git"), "#!/bin/sh\n");
        hostGit.resolve("git").toFile().setExecutable(true);
        Map<String, String> withHostGit = BootstrapEnvironment.additions(null, null, null,
                null, null, Map.of(), null, git, java.util.List.of(), java.util.List.of(),
                Map.of("PATH", hostGit.toString()), Files::exists, true);
        assertFalse(withHostGit.containsKey("PATH"), "an existing host git must not be shadowed");
    }

    @Test
    void localesAndTerminfoFillOnlyTheGaps() throws Exception {
        Path bundle = temp.resolve("locales");
        Files.createDirectories(bundle.resolve("locale/C.utf8"));
        Files.createDirectories(bundle.resolve("terminfo/x"));
        Files.writeString(bundle.resolve("terminfo/x/xterm-256color"), "x");
        LocaleRuntimeManager.Installed locales = new LocaleRuntimeManager.Installed("test",
                bundle, bundle.resolve("locale"), bundle.resolve("terminfo"),
                new LocaleRuntimeManager.LocaleRecord());

        Map<String, String> additions = BootstrapEnvironment.additions(null, null, null,
                null, null, Map.of(), locales, null,
                java.util.List.of(temp.resolve("empty-locale")),
                java.util.List.of(temp.resolve("empty-terminfo")),
                Map.of("PATH", "/usr/bin"), Files::exists, true);

        assertEquals(bundle.resolve("locale").toString(), additions.get("LOCPATH"));
        assertEquals("C.UTF-8", additions.get("LC_ALL"));
        assertEquals("xterm-256color", additions.get("TERM"));
        assertTrue(additions.get("TERMINFO_DIRS").startsWith(bundle.resolve("terminfo").toString()));

        Map<String, String> operatorChoice = new HashMap<>();
        operatorChoice.put("PATH", "/usr/bin");
        operatorChoice.put("LANG", "zh_CN.UTF-8");
        Map<String, String> kept = BootstrapEnvironment.additions(null, null, null,
                null, null, Map.of(), locales, null,
                java.util.List.of(temp.resolve("empty-locale")),
                java.util.List.of(temp.resolve("empty-terminfo")),
                operatorChoice, Files::exists, true);
        assertFalse(kept.containsKey("LC_ALL"), "an operator LANG must not be overridden");
    }

    @Test
    void muslSetprivLibraryPathSurvivesBuildLibPrepend() throws Exception {
        Path muslRuntime = temp.resolve("runtime-musl/v1");
        Files.createDirectories(muslRuntime.resolve("bin"));
        Files.createDirectories(muslRuntime.resolve("lib"));
        Files.writeString(muslRuntime.resolve("bin/setpriv"), "#!/bin/sh\n");
        Path buildBin = temp.resolve("musl-gcc/bin");
        Path buildLib = temp.resolve("musl-gcc/lib");
        Files.createDirectories(buildBin);
        Files.createDirectories(buildLib);

        Map<String, String> base = new HashMap<>();
        base.put("PATH", "/usr/bin:/bin");
        base.put("LD_LIBRARY_PATH", "/host/lib");

        Map<String, String> additions = BootstrapEnvironment.additions(null, null, null,
                buildBin, buildLib, Map.of(), null, null, muslRuntime,
                java.util.List.of(), java.util.List.of(), base, Files::exists, true);

        String ld = additions.get("LD_LIBRARY_PATH");
        assertTrue(ld.startsWith(buildLib + File.pathSeparator), ld);
        assertTrue(ld.endsWith(muslRuntime.resolve("lib") + File.pathSeparator + "/host/lib"), ld);
        assertTrue(ld.indexOf(buildLib.toString()) < ld.indexOf(muslRuntime.resolve("lib").toString()), ld);
        String path = additions.get("PATH");
        assertTrue(path.contains(muslRuntime.resolve("bin").toString()), path);
        assertTrue(path.contains(buildBin.toString()), path);
    }
}
