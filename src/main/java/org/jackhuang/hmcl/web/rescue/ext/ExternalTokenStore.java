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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 外部回环调用 token 的签发与存储。
 *
 * <p>安全设计说明：
 * <ul>
 *   <li>明文 token 仅在 {@link #issue} 返回值中出现一次；磁盘与内存持久模型只保存
 *       {@code sha256:<hex>} 摘要与用于 UI 辨认的 4 位前缀，绝不提供从摘要还原明文的途径。</li>
 *   <li>认证时先按 token 内嵌的 id 定位记录，再用定长比较（{@link MessageDigest#isEqual}）
 *       比对哈希，避免逐字符提前返回造成的时序侧信道。</li>
 *   <li>文件写入采用同目录 {@code .tmp} + rename 原子替换，避免进程中途退出留下半截 JSON；
 *       落盘前后尽量设置 POSIX 0600，防止同机其他用户读取哈希文件做离线爆破/伪造。</li>
 *   <li>所有公有方法 synchronized：读操作每次以文件为准，保证多实例/外部修改下的一致性与简单可推理的并发语义；
 *       限流窗口与并发计数属于易失运行时状态，仅保存在内存，不写入 token 文件。</li>
 * </ul>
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

    private static final String TOKEN_PREFIX = "rescue-ext-";
    private static final String HASH_PREFIX = "sha256:";
    private static final String FILE_NAME = "external-tokens.json";
    private static final int ID_RANDOM_LENGTH = 6;
    private static final int SECRET_BYTES = 32;
    private static final String ID_ALPHABET = "0123456789abcdef";
    private static final Pattern ID_PATTERN = Pattern.compile("^ext-[A-Za-z0-9]{1,32}$");
    private static final Pattern HASH_PATTERN = Pattern.compile("^sha256:[0-9a-f]{64}$");

    private final Path storeFile;
    private final Path defaultWorkspaceRoot;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    /** 内存限流状态：id -> {epochMinute, count}，由 this 监视器保护。 */
    private final Map<String, long[]> rateWindows = new HashMap<>();
    /** 内存并发计数：id -> 当前持有数，由 this 监视器保护。 */
    private final Map<String, Integer> concurrentCounts = new HashMap<>();

    public ExternalTokenStore(Path dataDir) {
        this(dataDir, Clock.systemUTC());
    }

    public ExternalTokenStore(Path dataDir, Clock clock) {
        this.storeFile = dataDir.toAbsolutePath().normalize().resolve("rescue").resolve(FILE_NAME);
        this.defaultWorkspaceRoot = this.storeFile.getParent().resolve("ext-ws");
        this.clock = clock;
    }

    public Path storeFile() {
        return storeFile;
    }

    /** 档位枚举；JSON 中序列化为小写字符串。 */
    public enum Tier {
        @SerializedName("readonly")
        READONLY(TIER_READONLY),
        @SerializedName("execute")
        EXECUTE(TIER_EXECUTE),
        @SerializedName("propose")
        PROPOSE(TIER_PROPOSE),
        @SerializedName("diagnose")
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
        /// wire value for the session-approval path (`execute`): the old
        /// whole-prompt proposal stage was removed, and existing tokens keep
        /// working without being reissued. New UI no longer offers `propose`.
        public Tier effective() {
            return this == PROPOSE ? EXECUTE : this;
        }
    }

    /**
     * 持久化模型与认证返回对象。字段保持 public 供 Gson 直接映射，与项目其他配置/存储类风格一致。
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

    /** 签发结果：plainToken 仅此一次可见，调用方必须自行妥善转交，store 不留存。 */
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

    private static class StoreDocument {
        public int version = 1;
        public List<ExternalToken> tokens = new ArrayList<>();
    }

    public synchronized IssuedToken issue(String label, String tier, String workspace,
                                         List<String> workspaceRoots, Integer rateLimitPerMin,
                                         Integer maxConcurrent, Integer maxToolCalls,
                                         Integer maxWallSeconds, Boolean allowThinking) {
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

        StoreDocument doc = load();
        String id = generateUniqueId(doc);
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
        t.createdAt = Instant.now(clock).truncatedTo(ChronoUnit.SECONDS).toString();
        t.lastUsedAt = null;
        t.revoked = false;

        doc.tokens.add(t);
        save(doc);
        return new IssuedToken(t.copy(), plainToken);
    }

    /** 简化重载：全部使用默认限额。 */
    public synchronized IssuedToken issue(String label, Tier tier, String workspace,
                                         List<String> workspaceRoots, int rateLimitPerMin,
                                         int maxConcurrent, int maxToolCalls,
                                         int maxWallSeconds, boolean allowThinking) {
        return issue(label, tier.wire(), workspace, workspaceRoots, rateLimitPerMin,
                maxConcurrent, maxToolCalls, maxWallSeconds, allowThinking);
    }

    /**
     * 校验明文 token。任何格式非法、未知 id、哈希不符或已吊销的情况均返回 null，不抛异常。
     * 校验成功会更新 lastUsedAt（同步落盘）。
     */
    public synchronized ExternalToken authenticate(String rawToken) {
        try {
            StoreDocument doc = load();
            ExternalToken t = match(doc, rawToken);
            if (t == null) return null;
            t.lastUsedAt = Instant.now(clock).truncatedTo(ChronoUnit.SECONDS).toString();
            save(doc);
            return t.copy();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 只校验明文 token 是否有效，不更新 {@code lastUsedAt}、不写盘。
     *
     * <p>认证网关（{@code AuthFilter}）用它判断请求是否携带合法的外部机器凭证，
     * 从而在开发者守卫之前给请求打上机器凭证标记；真正执行时 servlet 仍会调用
     * {@link #authenticate} 记录使用并落实档位、限速与并发策略。
     */
    public synchronized boolean verify(String rawToken) {
        try {
            return match(load(), rawToken) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static ExternalToken match(StoreDocument doc, String rawToken) {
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
        for (ExternalToken t : doc.tokens) {
            if (!t.id.equals(id) || t.revoked || t.tokenHash == null) continue;
            boolean ok = MessageDigest.isEqual(
                    t.tokenHash.getBytes(StandardCharsets.US_ASCII),
                    hashSecret(secret).getBytes(StandardCharsets.US_ASCII));
            if (ok) return t;
        }
        return null;
    }

    public synchronized boolean revoke(String id) {
        if (id == null) return false;
        StoreDocument doc = load();
        for (ExternalToken t : doc.tokens) {
            if (id.equals(t.id)) {
                if (!t.revoked) {
                    t.revoked = true;
                    save(doc);
                }
                return true;
            }
        }
        return false;
    }

    public synchronized int revokeAll() {
        StoreDocument doc = load();
        int count = 0;
        for (ExternalToken t : doc.tokens) {
            if (!t.revoked) {
                t.revoked = true;
                count++;
            }
        }
        if (count > 0) save(doc);
        return count;
    }

    /** 返回脱敏列表（tokenHash 为 null），不暴露内部可变引用。 */
    public synchronized List<ExternalToken> list() {
        List<ExternalToken> out = new ArrayList<>();
        for (ExternalToken t : load().tokens) {
            out.add(t.toRedactedView());
        }
        return out;
    }

    /** 按自然分钟（epoch minute）窗口限流；token 不存在或已吊销时返回 false。 */
    public synchronized boolean tryAcquireRateSlot(String id) {
        ExternalToken t = findById(id);
        if (t == null || t.revoked || t.rateLimitPerMin <= 0) return false;
        long window = clock.millis() / 60_000L;
        long[] state = rateWindows.computeIfAbsent(id, k -> new long[]{window, 0});
        if (state[0] != window) {
            state[0] = window;
            state[1] = 0;
        }
        if (state[1] >= t.rateLimitPerMin) return false;
        state[1]++;
        return true;
    }

    /** 并发配额钩子；token 不存在或已吊销时返回 false。 */
    public synchronized boolean tryAcquireConcurrency(String id) {
        ExternalToken t = findById(id);
        if (t == null || t.revoked || t.maxConcurrent <= 0) return false;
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

    private ExternalToken findById(String id) {
        if (id == null) return null;
        for (ExternalToken t : load().tokens) {
            if (id.equals(t.id)) return t.copy();
        }
        return null;
    }

    private String generateUniqueId(StoreDocument doc) {
        Set<String> existing = new java.util.HashSet<>();
        for (ExternalToken t : doc.tokens) existing.add(t.id);
        for (int attempt = 0; attempt < 1000; attempt++) {
            StringBuilder sb = new StringBuilder("ext-");
            for (int i = 0; i < ID_RANDOM_LENGTH; i++) {
                sb.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
            }
            if (!existing.contains(sb.toString())) return sb.toString();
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

    private StoreDocument load() {
        StoreDocument empty = new StoreDocument();
        if (!Files.isRegularFile(storeFile)) return empty;
        try {
            String content = Files.readString(storeFile, StandardCharsets.UTF_8);
            var root = JsonParser.parseString(content);
            if (!root.isJsonObject()) return empty;
            var obj = root.getAsJsonObject();
            if (!obj.has("tokens") || !obj.get("tokens").isJsonArray()) return empty;
            StoreDocument doc = gson.fromJson(obj, StoreDocument.class);
            if (doc == null || doc.tokens == null) return empty;
            // 过滤结构损坏的条目，避免脏数据影响其他合法 token
            doc.tokens.removeIf(t -> t == null || t.id == null || t.tokenHash == null);
            return doc;
        } catch (Exception e) {
            // 解析失败或读取失败一律按“无 token”处理，绝不因此放行或抛到调用方
            return empty;
        }
    }

    private void save(StoreDocument doc) {
        doc.version = 1;
        try {
            Path dir = storeFile.getParent();
            Files.createDirectories(dir);
            applyOwnerOnlyPermissions(dir, true);
            Path tmp = dir.resolve(FILE_NAME + ".tmp");
            Files.writeString(tmp, gson.toJson(doc), StandardCharsets.UTF_8);
            applyOwnerOnlyPermissions(tmp, false);
            try {
                Files.move(tmp, storeFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, storeFile, StandardCopyOption.REPLACE_EXISTING);
            }
            applyOwnerOnlyPermissions(storeFile, false);
        } catch (IOException e) {
            throw new IllegalStateException("写入外部 token 存储失败: " + storeFile, e);
        }
    }

    /** 尽力设置 POSIX 0600（目录 0700）；非 POSIX 文件系统不支持时静默忽略。 */
    private static void applyOwnerOnlyPermissions(Path path, boolean directory) {
        try {
            Set<PosixFilePermission> perms = directory
                    ? Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                    : Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 或 FAT 等不支持 POSIX 权限位时不报错
        }
    }
}
