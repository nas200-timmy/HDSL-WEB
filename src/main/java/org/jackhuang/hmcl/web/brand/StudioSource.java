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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.setting.SettingsManager;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

import org.jetbrains.annotations.Nullable;

/// The Studio brand's own glue (docs/studio.md §12): the embedded jar the panel
/// jar carries, the per-instance launch token, and the JVM to run the jar on.
public final class StudioSource {

    private StudioSource() {
    }

    /// The classpath path of the embedded Studio artifacts.
    public static final String JAR_RESOURCE = "/studio/studio.jar";
    public static final String VERSION_RESOURCE = "/studio/studio-version.txt";

    /// A hidden developer-only switch: re-extract the embedded jar before every
    /// launch, so a rebuilt panel jar is visible without touching the install
    /// state. It is deliberately an environment variable rather than a page
    /// checkbox: production installs are versioned and upgraded explicitly.
    public static final String DEV_RELOAD_ENV = "HDSL_STUDIO_DEV_RELOAD";

    /// Whether this process should refresh the installed Studio release from the
    /// panel jar before each launch. Developer-only, off by default.
    public static boolean devReload() {
        String value = System.getenv(DEV_RELOAD_ENV);
        return value != null && (value.equals("1") || value.equalsIgnoreCase("true"));
    }

    /// The version of the embedded Studio build, or `null` when this panel jar
    /// was built without it (`-PskipStudio` 或仓库不在旁边）.
    public static @Nullable String embeddedVersion() {
        EmbeddedOverride override = OVERRIDE;
        if (override != null) {
            return override.version();
        }
        try (InputStream in = StudioSource.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (in == null) {
                return null;
            }
            return normalizeVersion(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }

    /// The SHA-256 of the embedded jar, or `null` when there is no bundle.
    ///
    /// The hash is what binds an installed release to the panel build: a
    /// manifest either names this exact jar or it is stale, even when the
    /// version string did not change (a locally rebuilt panel jar). It is
    /// computed once per process; the resource lives inside the panel jar and
    /// cannot change under a running process.
    public static @Nullable String embeddedSha256() {
        EmbeddedOverride override = OVERRIDE;
        if (override != null) {
            return override.sha256();
        }
        String cached = CACHED_SHA256;
        if (cached != null) {
            return cached;
        }
        synchronized (StudioSource.class) {
            cached = CACHED_SHA256;
            if (cached != null) {
                return cached;
            }
            try (InputStream in = StudioSource.class.getResourceAsStream(JAR_RESOURCE)) {
                if (in == null) {
                    return null;
                }
                String hash = sha256(in);
                CACHED_SHA256 = hash;
                return hash;
            } catch (IOException e) {
                return null;
            }
        }
    }

    /// Opens the embedded jar for extraction. The caller owns the stream.
    ///
    /// @return the jar stream, or `null` when this panel carries no bundle
    public static @Nullable InputStream openEmbeddedJar() {
        EmbeddedOverride override = OVERRIDE;
        if (override != null) {
            return new ByteArrayInputStream(override.jar());
        }
        return StudioSource.class.getResourceAsStream(JAR_RESOURCE);
    }

    /// Whether a version was produced by the development builds before Studio
    /// became a versioned release. Those instances pin a string like
    /// `0.1.0-dev`; the panel migrates them to the embedded release and keeps
    /// their data directory untouched.
    public static boolean isLegacyVersion(@Nullable String version) {
        if (version == null) {
            return false;
        }
        String normalized = version.trim().toLowerCase(Locale.ROOT);
        return normalized.endsWith("-dev") || normalized.contains("-dev.") || normalized.contains("-dev+");
    }

    public static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    private static String sha256(InputStream in) throws IOException {
        MessageDigest digest = digest();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) {
            digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    /// The per-instance launch token, derived rather than stored (同
    /// OpenCodeSource.password 的思路）: the panel hands it to the process as
    /// `--launch-token` and injects it as `X-Studio-Token` on the proxy leg —
    /// both sides must always agree, so it lives in no config file.
    ///
    /// The token exists only in process memory and the instance's launch
    /// arguments; it never lands on disk or in logs (docs/studio.md §1.2).
    public static String token(String instanceId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    ("hdsl-studio-launch:" + instanceId).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    /// The loopback base the Studio process can reach the panel on, bound once
    /// the main connector has a real port. Used only for the account hand-off
    /// (`/internal/studio/accounts`), never printed or persisted.
    private static volatile String panelScheme = "http";
    private static volatile int panelPort = -1;

    public static void bindPanelScheme(String scheme) {
        panelScheme = scheme;
    }

    public static void bindPanelPort(int port) {
        panelPort = port;
    }

    public static @Nullable String panelBase() {
        return panelPort > 0 ? panelScheme + "://127.0.0.1:" + panelPort : null;
    }

    /// 启动时代理给 Studio 的一次性数据：账户（含 key）与运行中的 ComfyUI 端口。
    /// 面板把它写进子进程的 stdin 后立即关闭，Studio 启动时读一次。
    /// **不走网络、不落盘、不进环境变量**。
    ///
    /// 同伴只交接 ComfyUI：CLI 代打（Kimi Code / OpenCode / Claude Web）已移除，
    /// 不是运行中也不下发 agent 类条目。
    public static String handoffJson(String instanceId) {
        JsonObject root = new JsonObject();

        JsonArray accounts = new JsonArray();
        for (DshAccount account : SettingsManager.settings().getAccounts()) {
            if (account.kind() == DshAccount.AccountKind.OFFLINE) continue;
            String key = account.apiKey();
            if (key == null || key.isBlank()) continue;
            // 账户 + 模型 + 能力一起交接；Studio 不再自己访问 models.dev 或
            // 逐个账户请求 /models。序列化只有 StudioModelFeed 一处。
            accounts.add(org.jackhuang.hmcl.web.studio.StudioModelFeed.accountJson(account, true));
        }
        root.add("accounts", accounts);

        JsonArray peers = new JsonArray();
        Path comfyRoot = BrandPaths.root(Brand.COMFY);
        if (comfyRoot != null) {
            for (BrandInstance instance : new BrandInstanceManager(
                    Brand.COMFY, comfyRoot.resolve("instances")).list()) {
                if (BrandRuntime.status(instance.id()).state() != BrandRuntime.State.RUNNING) continue;
                int port = instance.lastPort();
                if (port <= 0) continue;
                JsonObject item = new JsonObject();
                item.addProperty("kind", "comfyui");
                item.addProperty("brand", Brand.COMFY.id());
                item.addProperty("instanceId", instance.id());
                item.addProperty("name", instance.name());
                item.addProperty("port", port);
                peers.add(item);
            }
        }
        root.add("peers", peers);
        // 媒体服务的 key 也由面板统一持有：Studio 启动时一次拿到，不再自己
        // 从账户里推导，也不把用户填过的 key 留在实例库里。
        root.add("mediaProviders",
                org.jackhuang.hmcl.web.media.MediaProviderService.handoffJson());
        return root.toString();
    }

    /// The java executable to launch the jar with: the panel's own JVM — the
    /// instance contract asks for Java 21, and so does the panel itself.
    /// 用来起 Studio 的 java：面板自己这个运行时里的那个。
    ///
    /// 自带运行时的包（jpackage）里 `java.home` 指向包内 `runtime/`，所以这条路天然成立；
    /// Windows 上文件名是 `java.exe`，先找带扩展名的那个，省得依赖 CreateProcess 补 `.exe`
    /// 的行为。
    public static Path javaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve("java.exe");
        return Files.isRegularFile(exe) ? exe : bin.resolve("java");
    }

    // -------------------------------------------------------------- test seam --

    private static volatile @Nullable EmbeddedOverride OVERRIDE;
    private static volatile @Nullable String CACHED_SHA256;

    /// One test-provided embedded bundle, replacing the classpath resource.
    private record EmbeddedOverride(String version, byte[] jar, String sha256) {
    }

    /// Test seam: pretend this panel carries the given jar. Production always
    /// reads the classpath resource; this exists so install/upgrade/migration
    /// can be tested without building a 24 MB Studio jar.
    public static void bindEmbeddedForTests(String version, byte[] jar) {
        OVERRIDE = new EmbeddedOverride(version, jar.clone(), sha256(jar));
        CACHED_SHA256 = null;
    }

    /// Test seam: back to the real classpath resource.
    public static void clearEmbeddedForTests() {
        OVERRIDE = null;
        CACHED_SHA256 = null;
    }

    private static @Nullable String normalizeVersion(String value) {
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
