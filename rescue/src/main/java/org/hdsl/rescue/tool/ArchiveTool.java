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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.AgentAccess;
import org.hdsl.rescue.core.FileGuard;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/// Pure-Java archive tool (zip / tar.gz / tgz / jar) with Zip-Slip protection.
@NotNullByDefault
public final class ArchiveTool implements Tool {

    private static final long MAX_ENTRY_BYTES = 1024L * 1024L * 1024L; // 单条目 1 GiB 防爆
    private static final long MAX_TOTAL_BYTES = 4L * 1024L * 1024L * 1024L;
    private static final int MAX_ENTRIES = 50_000;

    @Override
    public String name() {
        return "Archive";
    }

    @Override
    public String description() {
        return "Extract, list, or create archives (.zip, .jar, .tar.gz, .tgz, .tar) in pure Java inside the JVM — no tar/unzip "
                + "binary needed (works on minimal containers, busybox, and Windows). "
                + "PREFERENCE ORDER: for normal systems where `tar`/`unzip` exist and you are already running a shell pipeline, "
                + "you may use them; prefer THIS tool when the shell lacks tar/unzip (busybox minimal or Windows cmd), when "
                + "extracting packaging archives for the panel, or whenever Zip-Slip protection and predictable behavior matter. "
                + "Every entry path is checked so extraction can never escape the target directory. Extracted paths must be "
                + "inside the workspace. Actions: extract (archive + dest, optional entries list filter), list (archive -> entry names/sizes), "
                + "create (archive + sources paths list; format from archive extension, default tar.gz).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "extract | list | create (required)"));
        props.add("archive", ToolSupport.prop("string", "Archive file path (inside workspace)"));
        props.add("dest", ToolSupport.prop("string", "For extract: destination directory inside workspace"));
        props.add("sources", ToolSupport.prop("string", "For create: comma-separated source files/directories (inside workspace)"));
        props.add("entries", ToolSupport.prop("string", "For extract (optional): comma-separated entry prefixes to filter which entries to extract"));
        return ToolSupport.objectSchema(props, "action", "archive");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = ToolSupport.requireStr(args, "action", new ToolException("action is required"))
                .trim().toLowerCase(java.util.Locale.ROOT);
        String archiveRaw = ToolSupport.requireStr(args, "archive", new ToolException("archive is required"));
        Path archive = ctx.resolve(archiveRaw);

        if ("list".equals(action)) {
            if (!AgentAccess.canRead(archive)) throw new ToolException("无权读取归档: " + archiveRaw);
            List<String> lines = new ArrayList<>();
            long[] total = {0};
            forEachEntry(archive, (name, size, dir, in) -> {
                total[0] += Math.max(size, 0);
                lines.add(String.format("%-12d %s%s", size, name, dir && !name.endsWith("/") ? "/" : ""));
            });
            return ToolSupport.bound("归档 " + archive + " 共 " + lines.size() + " 项（约 " + total[0] + " 字节）：\n"
                    + String.join("\n", lines), 14000);
        }

        if ("extract".equals(action)) {
            String destRaw = ToolSupport.requireStr(args, "dest", new ToolException("extract 需要 dest（解压目标目录）"));
            Path dest = ctx.resolve(destRaw);
            if (!AgentAccess.canWrite(dest)) throw new ToolException("无权写入解压目标目录: " + destRaw);
            if (!Files.exists(archive) || !AgentAccess.canRead(archive)) {
                throw new ToolException("归档不存在或不可读: " + archiveRaw);
            }
            Files.createDirectories(dest);
            Path realDest = dest.toRealPath();
            String prefix = ToolSupport.str(args, "entries"); // 可选：逗号分隔前缀过滤
            int[] count = {0};
            long[] bytesWritten = {0};
            forEachEntry(archive, new EntryConsumer() {
                @Override public void accept(String name, long size, boolean dir, InputStream in) throws Exception {
                    // dir 分支不需要 mode
                    acceptEntry(name, size, dir, 0644, in);
                }
                @Override public void acceptWithMode(String name, long size, boolean dir, int mode, char type, String linkName, InputStream in) throws Exception {
                    acceptEntry(name, size, dir, mode, in);
                }
                private void acceptEntry(String name, long size, boolean dir, int mode, InputStream in) throws Exception {
                if (prefix != null && !prefix.isBlank()) {
                    boolean match = false;
                    for (String p : prefix.split(",")) {
                        String cleanP = p.trim();
                        if (!cleanP.isEmpty() && name.startsWith(cleanP)) match = true;
                    }
                    if (!match) return;
                }
                if (size > MAX_ENTRY_BYTES) {
                    throw new ToolException("归档条目超过 1 GiB 上限: " + name);
                }
                Path target = safeTarget(realDest, name);
                if (dir) {
                    Files.createDirectories(target);
                    return;
                }
                if (count[0] >= MAX_ENTRIES) {
                    throw new ToolException("归档文件数超过 " + MAX_ENTRIES + " 上限");
                }
                if (Files.exists(target)) {
                    if (!AgentAccess.canWrite(target)) {
                        throw new ToolException("无权覆盖已存在的文件: " + target);
                    }
                    org.hdsl.rescue.core.FileGuard.requireFresh(ctx, target, target.toString());
                }
                Files.createDirectories(target.getParent());
                long entryWritten = 0;
                try (OutputStream out = Files.newOutputStream(target)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n == 0) continue;
                        entryWritten += n;
                        if (entryWritten > MAX_ENTRY_BYTES
                                || bytesWritten[0] + entryWritten > MAX_TOTAL_BYTES) {
                            throw new ToolException("归档解压体积超过安全上限（单条目 1 GiB / 总计 4 GiB）");
                        }
                        out.write(buf, 0, n);
                    }
                }
                bytesWritten[0] += entryWritten;
                count[0]++;
                if (!dir && mode > 0) {
                    try {
                        java.util.Set<java.nio.file.attribute.PosixFilePermission> pset = new java.util.HashSet<>();
                        if ((mode & 0400) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.OWNER_READ);
                        if ((mode & 0200) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
                        if ((mode & 0100) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
                        if ((mode & 0040) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.GROUP_READ);
                        if ((mode & 0020) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE);
                        if ((mode & 0010) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE);
                        if ((mode & 0004) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.OTHERS_READ);
                        if ((mode & 0002) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE);
                        if ((mode & 0001) != 0) pset.add(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE);
                        if (!pset.isEmpty()) Files.setPosixFilePermissions(target, pset);
                    } catch (Exception ignored) {
                        // 非 POSIX 文件系统（如 Windows FAT/NTFS 限制）忽略权限恢复，不阻断解压。
                    }
                }
                ctx.afterFileWritten(target);
                org.hdsl.rescue.core.FileGuard.record(ctx, target);
                }
            });
            return "extracted " + count[0] + " files (" + bytesWritten[0] + " bytes) to " + dest + "（归档内全部路径已校验无越界）";
        }

        if ("create".equals(action)) {
            String sourcesRaw = ToolSupport.requireStr(args, "sources", new ToolException("create 需要 sources（逗号分隔的源文件/目录）"));
            if (archive.getParent() != null) Files.createDirectories(archive.getParent());
            List<Path> sources = new ArrayList<>();
            for (String s : sourcesRaw.split(",")) {
                String t = s.trim();
                if (t.isEmpty()) continue;
                Path sp = ctx.resolve(t);
                if (!Files.exists(sp)) throw new ToolException("源路径不存在: " + t);
                sources.add(sp);
            }
            if (sources.isEmpty()) throw new ToolException("sources 不能为空");
            if (!AgentAccess.canWrite(archive)) throw new ToolException("无权写入归档路径: " + archiveRaw);
            int count = 0;
            String lower = archive.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".zip") || lower.endsWith(".jar")) {
                try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(archive)))) {
                    count = addZip(sources, zos);
                }
            } else {
                OutputStream raw = new BufferedOutputStream(Files.newOutputStream(archive));
                if (lower.endsWith(".tgz") || lower.endsWith(".gz")) raw = new GZIPOutputStream(raw);
                try (OutputStream out = raw) {
                    count = addTar(sources, out);
                }
            }
            ctx.afterFileWritten(archive);
            FileGuard.record(ctx, archive);
            return "created archive " + archive + " (" + count + " entries, " + Files.size(archive) + " bytes)";
        }
        throw new ToolException("未知 action: " + action + "（支持 extract / list / create）");
    }

    private static int addZip(List<Path> sources, ZipOutputStream zos) throws IOException {
        int[] count = {0};
        for (Path src : sources) {
            final Path root = src;
            Files.walkFileTree(src, new java.nio.file.SimpleFileVisitor<>() {
                @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) return java.nio.file.FileVisitResult.CONTINUE;
                    String rel = root.getParent() == null
                            ? root.getFileName().toString()
                            : root.getParent().relativize(file).toString().replace('\\', '/');
                    zos.putNextEntry(new ZipEntry(rel));
                    Files.copy(file, zos);
                    zos.closeEntry();
                    count[0]++;
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(dir) && !dir.equals(root)) return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    String rel = root.getParent() == null
                            ? root.getFileName().toString()
                            : root.getParent().relativize(dir).toString().replace('\\', '/');
                    if (!rel.isEmpty()) {
                        zos.putNextEntry(new ZipEntry(rel + "/"));
                        zos.closeEntry();
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        }
        return count[0];
    }

    private static int addTar(List<Path> sources, OutputStream rawOut) throws IOException {
        int[] count = {0};
        byte[] zeros = new byte[512];
        for (Path src : sources) {
            final Path root = src;
            Files.walkFileTree(src, new java.nio.file.SimpleFileVisitor<>() {
                private String relName(Path p) {
                    return root.getParent() == null
                            ? root.getFileName().toString()
                            : root.getParent().relativize(p).toString().replace('\\', '/');
                }
                private void writeEntry(Path file, String rel, long size, boolean dir) throws IOException {
                    if (dir && !rel.endsWith("/")) rel = rel + "/";
                    byte[] nameBytes = rel.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    byte[] header = new byte[512];
                    // ustar 支持 name(100) + prefix(155)；超长用 GNU 'L' 扩展记录完整名字
                    if (nameBytes.length > 100) {
                        writeLongNameHeader(rawOut, nameBytes);
                    }
                    System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
                    int mode = dir ? 0755 : tarFileMode(file);
                    writeOctal(header, 100, 8, mode);
                    writeOctal(header, 108, 8, 0);
                    writeOctal(header, 116, 8, 0);
                    writeOctal(header, 124, 12, size);
                    writeOctal(header, 136, 12, System.currentTimeMillis() / 1000);
                    // checksum 字段先填空格
                    for (int i = 148; i < 156; i++) header[i] = 32;
                    header[156] = (byte) (dir ? '5' : '0');
                    System.arraycopy(new byte[]{'u','s','t','a','r',' ',' '}, 0, header, 257, 7);
                    int sum = 0;
                    for (byte b : header) sum += b & 0xff;
                    writeOctal(header, 148, 8, sum);
                    rawOut.write(header);
                    if (!dir && size > 0) {
                        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) > 0) rawOut.write(buf, 0, n);
                        }
                    }
                    int pad = (int) ((512 - (size % 512)) % 512);
                    if (!dir && pad > 0) rawOut.write(zeros, 0, pad);
                    count[0]++;
                }
                @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) return java.nio.file.FileVisitResult.CONTINUE;
                    writeEntry(file, relName(file), attrs.size(), false);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(dir) && !dir.equals(root)) return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    writeEntry(dir, relName(dir), 0, true);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        }
        rawOut.write(zeros);
        rawOut.write(zeros);
        rawOut.flush();
        return count[0];
    }

    private static int tarFileMode(Path file) {
        try {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> perms =
                    Files.getPosixFilePermissions(file, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            int mode = 0;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_READ)) mode |= 0400;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)) mode |= 0200;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)) mode |= 0100;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ)) mode |= 0040;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)) mode |= 0020;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE)) mode |= 0010;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ)) mode |= 0004;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) mode |= 0002;
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE)) mode |= 0001;
            return mode > 0 ? mode : (dirCheckExec(file) ? 0755 : 0644);
        } catch (Exception e) {
            return dirCheckExec(file) ? 0755 : 0644;
        }
    }

    private static boolean dirCheckExec(Path file) {
        return Files.isExecutable(file);
    }

    private static void writeLongNameHeader(OutputStream out, byte[] nameBytes) throws IOException {
        byte[] header = new byte[512];
        System.arraycopy("././@LongLink".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, header, 0, 13);
        writeOctal(header, 100, 8, 0644);
        writeOctal(header, 124, 12, nameBytes.length + 1);
        header[156] = 'L';
        for (int i = 148; i < 156; i++) header[i] = 32;
        int sum = 0;
        for (byte b : header) sum += b & 0xff;
        writeOctal(header, 148, 8, sum);
        out.write(header);
        out.write(nameBytes);
        out.write(0);
        int pad = (int) ((512 - ((nameBytes.length + 1) % 512)) % 512);
        out.write(new byte[pad]);
    }

    private static void writeOctal(byte[] header, int offset, int len, long value) {
        String s = Long.toOctalString(value);
        for (int i = 0; i < len - 1; i++) header[offset + i] = '0';
        int start = Math.max(offset, offset + len - 1 - s.length());
        byte[] sb = s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(sb, 0, header, start, Math.min(sb.length, len - 1));
        header[offset + len - 1] = 0;
    }

    private static int parseOctalSafe(byte[] block, int offset, int len) {
        try { return (int) parseOctal(block, offset, len); } catch (RuntimeException e) { return 0644; }
    }

    private static long parseOctal(byte[] block, int offset, int len) {
        String s = new String(block, offset, len, java.nio.charset.StandardCharsets.US_ASCII)
                .replace("\0", "").trim();
        if (s.isEmpty()) return 0;
        return Long.parseLong(s, 8);
    }

    private static String tarString(byte[] block, int offset, int len) {
        int end = offset;
        while (end < offset + len && block[end] != 0) end++;
        return new String(block, offset, end - offset, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static Path safeTarget(Path dest, String entryName) throws ToolException {
        String clean = entryName.replace('\\', '/');
        if (clean.startsWith("/") || clean.matches("^[A-Za-z]:.*")) {
            throw new ToolException("拒绝归档内的绝对路径条目: " + entryName);
        }
        Path realRoot = dest.toAbsolutePath().normalize();
        Path target = realRoot.resolve(clean).normalize();
        if (!target.startsWith(realRoot) || Files.isSymbolicLink(target)) {
            throw new ToolException("拒绝归档路径穿越（Zip Slip）条目: " + entryName);
        }
        Path ancestor = target.getParent();
        while (ancestor != null && !Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        try {
            if (ancestor == null || !ancestor.toRealPath().startsWith(realRoot)) {
                throw new ToolException("拒绝通过符号链接目录越界解压: " + entryName);
            }
        } catch (java.io.IOException e) {
            throw new ToolException("无法校验解压目标路径: " + entryName);
        }
        return target;
    }

    private interface EntryConsumer {
        void accept(String name, long size, boolean dir, InputStream in) throws Exception;
        default void acceptWithMode(String name, long size, boolean dir, int mode, char type, String linkName, InputStream in) throws Exception {
            accept(name, size, dir, in);
        }
    }

    /// 顺序读取归档条目，逐条回调消费（流由本方法统一管理并关闭，回调内必须立即读完当前条目）。
    private static void forEachEntry(Path archive, EntryConsumer consumer) throws ToolException {
        String name = archive.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        try {
            if (name.endsWith(".zip") || name.endsWith(".jar")) {
                try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(archive.toFile())) {
                    var entries = zf.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry ze = entries.nextElement();
                        try (InputStream in = ze.isDirectory() ? null : new BufferedInputStream(zf.getInputStream(ze))) {
                            consumer.accept(ze.getName(), ze.getSize(), ze.isDirectory(), in);
                        }
                    }
                }
                return;
            }
            try (InputStream rawIn = new BufferedInputStream(Files.newInputStream(archive));
                 InputStream base = (name.endsWith(".gz") || name.endsWith(".tgz")) ? new GZIPInputStream(rawIn) : rawIn) {
                String pendingLongName = null;
                byte[] header = new byte[512];
                while (true) {
                    int read = base.readNBytes(header, 0, 512);
                    if (read < 512) break;
                    boolean allZero = true;
                    for (byte b : header) if (b != 0) { allZero = false; break; }
                    if (allZero) break;
                    long size = parseOctal(header, 124, 12);
                    byte type = header[156];
                    if (size < 0 || size > MAX_ENTRY_BYTES) {
                        throw new ToolException("归档条目大小非法或超过 1 GiB 上限: " + name);
                    }
                    String entryName = tarString(header, 0, 100);
                    String prefix = tarString(header, 345, 155);
                    if (!prefix.isEmpty()) entryName = prefix + "/" + entryName;
                    long toSkip = (size % 512 == 0) ? size : ((size / 512) + 1) * 512;
                    if (type == 'L') {
                        byte[] longData = base.readNBytes((int) Math.min(size, 65536));
                        long skipRest = (toSkip - longData.length);
                        while (skipRest > 0) skipRest -= base.skip(skipRest);
                        pendingLongName = new String(longData, java.nio.charset.StandardCharsets.UTF_8)
                                .replace("\0", "").trim();
                        continue;
                    }
                    if (pendingLongName != null && !pendingLongName.isEmpty()) {
                        entryName = pendingLongName;
                        pendingLongName = null;
                    }
                    long finalSize = size;
                    String finalEntryName = entryName;
                    // PAX 扩展头（'x' 扩展下一条、'g' 全局）和 GNU LongLink 一样不是用户文件：
                    // 读取并跳过其载荷（可顺带解析 path= 覆盖文件名），绝不落盘成文件。
                    if (type == 'x' || type == 'g') {
                        byte[] paxData = base.readNBytes((int) Math.min(size, 1_048_576));
                        long paxRem = toSkip - paxData.length;
                        while (paxRem > 0) {
                            long r = base.skip(paxRem);
                            if (r <= 0) break;
                            paxRem -= r;
                        }
                        if (type == 'x') {
                            String txt = new String(paxData, java.nio.charset.StandardCharsets.UTF_8);
                            for (String line : txt.split("\n")) {
                                int sp = line.indexOf(' ');
                                int eq = sp > 0 ? line.indexOf('=', sp) : -1;
                                if (eq > 0 && line.substring(sp + 1, eq).equals("path")) {
                                    String p = line.substring(eq + 1).replace("\r", "");
                                    if (!p.isEmpty()) pendingLongName = p;
                                }
                            }
                        }
                        continue;
                    }
                    boolean isDir = type == '5' || entryName.endsWith("/");
                    if (type == '2' || type == '1') {
                        // 软链接/硬链接：不做任意目标链接（防 symlink pivot），跳过链接体并记录提示，不伪装成普通空文件。
                        long skipped = 0;
                        while (skipped < toSkip) skipped += Math.max(1, base.skip(toSkip - skipped));
                        // 不在磁盘上创建空目录或链接占位，直接跳过（防 symlink pivot 污染工作区）。
                        continue;
                    }
                    if (isDir) {
                        consumer.accept(entryName, 0, true, null);
                        long skipped = 0;
                        while (skipped < toSkip) skipped += Math.max(1, base.skip(toSkip - skipped));
                    } else {
                        long[] left = {finalSize};
                        InputStream slice = new InputStream() {
                            @Override public int read() throws IOException {
                                if (left[0] <= 0) return -1;
                                int b = base.read();
                                if (b >= 0) left[0]--;
                                return b;
                            }
                            @Override public int read(byte[] buf, int off, int len) throws IOException {
                                if (left[0] <= 0) return -1;
                                int n = base.read(buf, off, (int) Math.min(len, left[0]));
                                if (n > 0) left[0] -= n;
                                return n;
                            }
                        };
                        consumer.acceptWithMode(finalEntryName, finalSize, false, parseOctalSafe(header, 100, 8), '0', "", slice);
                        // 把当前条目剩余字节和尾部 padding 全部跳过
                        long remain = (toSkip - finalSize) + left[0];
                        while (remain > 0) {
                            long r = base.skip(remain);
                            if (r <= 0) break;
                            remain -= r;
                        }
                    }
                }
            }
        } catch (ToolException te) {
            throw te;
        } catch (Exception e) {
            throw new ToolException("处理归档失败（格式不支持、条目路径不安全或文件损坏）: " + e.getMessage());
        }
    }
}
