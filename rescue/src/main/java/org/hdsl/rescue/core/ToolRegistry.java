/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// The set of tools a session exposes, looked up by call name.
@NotNullByDefault
public final class ToolRegistry {

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public ToolRegistry register(Tool tool) {
        tools.put(tool.name(), tool);
        return this;
    }

    /// Removes a tool from the exposed set (e.g. when the host does not back it).
    public ToolRegistry remove(String name) {
        tools.remove(name);
        return this;
    }

    /// Empties the registry in place, keeping the same instance reference for callers
    /// that already hold it (such as RescueService's `extraTools`).
    public ToolRegistry clear() {
        tools.clear();
        return this;
    }

    /// Registers every tool from another registry (same name overwrites).
    public ToolRegistry registerAll(ToolRegistry other) {
        if (other != null) {
            for (Tool tool : other.all()) tools.put(tool.name(), tool);
        }
        return this;
    }

    public @Nullable Tool find(String name) {
        return tools.get(name);
    }

    public List<Tool> all() {
        return List.copyOf(tools.values());
    }

    public boolean has(String name) {
        return tools.containsKey(name);
    }
}
