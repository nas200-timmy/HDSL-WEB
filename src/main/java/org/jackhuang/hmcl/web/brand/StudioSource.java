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

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;

import org.jetbrains.annotations.Nullable;

/// The Studio brand's own glue (docs/studio.md §12): the embedded jar the panel
/// jar carries, the per-instance launch token, and the JVM to run the jar on.
public final class StudioSource {

    private StudioSource() {
    }

    /// The brand policy the test-mode switch lives in (`<data>/brands/policy.json`).
    private static volatile @Nullable BrandPolicy policy;

    public static void bindPolicy(BrandPolicy brandPolicy) {
        policy = brandPolicy;
    }

    /// Whether the panel is in Studio test mode: env `HDSL_STUDIO_TEST=1`, or the
    /// persisted switch in the brand policy (品牌实例管理里的「测试态」复选框）。
    /// 开了它，studio 就失去独立性、跟面板一体更新——安装永不「已安装」，每次
    /// 启动都重解最新内嵌 jar（docs/studio.md §12）。
    public static boolean testMode() {
        String v = System.getenv("HDSL_STUDIO_TEST");
        if (v != null && (v.equalsIgnoreCase("true") || v.equals("1"))) {
            return true;
        }
        return policy != null && policy.get(Brand.STUDIO).testMode();
    }

    /// The classpath path of the embedded Studio artifacts.
    public static final String JAR_RESOURCE = "/studio/studio.jar";
    public static final String VERSION_RESOURCE = "/studio/studio-version.txt";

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

    /// The version of the embedded Studio build, or `null` when this panel jar
    /// was built without it (`-PskipStudio` 或仓库不在旁边）.
    public static @Nullable String embeddedVersion() {
        try (var in = StudioSource.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (in == null) {
                return null;
            }
            String v = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            return v.isEmpty() ? null : v;
        } catch (java.io.IOException e) {
            return null;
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

    /// The java executable to launch the jar with: the panel's own JVM — the
    /// instance contract asks for Java 21, and so does the panel itself.
    public static Path javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java");
    }
}
