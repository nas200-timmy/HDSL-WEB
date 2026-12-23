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
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.web.transcode.TranscodeModule;
import org.jackhuang.hmcl.web.transcode.command.CommandBuilder;
import org.jackhuang.hmcl.web.transcode.preset.TranscodePreset;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegCatalog;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Shared preset merging, preview and ffmpeg runtime summary helpers. */
final class TranscodePresets {

    private TranscodePresets() {
    }

    /**
     * Resolves a preset for a tool call: starts from presetId (or default preset)
     * and overlays `overrides` (field -> value). Explicit `preset` object replaces
     * the whole preset. Always validates the resulting preset.
     */
    static TranscodePreset resolve(TranscodeModule m, JsonObject args) {
        TranscodePreset preset;
        String presetId = TranscodeInspectTool.str(args, "presetId");
        if (args.has("preset") && args.get("preset").isJsonObject()) {
            preset = TranscodeInspectTool.GSON.fromJson(args.getAsJsonObject("preset"), TranscodePreset.class);
        } else if (presetId != null && !presetId.isBlank()) {
            preset = m.presets().get(presetId)
                    .orElseThrow(() -> new IllegalArgumentException("preset not found: " + presetId))
                    .preset().copy();
        } else {
            // 未给预设时取首个内置预设作基底（如 h264-quality），再通过 overrides 定制。
            String firstId = m.presets().list().isEmpty() ? null : m.presets().list().get(0).id();
            preset = (firstId != null
                    ? m.presets().get(firstId).map(e -> e.preset().copy()).orElseGet(TranscodePreset::new)
                    : new TranscodePreset());
        }
        if (args.has("overrides") && args.get("overrides").isJsonObject()) {
            JsonObject base = TranscodeInspectTool.GSON.toJsonTree(preset).getAsJsonObject();
            for (Map.Entry<String, JsonElement> e : args.getAsJsonObject("overrides").entrySet()) {
                base.add(e.getKey(), e.getValue());
            }
            preset = TranscodeInspectTool.GSON.fromJson(base, TranscodePreset.class);
        }
        if (preset == null) throw new IllegalArgumentException("preset resolved to null");
        preset.validate();
        return preset;
    }

    static JsonObject preview(TranscodeModule m, JsonObject args) throws Exception {
        TranscodePreset preset = resolve(m, args);
        String inputStr = TranscodeInspectTool.str(args, "input");
        if (inputStr == null || inputStr.isBlank()) inputStr = TranscodeInspectTool.str(args, "path");
        boolean placeholder = inputStr == null || inputStr.isBlank();
        Path input;
        Path output;
        Path chapters = null;
        Path subtitle = null;
        if (placeholder) {
            input = Path.of("<input>");
            output = Path.of("<output>");
        } else {
            input = m.media().resolve(m.mediaRoot(), inputStr);
            String requestedDir = TranscodeInspectTool.str(args, "outputDir");
            Path outputDir;
            if (requestedDir != null && !requestedDir.isBlank()) {
                outputDir = m.media().resolveForWrite(m.mediaRoot(), requestedDir);
            } else if (preset.outputDir != null && !preset.outputDir.isBlank()) {
                outputDir = m.media().resolveForWrite(m.mediaRoot(), preset.outputDir);
            } else {
                outputDir = input.getParent();
            }
            output = CommandBuilder.outputPath(preset, input, outputDir);
            chapters = preset.chaptersFile == null || preset.chaptersFile.isBlank()
                    ? null : m.media().resolve(m.mediaRoot(), preset.chaptersFile);
            subtitle = preset.subtitleFile == null || preset.subtitleFile.isBlank()
                    ? null : m.media().resolve(m.mediaRoot(), preset.subtitleFile);
        }
        List<List<String>> passes = CommandBuilder.buildPasses(preset, input, output, chapters, subtitle);
        JsonArray argsOut = new JsonArray();
        for (String a : passes.get(passes.size() - 1)) argsOut.add(a);
        JsonObject result = new JsonObject();
        result.addProperty("input", input.toString());
        result.addProperty("output", output.toString());
        result.addProperty("outputExists", !placeholder && java.nio.file.Files.exists(output));
        result.add("args", argsOut);
        result.addProperty("command", passes.size() == 1
                ? CommandBuilder.display(passes.get(0))
                : "# pass 1\n" + CommandBuilder.display(passes.get(0)) + "\n\n# pass 2\n" + CommandBuilder.display(passes.get(1)));
        result.add("resolvedPreset", TranscodeInspectTool.GSON.toJsonTree(preset));
        return result;
    }

    static JsonObject runtimeSummary(TranscodeModule m) {
        JsonObject out = new JsonObject();
        var loc = m.runtime().resolution();
        JsonObject active = new JsonObject();
        active.addProperty("kind", loc.kind());
        active.addProperty("id", loc.id());
        active.addProperty("ffmpeg", loc.ffmpeg() != null ? loc.ffmpeg().toString() : null);
        active.addProperty("version", m.runtime().info().version());
        active.addProperty("defaultPreference", m.config().transcode.defaultRuntime);
        out.add("activeRuntime", active);

        JsonArray installed = new JsonArray();
        for (var in : m.runtimeManager().installed()) {
            JsonObject row = new JsonObject();
            row.addProperty("id", in.id());
            row.addProperty("version", in.runtime().version);
            row.addProperty("current", in.current());
            row.addProperty("source", in.runtime().source);
            row.addProperty("catalogId", in.runtime().catalogId);
            row.addProperty("directory", in.directory().toString());
            installed.add(row);
        }
        out.add("installed", installed);

        JsonArray jobs = new JsonArray();
        for (var j : m.installer().jobs()) {
            JsonObject row = new JsonObject();
            row.addProperty("id", j.id);
            row.addProperty("kind", j.kind);
            row.addProperty("state", j.state.name());
            row.addProperty("progress", j.progress);
            row.addProperty("message", j.message);
            row.addProperty("error", j.error);
            jobs.add(row);
        }
        out.add("recentInstallJobs", jobs);
        out.addProperty("nextStepHint", "需要安装/切换时：用 transcode_manage 的 ffmpeg_install / ffmpeg_select（需要 root:system 授权）。");
        return out;
    }

    static JsonObject catalogBrief(TranscodeModule m) {
        JsonObject out = new JsonObject();
        JsonArray arr = new JsonArray();
        String hostArch = m.runtimeManager().catalog() != null ? "" : "";
        for (FfmpegCatalog.Entry entry : m.runtimeManager().catalog().entries()) {
            if (!"binary".equals(entry.kind())) continue;
            JsonObject row = new JsonObject();
            row.addProperty("id", entry.id());
            row.addProperty("os", entry.os());
            row.addProperty("arch", entry.arch());
            row.addProperty("libc", entry.libc());
            row.addProperty("version", entry.ffmpegVersion());
            arr.add(row);
        }
        out.add("binaryCatalog", arr);
        return out;
    }

    static @Nullable String emptyToNull(@Nullable String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
