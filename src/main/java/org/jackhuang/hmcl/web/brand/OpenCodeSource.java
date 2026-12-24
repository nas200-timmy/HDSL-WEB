/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.brand;

import java.nio.charset.StandardCharsets;
import org.jetbrains.annotations.NotNullByDefault;

/// Version-line helpers for OpenCode. The panel only supports:
/// - 2.6.0+ (`@opencode/cli`), which embeds the Rune Web UI inside the binary and
///   serves it directly from `opencode serve`; the proxy forwards all requests to
///   `serve` with Basic auth. No source build, no Bun requirement.
/// - 1.x (`opencode-ai`), launched with `opencode web` and proxied with the
///   standard brand rewrite.
///
/// 2.0–2.5 (the retired source-built `packages/app` approach) are no longer
/// offered or launchable.
@NotNullByDefault
public final class OpenCodeSource {

    private OpenCodeSource() {
    }

    /// Whether a version belongs to the 2.x line (published as `@opencode/cli`).
    public static boolean isV2(String version) {
        int dot = version.indexOf('.');
        String major = dot < 0 ? version : version.substring(0, dot);
        try {
            return Integer.parseInt(major.trim()) >= 2;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /// Whether this version is supported by the panel: 2.6.0+ (bundled Rune Web)
    /// or 1.x (`opencode web`). 2.0–2.5 are deliberately unsupported.
    public static boolean supported(String version) {
        return bundledWeb(version) || !isV2(version);
    }

    /// Whether this version's Web UI is bundled in `@opencode/cli` (2.6.0+) and
    /// served directly by `opencode serve` behind the proxy.
    public static boolean bundledWeb(String version) {
        if (!isV2(version)) {
            return false;
        }
        String[] parts = version.trim().split("\\.");
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 2 || (major == 2 && minor >= 6);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /// The npm package that carries the binary for a version.
    public static String packageName(String version) {
        return isV2(version) ? "@opencode/cli" : "opencode-ai";
    }

    /// Derived Basic-auth password for `opencode serve` (2.6+).
    public static String password(String instanceId) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(("hdsl-opencode:" + instanceId).getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }
}
