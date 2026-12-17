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
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/// Git status / diff / file-restore through JGit, so a system with no `git`
/// binary still answers the questions an agent needs to undo its own edits.
@NotNullByDefault
public final class GitTool implements Tool {

    @Override
    public String name() {
        return "git";
    }

    @Override
    public String description() {
        return "Inspect and restore the git state of the workspace. action=status "
                + "lists changed files; action=diff shows a unified diff of the "
                + "working tree vs HEAD; action=checkout restores one file to HEAD. "
                + "Works without a system git binary.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "status, diff, or checkout"));
        props.add("repo", ToolSupport.prop("string", "Directory inside the git repository (optional; default workspace root)"));
        props.add("path", ToolSupport.prop("string", "For diff/checkout: file path relative to workspace"));
        return ToolSupport.objectSchema(props, "action");
    }

    @Override
    public boolean mutates() {
        // status and diff are read-only and run without approval; only the
        // checkout action mutates, which the gate special-cases by argument.
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = ToolSupport.requireStr(args, "action", new ToolException("action is required"));
        String repoArg = ToolSupport.str(args, "repo");
        Path start = repoArg == null || repoArg.isBlank() ? ctx.workspace() : ctx.resolve(repoArg);
        if (!Files.isDirectory(start)) {
            start = start.getParent();
        }
        File repoDir = start == null ? null : findRepoRoot(start);
        if (repoDir == null) {
            throw new ToolException("the workspace is not inside a git repository; "
                    + "pass repo=<directory inside the repository>");
        }
        return switch (action.toLowerCase(java.util.Locale.ROOT)) {
            case "status" -> status(repoDir);
            case "diff" -> diff(repoDir, ctx, args);
            case "checkout" -> checkout(repoDir, ctx, args);
            default -> throw new ToolException("unknown action: " + action
                    + " (use status, diff, or checkout)");
        };
    }

    private static @Nullable File findRepoRoot(Path start) {
        Path current = start;
        while (current != null) {
            if (Files.isDirectory(current.resolve(".git"))) {
                return current.toFile();
            }
            current = current.getParent();
        }
        return null;
    }

    private static String status(File repoDir) throws Exception {
        try (Repository repo = open(repoDir); Git git = new Git(repo)) {
            Status status = git.status().call();
            StringBuilder out = new StringBuilder();
            out.append("On branch ").append(repo.getBranch()).append('\n');
            appendList(out, "Modified", status.getModified());
            appendList(out, "Added", status.getAdded());
            appendList(out, "Changed", status.getChanged());
            appendList(out, "Removed", status.getRemoved());
            appendList(out, "Missing", status.getMissing());
            appendList(out, "Untracked", status.getUntracked());
            appendList(out, "Conflicting", status.getConflicting());
            if (status.isClean()) {
                out.append("working tree clean\n");
            }
            return out.toString();
        }
    }

    private static void appendList(StringBuilder out, String label, java.util.Set<String> files) {
        if (files == null || files.isEmpty()) {
            return;
        }
        for (String f : files) {
            out.append("  ").append(label).append(":   ").append(f).append('\n');
        }
    }

    private static String diff(File repoDir, ToolContext ctx, JsonObject args) throws Exception {
        String pathFilter = ToolSupport.str(args, "path");
        try (Repository repo = open(repoDir);
             ByteArrayOutputStream buffer = new ByteArrayOutputStream();
             DiffFormatter formatter = new DiffFormatter(buffer)) {
            formatter.setRepository(repo);
            ObjectId head = repo.resolve("HEAD");
            if (head == null) {
                throw new ToolException("the repository has no HEAD commit yet");
            }
            AbstractTreeIterator oldTree = prepareTree(repo, head);
            FileTreeIterator newTree = new FileTreeIterator(repo);
            List<DiffEntry> entries = formatter.scan(oldTree, newTree);
            StringBuilder out = new StringBuilder();
            int shown = 0;
            for (DiffEntry entry : entries) {
                if (pathFilter != null && !entry.getNewPath().contains(pathFilter)
                        && !entry.getOldPath().contains(pathFilter)) {
                    continue;
                }
                if (org.hdsl.rescue.core.PermissionGate.secretMarker(entry.getNewPath()) != null
                        || org.hdsl.rescue.core.PermissionGate.secretMarker(entry.getOldPath()) != null) {
                    continue;
                }
                formatter.format(entry);
                shown++;
                if (buffer.size() > 30000) {
                    break;
                }
            }
            String text = buffer.toString(java.nio.charset.StandardCharsets.UTF_8);
            return shown == 0 ? "no changes\n" : ToolSupport.bound(text, 30000);
        }
    }

    private static String checkout(File repoDir, ToolContext ctx, JsonObject args) throws Exception {
        String path = ToolSupport.requireStr(args, "path",
                new ToolException("path is required for checkout"));
        Path target = ctx.resolve(path);
        try (Repository repo = open(repoDir); Git git = new Git(repo)) {
            Checkpoints.backup(ctx.workspace(), target);
            git.checkout().addPath(repo.getWorkTree().toPath()
                    .relativize(target.toAbsolutePath().normalize()).toString()).call();
            return "restored " + path + " to HEAD";
        }
    }

    private static AbstractTreeIterator prepareTree(Repository repo, ObjectId objectId) throws Exception {
        try (var walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            var commit = walk.parseCommit(objectId);
            var tree = walk.parseTree(commit.getTree().getId());
            CanonicalTreeParser parser = new CanonicalTreeParser();
            try (var reader = repo.newObjectReader()) {
                parser.reset(reader, tree.getId());
            }
            walk.dispose();
            return parser;
        }
    }

    private static Repository open(File repoDir) throws Exception {
        return new FileRepositoryBuilder().setGitDir(new File(repoDir, ".git"))
                .readEnvironment().findGitDir().build();
    }
}
