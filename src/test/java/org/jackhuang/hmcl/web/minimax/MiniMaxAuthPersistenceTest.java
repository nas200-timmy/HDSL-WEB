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
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiniMaxAuthPersistenceTest {

    @Test
    void expectedKeyMatchesUpstreamNodeHashVector() {
        // Python reference: base64.urlsafe_b64encode(sha256(b"/tmp/test-mm-auth/auth\0mcode-public").digest()).rstrip(b"=")
        String expected = "com.minimax.mcode.oauth.prod.cn\u0000"
                + "1XLc9qINkjXTLtvB59rRMyBDy0Jpj__7gku30iF070U";
        assertEquals(expected, MiniMaxAuthPersistence.expectedRecordKey(
                Path.of("/tmp/test-mm-auth"), "prod", "cn"));
    }

    @Test
    void migratesSingleOrphanRecordKeyAtomicallyAndPrivately(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("relocated-mm").toAbsolutePath().normalize();
        Path ns = dataDir.resolve("auth/prod/cn/mcode-public");
        Files.createDirectories(ns);
        String recordKey = MiniMaxAuthPersistence.expectedRecordKey(dataDir, "prod", "cn");
        Path cred = ns.resolve("auth.json");
        Files.writeString(cred, "{\"schemaVersion\":1,\"records\":{\"com.minimax.mcode.oauth.prod.cn\\u0000ORPHAN\":"
                + "{\"accessToken\":\"tok-keep-me\",\"refreshToken\":\"ref-keep-me\"}}}", StandardCharsets.UTF_8);
        boolean posix = Files.getFileStore(dataDir).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class);

        int migrated = MiniMaxAuthPersistence.prepare(dataDir);
        assertEquals(1, migrated);
        JsonObject parsed = JsonParser.parseString(Files.readString(cred, StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject records = parsed.getAsJsonObject("records");
        assertTrue(records.has(recordKey));
        assertFalse(records.has("com.minimax.mcode.oauth.prod.cn\u0000ORPHAN"));
        assertEquals("tok-keep-me", records.getAsJsonObject(recordKey).get("accessToken").getAsString());
        assertEquals(1, records.size());

        if (posix) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(cred);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
        }

        // Idempotent on subsequent starts.
        assertEquals(0, MiniMaxAuthPersistence.prepare(dataDir));
    }

    @Test
    void leavesMultiRecordStoreUntouchedWhenNoMatch(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("mm").toAbsolutePath().normalize();
        Path ns = dataDir.resolve("auth/prod/en/mcode-public");
        Files.createDirectories(ns);
        Path cred = ns.resolve("auth.json");
        String raw = "{\"schemaVersion\":1,\"records\":{\"a\":{\"accessToken\":\"1\"},\"b\":{\"accessToken\":\"2\"}}}";
        Files.writeString(cred, raw, StandardCharsets.UTF_8);
        assertEquals(0, MiniMaxAuthPersistence.prepare(dataDir));
        assertEquals(raw, Files.readString(cred, StandardCharsets.UTF_8));
    }

    @Test
    void missingAuthDirectoryIsNoOp(@TempDir Path tempDir) {
        assertEquals(0, MiniMaxAuthPersistence.prepare(tempDir.resolve("nope")));
    }
}
