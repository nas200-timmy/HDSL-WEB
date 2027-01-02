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
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The `Git` tool: the system `git` executable when the host has one, the
/// panel's built-in pure-Java JGit when it does not (trimmed container /
/// BusyBox). Every test runs against a real repository, and the JGit backend
/// is exercised explicitly so the fallback never depends on the test machine.
class GitToolTest {

    @TempDir
    Path workspace;

    private ToolContext ctx() {
        return new DefaultToolContext(workspace, () -> false);
    }

    /// A context whose `wrapCommand` redirects every child process to a path
    /// that does not exist — a host with no usable `git` at all.
    private ToolContext noSystemGitCtx() {
        return new DefaultToolContext(workspace, () -> false, null,
                argv -> java.util.List.of("/nonexistent/git-for-test"), env -> {
        });
    }

    private static void skipWithoutSystemGit(ToolContext ctx) {
        SystemGit.Found found = SystemGit.probe(ctx);
        org.junit.jupiter.api.Assumptions.assumeTrue(found != null, "no system git on this machine");
    }

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    private static JsonObject commitArgs(String message, String... kv) {
        JsonObject o = args("action", "commit", "message", message);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        o.addProperty("author_name", "nas200-timmy");
        o.addProperty("author_email", "nas200-timmy@users.noreply.github.com");
        return o;
    }

    private String run(JsonObject args) throws Exception {
        return new GitTool().execute(args, ctx());
    }

    @Test
    void initAddCommitLogStatusDiffRoundTrip() throws Exception {
        String init = run(args("action", "init"));
        assertTrue(init.contains("initialized"), init);
        assertTrue(Files.isDirectory(workspace.resolve(".git")));

        Files.writeString(workspace.resolve("a.txt"), "one\n");
        String status = run(args("action", "status"));
        assertTrue(status.contains("branch: main"), status);
        assertTrue(status.contains("untracked"), status);
        assertTrue(status.contains("a.txt"), status);
        assertTrue(status.contains("no commits yet"), status);

        String staged = run(args("action", "add"));
        assertTrue(staged.contains("A a.txt"), staged);
        assertTrue(run(args("action", "status")).contains("staged (index vs HEAD)"), "staged group");

        String committed = run(commitArgs("feat: first commit"));
        assertTrue(committed.contains("commit "), committed);
        assertTrue(committed.contains("A a.txt"), committed);
        assertTrue(run(args("action", "status")).contains("working tree clean"));

        String log = run(args("action", "log"));
        assertTrue(log.contains("feat: first commit"), log);
        assertTrue(log.contains("nas200-timmy"), log);

        // Working tree change shows in status and diff, not yet staged.
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\n");
        String dirty = run(args("action", "status"));
        assertTrue(dirty.contains("unstaged (working tree vs index)"), dirty);
        String diff = run(args("action", "diff"));
        assertTrue(diff.contains("+two"), diff);
        assertTrue(run(args("action", "diff", "staged", "true")).contains("no staged changes"));

        // add_all stages and commits in one call.
        JsonObject commitAll = commitArgs("feat: second commit");
        commitAll.addProperty("add_all", true);
        assertTrue(run(commitAll).contains("M a.txt"));
        assertEquals(2, run(args("action", "log")).split("\n\n").length, "two commits in log");
    }

    /// `path` narrows diff/log to one file, but naming the repository root must
    /// behave like no filter at all — JGit's `addPath(".")` matches nothing, so
    /// passing the root through verbatim would hide every change and commit.
    @Test
    void pathArgFiltersDiffAndLogButTheRepositoryRootDoesNot() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        JsonObject first = commitArgs("touch a");
        first.addProperty("add_all", true);
        run(first);
        Files.writeString(workspace.resolve("b.txt"), "two\n");
        JsonObject second = commitArgs("touch b");
        second.addProperty("add_all", true);
        run(second);
        Files.writeString(workspace.resolve("a.txt"), "one\nmore\n");

        assertTrue(run(args("action", "diff", "path", workspace.toString())).contains("+more"));
        String onlyB = run(args("action", "diff", "path", "b.txt"));
        assertTrue(onlyB.contains("no working tree changes"), onlyB);
        assertTrue(run(args("action", "log", "path", workspace.toString())).contains("touch b"));
        String logA = run(args("action", "log", "path", "a.txt"));
        assertTrue(logA.contains("touch a"), logA);
        assertFalse(logA.contains("touch b"), logA);
    }

    @Test
    void addStagesDeletionsToo() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("gone.txt"), "bye\n");
        JsonObject first = commitArgs("add gone.txt");
        first.addProperty("add_all", true);
        run(first);

        Files.delete(workspace.resolve("gone.txt"));
        String staged = run(args("action", "add"));
        assertTrue(staged.contains("D gone.txt"), staged);
        assertTrue(run(commitArgs("remove file")).contains("D gone.txt"));
        assertTrue(run(args("action", "status")).contains("working tree clean"));
    }

    @Test
    void branchAndCheckoutRoundTrip() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(commitArgs("first", "add_all", "true"));

        String created = run(args("action", "branch", "name", "feature"));
        assertTrue(created.contains("created branch feature"), created);
        assertTrue(run(args("action", "branch")).contains("feature"), "branch listed");
        assertTrue(run(args("action", "branch")).contains("* main"), "current branch marked");

        String checkedOut = run(args("action", "checkout", "ref", "feature"));
        assertTrue(checkedOut.contains("feature"), checkedOut);
        assertTrue(run(args("action", "status")).contains("branch: feature"));

        String newBranch = run(args("action", "checkout", "ref", "fix-1", "create", "true"));
        assertTrue(newBranch.contains("fix-1"), newBranch);
        assertTrue(run(args("action", "status")).contains("branch: fix-1"));
    }

    @Test
    void resetSoftUndoesACommitAndKeepsTheChangesStaged() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(commitArgs("first", "add_all", "true"));
        Files.writeString(workspace.resolve("b.txt"), "two\n");
        run(commitArgs("second", "add_all", "true"));
        assertEquals(2, run(args("action", "log")).split("\n\n").length);

        String reset = run(args("action", "reset", "ref", "HEAD~1", "mode", "soft"));
        assertTrue(reset.contains("first"), reset);
        String log = run(args("action", "log"));
        assertFalse(log.contains("second"), log);
        String status = run(args("action", "status"));
        assertTrue(status.contains("A b.txt"), "changes kept staged after a soft reset:\n" + status);
    }

    @Test
    void pushToALocalBareRemoteNeedsNoCredentials() throws Exception {
        Path remote = workspace.resolve("remote.git");
        try (Git bare = Git.init().setBare(true).setDirectory(remote.toFile()).call()) {
            assertTrue(bare.getRepository().isBare());
        }
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(commitArgs("first", "add_all", "true"));

        String pushed = run(args("action", "push", "remote", remote.toString(), "branch", "main"));
        assertTrue(pushed.contains("pushed to"), pushed);
        assertTrue(pushed.contains("refs/heads/main"), pushed);

        try (Repository bare = new FileRepositoryBuilder().setGitDir(remote.toFile()).build()) {
            RevCommit head = bare.parseCommit(bare.resolve("refs/heads/main"));
            assertEquals("first", head.getShortMessage());
        }
    }

    @Test
    void aMissingIdentityIsAnActionableError() throws Exception {
        run(args("action", "init"));
        // Pin the local config to an empty identity so no ~/.gitconfig can
        // supply one behind the test's back.
        try (Repository repo = new FileRepositoryBuilder().setGitDir(workspace.resolve(".git").toFile()).build()) {
            repo.getConfig().setString("user", null, "name", "");
            repo.getConfig().setString("user", null, "email", "");
            repo.getConfig().save();
        }
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(args("action", "add"));
        ToolException error = assertThrows(ToolException.class,
                () -> run(args("action", "commit", "message", "no identity")));
        assertTrue(error.getMessage().contains("author_name"), error.getMessage());
    }

    @Test
    void commitReadsTheAuthorFromTheRepositoryConfig() throws Exception {
        run(args("action", "init"));
        try (Repository repo = new FileRepositoryBuilder().setGitDir(workspace.resolve(".git").toFile()).build()) {
            repo.getConfig().setString("user", null, "name", "config-user");
            repo.getConfig().setString("user", null, "email", "config@example.com");
            repo.getConfig().save();
        }
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(args("action", "commit", "message", "from config", "add_all", "true"));
        assertTrue(run(args("action", "log")).contains("config-user"));
    }

    @Test
    void pathsOutsideTheWorkspaceAndRepositoryAreRefused() throws Exception {
        Path outside = Files.createTempDirectory("git-outside-");
        try {
            try (Git ignored = Git.init().setDirectory(outside.toFile()).call()) {
                assertTrue(Files.isDirectory(outside.resolve(".git")));
            }
            assertThrows(ToolException.class, () -> run(args("action", "status", "path", outside.toString())));
            assertThrows(ToolException.class, () -> run(args("action", "status", "path", "../../etc")));
        } finally {
            try (var walk = Files.walk(outside)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        // A directory that is not a repository says so instead of failing obscurely.
        ToolException notRepo = assertThrows(ToolException.class, () -> run(args("action", "status")));
        assertTrue(notRepo.getMessage().contains("not a git repository"), notRepo.getMessage());
    }

    @Test
    void unknownActionIsRejected() {
        ToolException error = assertThrows(ToolException.class, () -> run(args("action", "bisect")));
        assertTrue(error.getMessage().contains("status"), error.getMessage());
    }

    /// 只读动作补齐：show（提交详情 / REV:path 文件内容）、ls-files、rev-parse、
    /// tag、remote，和 Bash 只读 git 白名单对齐。
    @Test
    void readOnlyActionsCoverShowLsFilesRevParseTagRemote() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        JsonObject first = commitArgs("first commit");
        first.addProperty("add_all", true);
        run(first);
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\n");
        JsonObject second = commitArgs("second commit");
        second.addProperty("add_all", true);
        run(second);
        try (Repository repo = new FileRepositoryBuilder()
                .setGitDir(workspace.resolve(".git").toFile()).build()) {
            try (Git git = new Git(repo)) {
                git.tag().setName("v1.0").call();
            }
            repo.getConfig().setString("remote", "origin", "url", "https://example.com/demo.git");
            repo.getConfig().save();
        }

        // ls-files：跟踪文件列表，可按路径过滤
        String files = run(args("action", "ls-files"));
        assertTrue(files.contains("a.txt"), files);
        assertTrue(run(args("action", "ls-files", "path", "a.txt")).contains("a.txt"));
        assertTrue(run(args("action", "ls-files", "path", "nope")).contains("no tracked files"));

        // rev-parse：解析完整 sha（与 show 的 commit 行一致）
        String sha = run(args("action", "rev-parse")).strip().split("\n")[0];
        assertEquals(40, sha.length(), sha);
        String head = run(args("action", "rev-parse", "ref", "HEAD~1")).strip().split("\n")[0];
        assertFalse(head.equals(sha), "HEAD~1 must differ from HEAD");
        ToolException badRef = assertThrows(ToolException.class,
                () -> run(args("action", "rev-parse", "ref", "no-such-ref")));
        assertTrue(badRef.getMessage().contains("cannot resolve"), badRef.getMessage());

        // show：默认 HEAD 的提交详情 + diff；REV:path 看文件内容
        String show = run(args("action", "show"));
        assertTrue(show.contains("commit " + sha), show);
        assertTrue(show.contains("second commit"), show);
        assertTrue(show.contains("+two"), show);
        assertTrue(run(args("action", "show", "ref", "HEAD~1")).contains("first commit"));
        String content = run(args("action", "show", "ref", "HEAD:a.txt"));
        assertTrue(content.contains("one") && content.contains("two"), content);
        assertTrue(run(args("action", "show", "ref", "HEAD")).contains("a.txt"));

        // tag / remote：只列表
        String tags = run(args("action", "tag"));
        assertTrue(tags.contains("tags:"), tags);
        assertTrue(tags.contains("v1.0"), tags);
        String remotes = run(args("action", "remote"));
        assertTrue(remotes.contains("remotes:"), remotes);
        assertTrue(remotes.contains("origin https://example.com/demo.git"), remotes);
    }

    @Test
    void logOnelineGivesOneLinePerCommit() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        JsonObject first = commitArgs("first commit\n\nbody line");
        first.addProperty("add_all", true);
        run(first);
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\n");
        JsonObject second = commitArgs("second commit");
        second.addProperty("add_all", true);
        run(second);

        String oneline = bodyOf(run(args("action", "log", "oneline", "true")));
        String[] lines = oneline.strip().split("\n");
        assertEquals(2, lines.length, oneline);
        assertTrue(lines[0].contains("second commit"), oneline);
        assertTrue(lines[1].contains("first commit"), oneline);
        assertFalse(oneline.contains("body line"), "oneline must drop the message body: " + oneline);
        // 默认仍是完整格式（带正文）
        assertTrue(run(args("action", "log")).contains("body line"));
    }

    @Test
    void diffStatSummarisesFilesInsteadOfFullDiff() throws Exception {
        run(args("action", "init"));
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        Files.writeString(workspace.resolve("b.txt"), "hello\n");
        JsonObject first = commitArgs("first");
        first.addProperty("add_all", true);
        run(first);
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\nthree\n");
        Files.writeString(workspace.resolve("b.txt"), "hello\nworld\n");

        String stat = run(args("action", "diff", "stat", "true"));
        assertTrue(stat.contains("a.txt | +2 -0"), stat);
        assertTrue(stat.contains("b.txt | +1 -0"), stat);
        assertTrue(stat.contains("2 files changed, 3 insertions(+), 0 deletions(-)"), stat);
        assertFalse(stat.contains("+two"), "stat must not include the full diff: " + stat);
        assertTrue(run(args("action", "diff")).contains("+two"), "default diff stays full");
    }

    // ---------------------------------------------------------------- backends

    /// `which` reports both backends and which one this call would use, so the
    /// agent never has to guess whether the host has a real git.
    @Test
    void whichReportsSystemGitAndJGit() throws Exception {
        String out = run(args("action", "which"));
        assertTrue(out.contains("JGit:"), out);
        assertTrue(out.contains("system git:"), out);
        assertTrue(out.contains("this call's backend:"), out);
        assertFalse(out.contains("[backend:"), "which reports instead of running: " + out);
        String forced = run(args("action", "which", "backend", "jgit"));
        assertTrue(forced.contains("JGit（backend=jgit 强制）"), forced);
    }

    /// The built-in JGit backend still does the whole flow on its own — that is
    /// the fallback for a machine with no git at all.
    @Test
    void forcedJgitBackendDoesTheWholeFlowAndSaysSo() throws Exception {
        String init = run(args("action", "init", "backend", "jgit"));
        assertTrue(init.contains("initialized"), init);
        assertTrue(init.contains("[backend: JGit"), init);
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        String staged = run(args("action", "add", "backend", "jgit"));
        assertTrue(staged.contains("A a.txt"), staged);
        assertTrue(staged.contains("[backend: JGit"), staged);
        String committed = run(commitArgs("jgit commit", "backend", "jgit"));
        assertTrue(committed.contains("commit "), committed);
        assertTrue(committed.contains("[backend: JGit"), committed);
        assertTrue(run(args("action", "status", "backend", "jgit")).contains("working tree clean"));
        assertTrue(run(args("action", "log", "backend", "jgit")).contains("jgit commit"));
        assertTrue(run(args("action", "branch", "backend", "jgit")).contains("* main"));
    }

    /// auto: when no system git can be started, the tool falls back to JGit and
    /// says so in its trailer instead of failing the call.
    @Test
    void autoFallsBackToJgitWhenSystemGitCannotStart() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = noSystemGitCtx();
            GitTool tool = new GitTool();
            String init = tool.execute(args("action", "init"), ctx);
            assertTrue(init.contains("[backend: JGit"), init);
            assertTrue(init.contains("未找到可用的系统 git"), init);
            Files.writeString(workspace.resolve("a.txt"), "one\n");
            String committed = tool.execute(commitArgs("fallback commit", "add_all", "true"), ctx);
            assertTrue(committed.contains("commit "), committed);
            assertTrue(committed.contains("未找到可用的系统 git"), committed);
            String which = tool.execute(args("action", "which"), ctx);
            assertTrue(which.contains("system git: 不可用"), which);
            assertTrue(which.contains("回退到内置 JGit"), which);
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// backend=system never silently downgrades: no runnable git is an error,
    /// while `which` only reports the situation.
    @Test
    void forcedSystemBackendRefusesWhenNoGitCanBeStarted() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = noSystemGitCtx();
            GitTool tool = new GitTool();
            String which = tool.execute(args("action", "which", "backend", "system"), ctx);
            assertTrue(which.contains("无法使用"), which);
            ToolException error = assertThrows(ToolException.class,
                    () -> tool.execute(args("action", "status", "backend", "system"), ctx));
            assertTrue(error.getMessage().contains("no runnable git"), error.getMessage());
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// The two backends must be interchangeable for the agent: a repository
    /// created and committed through one reads the same through the other.
    @Test
    void systemAndJgitBackendsAgreeOnStatusLogAndDiff() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = ctx();
            skipWithoutSystemGit(ctx);
            GitTool tool = new GitTool();
            tool.execute(args("action", "init", "backend", "system"), ctx);
            Files.writeString(workspace.resolve("a.txt"), "one\n");
            tool.execute(commitArgs("first commit", "add_all", "true", "backend", "system"), ctx);
            Files.writeString(workspace.resolve("a.txt"), "one\ntwo\n");

            String statusSystem = tool.execute(args("action", "status", "backend", "system"), ctx);
            String statusJgit = tool.execute(args("action", "status", "backend", "jgit"), ctx);
            assertTrue(statusSystem.contains("[backend: system git"), statusSystem);
            assertTrue(statusJgit.contains("[backend: JGit"), statusJgit);
            for (String expected : new String[]{"branch: main", "unstaged (working tree vs index):",
                    "M a.txt"}) {
                assertTrue(statusSystem.contains(expected), statusSystem);
                assertTrue(statusJgit.contains(expected), statusJgit);
            }
            assertTrue(tool.execute(args("action", "log", "backend", "system"), ctx).contains("first commit"));
            assertTrue(tool.execute(args("action", "log", "backend", "jgit"), ctx).contains("first commit"));
            assertTrue(tool.execute(args("action", "diff", "backend", "system"), ctx).contains("+two"));
            assertTrue(tool.execute(args("action", "diff", "backend", "jgit"), ctx).contains("+two"));
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// New read-only actions and the oneline/stat switches must agree across
    /// backends too — otherwise a host without git would behave differently.
    @Test
    void systemAndJgitBackendsAgreeOnReadOnlyActions() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = ctx();
            skipWithoutSystemGit(ctx);
            GitTool tool = new GitTool();
            tool.execute(args("action", "init", "backend", "system"), ctx);
            Files.writeString(workspace.resolve("a.txt"), "one\n");
            tool.execute(commitArgs("first commit", "add_all", "true", "backend", "system"), ctx);
            Files.writeString(workspace.resolve("a.txt"), "one\ntwo\n");
            tool.execute(commitArgs("second commit", "add_all", "true", "backend", "system"), ctx);
            try (Repository repo = new FileRepositoryBuilder()
                    .setGitDir(workspace.resolve(".git").toFile()).build()) {
                try (Git git = new Git(repo)) {
                    git.tag().setName("v1.0").call();
                }
                repo.getConfig().setString("remote", "origin", "url", "https://example.com/demo.git");
                repo.getConfig().save();
            }

            for (String backend : new String[]{"system", "jgit"}) {
                String show = tool.execute(args("action", "show", "backend", backend), ctx);
                assertTrue(show.contains("commit "), show);
                assertTrue(show.contains("second commit"), show);
                assertTrue(show.contains("+two"), show);
                assertTrue(tool.execute(args("action", "show", "ref", "HEAD~1", "backend", backend), ctx)
                        .contains("first commit"));
                String blob = bodyOf(tool.execute(args("action", "show", "ref", "HEAD:a.txt", "backend", backend), ctx));
                assertTrue(blob.startsWith("one\ntwo"), blob);
                String files = tool.execute(args("action", "ls-files", "backend", backend), ctx);
                assertTrue(files.contains("a.txt"), files);
                String sha = bodyOf(tool.execute(args("action", "rev-parse", "backend", backend), ctx)).strip();
                assertEquals(40, sha.split("\n")[0].length(), sha);
                String tags = tool.execute(args("action", "tag", "backend", backend), ctx);
                assertTrue(tags.contains("v1.0"), tags);
                String remotes = tool.execute(args("action", "remote", "backend", backend), ctx);
                assertTrue(remotes.contains("origin https://example.com/demo.git"), remotes);
                String oneline = bodyOf(tool.execute(args("action", "log", "oneline", "true", "backend", backend), ctx));
                assertEquals(2, oneline.strip().split("\n").length, oneline);
                assertTrue(oneline.contains("second commit"), oneline);
            }
            // diff stat: identical on both backends
            Files.writeString(workspace.resolve("a.txt"), "one\ntwo\nthree\n");
            String statSystem = bodyOf(tool.execute(args("action", "diff", "stat", "true", "backend", "system"), ctx));
            String statJgit = bodyOf(tool.execute(args("action", "diff", "stat", "true", "backend", "jgit"), ctx));
            assertTrue(statSystem.contains("a.txt | +1 -0"), statSystem);
            assertEquals(statSystem, statJgit, "diff stat must be identical across backends");
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// The result text with the `[backend: …]` footer removed.
    private static String bodyOf(String output) {
        int idx = output.lastIndexOf("\n[backend:");
        return idx < 0 ? output : output.substring(0, idx);
    }

    /// Persists a committer identity into the repository config so commands
    /// that create commits (merge/rebase/cherry-pick/stash) work without a
    /// ~/.gitconfig on the host.
    private void setIdentity() throws Exception {
        try (Repository repo = new FileRepositoryBuilder()
                .setGitDir(workspace.resolve(".git").toFile()).build()) {
            repo.getConfig().setString("user", null, "name", "nas200-timmy");
            repo.getConfig().setString("user", null, "email", "nas200-timmy@users.noreply.github.com");
            repo.getConfig().save();
        }
    }

    // ------------------------------------------------- clone

    /// A local source repository with two commits and a tag, used as the
    /// clone source (no network needed in tests).
    private Path localSource() throws Exception {
        Path src = Files.createTempDirectory("git-clone-src-");
        ToolContext srcCtx = new DefaultToolContext(src, () -> false);
        GitTool tool = new GitTool();
        tool.execute(args("action", "init"), srcCtx);
        try (Repository repo = new FileRepositoryBuilder().setGitDir(src.resolve(".git").toFile()).build()) {
            repo.getConfig().setString("user", null, "name", "nas200-timmy");
            repo.getConfig().setString("user", null, "email", "nas200-timmy@users.noreply.github.com");
            repo.getConfig().save();
        }
        Files.writeString(src.resolve("a.txt"), "one\n");
        tool.execute(commitArgs("first", "add_all", "true"), srcCtx);
        Files.writeString(src.resolve("a.txt"), "one\ntwo\n");
        tool.execute(commitArgs("second", "add_all", "true"), srcCtx);
        try (Repository repo = new FileRepositoryBuilder().setGitDir(src.resolve(".git").toFile()).build();
             Git git = new Git(repo)) {
            git.tag().setName("v1").call();
        }
        return src;
    }

    @Test
    void cloneFromLocalPathChecksOutTheWorkTree() throws Exception {
        Path src = localSource();
        String out = run(args("action", "clone", "url", src.toString(), "path", "cloned"));
        assertTrue(out.contains("cloned"), out);
        assertTrue(out.contains("second"), out);
        assertTrue(out.contains("branch: main"), out);
        Path dir = workspace.resolve("cloned");
        assertEquals("one\ntwo\n", Files.readString(dir.resolve("a.txt")));
        assertTrue(Files.isDirectory(dir.resolve(".git")));
        // The clone is a fully usable repository: status/log work on it.
        assertTrue(run(args("action", "status", "path", "cloned")).contains("working tree clean"));
        assertTrue(run(args("action", "log", "path", "cloned", "oneline", "true")).contains("first"));
    }

    @Test
    void cloneDerivesTheTargetDirectoryFromTheUrl() throws Exception {
        Path src = localSource(); // ends with a random name, no .git suffix
        String out = run(args("action", "clone", "url", src.toString()));
        assertTrue(out.contains("cloned"), out);
        assertTrue(Files.isDirectory(workspace.resolve(src.getFileName().toString()).resolve(".git")));
        // .git suffix is stripped
        Path bare = Files.createTempDirectory("git-clone-bare-");
        Path named = bare.resolve("demo.git");
        try (Git ignored = Git.init().setBare(true).setDirectory(named.toFile()).call()) {
            // push the source into it so it has content
        }
        ToolContext srcCtx = new DefaultToolContext(src, () -> false);
        new GitTool().execute(args("action", "push", "remote", named.toString(), "branch", "main"), srcCtx);
        run(args("action", "clone", "url", named.toString()));
        assertTrue(Files.isDirectory(workspace.resolve("demo").resolve(".git")), ".git suffix stripped");
    }

    @Test
    void cloneBranchTagAndDepth() throws Exception {
        Path src = localSource();
        String tagged = run(args("action", "clone", "url", src.toString(), "path", "at-tag",
                "branch", "v1", "depth", "1"));
        assertTrue(tagged.contains("cloned"), tagged);
        assertTrue(tagged.contains("(detached HEAD)"), tagged);
        // shallow: only one commit in history
        String log = bodyOf(run(args("action", "log", "path", "at-tag", "oneline", "true")));
        assertEquals(1, log.strip().split("\n").length, log);
        // bad branch is an actionable error
        ToolException bad = assertThrows(ToolException.class,
                () -> run(args("action", "clone", "url", src.toString(), "path", "bad", "branch", "nope")));
        assertTrue(bad.getMessage().contains("clone failed"), bad.getMessage());
    }

    @Test
    void cloneRefusesNonEmptyTargetAndMissingUrl() throws Exception {
        Path src = localSource();
        Files.createDirectories(workspace.resolve("occupied"));
        Files.writeString(workspace.resolve("occupied").resolve("x.txt"), "x");
        ToolException nonEmpty = assertThrows(ToolException.class,
                () -> run(args("action", "clone", "url", src.toString(), "path", "occupied")));
        assertTrue(nonEmpty.getMessage().contains("not empty"), nonEmpty.getMessage());
        ToolException noUrl = assertThrows(ToolException.class, () -> run(args("action", "clone")));
        assertTrue(noUrl.getMessage().contains("url is required"), noUrl.getMessage());
    }

    /// Both backends clone the same content from a local source.
    @Test
    void systemAndJgitBackendsAgreeOnClone() throws Exception {
        SystemGit.clearProbeCache();
        try {
            skipWithoutSystemGit(ctx());
            Path src = localSource();
            GitTool tool = new GitTool();
            for (String backend : new String[]{"system", "jgit"}) {
                String out = tool.execute(args("action", "clone", "url", src.toString(),
                        "path", "clone-" + backend, "backend", backend), ctx());
                assertTrue(out.contains("cloned"), out);
                assertTrue(out.contains("second"), out);
                assertEquals("one\ntwo\n",
                        Files.readString(workspace.resolve("clone-" + backend).resolve("a.txt")));
                assertTrue(tool.execute(args("action", "status", "path", "clone-" + backend), ctx())
                        .contains("working tree clean"));
            }
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    // ------------------------------------------------- branch integration actions

    /// merge / cherry-pick / rebase / rm / mv all work through the tool and the
    /// conflicted merge reports the files plus the next step.
    @Test
    void mergeCherryPickRebaseRmMvRoundTrip() throws Exception {
        run(args("action", "init"));
        setIdentity();
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(commitArgs("base", "add_all", "true"));

        // feature branch diverges, then merges back into main
        run(args("action", "branch", "name", "feature"));
        run(args("action", "checkout", "ref", "feature"));
        Files.writeString(workspace.resolve("feature.txt"), "feature\n");
        run(commitArgs("feature work", "add_all", "true"));
        run(args("action", "checkout", "ref", "main"));
        Files.writeString(workspace.resolve("main.txt"), "main\n");
        run(commitArgs("main work", "add_all", "true"));

        String merged = run(args("action", "merge", "ref", "feature"));
        assertTrue(merged.contains("merge"), merged);
        assertTrue(Files.exists(workspace.resolve("feature.txt")), "merge brings feature.txt");
        assertTrue(Files.exists(workspace.resolve("main.txt")), "merge keeps main.txt");
        assertTrue(run(args("action", "status")).contains("working tree clean"));

        // cherry-pick the feature commit onto a fresh topic branch
        run(args("action", "checkout", "ref", "main"));
        String featureSha = bodyOf(run(args("action", "rev-parse", "ref", "feature"))).strip();
        run(args("action", "checkout", "ref", "topic", "create", "true"));
        // topic is at main HEAD which already has the merge; reset to base first
        run(args("action", "reset", "ref", "HEAD~2", "mode", "hard"));
        String picked = run(args("action", "cherry-pick", "ref", featureSha));
        assertTrue(picked.contains("cherry-pick"), picked);
        assertTrue(Files.exists(workspace.resolve("feature.txt")), "cherry-pick applies feature.txt");

        // rebase topic onto main (fast-forward / replay)
        String rebased = run(args("action", "rebase", "ref", "main"));
        assertTrue(rebased.contains("rebase"), rebased);

        // rm removes a tracked file; mv renames one
        Files.writeString(workspace.resolve("gone.txt"), "bye\n");
        run(commitArgs("add gone", "add_all", "true"));
        String removed = run(args("action", "rm", "path", "gone.txt"));
        assertTrue(removed.contains("removed"), removed);
        assertFalse(Files.exists(workspace.resolve("gone.txt")), "rm deletes the file");
        run(commitArgs("remove gone"));

        Files.writeString(workspace.resolve("src.txt"), "data\n");
        run(commitArgs("add src", "add_all", "true"));
        String renamed = run(args("action", "mv", "from", "src.txt", "to", "dst.txt"));
        assertTrue(renamed.contains("renamed src.txt -> dst.txt"), renamed);
        assertFalse(Files.exists(workspace.resolve("src.txt")), "mv removes the source");
        assertTrue(Files.exists(workspace.resolve("dst.txt")), "mv creates the destination");
        assertTrue(run(args("action", "status")).contains("dst.txt"), "rename is staged");
    }

    /// A conflicting merge fails with the conflicted file and the next step,
    /// and merge abort=true restores the working tree.
    @Test
    void conflictingMergeReportsFilesAndAbortRestores() throws Exception {
        run(args("action", "init"));
        setIdentity();
        Files.writeString(workspace.resolve("a.txt"), "base\n");
        run(commitArgs("base", "add_all", "true"));
        run(args("action", "branch", "name", "other"));
        run(args("action", "checkout", "ref", "other"));
        Files.writeString(workspace.resolve("a.txt"), "other side\n");
        run(commitArgs("other change", "add_all", "true"));
        run(args("action", "checkout", "ref", "main"));
        Files.writeString(workspace.resolve("a.txt"), "main side\n");
        run(commitArgs("main change", "add_all", "true"));

        ToolException conflict = assertThrows(ToolException.class,
                () -> run(args("action", "merge", "ref", "other")));
        assertTrue(conflict.getMessage().contains("a.txt"), conflict.getMessage());
        assertTrue(run(args("action", "status")).contains("merge in progress"), "status shows the merge state");

        String aborted = run(args("action", "merge", "abort", "true"));
        assertTrue(aborted.contains("aborted"), aborted);
        assertEquals("main side\n", Files.readString(workspace.resolve("a.txt")));
        assertTrue(run(args("action", "status")).contains("working tree clean"));
    }

    /// stash push / list / pop round-trips working-tree changes.
    @Test
    void stashPushListPopRoundTrip() throws Exception {
        run(args("action", "init"));
        setIdentity();
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(commitArgs("base", "add_all", "true"));

        assertTrue(run(args("action", "stash", "op", "list")).contains("no stashes"));
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\n");
        String pushed = run(args("action", "stash", "message", "wip"));
        assertTrue(pushed.contains("stash"), pushed);
        assertEquals("one\n", Files.readString(workspace.resolve("a.txt")), "stash restores the work tree");
        String listed = run(args("action", "stash", "op", "list"));
        assertTrue(listed.contains("stash@{0}"), listed);

        String popped = run(args("action", "stash", "op", "pop"));
        assertTrue(popped.contains("applied and dropped"), popped);
        assertEquals("one\ntwo\n", Files.readString(workspace.resolve("a.txt")), "pop restores the change");
        assertTrue(run(args("action", "stash", "op", "list")).contains("no stashes"));
    }

    /// fetch and pull from a local bare remote bring new commits in.
    @Test
    void fetchAndPullFromLocalBareRemote() throws Exception {
        // The bare remote lives outside the repo workspace (the tool only opens
        // repositories inside the workspace, but a remote may be anywhere).
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git bare = Git.init().setBare(true).setDirectory(remote.toFile()).call()) {
            assertTrue(bare.getRepository().isBare());
        }
        run(args("action", "init"));
        setIdentity();
        Files.writeString(workspace.resolve("a.txt"), "one\n");
        run(commitArgs("first", "add_all", "true"));
        run(args("action", "push", "remote", remote.toString(), "branch", "main"));

        // a second working copy (its own workspace) advances the remote
        Path clone = Files.createTempDirectory("git-clone-");
        ToolContext cloneCtx = new DefaultToolContext(clone, () -> false);
        GitTool tool = new GitTool();
        tool.execute(args("action", "init"), cloneCtx);
        try (Repository repo = new FileRepositoryBuilder().setGitDir(clone.resolve(".git").toFile()).build()) {
            repo.getConfig().setString("user", null, "name", "nas200-timmy");
            repo.getConfig().setString("user", null, "email", "nas200-timmy@users.noreply.github.com");
            repo.getConfig().setString("remote", "origin", "url", remote.toString());
            repo.getConfig().setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
            repo.getConfig().setString("branch", "main", "remote", "origin");
            repo.getConfig().setString("branch", "main", "merge", "refs/heads/main");
            repo.getConfig().save();
        }
        tool.execute(args("action", "pull", "remote", "origin"), cloneCtx);
        Files.writeString(clone.resolve("b.txt"), "two\n");
        JsonObject cloneCommit = commitArgs("second");
        cloneCommit.addProperty("add_all", true);
        tool.execute(cloneCommit, cloneCtx);
        tool.execute(args("action", "push", "remote", "origin", "branch", "main"), cloneCtx);

        // the first repo fetches and pulls the new commit
        try (Repository repo = new FileRepositoryBuilder().setGitDir(workspace.resolve(".git").toFile()).build()) {
            repo.getConfig().setString("remote", "origin", "url", remote.toString());
            repo.getConfig().setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
            repo.getConfig().setString("branch", "main", "remote", "origin");
            repo.getConfig().setString("branch", "main", "merge", "refs/heads/main");
            repo.getConfig().save();
        }
        String fetched = run(args("action", "fetch", "remote", "origin"));
        assertTrue(fetched.contains("fetched from origin"), fetched);
        String pulled = run(args("action", "pull", "remote", "origin"));
        assertTrue(pulled.contains("pulled from origin"), pulled);
        assertTrue(Files.exists(workspace.resolve("b.txt")), "pull brings b.txt");
    }

    /// The new integration actions behave the same on both backends.
    @Test
    void systemAndJgitBackendsAgreeOnIntegrationActions() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = ctx();
            skipWithoutSystemGit(ctx);
            GitTool tool = new GitTool();
            for (String backend : new String[]{"system", "jgit"}) {
                // fresh repo per backend
                Path repoDir = workspace.resolve("repo-" + backend);
                Files.createDirectories(repoDir);
                ToolContext repoCtx = new DefaultToolContext(repoDir, () -> false);
                tool.execute(args("action", "init", "backend", backend), repoCtx);
                try (Repository repo = new FileRepositoryBuilder()
                        .setGitDir(repoDir.resolve(".git").toFile()).build()) {
                    repo.getConfig().setString("user", null, "name", "nas200-timmy");
                    repo.getConfig().setString("user", null, "email", "nas200-timmy@users.noreply.github.com");
                    repo.getConfig().save();
                }
                Files.writeString(repoDir.resolve("a.txt"), "base\n");
                tool.execute(commitArgs("base", "add_all", "true", "backend", backend), repoCtx);
                tool.execute(args("action", "branch", "name", "feature", "backend", backend), repoCtx);
                tool.execute(args("action", "checkout", "ref", "feature", "backend", backend), repoCtx);
                Files.writeString(repoDir.resolve("f.txt"), "feature\n");
                tool.execute(commitArgs("feature work", "add_all", "true", "backend", backend), repoCtx);
                tool.execute(args("action", "checkout", "ref", "main", "backend", backend), repoCtx);

                String merged = tool.execute(args("action", "merge", "ref", "feature", "backend", backend), repoCtx);
                assertTrue(merged.contains("merge"), merged);
                assertTrue(Files.exists(repoDir.resolve("f.txt")), backend + " merge brings f.txt");

                Files.writeString(repoDir.resolve("gone.txt"), "bye\n");
                tool.execute(commitArgs("add gone", "add_all", "true", "backend", backend), repoCtx);
                String removed = tool.execute(args("action", "rm", "path", "gone.txt", "backend", backend), repoCtx);
                assertTrue(removed.contains("removed"), removed);
                assertFalse(Files.exists(repoDir.resolve("gone.txt")), backend + " rm deletes");

                Files.writeString(repoDir.resolve("src.txt"), "data\n");
                tool.execute(commitArgs("add src", "add_all", "true", "backend", backend), repoCtx);
                String renamed = tool.execute(args("action", "mv", "from", "src.txt", "to", "dst.txt",
                        "backend", backend), repoCtx);
                assertTrue(renamed.contains("renamed src.txt -> dst.txt"), renamed);
                assertTrue(Files.exists(repoDir.resolve("dst.txt")), backend + " mv creates destination");

                Files.writeString(repoDir.resolve("a.txt"), "base\nstash me\n");
                String pushed = tool.execute(args("action", "stash", "message", "wip", "backend", backend), repoCtx);
                assertTrue(pushed.toLowerCase().contains("stash"), pushed);
                String listed = tool.execute(args("action", "stash", "op", "list", "backend", backend), repoCtx);
                assertTrue(listed.contains("stash"), listed);
                String popped = tool.execute(args("action", "stash", "op", "pop", "backend", backend), repoCtx);
                assertTrue(popped.toLowerCase().contains("applied"), popped);
            }
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// `commit` takes the message from a file like `git commit -F`, and both
    /// backends write the same message body.
    @Test
    void commitMessageFileWorksOnBothBackends() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = ctx();
            skipWithoutSystemGit(ctx);
            GitTool tool = new GitTool();
            String messageText = "feat: from file\n\nbody line\n# a comment kept\n\n\n";
            for (String backend : new String[]{"system", "jgit"}) {
                Path repoDir = workspace.resolve("msgfile-" + backend);
                Files.createDirectories(repoDir);
                ToolContext repoCtx = new DefaultToolContext(repoDir, () -> false);
                tool.execute(args("action", "init", "backend", backend), repoCtx);
                Files.writeString(repoDir.resolve("a.txt"), "one\n");
                Files.writeString(repoDir.resolve("COMMIT_MSG.txt"), messageText);
                JsonObject commit = args("action", "commit", "message_file", "COMMIT_MSG.txt",
                        "add_all", "true", "author_name", "nas200-timmy",
                        "author_email", "nas200-timmy@users.noreply.github.com",
                        "backend", backend);
                String out = tool.execute(commit, repoCtx);
                assertTrue(out.contains("commit "), backend + ": " + out);
                String shown = bodyOf(tool.execute(args("action", "show", "backend", backend), repoCtx));
                assertTrue(shown.contains("feat: from file"), backend + ": " + shown);
                assertTrue(shown.contains("body line"), backend + ": " + shown);
                assertTrue(shown.contains("# a comment kept"),
                        backend + ": git commit -F keeps # lines: " + shown);
            }

            // Validation: both/neither/empty are actionable errors.
            Path repoDir = workspace.resolve("msgfile-reject");
            Files.createDirectories(repoDir);
            ToolContext repoCtx = new DefaultToolContext(repoDir, () -> false);
            tool.execute(args("action", "init"), repoCtx);
            Files.writeString(repoDir.resolve("a.txt"), "x\n");
            Files.writeString(repoDir.resolve("empty.txt"), "   \n");
            ToolException both = assertThrows(ToolException.class, () -> tool.execute(
                    args("action", "commit", "message", "m", "message_file", "empty.txt", "add_all", "true"),
                    repoCtx));
            assertTrue(both.getMessage().contains("either message or message_file"), both.getMessage());
            ToolException empty = assertThrows(ToolException.class, () -> tool.execute(
                    args("action", "commit", "message_file", "empty.txt", "add_all", "true"), repoCtx));
            assertTrue(empty.getMessage().contains("empty"), empty.getMessage());
            ToolException missing = assertThrows(ToolException.class, () -> tool.execute(
                    args("action", "commit", "add_all", "true"), repoCtx));
            assertTrue(missing.getMessage().contains("message"), missing.getMessage());
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// `branch` force-move/start_point/delete/set_upstream and the status
    /// upstream line behave the same on both backends.
    @Test
    void branchLifecycleWorksOnBothBackends() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = ctx();
            skipWithoutSystemGit(ctx);
            GitTool tool = new GitTool();
            for (String backend : new String[]{"system", "jgit"}) {
                Path repoDir = workspace.resolve("branch-" + backend);
                Files.createDirectories(repoDir);
                ToolContext repoCtx = new DefaultToolContext(repoDir, () -> false);
                tool.execute(args("action", "init", "backend", backend), repoCtx);
                try (Repository repo = new FileRepositoryBuilder()
                        .setGitDir(repoDir.resolve(".git").toFile()).build()) {
                    repo.getConfig().setString("user", null, "name", "nas200-timmy");
                    repo.getConfig().setString("user", null, "email", "nas200-timmy@users.noreply.github.com");
                    repo.getConfig().save();
                }
                Files.writeString(repoDir.resolve("a.txt"), "base\n");
                tool.execute(commitArgs("base", "add_all", "true", "backend", backend), repoCtx);
                String baseSha = bodyOf(tool.execute(
                        args("action", "rev-parse", "backend", backend), repoCtx)).strip();
                Files.writeString(repoDir.resolve("b.txt"), "second\n");
                tool.execute(commitArgs("second", "add_all", "true", "backend", backend), repoCtx);
                String secondSha = bodyOf(tool.execute(
                        args("action", "rev-parse", "backend", backend), repoCtx)).strip();

                // create at HEAD, then create at an explicit start_point
                assertTrue(tool.execute(args("action", "branch", "name", "feature", "backend", backend),
                        repoCtx).contains("created branch feature"));
                String atBase = tool.execute(args("action", "branch", "name", "old",
                        "start_point", "HEAD~1", "backend", backend), repoCtx);
                assertTrue(atBase.contains("created branch old at " + baseSha.substring(0, 8)), atBase);

                // moving an existing branch needs force=true
                ToolException exists = assertThrows(ToolException.class, () -> tool.execute(
                        args("action", "branch", "name", "feature", "backend", backend), repoCtx));
                assertTrue(exists.getMessage().contains("already exists"), exists.getMessage());
                String moved = tool.execute(args("action", "branch", "name", "feature",
                        "start_point", "HEAD~1", "force", "true", "backend", backend), repoCtx);
                assertTrue(moved.contains("moved branch feature to " + baseSha.substring(0, 8)), moved);
                assertEquals(baseSha, bodyOf(tool.execute(args("action", "rev-parse", "ref", "feature",
                        "backend", backend), repoCtx)).strip());

                // deleting an unmerged branch: refused without force, allowed with it
                tool.execute(args("action", "branch", "name", "wip", "backend", backend), repoCtx);
                tool.execute(args("action", "checkout", "ref", "wip", "backend", backend), repoCtx);
                Files.writeString(repoDir.resolve("wip.txt"), "wip\n");
                tool.execute(commitArgs("wip work", "add_all", "true", "backend", backend), repoCtx);
                tool.execute(args("action", "checkout", "ref", "main", "backend", backend), repoCtx);
                ToolException unmerged = assertThrows(ToolException.class, () -> tool.execute(
                        args("action", "branch", "name", "wip", "delete", "true", "backend", backend), repoCtx));
                assertTrue(unmerged.getMessage().contains("not fully merged"), unmerged.getMessage());
                String deleted = tool.execute(args("action", "branch", "name", "wip",
                        "delete", "true", "force", "true", "backend", backend), repoCtx);
                assertTrue(deleted.contains("deleted branch wip"), deleted);
                ToolException current = assertThrows(ToolException.class, () -> tool.execute(
                        args("action", "branch", "name", "main", "delete", "true", "backend", backend), repoCtx));
                assertTrue(current.getMessage().contains("cannot delete the current branch"), current.getMessage());

                // upstream tracking against a local bare remote
                Path remote = Files.createTempDirectory("git-branch-remote-");
                try (Git bare = Git.init().setBare(true).setDirectory(remote.toFile()).call()) {
                    assertTrue(bare.getRepository().isBare());
                }
                tool.execute(args("action", "push", "remote", remote.toString(), "branch", "main",
                        "backend", backend), repoCtx);
                try (Repository repo = new FileRepositoryBuilder()
                        .setGitDir(repoDir.resolve(".git").toFile()).build()) {
                    repo.getConfig().setString("remote", "origin", "url", remote.toString());
                    repo.getConfig().setString("remote", "origin", "fetch",
                            "+refs/heads/*:refs/remotes/origin/*");
                    repo.getConfig().save();
                }
                tool.execute(args("action", "fetch", "remote", "origin", "backend", backend), repoCtx);
                String tracked = tool.execute(args("action", "branch", "set_upstream", "origin/main",
                        "backend", backend), repoCtx);
                assertTrue(tracked.contains("branch main now tracks origin/main"), tracked);
                String status = bodyOf(tool.execute(args("action", "status", "backend", backend), repoCtx));
                assertTrue(status.contains("upstream: origin/main (ahead 0, behind 0)"), status);
                Files.writeString(repoDir.resolve("c.txt"), "third\n");
                tool.execute(commitArgs("third", "add_all", "true", "backend", backend), repoCtx);
                String statusAhead = bodyOf(tool.execute(args("action", "status", "backend", backend), repoCtx));
                assertTrue(statusAhead.contains("upstream: origin/main (ahead 1, behind 0)"), statusAhead);

                // list all / contains
                String all = bodyOf(tool.execute(args("action", "branch", "all", "true", "backend", backend),
                        repoCtx));
                assertTrue(all.contains("* main"), all);
                assertTrue(all.contains("origin/main"), all);
                String contains = bodyOf(tool.execute(args("action", "branch", "contains", secondSha,
                        "backend", backend), repoCtx));
                assertTrue(contains.contains("* main"), contains);
                assertFalse(contains.contains("old"), "old points at the base commit: " + contains);
            }
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    /// ls-remote, reflog, rev-list and merge-base agree on both backends.
    @Test
    void newReadOnlyActionsAgreeOnBothBackends() throws Exception {
        SystemGit.clearProbeCache();
        try {
            ToolContext ctx = ctx();
            skipWithoutSystemGit(ctx);
            GitTool tool = new GitTool();
            for (String backend : new String[]{"system", "jgit"}) {
                Path repoDir = workspace.resolve("readonly-" + backend);
                Files.createDirectories(repoDir);
                ToolContext repoCtx = new DefaultToolContext(repoDir, () -> false);
                tool.execute(args("action", "init", "backend", backend), repoCtx);
                try (Repository repo = new FileRepositoryBuilder()
                        .setGitDir(repoDir.resolve(".git").toFile()).build()) {
                    repo.getConfig().setString("user", null, "name", "nas200-timmy");
                    repo.getConfig().setString("user", null, "email", "nas200-timmy@users.noreply.github.com");
                    repo.getConfig().save();
                }
                Files.writeString(repoDir.resolve("a.txt"), "base\n");
                tool.execute(commitArgs("base", "add_all", "true", "backend", backend), repoCtx);
                String baseSha = bodyOf(tool.execute(args("action", "rev-parse", "backend", backend), repoCtx)).strip();
                tool.execute(args("action", "branch", "name", "feature", "backend", backend), repoCtx);
                tool.execute(args("action", "checkout", "ref", "feature", "backend", backend), repoCtx);
                Files.writeString(repoDir.resolve("f.txt"), "feature\n");
                tool.execute(commitArgs("feature work", "add_all", "true", "backend", backend), repoCtx);
                tool.execute(args("action", "checkout", "ref", "main", "backend", backend), repoCtx);
                Files.writeString(repoDir.resolve("m.txt"), "main\n");
                tool.execute(commitArgs("main work", "add_all", "true", "backend", backend), repoCtx);

                Path remote = Files.createTempDirectory("git-readonly-remote-");
                try (Git bare = Git.init().setBare(true).setDirectory(remote.toFile()).call()) {
                    assertTrue(bare.getRepository().isBare());
                }
                tool.execute(args("action", "push", "remote", remote.toString(), "branch", "main",
                        "backend", backend), repoCtx);
                try (Repository repo = new FileRepositoryBuilder()
                        .setGitDir(repoDir.resolve(".git").toFile()).build()) {
                    repo.getConfig().setString("remote", "origin", "url", remote.toString());
                    repo.getConfig().setString("remote", "origin", "fetch",
                            "+refs/heads/*:refs/remotes/origin/*");
                    repo.getConfig().save();
                }
                tool.execute(args("action", "fetch", "remote", "origin", "backend", backend), repoCtx);

                // ls-remote sees the pushed branch without another fetch
                String lsRemote = bodyOf(tool.execute(args("action", "ls-remote", "remote", "origin",
                        "backend", backend), repoCtx));
                assertTrue(lsRemote.contains("remote refs from origin:"), lsRemote);
                assertTrue(lsRemote.contains("refs/heads/main"), lsRemote);

                // rev-list --left-right --count main...feature = 1 left, 1 right
                String counts = bodyOf(tool.execute(args("action", "rev-list", "range", "main...feature",
                        "left_right", "true", "backend", backend), repoCtx));
                assertEquals("rev-list main...feature:\n  left: 1\n  right: 1", counts, backend + ": " + counts);

                // rev-list contains
                String containsYes = bodyOf(tool.execute(args("action", "rev-list", "contains", baseSha,
                        "ref", "HEAD", "backend", backend), repoCtx));
                assertTrue(containsYes.endsWith(": yes"), containsYes);
                String containsNo = bodyOf(tool.execute(args("action", "rev-list", "contains", "feature",
                        "ref", "main", "backend", backend), repoCtx));
                assertTrue(containsNo.endsWith(": no"), containsNo);

                // rev-list lists commits in a range
                String listed = bodyOf(tool.execute(args("action", "rev-list", "range", "main..feature",
                        "backend", backend), repoCtx));
                assertTrue(listed.contains("feature work"), listed);
                assertFalse(listed.contains("main work"), listed);

                // merge-base finds the fork point
                String base = bodyOf(tool.execute(args("action", "merge-base", "ref", "main",
                        "other", "feature", "backend", backend), repoCtx));
                assertTrue(base.contains(baseSha), base);

                // reflog shows HEAD history, newest first
                String reflog = bodyOf(tool.execute(args("action", "reflog", "backend", backend), repoCtx));
                assertTrue(reflog.contains("HEAD@{0}"), reflog);
                assertTrue(reflog.contains("main work"), reflog);
                assertTrue(reflog.contains("base"), reflog);
            }
        } finally {
            SystemGit.clearProbeCache();
        }
    }

    @Test
    void optionLikeGitOperandsAndSecretMessageFilesAreRejectedOnBothBackends() throws Exception {
        String initOut = run(args("action", "init"));
        assertTrue(initOut != null && !initOut.isBlank(), initOut);
        Files.writeString(workspace.resolve("a.txt"), "hello\n");
        run(args("action", "add", "path", "a.txt"));
        run(commitArgs("init commit"));

        Path marker = workspace.resolve("must-not-exist-pwn");
        Path outFile = workspace.resolve("must-not-write-output");
        String markerCmd = "touch " + marker.toString();
        for (String backend : new String[]{"system", "jgit"}) {
            if ("system".equals(backend)) {
                skipWithoutSystemGit(ctx());
                SystemGit.clearProbeCache();
            }
            // 1. ls-remote --upload-pack=... must never spawn a local command.
            assertThrows(ToolException.class, () -> run(args(
                    "action", "ls-remote", "remote", "--upload-pack=" + markerCmd, "backend", backend)));
            // 2. read-only rev-list / reflog must not accept git --output=<file>.
            assertThrows(ToolException.class, () -> run(args(
                    "action", "rev-list", "range", "--output=" + outFile.toString(), "backend", backend)));
            assertThrows(ToolException.class, () -> run(args(
                    "action", "reflog", "ref", "--output=" + outFile.toString(), "backend", backend)));
            // 3. branch name starting with '-' must not turn into a git flag.
            assertThrows(ToolException.class, () -> run(args(
                    "action", "branch", "name", "-M", "backend", backend)));
        }
        assertFalse(Files.exists(marker), "ls-remote option injection must never execute a local command");
        assertFalse(Files.exists(outFile), "read-only rev-list/reflog must never write --output files");

        // 4. message_file secret & size guards apply even when called directly without the gate.
        Files.writeString(workspace.resolve(".env"), "API_KEY=super-secret-value");
        assertThrows(ToolException.class, () -> run(args("action", "commit", "message_file", ".env")));
        Path big = workspace.resolve("huge-message.txt");
        byte[] buf = new byte[1024 * 1024 + 16];
        java.util.Arrays.fill(buf, (byte) 'a');
        Files.write(big, buf);
        assertThrows(ToolException.class, () -> run(args("action", "commit", "message_file", "huge-message.txt")));

        // 5. A normal message_file commits with its file content.
        Files.writeString(workspace.resolve("COMMIT_MSG.txt"), "from message file subject\n\nbody line\n");
        Files.writeString(workspace.resolve("b.txt"), "b\n");
        run(args("action", "add", "path", "b.txt"));
        String c = run(args("action", "commit", "message_file", "COMMIT_MSG.txt", "author_name", "t", "author_email", "t@t"));
        assertTrue(c.startsWith("commit "), c);
        String log = run(args("action", "log", "limit", "2"));
        assertTrue(log.contains("from message file subject"), log);
    }

    @Test
    void handOverToleratesVanishingGitLockFiles() throws Exception {
        Path gitDir = workspace.resolve(".git");
        for (int i = 0; i < 300; i++) {
            Path dir = gitDir.resolve("objects").resolve(String.format("%02x", i % 256));
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("obj-" + i), "x");
        }
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread churner = new Thread(() -> {
            Path lock = gitDir.resolve("gc.log.lock");
            while (running.get()) {
                try {
                    Files.writeString(lock, "lock");
                    Files.deleteIfExists(lock);
                } catch (java.io.IOException ignored) {
                }
            }
        });
        churner.setDaemon(true);
        churner.start();
        try {
            ToolContext ctx = ctx();
            for (int round = 0; round < 40; round++) {
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                        () -> GitTool.handOver(gitDir, ctx, 0L, 10_000));
            }
        } finally {
            running.set(false);
            churner.join(5_000);
        }
    }
}
