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
import org.hdsl.rescue.core.AgentAccess;
import org.hdsl.rescue.core.GitPolicy;
import org.hdsl.rescue.core.PermissionGate;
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
    /// Actions that need a work tree (index / working-tree reads and writes).
    private static final java.util.Set<String> WORK_TREE_ACTIONS = java.util.Set.of(
            "status", "diff", "ls-files", "add", "commit", "checkout", "reset",
            "pull", "merge", "rebase", "cherry-pick", "stash", "rm", "mv");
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
                + "You can FORCE the built-in pure-Java engine on ANY call by passing backend=\"jgit\" (or backend=\"system\" "
                + "to force system git and fail instead of falling back): with backend=\"jgit\" you can init/clone/add/commit/"
                + "log/diff/branch/checkout/push entirely in-process in pure Java — NO git binary required, ideal for "
                + "committing or pushing in minimal containers, busybox, or Windows machines without git installed, or when "
                + "you want to guarantee JGit is used. Examples: Git(action=\"commit\", message=\"...\", backend=\"jgit\"), "
                + "Git(action=\"push\", backend=\"jgit\"), Git(action=\"clone\", url=\"...\", backend=\"jgit\"). "
                + "Every result ends with the backend that served it ([backend: JGit ...] or [backend: system git ...]); "
                + "action=which reports both. "
                + "Read-only actions: status (branch, HEAD, upstream ahead/behind when tracking is set, "
                + "staged/unstaged/untracked files), diff (staged=false "
                + "working tree vs index, staged=true index vs HEAD; optional path; stat=true gives per-file +/- "
                + "line counts instead of the full diff), log (limit, path; oneline=true gives one line per commit "
                + "instead of the full message), show (ref default HEAD: commit header + message + diff; ref=REV:path "
                + "shows that file's content at the revision; optional path limits the diff), ls-files (tracked "
                + "files; optional path), rev-parse (ref default HEAD -> full sha), tag (list tags), remote (list "
                + "remotes with URLs), ls-remote (remote default origin: refs on the remote without fetching), "
                + "reflog (ref default HEAD, limit default 20: local ref history), rev-list (range=A..B or a ref lists "
                + "commits; range=A...B with left_right=true prints the left/right counts; contains=<commit> with "
                + "ref=<tip> answers whether the tip contains that commit), merge-base (ref default HEAD and other "
                + "required: common ancestor commit(s)), branch (list; all=true includes remote branches; "
                + "contains=<commit> filters; pass name to create a branch at HEAD, with start_point=<rev> and "
                + "force=true to move an existing branch; delete=true removes it, force=true for an unmerged one; "
                + "set_upstream=<remote>/<branch> sets tracking), which (show which git "
                + "backends are available). Mutating actions: init (create a repository), clone (url required: "
                + "repository URL or local path; path = target directory, defaults to the repository name derived "
                + "from the URL; branch = branch/tag to check out; depth=N for a shallow clone), add (stage changes; pass "
                + "path or paths to limit, otherwise stages everything in the repository including deletions), "
                + "commit (message or message_file required — message_file reads the UTF-8 commit message from a "
                + "file like git commit -F; add_all=true stages everything first; author_name/author_email default "
                + "to the repository config), checkout (ref; create=true makes a new branch), reset (ref default "
                + "HEAD; mode soft|mixed|hard), push (remote default origin, branch). backend=auto (default), "
                + "system, or jgit forces one. Branch integration: fetch (remote default origin, prunes deleted "
                + "refs), pull (remote default origin; branch optional; rebase=true replays instead of merging), "
                + "merge (ref required: branch/tag/commit; message optional; no_commit=true / squash=true; "
                + "abort=true aborts an in-progress merge), rebase (ref = upstream to replay onto; op=continue|skip|"
                + "abort drives an in-progress rebase), cherry-pick (ref = commit to apply), stash (op=push|list|"
                + "apply|pop|drop, default push; message; include_untracked=true; index=N or stash@{N}, default 0), "
                + "rm (path or paths; cached=true only untracks), mv (from, to: renames a tracked file and stages it). "
                + "On conflicts these return an error listing the conflicted files and the next step (resolve, add, "
                + "then commit / rebase op=continue). The repository must be inside the workspace; pass path to pick "
                + "one under the workspace. Remotes must not need credentials (local path/file URL or an anonymous "
                + "https remote; SSH runs non-interactively).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string",
                "One of: " + String.join(", ", GitPolicy.ACTIONS)));
        props.add("backend", ToolSupport.prop("string",
                "Which git to run: auto (default — system git if usable, else built-in JGit); "
                        + "jgit = FORCE the panel's built-in pure-Java JGit for this call (works without any system git binary, "
                        + "great for forcing JGit commits/pushes); system = force system git only, error if missing"));
        props.add("path", ToolSupport.prop("string",
                "Repository directory (or a path inside it) for status/diff/log/show/ls-files/add/commit/branch/"
                        + "checkout/reset/push/rm; for init the directory to create the repository in; for clone "
                        + "the target directory (defaults to the repository name from url); for "
                        + "add/diff/log/show/ls-files/rm also the file or directory to limit the call to. "
                        + "Relative to the workspace or absolute."));
        props.add("url", ToolSupport.prop("string",
                "clone only: repository URL (anonymous https, git://, ssh) or local path to clone"));
        props.add("depth", ToolSupport.prop("integer",
                "clone only: shallow clone depth (number of commits); omit for the full history"));
        props.add("paths", ToolSupport.prop("array",
                "add/rm: file/directory paths, relative to the workspace; add defaults to the whole repository"));
        props.add("message", ToolSupport.prop("string",
                "commit: commit message (or use message_file); merge/stash push: optional message"));
        props.add("message_file", ToolSupport.prop("string",
                "commit only: path to a UTF-8 file whose content is the commit message (like git commit -F); "
                        + "mutually exclusive with message"));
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
        props.add("limit", ToolSupport.prop("integer",
                "log/reflog/rev-list: maximum entries (log default 10 max 50; reflog/rev-list default 20 max 100)"));
        props.add("oneline", ToolSupport.prop("boolean",
                "log only: one line per commit (short hash, date, author, subject) instead of the full message"));
        props.add("name", ToolSupport.prop("string",
                "branch only: branch to create/move (with start_point/force), delete (with delete=true), "
                        + "or configure (with set_upstream); for set_upstream defaults to the current branch"));
        props.add("ref", ToolSupport.prop("string",
                "checkout/reset/show/rev-parse/reflog/merge-base/rev-list: branch name, commit-ish or REV:path "
                        + "(:path only for show); reset/show/rev-parse/reflog/merge-base default to HEAD; for "
                        + "rev-list contains=<commit> this is the tip (default HEAD)"));
        props.add("create", ToolSupport.prop("boolean", "checkout only: create the branch before switching to it"));
        props.add("start_point", ToolSupport.prop("string",
                "branch only: revision the new/moved branch points at (default HEAD)"));
        props.add("force", ToolSupport.prop("boolean",
                "branch only: move an existing branch (create/force) or delete an unmerged branch (delete); "
                        + "never applies to push"));
        props.add("delete", ToolSupport.prop("boolean", "branch only: delete the branch named by name"));
        props.add("set_upstream", ToolSupport.prop("string",
                "branch only: <remote>/<branch> to set as the tracking branch for name (default current branch)"));
        props.add("all", ToolSupport.prop("boolean",
                "branch list only: include remote-tracking branches (like git branch -a)"));
        props.add("contains", ToolSupport.prop("string",
                "branch list: keep only branches containing this commit-ish; rev-list: commit-ish to test "
                        + "whether ref (default HEAD) contains it"));
        props.add("range", ToolSupport.prop("string",
                "rev-list: revision range A...B (with left_right=true gives left/right counts), A..B, or a ref"));
        props.add("left_right", ToolSupport.prop("boolean",
                "rev-list only: with range=A...B return the left/right commit counts (git rev-list --left-right --count)"));
        props.add("other", ToolSupport.prop("string",
                "merge-base only: the second revision; ref (default HEAD) is the first"));
        props.add("mode", ToolSupport.prop("string", "reset only: soft | mixed (default) | hard"));
        props.add("remote", ToolSupport.prop("string", "push/fetch/pull: remote name or URL (default origin)"));
        props.add("branch", ToolSupport.prop("string",
                "push: branch to push (default: the current branch); pull: remote branch to pull; "
                        + "clone: branch or tag to check out (default: the remote's HEAD)"));
        props.add("rebase", ToolSupport.prop("boolean", "pull only: rebase instead of merge (default false)"));
        props.add("abort", ToolSupport.prop("boolean", "merge only: abort an in-progress merge"));
        props.add("no_commit", ToolSupport.prop("boolean", "merge only: merge but do not commit (default false)"));
        props.add("squash", ToolSupport.prop("boolean", "merge only: squash the merged commits into staged changes"));
        props.add("op", ToolSupport.prop("string",
                "rebase: continue | skip | abort (drives an in-progress rebase); "
                        + "stash: push | list | apply | pop | drop (default push)"));
        props.add("index", ToolSupport.prop("string",
                "stash apply/pop/drop: stash number N or stash@{N} (default 0)"));
        props.add("include_untracked", ToolSupport.prop("boolean", "stash push only: also stash untracked files"));
        props.add("cached", ToolSupport.prop("boolean", "rm only: untrack without deleting the file (default false)"));
        props.add("from", ToolSupport.prop("string", "mv only: tracked source path"));
        props.add("to", ToolSupport.prop("string", "mv only: destination path"));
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
        if ("clone".equals(action)) {
            String result = clone(args, ctx, useSystem ? system : null);
            return withFooter(result, backend, system);
        }
        try (Repository repo = open(ctx, args)) {
            // These actions read or rewrite the work tree/index: both backends
            // need one, and the system git would only fail with a less helpful
            // message on a bare repository.
            if (WORK_TREE_ACTIONS.contains(action)) {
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
                case "ls-remote" -> lsRemote(repo, args);
                case "reflog" -> reflog(repo, args);
                case "rev-list" -> revList(repo, args);
                case "merge-base" -> mergeBase(repo, args);
                case "branch" -> branch(repo, args);
                case "add" -> add(repo, args, ctx);
                case "commit" -> commit(repo, args, ctx);
                case "checkout" -> checkout(repo, args);
                case "reset" -> reset(repo, args);
                case "push" -> push(repo, args);
                case "fetch" -> fetch(repo, args);
                case "pull" -> pull(repo, args);
                case "merge" -> merge(repo, args, ctx);
                case "rebase" -> rebase(repo, args);
                case "cherry-pick" -> cherryPick(repo, args);
                case "stash" -> stash(repo, args, ctx);
                case "rm" -> rm(repo, args, ctx);
                case "mv" -> mv(repo, args, ctx);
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

    /// Clones `url` into `path` (default: the repository name derived from the
    /// URL) inside the workspace, checks out `branch` (default: remote HEAD),
    /// optionally shallow (`depth`). Both backends create parent directories
    /// and refuse a non-empty destination.
    private String clone(JsonObject args, ToolContext ctx, @Nullable SystemGit.Found system) throws Exception {
        String url = ToolSupport.requireStr(args, "url",
                new ToolException("url is required: the repository URL or local path to clone"));
        Path dir = cloneTarget(ctx, args, url);
        if (Files.isDirectory(dir)) {
            try (var listing = Files.list(dir)) {
                if (listing.findAny().isPresent()) {
                    throw new ToolException("clone target already exists and is not empty: " + dir
                            + " (pick another path, or use fetch/pull on the existing repository)");
                }
            }
        }
        String branch = GitPolicy.textArg(args, "branch");
        int depth = ToolSupport.intOr(args, "depth", 0);
        if (depth < 0) {
            throw new ToolException("depth must be a positive number of commits");
        }
        long since = System.currentTimeMillis() - 1000;
        String result;
        if (system != null) {
            result = SystemGit.clone(system, ctx, dir, url, branch, depth);
        } else {
            org.eclipse.jgit.api.CloneCommand command = Git.cloneRepository()
                    .setURI(url)
                    .setDirectory(dir.toFile())
                    .setCredentialsProvider(NON_INTERACTIVE)
                    .setTimeout(120);
            if (branch != null) {
                command.setBranch(branch);
            }
            if (depth > 0) {
                command.setDepth(depth);
            }
            try (Git git = command.call()) {
                Repository repo = git.getRepository();
                result = "cloned " + url + " into " + dir + "\nHEAD: " + headSummary(repo)
                        + "\nbranch: " + branchLabel(repo);
            } catch (GitAPIException | org.eclipse.jgit.api.errors.JGitInternalException e) {
                throw new ToolException("git clone failed: " + describe(e)
                        + " — the tool never prompts for credentials; a local path or an anonymous https "
                        + "remote works, an authenticated remote does not");
            }
        }
        // Hand over BOTH .git and the checked-out work tree: JGit writes as the
        // panel's root uid, and root-owned work-tree files would block the
        // agent's next Edit/Write (the .git-only handOver is not enough here).
        handOver(dir.resolve(".git"), ctx, since, 5000);
        handOver(dir, ctx, since, 5000);
        return result;
    }

    /// The clone destination: explicit `path` inside the workspace, or the
    /// repository name derived from the URL (last path segment minus `.git`).
    private static Path cloneTarget(ToolContext ctx, JsonObject args, String url) throws ToolException {
        String raw = GitPolicy.textArg(args, "path");
        if (raw != null) {
            return ctx.resolve(raw);
        }
        String name;
        try {
            String path = new URIish(url).getPath();
            String trimmed = path == null ? "" : path.replaceAll("/+$", "");
            int slash = trimmed.lastIndexOf('/');
            name = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        } catch (java.net.URISyntaxException e) {
            throw new ToolException("cannot parse the repository URL: " + url);
        }
        if (name.endsWith(".git")) {
            name = name.substring(0, name.length() - 4);
        }
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            throw new ToolException("cannot derive a directory name from " + url + "; pass path=");
        }
        return ctx.resolve(name);
    }

    private String status(Repository repo) throws Exception {
        requireWorkTree(repo, "status");
        Status st = new Git(repo).status().call();
        StringBuilder out = new StringBuilder();
        out.append("repo: ").append(repo.getWorkTree().getAbsolutePath()).append('\n');
        out.append("branch: ").append(branchLabel(repo)).append('\n');
        String tracking = trackingLine(repo);
        if (tracking != null) {
            out.append(tracking).append('\n');
        }
        out.append("HEAD: ").append(headSummary(repo)).append('\n');
        String state = inProgressState(repo);
        if (state != null) {
            out.append("state: ").append(state).append('\n');
        }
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
        GitPolicy.requireNotOption(name, "name");
        boolean force = ToolSupport.boolOr(args, "force", false);
        boolean delete = ToolSupport.boolOr(args, "delete", false);
        boolean all = ToolSupport.boolOr(args, "all", false);
        String contains = GitPolicy.textArg(args, "contains");
        GitPolicy.requireNotOption(contains, "contains");
        String startPoint = GitPolicy.textArg(args, "start_point");
        GitPolicy.requireNotOption(startPoint, "start_point");
        String setUpstream = GitPolicy.textArg(args, "set_upstream");
        GitPolicy.requireNotOption(setUpstream, "set_upstream");
        Git git = new Git(repo);

        if (delete) {
            if (name == null) {
                throw new ToolException("name is required with delete=true: the branch to delete");
            }
            try {
                git.branchDelete().setBranchNames(name).setForce(force).call();
            } catch (org.eclipse.jgit.api.errors.CannotDeleteCurrentBranchException e) {
                throw new ToolException("cannot delete the current branch: " + name);
            } catch (org.eclipse.jgit.api.errors.NotMergedException e) {
                throw new ToolException("branch " + name
                        + " is not fully merged; pass force=true to delete it anyway");
            } catch (GitAPIException e) {
                throw new ToolException("could not delete branch " + name + ": " + describe(e));
            }
            return "deleted branch " + name;
        }
        if (setUpstream != null) {
            String branchName = name;
            if (branchName == null) {
                branchName = currentBranch(repo);
                if (branchName == null || branchName.isBlank()) {
                    throw new ToolException("set_upstream needs name=: HEAD is detached");
                }
            }
            if (repo.exactRef("refs/heads/" + branchName) == null) {
                throw new ToolException("branch does not exist: " + branchName);
            }
            int slash = setUpstream.indexOf('/');
            if (slash <= 0 || slash == setUpstream.length() - 1) {
                throw new ToolException("set_upstream must be <remote>/<branch>, e.g. github/main; got: "
                        + setUpstream);
            }
            String remote = setUpstream.substring(0, slash);
            String remoteBranch = setUpstream.substring(slash + 1);
            if (repo.resolve("refs/remotes/" + setUpstream) == null) {
                throw new ToolException("remote-tracking branch not found: " + setUpstream
                        + " (fetch the remote first, then set_upstream)");
            }
            org.eclipse.jgit.lib.StoredConfig config = repo.getConfig();
            config.setString("branch", branchName, "remote", remote);
            config.setString("branch", branchName, "merge", "refs/heads/" + remoteBranch);
            config.save();
            return "branch " + branchName + " now tracks " + setUpstream;
        }
        if (name != null) {
            boolean existed = repo.exactRef("refs/heads/" + name) != null;
            if (existed && !force) {
                throw new ToolException("branch " + name + " already exists (pass force=true to move it)");
            }
            if (startPoint != null && repo.resolve(startPoint) == null) {
                throw new ToolException("cannot resolve start_point " + startPoint + unresolvedHint(repo));
            }
            org.eclipse.jgit.api.CreateBranchCommand command = git.branchCreate()
                    .setName(name)
                    .setForce(force);
            if (startPoint != null) {
                command.setStartPoint(startPoint);
            }
            Ref created;
            try {
                created = command.call();
            } catch (org.eclipse.jgit.api.errors.InvalidRefNameException e) {
                throw new ToolException("not a valid branch name: " + name);
            } catch (GitAPIException e) {
                throw new ToolException("could not create branch " + name + ": " + describe(e));
            }
            String at = created.getObjectId() == null ? "?" : created.getObjectId().abbreviate(8).name();
            return (existed ? "moved branch " : "created branch ") + Repository.shortenRefName(created.getName())
                    + (existed ? " to " : " at ") + at;
        }
        org.eclipse.jgit.api.ListBranchCommand list = git.branchList();
        if (all) {
            list.setListMode(org.eclipse.jgit.api.ListBranchCommand.ListMode.ALL);
        }
        if (contains != null) {
            if (repo.resolve(contains) == null) {
                throw new ToolException("cannot resolve " + contains + unresolvedHint(repo));
            }
            list.setContains(contains);
        }
        List<Ref> refs = list.call();
        String current = currentBranch(repo);
        List<String> names = new ArrayList<>();
        for (Ref ref : refs) {
            String shortName = Repository.shortenRefName(ref.getName());
            names.add(shortName.equals(current) ? "* " + shortName : "  " + shortName);
        }
        if (names.isEmpty()) {
            if (contains != null) {
                return "no branches contain " + contains;
            }
            return "no branches yet (no commits); current: " + branchLabel(repo);
        }
        return "branches:\n" + String.join("\n", sort(names));
    }

    /// Refs advertised by a remote, without fetching into the local repository.
    private String lsRemote(Repository repo, JsonObject args) throws Exception {
        String remote = GitPolicy.textArg(args, "remote");
        GitPolicy.requireNotOption(remote, "remote");
        if (remote == null) {
            remote = "origin";
        }
        java.util.Collection<Ref> refs;
        try {
            refs = new Git(repo).lsRemote()
                    .setRemote(remote)
                    .setCredentialsProvider(NON_INTERACTIVE)
                    .setTimeout(30)
                    .call();
        } catch (GitAPIException e) {
            throw new ToolException("git ls-remote " + remote + " failed: " + describe(e)
                    + jgitRemoteHint(remote));
        }
        return lsRemoteBody(remote, refs.stream()
                .filter(ref -> ref.getObjectId() != null)
                .map(ref -> "  " + ref.getObjectId().name() + " " + ref.getName())
                .toList());
    }

    static String lsRemoteBody(String remote, List<String> lines) {
        if (lines.isEmpty()) {
            return "no refs advertised by " + remote;
        }
        return ToolSupport.bound("remote refs from " + remote + ":\n" + String.join("\n", sort(lines)),
                MAX_STATUS_CHARS);
    }

    /// Why a JGit remote call failed, with the one limitation this build has:
    /// the panel bundles JGit core only — no SSH transport.
    static String jgitRemoteHint(String remote) {
        if (remote != null && (remote.startsWith("ssh://") || remote.startsWith("git@")
                || (remote.contains("@") && remote.contains(":") && !remote.contains("://")))) {
            return " — JGit in this build is core-only (no SSH transport); use backend=system or backend=auto "
                    + "with a system git";
        }
        return " — the tool never prompts for credentials; a local path remote or an anonymous https remote "
                + "works, an SSH remote needs the system git backend";
    }

    /// Local reflog entries for a ref, newest first.
    private String reflog(Repository repo, JsonObject args) throws Exception {
        String ref = GitPolicy.textArg(args, "ref");
        GitPolicy.requireNotOption(ref, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        int limit = Math.max(1, Math.min(100, ToolSupport.intOr(args, "limit", 20)));
        String readerRef = ref;
        if (repo.exactRef(readerRef) == null && repo.exactRef("refs/heads/" + ref) != null) {
            readerRef = "refs/heads/" + ref;
        }
        org.eclipse.jgit.lib.ReflogReader reader = repo.getReflogReader(readerRef);
        if (reader == null) {
            return "no reflog for " + ref;
        }
        List<org.eclipse.jgit.lib.ReflogEntry> entries = reader.getReverseEntries(limit);
        if (entries.isEmpty()) {
            return "no reflog for " + ref;
        }
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            org.eclipse.jgit.lib.ReflogEntry entry = entries.get(i);
            String id = entry.getNewId() == null ? "00000000" : entry.getNewId().abbreviate(8).name();
            String comment = entry.getComment() == null ? "" : entry.getComment();
            lines.add("  " + ref + "@{" + i + "} " + id + " " + comment);
        }
        return ToolSupport.bound("reflog " + ref + ":\n" + String.join("\n", lines), MAX_STATUS_CHARS);
    }

    /// Commits, left/right counts over A...B, or an ancestor test with
    /// `contains` + `ref`. JGit has no RevListCommand: the walk is done here
    /// with the same semantics as git rev-list / git log --format.
    private String revList(Repository repo, JsonObject args) throws Exception {
        String contains = GitPolicy.textArg(args, "contains");
        GitPolicy.requireNotOption(contains, "contains");
        if (contains != null) {
            String tipRef = GitPolicy.textArg(args, "ref");
            GitPolicy.requireNotOption(tipRef, "ref");
            if (tipRef == null) {
                tipRef = "HEAD";
            }
            ObjectId ancestorId = resolveCommitish(repo, contains);
            ObjectId tipId = resolveCommitish(repo, tipRef);
            boolean yes;
            try (org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
                yes = walk.isMergedInto(walk.parseCommit(ancestorId), walk.parseCommit(tipId));
            }
            return containsAnswer(tipRef, contains, yes);
        }
        String range = GitPolicy.textArg(args, "range");
        GitPolicy.requireNotOption(range, "range");
        if (range == null) {
            throw new ToolException("range is required (or contains=<commit> with ref=<tip>)");
        }
        if (ToolSupport.boolOr(args, "left_right", false)) {
            int idx = range.indexOf("...");
            if (idx <= 0 || idx + 3 >= range.length()) {
                throw new ToolException("left_right=true needs range=A...B");
            }
            String leftRef = range.substring(0, idx).trim();
            String rightRef = range.substring(idx + 3).trim();
            if (leftRef.isEmpty() || rightRef.isEmpty()) {
                throw new ToolException("left_right=true needs range=A...B with both sides named");
            }
            ObjectId leftId = resolveCommitish(repo, leftRef);
            ObjectId rightId = resolveCommitish(repo, rightRef);
            long left = countExclusive(repo, leftId, rightId);
            long right = countExclusive(repo, rightId, leftId);
            return leftRightBody(range, left, right);
        }
        int limit = Math.max(1, Math.min(100, ToolSupport.intOr(args, "limit", 20)));
        String tipRef = range;
        String excludeRef = null;
        int dots = range.indexOf("..");
        if (dots >= 0) {
            if (range.startsWith("...", dots)) {
                throw new ToolException("range A...B needs left_right=true (or use A..B to list commits)");
            }
            excludeRef = range.substring(0, dots).trim();
            tipRef = range.substring(dots + 2).trim();
            if (excludeRef.isEmpty() || tipRef.isEmpty()) {
                throw new ToolException("range must name both sides, e.g. main..feature");
            }
        }
        ObjectId tipId = resolveCommitish(repo, tipRef);
        ObjectId excludeId = excludeRef == null ? null : resolveCommitish(repo, excludeRef);
        List<String> lines = new ArrayList<>();
        try (org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            walk.markStart(walk.parseCommit(tipId));
            if (excludeId != null) {
                walk.markUninteresting(walk.parseCommit(excludeId));
            }
            for (RevCommit commit : walk) {
                if (lines.size() >= limit) {
                    break;
                }
                lines.add(revListLine(commit.abbreviate(8).name(),
                        DATE.format(commit.getAuthorIdent().getWhenAsInstant()),
                        commit.getAuthorIdent().getName(), commit.getShortMessage()));
            }
        }
        if (lines.isEmpty()) {
            return "no commits in " + range;
        }
        return ToolSupport.bound("rev-list " + range + ":\n" + String.join("\n", lines), MAX_STATUS_CHARS);
    }

    /// Commits reachable from `startId` and not from `baseId`.
    private static long countExclusive(Repository repo, ObjectId startId, ObjectId baseId) throws IOException {
        long count = 0;
        try (org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            walk.markStart(walk.parseCommit(startId));
            walk.markUninteresting(walk.parseCommit(baseId));
            for (RevCommit ignored : walk) {
                count++;
            }
        }
        return count;
    }

    static String leftRightBody(String range, long left, long right) {
        return "rev-list " + range + ":\n  left: " + left + "\n  right: " + right;
    }

    static String containsAnswer(String tipRef, String contains, boolean yes) {
        return "ref " + tipRef + " contains " + contains + ": " + (yes ? "yes" : "no");
    }

    static String revListLine(String shortSha, String date, String author, String subject) {
        return shortSha + " " + date + " " + author + " " + subject;
    }

    /// Common ancestor commit(s) of two revisions.
    private String mergeBase(Repository repo, JsonObject args) throws Exception {
        String ref = GitPolicy.textArg(args, "ref");
        GitPolicy.requireNotOption(ref, "ref");
        if (ref == null) {
            ref = "HEAD";
        }
        String other = ToolSupport.requireStr(args, "other",
                new ToolException("other is required: the second revision for merge-base"));
        GitPolicy.requireNotOption(other, "other");
        ObjectId firstId = resolveCommitish(repo, ref);
        ObjectId secondId = resolveCommitish(repo, other);
        List<String> bases = new ArrayList<>();
        try (org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            walk.markStart(walk.parseCommit(firstId));
            walk.markStart(walk.parseCommit(secondId));
            walk.setRevFilter(org.eclipse.jgit.revwalk.filter.RevFilter.MERGE_BASE);
            for (RevCommit commit : walk) {
                bases.add(commit.getName());
            }
        }
        return mergeBaseBody(ref, other, bases);
    }

    static String mergeBaseBody(String ref, String other, List<String> bases) {
        if (bases.isEmpty()) {
            return "no merge-base between " + ref + " and " + other;
        }
        return "merge-base " + ref + " " + other + ":\n  " + String.join("\n  ", sort(bases));
    }

    /// Resolves a commit-ish to an object id, with the same actionable error
    /// both backends return.
    private static ObjectId resolveCommitish(Repository repo, String ref) throws ToolException {
        ObjectId id;
        try {
            id = repo.resolve(ref);
        } catch (IOException e) {
            id = null;
        }
        if (id == null) {
            throw new ToolException("cannot resolve " + ref + unresolvedHint(repo));
        }
        return id;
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

    /// A commit message resolved from `message` or `message_file` (like
    /// `git commit -F`). Shared by both backends so the rules cannot drift.
    record CommitMessage(String text, boolean fromFile) {
    }

    static CommitMessage commitMessage(JsonObject args, ToolContext ctx) throws ToolException {
        String message = GitPolicy.textArg(args, "message");
        String file = GitPolicy.textArg(args, "message_file");
        if (message != null && file != null) {
            throw new ToolException("pass either message or message_file, not both");
        }
        if (file != null) {
            if (PermissionGate.secretMarker(file) != null) {
                throw new ToolException("access to message_file is blocked: it names a secret or panel-private path: " + file);
            }
            Path path = ctx.resolve(file);
            if (PermissionGate.secretMarker(path.toString()) != null) {
                throw new ToolException("access to message_file is blocked: it names a secret or panel-private path: " + file);
            }
            if (!Files.isRegularFile(path)) {
                throw new ToolException("message_file is not a regular file: " + file);
            }
            if (!AgentAccess.canRead(path)) {
                throw new ToolException("无权读取 message_file（当前 agent 身份不可读）: " + file);
            }
            String text;
            try {
                if (Files.size(path) > 1024 * 1024) {
                    throw new ToolException("message_file is too large (max 1 MiB commit message file): " + file);
                }
                text = Files.readString(path, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new ToolException("could not read message_file " + file + ": " + e.getMessage());
            }
            if (text.isBlank()) {
                throw new ToolException("message_file is empty: " + file);
            }
            return new CommitMessage(text, true);
        }
        if (message == null) {
            throw new ToolException("message or message_file is required: describe the commit");
        }
        return new CommitMessage(message, false);
    }

    private String commit(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "commit");
        CommitMessage resolved = commitMessage(args, ctx);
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
        var command = git.commit().setMessage(resolved.text()).setAuthor(who).setCommitter(who);
        if (resolved.fromFile()) {
            // `git commit -F` defaults to the `whitespace` cleanup (trailing
            // whitespace/blank lines stripped, `#` lines kept). Spell it out in
            // JGit so both backends commit the exact same message.
            command.setCleanupMode(org.eclipse.jgit.lib.CommitConfig.CleanupMode.WHITESPACE);
        }
        RevCommit commit = command.call();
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

    // ------------------------------------------------- branch integration actions

    /// Fetches refs from a remote (or URL) into the remote-tracking refs.
    private String fetch(Repository repo, JsonObject args) throws Exception {
        String remote = GitPolicy.textArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        org.eclipse.jgit.api.FetchCommand command = new Git(repo).fetch()
                .setRemote(remote)
                .setRemoveDeletedRefs(true)
                .setCredentialsProvider(NON_INTERACTIVE)
                .setTimeout(30);
        org.eclipse.jgit.transport.FetchResult result;
        try {
            result = command.call();
        } catch (GitAPIException e) {
            throw new ToolException("git fetch failed: " + describe(e)
                    + " — the tool never prompts for credentials; a local path remote or an anonymous https "
                    + "remote works, an authenticated remote does not");
        }
        return fetchSummary(remote, result);
    }

    /// Fetch + merge (or rebase) the upstream branch into the current one.
    private String pull(Repository repo, JsonObject args) throws Exception {
        requireWorkTree(repo, "pull");
        String remote = GitPolicy.textArg(args, "remote");
        if (remote == null) {
            remote = "origin";
        }
        boolean rebase = ToolSupport.boolOr(args, "rebase", false);
        org.eclipse.jgit.api.PullCommand command = new Git(repo).pull()
                .setRemote(remote)
                .setRebase(rebase)
                .setCredentialsProvider(NON_INTERACTIVE)
                .setTimeout(30);
        String branch = GitPolicy.textArg(args, "branch");
        if (branch != null) {
            command.setRemoteBranchName(branch);
        }
        org.eclipse.jgit.api.PullResult result;
        try {
            result = command.call();
        } catch (GitAPIException e) {
            throw new ToolException("git pull failed: " + describe(e));
        }
        StringBuilder out = new StringBuilder();
        out.append("pulled from ").append(remote).append(":\n");
        out.append(fetchSummaryBody(result.getFetchResult())).append('\n');
        if (rebase && result.getRebaseResult() != null) {
            out.append(rebaseBody(result.getRebaseResult()));
        } else if (result.getMergeResult() != null) {
            out.append(mergeBody(result.getMergeResult()));
        }
        return ToolSupport.bound(out.toString().stripTrailing(), MAX_STATUS_CHARS);
    }

    /// Merges `ref` (a branch, tag or commit) into the current branch.
    private String merge(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "merge");
        if (ToolSupport.boolOr(args, "abort", false)) {
            new Git(repo).reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).call();
            return "merge aborted; working tree reset to HEAD";
        }
        String ref = ToolSupport.requireStr(args, "ref",
                new ToolException("ref is required: the branch, tag or commit to merge (or abort=true to abort)"));
        ObjectId id = repo.resolve(ref);
        if (id == null) {
            throw new ToolException("cannot resolve " + ref + unresolvedHint(repo));
        }
        applyIdentity(repo, args);
        String message = GitPolicy.textArg(args, "message");
        org.eclipse.jgit.api.MergeCommand command = new Git(repo).merge()
                .include(ref, id)
                .setCommit(!ToolSupport.boolOr(args, "no_commit", false))
                .setSquash(ToolSupport.boolOr(args, "squash", false));
        if (message != null) {
            command.setMessage(message);
        } else {
            command.setMessage("Merge " + ref);
        }
        org.eclipse.jgit.api.MergeResult result = command.call();
        String body = mergeBody(result);
        if (!result.getMergeStatus().isSuccessful()) {
            throw new ToolException("git merge did not succeed:\n" + body);
        }
        return body;
    }

    /// Replays the current branch on top of `ref`, or continues/skips/aborts
    /// an in-progress rebase (`op`).
    private String rebase(Repository repo, JsonObject args) throws Exception {
        requireWorkTree(repo, "rebase");
        applyIdentity(repo, args);
        String op = GitPolicy.textArg(args, "op");
        org.eclipse.jgit.api.RebaseCommand command = new Git(repo).rebase();
        if (op != null) {
            org.eclipse.jgit.api.RebaseCommand.Operation operation = switch (op.toLowerCase(Locale.ROOT)) {
                case "continue" -> org.eclipse.jgit.api.RebaseCommand.Operation.CONTINUE;
                case "skip" -> org.eclipse.jgit.api.RebaseCommand.Operation.SKIP;
                case "abort" -> org.eclipse.jgit.api.RebaseCommand.Operation.ABORT;
                default -> throw new ToolException("op must be continue, skip or abort");
            };
            command.setOperation(operation);
        } else {
            String ref = ToolSupport.requireStr(args, "ref",
                    new ToolException("ref is required: the upstream branch/commit to rebase onto (or op=continue|skip|abort)"));
            command.setUpstream(ref);
        }
        org.eclipse.jgit.api.RebaseResult result;
        try {
            result = command.call();
        } catch (org.eclipse.jgit.api.errors.RefNotFoundException e) {
            throw new ToolException("cannot resolve the rebase upstream: " + describe(e));
        }
        String body = rebaseBody(result);
        if (!result.getStatus().isSuccessful()) {
            throw new ToolException("git rebase did not succeed:\n" + body);
        }
        return body;
    }

    /// Applies the change introduced by `ref` onto the current branch.
    private String cherryPick(Repository repo, JsonObject args) throws Exception {
        requireWorkTree(repo, "cherry-pick");
        applyIdentity(repo, args);
        String ref = ToolSupport.requireStr(args, "ref",
                new ToolException("ref is required: the commit to cherry-pick"));
        ObjectId id = repo.resolve(ref);
        if (id == null) {
            throw new ToolException("cannot resolve " + ref + unresolvedHint(repo));
        }
        org.eclipse.jgit.api.CherryPickResult result = new Git(repo).cherryPick().include(id).call();
        StringBuilder out = new StringBuilder();
        out.append("cherry-pick ").append(result.getStatus());
        if (result.getNewHead() != null) {
            out.append('\n').append("HEAD: ").append(result.getNewHead().abbreviate(8).name())
                    .append(' ').append(result.getNewHead().getShortMessage());
        }
        if (result.getFailingPaths() != null && !result.getFailingPaths().isEmpty()) {
            out.append('\n').append("conflicts:\n  ")
                    .append(String.join("\n  ", sort(new ArrayList<>(result.getFailingPaths().keySet()))));
        }
        if (result.getStatus() != org.eclipse.jgit.api.CherryPickResult.CherryPickStatus.OK) {
            throw new ToolException("git cherry-pick did not succeed:\n" + out);
        }
        return out.toString();
    }

    /// Stashes working-tree changes (`op=push`, default), lists them (`list`),
    /// applies (`apply`/`pop`) or drops (`drop`) a stash entry.
    private String stash(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "stash");
        String op = GitPolicy.textArg(args, "op");
        if (op == null) {
            op = "push";
        }
        Git git = new Git(repo);
        switch (op.toLowerCase(Locale.ROOT)) {
            case "list" -> {
                java.util.Collection<RevCommit> stashes = git.stashList().call();
                if (stashes.isEmpty()) {
                    return "no stashes";
                }
                List<String> lines = new ArrayList<>();
                int index = 0;
                for (RevCommit commit : stashes) {
                    lines.add("stash@{" + index + "} " + commit.abbreviate(8).name() + " "
                            + DATE.format(commit.getCommitterIdent().getWhenAsInstant()) + " "
                            + commit.getShortMessage());
                    index++;
                }
                return ToolSupport.bound("stashes:\n  " + String.join("\n  ", lines), MAX_STATUS_CHARS);
            }
            case "push" -> {
                applyIdentity(repo, args);
                org.eclipse.jgit.api.StashCreateCommand command = git.stashCreate()
                        .setIncludeUntracked(ToolSupport.boolOr(args, "include_untracked", false));
                String message = GitPolicy.textArg(args, "message");
                if (message != null) {
                    command.setWorkingDirectoryMessage(message);
                }
                RevCommit commit = command.call();
                if (commit == null) {
                    return "no local changes to save";
                }
                return "stashed changes as " + commit.abbreviate(8).name() + " " + commit.getShortMessage();
            }
            case "apply", "pop" -> {
                int index = stashIndex(args);
                git.stashApply().setStashRef("stash@{" + index + "}").call();
                if ("pop".equals(op.toLowerCase(Locale.ROOT))) {
                    git.stashDrop().setStashRef(index).call();
                    return "applied and dropped stash@{" + index + "}";
                }
                return "applied stash@{" + index + "}";
            }
            case "drop" -> {
                int index = stashIndex(args);
                git.stashDrop().setStashRef(index).call();
                return "dropped stash@{" + index + "}";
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

    /// Removes tracked files from the work tree and the index (`cached=true`
    /// only untracks them).
    private String rm(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "rm");
        List<String> patterns = new ArrayList<>();
        String single = GitPolicy.textArg(args, "path");
        if (single != null) {
            patterns.add(repoRelPath(repo, ctx, single));
        }
        JsonElement array = args.get("paths");
        if (array != null && array.isJsonArray()) {
            for (JsonElement el : array.getAsJsonArray()) {
                if (el.isJsonPrimitive()) {
                    patterns.add(repoRelPath(repo, ctx, el.getAsString()));
                }
            }
        }
        if (patterns.isEmpty()) {
            throw new ToolException("path or paths is required: the tracked file(s) to remove");
        }
        boolean cached = ToolSupport.boolOr(args, "cached", false);
        org.eclipse.jgit.api.RmCommand command = new Git(repo).rm().setCached(cached);
        for (String pattern : patterns) {
            command.addFilepattern(pattern);
        }
        command.call();
        return (cached ? "untracked (kept on disk):\n  " : "removed:\n  ")
                + String.join("\n  ", sort(patterns));
    }

    /// Renames/moves a tracked file in the work tree and stages the rename.
    /// JGit has no rename command, so this moves the file and stages both sides.
    private String mv(Repository repo, JsonObject args, ToolContext ctx) throws Exception {
        requireWorkTree(repo, "mv");
        String from = ToolSupport.requireStr(args, "from",
                new ToolException("from is required: the tracked source path"));
        String to = ToolSupport.requireStr(args, "to",
                new ToolException("to is required: the destination path"));
        Path source = ctx.resolve(from).toAbsolutePath().normalize();
        Path target = ctx.resolve(to).toAbsolutePath().normalize();
        Path root = repo.getWorkTree().toPath().toAbsolutePath().normalize();
        if (!source.startsWith(root) || !target.startsWith(root)) {
            throw new ToolException("from/to must stay inside the repository " + root);
        }
        if (!Files.isRegularFile(source)) {
            throw new ToolException("not a file: " + source);
        }
        if (Files.exists(target)) {
            throw new ToolException("destination already exists: " + target);
        }
        String fromRel = root.relativize(source).toString().replace('\\', '/');
        String toRel = root.relativize(target).toString().replace('\\', '/');
        Files.createDirectories(target.getParent());
        Files.move(source, target);
        Git git = new Git(repo);
        git.add().addFilepattern(toRel).call();
        git.rm().addFilepattern(fromRel).call();
        return "renamed " + fromRel + " -> " + toRel + " (staged)";
    }

    // ------------------------------------------------- result formatting helpers

    /// The one-line state of an in-progress merge/rebase/cherry-pick, or null.
    static @Nullable String inProgressState(Repository repo) {
        org.eclipse.jgit.lib.RepositoryState state = repo.getRepositoryState();
        return switch (state) {
            case MERGING, MERGING_RESOLVED -> "merge in progress";
            case CHERRY_PICKING, CHERRY_PICKING_RESOLVED -> "cherry-pick in progress";
            case REVERTING, REVERTING_RESOLVED -> "revert in progress";
            case REBASING, REBASING_REBASING, REBASING_MERGE, REBASING_INTERACTIVE -> "rebase in progress";
            case BISECTING -> "bisect in progress";
            default -> null;
        };
    }

    static String unresolvedHint(Repository repo) {
        try {
            if (repo.resolve("HEAD") == null) {
                return " (the repository has no commits yet)";
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    /// Fetch summary lines: one per updated tracking ref, or "(no ref updates)".
    static String fetchSummaryBody(org.eclipse.jgit.transport.FetchResult result) {
        List<String> lines = new ArrayList<>();
        for (org.eclipse.jgit.transport.TrackingRefUpdate update : result.getTrackingRefUpdates()) {
            lines.add("  " + update.getResult() + " " + update.getLocalName()
                    + " " + update.getNewObjectId().abbreviate(8).name());
        }
        String messages = result.getMessages();
        if (messages != null && !messages.isBlank()) {
            lines.add(messages.strip());
        }
        return lines.isEmpty() ? "(no ref updates)" : String.join("\n", lines);
    }

    private String fetchSummary(String remote, org.eclipse.jgit.transport.FetchResult result) {
        return "fetched from " + remote + ":\n" + fetchSummaryBody(result);
    }

    /// Merge result body shared by merge and pull.
    static String mergeBody(org.eclipse.jgit.api.MergeResult result) {
        StringBuilder out = new StringBuilder();
        out.append("merge ").append(result.getMergeStatus());
        if (result.getNewHead() != null) {
            out.append('\n').append("HEAD: ").append(result.getNewHead().abbreviate(8).name());
        }
        if (result.getConflicts() != null && !result.getConflicts().isEmpty()) {
            out.append('\n').append("conflicts:\n  ")
                    .append(String.join("\n  ", sort(new ArrayList<>(result.getConflicts().keySet()))));
            out.append('\n').append("resolve the conflicts, then action=add and action=commit");
        }
        return out.toString();
    }

    /// Rebase result body shared by rebase and pull --rebase.
    static String rebaseBody(org.eclipse.jgit.api.RebaseResult result) {
        StringBuilder out = new StringBuilder();
        out.append("rebase ").append(result.getStatus());
        if (result.getCurrentCommit() != null) {
            out.append('\n').append("at: ").append(result.getCurrentCommit().abbreviate(8).name())
                    .append(' ').append(result.getCurrentCommit().getShortMessage());
        }
        if (result.getConflicts() != null && !result.getConflicts().isEmpty()) {
            out.append('\n').append("conflicts:\n  ").append(String.join("\n  ", sort(result.getConflicts())));
            out.append('\n').append("resolve the conflicts, action=add, then action=rebase op=continue "
                    + "(or op=skip / op=abort)");
        }
        return out.toString();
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

    /// JGit's merge/rebase/cherry-pick/stash read the committer identity from
    /// the repository config (they expose no per-call setter). When the call
    /// carries explicit author_name/author_email, persist them into the local
    /// config first so those commands use the same identity as `commit`.
    private static void applyIdentity(Repository repo, JsonObject args) throws ToolException {
        String name = GitPolicy.textArg(args, "author_name");
        String email = GitPolicy.textArg(args, "author_email");
        if (name == null && email == null) {
            return;
        }
        // Validate the full identity (explicit args or existing config) so a
        // missing one fails with the same actionable message as `commit`.
        identity(repo, args);
        try {
            org.eclipse.jgit.lib.StoredConfig config = repo.getConfig();
            if (name != null) {
                config.setString("user", null, "name", name.trim());
            }
            if (email != null) {
                config.setString("user", null, "email", email.trim());
            }
            config.save();
        } catch (IOException e) {
            throw new ToolException("could not set the git identity: " + describe(e));
        }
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

    /// The `upstream: …` line for `status`, or null when the current branch
    /// tracks nothing. Reads the local remote-tracking ref only (no network).
    static @Nullable String trackingLine(Repository repo) {
        String branch = currentBranch(repo);
        if (branch == null || branch.isBlank()) {
            return null;
        }
        try {
            org.eclipse.jgit.lib.BranchTrackingStatus status =
                    org.eclipse.jgit.lib.BranchTrackingStatus.of(repo, branch);
            if (status == null) {
                return null;
            }
            String upstream = status.getRemoteTrackingBranch();
            if (upstream != null) {
                upstream = Repository.shortenRefName(upstream);
            }
            return trackingLine(upstream == null ? "(unknown)" : upstream,
                    status.getAheadCount(), status.getBehindCount());
        } catch (IOException e) {
            return null;
        }
    }

    static String trackingLine(String upstream, int ahead, int behind) {
        return "upstream: " + upstream + " (ahead " + ahead + ", behind " + behind + ")";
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
        handOver(gitDirPath, ctx, sinceMillis, 500);
    }

    /// Same, with an explicit cap: a clone can create thousands of files.
    static void handOver(Path gitDirPath, ToolContext ctx, long sinceMillis, int maxFiles) {
        Path gitDir = gitDirPath.toAbsolutePath().normalize();
        try (var stream = Files.walk(gitDir, 16)) {
            int handed = 0;
            for (Path path : stream.toList()) {
                if (handed >= maxFiles) {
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
        } catch (IOException | java.io.UncheckedIOException ignored) {
            // JGit / 系统 git 的后台 GC 会在遍历时瞬时增删 .git/*.lock（如 gc.log.lock）；
            // Files.walk 把列目录后文件消失的 NoSuchFileException 包成 UncheckedIOException，
            // 这里的属主交接本来就是尽力而为，绝不能让交接把已成功的 git 动作变成失败。
        }
    }
}
