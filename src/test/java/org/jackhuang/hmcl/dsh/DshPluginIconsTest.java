/*
 * HDSL
 * Copyright (C) 2026  HDSL contributors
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
package org.jackhuang.hmcl.dsh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class DshPluginIconsTest {

    private static void manifest(Path pkg, String body) throws Exception {
        Files.writeString(pkg.resolve("package.json"), body);
    }

    @Test
    void resolvesRelativeIconWithLeadingDotSlashAndUppercaseExtension(@TempDir Path pkg) throws Exception {
        Path assets = pkg.resolve("assets");
        Files.createDirectories(assets);
        Files.write(assets.resolve("Logo.SVG"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes());
        manifest(pkg, "{\"name\":\"p\",\"icon\":\"./assets/Logo.SVG\"}");

        Path icon = DshPluginIcons.iconFile(pkg);
        assertNotNull(icon);
        assertEquals(assets.resolve("Logo.SVG").toRealPath(), icon);
        assertEquals("image/svg+xml", DshPluginIcons.mimeType(icon));
    }

    @Test
    void refusesAbsoluteSchemeTraversalAndForeignExtension(@TempDir Path root) throws Exception {
        Path pkg = Files.createDirectories(root.resolve("pkg"));
        Files.write(root.resolve("secret.png"), new byte[16]);
        manifest(pkg, "{\"icon\":\"" + root.resolve("secret.png").toString().replace("\\", "\\\\") + "\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "absolute path refused");

        manifest(pkg, "{\"icon\":\"../secret.png\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "parent traversal refused");

        manifest(pkg, "{\"icon\":\"https://example.com/icon.png\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "http scheme refused");

        manifest(pkg, "{\"icon\":\"file:./icon.png\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "file scheme refused");

        Files.write(pkg.resolve("page.html"), b("<html></html>"));
        manifest(pkg, "{\"icon\":\"./page.html\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "non-image extension refused");
    }

    @Test
    void refusesSymlinkEscapingPackageAndOversizedIcon(@TempDir Path root) throws Exception {
        Path pkg = Files.createDirectories(root.resolve("pkg"));
        Path outside = root.resolve("outside.png");
        Files.write(outside, new byte[32]);
        Files.createSymbolicLink(pkg.resolve("icon.png"), outside);
        manifest(pkg, "{\"icon\":\"./icon.png\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "symlink resolving outside package refused");

        byte[] big = new byte[256 * 1024 + 1];
        Files.write(pkg.resolve("big.png"), big);
        manifest(pkg, "{\"icon\":\"./big.png\"}");
        assertNull(DshPluginIcons.iconFile(pkg), "icon over 256 KiB refused");
    }

    @Test
    void returnsNullWhenNoIconDeclaredOrFileMissing(@TempDir Path pkg) throws Exception {
        manifest(pkg, "{\"name\":\"plain\"}");
        assertNull(DshPluginIcons.iconFile(pkg));
        manifest(pkg, "{\"icon\":\"./missing.png\"}");
        assertNull(DshPluginIcons.iconFile(pkg));
        assertNull(DshPluginIcons.iconFile(pkg.resolve("no-such-dir")));
    }

    private static byte[] b(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
