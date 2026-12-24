/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashSet;
import java.util.Set;

/// POSIX view of file tools when they run inside the calling JVM.
///
/// Only a **root** JVM bypasses permission bits and needs to emulate the agent
/// (`HDSL_AGENT_UID`, default 1000). A non-root JVM (dropped helper, or bare-metal
/// panel started by a user such as CI's uid 1001) acts under its own effective uid
/// and group set — comparing against hardcoded 1000 wrongly denied 0700/0600
/// files owned by that user.
public final class AgentAccess {

    private static volatile Set<Integer> cachedGroups;

    private AgentAccess() {
    }

    public static int agentUid() {
        return simulatedUidFor(HostPlatform.effectiveUid(), HostPlatform.inContainer(),
                System.getenv("HDSL_AGENT_UID"));
    }

    /// Which uid's POSIX permission bits a file tool should enforce:
    /// - inside a container as root, children drop to `HDSL_AGENT_UID` (default
    ///   1000), so in-process file tools emulate that agent uid;
    /// - on bare-metal root (FreeBSD / non-container Linux), children run as
    ///   root with NO drop — emulating uid 1000 here would deny writes to root
    ///   files Bash happily edits, so simulate uid 0 (owner of the JVM).
    /// - when not root at all, act as the JVM's own effective uid.
    static int simulatedUidFor(int euid, boolean inContainer, String configuredUid) {
        if (euid > 0) {
            return euid;
        }
        if (inContainer) {
            if (configuredUid != null && !configuredUid.isBlank()) {
                try {
                    int n = Integer.parseInt(configuredUid.trim());
                    if (n > 0 && n < 65536) {
                        return n;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return 1000;
        }
        // Bare-metal root: Bash and non-helper file tools run as root.
        return 0;
    }

    public static boolean canRead(Path path) {
        return allowed(path, PosixFilePermission.OWNER_READ,
                PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ);
    }

    public static boolean canWrite(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Path parent = path.getParent();
            return parent == null || canWrite(parent);
        }
        return allowed(path, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);
    }

    private static boolean allowed(Path path, PosixFilePermission ownerBit,
                                   PosixFilePermission groupBit, PosixFilePermission otherBit) {
        try {
            Path real = Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
            if (!Files.exists(real)) {
                return true;
            }
            if (!Files.getFileStore(real).supportsFileAttributeView("posix")) {
                return true;
            }
            PosixFileAttributes attrs = Files.readAttributes(real, PosixFileAttributes.class);
            int uid = ((Number) Files.getAttribute(real, "unix:uid", LinkOption.NOFOLLOW_LINKS)).intValue();
            int gid = ((Number) Files.getAttribute(real, "unix:gid", LinkOption.NOFOLLOW_LINKS)).intValue();
            Set<PosixFilePermission> perms = attrs.permissions();
            int simUid = agentUid();
            if (HostPlatform.effectiveUid() == 0 && simUid == 0) {
                // Real root acting as root: Linux/BSD root ignores POSIX mode bits.
                return true;
            }
            Set<Integer> groups = HostPlatform.effectiveUid() == 0
                    ? simulatedAgentGroups() : currentGroups();
            return matchesPermissions(uid, gid, perms, ownerBit, groupBit, otherBit,
                    simUid, groups);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static boolean matchesPermissions(int fileUid, int fileGid, Set<PosixFilePermission> perms,
                                      PosixFilePermission ownerBit, PosixFilePermission groupBit,
                                      PosixFilePermission otherBit, int targetUid,
                                      Set<Integer> targetGids) {
        if (fileUid == targetUid) {
            return perms.contains(ownerBit);
        }
        if (targetGids.contains(fileGid)) {
            return perms.contains(groupBit);
        }
        return perms.contains(otherBit);
    }

    private static Set<Integer> simulatedAgentGroups() {
        Set<Integer> out = new LinkedHashSet<>();
        String cfg = System.getenv("HDSL_AGENT_GID");
        if (cfg != null && cfg.trim().matches("\\d+")) {
            out.add(Integer.parseInt(cfg.trim()));
        }
        int uid = agentUid();
        out.add(uid);
        // 与 Privileges.agentGroups() 对齐：进程内权限模拟必须知道真实降权进程的补充组
        // （例如 hdsl 用户在 /etc/group 里还属于 gid 105 的 hdsl-render 组），否则只靠
        // 补充组可访问的目录/文件会被进程内工具误判为不可访问（保守误拒）。
        String groupText = readQuietly(Path.of("/etc/group"));
        String passwdText = readQuietly(Path.of("/etc/passwd"));
        String procStatus = readQuietly(Path.of("/proc/self/status"));
        String userName = userNameForUid(passwdText, uid);
        if (userName == null) userName = "hdsl";
        out.addAll(supplementaryGids(groupText, userName, uid, procStatus));
        return Set.copyOf(out);
    }

    static java.util.List<Integer> supplementaryGids(String groupFile, String userName,
                                                     int primaryGid, String procStatus) {
        // 与 Privileges.supplementaryGids 同一条规则（rescue 模块不依赖面板类，按纯函数复制）：
        // groupFile 存在时以 groupFile 的成员关系为准；groupFile 缺失时才用进程 Groups 兜底。
        java.util.TreeSet<Integer> gids = new java.util.TreeSet<>();
        java.util.Set<Integer> known = new java.util.HashSet<>();
        if (groupFile != null) {
            for (String line : groupFile.split("\\R")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] fields = line.split(":", -1);
                if (fields.length < 4) continue;
                int gid;
                try { gid = Integer.parseInt(fields[2].trim()); } catch (NumberFormatException e) { continue; }
                if (gid <= 0) continue;
                known.add(gid);
                if (userName != null) {
                    for (String member : fields[3].split(",")) {
                        if (member.trim().equals(userName)) { gids.add(gid); break; }
                    }
                }
            }
        }
        boolean groupFileMissing = groupFile == null || groupFile.isBlank();
        if (procStatus != null) {
            for (String line : procStatus.split("\\R")) {
                if (!line.startsWith("Groups:")) continue;
                for (String value : line.substring(7).trim().split("\\s+")) {
                    try {
                        int gid = Integer.parseInt(value);
                        if (gid > 0 && gid != primaryGid && (groupFileMissing || known.contains(gid))) {
                            gids.add(gid);
                        }
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        gids.remove(primaryGid);
        gids.remove(0);
        return java.util.List.copyOf(gids);
    }

    private static @org.jetbrains.annotations.Nullable String userNameForUid(String passwd, int uid) {
        if (passwd == null) return null;
        for (String line : passwd.split("\\R")) {
            String[] parts = line.split(":", -1);
            if (parts.length >= 3) {
                try {
                    if (Integer.parseInt(parts[2].trim()) == uid) return parts[0];
                } catch (NumberFormatException ignored) { }
            }
        }
        return null;
    }

    private static String readQuietly(Path path) {
        try {
            return Files.isReadable(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /// Effective group ids of this JVM process (cached: process groups do not
    /// change during one helper/tool JVM's lifetime).
    private static Set<Integer> currentGroups() {
        Set<Integer> cached = cachedGroups;
        if (cached != null) return cached;
        Set<Integer> found = new LinkedHashSet<>();
        try {
            if (Files.isReadable(Path.of("/proc/self/status"))) {
                for (String line : Files.readAllLines(Path.of("/proc/self/status"), StandardCharsets.UTF_8)) {
                    if (line.startsWith("Gid:")) {
                        String[] parts = line.substring(4).trim().split("\\s+");
                        if (parts.length >= 2) found.add(Integer.parseInt(parts[1]));
                    } else if (line.startsWith("Groups:")) {
                        for (String part : line.substring(7).trim().split("\\s+")) {
                            if (!part.isEmpty()) found.add(Integer.parseInt(part));
                        }
                    }
                }
            }
        } catch (RuntimeException | IOException ignored) {
        }
        if (found.isEmpty()) {
            for (String idBin : java.util.List.of("/usr/bin/id", "/bin/id", "id")) {
                try {
                    Process p = new ProcessBuilder(idBin, "-G").redirectErrorStream(true).start();
                    if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                        continue;
                    }
                    String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                    if (p.exitValue() == 0 && !text.isEmpty()) {
                        for (String part : text.split("\\s+")) {
                            found.add(Integer.parseInt(part));
                        }
                        break;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception ignored) {
                }
            }
        }
        cachedGroups = Set.copyOf(found);
        return cachedGroups;
    }
}
