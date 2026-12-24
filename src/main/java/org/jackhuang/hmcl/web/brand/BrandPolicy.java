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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The per-brand fallback policy, stored next to the brand instances in
/// `<data>/brands/policy.json`.
///
/// Two unrelated switches live here:
///
/// - `singleInstance`: only one instance of this brand may exist. The switch is
///   **on by default for Studio** (the first-party art bench ships as one
///   workspace) and off for every other brand. When several Studio instances
///   already exist from a dev build, nothing is deleted: the page asks which
///   one to keep, and only after that choice are the others disabled.
/// - `lockedRoute`: serve the survivor at the fixed `/i/<brand>/` mount. It
///   requires `singleInstance`, because a fixed path can only name one target.
///   Only Octop and OpenCode offer it: for those two, the fixed door is the
///   last way back in when their own agent wedges.
/// - `sourceBuild`: install releases by compiling the upstream source instead
///   of using the prebuilt portable archive. Windows refuses it. (Octop only;
///   this is not a last-resort switch.)
///
/// A file written by an older build may still name a survivor for a brand that
/// no longer offers the switches; [#get] drops those fields on read, so the
/// policy cannot outlive the capability.
///
/// The file is read on every access rather than cached: the brand API and the
/// developer API are different servlets, and a stale cache in one would make
/// the other's changes invisible.
@NotNullByDefault
public final class BrandPolicy {

    /// One brand's policy. `survivor` is an instance id (an opaque token), not
    /// a display name. `nodeRuntime` is the brand-wide Node.js selector a
    /// `BrandInstance` follows when its own is `null`/`inherit`.
    public record Entry(boolean singleInstance, @Nullable String survivor,
                        boolean lockedRoute, boolean sourceBuild,
                        @Nullable String nodeRuntime, String piFrontend) {
        public static final Entry DEFAULTS = new Entry(false, null, false, false, null);

        public Entry(boolean singleInstance, @Nullable String survivor,
                     boolean lockedRoute, boolean sourceBuild,
                     @Nullable String nodeRuntime) {
            this(singleInstance, survivor, lockedRoute, sourceBuild, nodeRuntime, "agegr");
        }

        public Entry {
            if (!"agegr".equals(piFrontend) && !"desktop".equals(piFrontend) && !"legacy".equals(piFrontend)) {
                piFrontend = "agegr";
            }
        }

        public Entry withSingleInstance(boolean value) {
            return new Entry(value, survivor, lockedRoute, sourceBuild, nodeRuntime, piFrontend);
        }

        public Entry withSurvivor(@Nullable String value) {
            return new Entry(singleInstance, value, lockedRoute, sourceBuild, nodeRuntime, piFrontend);
        }

        public Entry withLockedRoute(boolean value) {
            return new Entry(singleInstance, survivor, value, sourceBuild, nodeRuntime, piFrontend);
        }

        public Entry withSourceBuild(boolean value) {
            return new Entry(singleInstance, survivor, lockedRoute, value, nodeRuntime, piFrontend);
        }

        public Entry withNodeRuntime(@Nullable String value) {
            return new Entry(singleInstance, survivor, lockedRoute, sourceBuild, value, piFrontend);
        }

        public Entry withPiFrontend(String value) {
            return new Entry(singleInstance, survivor, lockedRoute, sourceBuild, nodeRuntime, value);
        }
    }

    private final Path file;

    public BrandPolicy(Path dataDir) {
        this.file = dataDir.resolve("brands").resolve("policy.json");
    }

    /// The default entry for a brand with no saved policy.
    ///
    /// Studio defaults to single-instance: it is a finished product now, and
    /// the normal deployment has one workspace. The switch stays editable so a
    /// deployment that wants a Studio per project can turn it off.
    public static Entry defaultFor(Brand brand) {
        return brand == Brand.STUDIO
                ? new Entry(true, null, false, false, null)
                : Entry.DEFAULTS;
    }

    /// The current policy for a brand; defaults when the file or entry is
    /// missing (a fresh panel, or a brand added after the file was written).
    ///
    /// Fields a brand does not support are dropped on read, so a file written
    /// before a capability was narrowed cannot keep an instance disabled with
    /// no switch in the page to turn it off.
    public Entry get(Brand brand) {
        Entry entry = load().get(brand.id());
        return normalize(brand, entry == null ? defaultFor(brand) : entry);
    }

    /// 生效的单实例条目，并在 survivor 已不存在时收养现有列表里的第一个。
    ///
    /// survivor 是一个实例 id；实例被删、数据目录被恢复成另一批 id 之后，
    /// 旧 id 不再匹配任何实例——此时 `disabled()` 会把**所有**实例都判成禁用，
    /// 界面上就是整排“策略禁用”，启动按钮全灰。收养第一个既保住了单实例语义，
    /// 又不会因为一个失效的 id 把整个品牌锁死；修复会写回文件，动作闸门才放行。
    ///
    /// 没有 survivor 且只有一个实例时也一样收养；有多个实例时不替用户选：
    /// 页面会提示选择保留哪个，选中之前每个实例都还能用。
    ///
    /// @param brand       the brand
    /// @param instanceIds the instances that currently exist, in listing order
    /// @return the entry in effect (healed and persisted when it had to adopt)
    public synchronized Entry reconcile(Brand brand, List<String> instanceIds) {
        Entry entry = get(brand);
        if (!entry.singleInstance() || instanceIds.isEmpty()) {
            return entry;
        }
        if (entry.survivor() != null && instanceIds.contains(entry.survivor())) {
            return entry;
        }
        // A legacy multi-instance deployment (or a survivor deleted while
        // several siblings remain) must not be resolved silently: disabling
        // all but the first would look like data loss to the person using the
        // second one. Ask on the page instead.
        if (instanceIds.size() > 1 && (entry.survivor() == null || brand == Brand.STUDIO)) {
            if (entry.survivor() != null) {
                // Studio: a stale survivor plus several live instances is the
                // legacy multi-workspace case, not a reason to disable all but
                // one. Clear the pointer; the page asks which one to keep.
                Entry cleared = entry.withSurvivor(null);
                try {
                    set(brand, cleared);
                } catch (IOException e) {
                    LOG.warning("Could not clear the stale survivor of " + brand.id(), e);
                }
                return cleared;
            }
            return entry;
        }
        String adopted = instanceIds.get(0);
        Entry healed = entry.withSurvivor(adopted);
        try {
            set(brand, healed);
            LOG.warning("Brand policy: survivor " + entry.survivor() + " of " + brand.id()
                    + " no longer exists; adopted " + adopted);
        } catch (IOException e) {
            LOG.warning("Could not repair the survivor of " + brand.id(), e);
        }
        return healed;
    }

    /// Whether an instance is disabled by the single-instance policy. The
    /// survivor is always enabled; every other id is not. Before a survivor is
    /// chosen, every instance stays enabled — the page asks first.
    public boolean disabled(Brand brand, String instanceId) {
        Entry entry = get(brand);
        return entry.singleInstance() && entry.survivor() != null
                && !instanceId.equals(entry.survivor());
    }

    /// Whether the brand has more than one instance and single-instance mode is
    /// on without a chosen survivor. The page turns this into "choose which one
    /// to keep"; nothing is disabled until that choice.
    public boolean needsSurvivorChoice(Brand brand, List<String> instanceIds) {
        Entry entry = get(brand);
        return entry.singleInstance() && entry.survivor() == null && instanceIds.size() > 1;
    }

    /// The survivor that should answer `/i/<brand>/`, or `null` when the fixed
    /// route is off.
    public @Nullable String lockedSurvivor(Brand brand) {
        if (!brand.supportsLockedRoute()) {
            return null;
        }
        Entry entry = get(brand);
        return entry.lockedRoute() ? entry.survivor() : null;
    }

    /// Every brand currently publishing a fixed route, as the runtime needs it
    /// at boot.
    ///
    /// @return brand → survivor id, in enum order
    public Map<Brand, String> lockedSurvivors() {
        Map<Brand, String> survivors = new LinkedHashMap<>();
        for (Brand brand : Brand.values()) {
            String survivor = lockedSurvivor(brand);
            if (survivor != null) {
                survivors.put(brand, survivor);
            }
        }
        return survivors;
    }

    /// Writes one brand's policy. Validation lives here so the HTTP layer and
    /// any future caller cannot persist an impossible combination.
    ///
    /// @throws IllegalArgumentException when the entry contradicts itself
    /// @throws IOException when the file cannot be written
    public synchronized void set(Brand brand, Entry entry) throws IOException {
        String survivor = entry.survivor() == null ? null : entry.survivor().trim();
        if (survivor != null && survivor.isEmpty()) {
            survivor = null;
        }
        if (entry.singleInstance() && !brand.supportsSingleInstance()) {
            throw new IllegalArgumentException(
                    "singleInstance is not supported for " + brand.id());
        }
        if (entry.lockedRoute() && !brand.supportsLockedRoute()) {
            throw new IllegalArgumentException(
                    "lockedRoute is only available for octop and opencode");
        }
        if (entry.lockedRoute() && (!entry.singleInstance() || survivor == null)) {
            throw new IllegalArgumentException("lockedRoute requires singleInstance and a survivor");
        }
        String nodeRuntime = entry.nodeRuntime() == null ? null : entry.nodeRuntime().trim();
        if (nodeRuntime != null && nodeRuntime.isEmpty()) {
            nodeRuntime = null;
        }
        if (nodeRuntime != null
                && org.jackhuang.hmcl.dsh.NodeSelection.parse(nodeRuntime).kind()
                        == org.jackhuang.hmcl.dsh.NodeSelection.Kind.INVALID) {
            throw new IllegalArgumentException("unknown nodeRuntime selector: " + nodeRuntime);
        }
        Entry normalized = normalize(brand, new Entry(entry.singleInstance(), survivor,
                entry.lockedRoute(), entry.sourceBuild(), nodeRuntime, entry.piFrontend()));
        Map<String, Entry> all = load();
        all.put(brand.id(), normalized);
        write(all);
    }

    /// Drops fields the brand does not offer and combinations that do not make
    /// sense (a survivor with single-instance off, a fixed route without one).
    private static Entry normalize(Brand brand, Entry entry) {
        boolean single = entry.singleInstance() && brand.supportsSingleInstance();
        boolean locked = single && entry.lockedRoute() && brand.supportsLockedRoute();
        String survivor = single ? entry.survivor() : null;
        return new Entry(single, survivor, locked, entry.sourceBuild(), entry.nodeRuntime(),
                brand == Brand.PI_WEB ? entry.piFrontend() : "agegr");
    }

    private Map<String, Entry> load() {
        Map<String, Entry> entries = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return entries;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(text).getAsJsonObject();
            for (String id : root.keySet()) {
                if (!root.get(id).isJsonObject()) {
                    continue;
                }
                JsonObject object = root.getAsJsonObject(id);
                String survivor = object.has("survivor") && object.get("survivor").isJsonPrimitive()
                        ? object.get("survivor").getAsString()
                        : null;
                String nodeRuntime = object.has("nodeRuntime") && object.get("nodeRuntime").isJsonPrimitive()
                        ? object.get("nodeRuntime").getAsString()
                        : null;
                // A pre-release Studio policy always carried the removed
                // `testMode` key, and the old page wrote `singleInstance:false`
                // for it because the switch did not exist yet. That was not a
                // choice to run multiple workspaces; the formal default is on.
                // New writes drop `testMode`, so an explicit off chosen in the
                // current UI is honoured.
                boolean legacyStudio = Brand.STUDIO.id().equals(id) && object.has("testMode");
                String piFrontend = object.has("piFrontend") && object.get("piFrontend").isJsonPrimitive()
                        ? object.get("piFrontend").getAsString() : "agegr";
                entries.put(id, new Entry(
                        legacyStudio || bool(object, "singleInstance"),
                        survivor == null || survivor.isBlank() ? null : survivor,
                        legacyStudio ? false : bool(object, "lockedRoute"),
                        bool(object, "sourceBuild"),
                        nodeRuntime == null || nodeRuntime.isBlank() ? null : nodeRuntime,
                        ("agegr".equals(piFrontend) || "legacy".equals(piFrontend) || "desktop".equals(piFrontend)) ? piFrontend : "agegr"));
            }
        } catch (RuntimeException | IOException e) {
            LOG.warning("Could not read " + file + "; using default brand policy", e);
        }
        return entries;
    }

    private static boolean bool(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive()
                && object.get(key).getAsBoolean();
    }

    private void write(Map<String, Entry> entries) throws IOException {
        Files.createDirectories(file.getParent());
        JsonObject root = new JsonObject();
        for (Map.Entry<String, Entry> item : entries.entrySet()) {
            Entry entry = item.getValue();
            JsonObject object = new JsonObject();
            object.addProperty("singleInstance", entry.singleInstance());
            if (entry.survivor() == null) {
                object.add("survivor", null);
            } else {
                object.addProperty("survivor", entry.survivor());
            }
            object.addProperty("lockedRoute", entry.lockedRoute());
            object.addProperty("sourceBuild", entry.sourceBuild());
            if (item.getKey().equals(Brand.PI_WEB.id())) {
                object.addProperty("piFrontend", entry.piFrontend());
            }
            if (entry.nodeRuntime() == null) {
                object.add("nodeRuntime", null);
            } else {
                object.addProperty("nodeRuntime", entry.nodeRuntime());
            }
            root.add(item.getKey(), object);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
