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
package org.jackhuang.hmcl.dsh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PnpmProvisionerTest {

    @TempDir
    Path temp;

    @Test
    void replacesAnOldSystemPnpmWithAPanelPrivateOne() throws Exception {
        Path bin = temp.resolve("node-bin");
        Files.createDirectories(bin);
        Path node = script(bin.resolve("node"), "echo 'v22.19.0'");
        Path oldPnpm = script(bin.resolve("pnpm"), "echo '9.15.9'");
        List<String> npmArgs = new ArrayList<>();
        Path npm = script(bin.resolve("npm"), """
                echo "$@" > "%s/npm-args.txt"
                prefix=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "--prefix" ]; then prefix="$2"; shift 2; else shift; fi
                done
                mkdir -p "$prefix/node_modules/.bin"
                printf '#!/bin/sh\\necho "11.28.2"\\n' > "$prefix/node_modules/.bin/pnpm"
                chmod +x "$prefix/node_modules/.bin/pnpm"
                """.formatted(temp));

        DshNodeRuntime oldRuntime = new DshNodeRuntime(node, "22.19.0", npm, "10.0.0",
                oldPnpm, "9.15.9");
        DshNodeRuntime resolved = PnpmProvisioner.ensure(oldRuntime, temp.resolve("store"), null);

        assertNotEquals(oldPnpm, resolved.pnpm());
        assertTrue(resolved.pnpm().startsWith(temp.resolve("store")));
        assertEquals("11.28.2", resolved.pnpmVersion());
        String recorded = Files.readString(temp.resolve("npm-args.txt")).trim()
                .replaceAll(" --registry=\\S+", " --registry=https://registry.npmjs.org/");
        assertTrue(recorded.startsWith("install --prefix " + temp.resolve("store")
                        + "/." + PnpmProvisioner.VERSION + ".installing-"), recorded);
        assertTrue(recorded.endsWith(" pnpm@" + PnpmProvisioner.VERSION
                + " --registry=https://registry.npmjs.org/ --no-audit --no-fund"), recorded);

        // A second call reuses the provisioned copy without invoking npm again.
        Files.delete(temp.resolve("npm-args.txt"));
        DshNodeRuntime cached = PnpmProvisioner.ensure(oldRuntime, temp.resolve("store"), null);
        assertEquals(resolved.pnpm(), cached.pnpm());
        assertTrue(!Files.exists(temp.resolve("npm-args.txt")));
    }

    @Test
    void unusableInstalledPnpmFailsClosedInsteadOfReturningNullVersion() throws Exception {
        Path bin = temp.resolve("bad-node-bin");
        Files.createDirectories(bin);
        Path node = script(bin.resolve("node"), "echo 'v22.19.0'");
        Path oldPnpm = script(bin.resolve("pnpm"), "echo '9.15.9'");
        Path npm = script(bin.resolve("npm"), """
                prefix=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "--prefix" ]; then prefix="$2"; shift 2; else shift; fi
                done
                mkdir -p "$prefix/node_modules/.bin"
                printf '#!/bin/sh\\nexit 1\\n' > "$prefix/node_modules/.bin/pnpm"
                chmod +x "$prefix/node_modules/.bin/pnpm"
                """);

        DshNodeRuntime oldRuntime = new DshNodeRuntime(node, "22.19.0", npm, "10.0.0",
                oldPnpm, "9.15.9");
        org.junit.jupiter.api.Assertions.assertThrows(DshException.class,
                () -> PnpmProvisioner.ensure(oldRuntime, temp.resolve("bad-store"), null));
        org.junit.jupiter.api.Assertions.assertFalse(isUsableForTest(null));
        org.junit.jupiter.api.Assertions.assertTrue(isUsableForTest("10.9.0"));
    }

    private static boolean isUsableForTest(String version) {
        return PnpmProvisioner.isUsablePnpmVersion(version);
    }

    private static Path script(Path path, String body) throws Exception {
        Files.writeString(path, "#!/bin/sh\n" + body + "\n");
        path.toFile().setExecutable(true);
        return path;
    }
}
