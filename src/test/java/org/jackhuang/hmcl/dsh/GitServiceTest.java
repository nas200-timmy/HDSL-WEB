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

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitServiceTest {

    @TempDir
    Path temp;

    @Test
    void appliesAPatchToAZipExtractedTreeWithoutGitMetadata() throws Exception {
        Path source = temp.resolve("src");
        Files.createDirectories(source.resolve("web"));
        Files.writeString(source.resolve("web/app.ts"), "const a = 1;\nexport default a;\n");
        Path patch = temp.resolve("change.patch");
        Files.writeString(patch, """
                diff --git a/web/app.ts b/web/app.ts
                index 1111111..2222222 100644
                --- a/web/app.ts
                +++ b/web/app.ts
                @@ -1,2 +1,2 @@
                 const a = 1;
                -export default a;
                +export default a + 1;
                diff --git a/web/extra.ts b/web/extra.ts
                new file mode 100644
                index 0000000..3333333
                --- /dev/null
                +++ b/web/extra.ts
                @@ -0,0 +1 @@
                +export const extra = true;
                """);

        GitService.applyPatch(source, patch);

        assertEquals("const a = 1;\nexport default a + 1;\n",
                Files.readString(source.resolve("web/app.ts")));
        assertEquals("export const extra = true;\n",
                Files.readString(source.resolve("web/extra.ts")));
        assertFalse(Files.exists(source.resolve(".git")), "the scratch .git must not pollute the tree");
    }

    @Test
    void rejectsAConflictingHunkWithoutTouchingTheFile() throws Exception {
        Path source = temp.resolve("src");
        Files.createDirectories(source);
        Files.writeString(source.resolve("a.txt"), "hello\nupstream changed\n");
        Path patch = temp.resolve("conflict.patch");
        Files.writeString(patch, """
                diff --git a/a.txt b/a.txt
                index 1111111..2222222 100644
                --- a/a.txt
                +++ b/a.txt
                @@ -1,2 +1,2 @@
                 hello
                -world
                +patched
                """);

        assertThrows(IOException.class, () -> GitService.applyPatch(source, patch));
        assertEquals("hello\nupstream changed\n", Files.readString(source.resolve("a.txt")));
    }

    @Test
    void resolvesHeadOfARemoteWithoutShellingOutToGit() throws Exception {
        Path remote = temp.resolve("remote");
        String head;
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("README.md"), "hi\n");
            git.add().addFilepattern("README.md").call();
            var commit = git.commit()
                    .setAuthor(new PersonIdent("Tester", "tester@example.com"))
                    .setCommitter(new PersonIdent("Tester", "tester@example.com"))
                    .setMessage("init")
                    .call();
            head = commit.getName();
        }

        assertEquals(head, GitService.resolveHead(remote.toUri().toString()));
        assertTrue(GitService.lsRemote(remote.toUri().toString()).stream()
                .anyMatch(ref -> "HEAD".equals(ref.name()) && head.equals(ref.commit())));
    }
}
