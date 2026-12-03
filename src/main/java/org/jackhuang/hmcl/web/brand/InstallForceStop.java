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
package org.jackhuang.hmcl.web.brand;

import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.web.task.TaskService;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The "force stop" behind the developer page: cancel every install in flight, then kill the
/// installers a cancel cannot reach.
///
/// Three layers, because each covers a different age of process:
///
/// 1. [TaskService#cancel] sets the flag and interrupts the worker — enough for work between
///    steps, not for a program blocked on a socket read.
/// 2. [org.jackhuang.hmcl.dsh.DshCommand#stopRunning] kills the children registered through
///    [org.jackhuang.hmcl.dsh.DshCommand#track] — everything started since that registration
///    exists.
/// 3. A sweep of the brands tree. This is the only layer that reaches an installer started by a
///    **previous** panel process, which is the case that motivated the feature (2026-11-30: a
///    `uv` from an earlier boot held the install lock for an hour).
///
/// Whatever survives all three is returned with its pid, name and command line: on Windows the
/// sweep is weaker — the JDK often cannot read another process's command line — and telling the
/// operator "end pid 2264 (`uv`) in Task Manager" beats claiming the stop worked.
@NotNullByDefault
public final class InstallForceStop {

    private InstallForceStop() {
    }

    /// One process that is still running after the stop, in the shape a person can act on.
    ///
    /// @param pid     the process id
    /// @param name    the executable's file name, for "find this in Task Manager"
    /// @param command its command line, truncated
    public record Survivor(long pid, String name, String command) {
    }

    /// What a force stop did, including what it could not do.
    ///
    /// @param cancelled  task ids whose cancel flag was set
    /// @param killed     pids the sweep signalled
    /// @param survivors  installers still alive afterwards
    /// @param cleaned    half-installed release directories removed
    public record Result(List<String> cancelled, List<Long> killed, List<Survivor> survivors,
                         List<String> cleaned) {
    }

    /// The executable names a brand install runs under. The sweep only ever considers these, so a
    /// `tail -f` or an `rsync` that happens to mention the same directory is left alone —
    /// [org.jackhuang.hmcl.util.ProcessTree#killReferencing] matches any command line, which is
    /// why it is Windows-only.
    private static final Set<String> INSTALLERS = Set.of(
            "uv", "uv.exe",
            "pip", "pip.exe", "pip3", "pip3.exe",
            "python", "python3", "python.exe", "python3.exe",
            "node", "node.exe",
            "npm", "npm.cmd", "npm.exe",
            "pnpm", "pnpm.cmd", "pnpm.exe");

    /// Terminal states a task never leaves; anything else is still work in flight.
    private static final Set<String> TERMINAL = Set.of("done", "failed", "cancelled");

    /// The install tasks that are still in flight, newest last.
    ///
    /// @param tasks the task registry
    /// @return the live installs
    public static List<TaskService.TaskInfo> installs(TaskService tasks) {
        List<TaskService.TaskInfo> live = new ArrayList<>();
        for (TaskService.TaskInfo info : tasks.list()) {
            if ("install".equals(info.kind()) && !TERMINAL.contains(info.state())) {
                live.add(info);
            }
        }
        return live;
    }

    /// Cancels every install in flight, sweeps the brands tree, and reports what is left.
    ///
    /// @param tasks      the task registry
    /// @param brandsRoot `<data>/brands`
    /// @param cleanup    whether to remove half-installed release directories
    /// @return the outcome
    public static Result stop(TaskService tasks, Path brandsRoot, boolean cleanup) {
        List<String> cancelled = new ArrayList<>();
        for (TaskService.TaskInfo info : installs(tasks)) {
            if (tasks.cancel(info.id())) {
                cancelled.add(info.id());
            }
        }

        LinkedHashSet<Long> killed = new LinkedHashSet<>();
        for (ProcessHandle victim : matching(brandsRoot, true)) {
            long pid = victim.pid();
            victim.destroy();
            try {
                victim.onExit().get(2, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                victim.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                victim.destroyForcibly();
            } catch (ExecutionException e) {
                // Already gone: nothing to force.
            }
            killed.add(pid);
        }

        List<Survivor> survivors = new ArrayList<>();
        for (ProcessHandle handle : matching(brandsRoot, false)) {
            String command = handle.info().commandLine().orElse("");
            survivors.add(new Survivor(handle.pid(),
                    handle.info().command().map(InstallForceStop::baseName).orElse("?"),
                    command.length() > 200 ? command.substring(0, 200) + "…" : command));
        }

        List<String> cleaned = cleanup ? cleanHalfInstalled(brandsRoot) : List.of();

        LOG.warning("force stop: cancelled " + cancelled.size() + " install task(s), killed "
                + killed.size() + " process(es), " + survivors.size() + " survivor(s), cleaned "
                + cleaned.size() + " path(s)");
        for (Survivor survivor : survivors) {
            LOG.warning("force stop survivor: pid " + survivor.pid() + " (" + survivor.name()
                    + ") " + survivor.command());
        }
        return new Result(cancelled, new ArrayList<>(killed), survivors, cleaned);
    }

    /// Installers whose command line or working directory points into the brands tree.
    ///
    /// The working directory is the better signal where the OS offers it: it is a fact about the
    /// process rather than a substring of its arguments, so it cannot match a `tail -f` that was
    /// merely told to watch a log there.
    ///
    /// @param brandsRoot the tree to search
    /// @param aliveOnly  whether to keep only processes that are still alive
    /// @return the matching handles, self and ancestors excluded
    private static List<ProcessHandle> matching(Path brandsRoot, boolean aliveOnly) {
        String needle = brandsRoot.toAbsolutePath().normalize().toString();
        Set<Long> ours = new LinkedHashSet<>();
        for (ProcessHandle handle = ProcessHandle.current(); handle != null;
                handle = handle.parent().orElse(null)) {
            ours.add(handle.pid());
        }
        List<ProcessHandle> found = new ArrayList<>();
        ProcessHandle.allProcesses().forEach(handle -> {
            if (ours.contains(handle.pid())) {
                return;
            }
            if (!handle.info().command().map(InstallForceStop::baseName)
                    .filter(INSTALLERS::contains).isPresent()) {
                return;
            }
            if (aliveOnly && !handle.isAlive()) {
                return;
            }
            if (mentions(handle, needle) || workingDirectoryInside(handle.pid(), needle)) {
                found.add(handle);
            }
        });
        return found;
    }

    private static boolean mentions(ProcessHandle handle, String needle) {
        Optional<String> command = handle.info().commandLine();
        return command.isPresent() && command.get().contains(needle);
    }

    /// Whether the process's working directory is inside `needle`.
    ///
    /// Linux only in practice: `/proc/<pid>/cwd` is the exact answer, and on other platforms the
    /// file does not exist (the command-line test is the fallback there).
    private static boolean workingDirectoryInside(long pid, String needle) {
        try {
            Path cwd = Files.readSymbolicLink(Path.of("/proc", Long.toString(pid), "cwd"));
            return cwd.toString().startsWith(needle);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static String baseName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /// Removes release directories that never finished installing.
    ///
    /// A complete install ends with `install.json` (see `BrandInstaller#writeInstallJson`), so a
    /// directory without one is a half-installed tree — exactly what the next attempt deletes
    /// anyway. `cache/uv` is deliberately untouched: it is shared, and it is what makes a retry
    /// cheap.
    ///
    /// @param brandsRoot `<data>/brands`
    /// @return the paths removed
    private static List<String> cleanHalfInstalled(Path brandsRoot) {
        List<String> removed = new ArrayList<>();
        if (!Files.isDirectory(brandsRoot)) {
            return removed;
        }
        try (var brands = Files.list(brandsRoot)) {
            for (Path brand : brands.toList()) {
                Path releases = brand.resolve("releases");
                if (!Files.isDirectory(releases)) {
                    continue;
                }
                try (var versions = Files.list(releases)) {
                    for (Path version : versions.toList()) {
                        if (!Files.isDirectory(version)
                                || Files.exists(version.resolve("install.json"))) {
                            continue;
                        }
                        FileUtils.deleteDirectoryQuietly(version);
                        if (!Files.exists(version)) {
                            removed.add(version.toString());
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOG.warning("force stop: could not walk " + brandsRoot, e);
        }
        return removed;
    }
}
