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
package org.jackhuang.hmcl.web.pi;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PiPanelExtensionTest {

    @Test
    void installsTheUndoCommand(@TempDir Path home) throws IOException {
        PiPanelExtension.install(home);
        Path file = home.resolve(".pi/agent/extensions/hdsl-panel.ts");
        assertTrue(Files.isRegularFile(file));
        String source = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(source.contains("registerCommand(\"undo\""));
        assertTrue(source.contains("navigateTree"));
    }
}
