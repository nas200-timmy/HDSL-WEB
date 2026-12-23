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
package org.jackhuang.hmcl.web.brand;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitHubTarballPrefetchTest {

    private static final String ENGINE_URL =
            "https://github.com/ypyik0669/claude-web/releases/download/engine-v2.8.4-cw.8/claude-web-engine-2.8.4-cw.8.tgz";

    @Test
    void findsOnlyGithubReleaseTarballsWithLockIntegrity(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("package.json"), """
                {"dependencies":{
                  "claude-web-engine":"%s",
                  "lodash":"^4.17.21",
                  "local-thing":"file:../thing"
                }}
                """.formatted(ENGINE_URL));
        Files.writeString(dir.resolve("package-lock.json"), """
                {"lockfileVersion":3,"packages":{
                  "node_modules/claude-web-engine":{"version":"2.8.4-cw.8","resolved":"%s","integrity":"sha512-QUJDR0Zf"}
                }}
                """.formatted(ENGINE_URL));

        List<GitHubTarballPrefetch.TarballRef> refs = GitHubTarballPrefetch.findTarballRefs(dir);
        assertEquals(1, refs.size());
        assertEquals("claude-web-engine", refs.get(0).name());
        assertEquals("sha512-QUJDR0Zf", refs.get(0).integrity());

        assertTrue(GitHubTarballPrefetch.isGithubReleaseTarballUrl(ENGINE_URL));
        assertFalse(GitHubTarballPrefetch.isGithubReleaseTarballUrl("https://registry.npmjs.org/lodash/-/lodash-4.17.21.tgz"));
        assertFalse(GitHubTarballPrefetch.isGithubReleaseTarballUrl(null));
    }

    @Test
    void mirrorCandidatesPutRelayBeforeOrigin(@TempDir Path dir) {
        List<String> urls = GitHubTarballPrefetch.candidateUrls(ENGINE_URL, "https://mirror.example.com/gh/");
        assertTrue(urls.get(0).startsWith("https://mirror.example.com/gh/https://github.com/"), urls.toString());
        assertEquals(ENGINE_URL, urls.get(urls.size() - 1));
        assertTrue(urls.stream().anyMatch(u -> u.equals("https://gh-proxy.com/" + ENGINE_URL)), urls.toString());
    }

    @Test
    void integrityVerificationAndLocalRewriteRoundTrip(@TempDir Path dir) throws Exception {
        byte[] goodBytes = "pretend-engine-tarball".getBytes(StandardCharsets.UTF_8);
        String integrity = sha512(goodBytes);
        Path cache = Files.createDirectories(dir.resolve("cache"));
        GitHubTarballPrefetch.TarballRef ref = new GitHubTarballPrefetch.TarballRef(
                "claude-web-engine", ENGINE_URL, integrity);

        // A non-integrity-prefixed or wrong digest must never pass.
        assertFalse(GitHubTarballPrefetch.matchesIntegrity(dir.resolve("missing"), integrity));

        Path pkg = dir.resolve("package.json");
        Path lock = dir.resolve("package-lock.json");
        Files.writeString(pkg, "{\"dependencies\":{\"claude-web-engine\":\"" + ENGINE_URL + "\"}}");
        Files.writeString(lock, "{\"packages\":{\"node_modules/claude-web-engine\":"
                + "{\"resolved\":\"" + ENGINE_URL + "\",\"integrity\":\"" + integrity + "\"}}}");
        byte[] pkgBefore = Files.readAllBytes(pkg);
        byte[] lockBefore = Files.readAllBytes(lock);

        Path cached = cache.resolve(integrity.substring("sha512-".length()).replaceAll("[^A-Za-z0-9_-]", "_") + ".tgz");
        Files.write(cached, goodBytes);
        assertTrue(GitHubTarballPrefetch.matchesIntegrity(cached, integrity));

        // Write a tampered cache file with a different digest name and verify refusal.
        Path bad = dir.resolve("bad.tgz");
        Files.write(bad, "tampered".getBytes(StandardCharsets.UTF_8));
        assertFalse(GitHubTarballPrefetch.matchesIntegrity(bad, integrity));

        Runnable restore = GitHubTarballPrefetch.rewriteToLocalFiles(dir, List.of(ref), cache);
        assertTrue(Files.readString(pkg).contains(cached.toUri().toString()));
        assertTrue(Files.readString(lock).contains(cached.toUri().toString()));
        assertFalse(Files.readString(lock).contains("\"resolved\":\"" + ENGINE_URL + "\""));

        restore.run();
        assertEquals(new String(pkgBefore, StandardCharsets.UTF_8), Files.readString(pkg));
        assertEquals(new String(lockBefore, StandardCharsets.UTF_8), Files.readString(lock));
    }

    private static String sha512(byte[] bytes) throws Exception {
        return "sha512-" + Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-512").digest(bytes));
    }
}
