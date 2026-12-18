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

/// The in-process `Git` tool: pure-Java JGit, so an environment with no `git`
/// executable can still read, stage, commit, branch and push. Every test here
/// runs against a real repository — none of it shells out to `git`.
class GitToolTest {

    @TempDir
    Path workspace;

    private ToolContext ctx() {
        return new DefaultToolContext(workspace, () -> false);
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
        ToolException error = assertThrows(ToolException.class, () -> run(args("action", "rebase")));
        assertTrue(error.getMessage().contains("status"), error.getMessage());
    }
}
