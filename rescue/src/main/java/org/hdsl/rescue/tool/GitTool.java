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
import org.eclipse.jgit.api.CheckoutCommand;
import org.eclipse.jgit.api.DiffCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LogCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.URIish;
import org.hdsl.rescue.core.GitPolicy;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/// Git through the panel's own JGit, with no `git` executable involved.
///
/// The last-resort environment may have no system git at all (a trimmed
/// container, a BusyBox image, a destroyed PATH) — this tool still reads the
/// repository, stages changes, commits, branches, and pushes to a local remote,
/// because JGit is pure Java inside the panel jar.
///
/// Scope: the repository must live inside the workspace (same rule as every
/// file tool), so no operation can reach a repository the agent is not trusted
/// with. Nothing prompts for credentials: local/file remotes work, and an
/// authenticated https remote fails with an explanation instead of hanging.
@NotNullByDefault
public final class GitTool implements Tool {

    private static final int MAX_DIFF_CHARS = 12000;
    private static final int MAX_STATUS_CHARS = 8000;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());

    /// Never answers a credential prompt: an unattended agent must fail fast on
    /// an authenticated remote instead of blocking the turn forever.
    private static final CredentialsProvider NON_INTERACTIVE = new CredentialsProvider() {
        @Override
        public boolean isInteractive() {
            return false;
        }

        @Override
        public boolean supports(CredentialItem... items) {
            return false;
        }

        @Override
        public boolean get(URIish uri, CredentialItem... items) {
            return false;
        }
    };

    @Override
    public String name() {
        return "Git";
    }

    @Override
    public String description() {
        return "Git operations: prefers the system `git` executable when it is installed and runnable, and falls "
                + "back to the panel's built-in pure-Java JGit when there is none (trimmed container / BusyBox). "
                + "Every result ends with the backend that served it; action=which reports both. "
                + "Read-only actions: status (branch, HEAD, staged/unstaged/untracked files), diff (staged=false "
                + "working tree vs index, staged=true index vs HEAD; optional path; stat=true gives per-file +/- "
                + "line counts instead of the full diff), log (limit, path; oneline=true gives one line per commit "
                + "instead of the full message), show (ref default HEAD: commit header + message + diff; ref=REV:path "
                + "shows that file's content at the revision; optional path limits the diff), ls-files (tracked "
                + "files; optional path), rev-parse (ref default HEAD -> full sha), tag (list tags), remote (list "
                + "remotes with URLs), branch (list; pass name to create a branch at HEAD), which (show which git "
                + "backends are available). Mutating actions: init (create a repository), add (stage changes; pass "
                + "path or paths to limit, otherwise stages everything in the repository including deletions), "
                + "commit (message required; add_all=true stages everything first; author_name/author_email default "
                + "to the repository config), checkout (ref; create=true makes a new branch), reset (ref default "
                + "HEAD; mode soft|mixed|hard), push (remote default origin, branch). backend=auto (default), "
                + "system, or jgit forces one. The repository must be inside the workspace; pass path to pick one "
                + "under the workspace. Remotes must not need credentials (local path/file URL or an anonymous "
                + "https remote; SSH runs non-interactively).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string",
                "One of: " + String.join(", ", GitPolicy.ACTIONS)));
        props.add("backend", ToolSupport.prop("string",
                "Which git to run: auto (default — system git if usable, else built-in JGit), system, or jgit"));
        props.add("path", ToolSupport.prop("string",
                "Repository directory (or a path inside it) for status/diff/log/show/ls-files/add/commit/branch/"
                        + "checkout/reset/push; for init the directory to create the repository in; for "
                        + "add/diff/log/show/ls-files also the file or directory to limit the call to. "
                        + "Relative to the workspace or absolute."));
        props.add("paths", ToolSupport.prop("array",
                "add only: file/directory paths to stage, relative to the workspace; default is the whole repository"));
        props.add("message", ToolSupport.prop("string", "commit only: commit message (required)"));
        props.add("add_all", ToolSupport.prop("boolean",
                "commit only: stage every change in the repository before committing (like git add -A)"));
        props.add("author_name", ToolSupport.prop("string",
                "commit only: author/committer name when the repository has no user.name configured"));
        props.add("author_email", ToolSupport.prop("string",
                "commit only: author/committer email when the repository has no user.email configured"));
        props.add("staged", ToolSupport.prop("boolean",
                "diff only: show the staged diff (index vs HEAD) instead of the working tree (default false)"));
        props.add("stat", ToolSupport.prop("boolean",
                "diff only: summarise changed files with +/- line counts (like git diff --stat) instead of the full diff"));
        props.add("limit", ToolSupport.prop("integer", "log only: number of commits (default 10, max 50)"));
        props.add("oneline", ToolSupport.prop("boolean",
                "log only: one line per commit (short hash, date, author, subject) instead of the full message"));
        props.add("name", ToolSupport.prop("string", "branch only: create a branch with this name at HEAD"));
        props.add("ref", ToolSupport.prop("string",
                "checkout/reset/show/rev-parse: branch name, commit-ish or REV:path (:path only for show); "
                        + "reset/show/rev-parse default to HEAD"));
        props.add("create", ToolSupport.prop("boolean", "checkout only: create the branch before switching to it"));
        props.add("mode", ToolSupport.prop("string", "reset only: soft | mixed (default) | hard"));
        props.add("remote", ToolSupport.prop("string", "push only: remote name or URL (default origin)"));
        props.add("branch", ToolSupport.prop("string", "push only: branch to push (default: the current branch)"));
        return ToolSupport.objectSchema(props, "action");
    }

    /// Always true: the call name alone cannot say whether `status` or `commit`
    /// is running, so every approval decision asks [GitPolicy] instead (see
    /// [PermissionGate] and [org.hdsl.rescue.core.AgentLoop] plan mode).
    @Override
    public boolean mutates() {
        return true;
    }

    /// Which backend a call asked for: `auto` (default), `system` or `jgit`.
    private enum Backend {AUTO, SYSTEM, JGIT}

    private static Backend backendOf(JsonObject args) throws ToolException {
        String raw = ToolSupport.str(args, "backend");
        if (raw == null || raw.isBlank()) {
            return Backend.AUTO;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "auto" -> Backend.AUTO;
            case "system", "git" -> Backend.SYSTEM;
            case "jgit", "builtin", "built-in" -> Backend.JGIT;
            default -> throw new ToolException("backend must be auto, system or jgit");
        };
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = GitPolicy.actionOf(args);
        if (action == null || !GitPolicy.ACTIONS.contains(action)) {
            throw new ToolException("action is required and must be one of: " + String.join(", ", GitPolicy.ACTIONS));
        }
        Backend backend = backendOf(args);
        SystemGit.Found system = backend == Backend.JGIT ? null : SystemGit.probe(ctx);
        if ("which".equals(action)) {
            return describeBackends(backend, system);
        }
        // auto: use the system git when it is usable, JGit when it is not.
        // system: refuse instead of silently downgrading.
        boolean useSystem;
        if (backend == Backend.JGIT) {
            useSystem = false;
        } else if (backend == Backend.SYSTEM) {
            if (system == null) {
                throw new ToolException("backend=system was requested but no runnable git was found "
                        + "(checked PATH and the usual install locations); use backend=auto or backend=jgit");
            }
            useSystem = true;
        } else {
            useSystem = system != null;
        }
        long since = System.currentTimeMillis() - 1000;
        if ("init".equals(action)) {
            String result = init(args, ctx, useSystem ? system : null);
            return withFooter(result, backend, system);
        }
        try (Repository repo = open(ctx, args)) {
            // ls-files reads the index: both backends need a work tree for it,
            // and the system git would only fail with a less helpful message.
            if ("ls-files".equals(action)) {
                requireWorkTree(repo, action);
            }
            String result;
            if (useSystem) {
                try {
                    result = SystemGit.execute(system, action, args, ctx, repo);
                } catch (IOException e) {
                    // The system git was probed a moment ago but cannot be
                    // started now: auto falls back to the in-process backend
                    // instead of failing the call.
                    if (backend != Backend.AUTO) {
                        throw new ToolException("system git failed to run: " + describe(e));
                    }
                    result = executeJgit(action, args, ctx, repo);
                    if (GitPolicy.isMutating(args)) {
                        handOver(repo.getDirectory().toPath(), ctx, since);
                    }
                    return result + "\n[backend: JGit " + SystemGit.jgitVersion()
                            + "（系统 git 启动失败，已回退）]";
                }
            } else {
                result = executeJgit(action, args, ctx, repo);
            }
            if (GitPolicy.isMutating(args)) {
                handOver(repo.getDirectory().toPath(), ctx, since);
            }
            return withFooter(result, backend, system);
        }
    }

    private String executeJgit(String action, JsonObject args, ToolContext ctx, Repository repo)
            throws Exception {
        try {
            return switch (action) {
                case "status" -> status(repo);
                case "diff" -> diff(repo, args, ctx);
                case "log" -> log(repo, args, ctx);
                case "show" -> show(repo, args, ctx);
                case "ls-files" -> lsFiles(repo, args, ctx);
                case "rev-parse" -> revParse(repo, args);
                case "tag" -> tags(repo);
                case "remote" -> remotes(repo);
                case "branch" -> branch(repo, args);
                case "add" -> add(repo, args, ctx);
                case "commit" -> commit(repo, args, ctx);
                case "checkout" -> checkout(repo, args);
                case "reset" -> reset(repo, args);
                case "push" -> push(repo, args);
                default -> throw new ToolException("unsupported action: " + action);
            };
        } catch (GitAPIException | IOException e) {
            throw new ToolException("git " + action + " failed: " + describe(e));
        }
    }

    /// The one-line trailer every result carries, so the model (and the user
    /// reading the transcript) can see whether the system git or the built-in
    /// JGit served the call.
    private static String withFooter(String result, Backend backend, @Nullable SystemGit.Found system) {
        String trailer;
        if (backend == Backend.JGIT) {
            trailer = "[backend: JGit " + SystemGit.jgitVersion() + "（backend=jgit 强制）]";
        } else if (system != null) {
            trailer = "[backend: system git " + system.number() + " (" + system.executable() + ")]";
        } else {
            trailer = "[backend: JGit " + SystemGit.jgitVersion() + "（未找到可用的系统 git）]";
        }
        return result + "\n" + trailer;
    }

    private static String describeBackends(Backend backend, @Nullable SystemGit.Found system) {
        StringBuilder out = new StringBuilder();
        if (system != null) {
            out.append("system git: ").append(system.version()).append(" (").append(system.executable()).append(")\n");
        } else {
            out.append("system git: 不可用（PATH 与常见安装位置都没有可运行的 git；Git 工具会使用内置 JGit）\n");
        }
        out.append("JGit: ").append(SystemGit.jgitVersion()).append("（内置、进程内，始终可用）\n");
        String chosen = switch (backend) {
            case JGIT -> "JGit（backend=jgit 强制）";
            case SYSTEM -> system == null
                    ? "无法使用：backend=system 但系统 git 不可用"
                    : "system git（backend=system 强制）";
            case AUTO -> system == null
                    ? "JGit（未找到系统 git，回退到内置 JGit）"
                    : "system git（默认优先系统 git，不可用时回退 JGit）";
        };
        out.append("this call's backend: ").append(chosen);
        return out.toString();
    }

    // ------------------------------------------------------------------ actions

    private String init(JsonObject args, ToolContext ctx, @Nullable SystemGit.Found system) throws Exception {
        Path dir = baseDir(ctx, args);
        if (!Files.isDirectory(dir)) {
            throw new ToolException("not a directory: " + dir);
        }
        FileRepositoryBuilder existing = new FileRepositoryBuilder().findGitDir(dir.toFile());
        if (existing.getGitDir() != null) {
            return "already a git repository: " + existing.getGitDir();
        }
        long since = System.currentTimeMillis() - 1000;
        if (system != null) {
            String out = SystemGit.init(system, ctx, dir);
            handOver(dir.resolve(".git"), ctx, since);
            return out;
        }
        Git git = null;
        try {
            git = Git.init()
                    .setDirectory(dir.toFile())
                    .setInitialBranch("main")
                    .call();
            Repository repo = git.getRepository();
            handOver(repo.getDirectory().toPath(), ctx, since);
            return "initialized empty git repository at " + repo.getDirectory().getAbsolutePath();
        } catch (GitAPIException e) {
            throw new ToolException("git init failed: " + describe(e));
        } finally {
            if (git != null) {
                git.close();
            }
        }
    }

    private String status(Repository repo) throws Exception {
        requireWorkTree(repo, "status");
        Status st = new Git(repo).status().call();
        StringBuilder out = new StringBuilder();
        out.append("repo: ").append(repo.getWorkTree().getAbsolutePath()).append('\n');
        out.append("branch: ").append(branchLabel(repo)).append('\n');
        out.append("HEAD: ").append(headSummary(repo)).append('\n');
        List<String> staged = new ArrayList<>();
        for (String p : st.getAdded()) staged.add("A " + p);
        for (String p : st.getChanged()) staged.add("M " + p);
        for (String p : st.getRemoved()) staged.add("D " + p);
        List<String> unstaged = new ArrayList<>();
        for (String p : st.getModified()) unstaged.add("M " + p);
        for (String p : st.getMissing()) unstaged.add("D " + p);
        List<String> untracked = new ArrayList<>(st.getUntracked());
        List<String> conflicting = new ArrayList<>(st.getConflicting());
        if (staged.isEmpty() && unstaged.isEmpty() && untracked.isEmpty() && conflicting.isEmpty()) {
            out.append("working tree clean");
            return out.toString();
        }
        if (!staged.isEmpty()) {
            out.append("staged (index vs HEAD):\n  ").append(String.join("\n  ", sort(staged))).append('\n');
        }
        if (!unstaged.isEmpty()) {
            out.append("unstaged (working tree vs index):\n  ").append(String.join("\n  ", sort(unstaged))).append('\n');
        }
        if (!untracked.isEmpty()) {
            out.append("untracked:\n  ").append(String.join("\n  ", sort(untracked))).append('\n');
        }
        if (!conflicting.isEmpty()) {
            out.append("conflicts:\n  ").append(String.join("\n  ", sort(conflicting))).append('\n');
        }
        return ToolSupport.bound(out.toString().stripTrailing(), MAX_STATUS_CHARS);
    }

    private String diff(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "diff");
        boolean staged = ToolSupport.boolOr(args, "staged", false);
        boolean stat = ToolSupport.boolOr(args, "stat", false);
        String only = optionalRepoPath(repo, args, ctx);
        // Formatting through the command's own output stream, not a separate
        // DiffFormatter over DiffEntry: for a working-tree diff the "new" side
        // only exists as a file, and looking its blob up in the object store
        // fails with "Missing blob". The command keeps the iterator that reads
        // the file, so it can also tell changes from no changes.
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DiffCommand command = new Git(repo).diff().setCached(staged).setOutputStream(buffer);
        if (only != null) {
            command.setPathFilter(org.eclipse.jgit.treewalk.filter.PathFilter.create(only));
        }
        command.call();
        String text = buffer.toString(StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return "no " + (staged ? "staged " : "working tree ") + "changes"
                    + (only != null ? " for " + only : "") + " (untracked files need action=add or Read)";
        }
        if (stat) {
            return diffStat(text);
        }
        return ToolSupport.bound(text, MAX_DIFF_CHARS);
    }

    /// A `git diff --stat`-like summary computed from the unified diff text,
    /// so the system git and JGit backends print the same summary.
    static String diffStat(String diffText) {
        List<String> rows = new ArrayList<>();
        String oldPath = null;
        String newPath = null;
        int adds = 0;
        int dels = 0;
        boolean binary = false;
        boolean inHunk = false;
        int totalAdd = 0;
        int totalDel = 0;

        for (String line : diffText.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                if (oldPath != null || newPath != null) {
                    String path = newPath != null ? newPath : oldPath;
                    if (binary) {
                        rows.add(path + " | binary");
                    } else {
                        rows.add(path + " | +" + adds + " -" + dels);
                    }
                    totalAdd += adds;
                    totalDel += dels;
                }
                oldPath = null;
                newPath = null;
                adds = 0;
                dels = 0;
                binary = false;
                inHunk = false;
                continue;
            }
            if (line.startsWith("--- ") && !inHunk) {
                String p = stripDiffPrefix(line.substring(4), "a/");
                if (p != null && !"/dev/null".equals(p)) {
                    oldPath = p;
                }
                continue;
            }
            if (line.startsWith("+++ ") && !inHunk) {
                String p = stripDiffPrefix(line.substring(4), "b/");
                if (p != null && !"/dev/null".equals(p)) {
                    newPath = p;
                }
                continue;
            }
            if (line.startsWith("@@")) {
                inHunk = true;
                continue;
            }
            if (!inHunk) {
                if (line.startsWith("Binary files ")) {
                    binary = true;
                }
                continue;
            }
            if (line.startsWith("+")) {
                adds++;
            } else if (line.startsWith("-")) {
                dels++;
            }
        }
        if (oldPath != null || newPath != null) {
            String path = newPath != null ? newPath : oldPath;
            if (binary) {
                rows.add(path + " | binary");
            } else {
                rows.add(path + " | +" + adds + " -" + dels);
            }
            totalAdd += adds;
            totalDel += dels;
        }
        if (rows.isEmpty()) {
            return "no changes";
        }
        List<String> out = new ArrayList<>(rows);
        out.add(rows.size() + " files changed, " + totalAdd + " insertions(+), " + totalDel + " deletions(-)");
        return ToolSupport.bound(String.join("\n", out), MAX_STATUS_CHARS);
    }

    /// Strips the `a/` or `b/` prefix unified diff headers carry (unless the
    /// path is a quoted `"/dev/null"`-style name); returns null for /dev/null.
    private static @Nullable String stripDiffPrefix(String raw, String prefix) {
        String p = raw;
        if (p.startsWith("\"")) {
            // Quoted path (odd characters): drop quotes, keep as-is.
            p = p.replace("\"", "");
        }
        if (p.equals("/dev/null")) {
            return null;
        }
        if (p.startsWith(prefix)) {
            return p.substring(prefix.length());
        }
        return p;
    }

    private String log(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        int limit = Math.max(1, Math.min(50, ToolSupport.intOr(args, "limit", 10)));
        boolean oneline = ToolSupport.boolOr(args, "oneline", false);
        String only = optionalRepoPath(repo, args, ctx);
        LogCommand command = new Git(repo).log().setMaxCount(limit);
        if (only != null) {
            command.addPath(only);
        }
        Iterable<RevCommit> commits;
        try {
            commits = command.call();
        } catch (org.eclipse.jgit.api.errors.NoHeadException e) {
            return "no commits yet (branch " + branchLabel(repo) + ")";
        }
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (RevCommit commit : commits) {
            if (count > 0) {
                out.append('\n');
            }
            if (oneline) {
                out.append(commit.abbreviate(8).name()).append(' ')
                        .append(DATE.format(commit.getCommitterIdent().getWhenAsInstant()))
                        .append(' ').append(commit.getAuthorIdent().getName())
                        .append(' ').append(commit.getShortMessage());
            } else {
                out.append(commit.abbreviate(8).name()).append(' ')
                        .append(DATE.format(commit.getCommitterIdent().getWhenAsInstant()))
                        .append(' ').append(commit.getAuthorIdent().getName())
                        .append('\n').append(commit.getFullMessage().stripTrailing()).append('\n');
            }
            count++;
        }
        return count == 0 ? "no commits matched" : ToolSupport.bound(out.toString().stripTrailing(), 8000);
    }

    /// Commit details (`ref` default HEAD, optional path to limit the diff) or
    /// the content of a file at a revision when `ref` is a `REV:path` spec.
    private String show(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        String ref = GitPolicy.textArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        if (ref.contains(":")) {
            ObjectId id = repo.resolve(ref);
            if (id == null) {
                throw new ToolException("cannot resolve " + ref + " (use a REV:path spec like HEAD:README.md)");
            }
            org.eclipse.jgit.lib.ObjectLoader loader = repo.open(id);
            if (loader.getType() == org.eclipse.jgit.lib.Constants.OBJ_BLOB) {
                String text = new String(loader.getBytes(), StandardCharsets.UTF_8);
                return ToolSupport.bound(text.isBlank() ? "(empty file)" : text, MAX_DIFF_CHARS);
            }
            if (loader.getType() == org.eclipse.jgit.lib.Constants.OBJ_TREE) {
                List<String> names = new ArrayList<>();
                try (org.eclipse.jgit.treewalk.TreeWalk tw = new org.eclipse.jgit.treewalk.TreeWalk(repo)) {
                    tw.addTree(id);
                    tw.setRecursive(false);
                    while (tw.next()) {
                        names.add(tw.getNameString() + (tw.isSubtree() ? "/" : ""));
                    }
                }
                if (names.isEmpty()) {
                    return "(empty tree)";
                }
                return ToolSupport.bound(String.join("\n", sort(names)), MAX_STATUS_CHARS);
            }
            throw new ToolException("cannot show " + ref + ": not a blob or tree");
        }
        ObjectId id = repo.resolve(ref);
        if (id == null) {
            throw new ToolException("cannot resolve " + ref
                    + (headUnborn(repo) ? " (the repository has no commits yet)" : " (try action=log or action=branch)"));
        }
        String only = optionalRepoPath(repo, args, ctx);
        try (org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            RevCommit commit;
            try {
                commit = walk.parseCommit(id);
            } catch (org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
                throw new ToolException("cannot show " + ref + ": not a commit");
            }
            StringBuilder out = new StringBuilder();
            out.append("commit ").append(commit.getName()).append('\n');
            out.append("author ").append(commit.getAuthorIdent().getName()).append('\n');
            out.append("date ").append(DATE.format(commit.getCommitterIdent().getWhenAsInstant())).append('\n');
            out.append('\n').append(commit.getFullMessage().stripTrailing()).append('\n');
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            DiffCommand command = new Git(repo).diff().setOutputStream(buffer);
            if (commit.getParentCount() > 0) {
                RevCommit parent = walk.parseCommit(commit.getParent(0));
                command.setOldTree(new org.eclipse.jgit.treewalk.CanonicalTreeParser(
                        null, walk.getObjectReader(), parent.getTree()));
            } else {
                command.setOldTree(new org.eclipse.jgit.treewalk.EmptyTreeIterator());
            }
            command.setNewTree(new org.eclipse.jgit.treewalk.CanonicalTreeParser(
                    null, walk.getObjectReader(), commit.getTree()));
            if (only != null) {
                command.setPathFilter(org.eclipse.jgit.treewalk.filter.PathFilter.create(only));
            }
            command.call();
            String diff = buffer.toString(StandardCharsets.UTF_8);
            if (!diff.isBlank()) {
                out.append('\n').append(diff.stripTrailing()).append('\n');
            }
            return ToolSupport.bound(out.toString().stripTrailing(), MAX_DIFF_CHARS + 2000);
        }
    }

    private static boolean headUnborn(Repository repo) {
        try {
            return repo.resolve("HEAD") == null;
        } catch (IOException e) {
            return false;
        }
    }

    /// Tracked files from the index, optionally limited to a path (a file or
    /// directory prefix).
    private String lsFiles(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        String only = optionalRepoPath(repo, args, ctx);
        org.eclipse.jgit.dircache.DirCache index = org.eclipse.jgit.dircache.DirCache.read(repo);
        List<String> files = new ArrayList<>();
        for (int i = 0; i < index.getEntryCount(); i++) {
            String path = index.getEntry(i).getPathString();
            if (only != null && !path.equals(only) && !path.startsWith(only + "/")) {
                continue;
            }
            files.add(path);
        }
        if (files.isEmpty()) {
            return "no tracked files" + (only != null ? " under " + only : "");
        }
        return ToolSupport.bound(String.join("\n", sort(files)), MAX_STATUS_CHARS);
    }

    /// Resolves a revision to its full object id (annotated tags are peeled).
    private String revParse(Repository repo, JsonObject args) throws Exception {
        String ref = GitPolicy.textArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        ObjectId id = repo.resolve(ref);
        if (id == null) {
            throw new ToolException("cannot resolve " + ref
                    + (headUnborn(repo) ? " (the repository has no commits yet)" : ""));
        }
        try (org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            org.eclipse.jgit.revwalk.RevObject peeled = walk.peel(walk.parseAny(id));
            return peeled.getId().getName();
        }
    }

    private String tags(Repository repo) throws Exception {
        List<Ref> refs = new Git(repo).tagList().call();
        if (refs.isEmpty()) {
            return "no tags";
        }
        List<String> names = new ArrayList<>();
        for (Ref ref : refs) {
            names.add(Repository.shortenRefName(ref.getName()));
        }
        return ToolSupport.bound("tags:\n  " + String.join("\n  ", sort(names)), MAX_STATUS_CHARS);
    }

    private String remotes(Repository repo) throws Exception {
        List<org.eclipse.jgit.transport.RemoteConfig> configs = new Git(repo).remoteList().call();
        if (configs.isEmpty()) {
            return "no remotes";
        }
        List<String> lines = new ArrayList<>();
        for (org.eclipse.jgit.transport.RemoteConfig rc : configs) {
            List<String> fetch = new ArrayList<>();
            for (org.eclipse.jgit.transport.URIish uri : rc.getURIs()) {
                fetch.add(uri.toString());
                lines.add("  " + rc.getName() + " " + uri);
            }
            for (org.eclipse.jgit.transport.URIish uri : rc.getPushURIs()) {
                if (!fetch.contains(uri.toString())) {
                    lines.add("  " + rc.getName() + " " + uri + " (push)");
                }
            }
        }
        return ToolSupport.bound("remotes:\n" + String.join("\n", sort(lines)), MAX_STATUS_CHARS);
    }

    private String branch(Repository repo, JsonObject args) throws Exception {
        String name = GitPolicy.textArg(args, "name");
        if (name == null) {
            List<Ref> refs = new Git(repo).branchList().call();
            String current = currentBranch(repo);
            if (refs.isEmpty()) {
                return "no branches yet (no commits); current: " + branchLabel(repo);
            }
            List<String> names = new ArrayList<>();
            for (Ref ref : refs) {
                String shortName = Repository.shortenRefName(ref.getName());
                names.add(shortName.equals(current) ? "* " + shortName : "  " + shortName);
            }
            return "branches:\n" + String.join("\n", sort(names));
        }
        Ref created = new Git(repo).branchCreate().setName(name).call();
        return "created branch " + Repository.shortenRefName(created.getName())
                + " at " + created.getObjectId().abbreviate(8).name();
    }

    private String add(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "add");
        List<String> raw = new ArrayList<>();
        String single = GitPolicy.textArg(args, "path");
        if (single != null) {
            raw.add(single);
        }
        JsonElement array = args.get("paths");
        if (array != null && array.isJsonArray()) {
            for (JsonElement el : array.getAsJsonArray()) {
                if (el.isJsonPrimitive()) {
                    raw.add(el.getAsString());
                }
            }
        }
        List<String> patterns = new ArrayList<>();
        if (raw.isEmpty()) {
            patterns.add(".");
        } else {
            for (String path : raw) {
                patterns.add(repoRelPath(repo, ctx, path));
            }
        }
        Git git = new Git(repo);
        for (String pattern : patterns) {
            git.add().addFilepattern(pattern).setAll(false).call();
            // Stage deletions/modifications of tracked files too, like `git add -A`.
            git.add().addFilepattern(pattern).setUpdate(true).call();
        }
        Status st = git.status().call();
        List<String> staged = new ArrayList<>();
        for (String p : st.getAdded()) staged.add("A " + p);
        for (String p : st.getChanged()) staged.add("M " + p);
        for (String p : st.getRemoved()) staged.add("D " + p);
        if (staged.isEmpty()) {
            return "nothing new staged for " + String.join(", ", patterns);
        }
        return ToolSupport.bound("staged:\n  " + String.join("\n  ", sort(staged)), MAX_STATUS_CHARS);
    }

    private String commit(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "commit");
        String message = ToolSupport.requireStr(args, "message",
                new ToolException("message is required: describe the commit"));
        Git git = new Git(repo);
        if (ToolSupport.boolOr(args, "add_all", false)) {
            git.add().addFilepattern(".").setAll(true).call();
        }
        Status st = git.status().call();
        List<String> staged = new ArrayList<>();
        for (String p : st.getAdded()) staged.add("A " + p);
        for (String p : st.getChanged()) staged.add("M " + p);
        for (String p : st.getRemoved()) staged.add("D " + p);
        if (staged.isEmpty()) {
            throw new ToolException("nothing staged to commit; call action=add first, or pass add_all=true");
        }
        PersonIdent who = identity(repo, args);
        RevCommit commit = git.commit().setMessage(message).setAuthor(who).setCommitter(who).call();
        StringBuilder out = new StringBuilder();
        out.append("commit ").append(commit.getName()).append('\n');
        out.append("branch ").append(branchLabel(repo)).append('\n');
        out.append("files (").append(staged.size()).append("):\n  ")
                .append(String.join("\n  ", sort(staged)));
        return ToolSupport.bound(out.toString(), MAX_STATUS_CHARS);
    }

    private String checkout(Repository repo, JsonObject args) throws Exception {
        requireWorkTree(repo, "checkout");
        String ref = ToolSupport.requireStr(args, "ref",
                new ToolException("ref is required: the branch or commit to check out"));
        boolean create = ToolSupport.boolOr(args, "create", false);
        CheckoutCommand command = new Git(repo).checkout().setName(ref).setCreateBranch(create);
        Ref result = command.call();
        return "checked out " + (result == null || result.getName() == null
                ? "(detached)"
                : Repository.shortenRefName(result.getName()))
                + " at " + headSummary(repo);
    }

    private String reset(Repository repo, JsonObject args) throws Exception {
        requireWorkTree(repo, "reset");
        String modeArg = GitPolicy.textArg(args, "mode");
        String mode = modeArg == null ? "mixed" : modeArg.trim().toLowerCase(Locale.ROOT);
        ResetCommand.ResetType type = switch (mode) {
            case "soft" -> ResetCommand.ResetType.SOFT;
            case "mixed" -> ResetCommand.ResetType.MIXED;
            case "hard" -> ResetCommand.ResetType.HARD;
            default -> throw new ToolException("mode must be soft, mixed or hard");
        };
        String ref = GitPolicy.textArg(args, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        new Git(repo).reset().setMode(type).setRef(ref).call();
        return "reset (" + mode + ") to " + ref + "\nHEAD: " + headSummary(repo)
                + "\nbranch: " + branchLabel(repo);
    }

    private String push(Repository repo, JsonObject args) throws Exception {
        String remote = GitPolicy.textArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        String branch = GitPolicy.textArg(args, "branch");
        var command = new Git(repo).push()
                .setRemote(remote)
                .setCredentialsProvider(NON_INTERACTIVE)
                .setTimeout(30);
        if (branch != null) {
            command.setRefSpecs(new RefSpec("refs/heads/" + branch + ":refs/heads/" + branch));
        }
        Iterable<PushResult> results;
        try {
            results = command.call();
        } catch (GitAPIException e) {
            throw new ToolException("git push failed: " + describe(e)
                    + " — the tool never prompts for credentials; a local path remote or an anonymous https "
                    + "remote works, an authenticated remote does not");
        }
        StringBuilder out = new StringBuilder();
        boolean anyFailure = false;
        for (PushResult result : results) {
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                out.append(update.getRemoteName()).append(' ').append(update.getStatus());
                if (update.getMessage() != null && !update.getMessage().isBlank()) {
                    out.append(" (").append(update.getMessage()).append(')');
                }
                out.append('\n');
                if (update.getStatus() != RemoteRefUpdate.Status.OK
                        && update.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE) {
                    anyFailure = true;
                }
            }
        }
        String text = out.length() == 0 ? "push produced no ref updates" : out.toString().stripTrailing();
        if (anyFailure) {
            throw new ToolException("push to " + remote + " did not fully succeed:\n" + text);
        }
        return "pushed to " + remote + ":\n" + text;
    }

    // ------------------------------------------------------------------ helpers

    /// The directory to operate on: the `path` argument resolved inside the
    /// workspace, or the workspace itself.
    private static Path baseDir(ToolContext ctx, JsonObject args) throws ToolException {
        String raw = GitPolicy.textArg(args, "path");
        return raw == null ? ctx.workspace() : ctx.resolve(raw);
    }

    /// Opens the repository containing `baseDir` (or at `baseDir`), refusing a
    /// repository outside the workspace so no git action can reach beyond it.
    private static Repository open(ToolContext ctx, JsonObject args) throws Exception {
        Path base = baseDir(ctx, args);
        FileRepositoryBuilder builder = new FileRepositoryBuilder().findGitDir(base.toFile());
        if (builder.getGitDir() == null && looksBare(base)) {
            builder.setGitDir(base.toFile());
        }
        if (builder.getGitDir() == null) {
            throw new ToolException("not a git repository: " + base
                    + " (use action=init to create one, or path= to point at a repository in the workspace)");
        }
        Repository repo;
        try {
            repo = builder.build();
        } catch (IOException e) {
            throw new ToolException("could not open the repository at " + base + ": " + e.getMessage());
        }
        Path ws = ctx.workspace().toAbsolutePath().normalize();
        Path root = repo.isBare()
                ? repo.getDirectory().toPath().toAbsolutePath().normalize()
                : repo.getWorkTree().toPath().toAbsolutePath().normalize();
        if (!root.startsWith(ws)) {
            repo.close();
            throw new ToolException("repository " + root + " is outside the workspace " + ws
                    + "; only repositories inside the workspace can be used");
        }
        return repo;
    }

    private static boolean looksBare(Path dir) {
        return Files.isRegularFile(dir.resolve("HEAD"))
                && Files.isDirectory(dir.resolve("objects"))
                && Files.isDirectory(dir.resolve("refs"));
    }

    private static void requireWorkTree(Repository repo, String action) throws ToolException {
        if (repo.isBare()) {
            throw new ToolException("action=" + action + " needs a work tree; "
                    + repo.getDirectory().getAbsolutePath() + " is a bare repository");
        }
    }

    /// An optional path filter as a repository-relative path, or null when the
    /// call names no path — or names the repository root itself, which is the
    /// same as no filter. (JGit's `addPath(".")` matches nothing, so returning
    /// "." here would silently filter every commit and diff away.)
    static @Nullable String optionalRepoPath(Repository repo, JsonObject args, ToolContext ctx)
            throws ToolException {
        String raw = GitPolicy.textArg(args, "path");
        if (raw == null) {
            return null;
        }
        String rel = repoRelPath(repo, ctx, raw);
        return ".".equals(rel) ? null : rel;
    }

    /// Resolves a path inside the workspace and expresses it relative to the
    /// repository root (`"."` for the root itself).
    static String repoRelPath(Repository repo, ToolContext ctx, String raw) throws ToolException {
        if (repo.isBare()) {
            throw new ToolException("a bare repository has no work-tree paths to match");
        }
        Path target = ctx.resolve(raw).toAbsolutePath().normalize();
        Path root = repo.getWorkTree().toPath().toAbsolutePath().normalize();
        if (!target.startsWith(root)) {
            throw new ToolException("path '" + raw + "' is outside the repository " + root);
        }
        String rel = root.relativize(target).toString().replace('\\', '/');
        return rel.isEmpty() ? "." : rel;
    }

    /// The author/committer identity: explicit args, else the repository config.
    /// An emergency environment usually has no `~/.gitconfig`, so a missing
    /// identity is an actionable error rather than a silent fallback.
    private static PersonIdent identity(Repository repo, JsonObject args) throws ToolException {
        String name = GitPolicy.textArg(args, "author_name");
        String email = GitPolicy.textArg(args, "author_email");
        if (name == null) {
            name = repo.getConfig().getString("user", null, "name");
        }
        if (email == null) {
            email = repo.getConfig().getString("user", null, "email");
        }
        if (name == null || name.isBlank() || email == null || email.isBlank()) {
            throw new ToolException("cannot commit: no git identity configured in " + repo.getDirectory()
                    + "; pass author_name and author_email (the host may have no ~/.gitconfig)");
        }
        return new PersonIdent(name.trim(), email.trim());
    }

    static String branchLabel(Repository repo) {
        try {
            String branch = repo.getBranch();
            if (branch != null && !branch.isBlank() && !ObjectId.isId(branch)) {
                return branch;
            }
        } catch (IOException ignored) {
        }
        return "(detached HEAD)";
    }

    private static String currentBranch(Repository repo) {
        try {
            String branch = repo.getBranch();
            return branch != null && !ObjectId.isId(branch) ? branch : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static String headSummary(Repository repo) {
        try {
            ObjectId head = repo.resolve("HEAD");
            if (head == null) {
                return "(no commits yet)";
            }
            RevCommit commit = new org.eclipse.jgit.revwalk.RevWalk(repo).parseCommit(head);
            return commit.abbreviate(8).name() + " " + commit.getShortMessage();
        } catch (IOException e) {
            return "(unavailable: " + e.getMessage() + ")";
        }
    }

    private static List<String> sort(List<String> items) {
        List<String> copy = new ArrayList<>(items);
        copy.sort(String::compareTo);
        return copy;
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message;
    }

    /// Hands every file a git action created or rewrote under `.git` to the
    /// host: the panel writes as root while child processes (a Bash `git`)
    /// run as uid 1000, and a root-owned loose object directory would lock
    /// them out. Bounded to files touched by this call.
    static void handOver(Path gitDirPath, ToolContext ctx, long sinceMillis) {
        Path gitDir = gitDirPath.toAbsolutePath().normalize();
        try (var stream = Files.walk(gitDir, 8)) {
            int handed = 0;
            for (Path path : stream.toList()) {
                if (handed >= 500) {
                    break;
                }
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                try {
                    if (Files.getLastModifiedTime(path).toMillis() >= sinceMillis) {
                        ctx.afterFileWritten(path);
                        handed++;
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }
}
