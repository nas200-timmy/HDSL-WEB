/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 */
package org.hdsl.rescue.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentAccessTest {

    @TempDir
    Path dir;

    @Test
    void ownerGroupAndOtherBitsUseTargetUidAndTargetGroupSet() {
        var ownerOnly = PosixFilePermissions.fromString("rw-------");
        var groupOnly = PosixFilePermissions.fromString("---rw----");
        var otherOnly = PosixFilePermissions.fromString("------r--");

        // A uid 1001 process must own its own 0700/0600 files, not uid 1000.
        assertTrue(AgentAccess.matchesPermissions(1001, 1001, ownerOnly,
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                java.nio.file.attribute.PosixFilePermission.OTHERS_READ, 1001, Set.of(1001, 100)));

        // Group membership comes from group ids (here gid 1000 != owner uid 2000).
        assertTrue(AgentAccess.matchesPermissions(2000, 1000, groupOnly,
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                java.nio.file.attribute.PosixFilePermission.OTHERS_READ, 3000, Set.of(999, 1000)));
        assertFalse(AgentAccess.matchesPermissions(2000, 1000, groupOnly,
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                java.nio.file.attribute.PosixFilePermission.OTHERS_READ, 3000, Set.of(1001)));

        // POSIX owner class wins even when 'other' bits are set.
        assertFalse(AgentAccess.matchesPermissions(1001, 1001, otherOnly,
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                java.nio.file.attribute.PosixFilePermission.OTHERS_READ, 1001, Set.of(1001)));
    }

    @Test
    void nonRootOwnerCanReadAndWriteOwnPrivateFiles() throws Exception {
        if (HostPlatform.effectiveUid() <= 0) return; // root panel emulates uid 1000, covered above
        Path file = dir.resolve("private.txt");
        Files.writeString(file, "secret");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertTrue(AgentAccess.canRead(file));
        assertTrue(AgentAccess.canWrite(file));

        Path locked = dir.resolve("locked.txt");
        Files.writeString(locked, "no");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        assertFalse(AgentAccess.canRead(locked));
        assertFalse(AgentAccess.canWrite(locked));
    }
}
