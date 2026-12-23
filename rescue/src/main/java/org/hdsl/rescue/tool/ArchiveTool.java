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
import org.hdsl.rescue.archive.ArchiveEngine;
import org.hdsl.rescue.archive.ArchiveEngine.ArchiveException;
import org.hdsl.rescue.core.AgentAccess;
import org.hdsl.rescue.core.FileGuard;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/// Unified archive/compression tool backed by the shared {@link ArchiveEngine}:
/// handles zip/7z/tar(+gz/xz/bz2)/ar and package formats (.deb, .rpm) in pure Java.
@NotNullByDefault
public final class ArchiveTool implements Tool {

    @Override
    public String name() {
        return "Archive";
    }

    @Override
    public String description() {
        return "Extract, list or create archives in pure Java (Apache Commons Compress + XZ, no external tar/7z/unzip needed). "
                + "Formats: .7z, .zip/.jar, .tar, .tar.gz/.tgz, .tar.xz/.txz, .tar.bz2/.tbz2, and OS packages "
                + ".deb (reads control metadata + data payload) and .rpm (pure-Java header parse + tar payload); "
                + "single-file streams .gz / .xz / .bz2 via compress / decompress. "
                + "Actions: list (entries, optional entries filter, offset/limit paging — for .deb includes package metadata); "
                + "extract (to dest dir, optional entries comma-separated prefixes, stripTop integer directory levels to drop "
                + "e.g. 1 strips top-level 'node-v22...' folder, overwrite=true to allow replacing existing files — otherwise "
                + "existing files cause a safe error; symlinks are skipped by default and reported); "
                + "create (pack sources into archive chosen by extension: .zip, .7z, .tar, .tar.gz, .tar.xz, .tar.bz2, "
                + "optional format hint e.g. '7z' or 'tar.xz'); compress (single file -> .gz/.xz/.bz2); decompress (single "
                + ".gz/.xz/.bz2 -> uncompressed file). Preserves POSIX executable bits and restores ownership on the host. "
                + "Prefer this over apt-installing p7zip or calling shell tar/ar when working with 7z, .tar.xz or .deb/.rpm packages.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "list | extract | create | compress | decompress"));
        props.add("archive", ToolSupport.prop("string", "Archive file path (for extract/list); for create/compress/decompress: see source/dest"));
        props.add("dest", ToolSupport.prop("string", "Output directory for extract; output archive or compressed file path for create/compress/decompress"));
        props.add("source", ToolSupport.prop("string", "Source file for compress / decompress (single file)"));
        props.add("sources", ToolSupport.prop("string", "Comma-separated source files/directories for create (inside workspace)"));
        props.add("format", ToolSupport.prop("string", "Optional create format hint: zip | 7z | tar | tar.gz | tar.xz | tar.bz2"));
        props.add("entries", ToolSupport.prop("string", "Comma-separated path prefixes to filter which entries to extract/list"));
        props.add("stripTop", ToolSupport.prop("integer", "For extract: strip top N directory levels from entry paths (e.g. 1 turns node-v22/bin into bin)"));
        props.add("overwrite", ToolSupport.prop("boolean", "Allow overwriting existing target files (default false; when overwriting, files must have been Read)"));
        props.add("offset", ToolSupport.prop("integer", "For list: entry index to start from (default 0)"));
        props.add("limit", ToolSupport.prop("integer", "For list: max entries to return (default 500, max 2000)"));
        return ToolSupport.objectSchema(props, "action");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = ToolSupport.requireStr(args, "action", new ToolException("action is required"))
                .trim().toLowerCase(Locale.ROOT);
        try {
            return switch (action) {
                case "list" -> doList(args, ctx);
                case "extract" -> doExtract(args, ctx);
                case "create" -> doCreate(args, ctx);
                case "compress" -> doCompress(args, ctx, true);
                case "decompress" -> doCompress(args, ctx, false);
                default -> throw new ToolException("未知 action: " + action + "（支持 list / extract / create / compress / decompress）");
            };
        } catch (ArchiveException e) {
            throw new ToolException(e.getMessage(), e);
        }
    }

    private String doList(JsonObject args, ToolContext ctx) throws Exception {
        Path archive = ctx.resolve(ToolSupport.requireStr(args, "archive", new ToolException("list 需要 archive 路径")));
        if (!AgentAccess.canRead(archive)) throw new ToolException("无权读取归档: " + archive);
        int offset = Math.max(0, ToolSupport.intOr(args, "offset", 0));
        int limit = Math.max(1, Math.min(2000, ToolSupport.intOr(args, "limit", 500)));
        List<ArchiveEngine.EntryInfo> all = ArchiveEngine.list(archive, splitPrefixes(ToolSupport.str(args, "entries")));
        StringBuilder out = new StringBuilder("归档 ").append(archive).append(" 共 ").append(all.size()).append(" 项");
        if (archive.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".deb")) {
            Map<String, String> ctrl = ArchiveEngine.debControl(archive);
            out.append("  [DEB 元数据: Package=").append(ctrl.getOrDefault("package", "?"))
                    .append(", Version=").append(ctrl.getOrDefault("version", "?"))
                    .append(", Architecture=").append(ctrl.getOrDefault("architecture", "?"));
            if (ctrl.containsKey("depends")) out.append(", Depends=").append(ToolSupport.bound(ctrl.get("depends"), 200));
            out.append(']');
        }
        out.append("\n");
        long bytes = 0;
        for (int i = offset; i < Math.min(all.size(), offset + limit); i++) {
            ArchiveEngine.EntryInfo ei = all.get(i);
            bytes += Math.max(0, ei.size());
            if (ei.linkTarget() != null) {
                out.append(String.format("[link] %-8s %s -> %s%n", "", ei.name(), ei.linkTarget()));
            } else {
                out.append(String.format("%-10d %s%s%n", ei.size(), ei.directory() && !ei.name().endsWith("/") ? "/" : "", ei.name()));
            }
        }
        long sizeSum = 0;
        for (ArchiveEngine.EntryInfo ei : all) sizeSum += Math.max(0, ei.size());
        out.append("（总计约 ").append(sizeSum).append(" 字节；当前显示第 ").append(offset)
                .append("~").append(Math.min(all.size(), offset + limit)).append(" 项");
        if (offset + limit < all.size()) out.append("，用 offset=").append(offset + limit).append(" 翻页");
        out.append("）");
        return ToolSupport.bound(out.toString(), 20000);
    }

    private String doExtract(JsonObject args, ToolContext ctx) throws Exception {
        Path archive = ctx.resolve(ToolSupport.requireStr(args, "archive", new ToolException("extract 需要 archive 路径")));
        Path dest = ctx.resolve(ToolSupport.requireStr(args, "dest", new ToolException("extract 需要 dest 目标目录")));
        if (!Files.isRegularFile(archive) || !AgentAccess.canRead(archive)) {
            throw new ToolException("归档不存在或不可读: " + archive);
        }
        boolean overwrite = ToolSupport.boolOr(args, "overwrite", false);
        String stripTopRaw = args.has("stripTop") ? String.valueOf(ToolSupport.intOr(args, "stripTop", 0)) : null;
        if (stripTopRaw != null && stripTopRaw.equals("0")) stripTopRaw = null;

        // 先列出即将写入的文件，做权限与 FileGuard 新鲜度检查（覆盖已存在文件前必须本会话 Read 过）
        ArchiveEngine.Options baseOpts = ArchiveEngine.Options.agentDefault()
                .withOverwrite(overwrite).withStripTop(stripTopRaw);
        List<String> prefixes = splitPrefixes(ToolSupport.str(args, "entries"));
        for (ArchiveEngine.EntryInfo ei : ArchiveEngine.list(archive, prefixes)) {
            if (ei.directory() || ei.linkTarget() != null) continue;
            String mapped = stripForCheck(ei.name(), stripTopRaw);
            if (mapped == null || mapped.isBlank()) continue;
            Path target = dest.resolve(mapped).normalize();
            if (!target.startsWith(dest.toAbsolutePath().normalize())) continue;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!overwrite) {
                    throw new ToolException("解压目标下已存在文件（如需覆盖请设 overwrite=true 并先 Read 该文件）: " + target);
                }
                if (!AgentAccess.canWrite(target)) throw new ToolException("无权覆盖已存在文件: " + target);
                FileGuard.requireFresh(ctx, target, target.toString());
            }
        }
        Files.createDirectories(dest);
        ArchiveEngine.ExtractReport report = ArchiveEngine.extract(archive, dest, baseOpts, prefixes);
        ctx.afterFileWritten(dest);
        return "extracted [" + report.format() + "] " + report.filesWritten() + " files (" + report.bytesWritten()
                + " bytes, " + report.directoriesCreated() + " dirs) to " + dest
                + (stripTopRaw != null ? "（剥离前 " + stripTopRaw + " 层目录）" : "")
                + (!report.skippedSymlinks().isEmpty()
                        ? "\n已按安全策略跳过软/硬链接 " + report.skippedSymlinks().size() + " 个（示例: "
                        + String.join("; ", report.skippedSymlinks().subList(0, Math.min(5, report.skippedSymlinks().size()))) + "）"
                        : "")
                + "\n（路径与压缩包炸弹校验均已通过，归属权限已同步）";
    }

    private String doCreate(JsonObject args, ToolContext ctx) throws Exception {
        String destRaw = ToolSupport.str(args, "dest");
        String archiveRaw = ToolSupport.str(args, "archive");
        String outRaw = destRaw != null && !destRaw.isBlank() ? destRaw : archiveRaw;
        if (outRaw == null || outRaw.isBlank()) throw new ToolException("create 需要 dest 或 archive 指定输出归档路径");
        String sourcesRaw = ToolSupport.requireStr(args, "sources", new ToolException("create 需要 sources（逗号分隔源文件/目录）"));
        Path out = ctx.resolve(outRaw);
        List<Path> sources = new ArrayList<>();
        for (String s : sourcesRaw.split(",")) {
            String t = s.trim();
            if (t.isEmpty()) continue;
            Path sp = ctx.resolve(t);
            if (!Files.exists(sp)) throw new ToolException("源路径不存在: " + t);
            if (!AgentAccess.canRead(sp)) throw new ToolException("无权读取源路径: " + t);
            sources.add(sp);
        }
        if (sources.isEmpty()) throw new ToolException("sources 不能为空");
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        int count = ArchiveEngine.create(out, sources, ToolSupport.str(args, "format"));
        ctx.afterFileWritten(out);
        FileGuard.record(ctx, out);
        return "created archive " + out + " (" + count + " files, " + Files.size(out) + " bytes)";
    }

    private String doCompress(JsonObject args, ToolContext ctx, boolean compress) throws Exception {
        String srcRaw = ToolSupport.str(args, "source");
        if (srcRaw == null || srcRaw.isBlank()) srcRaw = ToolSupport.str(args, "archive");
        if (srcRaw == null || srcRaw.isBlank()) throw new ToolException("需要 source 参数指定单文件路径");
        Path src = ctx.resolve(srcRaw);
        if (!Files.isRegularFile(src) || !AgentAccess.canRead(src)) throw new ToolException("源文件不存在或不可读: " + srcRaw);
        Path out;
        String destRaw = ToolSupport.str(args, "dest");
        if (destRaw != null && !destRaw.isBlank()) {
            out = ctx.resolve(destRaw);
            if (Files.isDirectory(out)) {
                out = out.resolve(compress ? src.getFileName() + ".xz" : stripExt(src.getFileName().toString()));
            }
        } else {
            out = src.resolveSibling(compress
                    ? src.getFileName() + ".xz"
                    : stripExt(src.getFileName().toString()));
        }
        if (Files.exists(out) && !ToolSupport.boolOr(args, "overwrite", false)) {
            throw new ToolException("目标已存在（如需覆盖请设 overwrite=true）: " + out);
        }
        if (Files.exists(out)) {
            if (!AgentAccess.canWrite(out)) throw new ToolException("无权覆盖: " + out);
            FileGuard.requireFresh(ctx, out, out.toString());
        }
        if (compress) {
            ArchiveEngine.compressFile(src, out);
        } else {
            ArchiveEngine.decompressSingleTo(src, out, true);
        }
        ctx.afterFileWritten(out);
        FileGuard.record(ctx, out);
        return (compress ? "compressed " : "decompressed ") + src + " -> " + out + " (" + Files.size(out) + " bytes)";
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name + ".out";
    }

    private static @Nullable String stripForCheck(String name, @Nullable String stripTopRaw) {
        String clean = name.replace('\\', '/').replaceAll("^\\./+|/+$", "");
        if (stripTopRaw == null || stripTopRaw.isBlank()) return clean;
        int skip = Integer.parseInt(stripTopRaw);
        String[] parts = clean.split("/+");
        if (parts.length <= skip) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = skip; i < parts.length; i++) {
            if (i > skip) sb.append('/');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private static @Nullable List<String> splitPrefixes(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        List<String> out = new ArrayList<>();
        for (String p : raw.split(",")) {
            if (!p.isBlank()) out.add(p.trim());
        }
        return out.isEmpty() ? null : out;
    }
}
