/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.developer;

import org.jetbrains.annotations.Nullable;

import java.util.Set;

/// Capability names an agent password may include in order to self-issue an
/// independent Rescue external ticket. These are **not** panel API scopes:
/// they never open `/api/*` to an agent grant. They only name the Rescue tier
/// the password holder may request from `/api/developer/agent-auth` while a
/// human elevation window is open. The resulting ticket is memory-only and
/// dies with that window, exactly like the panel's original agent ticket.
public final class RescueCapabilities {

    public static final String DIAGNOSE = "rescue-diagnose";
    public static final String EXECUTE = "rescue-execute";

    public static final Set<String> KNOWN = Set.of(DIAGNOSE, EXECUTE);

    private RescueCapabilities() {
    }

    public static boolean known(@Nullable String capability) {
        return capability != null && KNOWN.contains(capability);
    }

    /// Returns the strongest Rescue tier represented by the requested
    /// capabilities, or `null` when none was requested.
    public static @Nullable String tierFor(Set<String> requested) {
        if (requested == null) return null;
        if (requested.contains(EXECUTE)) return "execute";
        if (requested.contains(DIAGNOSE)) return "diagnose";
        return null;
    }
}
