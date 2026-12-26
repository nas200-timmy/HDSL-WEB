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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.eclipse.jgit.lib.Repository;
import org.hdsl.rescue.core.GitPolicy;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// The system `git` executable behind the `Git` tool's default backend.
///
/// The agent's own JGit ([GitTool]) works with no git installed, but JGit is
/// the fallback, not the default: a real `git` brings hooks, the repository
/// and global config an operator already set up, credential helpers, SSH
/// remotes, submodules and the same behaviour every git user expects. So the
/// tool probes for a runnable `git` first and only falls back to JGit when
/// there is none (the trimmed-container / BusyBox case).
///
/// Everything here goes through the same child-process boundary as `Bash`:
/// argv wrapped by [ToolContext#wrapCommand] (uid drop), the same minimal
/// environment, no credential prompts (`GIT_TERMINAL_PROMPT=0`, non-interactive
/// SSH), a timeout, and the process tree killed on cancel.
@NotNullByDefault
final class SystemGit {

    /// A runnable system git: its path and the `--version` line it printed.
    record Found(String executable, String version) {
        /// The bare version number (`git version 2.47.3` → `2.47.3`).
        String number() {
            String v = version;
            int idx = v.toLowerCase(Locale.ROOT).indexOf("version ");
            if (idx >= 0) {
                v = v.substring(idx + "version ".length()).trim();
            }
            return v;
        }
    }

    /// One finished git invocation: merged stdout/stderr and the exit code.
    record Result(int exit, String output) {
    }

    private static final int MAX_OUTPUT = 200_000;
    private static final long PROBE_TTL_MS = 30_000;

    private static volatile @Nullable Found cachedFound;
    private static volatile String cachedPathKey = "";
    private static volatile long cachedAtMs;

    private SystemGit() {
    }

    /// Whether a runnable system git exists, cached briefly (a probe costs one
    /// `git --version`), or null when there is none.
    static @Nullable Found probe(ToolContext ctx) {
        String pathKey = System.getenv("PATH");
        long now = System.currentTimeMillis();
        if (cachedAtMs != 0 && now - cachedAtMs < PROBE_TTL_MS
                && java.util.Objects.equals(cachedPathKey, pathKey)) {
            return cachedFound;
        }
        Found found = find(ctx);
        cachedFound = found;
        cachedPathKey = pathKey;
        cachedAtMs = now;
        return found;
    }

    /// Drops the cached probe result. For tests that change what the host's
    /// `wrapCommand` makes of a command line (simulating a machine without
    /// git) inside one JVM.
    static void clearProbeCache() {
        cachedFound = null;
        cachedAtMs = 0;
    }

    /// The JGit version inside this jar. Read from the bundled Maven metadata,
    /// not `Package#getImplementationVersion` — in the shaded panel jar every
    /// package reports the panel's own version.
    static String jgitVersion() {
        try (InputStream in = SystemGit.class.getResourceAsStream(
                "/META-INF/maven/org.eclipse.jgit/org.eclipse.jgit/pom.properties")) {
            if (in != null) {
                java.util.Properties props = new java.util.Properties();
                props.load(in);
                String version = props.getProperty("version", "").trim();
                if (!version.isEmpty()) {
                    return version;
                }
            }
        } catch (IOException ignored) {
        }
        return "unknown";
    }

    private static @Nullable Found find(ToolContext ctx) {
        for (String exe : candidates()) {
            try {
                Result r = run(ctx, ctx.workspace(), null, exe, List.of("--version"), 10);
                if (r.exit == 0 && r.output.trim().toLowerCase(Locale.ROOT).startsWith("git version")) {
                    return new Found(exe, r.output.trim());
                }
            } catch (IOException | ToolException ignored) {
            }
        }
        return null;
    }

    /// `git` on PATH first, then the usual absolute locations. Mirrors what
    /// `Bash` sees (it inherits the same PATH), so `which git` and the tool
    /// never disagree.
    private static List<String> candidates() {
        List<String> names = isWindows() ? List.of("git.exe", "git.cmd") : List.of("git");
        List<String> out = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path != null && !path.isBlank()) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (dir.isBlank()) {
                    continue;
                }
                for (String name : names) {
                    try {
                        Path candidate = Path.of(dir).resolve(name);
                        if (Files.isRegularFile(candidate) && (isWindows() || Files.isExecutable(candidate))) {
                            addIfAbsent(out, candidate.toString());
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        for (String fallback : isWindows()
                ? List.of("C:\\Program Files\\Git\\cmd\\git.exe", "C:\\Program Files\\Git\\bin\\git.exe")
                : List.of("/usr/bin/git", "/usr/local/bin/git", "/bin/git", "/opt/homebrew/bin/git")) {
            Path candidate = Path.of(fallback);
            if (Files.isRegularFile(candidate) && (isWindows() || Files.isExecutable(candidate))) {
                addIfAbsent(out, candidate.toString());
            }
        }
        return out;
    }

    private static void addIfAbsent(List<String> list, String value) {
        if (!list.contains(value)) {
            list.add(value);
        }
    }

    // ------------------------------------------------------------------ actions

    /// Runs one `Git` tool action through the system git. `repo` is the JGit
    /// handle [GitTool] already validated (workspace containment, work tree
    /// root), used for the working directory and the repository-relative paths.
    static String execute(Found found, String action, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        return switch (action) {
            case "status" -> status(found, ctx, repo);
            case "diff" -> diff(found, args, ctx, repo);
            case "log" -> log(found, args, ctx, repo);
            case "show" -> show(found, args, ctx, repo);
            case "ls-files" -> lsFiles(found, args, ctx, repo);
            case "rev-parse" -> revParse(found, args, ctx, repo);
            case "tag" -> tags(found, ctx, repo);
            case "remote" -> remotes(found, ctx, repo);
            case "ls-remote" -> lsRemote(found, args, ctx, repo);
            case "reflog" -> reflog(found, args, ctx, repo);
            case "rev-list" -> revList(found, args, ctx, repo);
            case "merge-base" -> mergeBase(found, args, ctx, repo);
            case "branch" -> branch(found, args, ctx, repo);
            case "add" -> add(found, args, ctx, repo);
            case "commit" -> commit(found, args, ctx, repo);
            case "checkout" -> checkout(found, args, ctx, repo);
            case "reset" -> reset(found, args, ctx, repo);
            case "push" -> push(found, args, ctx, repo);
            case "fetch" -> fetch(found, args, ctx, repo);
            case "pull" -> pull(found, args, ctx, repo);
            case "merge" -> merge(found, args, ctx, repo);
            case "rebase" -> rebase(found, args, ctx, repo);
            case "cherry-pick" -> cherryPick(found, args, ctx, repo);
            case "stash" -> stash(found, args, ctx, repo);
            case "rm" -> rm(found, args, ctx, repo);
            case "mv" -> mv(found, args, ctx, repo);
            default -> throw new ToolException("unsupported action: " + action);
        };
    }

    static String init(Found found, ToolContext ctx, Path dir) throws ToolException, IOException {
        if (!Files.isDirectory(dir)) {
            throw new ToolException("not a directory: " + dir);
        }
        runOk(found, ctx, dir, dir, List.of("init", "-q"), "init");
        // JGit's init names the first branch `main`; the system git's default
        // depends on config and version, so point HEAD there explicitly.
        try {
            run(found, ctx, dir, dir, List.of("symbolic-ref", "HEAD", "refs/heads/main"), 15);
        } catch (IOException | ToolException ignored) {
        }
        return "initialized empty git repository at " + dir.resolve(".git").toAbsolutePath();
    }

    /// Clones `url` into `dir` (absolute, inside the workspace). Runs from the
    /// workspace so the child cwd always exists; git creates the target and
    /// its parents. `branch` may be a branch or tag; `depth>0` is shallow.
    static String clone(Found found, ToolContext ctx, Path dir, String url,
                        @Nullable String branch, int depth) throws ToolException, IOException {
        List<String> argv = new ArrayList<>(List.of("clone", "--quiet"));
        if (branch != null) {
            argv.add("--branch");
            argv.add(branch);
        }
        if (depth > 0) {
            argv.add("--depth");
            argv.add(String.valueOf(depth));
        }
        // git ignores --depth for plain local paths (hardlink clone); file://
        // forces the transport so shallow works for local sources too.
        String effectiveUrl = depth > 0 && java.nio.file.Files.isDirectory(java.nio.file.Path.of(url))
                ? "file://" + java.nio.file.Path.of(url).toAbsolutePath().normalize()
                : url;
        argv.add(effectiveUrl);
        argv.add(dir.toString());
        Result result = run(found, ctx, ctx.workspace(), null, argv, 300);
        if (result.exit() != 0) {
            throw new ToolException("git clone failed: " + firstLines(result.output())
                    + "\n(a local path or an anonymous https remote works; the tool never prompts "
                    + "for credentials, and SSH runs with BatchMode=yes)");
        }
        String head = run(found, ctx, dir, dir,
                List.of("log", "-1", "--abbrev=8", "--format=%h %s"), 15).output().strip();
        Result branchResult = run(found, ctx, dir, dir, List.of("symbolic-ref", "--short", "-q", "HEAD"), 15);
        String branchName = branchResult.exit() == 0 && !branchResult.output().isBlank()
                ? branchResult.output().strip() : "(detached HEAD)";
        return "cloned " + url + " into " + dir + "\nHEAD: " + (head.isEmpty() ? "(no commits)" : head)
                + "\nbranch: " + branchName;
    }

    private static String status(Found found, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        Result porcelain = runOk(found, ctx, cwd, root,
                List.of("status", "--porcelain=v1", "--branch"), "status");
        String branch = null;
        List<String> staged = new ArrayList<>();
        List<String> unstaged = new ArrayList<>();
        List<String> untracked = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();
        for (String line : porcelain.output().split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("## ")) {
                branch = parseBranchLine(line.substring(3));
                continue;
            }
            if (line.startsWith("?? ")) {
                untracked.add(line.substring(3));
                continue;
            }
            if (line.startsWith("!! ") || line.length() < 4) {
                continue;
            }
            String x = line.substring(0, 1);
            String y = line.substring(1, 2);
            String path = line.substring(3);
            if (isConflict(x, y)) {
                conflicts.add(path);
                continue;
            }
            switch (x) {
                case "A", "M", "D", "R", "C" -> staged.add(x + " " + path);
                default -> {
                }
            }
            switch (y) {
                case "M", "D", "A" -> unstaged.add(y + " " + path);
                default -> {
                }
            }
        }
        StringBuilder out = new StringBuilder();
        out.append("repo: ").append(root).append('\n');
        out.append("branch: ").append(branch == null ? GitTool.branchLabel(repo) : branch).append('\n');
        String tracking = trackingLine(found, ctx, cwd, root);
        if (tracking != null) {
            out.append(tracking).append('\n');
        }
        out.append("HEAD: ").append(headSummary(found, ctx, cwd, root)).append('\n');
        String state = GitTool.inProgressState(repo);
        if (state != null) {
            out.append("state: ").append(state).append('\n');
        }
        if (staged.isEmpty() && unstaged.isEmpty() && untracked.isEmpty() && conflicts.isEmpty()) {
            out.append("working tree clean");
            return out.toString();
        }
        if (!staged.isEmpty()) {
            out.append("staged (index vs HEAD):\n  ").append(String.join("\n  ", sorted(staged))).append('\n');
        }
        if (!unstaged.isEmpty()) {
            out.append("unstaged (working tree vs index):\n  ")
                    .append(String.join("\n  ", sorted(unstaged))).append('\n');
        }
        if (!untracked.isEmpty()) {
            out.append("untracked:\n  ").append(String.join("\n  ", sorted(untracked))).append('\n');
        }
        if (!conflicts.isEmpty()) {
            out.append("conflicts:\n  ").append(String.join("\n  ", sorted(conflicts))).append('\n');
        }
        return ToolSupport.bound(out.toString().stripTrailing(), 8000);
    }

    private static String parseBranchLine(String rest) {
        String text = rest.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("no commits yet on ")) {
            return text.substring("no commits yet on ".length()).trim();
        }
        if (lower.startsWith("initial commit on ")) {
            return text.substring("initial commit on ".length()).trim();
        }
        if (lower.startsWith("head (no branch)") || lower.equals("head (detached)")) {
            return "(detached HEAD)";
        }
        if (lower.startsWith("head detached")) {
            return "(detached HEAD)";
        }
        int dots = text.indexOf("...");
        if (dots >= 0) {
            text = text.substring(0, dots);
        }
        int space = text.indexOf(' ');
        if (space >= 0) {
            text = text.substring(0, space);
        }
        return text.trim();
    }

    private static boolean isConflict(String x, String y) {
        String xy = x + y;
        return switch (xy) {
            case "DD", "AU", "UD", "UA", "DU", "AA", "UU" -> true;
            default -> false;
        };
    }

    private static String diff(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        boolean staged = ToolSupport.boolOr(args, "staged", false);
        String only = GitTool.optionalRepoPath(repo, args, ctx);
        List<String> argv = new ArrayList<>(List.of("diff"));
        if (staged) {
            argv.add("--cached");
        }
        if (only != null) {
            argv.add("--");
            argv.add(only);
        }
        String text = runOk(found, ctx, workDir(repo), repoRoot(repo), argv, "diff").output();
        if (text.isBlank()) {
            return "no " + (staged ? "staged " : "working tree ") + "changes"
                    + (only != null ? " for " + only : "") + " (untracked files need action=add or Read)";
        }
        if (ToolSupport.boolOr(args, "stat", false)) {
            return GitTool.diffStat(text);
        }
        return ToolSupport.bound(text, 12_000);
    }

    private static String log(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        int limit = Math.max(1, Math.min(50, ToolSupport.intOr(args, "limit", 10)));
        boolean oneline = ToolSupport.boolOr(args, "oneline", false);
        String only = GitTool.optionalRepoPath(repo, args, ctx);
        List<String> argv = new ArrayList<>(List.of("log", "-n", String.valueOf(limit), "--abbrev=8",
                "--date=format:%Y-%m-%d %H:%M",
                oneline ? "--format=format:%h %ad %an %s" : "--format=format:%h %ad %an%n%B%x00"));
        if (only != null) {
            argv.add("--");
            argv.add(only);
        }
        Result result = run(found, ctx, workDir(repo), repoRoot(repo), argv, 30);
        if (result.exit() != 0) {
            String out = result.output();
            if (out.contains("does not have any commits") || out.contains("unknown revision")) {
                return "no commits yet (branch " + GitTool.branchLabel(repo) + ")";
            }
            throw new ToolException("git log failed: " + firstLines(out));
        }
        if (oneline) {
            List<String> lines = new ArrayList<>();
            for (String line : result.output().split("\n")) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty()) {
                    lines.add(trimmed);
                }
            }
            return lines.isEmpty() ? "no commits matched"
                    : ToolSupport.bound(String.join("\n", lines), 8000);
        }
        List<String> entries = new ArrayList<>();
        for (String chunk : result.output().split("\0")) {
            String entry = chunk.strip();
            if (!entry.isEmpty()) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty()) {
            return "no commits matched";
        }
        return ToolSupport.bound(String.join("\n\n", entries), 8000);
    }

    /// Commit details (`ref` default HEAD, optional path to limit the diff) or
    /// the content of a file at a revision when `ref` is a `REV:path` spec.
    private static String show(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String ref = safeTextArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        if (ref.contains(":")) {
            Result type = run(found, ctx, cwd, root, List.of("cat-file", "-t", ref), 15);
            if (type.exit() != 0) {
                throw new ToolException("cannot resolve " + ref + " (use a REV:path spec like HEAD:README.md)");
            }
            String kind = type.output().strip();
            if ("blob".equals(kind)) {
                Result content = runOk(found, ctx, cwd, root, List.of("show", "--no-color", ref), "show");
                String text = content.output();
                return ToolSupport.bound(text.isBlank() ? "(empty file)" : text, 12_000);
            }
            if ("tree".equals(kind)) {
                Result entries = runOk(found, ctx, cwd, root, List.of("ls-tree", ref), "show");
                List<String> names = new ArrayList<>();
                for (String line : entries.output().split("\n")) {
                    int tab = line.indexOf('\t');
                    if (tab < 0) {
                        continue;
                    }
                    String meta = line.substring(0, tab);
                    String name = line.substring(tab + 1);
                    boolean isTree = meta.contains(" tree ");
                    names.add(name + (isTree ? "/" : ""));
                }
                if (names.isEmpty()) {
                    return "(empty tree)";
                }
                return ToolSupport.bound(String.join("\n", sorted(names)), 8000);
            }
            throw new ToolException("cannot show " + ref + ": not a blob or tree");
        }
        String only = GitTool.optionalRepoPath(repo, args, ctx);
        List<String> argv = new ArrayList<>(List.of("show", "--no-color",
                "--date=format:%Y-%m-%d %H:%M",
                "--format=format:commit %H%nauthor %an%ndate %ad%n%n%B"));
        argv.add(ref);
        if (only != null) {
            argv.add("--");
            argv.add(only);
        }
        Result result = run(found, ctx, cwd, root, argv, 30);
        if (result.exit() != 0) {
            String out = result.output();
            if (out.contains("unknown revision") || out.contains("ambiguous argument")
                    || out.contains("bad revision") || out.contains("does not have any commits")) {
                throw new ToolException("cannot resolve " + ref + unresolvedHint(repo));
            }
            throw new ToolException("git show failed: " + firstLines(out));
        }
        return ToolSupport.bound(result.output().stripTrailing(), 14_000);
    }

    /// Tracked files from the index, optionally limited to a path.
    private static String lsFiles(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String only = GitTool.optionalRepoPath(repo, args, ctx);
        List<String> argv = new ArrayList<>(List.of("ls-files"));
        if (only != null) {
            argv.add("--");
            argv.add(only);
        }
        Result result = runOk(found, ctx, workDir(repo), repoRoot(repo), argv, "ls-files");
        List<String> files = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                files.add(trimmed);
            }
        }
        if (files.isEmpty()) {
            return "no tracked files" + (only != null ? " under " + only : "");
        }
        return ToolSupport.bound(String.join("\n", sorted(files)), 8000);
    }

    /// Resolves a revision to its full object id (annotated tags are peeled).
    private static String revParse(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String ref = safeTextArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        Result result = run(found, ctx, workDir(repo), repoRoot(repo),
                List.of("rev-parse", "--verify", "--quiet", ref + "^{}"), 15);
        if (result.exit() != 0) {
            throw new ToolException("cannot resolve " + ref + unresolvedHint(repo));
        }
        return result.output().strip();
    }

    private static String tags(Found found, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Result result = runOk(found, ctx, workDir(repo), repoRoot(repo),
                List.of("for-each-ref", "--format=%(refname:short)", "refs/tags"), "tag");
        List<String> names = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                names.add(trimmed);
            }
        }
        if (names.isEmpty()) {
            return "no tags";
        }
        return ToolSupport.bound("tags:\n  " + String.join("\n  ", sorted(names)), 8000);
    }

    private static String remotes(Found found, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Result result = runOk(found, ctx, workDir(repo), repoRoot(repo), List.of("remote", "-v"), "remote");
        java.util.Map<String, List<String>> fetch = new java.util.TreeMap<>();
        java.util.Map<String, List<String>> push = new java.util.TreeMap<>();
        for (String line : result.output().split("\n")) {
            int tab = line.indexOf('\t');
            if (tab < 0) {
                continue;
            }
            String name = line.substring(0, tab).strip();
            String rest = line.substring(tab + 1).strip();
            boolean isPush = rest.endsWith("(push)");
            String url = (isPush ? rest.substring(0, rest.length() - "(push)".length()) : rest).strip();
            if (isPush) {
                push.computeIfAbsent(name, k -> new ArrayList<>()).add(url);
            } else {
                fetch.computeIfAbsent(name, k -> new ArrayList<>()).add(url);
            }
        }
        if (fetch.isEmpty() && push.isEmpty()) {
            return "no remotes";
        }
        List<String> lines = new ArrayList<>();
        for (String name : sorted(new ArrayList<>(fetch.keySet()))) {
            for (String url : fetch.get(name)) {
                lines.add("  " + name + " " + url);
            }
            for (String url : push.getOrDefault(name, List.of())) {
                if (!fetch.get(name).contains(url)) {
                    lines.add("  " + name + " " + url + " (push)");
                }
            }
        }
        return ToolSupport.bound("remotes:\n" + String.join("\n", sorted(lines)), 8000);
    }

    private static String unresolvedHint(Repository repo) {
        try {
            if (repo.resolve("HEAD") == null) {
                return " (the repository has no commits yet)";
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    private static String branch(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String name = safeTextArg(args, "name");
        boolean force = ToolSupport.boolOr(args, "force", false);
        boolean delete = ToolSupport.boolOr(args, "delete", false);
        boolean all = ToolSupport.boolOr(args, "all", false);
        String contains = safeTextArg(args, "contains");
        String startPoint = safeTextArg(args, "start_point");
        String setUpstream = safeTextArg(args, "set_upstream");
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);

        if (delete) {
            if (name == null) {
                throw new ToolException("name is required with delete=true: the branch to delete");
            }
            Result result = run(found, ctx, cwd, root, List.of("branch", force ? "-D" : "-d", name), 30);
            if (result.exit() != 0) {
                String out = result.output();
                if (out.contains("not fully merged")) {
                    throw new ToolException("branch " + name
                            + " is not fully merged; pass force=true to delete it anyway");
                }
                String lower = out.toLowerCase(Locale.ROOT);
                if (lower.contains("checked out") || lower.contains("cannot delete branch")
                        || lower.contains("used by worktree")) {
                    throw new ToolException("cannot delete the current branch: " + name);
                }
                throw new ToolException("could not delete branch " + name + ": " + firstLines(out));
            }
            return "deleted branch " + name;
        }
        if (setUpstream != null) {
            String branchName = name == null ? currentBranch(found, ctx, cwd, root) : name;
            if (branchName == null || branchName.isBlank()) {
                throw new ToolException("set_upstream needs name=: HEAD is detached");
            }
            int slash = setUpstream.indexOf('/');
            if (slash <= 0 || slash == setUpstream.length() - 1) {
                throw new ToolException("set_upstream must be <remote>/<branch>, e.g. github/main; got: "
                        + setUpstream);
            }
            Result exists = run(found, ctx, cwd, root,
                    List.of("show-ref", "--verify", "--quiet", "refs/heads/" + branchName), 15);
            if (exists.exit() != 0) {
                throw new ToolException("branch does not exist: " + branchName);
            }
            Result remoteRef = run(found, ctx, cwd, root,
                    List.of("show-ref", "--verify", "--quiet", "refs/remotes/" + setUpstream), 15);
            if (remoteRef.exit() != 0) {
                throw new ToolException("remote-tracking branch not found: " + setUpstream
                        + " (fetch the remote first, then set_upstream)");
            }
            Result result = run(found, ctx, cwd, root,
                    List.of("branch", "--set-upstream-to=" + setUpstream, branchName), 30);
            if (result.exit() != 0) {
                throw new ToolException("could not set upstream for " + branchName + ": "
                        + firstLines(result.output()));
            }
            return "branch " + branchName + " now tracks " + setUpstream;
        }
        if (name != null) {
            Result exists = run(found, ctx, cwd, root,
                    List.of("show-ref", "--verify", "--quiet", "refs/heads/" + name), 15);
            boolean existed = exists.exit() == 0;
            if (existed && !force) {
                throw new ToolException("branch " + name + " already exists (pass force=true to move it)");
            }
            List<String> argv = new ArrayList<>(List.of("branch"));
            if (force) {
                argv.add("-f");
            }
            argv.add(name);
            if (startPoint != null) {
                Result resolved = run(found, ctx, cwd, root,
                        List.of("rev-parse", "--verify", "--quiet", startPoint + "^{commit}"), 15);
                if (resolved.exit() != 0) {
                    throw new ToolException("cannot resolve start_point " + startPoint + unresolvedHint(repo));
                }
                argv.add(startPoint);
            }
            Result result = run(found, ctx, cwd, root, argv, 30);
            if (result.exit() != 0) {
                String out = result.output();
                if (out.contains("not a valid branch name")) {
                    throw new ToolException("not a valid branch name: " + name);
                }
                throw new ToolException("could not create branch " + name + ": " + firstLines(out));
            }
            String at = runOk(found, ctx, cwd, root,
                    List.of("rev-parse", "--short=8", "refs/heads/" + name), "branch").output().strip();
            return (existed ? "moved branch " : "created branch ") + name
                    + (existed ? " to " : " at ") + at;
        }
        List<String> argv = new ArrayList<>(List.of("for-each-ref", "--format=%(refname:short)"));
        if (contains != null) {
            Result resolved = run(found, ctx, cwd, root,
                    List.of("rev-parse", "--verify", "--quiet", contains + "^{commit}"), 15);
            if (resolved.exit() != 0) {
                throw new ToolException("cannot resolve " + contains + unresolvedHint(repo));
            }
            argv.add("--contains=" + contains);
        }
        argv.add("refs/heads");
        if (all) {
            argv.add("refs/remotes");
        }
        Result refs = runOk(found, ctx, cwd, root, argv, "branch");
        List<String> names = new ArrayList<>();
        for (String line : refs.output().split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                names.add(trimmed);
            }
        }
        String current = currentBranch(found, ctx, cwd, root);
        if (names.isEmpty()) {
            if (contains != null) {
                return "no branches contain " + contains;
            }
            return "no branches yet (no commits); current: " + GitTool.branchLabel(repo);
        }
        List<String> labeled = new ArrayList<>();
        for (String n : names) {
            labeled.add(n.equals(current) ? "* " + n : "  " + n);
        }
        return "branches:\n" + String.join("\n", sorted(labeled));
    }

    /// Refs advertised by a remote, without fetching into the local repository.
    private static String lsRemote(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String remote = safeTextArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        Result result = run(found, ctx, cwd, root, List.of("ls-remote", remote), 60);
        if (result.exit() != 0) {
            throw new ToolException("git ls-remote " + remote + " failed: " + firstLines(result.output())
                    + "\n(a local path remote or an anonymous https remote works; the tool never prompts "
                    + "for credentials, and SSH runs with BatchMode=yes)");
        }
        List<String> lines = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+", 2);
            if (parts.length < 2) {
                continue;
            }
            if (!parts[0].matches("[0-9a-f]{40,64}")) {
                continue;
            }
            if (parts[1].endsWith("^{}")) {
                // JGit reports the peeled id on the Ref itself; drop the extra
                // line so both backends print the same advertisement.
                continue;
            }
            lines.add("  " + parts[0] + " " + parts[1]);
        }
        return GitTool.lsRemoteBody(remote, lines);
    }

    /// Local reflog entries for a ref, newest first.
    private static String reflog(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String ref = safeTextArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        int limit = Math.max(1, Math.min(100, ToolSupport.intOr(args, "limit", 20)));
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        Result result = run(found, ctx, cwd, root,
                List.of("reflog", "show", "--abbrev=8", "--format=%h%x09%gs", "-n", String.valueOf(limit), ref), 30);
        if (result.exit() != 0) {
            String out = result.output();
            if (out.contains("does not have any commits") || out.contains("unknown revision")
                    || out.contains("ambiguous argument") || out.contains("does not exist")
                    || out.contains("not a valid ref")) {
                return "no reflog for " + ref;
            }
            throw new ToolException("git reflog failed: " + firstLines(out));
        }
        List<String> lines = new ArrayList<>();
        int index = 0;
        for (String line : result.output().split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\t", 2);
            if (parts.length < 2) {
                continue;
            }
            lines.add("  " + ref + "@{" + index + "} " + parts[0].trim() + " " + parts[1].trim());
            index++;
        }
        if (lines.isEmpty()) {
            return "no reflog for " + ref;
        }
        return ToolSupport.bound("reflog " + ref + ":\n" + String.join("\n", lines), 8000);
    }

    /// Commits, left/right counts over A...B, or an ancestor test.
    private static String revList(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        String contains = safeTextArg(args, "contains");
        if (contains != null) {
            String tipRef = safeTextArg(args, "ref");
            if (tipRef == null) {
                tipRef = "HEAD";
            }
            Result result = run(found, ctx, cwd, root,
                    List.of("merge-base", "--is-ancestor", contains, tipRef), 30);
            if (result.exit() == 0) {
                return GitTool.containsAnswer(tipRef, contains, true);
            }
            if (result.exit() == 1 && result.output().isBlank()) {
                return GitTool.containsAnswer(tipRef, contains, false);
            }
            String out = result.output();
            if (out.contains("Not a valid") || out.contains("unknown revision")
                    || out.contains("not something we can merge") || out.contains("ambiguous argument")) {
                throw new ToolException("cannot resolve " + contains + " or " + tipRef + unresolvedHint(repo));
            }
            throw new ToolException("git rev-list contains check failed: " + firstLines(out));
        }
        String range = safeTextArg(args, "range");
        if (range == null) {
            throw new ToolException("range is required (or contains=<commit> with ref=<tip>)");
        }
        if (ToolSupport.boolOr(args, "left_right", false)) {
            int idx = range.indexOf("...");
            if (idx <= 0 || idx + 3 >= range.length()) {
                throw new ToolException("left_right=true needs range=A...B");
            }
            Result result = run(found, ctx, cwd, root,
                    List.of("rev-list", "--left-right", "--count", range), 30);
            if (result.exit() != 0) {
                throw new ToolException("git rev-list failed: " + firstLines(result.output()));
            }
            String[] parts = result.output().strip().split("\\s+");
            if (parts.length < 2) {
                throw new ToolException("git rev-list returned unexpected output: "
                        + firstLines(result.output()));
            }
            long left;
            long right;
            try {
                left = Long.parseLong(parts[0]);
                right = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) {
                throw new ToolException("git rev-list returned unexpected output: "
                        + firstLines(result.output()));
            }
            return GitTool.leftRightBody(range, left, right);
        }
        if (range.contains("...")) {
            throw new ToolException("range A...B needs left_right=true (or use A..B to list commits)");
        }
        int limit = Math.max(1, Math.min(100, ToolSupport.intOr(args, "limit", 20)));
        Result result = run(found, ctx, cwd, root,
                List.of("log", "--abbrev=8", "--date=format:%Y-%m-%d %H:%M",
                        "--format=format:%h %ad %an %s", "-n", String.valueOf(limit), range), 30);
        if (result.exit() != 0) {
            String out = result.output();
            if (out.contains("unknown revision") || out.contains("ambiguous argument")
                    || out.contains("does not have any commits")) {
                throw new ToolException("cannot resolve the range " + range + unresolvedHint(repo));
            }
            throw new ToolException("git rev-list failed: " + firstLines(out));
        }
        List<String> lines = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        if (lines.isEmpty()) {
            return "no commits in " + range;
        }
        return ToolSupport.bound("rev-list " + range + ":\n" + String.join("\n", lines), 8000);
    }

    /// Common ancestor commit(s) of two revisions.
    private static String mergeBase(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String ref = safeTextArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        String other = nonOption(ToolSupport.requireStr(args, "other",
                new ToolException("other is required: the second revision for merge-base")), "other");
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        Result result = run(found, ctx, cwd, root, List.of("merge-base", "--all", ref, other), 30);
        if (result.exit() != 0) {
            if (result.exit() == 1 && result.output().isBlank()) {
                return GitTool.mergeBaseBody(ref, other, List.of());
            }
            String out = result.output();
            if (out.contains("Not a valid object name") || out.contains("unknown revision")
                    || out.contains("not something we can merge")) {
                throw new ToolException("cannot resolve " + ref + " or " + other + unresolvedHint(repo));
            }
            throw new ToolException("git merge-base failed: " + firstLines(out));
        }
        List<String> bases = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            String trimmed = line.strip();
            if (trimmed.matches("[0-9a-f]{40,64}")) {
                bases.add(trimmed);
            }
        }
        return GitTool.mergeBaseBody(ref, other, bases);
    }

    private static String add(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        List<String> patterns = new ArrayList<>();
        String single = safeTextArg(args, "path");
        if (single != null) {
            patterns.add(GitTool.repoRelPath(repo, ctx, single));
        }
        JsonElement array = args.get("paths");
        if (array != null && array.isJsonArray()) {
            for (JsonElement el : array.getAsJsonArray()) {
                if (el.isJsonPrimitive()) {
                    patterns.add(GitTool.repoRelPath(repo, ctx, el.getAsString()));
                }
            }
        }
        List<String> argv = new ArrayList<>(List.of("add", "-A"));
        if (!patterns.isEmpty()) {
            argv.add("--");
            argv.addAll(patterns);
        }
        runOk(found, ctx, cwd, root, argv, "add");
        List<String> staged = stagedFiles(found, ctx, cwd, root);
        if (staged.isEmpty()) {
            return "nothing new staged for " + (patterns.isEmpty() ? "." : String.join(", ", patterns));
        }
        return ToolSupport.bound("staged:\n  " + String.join("\n  ", sorted(staged)), 8000);
    }

    private static String commit(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        GitTool.CommitMessage message = GitTool.commitMessage(args, ctx);
        if (ToolSupport.boolOr(args, "add_all", false)) {
            runOk(found, ctx, cwd, root, List.of("add", "-A"), "commit");
        }
        List<String> staged = stagedFiles(found, ctx, cwd, root);
        if (staged.isEmpty()) {
            throw new ToolException("nothing staged to commit; call action=add first, or pass add_all=true");
        }
        List<String> argv = new ArrayList<>(identityArgs(found, ctx, cwd, root, args));
        argv.add("commit");
        if (message.fromFile()) {
            // Same contract as `git commit -F <file>` (default `whitespace` cleanup),
            // spelled out so both backends write the exact same message.
            argv.add("-F");
            argv.add(ctx.resolve(ToolSupport.requireStr(args, "message_file",
                    new ToolException("message_file is required"))).toString());
            argv.add("--cleanup=whitespace");
        } else {
            argv.add("-m");
            argv.add(message.text());
        }
        Result result = run(found, ctx, cwd, root, argv, 60);
        if (result.exit() != 0) {
            throw new ToolException("git commit failed: " + firstLines(result.output()));
        }
        String hash = runOk(found, ctx, cwd, root, List.of("rev-parse", "HEAD"), "commit").output().strip();
        StringBuilder out = new StringBuilder();
        out.append("commit ").append(hash).append('\n');
        out.append("branch ").append(GitTool.branchLabel(repo)).append('\n');
        out.append("files (").append(staged.size()).append("):\n  ")
                .append(String.join("\n  ", sorted(staged)));
        return ToolSupport.bound(out.toString(), 8000);
    }

    /// The `-c user.name=… -c user.email=…` prefix for commands that create
    /// commits (commit, merge, rebase, cherry-pick, stash). Explicit
    /// author_name/author_email args win, else the repository config; a missing
    /// identity is an actionable error rather than a silent fallback.
    private static List<String> identityArgs(Found found, ToolContext ctx, Path cwd, Path root,
                                             JsonObject args) throws ToolException, IOException {
        String name = GitPolicy.textArg(args, "author_name");
        String email = GitPolicy.textArg(args, "author_email");
        if (name == null) {
            name = configValue(found, ctx, cwd, root, "user.name");
        }
        if (email == null) {
            email = configValue(found, ctx, cwd, root, "user.email");
        }
        if (name == null || name.isBlank() || email == null || email.isBlank()) {
            throw new ToolException("no git identity configured in " + root
                    + "; pass author_name and author_email (the host may have no ~/.gitconfig)");
        }
        return List.of("-c", "user.name=" + name.trim(), "-c", "user.email=" + email.trim());
    }

    private static String checkout(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String ref = nonOption(ToolSupport.requireStr(args, "ref",
                new ToolException("ref is required: the branch or commit to check out")), "ref");
        boolean create = ToolSupport.boolOr(args, "create", false);
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        List<String> argv = create ? List.of("checkout", "-b", ref) : List.of("checkout", ref);
        Result result = run(found, ctx, cwd, root, argv, 60);
        if (result.exit() != 0) {
            throw new ToolException("git checkout failed: " + firstLines(result.output()));
        }
        String current = currentBranch(found, ctx, cwd, root);
        return "checked out " + (current == null || current.isBlank() ? "(detached)" : current)
                + " at " + headSummary(found, ctx, cwd, root);
    }

    private static String reset(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String modeArg = GitPolicy.textArg(args, "mode");
        String mode = modeArg == null ? "mixed" : modeArg.trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("soft") && !mode.equals("mixed") && !mode.equals("hard")) {
            throw new ToolException("mode must be soft, mixed or hard");
        }
        String ref = safeTextArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        runOk(found, ctx, cwd, root, List.of("reset", "--quiet", "--" + mode, ref), "reset");
        return "reset (" + mode + ") to " + ref + "\nHEAD: " + headSummary(found, ctx, cwd, root)
                + "\nbranch: " + GitTool.branchLabel(repo);
    }

    private static String push(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String remote = safeTextArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        String branch = safeTextArg(args, "branch");
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        List<String> argv = new ArrayList<>(List.of("push", "--porcelain", remote));
        if (branch != null) {
            argv.add("refs/heads/" + branch + ":refs/heads/" + branch);
        }
        Result result = run(found, ctx, cwd, root, argv, 60);
        String text = result.output().strip();
        if (result.exit() != 0) {
            throw new ToolException("push to " + remote + " did not fully succeed:\n" + firstLines(text)
                    + "\n(a local path remote or an anonymous https remote works; the tool never prompts "
                    + "for credentials, and SSH runs with BatchMode=yes)");
        }
        return "pushed to " + remote + ":\n" + (text.isEmpty() ? "(no ref updates)" : text);
    }

    // ------------------------------------------------- branch integration actions

    private static String fetch(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String remote = safeTextArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        Result result = run(found, ctx, cwd, root, List.of("fetch", "--prune", remote), 60);
        if (result.exit() != 0) {
            throw new ToolException("git fetch failed: " + firstLines(result.output())
                    + "\n(a local path remote or an anonymous https remote works; the tool never prompts "
                    + "for credentials, and SSH runs with BatchMode=yes)");
        }
        String text = result.output().strip();
        return "fetched from " + remote + ":\n" + (text.isEmpty() ? "(no ref updates)" : text);
    }

    private static String pull(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String remote = safeTextArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        boolean rebase = ToolSupport.boolOr(args, "rebase", false);
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        List<String> argv = new ArrayList<>(List.of("pull", "--no-edit"));
        if (rebase) {
            argv.add("--rebase");
        }
        argv.add(remote);
        String branch = safeTextArg(args, "branch");
        if (branch != null) {
            argv.add(branch);
        }
        Result result = run(found, ctx, cwd, root, argv, 60);
        String text = result.output().strip();
        if (result.exit() != 0) {
            throw new ToolException("git pull did not succeed:\n" + firstLines(text));
        }
        return "pulled from " + remote + ":\n" + (text.isEmpty() ? "(up to date)" : text);
    }

    private static String merge(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        if (ToolSupport.boolOr(args, "abort", false)) {
            runOk(found, ctx, cwd, root, List.of("merge", "--abort"), "merge");
            return "merge aborted; working tree reset to HEAD";
        }
        String ref = nonOption(ToolSupport.requireStr(args, "ref",
                new ToolException("ref is required: the branch, tag or commit to merge (or abort=true to abort)")), "ref");
        List<String> argv = new ArrayList<>(identityArgs(found, ctx, cwd, root, args));
        argv.add("merge");
        argv.add("--no-edit");
        if (ToolSupport.boolOr(args, "no_commit", false)) {
            argv.add("--no-commit");
        }
        if (ToolSupport.boolOr(args, "squash", false)) {
            argv.add("--squash");
        }
        String message = GitPolicy.textArg(args, "message");
        if (message != null) {
            argv.add("-m");
            argv.add(message);
        }
        argv.add(ref);
        Result result = run(found, ctx, cwd, root, argv, 60);
        String text = result.output().strip();
        if (result.exit() != 0) {
            throw new ToolException("git merge did not succeed:\n" + firstLines(text)
                    + "\nresolve the conflicts, then action=add and action=commit (or merge abort=true)");
        }
        return "merge " + ref + ":\n" + (text.isEmpty() ? "(merged)" : text);
    }

    private static String rebase(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        String op = GitPolicy.textArg(args, "op");
        List<String> argv = new ArrayList<>(identityArgs(found, ctx, cwd, root, args));
        argv.add("rebase");
        if (op != null) {
            String normalized = op.toLowerCase(Locale.ROOT);
            if (!normalized.equals("continue") && !normalized.equals("skip") && !normalized.equals("abort")) {
                throw new ToolException("op must be continue, skip or abort");
            }
            argv.add("--" + normalized);
        } else {
            String ref = nonOption(ToolSupport.requireStr(args, "ref",
                    new ToolException("ref is required: the upstream branch/commit to rebase onto (or op=continue|skip|abort)")), "ref");
            argv.add(ref);
        }
        Result result = run(found, ctx, cwd, root, argv, 60);
        String text = result.output().strip();
        if (result.exit() != 0) {
            throw new ToolException("git rebase did not succeed:\n" + firstLines(text)
                    + "\nresolve the conflicts, action=add, then action=rebase op=continue (or op=skip / op=abort)");
        }
        return "rebase:\n" + (text.isEmpty() ? "(done)" : text);
    }

    private static String cherryPick(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String ref = nonOption(ToolSupport.requireStr(args, "ref",
                new ToolException("ref is required: the commit to cherry-pick")), "ref");
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        List<String> argv = new ArrayList<>(identityArgs(found, ctx, cwd, root, args));
        argv.add("cherry-pick");
        argv.add(ref);
        Result result = run(found, ctx, cwd, root, argv, 60);
        String text = result.output().strip();
        if (result.exit() != 0) {
            throw new ToolException("git cherry-pick did not succeed:\n" + firstLines(text)
                    + "\nresolve the conflicts, then action=add and action=commit");
        }
        return "cherry-pick " + ref + ":\n" + (text.isEmpty() ? "(applied)" : text);
    }

    private static String stash(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        String op = GitPolicy.textArg(args, "op");
        if (op == null) {
            op = "push";
        }
        switch (op.toLowerCase(Locale.ROOT)) {
            case "list" -> {
                Result result = runOk(found, ctx, cwd, root,
                        List.of("stash", "list", "--abbrev=8", "--date=format:%Y-%m-%d %H:%M",
                                "--format=%h %ad %gs"), "stash");
                List<String> lines = new ArrayList<>();
                int index = 0;
                for (String line : result.output().split("\n")) {
                    String trimmed = line.strip();
                    if (!trimmed.isEmpty()) {
                        lines.add("  stash@{" + index + "} " + trimmed);
                        index++;
                    }
                }
                return lines.isEmpty() ? "no stashes" : "stashes:\n" + String.join("\n", lines);
            }
            case "push" -> {
                List<String> argv = new ArrayList<>(identityArgs(found, ctx, cwd, root, args));
                argv.add("stash");
                argv.add("push");
                if (ToolSupport.boolOr(args, "include_untracked", false)) {
                    argv.add("--include-untracked");
                }
                String message = GitPolicy.textArg(args, "message");
                if (message != null) {
                    argv.add("-m");
                    argv.add(message);
                }
                Result result = runOk(found, ctx, cwd, root, argv, "stash");
                String text = result.output().strip();
                if (text.isEmpty() || text.contains("No local changes")) {
                    return "no local changes to save";
                }
                return "stashed changes: " + text;
            }
            case "apply", "pop" -> {
                int index = stashIndex(args);
                String sub = "pop".equals(op.toLowerCase(Locale.ROOT)) ? "pop" : "apply";
                Result result = runOk(found, ctx, cwd, root, List.of("stash", sub, "stash@{" + index + "}"), "stash");
                String text = result.output().strip();
                return ("pop".equals(sub) ? "applied and dropped" : "applied") + " stash@{" + index + "}"
                        + (text.isEmpty() ? "" : "\n" + text);
            }
            case "drop" -> {
                int index = stashIndex(args);
                Result result = runOk(found, ctx, cwd, root, List.of("stash", "drop", "stash@{" + index + "}"), "stash");
                String text = result.output().strip();
                return text.isEmpty() ? "dropped stash@{" + index + "}" : text;
            }
            default -> throw new ToolException("op must be push, list, apply, pop or drop");
        }
    }

    private static int stashIndex(JsonObject args) throws ToolException {
        String raw = GitPolicy.textArg(args, "index");
        if (raw == null) {
            return 0;
        }
        String cleaned = raw.trim().toLowerCase(Locale.ROOT);
        if (cleaned.startsWith("stash@{") && cleaned.endsWith("}")) {
            cleaned = cleaned.substring("stash@{".length(), cleaned.length() - 1);
        }
        try {
            int index = Integer.parseInt(cleaned);
            if (index < 0) {
                throw new NumberFormatException();
            }
            return index;
        } catch (NumberFormatException e) {
            throw new ToolException("index must be a non-negative stash number (or stash@{N}), got: " + raw);
        }
    }

    private static String rm(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        List<String> patterns = new ArrayList<>();
        String single = safeTextArg(args, "path");
        if (single != null) {
            patterns.add(GitTool.repoRelPath(repo, ctx, single));
        }
        JsonElement array = args.get("paths");
        if (array != null && array.isJsonArray()) {
            for (JsonElement el : array.getAsJsonArray()) {
                if (el.isJsonPrimitive()) {
                    patterns.add(GitTool.repoRelPath(repo, ctx, el.getAsString()));
                }
            }
        }
        if (patterns.isEmpty()) {
            throw new ToolException("path or paths is required: the tracked file(s) to remove");
        }
        boolean cached = ToolSupport.boolOr(args, "cached", false);
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        List<String> argv = new ArrayList<>(List.of("rm", "-q"));
        if (cached) {
            argv.add("--cached");
        }
        argv.add("--");
        argv.addAll(patterns);
        runOk(found, ctx, cwd, root, argv, "rm");
        return (cached ? "untracked (kept on disk):\n  " : "removed:\n  ")
                + String.join("\n  ", sorted(patterns));
    }

    private static String mv(Found found, JsonObject args, ToolContext ctx, Repository repo)
            throws ToolException, IOException {
        String from = nonOption(ToolSupport.requireStr(args, "from",
                new ToolException("from is required: the tracked source path")), "from");
        String to = nonOption(ToolSupport.requireStr(args, "to",
                new ToolException("to is required: the destination path")), "to");
        Path cwd = workDir(repo);
        Path root = repoRoot(repo);
        String fromRel = GitTool.repoRelPath(repo, ctx, from);
        String toRel = GitTool.repoRelPath(repo, ctx, to);
        runOk(found, ctx, cwd, root, List.of("mv", fromRel, toRel), "mv");
        return "renamed " + fromRel + " -> " + toRel + " (staged)";
    }

    // ------------------------------------------------------------------ helpers

    private static List<String> stagedFiles(Found found, ToolContext ctx, Path cwd, Path root)
            throws IOException, ToolException {
        Result result = runOk(found, ctx, cwd, root, List.of("diff", "--cached", "--name-status"), "add");
        List<String> staged = new ArrayList<>();
        for (String line : result.output().split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t", 2);
            if (parts.length == 2) {
                staged.add(parts[0].trim() + " " + parts[1].trim());
            }
        }
        return staged;
    }

    private static @Nullable String configValue(Found found, ToolContext ctx, Path cwd, Path root, String key)
            throws IOException, ToolException {
        Result result = run(found, ctx, cwd, root, List.of("config", "--get", key), 15);
        if (result.exit() != 0) {
            return null;
        }
        String value = result.output().strip();
        return value.isEmpty() ? null : value;
    }

    private static @Nullable String currentBranch(Found found, ToolContext ctx, Path cwd, Path root)
            throws IOException, ToolException {
        Result result = run(found, ctx, cwd, root, List.of("symbolic-ref", "--short", "-q", "HEAD"), 15);
        if (result.exit() != 0) {
            return null;
        }
        String name = result.output().strip();
        return name.isEmpty() ? null : name;
    }

    /// The `upstream: …` line for `status`, or null when the current branch
    /// tracks nothing. Reads local remote-tracking refs only (no network).
    private static @Nullable String trackingLine(Found found, ToolContext ctx, Path cwd, Path root)
            throws IOException, ToolException {
        Result up = run(found, ctx, cwd, root,
                List.of("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"), 15);
        if (up.exit() != 0) {
            return null;
        }
        String upstream = up.output().strip();
        if (upstream.isEmpty()) {
            return null;
        }
        Result counts = run(found, ctx, cwd, root,
                List.of("rev-list", "--left-right", "--count", "@{u}...HEAD"), 30);
        if (counts.exit() != 0) {
            return null;
        }
        String[] parts = counts.output().strip().split("\\s+");
        if (parts.length < 2) {
            return null;
        }
        try {
            int behind = Integer.parseInt(parts[0].trim());
            int ahead = Integer.parseInt(parts[1].trim());
            return GitTool.trackingLine(upstream, ahead, behind);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String headSummary(Found found, ToolContext ctx, Path cwd, Path root)
            throws IOException, ToolException {
        Result result = run(found, ctx, cwd, root,
                List.of("log", "-1", "--abbrev=8", "--format=%h %s"), 15);
        if (result.exit() != 0) {
            return "(no commits yet)";
        }
        String text = result.output().strip();
        return text.isEmpty() ? "(no commits yet)" : text;
    }

    private static Path workDir(Repository repo) {
        return repo.isBare()
                ? repo.getDirectory().toPath().toAbsolutePath().normalize()
                : repo.getWorkTree().toPath().toAbsolutePath().normalize();
    }

    private static Path repoRoot(Repository repo) {
        return repo.isBare()
                ? repo.getDirectory().toPath().toAbsolutePath().normalize()
                : repo.getWorkTree().toPath().toAbsolutePath().normalize();
    }

    private static List<String> sorted(List<String> items) {
        List<String> copy = new ArrayList<>(items);
        copy.sort(String::compareTo);
        return copy;
    }

    private static String firstLines(String text) {
        String trimmed = text == null ? "" : text.strip();
        if (trimmed.length() <= 1500) {
            return trimmed;
        }
        return trimmed.substring(0, 1500) + "\n… (truncated)";
    }

    private static Result runOk(Found found, ToolContext ctx, Path cwd, @Nullable Path repoRoot,
                                List<String> args, String action) throws IOException, ToolException {
        Result result = run(found, ctx, cwd, repoRoot, args, 60);
        if (result.exit() != 0) {
            throw new ToolException("git " + action + " failed: " + firstLines(result.output()));
        }
        return result;
    }

    /// Runs `git` with the tool's fixed option prefix, the same reduced child
    /// environment as `Bash`, no credential prompts, and a timeout that kills
    /// the process tree.
    static Result run(ToolContext ctx, Path cwd, @Nullable Path repoRoot, String executable,
                      List<String> args, int timeoutSeconds) throws IOException, ToolException {
        return run(new Found(executable, "git"), ctx, cwd, repoRoot, args, timeoutSeconds);
    }

    static Result run(Found found, ToolContext ctx, Path cwd, @Nullable Path repoRoot,
                      List<String> args, int timeoutSeconds) throws IOException, ToolException {
        List<String> argv = new ArrayList<>();
        argv.add(found.executable());
        argv.add("--no-pager");
        if (repoRoot != null) {
            argv.add("-c");
            argv.add("safe.directory=" + repoRoot);
        }
        argv.add("-c");
        argv.add("core.quotepath=false");
        argv.addAll(args);
        List<String> wrapped = ctx.wrapCommand(argv);
        if (wrapped == null || wrapped.isEmpty()) {
            throw new ToolException("the host produced an empty command line for git");
        }
        ProcessBuilder builder = new ProcessBuilder(wrapped);
        builder.directory(cwd.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.clear();
        String path = System.getenv("PATH");
        env.put("PATH", path == null || path.isBlank()
                ? (isWindows() ? "C:\\Windows\\System32;C:\\Windows" : "/usr/local/bin:/usr/bin:/bin") : path);
        env.put("HOME", ctx.workspace().toString());
        env.put("LANG", "C.UTF-8");
        env.put("HDSL_DATA", ctx.workspace().toString());
        // Never prompt: an unattended agent must fail on an authenticated or
        // unknown-host remote instead of blocking the turn.
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_PAGER", "cat");
        for (String key : List.of(
                "SSL_CERT_FILE", "SSL_CERT_DIR", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE",
                "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS", "LD_LIBRARY_PATH",
                "LOCPATH", "TERMINFO_DIRS", "TERM", "TMPDIR",
                "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME")) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                env.put(key, value);
            }
        }
        if (isWindows()) {
            for (String key : List.of("SystemRoot", "SystemDrive", "PATHEXT", "COMSPEC", "TEMP", "TMP")) {
                String value = System.getenv(key);
                if (value != null && !value.isBlank()) {
                    env.put(key, value);
                }
            }
            env.putIfAbsent("USERPROFILE", ctx.workspace().toString());
        }
        ctx.prepareChildEnvironment(env);
        String ssh = env.get("GIT_SSH_COMMAND");
        if (ssh == null || ssh.isBlank()) {
            env.put("GIT_SSH_COMMAND", "ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new");
        }

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("could not start " + found.executable() + ": " + e.getMessage(), e);
        }
        final byte[][] holder = new byte[1][];
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    if (buf.size() < MAX_OUTPUT) {
                        buf.write(chunk, 0, Math.min(n, MAX_OUTPUT - buf.size()));
                    }
                }
                holder[0] = buf.toByteArray();
            } catch (IOException ignored) {
            }
        }, "rescue-git-reader");
        reader.setDaemon(true);
        reader.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSeconds));
        boolean finished = false;
        String label = "git " + String.join(" ", args);
        while (System.nanoTime() < deadline) {
            if (ctx.isCancelled()) {
                destroyTree(process);
                throw new ToolException("git cancelled");
            }
            try {
                if (process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
            } catch (InterruptedException e) {
                destroyTree(process);
                Thread.currentThread().interrupt();
                throw new ToolException("git interrupted");
            }
        }
        if (!finished) {
            destroyTree(process);
            throw new ToolException("git timed out after " + timeoutSeconds + " seconds and was killed: "
                    + label);
        }
        try {
            reader.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyTree(process);
            throw new ToolException("git interrupted");
        }
        byte[] bytes = holder[0] == null ? new byte[0] : holder[0];
        return new Result(process.exitValue(), new String(bytes, StandardCharsets.UTF_8));
    }

    private static void destroyTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
    private static @Nullable String safeTextArg(JsonObject args, String key) throws ToolException {
        String v = GitPolicy.textArg(args, key);
        GitPolicy.requireNotOption(v, key);
        return v;
    }

    private static String nonOption(String v, String label) throws ToolException {
        GitPolicy.requireNotOption(v, label);
        return v;
    }
}
