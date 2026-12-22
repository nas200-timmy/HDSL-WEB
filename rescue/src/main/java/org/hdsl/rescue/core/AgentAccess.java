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
        int euid = HostPlatform.effectiveUid();
        if (euid > 0) {
            return euid;
        }
        String cfg = System.getenv("HDSL_AGENT_UID");
        if (cfg != null && !cfg.isBlank()) {
            try {
                int n = Integer.parseInt(cfg.trim());
                if (n > 0 && n < 65536) {
                    return n;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return 1000;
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
            Set<Integer> groups = HostPlatform.effectiveUid() == 0
                    ? simulatedAgentGroups() : currentGroups();
            return matchesPermissions(uid, gid, perms, ownerBit, groupBit, otherBit,
                    agentUid(), groups);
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
        out.add(agentUid());
        return Set.copyOf(out);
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
