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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/// On-demand tool activation ("LoadTools"): heavy or domain-specific tools are
/// withheld from the model's per-request `tools` schema list until it loads them
/// by exact name via the always-present `LoadTools` tool. Core coding tools and
/// anything NOT explicitly listed as deferred always pass through unchanged, so
/// custom/host tools are never accidentally hidden.
@NotNullByDefault
public final class ToolActivation {

    public static final String TOOL_NAME = "LoadTools";

    /// Tools whose schemas stay inline on every request (high frequency and/or
    /// small parameter schemas). `LoadTools` itself is always included.
    private static final Set<String> CORE_TOOLS = Set.of(
            "Read", "Write", "Edit", "Glob", "Grep", "Bash", "Git",
            "TodoList", "AskUserQuestion", "ExitPlanMode", "Agent", "AgentControl", "SubagentModels",
            "TaskList", "TaskOutput", "TaskStop", "TaskInput", "WaitFor", "Checkpoint",
            "FetchURL", "WebSearch", "CompactContext", "RecallContext", "present", "BashPreview",
            "panel_status", "panel_logs", "panel_diagnose_instance",
            "panel_instances_list", "panel_self_check", TOOL_NAME);

    /// Heavy or domain-specific tools deferred by default. Host-added custom
    /// tools NOT in this set stay inline by default (never silently hidden).
    private static final Set<String> DEFAULT_DEFERRED_NAMES = Set.of(
            "Archive", "CopyDir", "Patch", "JsonEdit", "NetInfo", "http_request",
            "jvm_diag", "net_probe", "Download",
            "pkg", "root_file",
            "panel_instance_action", "panel_config_show", "panel_audit_log",
            "panel_accounts_list", "panel_models_list", "panel_transcode_status",
            "panel_transcode_action", "panel_node_status", "panel_mc_status",
            "panel_mc_action", "panel_mc_console", "panel_disk_cleanup", "panel_runtime_manage",
            "transcode_inspect", "transcode_manage", "inspect_database");

    private final Map<String, Tool> deferred = new LinkedHashMap<>();
    private final Set<String> loaded = ConcurrentHashMap.newKeySet();
    private final @Nullable Consumer<Collection<String>> persistCallback;
    private final String loadToolsDescription;

    public ToolActivation(Collection<Tool> deferredCandidates,
                          @Nullable Consumer<Collection<String>> persistCallback) {
        for (Tool tool : deferredCandidates) {
            if (!CORE_TOOLS.contains(tool.name()) && !TOOL_NAME.equals(tool.name())) {
                deferred.put(tool.name(), tool);
            }
        }
        this.persistCallback = persistCallback;
        this.loadToolsDescription = buildLoadToolsDescription();
    }

    /// Restores previously persisted loaded names without firing the persist callback.
    public void markAlreadyLoaded(Collection<String> names) {
        for (String name : names) {
            if (deferred.containsKey(name)) loaded.add(name);
        }
    }

    /// Convenience factory picking the default deferred candidates from a
    /// fully assembled registry (heavy builtins + panel/domain management tools).
    public static ToolActivation fromRegistry(ToolRegistry full,
                                              @Nullable Consumer<Collection<String>> persistCallback) {
        return new ToolActivation(full.all(), persistCallback);
    }

    /// Default heavy/domain tools that should start deferred. Core tools listed
    /// in `CORE_TOOLS` are never deferred even if passed in.
    public static List<Tool> defaultDeferredCandidates(ToolRegistry full) {
        List<Tool> out = new ArrayList<>();
        for (Tool tool : full.all()) {
            if (DEFAULT_DEFERRED_NAMES.contains(tool.name()) && !CORE_TOOLS.contains(tool.name())) {
                out.add(tool);
            }
        }
        out.sort(Comparator.comparing(Tool::name));
        return out;
    }

    public synchronized List<Tool> visibleTools(List<Tool> all) {
        List<Tool> out = new ArrayList<>();
        for (Tool tool : all) {
            String name = tool.name();
            if (CORE_TOOLS.contains(name) || loaded.contains(name) || !deferred.containsKey(name)) {
                out.add(tool);
            }
        }
        if (out.stream().noneMatch(t -> TOOL_NAME.equals(t.name()))) {
            out.add(loadToolsTool());
        }
        return out;
    }

    /// Whether a tool call for `name` targets a registered-but-not-yet-loaded
    /// deferred tool (the model tried to skip LoadTools).
    public boolean isDeferredUnloaded(String name) {
        return deferred.containsKey(name) && !loaded.contains(name);
    }

    private String buildLoadToolsDescription() {
        return "Load one or more deferred tools by exact name so you can call them directly on the next step. "
                + "Most core file/shell/git tools are already available inline — do NOT call LoadTools for tools already in your tool list. "
                + "Available deferred tools (exact name — purpose):\n" + catalogSummary();
    }

    public String catalogSummary() {
        StringBuilder sb = new StringBuilder();
        List<String> names = new ArrayList<>(deferred.keySet());
        names.sort(String::compareTo);
        for (String name : names) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("- ").append(name).append(": ").append(shortSummary(deferred.get(name).description()));
        }
        return sb.toString();
    }

    private static String shortSummary(String description) {
        String line = description.replace('\n', ' ').trim();
        int dot = line.indexOf(". ");
        if (dot > 25 && dot < 140) return line.substring(0, dot + 1);
        return line.length() > 140 ? line.substring(0, 137) + "..." : line;
    }

    private final Tool loadToolsTool = new Tool() {
        @Override public String name() { return TOOL_NAME; }
        @Override public boolean mutates() { return false; }

        @Override public String description() {
            // Frozen at construction time: dynamic loaded markers here would change
            // the request prefix and break provider prompt caching on every load.
            return loadToolsDescription;
        }

        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.addProperty("type", "object");
            JsonObject props = new JsonObject();
            JsonObject names = new JsonObject();
            names.addProperty("type", "array");
            JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            names.add("items", item);
            names.addProperty("description", "Exact deferred tool names to load, e.g. [\"Archive\", \"transcode_manage\"]");
            props.add("names", names);
            p.add("properties", props);
            JsonArray req = new JsonArray();
            req.add("names");
            p.add("required", req);
            return p;
        }

        @Override public String execute(JsonObject args, ToolContext ctx) {
            List<String> requested = new ArrayList<>();
            if (args.has("names") && args.get("names").isJsonArray()) {
                for (var el : args.getAsJsonArray("names")) {
                    if (el.isJsonPrimitive()) {
                        String s = el.getAsString().trim();
                        if (!s.isEmpty() && !requested.contains(s)) requested.add(s);
                    }
                }
            } else if (args.has("name") && args.get("name").isJsonPrimitive()) {
                requested.add(args.get("name").getAsString().trim());
            }
            if (requested.isEmpty()) {
                return "{\"error\":\"names is required (array of exact deferred tool names)\"}";
            }
            List<String> newlyLoaded = new ArrayList<>();
            List<String> alreadyLoaded = new ArrayList<>();
            List<String> alreadyCore = new ArrayList<>();
            List<String> unknown = new ArrayList<>();
            Map<String, List<String>> suggestions = new LinkedHashMap<>();
            for (String name : requested) {
                if (CORE_TOOLS.contains(name)) {
                    alreadyCore.add(name);
                } else if (deferred.containsKey(name)) {
                    if (loaded.add(name)) {
                        newlyLoaded.add(name);
                    } else {
                        alreadyLoaded.add(name);
                    }
                } else {
                    unknown.add(name);
                    List<String> near = suggest(name, deferred.keySet());
                    if (!near.isEmpty()) suggestions.put(name, near);
                }
            }
            if (!newlyLoaded.isEmpty() && persistCallback != null) {
                try {
                    persistCallback.accept(List.copyOf(newlyLoaded));
                } catch (RuntimeException ignored) {
                    // Persistence failure never blocks the live session.
                }
            }
            StringBuilder sb = new StringBuilder();
            if (!newlyLoaded.isEmpty()) {
                sb.append("Loaded: ").append(String.join(", ", newlyLoaded))
                        .append(" — these tools are now in your tool schema list; call them directly next.");
            }
            if (!alreadyLoaded.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("Already loaded: ").append(String.join(", ", alreadyLoaded)).append(" — call them directly.");
            }
            if (!alreadyCore.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("Already in your inline tool list (no load needed): ")
                        .append(String.join(", ", alreadyCore)).append(" — call them directly.");
            }
            for (String name : unknown) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("Unknown deferred tool: ").append(name)
                        .append(". Only exact names from LoadTools description can be loaded.");
                if (suggestions.containsKey(name)) {
                    sb.append(" Did you mean: ").append(String.join(", ", suggestions.get(name))).append('?');
                }
            }
            return sb.toString();
        }
    };

    /// Registers this session's LoadTools definition into the backing registry so
    /// the loop's `registry.find("LoadTools")` resolves it at execution time.
    public void attachTo(ToolRegistry registry) {
        registry.register(loadToolsTool);
    }

    private Tool loadToolsTool() {
        return loadToolsTool;
    }

    private static List<String> suggest(String input, Set<String> pool) {
        String low = input.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String name : pool) {
            String n = name.toLowerCase(Locale.ROOT);
            if (n.contains(low) || low.contains(n) || levenshtein(low, n) <= Math.max(2, low.length() / 3)) {
                out.add(name);
            }
        }
        out.sort(String::compareTo);
        return out.size() > 4 ? out.subList(0, 4) : out;
    }

    private static int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return prev[b.length()];
    }
}
