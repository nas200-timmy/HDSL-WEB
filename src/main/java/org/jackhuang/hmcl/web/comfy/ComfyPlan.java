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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Turns a user's checkbox set into a resolved install plan: the dependency
/// closure, conflicts, hardware incompatibilities, total size and the order
/// the real installer would run in.
///
/// This class performs no I/O and executes nothing — it is the same code path
/// `POST /api/comfy/plan` exposes and `POST /api/comfy/install` re-runs before
/// writing anything. A plan that is not [#ok()] must not reach disk.
@NotNullByDefault
public final class ComfyPlan {

    private ComfyPlan() {
    }

    /// Two components that cannot be installed together.
    ///
    /// @param a      one id
    /// @param b      the other id
    /// @param reason why, in the user's language
    public record Conflict(String a, String b, String reason) {
    }

    /// A selected component this machine cannot run.
    ///
    /// @param id     the component
    /// @param reason what hardware is missing
    public record Incompatible(String id, String reason) {
    }

    /// One line of the resolved plan, in install order.
    public record Item(String id, String label, String group, long sizeMb, boolean optional) {
    }

    /// The plan. `ok` is true only when every list below is empty.
    ///
    /// @param ok          whether install may proceed
    /// @param requested   the ids the caller asked for, deduplicated
    /// @param closure     requested ids plus every transitive dependency
    /// @param conflicts   mutually exclusive pairs in the closure
    /// @param incompatible components the machine's backends cannot run
    /// @param missing     dependency ids absent from the manifest
    /// @param unknown     requested ids absent from the manifest
    /// @param problems    human-readable plan-level failures (for example
    ///                    "必须选择一个运行时")
    /// @param totalMb     approximate installed size of the closure
    /// @param order       ids sorted by tier (runtime → framework → nodes →
    ///                    models), then by manifest order
    /// @param items       `order` with labels, for the confirmation summary
    /// @param error       the one-line reason returned with HTTP 400, or null
    public record Result(boolean ok, List<String> requested, List<String> closure,
                         List<Conflict> conflicts, List<Incompatible> incompatible,
                         List<String> missing, List<String> unknown, List<String> problems,
                         long totalMb, List<String> order, List<Item> items,
                         @Nullable String error) {
        public Result {
            requested = List.copyOf(requested);
            closure = List.copyOf(closure);
            conflicts = List.copyOf(conflicts);
            incompatible = List.copyOf(incompatible);
            missing = List.copyOf(missing);
            unknown = List.copyOf(unknown);
            problems = List.copyOf(problems);
            order = List.copyOf(order);
            items = List.copyOf(items);
        }
    }

    /// Resolves `selected` against `manifest` for `hardware`.
    ///
    /// Unknown ids, missing dependencies, conflicts, incompatible hardware and
    /// a missing/duplicate runtime all make the result not-ok; nothing is
    /// silently dropped or downgraded.
    ///
    /// @param manifest the tree
    /// @param selected the ids the user checked
    /// @param hardware the probed machine profile
    /// @return the plan
    public static Result resolve(ComfyManifest manifest, List<String> selected,
                                 ComfyHardware.Profile hardware) {
        LinkedHashSet<String> requested = new LinkedHashSet<>();
        List<String> unknown = new ArrayList<>();
        for (String raw : selected == null ? List.<String>of() : selected) {
            if (raw == null) {
                continue;
            }
            String id = raw.strip();
            if (id.isEmpty()) {
                continue;
            }
            if (manifest.component(id) == null) {
                if (!unknown.contains(id)) {
                    unknown.add(id);
                }
                continue;
            }
            requested.add(id);
        }

        LinkedHashSet<String> closure = new LinkedHashSet<>();
        Map<String, String> missing = new LinkedHashMap<>();
        for (String id : requested) {
            visit(manifest, id, closure, missing);
        }

        List<String> problems = new ArrayList<>();
        List<ComfyPlan.Conflict> conflicts = new ArrayList<>();
        Set<String> conflictPairs = new LinkedHashSet<>();

        List<String> runtimeIds = new ArrayList<>();
        for (String id : closure) {
            ComfyComponent component = manifest.component(id);
            if (component != null && "runtime".equals(component.group())) {
                runtimeIds.add(id);
            }
        }
        if (runtimeIds.isEmpty()) {
            problems.add("必须选择一个运行时");
        }
        // The data already declares runtime conflicts; this pair loop is the
        // rule itself, so a manifest typo cannot produce a plan with two
        // runtimes that "succeed".
        for (int i = 0; i < runtimeIds.size(); i++) {
            for (int j = i + 1; j < runtimeIds.size(); j++) {
                addConflict(runtimeIds.get(i), runtimeIds.get(j),
                        "运行时只能启用一个", conflicts, conflictPairs);
            }
        }
        for (String id : closure) {
            ComfyComponent component = manifest.component(id);
            if (component == null) {
                continue;
            }
            for (String conflictId : component.conflicts()) {
                if (closure.contains(conflictId)) {
                    boolean bothRuntime = runtimeIds.contains(id) && runtimeIds.contains(conflictId);
                    addConflict(id, conflictId,
                            bothRuntime ? "运行时只能启用一个" : "组件声明互斥，不能同时安装",
                            conflicts, conflictPairs);
                }
            }
        }

        List<ComfyPlan.Incompatible> incompatible = new ArrayList<>();
        for (String id : closure) {
            ComfyComponent component = manifest.component(id);
            if (component != null && !hardware.supports(component.hardware())) {
                incompatible.add(new ComfyPlan.Incompatible(id,
                        hardware.incompatibleReason(component.hardware())));
            }
        }

        // A CUDA-only accelerator needs the CUDA runtime, not merely an NVIDIA
        // card: "rtx 4090 + CPU torch + xformers" would otherwise pass the
        // machine-level gate and then fail at import time.
        if (runtimeIds.size() == 1) {
            String runtimeId = runtimeIds.get(0);
            String backend = ComfyHardware.runtimeBackend(runtimeId);
            ComfyComponent runtime = manifest.component(runtimeId);
            if (backend != null && runtime != null) {
                for (String id : closure) {
                    ComfyComponent component = manifest.component(id);
                    if (component == null || !"framework".equals(component.group())
                            || component.hardware().contains("cpu")
                            || component.hardware().contains(backend)) {
                        continue;
                    }
                    List<String> needed = new ArrayList<>();
                    for (String tag : component.hardware()) {
                        needed.add(ComfyHardware.tagLabel(tag));
                    }
                    problems.add(component.label() + " 需要 " + String.join(" / ", needed)
                            + "，所选运行时 " + runtime.label() + " 不提供");
                }
            }
        }
        if (!unknown.isEmpty()) {
            problems.add("未知组件：" + String.join(", ", unknown));
        }
        for (Map.Entry<String, String> entry : missing.entrySet()) {
            problems.add("缺少依赖 " + entry.getKey() + "（被 " + entry.getValue() + " 需要）");
        }

        List<String> order = manifest.installOrder(closure);
        List<ComfyPlan.Item> items = new ArrayList<>();
        long totalMb = 0;
        for (String id : order) {
            ComfyComponent component = manifest.component(id);
            if (component == null) {
                continue;
            }
            totalMb += Math.max(0, component.sizeMb());
            items.add(new ComfyPlan.Item(component.id(), component.label(), component.group(),
                    component.sizeMb(), component.optional()));
        }

        boolean ok = problems.isEmpty() && conflicts.isEmpty() && incompatible.isEmpty();
        @Nullable String error = ok ? null : summarize(problems, conflicts, incompatible);
        return new Result(ok, new ArrayList<>(requested), new ArrayList<>(closure), conflicts,
                incompatible, new ArrayList<>(missing.keySet()), unknown, problems, totalMb,
                order, items, error);
    }

    private static void visit(ComfyManifest manifest, String id, Set<String> closure,
                              Map<String, String> missing) {
        ComfyComponent component = manifest.component(id);
        if (component == null) {
            return;
        }
        if (!closure.add(id)) {
            return;
        }
        for (String required : component.requires()) {
            if (manifest.component(required) == null) {
                missing.putIfAbsent(required, id);
                continue;
            }
            visit(manifest, required, closure, missing);
        }
    }

    private static void addConflict(String a, String b, String reason,
                                    List<ComfyPlan.Conflict> conflicts, Set<String> seen) {
        String key = a.compareTo(b) <= 0 ? a + "\u0000" + b : b + "\u0000" + a;
        if (!seen.add(key)) {
            return;
        }
        String first = a.compareTo(b) <= 0 ? a : b;
        String second = a.compareTo(b) <= 0 ? b : a;
        conflicts.add(new ComfyPlan.Conflict(first, second, reason));
    }

    private static String summarize(List<String> problems, List<ComfyPlan.Conflict> conflicts,
                                    List<ComfyPlan.Incompatible> incompatible) {
        List<String> parts = new ArrayList<>(problems);
        int limit = 6;
        for (ComfyPlan.Conflict conflict : conflicts) {
            if (parts.size() >= limit) {
                break;
            }
            parts.add("冲突：" + conflict.a() + " ↔ " + conflict.b()
                    + (conflict.reason().isEmpty() ? "" : "（" + conflict.reason() + "）"));
        }
        for (ComfyPlan.Incompatible item : incompatible) {
            if (parts.size() >= limit) {
                break;
            }
            parts.add("不兼容：" + item.id() + "（" + item.reason() + "）");
        }
        String text = String.join("；", parts);
        int hidden = problems.size() + conflicts.size() + incompatible.size() - parts.size();
        return hidden > 0 ? text + "；另有 " + hidden + " 项" : text;
    }
}
