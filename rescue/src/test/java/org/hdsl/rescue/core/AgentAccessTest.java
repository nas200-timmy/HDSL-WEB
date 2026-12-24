/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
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

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @org.junit.jupiter.api.Test
    void simulatedAgentGroupsIncludeEtcGroupMemberships() {
        String group = "root:x:0:\nhdsl:x:1000:\nhdsl-render:x:105:hdsl,other\nunrelated:x:106:root\n";
        java.util.List<Integer> gids = AgentAccess.supplementaryGids(group, "hdsl", 1000,
                "Groups:\t1000 0 105\n");
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(105), gids);
        // 没有 /etc/group 时回退用进程 Groups（去主组与 root 组）
        java.util.List<Integer> fallback = AgentAccess.supplementaryGids(null, "hdsl", 1000,
                "Groups:\t0 1000 105\n");
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(105), fallback);
    }

    @Test
    void bareMetalRootSimulatesRootWhileContainerRootSimulatesAgentUid() {
        // Bare-metal root: Bash runs as root without setpriv, file tools must too.
        assertEquals(0, AgentAccess.simulatedUidFor(0, false, null));
        assertEquals(0, AgentAccess.simulatedUidFor(0, false, "1000"));
        // Container root: children drop to agent uid (default 1000, or HDSL_AGENT_UID).
        assertEquals(1000, AgentAccess.simulatedUidFor(0, true, null));
        assertEquals(1001, AgentAccess.simulatedUidFor(0, true, "1001"));
        // Non-root helper already dropped: uses its own euid.
        assertEquals(1000, AgentAccess.simulatedUidFor(1000, true, null));
    }

    @Test
    void inContainerMarkerMatchesDockerAndCgroupShapes(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        java.nio.file.Path docker = tmp.resolve(".dockerenv");
        java.nio.file.Path none = tmp.resolve("none");
        java.nio.file.Path cg1 = tmp.resolve("cg1");
        java.nio.file.Path cg2 = tmp.resolve("cg2");
        java.nio.file.Files.writeString(cg1, "0::/docker/containerd/");
        java.nio.file.Files.writeString(cg2, "0::/user.slice");
        assertFalse(HostPlatform.inContainer(none, none, cg2, cg2));
        java.nio.file.Files.writeString(docker, "");
        assertTrue(HostPlatform.inContainer(docker, none, cg2, cg2));
    }
}