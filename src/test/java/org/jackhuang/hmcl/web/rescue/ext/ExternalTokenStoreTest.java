package org.jackhuang.hmcl.web.rescue.ext;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ExternalTokenStoreTest {

    private static class MutableClock extends Clock {
        final AtomicLong millis = new AtomicLong(Instant.parse("2026-12-31T08:00:00Z").toEpochMilli());

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    }

    @Test
    void issueReturnsPlaintextOnceAndPersistsOnlyHash(@TempDir Path dir) throws Exception {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        ExternalTokenStore.IssuedToken issued = store.issue("kimi-code 子代理", "readonly",
                null, null, null, null, null, null, null);

        String plain = issued.plainToken();
        ExternalTokenStore.ExternalToken token = issued.token();
        assertNotNull(plain);
        assertTrue(plain.startsWith("rescue-ext-" + token.id + "."), plain);
        String secret = plain.substring(("rescue-ext-" + token.id + ".").length());
        assertEquals(43, secret.length(), "32 字节 base64url 无填充长度应为 43");

        assertTrue(token.id.matches("^ext-[0-9a-f]{6}$"), token.id);
        assertEquals("readonly", token.tier);
        assertEquals("sha256:" + sha256Hex(secret), token.tokenHash);
        assertEquals("rescue-ext-" + token.id + "." + secret.substring(0, 4), token.tokenPrefix);
        assertEquals(dir.toAbsolutePath().normalize().resolve("rescue/ext-ws/" + token.id).toString(), token.workspace);
        assertEquals(List.of(token.workspace), token.workspaceRoots);
        assertEquals(20, token.rateLimitPerMin);
        assertEquals(2, token.maxConcurrent);
        assertEquals(25, token.maxToolCalls);
        assertEquals(300, token.maxWallSeconds);
        assertFalse(token.allowThinking);
        assertNotNull(token.createdAt);
        assertFalse(token.revoked);

        Path file = dir.resolve("rescue/external-tokens.json");
        String raw = Files.readString(file);
        assertFalse(raw.contains(plain), "文件绝不能包含完整明文 token");
        assertFalse(raw.contains(secret), "文件绝不能包含明文 secret");
        assertTrue(raw.contains("\"version\": 1"));
        assertTrue(raw.contains("\"tokenHash\": \"" + token.tokenHash + "\""));
        assertFalse(Files.exists(dir.resolve("rescue/external-tokens.json.tmp")), "原子替换后不应残留 tmp 文件");
    }

    @Test
    void newInstanceAuthenticatesByHashWithoutReadingPlaintext(@TempDir Path dir) throws Exception {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        ExternalTokenStore.IssuedToken issued = store.issue("ci", "execute",
                dir.resolve("ws").toString(), List.of(dir.toString()), 5, 1, 10, 60, true);

        ExternalTokenStore reloaded = new ExternalTokenStore(dir);
        ExternalTokenStore.ExternalToken auth = reloaded.authenticate(issued.plainToken());
        assertNotNull(auth);
        assertEquals(issued.token().id, auth.id);
        assertEquals("execute", auth.tier);
        assertTrue(auth.allowThinking);
        assertNotNull(auth.lastUsedAt);
    }

    @Test
    void authenticateRejectsWrongMalformedAndRevokedTokens(@TempDir Path dir) {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        ExternalTokenStore.IssuedToken issued = store.issue("t", "propose", null, null, null, null, null, null, null);
        String good = issued.plainToken();
        String badSecret = good.substring(0, good.lastIndexOf('.') + 1) + "A".repeat(43);

        assertNotNull(store.authenticate(good));
        assertNull(store.authenticate(badSecret));
        assertNull(store.authenticate(good + "x"));
        assertNull(store.authenticate(null));
        assertNull(store.authenticate(""));
        assertNull(store.authenticate("random-garbage"));
        assertNull(store.authenticate("rescue-ext-.secretsecretsecret"));
        assertNull(store.authenticate("rescue-ext-ext-000000.nodot"));
        assertNull(store.authenticate("rescue-ext-ext-999999." + "a".repeat(43)));

        assertTrue(store.revoke(issued.token().id));
        assertTrue(store.revoke(issued.token().id), "重复吊销已有 id 仍视为定位成功");
        assertNull(store.authenticate(good), "吊销后必须立即失效");
        assertFalse(store.revoke("ext-does-not-exist"));
    }

    @Test
    void revokeAllAndListRedaction(@TempDir Path dir) {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        var a = store.issue("a", "readonly", null, null, null, null, null, null, null);
        store.issue("b", "propose", null, null, null, null, null, null, null);

        List<ExternalTokenStore.ExternalToken> list = store.list();
        assertEquals(2, list.size());
        for (var t : list) {
            assertNull(t.tokenHash, "list() 脱敏视图不能包含 tokenHash");
            assertNotNull(t.tokenPrefix);
            assertTrue(t.tokenPrefix.startsWith("rescue-ext-"));
        }

        assertEquals(2, store.revokeAll());
        assertEquals(0, store.revokeAll(), "已经吊销的 token 不应重复计数");
        assertNull(store.authenticate(a.plainToken()));
        assertEquals(2, store.list().size(), "吊销只改标记，不删除记录");
    }

    @Test
    void unknownTierRejectedAndDefaultsWorkspaceAndRoots(@TempDir Path dir) {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        for (String bad : new String[]{null, "", "admin", "READONLY", "yolo", "read_only"}) {
            assertThrows(IllegalArgumentException.class, () ->
                    store.issue("x", bad, null, null, null, null, null, null, null));
        }
        var custom = store.issue("custom", "propose", "/tmp/ws-custom", List.of(), 7, 3, 11, 120, true);
        assertEquals("propose", custom.token().tier);
        assertEquals("/tmp/ws-custom", custom.token().workspace);
        assertEquals(List.of("/tmp/ws-custom"), custom.token().workspaceRoots);
        assertEquals(7, custom.token().rateLimitPerMin);
        assertEquals(3, custom.token().maxConcurrent);
        assertEquals(11, custom.token().maxToolCalls);
        assertEquals(120, custom.token().maxWallSeconds);
        assertTrue(custom.token().allowThinking);
    }

    @Test
    void corruptOrMissingFileTreatedAsEmptyAndAtomicWriteSetsPermissions(@TempDir Path dir) throws Exception {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        Path file = dir.resolve("rescue/external-tokens.json");
        assertNull(store.authenticate("rescue-ext-ext-abcdef." + "a".repeat(43)));
        assertTrue(store.list().isEmpty());

        store.issue("keep", "readonly", null, null, null, null, null, null, null);
        Files.writeString(file, "{ broken json !!!");
        assertTrue(store.list().isEmpty(), "损坏 JSON 应按无 token 处理");

        var reissued = store.issue("fresh", "execute", null, null, null, null, null, null, null);
        assertEquals(1, store.list().size());
        assertNotNull(store.authenticate(reissued.plainToken()));

        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 平台忽略权限检查
        }

        // 验证 version 字段合法 JSON
        var obj = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertEquals(1, obj.get("version").getAsInt());
    }

    @Test
    void rateLimitPerNaturalMinuteWindow(@TempDir Path dir) {
        MutableClock clock = new MutableClock();
        ExternalTokenStore store = new ExternalTokenStore(dir, clock);
        var issued = store.issue("rl", "readonly", null, null, 3, null, null, null, null);
        String id = issued.token().id;

        assertTrue(store.tryAcquireRateSlot(id));
        assertTrue(store.tryAcquireRateSlot(id));
        assertTrue(store.tryAcquireRateSlot(id));
        assertFalse(store.tryAcquireRateSlot(id), "同一自然分钟内第 4 次应被拒绝");

        // 仍在同一分钟内（+59s）：仍拒绝
        clock.millis.addAndGet(59_000);
        assertFalse(store.tryAcquireRateSlot(id));

        // 跨过自然分钟边界后重置
        clock.millis.set(Instant.parse("2026-12-31T08:01:00Z").toEpochMilli());
        assertTrue(store.tryAcquireRateSlot(id));
        assertFalse(store.tryAcquireRateSlot("ext-nonexistent"));

        store.revoke(id);
        assertFalse(store.tryAcquireRateSlot(id), "已吊销 token 不应再获得限流配额");
    }

    @Test
    void concurrencyLimitAndReleaseNeverNegative(@TempDir Path dir) {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        var issued = store.issue("cc", "execute", null, null, null, 2, null, null, null);
        String id = issued.token().id;

        assertFalse(store.tryAcquireConcurrency("ext-unknown"));
        assertTrue(store.tryAcquireConcurrency(id));
        assertTrue(store.tryAcquireConcurrency(id));
        assertFalse(store.tryAcquireConcurrency(id), "超过 maxConcurrent 应拒绝");

        store.releaseConcurrency(id);
        assertTrue(store.tryAcquireConcurrency(id));
        store.releaseConcurrency(id);
        store.releaseConcurrency(id);

        // 多释放不得让计数变负，否则下一次 acquire 会超额放行
        for (int i = 0; i < 5; i++) store.releaseConcurrency(id);
        assertTrue(store.tryAcquireConcurrency(id));
        assertTrue(store.tryAcquireConcurrency(id));
        assertFalse(store.tryAcquireConcurrency(id));
        store.releaseConcurrency(id);
        store.releaseConcurrency(id);
    }

    @Test
    void concurrentAuthenticateIssueRevokeAreThreadSafe(@TempDir Path dir) throws Exception {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    var issued = store.issue("t" + idx, "readonly", null, null, null, null, null, null, null);
                    assertNotNull(store.authenticate(issued.plainToken()));
                    return issued.token().id;
                }));
            }
            start.countDown();
            Set<String> ids = new java.util.HashSet<>();
            for (Future<String> f : futures) ids.add(f.get(10, TimeUnit.SECONDS));
            assertEquals(16, ids.size(), "并发签发不得产生重复 id");
            assertEquals(16, store.list().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void diagnoseTierAcceptedAndRoundTrips(@TempDir Path dir) {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        assertEquals("diagnose", ExternalTokenStore.TIER_DIAGNOSE);
        assertEquals(ExternalTokenStore.Tier.DIAGNOSE, ExternalTokenStore.Tier.fromWire("diagnose"));
        assertEquals("diagnose", ExternalTokenStore.Tier.fromWire("diagnose").wire());
        assertEquals(ExternalTokenStore.Tier.DIAGNOSE, ExternalTokenStore.Tier.DIAGNOSE);

        var issued = store.issue("diag", "diagnose", null, null, null, null, null, null, null);
        assertEquals("diagnose", issued.token().tier);
        assertNotNull(store.authenticate(issued.plainToken()));
        assertEquals("diagnose", store.authenticate(issued.plainToken()).tier);
    }

    @Test
    void verifyUsesTheSameCredentialChecksWithoutRecordingUse(@TempDir Path dir) {
        ExternalTokenStore store = new ExternalTokenStore(dir);
        var issued = store.issue("gate", "diagnose", null, null, null, null, null, null, null);
        String good = issued.plainToken();

        assertTrue(store.verify(good));
        assertNull(store.list().get(0).lastUsedAt, "verify 不能更新 lastUsedAt 或写盘");
        assertFalse(store.verify(good + "x"));
        assertFalse(store.verify("rescue-ext-ext-999999." + "a".repeat(43)));
        assertFalse(store.verify(null));

        store.revoke(issued.token().id);
        assertFalse(store.verify(good), "吊销后立即失效");
    }

    private static String sha256Hex(String s) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
