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

import com.google.gson.GsonBuilder;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;

/// Writes the resolved component list back into the instance:
/// `<instance home>/components.json`.
///
/// This is the first half of "install the selected components": the file is a
/// durable record of what the user asked for, the hardware it was resolved
/// against, and the exact order the real installer will use. The current
/// endpoint stops here and marks the file `pending`, because the actual
/// downloads are the existing ComfyUI install flow's job — the same
/// `BrandInstaller.installComfy` path that already owns torch/venv/uv. A later
/// installer can pick the file up without guessing.
@NotNullByDefault
public final class ComfyInstaller {

    /// The manifest file's name inside the instance home.
    public static final String FILE_NAME = "components.json";

    /// The status written before any component bytes are downloaded.
    public static final String STATUS_PENDING = "pending";

    private static final com.google.gson.Gson PRETTY = new GsonBuilder()
            .setPrettyPrinting()
            .serializeNulls()
            .create();

    private ComfyInstaller() {
    }

    /// The hardware section of the record: enough to explain later why a
    /// component was offered, without asking the machine again.
    ///
    /// @param os                 operating system id
    /// @param arch               JVM architecture
    /// @param gpus               detected GPUs
    /// @param backends           available hardware tags
    /// @param recommendedRuntime the runtime the probe recommended
    /// @param note               probe caveat, empty when a GPU was found
    public record Hardware(String os, String arch, List<ComfyHardware.Gpu> gpus,
                           List<String> backends, String recommendedRuntime, String note) {
        public Hardware {
            gpus = List.copyOf(gpus);
            backends = List.copyOf(backends);
        }

        static Hardware of(ComfyHardware.Profile profile) {
            return new Hardware(profile.os(), profile.arch(), profile.gpus(),
                    profile.backends(), profile.recommendedRuntime(), profile.note());
        }
    }

    /// The file's shape. Field names are the contract the panel reads; the
    /// `pending` status is what a later installer flips after a run.
    ///
    /// @param schema          manifest schema this record was resolved against
    /// @param manifestUpdated the manifest's own `updated` date
    /// @param status          `pending` in this build
    /// @param instanceId      the ComfyUI instance id
    /// @param brand           always `comfy`
    /// @param comfyVersion    the ComfyUI release the instance runs
    /// @param installedAt     epoch milliseconds of the write
    /// @param installedAtIso  the same instant as ISO-8601
    /// @param selected        ids the user checked
    /// @param resolved        closure after dependency expansion
    /// @param totalMb         approximate installed size
    /// @param hardware        the profile the plan was resolved against
    /// @param components      resolved components in install order
    /// @param order           the install order as ids
    public record Snapshot(int schema, String manifestUpdated, String status, String instanceId,
                           String brand, String comfyVersion, long installedAt,
                           String installedAtIso, List<String> selected, List<String> resolved,
                           long totalMb, Hardware hardware, List<ComfyPlan.Item> components,
                           List<String> order) {
        public Snapshot {
            selected = List.copyOf(selected);
            resolved = List.copyOf(resolved);
            components = List.copyOf(components);
            order = List.copyOf(order);
        }
    }

    /// Writes `<home>/components.json` atomically.
    ///
    /// @param home     the instance's `home/` directory
    /// @param instance the instance the file belongs to
    /// @param manifest the manifest the plan was resolved against
    /// @param plan     a plan that is [#ComfyPlan.Result.ok()]
    /// @param hardware the probed profile
    /// @return the file written
    /// @throws IOException when the directory or file cannot be written
    public static Path write(Path home, BrandInstance instance, ComfyManifest manifest,
                             ComfyPlan.Result plan, ComfyHardware.Profile hardware)
            throws IOException {
        long now = System.currentTimeMillis();
        Snapshot snapshot = new Snapshot(manifest.schema(), manifest.updated(),
                STATUS_PENDING, instance.id(), Brand.COMFY.id(), instance.version(), now,
                Instant.ofEpochMilli(now).toString(), plan.requested(), plan.closure(),
                plan.totalMb(), Hardware.of(hardware), plan.items(), plan.order());
        Files.createDirectories(home);
        Path target = home.resolve(FILE_NAME);
        Path temporary = home.resolve(FILE_NAME + ".tmp");
        Files.writeString(temporary, PRETTY.toJson(snapshot) + "\n", StandardCharsets.UTF_8);
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }
}
