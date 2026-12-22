/*
 * HDSL-web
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
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.tool.ReadFileTool;
import org.hdsl.rescue.tool.WriteFileTool;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The panel side of the dropped file-tool helper.
class RescueAgentExecTest {

    @Test
    void onlyTheFiveFileToolsAreRoutedToTheHelper() {
        assertTrue(RescueAgentExec.handles("Read"));
        assertTrue(RescueAgentExec.handles("Write"));
        assertTrue(RescueAgentExec.handles("Edit"));
        assertTrue(RescueAgentExec.handles("Glob"));
        assertTrue(RescueAgentExec.handles("Grep"));
        assertFalse(RescueAgentExec.handles("Bash"));
        assertFalse(RescueAgentExec.handles("panel_status"));
        assertFalse(RescueAgentExec.handles("Git"));
    }

    @Test
    void theHelperCommandNamesTheRunnerClassAndJavaBinary() {
        RescueAgentExec exec = new RescueAgentExec(null);
        List<String> command = exec.helperCommand();
        assertEquals(RescueAgentExec.javaExecutable(), command.get(0));
        assertTrue(command.contains("-cp"));
        assertTrue(command.contains("org.hdsl.rescue.tool.AgentToolRunner"));
        assertNotNull(RescueAgentExec.helperClasspath(null),
                "the test JVM always knows its own classpath");
    }

    /// Without a container root (bare deployment, dev, CI) nobody is dropped,
    /// so the tools must stay in-process and the wrapper is the identity.
    @Test
    void withoutAnActiveDropTheToolIsLeftInPlace(@TempDir Path workspace) throws Exception {
        RescueAgentExec exec = new RescueAgentExec(null);
        if (exec.active()) {
            // Running as root inside a container: the helper is live; just check
            // the wrapper keeps the tool's identity.
            Tool wrapped = exec.wrap(new ReadFileTool());
            assertEquals("Read", wrapped.name());
            assertFalse(wrapped.mutates());
            return;
        }
        Tool read = new ReadFileTool();
        assertSame(read, exec.wrap(read));
        ToolException e = assertThrows(ToolException.class,
                () -> exec.execute("Read", new JsonObject(), null));
        assertTrue(e.getMessage().contains("不可用"), e.getMessage());
    }

    @Test
    void availableFollowsThePrivilegeSplit(@TempDir Path workspace) {
        boolean canDrop = Privileges.dropsChildren() && Privileges.dropActive();
        assertEquals(canDrop, RescueAgentExec.available(null));
    }
}
