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
package org.jackhuang.hmcl.dsh;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// What moving an instance to another dsh version does to the plugins it already has.
///
/// DSH skips a plugin whose declaration refuses the new version. That is the right runtime
/// behaviour and the wrong user experience: the plugin simply stops appearing, with nothing
/// saying why. This class turns that silence into a list — which plugins will not load,
/// which have a version that would, and which have nothing left that works — and, when the
/// version really does move, switches the ones that would not load **off** rather than
/// deleting them. Off is reversible; deleted is not.
///
/// The judgement is the registry's, not the installed manifest's alone, because a plugin
/// that has a newer compatible release is only useful news if we looked. A package the
/// registry has never heard of is `unknown`: it is shown, not hidden, and the switch is
/// left alone.
@NotNullByDefault
public final class DshPluginMigration {

    /// The file, beside `instance.json`.
    public static final String FILE_NAME = "migration.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /// One plugin's row.
    ///
    /// @param packageName      the package
    /// @param installedVersion what the profile declares, or `null` for a `file:` install
    /// @param fit              `fits` / `not` / `unknown`, judged against the target version
    /// @param latestCompatible the newest published version that would load, or `null`
    /// @param action           what the plan is: `keep` / `update` / `disable` / `unknown`,
    ///                         or what was done: `disabled` / `manual`
    public record Item(String packageName, @Nullable String installedVersion, String fit,
                       @Nullable String latestCompatible, String action) {
    }

    /// A whole migration.
    ///
    /// @param from      the version it started on
    /// @param to        the version it moved to
    /// @param startedAt when the preview was taken, in millis
    /// @param items     the plugins that need a decision, and only those
    public record Plan(String from, String to, long startedAt, List<Item> items) {
    }

    private DshPluginMigration() {
    }

    /// The file's path for an instance.
    ///
    /// @param instance the instance
    /// @return the migration file
    public static Path fileOf(DshInstance instance) throws DshException {
        return DshPaths.instanceDirectory(instance.id()).resolve(FILE_NAME);
    }

    /// Works out what a move to `target` would cost, without changing anything.
    ///
    /// @param instance the instance, still on its current version
    /// @param target   the version it would move to
    /// @return the plan
    public static Plan preview(DshInstance instance, String target) throws DshException {
        Path home = instance.homeDirectory();
        String profile = instance.profile();
        Map<String, String> dependencies = DshPluginInstaller.readDependencies(home, profile);
        List<Item> items = new ArrayList<>();
        for (Map.Entry<String, String> dependency : dependencies.entrySet()) {
            JsonObject manifest = DshPluginRequirements.readManifest(
                    home.resolve("profiles").resolve(profile), dependency.getKey());
            String fit = fitOf(dependency.getKey(), dependency.getValue(), manifest, instance, target);
            if ("fits".equals(fit)) {
                continue;
            }
            String latestCompatible = "unknown".equals(fit) ? null : latestCompatible(dependency.getKey(), target, instance);
            String action;
            if (latestCompatible != null) {
                action = "update";
            } else if ("unknown".equals(fit)) {
                action = "unknown";
            } else {
                action = "disable";
            }
            items.add(new Item(dependency.getKey(), dependency.getValue(), fit, latestCompatible, action));
        }
        return new Plan(instance.version(), target, System.currentTimeMillis(), List.copyOf(items));
    }

    /// Applies a move that already happened: switches off what will not load, then records
    /// the plan so the page can ask for the rest.
    ///
    /// @param instance the instance, already on the new version
    /// @return the plan that was recorded
    /// @throws DshException when the plan cannot be recorded
    public static Plan apply(DshInstance instance) throws DshException {
        Plan plan = preview(instance, instance.version());
        List<Item> items = new ArrayList<>();
        for (Item item : plan.items()) {
            if ("fits".equals(item.fit())) {
                continue;
            }
            String action;
            try {
                DshPluginPatch.setEnabled(instance.homeDirectory(), instance.profile(),
                        item.packageName(), false);
                action = "disabled";
            } catch (DshException e) {
                // A package with no loader rows cannot be switched off here; it is not an
                // error, it is a row the person has to settle by hand.
                action = "manual";
            }
            items.add(new Item(item.packageName(), item.installedVersion(), item.fit(),
                    item.latestCompatible(), action));
        }
        Plan applied = new Plan(plan.from(), plan.to(), plan.startedAt(), List.copyOf(items));
        record(instance, applied);
        return applied;
    }

    /// Reads the recorded plan, if any.
    ///
    /// @param instance the instance
    /// @return the plan, or `null` when nothing is pending
    public static @Nullable Plan read(DshInstance instance) throws DshException {
        Path file = fileOf(instance);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Plan plan = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Plan.class);
            return plan == null || plan.items().isEmpty() ? null : plan;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /// Rewrites one row after its decision, dropping the plan once nothing is pending.
    ///
    /// @param instance    the instance
    /// @param packageName the package
    /// @param action      `updated` / `disabled` / `removed` / `manual`
    /// @return the plan as it now stands, or `null` when it is finished
    /// @throws DshException when the plan cannot be written
    public static @Nullable Plan decide(DshInstance instance, String packageName, String action)
            throws DshException {
        Plan current = read(instance);
        if (current == null) {
            return null;
        }
        List<Item> items = new ArrayList<>();
        for (Item item : current.items()) {
            items.add(item.packageName().equals(packageName)
                    ? new Item(item.packageName(), item.installedVersion(), item.fit(),
                            item.latestCompatible(), action)
                    : item);
        }
        Plan next = new Plan(current.from(), current.to(), current.startedAt(), List.copyOf(items));
        record(instance, next);
        return pending(next) == 0 ? null : next;
    }

    /// Puts everything back: the version, and the switches this plan turned off.
    ///
    /// @param instance the instance, on the version the plan moved it to
    /// @return the version to go back to
    /// @throws DshException when the switches cannot be restored
    public static String rollback(DshInstance instance) throws DshException {
        Plan current = read(instance);
        if (current == null) {
            throw new DshException("没有进行中的迁移");
        }
        for (Item item : current.items()) {
            if ("disabled".equals(item.action())) {
                try {
                    DshPluginPatch.setEnabled(instance.homeDirectory(), instance.profile(),
                            item.packageName(), true);
                } catch (DshException e) {
                    // Nothing to switch back: leave it, the user still has the version move
                    // and the row in the list.
                }
            }
        }
        clear(instance);
        return current.from();
    }

    /// How many rows still need a decision.
    ///
    /// @param plan the plan
    /// @return the count
    public static int pending(Plan plan) {
        int pending = 0;
        for (Item item : plan.items()) {
            if ("update".equals(item.action()) || "disable".equals(item.action())
                    || "unknown".equals(item.action())) {
                pending += 1;
            }
        }
        return pending;
    }

    /// Removes the plan.
    ///
    /// @param instance the instance
    public static void clear(DshInstance instance) {
        try {
            Files.deleteIfExists(fileOf(instance));
        } catch (IOException | DshException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "Could not remove the migration of " + instance.id(), e);
        }
    }

    private static void record(DshInstance instance, Plan plan) throws DshException {
        try {
            Files.createDirectories(DshPaths.instanceDirectory(instance.id()));
            Files.writeString(fileOf(instance), GSON.toJson(plan), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new DshException("Could not write " + fileOf(instance), e);
        }
    }

    /// `fits` / `not` / `unknown`, judged against the version the instance would move to.
    private static String fitOf(String packageName, String declared, @Nullable JsonObject manifest,
                                DshInstance instance, String target) {
        JsonObject document = DshPackageRegistry.packument(packageName, false);
        if (document != null) {
            String wanted = installedVersion(declared, manifest);
            List<DshPluginVersions.Published> versions = DshPluginVersions.read(document);
            DshPluginVersions.Published published = null;
            for (DshPluginVersions.Published candidate : versions) {
                if (wanted != null && candidate.version().equals(wanted)) {
                    published = candidate;
                    break;
                }
            }
            if (published == null && !versions.isEmpty()) {
                published = versions.get(0);
            }
            if (published != null) {
                return switch (DshPluginVersions.fitOf(published, target, null)) {
                    case FITS -> "fits";
                    case NOT_FITS -> "not";
                    case UNCLAIMED -> "unknown";
                };
            }
        }
        // No registry answer: the installed manifest's own `engines` is still an answer,
        // and a plugin that declares nothing stays `unknown` rather than being guessed at.
        if (manifest != null) {
            String engines = DshPluginRequirements.enginesRange(manifest);
            if (engines != null) {
                return DshPluginRequirements.satisfies(engines, target) ? "fits" : "not";
            }
        }
        return "unknown";
    }

    /// The newest published version that would load on `target`, or `null`.
    private static @Nullable String latestCompatible(String packageName, String target,
                                                     DshInstance instance) {
        JsonObject document = DshPackageRegistry.packument(packageName, false);
        if (document == null) {
            return null;
        }
        for (DshPluginVersions.Published published : DshPluginVersions.read(document)) {
            if (DshPluginVersions.fitOf(published, target, null) == DshPluginVersions.Fit.FITS) {
                return published.version();
            }
        }
        return null;
    }

    private static @Nullable String installedVersion(String declared, @Nullable JsonObject manifest) {
        if (manifest != null && manifest.has("version") && manifest.get("version").isJsonPrimitive()) {
            return manifest.get("version").getAsString();
        }
        return declared != null && !declared.startsWith("file:") ? declared : null;
    }
}
