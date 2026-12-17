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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/// Emulates the reduced agent uid's POSIX view for in-process file tools.
///
/// The panel JVM may run as root in a container; file tools execute inside it
/// and would otherwise bypass kernel permission checks. This helper answers
/// whether uid 1000 (or HDSL_AGENT_UID) could read/write a path by honoring
/// owner/group/other permission bits, so root-owned secrets stay unreachable.
public final class AgentAccess {

    private AgentAccess() {
    }

    public static int agentUid() {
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
            int agent = agentUid();
            if (uid == agent) {
                return perms.contains(ownerBit);
            }
            if (gid == agent && perms.contains(groupBit)) {
                return true;
            }
            return perms.contains(otherBit);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
