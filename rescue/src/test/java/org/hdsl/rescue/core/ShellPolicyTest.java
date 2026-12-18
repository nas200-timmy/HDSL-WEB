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

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShellPolicyTest {

    @Test
    void programOfSkipsWrappersAndKeepsBasename() {
        assertEquals("rm", ShellPolicy.programOf("sudo rm -rf x"));
        assertEquals("cat", ShellPolicy.programOf("env FOO=1 /usr/bin/cat file"));
        assertEquals("ls", ShellPolicy.programOf("nice ls"));
        assertEquals("", ShellPolicy.programOf(""));
    }

    @Test
    void scopeKeyUsesProgramForShellCalls() {
        JsonObject args = new JsonObject();
        args.addProperty("command", "sudo rm -rf tmp");
        assertEquals("Bash:rm", ShellPolicy.scopeKey("Bash", args));
        assertEquals("Write", ShellPolicy.scopeKey("Write", new JsonObject()));
    }

    @Test
    void sensitiveCommandsNeedApprovalButPlainOnesDoNot() {
        assertTrue(ShellPolicy.isSensitive("rm -rf build"));
        assertTrue(ShellPolicy.isSensitive("git push origin main"));
        assertTrue(ShellPolicy.isSensitive("env | sort"));
        assertTrue(ShellPolicy.isSensitive("find . -name '*.tmp' -delete"));
        assertFalse(ShellPolicy.isSensitive("ls -la"));
        assertFalse(ShellPolicy.isSensitive("echo hello"));
    }

    @Test
    void leavesWorkspaceDetectsAbsoluteAndParentPaths() {
        Path root = Path.of("/data/workspace");
        assertFalse(ShellPolicy.leavesWorkspace("ls src/main", root));
        assertFalse(ShellPolicy.leavesWorkspace("cat $HOME/file.txt", root));
        assertFalse(ShellPolicy.leavesWorkspace("cat /dev/null", root));
        assertTrue(ShellPolicy.leavesWorkspace("cat /etc/hosts", root));
        assertTrue(ShellPolicy.leavesWorkspace("cat ../secret", root));
        assertTrue(ShellPolicy.leavesWorkspace("python -c \"open('/etc/passwd')\"", root));
        assertTrue(ShellPolicy.leavesWorkspace("systemctl restart nginx", root));
    }
}
