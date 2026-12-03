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
package org.jackhuang.hmcl.web.comfy;

import com.google.gson.Gson;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/// The ComfyUI component tree, read once from
/// `src/main/resources/comfy/components.json` and shared by the manifest,
/// plan and install endpoints.
///
/// The file lives in the backend resources on purpose: the tree is validated
/// (unique ids, known groups, every `requires` / `conflicts` target exists)
/// before it can affect a plan, and the SPA gets the very same bytes through
/// `GET /api/comfy/manifest`. Keeping a second copy under `web/public` would
/// let the picker offer an id the plan endpoint then rejects.
@NotNullByDefault
public final class ComfyManifest {

    /// The one classpath resource that describes the tree.
    public static final String RESOURCE = "/comfy/components.json";

    private static final Gson GSON = new Gson();
    private static volatile @Nullable ComfyManifest cached;

    private final int schema;
    private final String updated;
    private final String note;
    private final List<ComfyGroup> groups;
    private final List<ComfyComponent> components;
    private final Map<String, ComfyComponent> byId;
    private final Map<String, Integer> groupOrder;
    private final Map<String, Integer> declarationOrder;

    private ComfyManifest(int schema, String updated, String note,
                          List<ComfyGroup> groups, List<ComfyComponent> components) {
        this.schema = schema;
        this.updated = updated;
        this.note = note;
        this.groups = List.copyOf(groups);
        this.components = List.copyOf(components);
        this.byId = new HashMap<>();
        this.groupOrder = new HashMap<>();
        this.declarationOrder = new HashMap<>();
        for (int i = 0; i < groups.size(); i++) {
            String id = groups.get(i).id();
            if (id.isBlank()) {
                throw new IllegalStateException("comfy manifest: a group has a blank id");
            }
            if (groupOrder.putIfAbsent(id, i) != null) {
                throw new IllegalStateException("comfy manifest: duplicate group id " + id);
            }
        }
        for (int i = 0; i < components.size(); i++) {
            ComfyComponent component = components.get(i);
            if (component.id().isBlank()) {
                throw new IllegalStateException("comfy manifest: a component has a blank id");
            }
            if (byId.putIfAbsent(component.id(), component) != null) {
                throw new IllegalStateException("comfy manifest: duplicate component id " + component.id());
            }
            if (!groupOrder.containsKey(component.group())) {
                throw new IllegalStateException("comfy manifest: component " + component.id()
                        + " names unknown group " + component.group());
            }
            if (component.hardware().isEmpty()) {
                throw new IllegalStateException("comfy manifest: component " + component.id()
                        + " has no hardware tag");
            }
            declarationOrder.put(component.id(), i);
        }
        for (ComfyComponent component : components) {
            for (String required : component.requires()) {
                if (required.equals(component.id())) {
                    throw new IllegalStateException("comfy manifest: " + component.id()
                            + " requires itself");
                }
                if (!byId.containsKey(required)) {
                    throw new IllegalStateException("comfy manifest: " + component.id()
                            + " requires unknown component " + required);
                }
            }
            for (String conflict : component.conflicts()) {
                if (!byId.containsKey(conflict)) {
                    throw new IllegalStateException("comfy manifest: " + component.id()
                            + " conflicts with unknown component " + conflict);
                }
            }
        }
    }

    /// The process-wide manifest. The resource is a build artifact and never
    /// changes while the panel runs, so one parse is enough.
    ///
    /// @return the manifest
    public static ComfyManifest load() {
        ComfyManifest current = cached;
        if (current != null) {
            return current;
        }
        synchronized (ComfyManifest.class) {
            current = cached;
            if (current == null) {
                current = read();
                cached = current;
            }
            return current;
        }
    }

    /// Parses a manifest from a reader. Package-visible so tests can exercise
    /// validation without writing to the classpath.
    static ComfyManifest parse(Reader reader) {
        Raw raw;
        try {
            raw = GSON.fromJson(reader, Raw.class);
        } catch (RuntimeException e) {
            throw new IllegalStateException("comfy manifest: invalid JSON", e);
        }
        if (raw == null) {
            throw new IllegalStateException("comfy manifest: empty document");
        }
        if (raw.schema() != 1) {
            throw new IllegalStateException("comfy manifest: unsupported schema " + raw.schema());
        }
        if (raw.groups() == null || raw.groups().isEmpty()) {
            throw new IllegalStateException("comfy manifest: no groups");
        }
        if (raw.components() == null || raw.components().isEmpty()) {
            throw new IllegalStateException("comfy manifest: no components");
        }
        return new ComfyManifest(raw.schema(), raw.updated() == null ? "" : raw.updated(),
                raw.note() == null ? "" : raw.note(), raw.groups(), raw.components());
    }

    private static ComfyManifest read() {
        try (InputStream in = ComfyManifest.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("comfy manifest resource is missing: " + RESOURCE);
            }
            return parse(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("comfy manifest cannot be read: " + RESOURCE, e);
        }
    }

    public int schema() {
        return schema;
    }

    public String updated() {
        return updated;
    }

    public String note() {
        return note;
    }

    public List<ComfyGroup> groups() {
        return groups;
    }

    public List<ComfyComponent> components() {
        return components;
    }

    public @Nullable ComfyComponent component(String id) {
        return byId.get(id);
    }

    public @Nullable ComfyGroup group(String id) {
        Integer index = groupOrder.get(id);
        return index == null ? null : groups.get(index);
    }

    /// The tier order used by the install sequence: runtime first, models last.
    public int groupIndex(String groupId) {
        Integer index = groupOrder.get(groupId);
        return index == null ? Integer.MAX_VALUE : index;
    }

    /// Sorts ids into the order they must be installed in: by tier, then by
    /// the manifest's own declaration order inside the tier.
    public List<String> installOrder(Collection<String> ids) {
        List<String> result = new ArrayList<>(new LinkedHashSet<>(ids));
        result.sort((left, right) -> {
            ComfyComponent a = Objects.requireNonNull(byId.get(left), left);
            ComfyComponent b = Objects.requireNonNull(byId.get(right), right);
            int byGroup = Integer.compare(groupIndex(a.group()), groupIndex(b.group()));
            if (byGroup != 0) {
                return byGroup;
            }
            return Integer.compare(
                    declarationOrder.getOrDefault(left, Integer.MAX_VALUE),
                    declarationOrder.getOrDefault(right, Integer.MAX_VALUE));
        });
        return result;
    }

    /// Every dependency of `id`, recursively, excluding `id` itself.
    ///
    /// @param id a known component id
    /// @return dependency ids in discovery order
    public Set<String> closureOf(String id) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        collect(id, seen);
        seen.remove(id);
        return seen;
    }

    private void collect(String id, Set<String> seen) {
        ComfyComponent component = byId.get(id);
        if (component == null || !seen.add(id)) {
            return;
        }
        for (String required : component.requires()) {
            collect(required, seen);
        }
    }

    /// The best default tree for a probe: its runtime, the shared torch
    /// framework, and the ComfyUI-Manager node.
    ///
    /// @param recommendedRuntime the runtime id chosen by the hardware probe
    /// @return ids to preselect, or an empty list when the runtime is unknown
    public List<String> recommended(String recommendedRuntime) {
        if (!byId.containsKey(recommendedRuntime)) {
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        ids.add(recommendedRuntime);
        if (byId.containsKey("framework.torch")) {
            ids.add("framework.torch");
        }
        if (byId.containsKey("node.manager")) {
            ids.add("node.manager");
        }
        return new ArrayList<>(ids);
    }

    private record Raw(int schema, String updated, String note,
                       List<ComfyGroup> groups, List<ComfyComponent> components) {
    }
}
