package org.jackhuang.hmcl.web.rescue.ext;

import org.jackhuang.hmcl.web.developer.DeveloperElevation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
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

    /** A human at the keyboard is the lender; the store never lends without one. */
    private static final class Fixture {
        final DeveloperElevation elevation = new DeveloperElevation();
        final String humanKey = DeveloperElevation.key("human-test", null);
        final ExternalTokenStore store;

        Fixture(Path dir) {
            this(dir, Clock.systemUTC());
        }

        Fixture(Path dir, Clock clock) {
            elevation.elevate(humanKey);
            store = new ExternalTokenStore(dir, elevation, clock);
        }

        ExternalTokenStore.IssuedToken issue() {
            return store.issue("test", "readonly", null, null, null, null, null, null, null);
        }

        void leave() {
            elevation.clear(humanKey);
        }
    }

    @Test
    void issueRequiresAHumanWindowAndDoesNotWriteAFile(@TempDir Path dir) throws Exception {
        DeveloperElevation elevation = new DeveloperElevation();
        ExternalTokenStore store = new ExternalTokenStore(dir, elevation);

        assertThrows(IllegalStateException.class, () ->
                store.issue("nobody", "diagnose", null, null, null, null, null, null, null));

        elevation.elevate(DeveloperElevation.key("human", null));
        ExternalTokenStore.IssuedToken issued = store.issue("human", "diagnose",
                null, null, null, null, null, null, null);
        assertNotNull(issued.plainToken());
        assertFalse(Files.exists(dir.resolve("rescue/external-tokens.json")),
                "外部票是内存授权，不能落盘");
    }

    @Test
    void issueReturnsPlaintextOnceAndKeepsOnlyAHashedView(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        ExternalTokenStore.IssuedToken issued = f.issue();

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
        assertNotNull(token.expiresAt);
        assertFalse(token.revoked);

        assertTrue(Instant.parse(token.expiresAt).isBefore(f.elevation.latestHumanExpiry())
                || Instant.parse(token.expiresAt).equals(f.elevation.latestHumanExpiry()),
                "票不能比借出它的人类窗口活得更久");
        assertNull(f.store.list().get(0).tokenHash, "列表必须是脱敏视图");
    }

    @Test
    void endingTheHumanWindowOrStartingANewOneKillsOldTicketsForGood(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        ExternalTokenStore.IssuedToken issued = f.issue();
        assertNotNull(f.store.authenticate(issued.plainToken()));

        f.leave();
        assertNull(f.store.authenticate(issued.plainToken()), "人不在场，票立即失效");
        assertTrue(f.store.list().isEmpty());

        f.elevation.elevate(f.humanKey);
        assertNull(f.store.authenticate(issued.plainToken()),
                "后来重新提权不能复活旧窗口签出的票");
    }

    @Test
    void ttlExpiresIndependentlyButNeverBeyondTheHumanWindow(@TempDir Path dir) {
        MutableClock clock = new MutableClock();
        Fixture f = new Fixture(dir, clock);
        ExternalTokenStore.IssuedToken issued = f.store.issue("short", "diagnose",
                null, null, null, null, null, null, null, Duration.ofMinutes(1));
        assertNotNull(issued.token().expiresAt);
        assertNotNull(f.store.authenticate(issued.plainToken()));

        clock.millis.addAndGet(2 * 60_000L);
        assertNull(f.store.authenticate(issued.plainToken()), "TTL 到期后立即失效");
    }

    @Test
    void authenticateRejectsWrongMalformedAndRevokedTokens(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        ExternalTokenStore.IssuedToken issued = f.store.issue("t", "execute",
                null, null, null, null, null, null, null);
        String good = issued.plainToken();
        String badSecret = good.substring(0, good.lastIndexOf('.') + 1) + "A".repeat(43);

        assertNotNull(f.store.authenticate(good));
        assertNull(f.store.authenticate(badSecret));
        assertNull(f.store.authenticate(good + "x"));
        assertNull(f.store.authenticate(null));
        assertNull(f.store.authenticate(""));
        assertNull(f.store.authenticate("random-garbage"));
        assertNull(f.store.authenticate("rescue-ext-.secretsecretsecret"));
        assertNull(f.store.authenticate("rescue-ext-ext-000000.nodot"));
        assertNull(f.store.authenticate("rescue-ext-ext-999999." + "a".repeat(43)));

        assertTrue(f.store.revoke(issued.token().id));
        assertFalse(f.store.revoke(issued.token().id), "已失效的票不再显示为可吊销");
        assertNull(f.store.authenticate(good), "吊销后必须立即失效");
    }

    @Test
    void listOnlyShowsLiveTicketsAndRevokeAllDropsThem(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        ExternalTokenStore.IssuedToken a = f.store.issue("a", "readonly",
                null, null, null, null, null, null, null);
        f.store.issue("b", "diagnose", null, null, null, null, null, null, null);

        assertEquals(2, f.store.list().size());
        assertEquals(2, f.store.revokeAll());
        assertEquals(0, f.store.revokeAll());
        assertNull(f.store.authenticate(a.plainToken()));
        assertTrue(f.store.list().isEmpty(), "死票不能显示为在用");
    }

    @Test
    void unknownTierRejectedAndDefaultsWorkspaceAndRoots(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        for (String bad : new String[]{null, "", "admin", "READONLY", "yolo", "read_only"}) {
            assertThrows(IllegalArgumentException.class, () ->
                    f.store.issue("x", bad, null, null, null, null, null, null, null));
        }
        var custom = f.store.issue("custom", "execute", "/tmp/ws-custom", List.of(),
                7, 3, 11, 120, true);
        assertEquals("execute", custom.token().tier);
        assertEquals("/tmp/ws-custom", custom.token().workspace);
        assertEquals(List.of("/tmp/ws-custom"), custom.token().workspaceRoots);
        assertEquals(7, custom.token().rateLimitPerMin);
        assertEquals(3, custom.token().maxConcurrent);
        assertEquals(11, custom.token().maxToolCalls);
        assertEquals(120, custom.token().maxWallSeconds);
        assertTrue(custom.token().allowThinking);
    }

    @Test
    void rateLimitPerNaturalMinuteWindow(@TempDir Path dir) {
        MutableClock clock = new MutableClock();
        Fixture f = new Fixture(dir, clock);
        var issued = f.store.issue("rl", "readonly", null, null, 3, null, null, null, null);
        String id = issued.token().id;

        assertTrue(f.store.tryAcquireRateSlot(id));
        assertTrue(f.store.tryAcquireRateSlot(id));
        assertTrue(f.store.tryAcquireRateSlot(id));
        assertFalse(f.store.tryAcquireRateSlot(id), "同一自然分钟内第 4 次应被拒绝");

        clock.millis.addAndGet(59_000);
        assertFalse(f.store.tryAcquireRateSlot(id));
        clock.millis.set(Instant.parse("2026-12-31T08:01:00Z").toEpochMilli());
        assertTrue(f.store.tryAcquireRateSlot(id));
        assertFalse(f.store.tryAcquireRateSlot("ext-nonexistent"));

        f.store.revoke(id);
        assertFalse(f.store.tryAcquireRateSlot(id), "已吊销 token 不应再获得限流配额");
    }

    @Test
    void concurrencyLimitAndReleaseNeverNegative(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        var issued = f.store.issue("cc", "execute", null, null, null, 2, null, null, null);
        String id = issued.token().id;

        assertFalse(f.store.tryAcquireConcurrency("ext-unknown"));
        assertTrue(f.store.tryAcquireConcurrency(id));
        assertTrue(f.store.tryAcquireConcurrency(id));
        assertFalse(f.store.tryAcquireConcurrency(id), "超过 maxConcurrent 应拒绝");

        f.store.releaseConcurrency(id);
        assertTrue(f.store.tryAcquireConcurrency(id));
        f.store.releaseConcurrency(id);
        f.store.releaseConcurrency(id);

        for (int i = 0; i < 5; i++) f.store.releaseConcurrency(id);
        assertTrue(f.store.tryAcquireConcurrency(id));
        assertTrue(f.store.tryAcquireConcurrency(id));
        assertFalse(f.store.tryAcquireConcurrency(id));
        f.store.releaseConcurrency(id);
        f.store.releaseConcurrency(id);
    }

    @Test
    void concurrentAuthenticateIssueRevokeAreThreadSafe(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    var issued = f.store.issue("t" + idx, "readonly", null, null, null, null, null, null, null);
                    assertNotNull(f.store.authenticate(issued.plainToken()));
                    return issued.token().id;
                }));
            }
            start.countDown();
            Set<String> ids = new java.util.HashSet<>();
            for (Future<String> f2 : futures) ids.add(f2.get(10, TimeUnit.SECONDS));
            assertEquals(16, ids.size(), "并发签发不得产生重复 id");
            assertEquals(16, f.store.list().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void diagnoseTierAcceptedAndRoundTrips(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        assertEquals("diagnose", ExternalTokenStore.TIER_DIAGNOSE);
        assertEquals(ExternalTokenStore.Tier.DIAGNOSE, ExternalTokenStore.Tier.fromWire("diagnose"));
        assertEquals("diagnose", ExternalTokenStore.Tier.fromWire("diagnose").wire());
        assertEquals(ExternalTokenStore.Tier.DIAGNOSE, ExternalTokenStore.Tier.DIAGNOSE);

        var issued = f.store.issue("diag", "diagnose", null, null, null, null, null, null, null);
        assertEquals("diagnose", issued.token().tier);
        assertNotNull(f.store.authenticate(issued.plainToken()));
        assertEquals("diagnose", f.store.authenticate(issued.plainToken()).tier);
    }

    @Test
    void verifyUsesTheSameCredentialChecksWithoutRecordingUse(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        var issued = f.store.issue("gate", "diagnose", null, null, null, null, null, null, null);
        String good = issued.plainToken();

        assertTrue(f.store.verify(good));
        assertNull(f.store.list().get(0).lastUsedAt, "verify 不能更新 lastUsedAt");
        assertFalse(f.store.verify(good + "x"));
        assertFalse(f.store.verify("rescue-ext-ext-999999." + "a".repeat(43)));
        assertFalse(f.store.verify(null));

        f.store.revoke(issued.token().id);
        assertFalse(f.store.verify(good), "吊销后立即失效");
    }

    @Test
    void aStalePersistedFileIsNeverLoaded(@TempDir Path dir) throws Exception {
        Path dir1 = dir.resolve("rescue");
        Files.createDirectories(dir1);
        Files.writeString(dir1.resolve("external-tokens.json"),
                "{\"version\":1,\"tokens\":[{\"id\":\"ext-abcdef\",\"tokenHash\":\"sha256:"
                        + "0".repeat(64) + "\"}]}");
        Fixture f = new Fixture(dir);
        assertTrue(f.store.list().isEmpty(), "内存票不能从旧落盘文件复活");
        assertFalse(f.store.verify("rescue-ext-ext-abcdef." + "a".repeat(43)));
    }

    private static String sha256Hex(String s) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
