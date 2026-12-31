/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue.ext;

import org.jackhuang.hmcl.web.developer.DeveloperElevation;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 外部回环调用 token 的签发与保存。
 *
 * <p>这些票不是持久 API key，而是从当前人类提权窗口里**临时借出**的授权，
 * 与原面板 agent 票同一生命周期：只在内存、面板重启/容器重建即失效，签发和
 * 每次使用都要求有人保持提权；票的到期时间被人类提权窗口截断，最长 3 小时，
 * 不滑动，不因后来重新提权而复活。</p>
 *
 * <p>安全上仍然只保存 {@code sha256:<hex>} 摘要和用于 UI 辨认的前缀，认证用
 * 定长比较。限流窗口与并发计数仅保存在内存。</p>
 */
public class ExternalTokenStore {

    public static final String TIER_DIAGNOSE = "diagnose";
    public static final String TIER_READONLY = "readonly";
    public static final String TIER_EXECUTE = "execute";
    public static final String TIER_PROPOSE = "propose";

    public static final int DEFAULT_RATE_LIMIT_PER_MIN = 20;
    public static final int DEFAULT_MAX_CONCURRENT = 2;
    public static final int DEFAULT_MAX_TOOL_CALLS = 25;
    public static final int DEFAULT_MAX_WALL_SECONDS = 300;
    public static final boolean DEFAULT_ALLOW_THINKING = false;

    /** 原 agent 票的最大寿命；外部票不得超过它，且会被人类提权窗口进一步截断。 */
    public static final Duration MAX_TTL = DeveloperElevation.EXTENDED_TTL;

    private static final String TOKEN_PREFIX = "rescue-ext-";
    private static final String HASH_PREFIX = "sha256:";
    private static final int ID_RANDOM_LENGTH = 6;
    private static final int SECRET_BYTES = 32;
    private static final String ID_ALPHABET = "0123456789abcdef";
    private static final Pattern ID_PATTERN = Pattern.compile("^ext-[A-Za-z0-9]{1,32}$");
    private static final Pattern HASH_PATTERN = Pattern.compile("^sha256:[0-9a-f]{64}$");

    private final Path defaultWorkspaceRoot;
    private final DeveloperElevation elevation;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    /** id -> token. 全部在内存；没有任何磁盘 fallback。 */
    private final Map<String, ExternalToken> tokens = new LinkedHashMap<>();
    /** 内存限流状态：id -> {epochMinute, count}。 */
    private final Map<String, long[]> rateWindows = new HashMap<>();
    /** 内存并发计数：id -> 当前持有数。 */
    private final Map<String, Integer> concurrentCounts = new HashMap<>();

    public ExternalTokenStore(Path dataDir, DeveloperElevation elevation) {
        this(dataDir, elevation, Clock.systemUTC());
    }

    public ExternalTokenStore(Path dataDir, DeveloperElevation elevation, Clock clock) {
        this.defaultWorkspaceRoot = dataDir.toAbsolutePath().normalize()
                .resolve("rescue").resolve("ext-ws");
        this.elevation = Objects.requireNonNull(elevation, "elevation");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 档位枚举；JSON 中序列化为小写字符串。 */
    public enum Tier {
        READONLY(TIER_READONLY),
        EXECUTE(TIER_EXECUTE),
        PROPOSE(TIER_PROPOSE),
        DIAGNOSE(TIER_DIAGNOSE);

        private final String wire;

        Tier(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        @Override
        public String toString() {
            return wire;
        }

        public static Tier fromWire(String value) {
            if (value != null) {
                for (Tier t : values()) {
                    if (t.wire.equals(value)) return t;
                }
            }
            throw new IllegalArgumentException("未知的外部 token 档位: " + value);
        }

        /// The tier whose permission semantics apply. `propose` is a legacy
        /// wire value for the session-approval path (`execute`): no persisted
        /// legacy token from before the in-memory migration can exist, but the
        /// wire alias remains harmless for callers that still send it.
        public Tier effective() {
            return this == PROPOSE ? EXECUTE : this;
        }
    }

    /**
     * 认证返回与 UI 展示对象。字段保持 public 供 Gson 直接映射。
     * 注意 {@code tier} 用字符串保存小写 wire 值，避免 Gson 枚举反序列化绕过校验。
     */
    public static class ExternalToken {
        public String id;
        public String label;
        public String tokenHash;
        public String tokenPrefix;
        public String tier;
        public String workspace;
        public List<String> workspaceRoots = new ArrayList<>();
        public int rateLimitPerMin;
        public int maxConcurrent;
        public int maxToolCalls;
        public int maxWallSeconds;
        public boolean allowThinking;
        public String createdAt;
        public String lastUsedAt;
        /** ISO-8601 instant; capped by the human elevation window at mint. */
        public String expiresAt;
        /** Human elevation window epoch this ticket was borrowed from. */
        public long humanGeneration;
        public boolean revoked;

        public ExternalToken copy() {
            ExternalToken c = new ExternalToken();
            c.id = id;
            c.label = label;
            c.tokenHash = tokenHash;
            c.tokenPrefix = tokenPrefix;
            c.tier = tier;
            c.workspace = workspace;
            c.workspaceRoots = workspaceRoots == null ? new ArrayList<>() : new ArrayList<>(workspaceRoots);
            c.rateLimitPerMin = rateLimitPerMin;
            c.maxConcurrent = maxConcurrent;
            c.maxToolCalls = maxToolCalls;
            c.maxWallSeconds = maxWallSeconds;
            c.allowThinking = allowThinking;
            c.createdAt = createdAt;
            c.lastUsedAt = lastUsedAt;
            c.expiresAt = expiresAt;
            c.humanGeneration = humanGeneration;
            c.revoked = revoked;
            return c;
        }

        /** 脱敏视图：清除 tokenHash，保留 tokenPrefix 供 UI 展示。 */
        public ExternalToken toRedactedView() {
            ExternalToken c = copy();
            c.tokenHash = null;
            return c;
        }
    }

    /** 签发结果：plainToken 仅此一次可见，store 不留存。 */
    public record IssuedToken(ExternalToken token, String plainToken) {
        public ExternalToken getToken() {
            return token;
        }

        public String getPlainToken() {
            return plainToken;
        }

        public String plaintext() {
            return plainToken;
        }
    }

    public synchronized IssuedToken issue(String label, String tier, String workspace,
                                         List<String> workspaceRoots, Integer rateLimitPerMin,
                                         Integer maxConcurrent, Integer maxToolCalls,
                                         Integer maxWallSeconds, Boolean allowThinking) {
        return issue(label, tier, workspace, workspaceRoots, rateLimitPerMin, maxConcurrent,
                maxToolCalls, maxWallSeconds, allowThinking, null);
    }

    /**
     * Issues a ticket from the current human elevation window. The ticket is
     * memory-only, expires at the earlier of its requested TTL (clamped to
     * [MAX_TTL]) and the current human elevation deadline, and is stamped with
     * the human-window generation so a later elevation cannot revive it.
     */
    public synchronized IssuedToken issue(String label, String tier, String workspace,
                                         List<String> workspaceRoots, Integer rateLimitPerMin,
                                         Integer maxConcurrent, Integer maxToolCalls,
                                         Integer maxWallSeconds, Boolean allowThinking,
                                         @Nullable Duration ttl) {
        Tier checkedTier = Tier.fromWire(tier);
        if (rateLimitPerMin != null && rateLimitPerMin <= 0) {
            throw new IllegalArgumentException("rateLimitPerMin 必须为正数");
        }
        if (maxConcurrent != null && maxConcurrent <= 0) {
            throw new IllegalArgumentException("maxConcurrent 必须为正数");
        }
        if (maxToolCalls != null && maxToolCalls < 0) {
            throw new IllegalArgumentException("maxToolCalls 不能为负");
        }
        if (maxWallSeconds != null && maxWallSeconds <= 0) {
            throw new IllegalArgumentException("maxWallSeconds 必须为正数");
        }

        Instant now = clock.instant();
        Instant humanExpiry = elevation.latestHumanExpiry();
        if (humanExpiry == null) {
            throw new IllegalStateException(
                    "developer_elevation_required: 外部票只在有人提权的窗口内签发；请先用开发者密码提权");
        }
        Duration life = ttl == null || ttl.isNegative() || ttl.isZero() ? MAX_TTL : ttl;
        if (life.compareTo(MAX_TTL) > 0) life = MAX_TTL;
        Instant expiry = now.plus(life);
        if (expiry.isAfter(humanExpiry)) expiry = humanExpiry;
        if (!expiry.isAfter(now)) {
            throw new IllegalStateException(
                    "developer_elevation_required: 提权窗口即将结束，无法签发外部票");
        }

        pruneInactive(now);
        String id = generateUniqueId();
        byte[] secretBytes = new byte[SECRET_BYTES];
        random.nextBytes(secretBytes);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes);
        String plainToken = TOKEN_PREFIX + id + "." + secret;

        String ws = (workspace == null || workspace.isBlank())
                ? defaultWorkspaceRoot.resolve(id).toString()
                : workspace;
        List<String> roots = new ArrayList<>();
        if (workspaceRoots != null) {
            for (String r : workspaceRoots) {
                if (r != null && !r.isBlank()) roots.add(r);
            }
        }
        if (roots.isEmpty()) {
            roots.add(ws);
        }

        ExternalToken t = new ExternalToken();
        t.id = id;
        t.label = label == null ? "" : label;
        t.tokenHash = hashSecret(secret);
        t.tokenPrefix = TOKEN_PREFIX + id + "." + secret.substring(0, 4);
        t.tier = checkedTier.wire();
        t.workspace = ws;
        t.workspaceRoots = roots;
        t.rateLimitPerMin = rateLimitPerMin == null ? DEFAULT_RATE_LIMIT_PER_MIN : rateLimitPerMin;
        t.maxConcurrent = maxConcurrent == null ? DEFAULT_MAX_CONCURRENT : maxConcurrent;
        t.maxToolCalls = maxToolCalls == null ? DEFAULT_MAX_TOOL_CALLS : maxToolCalls;
        t.maxWallSeconds = maxWallSeconds == null ? DEFAULT_MAX_WALL_SECONDS : maxWallSeconds;
        t.allowThinking = allowThinking != null && allowThinking;
        t.createdAt = now.truncatedTo(ChronoUnit.SECONDS).toString();
        t.lastUsedAt = null;
        t.expiresAt = expiry.truncatedTo(ChronoUnit.SECONDS).toString();
        t.humanGeneration = elevation.humanGeneration();
        t.revoked = false;
        tokens.put(id, t);
        return new IssuedToken(t.copy(), plainToken);
    }

    /** 简化重载：全部使用默认限额。 */
    public synchronized IssuedToken issue(String label, Tier tier, String workspace,
                                         List<String> workspaceRoots, int rateLimitPerMin,
                                         int maxConcurrent, int maxToolCalls,
                                         int maxWallSeconds, boolean allowThinking) {
        return issue(label, tier.wire(), workspace, workspaceRoots, rateLimitPerMin,
                maxConcurrent, maxToolCalls, maxWallSeconds, allowThinking, null);
    }

    /**
     * 校验明文 token，成功时记录使用时间。只在内存更新，不再写盘。
     * 人类提权窗口结束时票立即不可用。
     */
    public synchronized ExternalToken authenticate(String rawToken) {
        try {
            Instant now = clock.instant();
            pruneInactive(now);
            ExternalToken t = match(rawToken, now);
            if (t == null) return null;
            t.lastUsedAt = now.truncatedTo(ChronoUnit.SECONDS).toString();
            return t.copy();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 只校验明文 token 是否有效，不更新 {@code lastUsedAt}。
     *
     * <p>认证网关（{@code AuthFilter}）用它判断请求是否携带合法的外部机器凭证，
     * 从而在开发者守卫之前给请求打上机器凭证标记；真正执行时 servlet 仍会调用
     * {@link #authenticate} 记录使用并落实档位、限速与并发策略。
     */
    public synchronized boolean verify(String rawToken) {
        try {
            Instant now = clock.instant();
            pruneInactive(now);
            return match(rawToken, now) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private ExternalToken match(String rawToken, Instant now) {
        if (rawToken == null || !rawToken.startsWith(TOKEN_PREFIX)) return null;
        String rest = rawToken.substring(TOKEN_PREFIX.length());
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot != rest.lastIndexOf('.')) return null;
        String id = rest.substring(0, dot);
        String secret = rest.substring(dot + 1);
        if (!ID_PATTERN.matcher(id).matches() || secret.length() < 16
                || !HASH_PATTERN.matcher(hashSecret(secret)).matches()) {
            return null;
        }
        ExternalToken t = tokens.get(id);
        if (t == null || !isActive(t, now)) return null;
        String hash = hashSecret(secret);
        return MessageDigest.isEqual(
                t.tokenHash.getBytes(StandardCharsets.US_ASCII),
                hash.getBytes(StandardCharsets.US_ASCII)) ? t : null;
    }

    /** Whether a token is still usable: live, inside the same human window, and not revoked. */
    private boolean isActive(ExternalToken t, Instant now) {
        if (t == null || t.revoked || t.expiresAt == null) return false;
        if (t.humanGeneration != elevation.humanGeneration()) return false;
        if (elevation.latestHumanExpiry() == null) return false;
        try {
            return Instant.parse(t.expiresAt).isAfter(now);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void pruneInactive(Instant now) {
        tokens.values().removeIf(t -> !isActive(t, now));
    }

    public synchronized boolean revoke(String id) {
        if (id == null) return false;
        pruneInactive(clock.instant());
        ExternalToken t = tokens.get(id);
        if (t == null) return false;
        t.revoked = true;
        return true;
    }

    public synchronized int revokeAll() {
        pruneInactive(clock.instant());
        int count = 0;
        for (ExternalToken t : tokens.values()) {
            if (!t.revoked) {
                t.revoked = true;
                count++;
            }
        }
        return count;
    }

    /**
     * Active tickets only. The admin UI must not show tickets that have already
     * died with their human elevation window or TTL.
     */
    public synchronized List<ExternalToken> list() {
        pruneInactive(clock.instant());
        List<ExternalToken> out = new ArrayList<>();
        for (ExternalToken t : tokens.values()) {
            out.add(t.toRedactedView());
        }
        return out;
    }

    /** 供调度器检查一张票是否仍能从当前人类窗口借出权限。 */
    public synchronized boolean isTokenActive(String id) {
        if (id == null) return false;
        Instant now = clock.instant();
        pruneInactive(now);
        return isActive(tokens.get(id), now);
    }

    /** 按自然分钟（epoch minute）窗口限流；token 不存在、过期或已吊销时返回 false。 */
    public synchronized boolean tryAcquireRateSlot(String id) {
        Instant now = clock.instant();
        pruneInactive(now);
        ExternalToken t = tokens.get(id);
        if (t == null || !isActive(t, now) || t.rateLimitPerMin <= 0) return false;
        long window = now.toEpochMilli() / 60_000L;
        long[] state = rateWindows.computeIfAbsent(id, k -> new long[]{window, 0});
        if (state[0] != window) {
            state[0] = window;
            state[1] = 0;
        }
        if (state[1] >= t.rateLimitPerMin) return false;
        state[1]++;
        return true;
    }

    /** 并发配额钩子；token 不存在、过期或已吊销时返回 false。 */
    public synchronized boolean tryAcquireConcurrency(String id) {
        Instant now = clock.instant();
        pruneInactive(now);
        ExternalToken t = tokens.get(id);
        if (t == null || !isActive(t, now) || t.maxConcurrent <= 0) return false;
        int current = concurrentCounts.getOrDefault(id, 0);
        if (current >= t.maxConcurrent) return false;
        concurrentCounts.put(id, current + 1);
        return true;
    }

    public synchronized void releaseConcurrency(String id) {
        if (id == null) return;
        Integer current = concurrentCounts.get(id);
        if (current == null || current <= 1) {
            concurrentCounts.remove(id);
        } else {
            concurrentCounts.put(id, current - 1);
        }
    }

    private String generateUniqueId() {
        for (int attempt = 0; attempt < 1000; attempt++) {
            StringBuilder sb = new StringBuilder("ext-");
            for (int i = 0; i < ID_RANDOM_LENGTH; i++) {
                sb.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
            }
            String candidate = sb.toString();
            if (!tokens.containsKey(candidate)) return candidate;
        }
        throw new IllegalStateException("无法生成唯一 token id");
    }

    private static String hashSecret(String secret) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(secret.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(HASH_PREFIX.length() + digest.length * 2);
            sb.append(HASH_PREFIX);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }
}
