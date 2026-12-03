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

import org.jackhuang.hmcl.util.platform.Executables;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/// The machine profile the ComfyUI picker is gated on: what GPUs exist, which
/// backends they imply, and which runtime the manifest should preselect.
///
/// The rule is "best effort, never fabricate": `nvidia-smi` is optional, sysfs
/// is optional, and a host with neither reports no GPU and falls back to CPU.
/// Every mapping decision lives in [#fromSamples] so it can be tested without
/// the hardware, and so an operator can explain a recommendation by looking at
/// one method.
@NotNullByDefault
public final class ComfyHardware {

    /// The hardware tags a component may declare, in probe priority order.
    public static final List<String> TAGS = List.of("nvidia", "amd", "apple", "intel", "cpu");

    private static final Map<String, String> LABELS = Map.of(
            "nvidia", "NVIDIA GPU",
            "amd", "AMD GPU",
            "apple", "Apple GPU",
            "intel", "Intel GPU",
            "cpu", "CPU");

    private static final Map<String, String> VENDOR_TAGS = Map.of(
            "nvidia", "nvidia",
            "amd", "amd",
            "ati", "amd",
            "apple", "apple",
            "intel", "intel");

    private static final long CACHE_MS = 30_000;
    private static volatile @Nullable Probe cachedProbe;

    private ComfyHardware() {
    }

    /// One GPU as the picker shows it.
    ///
    /// @param name     the marketing name, or a generic label when sysfs only
    ///                 reports a vendor id
    /// @param vendor   `NVIDIA`, `AMD`, `Apple` or `Intel`
    /// @param driver   driver / OS version, or an empty string when unknown
    /// @param memoryMb total VRAM in MiB, or `0` when unknown (Apple unified
    ///                 memory is deliberately not invented)
    public record Gpu(String name, String vendor, String driver, long memoryMb) {
        public Gpu {
            name = name == null || name.isBlank() ? "GPU" : name;
            vendor = vendor == null ? "" : vendor;
            driver = driver == null ? "" : driver;
        }
    }

    /// What one probe found.
    ///
    /// @param os                 `linux`, `windows`, `macos` or `other`
    /// @param arch               the JVM's `os.arch`
    /// @param gpus               detected GPUs, possibly empty
    /// @param backends           available hardware tags, always ending in `cpu`
    /// @param recommendedRuntime the runtime id the picker should start from
    /// @param note               a human sentence when no GPU was found
    public record Profile(String os, String arch, List<Gpu> gpus, List<String> backends,
                          String recommendedRuntime, String note) {
        public Profile {
            os = os == null ? "other" : os;
            arch = arch == null ? "" : arch;
            gpus = gpus == null ? List.of() : List.copyOf(gpus);
            backends = backends == null ? List.of("cpu") : List.copyOf(backends);
            recommendedRuntime = recommendedRuntime == null ? "runtime.cpu" : recommendedRuntime;
            note = note == null ? "" : note;
        }

        /// @param hardware the component's tags
        /// @return whether at least one tag is available on this machine
        public boolean supports(Collection<String> hardware) {
            for (String tag : hardware) {
                if (backends.contains(tag)) {
                    return true;
                }
            }
            return false;
        }

        /// @param hardware the component's tags
        /// @return the reason shown in the disabled row's tooltip
        public String incompatibleReason(Collection<String> hardware) {
            List<String> needed = new ArrayList<>();
            for (String tag : hardware) {
                if (!backends.contains(tag)) {
                    needed.add(LABELS.getOrDefault(tag, tag));
                }
            }
            if (needed.isEmpty()) {
                return "与当前硬件不兼容";
            }
            return "需要 " + String.join(" / ", needed) + "；本机未检测到该硬件";
        }
    }

    /// @param tag a hardware tag
    /// @return the label used in "需要 …" reasons
    public static String tagLabel(String tag) {
        return LABELS.getOrDefault(tag, tag);
    }

    /// @param runtimeId a runtime component id
    /// @return the hardware tag that runtime provides, or `null`
    public static String runtimeBackend(String runtimeId) {
        if (runtimeId.startsWith("runtime.cuda")) {
            return "nvidia";
        }
        return switch (runtimeId) {
            case "runtime.rocm6" -> "amd";
            case "runtime.apple-mps" -> "apple";
            case "runtime.xpu" -> "intel";
            case "runtime.cpu" -> "cpu";
            default -> null;
        };
    }

    /// Probes the host, cached for thirty seconds so opening the picker twice
    /// does not spawn `nvidia-smi` twice.
    ///
    /// @return the profile
    public static Profile probe() {
        Probe cache = cachedProbe;
        long now = System.currentTimeMillis();
        if (cache != null && now - cache.at() < CACHE_MS) {
            return cache.profile();
        }
        synchronized (ComfyHardware.class) {
            cache = cachedProbe;
            now = System.currentTimeMillis();
            if (cache != null && now - cache.at() < CACHE_MS) {
                return cache.profile();
            }
            Profile profile = detect();
            cachedProbe = new Probe(now, profile);
            return profile;
        }
    }

    /// Builds a profile from raw samples. This is the whole mapping: GPU
    /// vendors → hardware tags → recommended runtime.
    ///
    /// @param os    `linux`, `windows`, `macos` or anything else
    /// @param arch  the JVM architecture
    /// @param gpus  detected GPUs
    /// @return the profile
    static Profile fromSamples(String os, String arch, List<Gpu> gpus) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (Gpu gpu : gpus) {
            String tag = VENDOR_TAGS.get(gpu.vendor().toLowerCase(Locale.ROOT));
            if (tag != null) {
                tags.add(tag);
            }
        }
        if ("macos".equals(os)) {
            tags.add("apple");
        }
        tags.add("cpu");

        String runtime;
        if (tags.contains("nvidia")) {
            runtime = "runtime." + (nvidiaDriverMajor(gpus) >= 560 ? "cuda126" : "cuda124");
        } else if (tags.contains("amd")) {
            runtime = "runtime.rocm6";
        } else if (tags.contains("apple")) {
            runtime = "runtime.apple-mps";
        } else if (tags.contains("intel")) {
            runtime = "runtime.xpu";
        } else {
            runtime = "runtime.cpu";
        }
        String note = gpus.isEmpty()
                ? "未检测到独立 GPU；清单默认按 CPU 运行时，生成会明显更慢。"
                : "";
        return new Profile(os, arch, gpus, new ArrayList<>(tags), runtime, note);
    }

    private static Profile detect() {
        String os = osName();
        String arch = System.getProperty("os.arch", "");
        List<Gpu> gpus = new ArrayList<>(nvidiaGpus());
        if ("linux".equals(os)) {
            gpus.addAll(drmGpus());
        } else if ("macos".equals(os) && gpus.isEmpty()) {
            boolean appleSilicon = arch.toLowerCase(Locale.ROOT).contains("aarch64")
                    || arch.toLowerCase(Locale.ROOT).contains("arm");
            gpus.add(new Gpu(appleSilicon ? "Apple Silicon" : "Mac GPU", "Apple",
                    System.getProperty("os.version", ""), 0));
        }
        return fromSamples(os, arch, dedupe(gpus));
    }

    private static List<Gpu> dedupe(List<Gpu> gpus) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<Gpu> result = new ArrayList<>();
        for (Gpu gpu : gpus) {
            String key = gpu.vendor() + "\u0000" + gpu.name() + "\u0000" + gpu.memoryMb();
            if (seen.add(key)) {
                result.add(gpu);
            }
        }
        return result;
    }

    private static long nvidiaDriverMajor(List<Gpu> gpus) {
        for (Gpu gpu : gpus) {
            if ("NVIDIA".equalsIgnoreCase(gpu.vendor())) {
                String driver = gpu.driver();
                int dot = driver.indexOf('.');
                String major = dot > 0 ? driver.substring(0, dot) : driver;
                try {
                    return Long.parseLong(major);
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static String osName() {
        String raw = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (raw.contains("win")) {
            return "windows";
        }
        if (raw.contains("mac") || raw.contains("darwin")) {
            return "macos";
        }
        if (raw.contains("linux")) {
            return "linux";
        }
        return "other";
    }

    /// `nvidia-smi --query-gpu=...` in one spawn. Absence of the binary is not
    /// an error: it is the normal answer on a CPU-only host.
    private static List<Gpu> nvidiaGpus() {
        if (Executables.resolve("nvidia-smi").isEmpty()) {
            return List.of();
        }
        Process process = null;
        try {
            process = new ProcessBuilder(
                    Executables.resolve("nvidia-smi").map(Path::toString).orElse("nvidia-smi"),
                    "--query-gpu=name,driver_version,memory.total",
                    "--format=csv,noheader,nounits")
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return List.of();
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            List<Gpu> gpus = new ArrayList<>();
            for (String line : output.split("\\R")) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] parts = trimmed.split(",", 3);
                if (parts.length < 2) {
                    continue;
                }
                long memory = 0;
                if (parts.length >= 3) {
                    try {
                        memory = Long.parseLong(parts[2].strip());
                    } catch (NumberFormatException ignored) {
                        memory = 0;
                    }
                }
                gpus.add(new Gpu(parts[0].strip(), "NVIDIA", parts[1].strip(), memory));
            }
            return gpus;
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return List.of();
        } finally {
            if (process != null) {
                process.destroyForcibly();
            }
        }
    }

    /// AMD / Intel GPUs from DRM sysfs. Their names are not reliably exposed,
    /// so a generic label plus the vendor id is what the picker gets; the
    /// vendor is what the hardware gate actually needs.
    private static List<Gpu> drmGpus() {
        Path root = Path.of("/sys/class/drm");
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Gpu> gpus = new ArrayList<>();
        try (Stream<Path> cards = Files.list(root)) {
            for (Path card : cards.filter(Files::isDirectory).toList()) {
                String name = card.getFileName().toString();
                if (!name.matches("card\\d+")) {
                    continue;
                }
                Path device = card.resolve("device");
                String vendor = readText(device.resolve("vendor"));
                String tag = vendor == null ? null : VENDOR_TAGS.get(vendor.trim().toLowerCase(Locale.ROOT));
                if (!"amd".equals(tag) && !"intel".equals(tag)) {
                    continue;
                }
                String product = readText(device.resolve("product_name"));
                String label = product != null ? product.strip()
                        : "amd".equals(tag) ? "AMD GPU" : "Intel GPU";
                String driver = "amd".equals(tag)
                        ? firstNonBlank(readText(Path.of("/sys/module/amdgpu/version")),
                        readText(Path.of("/sys/module/amdgpu/parameters/ip_block_mask")))
                        : firstNonBlank(readText(Path.of("/sys/module/i915/version")),
                        readText(Path.of("/sys/module/xe/version")));
                long memoryMb = readBytes(device.resolve("mem_info_vram_total")) / (1024L * 1024L);
                gpus.add(new Gpu(label, "amd".equals(tag) ? "AMD" : "Intel", driver, memoryMb));
            }
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
        return gpus;
    }

    private static @Nullable String readText(Path path) {
        try {
            return Files.isReadable(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String firstNonBlank(@Nullable String first, @Nullable String second) {
        if (first != null && !first.isBlank()) {
            return first.strip();
        }
        return second != null ? second.strip() : "";
    }

    private static long readBytes(Path path) {
        String text = readText(path);
        if (text == null) {
            return 0;
        }
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private record Probe(long at, Profile profile) {
    }
}
