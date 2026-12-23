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
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.web.transcode.TranscodeConsent;
import org.jackhuang.hmcl.web.transcode.TranscodeModule;
import org.jackhuang.hmcl.web.transcode.TranscodeTerms;
import org.jackhuang.hmcl.web.transcode.preset.TranscodePreset;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Mutating half of the panel transcode tools: queue submission and control, preset
 * saving, merge/mux/extract tools, and lifecycle management of the panel-managed
 * FFmpeg runtime (install via binary / system package / source build, select,
 * rollback, cancel install, wait for install).
 */
@NotNullByDefault
final class TranscodeManageTool implements Tool {

    /** Actions that install or switch the underlying FFmpeg runtime (root:system scope). */
    static final Set<String> ROOT_ACTIONS = Set.of(
            "ffmpeg_install", "ffmpeg_select", "ffmpeg_rollback", "ffmpeg_cancel_install");

    static final Set<String> ALL_ACTIONS = Set.of(
            "enable", "submit", "queue", "preset_save", "tools",
            "ffmpeg_install", "ffmpeg_select", "ffmpeg_rollback",
            "ffmpeg_cancel_install", "ffmpeg_wait");

    @Override
    public String name() {
        return "transcode_manage";
    }

    @Override
    public String description() {
        return "Manage the panel's transcoding queue, custom presets, media tools and the panel-managed FFmpeg "
                + "runtime. Inspect first with transcode_inspect (preview/probe/queue). Actions: "
                + "enable (enable transcode feature so queue runs); "
                + "submit (enqueue files: input or inputs[] relative to media root, optional presetId + overrides "
                + "object and outputDir — batch supported, auto-enables feature if needed); "
                + "queue (action2 or queueAction: start/start_all/pause/resume/retry/cancel/remove/clear_finished/"
                + "start_queue/pause_queue/sync_preset, with id or ids[], and presetId+overrides for sync_preset); "
                + "preset_save (save a user preset with name + overrides); "
                + "tools (tool=merge with inputs[]+output, mux with input+tracks/files+output, or extract with input+"
                + "extractType/index+output); "
                + "ffmpeg_install (mode=auto [pinned binary], package [system package manager, fallback when "
                + "binaries lack features], source or full-source [compile from source], artifact [catalog id], "
                + "custom [url+sha256], optional features[], major, compiler, waitSeconds default 120 to wait for "
                + "completion); ffmpeg_select (target: 'system', 'auto', or an installed runtime id — switch the "
                + "FFmpeg used by the queue); ffmpeg_rollback (roll back to previous managed FFmpeg); "
                + "ffmpeg_cancel_install (jobId); ffmpeg_wait (jobId, timeoutSeconds — wait for an install job "
                + "and report its result).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", TProp.prop("string",
                "enable | submit | queue | preset_save | tools | ffmpeg_install | ffmpeg_select | ffmpeg_rollback | ffmpeg_cancel_install | ffmpeg_wait"));
        props.add("input", TProp.prop("string", "Single input path relative to media root (submit/extract)"));
        props.add("inputs", TProp.arr("string", "Multiple input paths relative to media root (batch submit or merge)"));
        props.add("presetId", TProp.prop("string", "Preset id from transcode_inspect presets (e.g. h264-quality, h265-quality, mp4-h264)"));
        props.add("overrides", TProp.obj("Partial preset field overrides merged over presetId (e.g. {\"container\":\"mp4\",\"videoEncoder\":\"libx265\",\"qualityValue\":\"24\"})"));
        props.add("output", TProp.prop("string", "Output file name/path (tools merge/mux/extract; relative to media root or absolute name as API expects)"));
        props.add("outputDir", TProp.prop("string", "Output directory relative to media root (submit)"));
        props.add("name", TProp.prop("string", "Preset name (preset_save)"));
        props.add("description", TProp.prop("string", "Preset description (preset_save)"));
        props.add("queueAction", TProp.prop("string", "start | start_all | pause | resume | retry | cancel | remove | clear_finished | start_queue | pause_queue | sync_preset"));
        props.add("id", TProp.prop("string", "Job id (queue control)"));
        props.add("ids", TProp.arr("string", "Multiple job ids (queue batch control)"));
        props.add("tool", TProp.prop("string", "merge | mux | extract (for tools action)"));
        props.add("maps", TProp.arr("string", "Stream map selectors for mux (e.g. [\"0:v:0\",\"1:a:0\"])"));
        props.add("extractType", TProp.prop("string", "video | audio | subtitle (for extract)"));
        props.add("index", TProp.prop("integer", "Stream index (for extract)"));
        props.add("mode", TProp.prop("string", "auto | package | source | full-source | artifact | custom (for ffmpeg_install)"));
        props.add("features", TProp.arr("string", "Required encoder/features for auto/source mode (e.g. nvenc, x265, svt-av1)"));
        props.add("major", TProp.prop("string", "FFmpeg version line such as 7.1 or 8.1 (optional)"));
        props.add("compiler", TProp.prop("string", "Toolchain preference for source builds: auto | system | portable (optional)"));
        props.add("catalogId", TProp.prop("string", "Catalog artifact id for mode=artifact or source, or full-build recipe id for full-source"));
        props.add("url", TProp.prop("string", "Custom ffmpeg archive URL (mode=custom)"));
        props.add("sha256", TProp.prop("string", "SHA-256 hex digest of custom archive (mode=custom)"));
        props.add("target", TProp.prop("string", "'system', 'auto' or installed runtime id for ffmpeg_select (or version for queue/sync)"));
        props.add("jobId", TProp.prop("string", "Install job id (ffmpeg_wait / ffmpeg_cancel_install)"));
        props.add("waitSeconds", TProp.prop("integer", "Seconds to wait for ffmpeg_install to finish (default 120, 0 = return immediately, max 600)"));
        props.add("timeoutSeconds", TProp.prop("integer", "Timeout for ffmpeg_wait (default 120, max 600)"));
        props.add("declaration", TProp.prop("string", "Brief reason why you are installing or switching FFmpeg (shown on approval card)"));
        return TProp.schema(props, "action");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    /** Action-level required developer scope: null for none, `transcode`, or `root:system`. */
    static @Nullable String requiredScope(JsonObject args) {
        String action = actionOf(args);
        if (ROOT_ACTIONS.contains(action)) {
            // ffmpeg_wait 只是查安装进度与结果，不需要 root:system 但归入非普通队列操作；
            return "root:system";
        }
        if ("ffmpeg_wait".equals(action)) {
            return "transcode";
        }
        // 普通队列/预设/媒体工具动作需要 transcode scope（action 为空时按变更保守要 scope）。
        return "transcode";
    }

    static boolean isDestructiveQueue(JsonObject args) {
        String qa = queueActionOf(args);
        return "cancel".equals(qa) || "remove".equals(qa) || "clear_finished".equals(qa);
    }

    static String actionOf(JsonObject args) {
        String a = TranscodeInspectTool.str(args, "action");
        return a == null ? "" : a.trim().toLowerCase(Locale.ROOT);
    }

    static String queueActionOf(JsonObject args) {
        String a = TranscodeInspectTool.str(args, "queueAction");
        return a == null ? "" : a.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public String approvalPreview(JsonObject args) {
        String action = actionOf(args);
        String base = switch (action) {
            case "enable" -> "开启面板转码功能并启动队列";
            case "submit" -> "提交转码任务入队：" + describeInputs(args) + describePresetOverride(args);
            case "queue" -> "队列操作 " + queueActionOf(args) + " 目标=" + describeTargets(args);
            case "preset_save" -> "保存自定义转码预设：" + TranscodeInspectTool.str(args, "name");
            case "tools" -> "运行转码工具 " + TranscodeInspectTool.str(args, "tool") + "：" + describeInputs(args);
            case "ffmpeg_install" -> "安装/编译 FFmpeg（模式 " + strOr(args, "mode", "auto") + "）：" + strOr(args, "declaration", "更换或补齐转码运行时");
            case "ffmpeg_select" -> "切换转码队列使用的 FFmpeg 为 " + TranscodeInspectTool.str(args, "target");
            case "ffmpeg_rollback" -> "回滚到上一个面板托管的 FFmpeg 版本：" + strOr(args, "declaration", "");
            case "ffmpeg_cancel_install" -> "取消正在进行的 FFmpeg 安装任务 " + TranscodeInspectTool.str(args, "jobId");
            case "ffmpeg_wait" -> "等待 FFmpeg 安装任务完成 " + TranscodeInspectTool.str(args, "jobId");
            default -> "transcode_manage " + action;
        };
        return base;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = actionOf(args);
        if (!ALL_ACTIONS.contains(action)) {
            throw new ToolException("unknown action '" + action + "' (supported: " + String.join(", ", ALL_ACTIONS) + ")");
        }
        TranscodeModule m = TranscodeModule.shared();
        if (m == null) {
            throw new ToolException("当前运行环境未挂载转码模块（需在完整面板进程中运行），无法执行转码操作。");
        }
        try {
            return switch (action) {
                case "enable" -> enable(m).toString();
                case "submit" -> submit(m, args).toString();
                case "queue" -> queueAction(m, args).toString();
                case "preset_save" -> savePreset(m, args).toString();
                case "tools" -> tools(m, args).toString();
                case "ffmpeg_install" -> ffmpegInstall(m, args).toString();
                case "ffmpeg_select" -> ffmpegSelect(m, args).toString();
                case "ffmpeg_rollback" -> ffmpegRollback(m).toString();
                case "ffmpeg_cancel_install" -> ffmpegCancelInstall(m, args).toString();
                case "ffmpeg_wait" -> ffmpegWait(m, args).toString();
                default -> throw new ToolException("unsupported action " + action);
            };
        } catch (ToolException e) {
            throw e;
        } catch (IllegalArgumentException | IOException e) {
            throw new ToolException("操作失败：" + e.getMessage(), e);
        }
    }

    private static JsonObject enable(TranscodeModule m) throws ToolException {
        if (!m.feature().enabled()) {
            m.feature().enable(new TranscodeConsent(
                    TranscodeTerms.VERSION, TranscodeTerms.hash(), Instant.now().toString(),
                    "rescue-agent", "loopback", "developer-elevation", "rescue-tool",
                    null, Metadata.VERSION, true));
        }
        m.queue().start();
        JsonObject out = new JsonObject();
        out.addProperty("featureEnabled", m.feature().enabled());
        out.addProperty("message", "转码功能已开启，队列调度已启动。");
        return out;
    }

    private static JsonObject submit(TranscodeModule m, JsonObject args) throws Exception {
        enableIfDisabled(m);
        TranscodePreset preset = TranscodePresets.resolve(m, args);
        String presetId = TranscodeInspectTool.str(args, "presetId");
        List<String> inputs = stringList(args, "inputs");
        String single = TranscodeInspectTool.str(args, "input");
        if (single != null && !single.isBlank()) inputs.add(single);
        if (inputs.isEmpty()) throw new ToolException("submit 需要 input 或 inputs[]（媒体根目录下的相对路径）");
        String outputDir = TranscodeInspectTool.str(args, "outputDir");
        JsonArray jobs = new JsonArray();
        JsonArray errors = new JsonArray();
        for (String input : inputs) {
            try {
                JsonObject job = m.queue().submit(input, outputDir, presetId, preset);
                jobs.add(job);
            } catch (Exception e) {
                JsonObject err = new JsonObject();
                err.addProperty("input", input);
                err.addProperty("error", String.valueOf(e.getMessage()));
                errors.add(err);
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("submitted", jobs.size());
        out.addProperty("failed", errors.size());
        out.add("jobs", jobs);
        if (!errors.isEmpty()) out.add("errors", errors);
        out.addProperty("note", "任务已入队（队列正在自动消费；也可在右侧「转码队列」面板查看进度）。");
        return out;
    }

    private static JsonObject queueAction(TranscodeModule m, JsonObject args) throws Exception {
        String qa = queueActionOf(args);
        if (qa.isEmpty()) throw new ToolException("queue 操作需要 queueAction 参数（start/start_all/pause/resume/retry/cancel/remove/clear_finished/start_queue/pause_queue/sync_preset）");
        JsonObject out = new JsonObject();
        switch (qa) {
            case "start_queue" -> { m.queue().startQueue(); out.addProperty("startedQueue", true); }
            case "pause_queue" -> { m.queue().pauseQueue(); out.addProperty("pausedQueue", true); }
            case "clear_finished" -> out.addProperty("cleared", m.queue().clearTerminal());
            case "sync_preset" -> {
                enableIfDisabled(m);
                TranscodePreset p = TranscodePresets.resolve(m, args);
                String pid = TranscodeInspectTool.str(args, "presetId");
                out.add("result", m.queue().syncPreset(pid, p, stringList(args, "ids").isEmpty() ? null : stringList(args, "ids")));
            }
            case "start_all" -> {
                enableIfDisabled(m);
                m.queue().startQueue();
                List<String> pending = new ArrayList<>();
                JsonArray jobsArr = m.queue().snapshot().getAsJsonArray("jobs");
                if (jobsArr != null) {
                    for (var el : jobsArr) {
                        JsonObject j = el.getAsJsonObject();
                        String st = j.has("state") && j.get("state").isJsonPrimitive() ? j.get("state").getAsString() : "";
                        if ("queued".equalsIgnoreCase(st) || "pending".equalsIgnoreCase(st) || "waiting".equalsIgnoreCase(st)) {
                            String id = j.has("id") ? j.get("id").getAsString() : null;
                            if (id != null) {
                                try { m.queue().startJob(id); pending.add(id); } catch (RuntimeException ignored) { }
                            }
                        }
                    }
                }
                out.addProperty("startedCount", pending.size());
                out.add("startedIds", toJsonArray(pending));
            }
            default -> {
                List<String> ids = stringList(args, "ids");
                String id = TranscodeInspectTool.str(args, "id");
                if (id != null && !id.isBlank()) ids.add(id);
                if (ids.isEmpty()) throw new ToolException("queueAction=" + qa + " 需要 id 或 ids[]（批量全部暂停/恢复请用 pause_queue，清空已完成用 clear_finished）");
                JsonArray results = new JsonArray();
                for (String oneId : ids) {
                    boolean ok = switch (qa) {
                        case "start" -> m.queue().startJob(oneId);
                        case "pause" -> m.queue().pause(oneId);
                        case "resume" -> m.queue().resume(oneId);
                        case "retry" -> m.queue().retry(oneId);
                        case "cancel" -> m.queue().cancel(oneId);
                        case "remove" -> m.queue().remove(oneId);
                        default -> throw new IllegalArgumentException("未知 queueAction: " + qa);
                    };
                    JsonObject r = new JsonObject();
                    r.addProperty("id", oneId);
                    r.addProperty("ok", ok);
                    results.add(r);
                }
                out.add("results", results);
            }
        }
        out.add("queue", m.queue().snapshot());
        return out;
    }

    private static JsonObject savePreset(TranscodeModule m, JsonObject args) throws Exception {
        String name = TranscodeInspectTool.requiredStr(args, "name").trim();
        TranscodePreset p = TranscodePresets.resolve(m, args);
        p.name = name;
        String desc = TranscodeInspectTool.str(args, "description");
        if (desc != null) p.description = desc;
        p.validate();
        String id = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        if (id.isEmpty()) id = "custom-" + System.currentTimeMillis();
        // 若用户给的是中文名导致 id 为空或撞到内置预设，加后缀避免覆盖内置只读预设
        if (m.presets().get(id).map(e -> e.builtin()).orElse(false)) id = id + "-custom";
        var saved = m.presets().save(id, p);
        JsonObject out = new JsonObject();
        out.addProperty("id", saved.id());
        out.add("preset", TranscodeInspectTool.GSON.toJsonTree(saved.preset()));
        return out;
    }

    private static JsonObject tools(TranscodeModule m, JsonObject args) throws Exception {
        enableIfDisabled(m);
        String tool = TranscodeInspectTool.requiredStr(args, "tool").trim().toLowerCase(Locale.ROOT);
        return switch (tool) {
            case "merge" -> m.tools().merge(stringList(args, "inputs"), resolveOutputPath(m, TranscodeInspectTool.str(args, "output")));
            case "mux" -> m.tools().mux(stringList(args, "inputs"), stringList(args, "maps"),
                    resolveOutputPath(m, TranscodeInspectTool.str(args, "output")));
            case "extract" -> m.tools().extract(TranscodeInspectTool.requiredStr(args, "input"),
                    TranscodeInspectTool.str(args, "extractType") != null ? TranscodeInspectTool.str(args, "extractType") : "video",
                    TranscodeInspectTool.intVal(args, "index", 0),
                    resolveOutputPath(m, TranscodeInspectTool.str(args, "output")));
            default -> throw new ToolException("tools.tool 仅支持 merge / mux / extract");
        };
    }

    private static String resolveOutputPath(TranscodeModule m, String output) throws ToolException {
        if (output == null || output.isBlank()) throw new ToolException("output 输出文件路径不能为空");
        Path out = Path.of(output);
        Path resolved = out.isAbsolute() ? out.normalize() : m.mediaRoot().resolve(out).normalize();
        if (!resolved.startsWith(m.mediaRoot().toAbsolutePath().normalize())) {
            throw new ToolException("输出路径必须位于媒体根目录内: " + resolved);
        }
        return resolved.toString();
    }

    private static JsonObject ffmpegInstall(TranscodeModule m, JsonObject args) throws Exception {
        String mode = strOr(args, "mode", "auto").trim().toLowerCase(Locale.ROOT);
        Set<String> features = new LinkedHashSet<>(stringList(args, "features"));
        String major = TranscodePresets.emptyToNull(TranscodeInspectTool.str(args, "major"));
        String catalogId = TranscodePresets.emptyToNull(TranscodeInspectTool.str(args, "catalogId"));
        if (catalogId == null) catalogId = TranscodePresets.emptyToNull(TranscodeInspectTool.str(args, "id"));
        var compiler = parseCompiler(TranscodeInspectTool.str(args, "compiler"));

        org.jackhuang.hmcl.web.transcode.runtime.FfmpegInstaller.InstallJob job = switch (mode) {
            case "auto" -> m.installer().startAuto(features, major);
            case "package" -> m.installer().start("package", null, null, null);
            case "source" -> catalogId != null
                    ? m.installer().startSourceArtifact(catalogId, features, compiler)
                    : m.installer().startSource(features, major, compiler);
            case "full-source" -> m.installer().startFullSource(
                    TranscodeInspectTool.requiredStr(args, "catalogId"), compiler);
            case "artifact" -> m.installer().startArtifact(TranscodeInspectTool.requiredStr(args, "catalogId"));
            case "custom" -> m.installer().startCustom(
                    TranscodeInspectTool.requiredStr(args, "url"),
                    TranscodeInspectTool.requiredStr(args, "sha256"),
                    TranscodeInspectTool.str(args, "version"));
            default -> throw new ToolException("unknown ffmpeg_install mode: " + mode + " (use auto/package/source/full-source/artifact/custom)");
        };
        int wait = Math.max(0, Math.min(600, TranscodeInspectTool.intVal(args, "waitSeconds", 120)));
        if (wait > 0) {
            awaitJob(m, job.id, wait);
        }
        JsonObject out = TranscodePresets.runtimeSummary(m);
        out.add("lastJob", jobJson(m, job.id));
        return out;
    }

    private static JsonObject ffmpegSelect(TranscodeModule m, JsonObject args) throws Exception {
        String target = TranscodeInspectTool.requiredStr(args, "target").trim();
        boolean isBuiltinPref = "system".equals(target) || "auto".equals(target);
        if (!isBuiltinPref) {
            m.runtimeManager().activate(target);
        }
        org.jackhuang.hmcl.web.config.ServerConfigWriter.setTranscodeDefaultRuntime(m.config().dataDir, target);
        m.config().transcode.defaultRuntime = target;
        m.runtime().refresh();
        JsonObject out = TranscodePresets.runtimeSummary(m);
        out.addProperty("switchedTo", target);
        out.addProperty("activeEncodersCount", m.runtime().info().encoders().size());
        return out;
    }

    private static JsonObject ffmpegRollback(TranscodeModule m) throws Exception {
        m.runtimeManager().rollback();
        m.runtime().refresh();
        JsonObject out = TranscodePresets.runtimeSummary(m);
        out.addProperty("rolledBack", true);
        return out;
    }

    private static JsonObject ffmpegCancelInstall(TranscodeModule m, JsonObject args) {
        String id = TranscodeInspectTool.str(args, "jobId");
        if (id == null || id.isBlank()) id = TranscodeInspectTool.str(args, "id");
        if (id == null || id.isBlank()) throw new IllegalArgumentException("jobId is required");
        boolean cancelled = m.installer().cancel(id);
        JsonObject out = new JsonObject();
        out.addProperty("jobId", id);
        out.addProperty("cancelled", cancelled);
        return out;
    }

    private static JsonObject ffmpegWait(TranscodeModule m, JsonObject args) throws Exception {
        String id = TranscodeInspectTool.str(args, "jobId");
        if (id == null || id.isBlank()) throw new ToolException("jobId is required for ffmpeg_wait");
        int timeout = Math.max(1, Math.min(600, TranscodeInspectTool.intVal(args, "timeoutSeconds",
                TranscodeInspectTool.intVal(args, "waitSeconds", 120))));
        awaitJob(m, id, timeout);
        JsonObject out = TranscodePresets.runtimeSummary(m);
        out.add("installJob", jobJson(m, id));
        return out;
    }

    private static void awaitJob(TranscodeModule m, String jobId, int seconds) {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            var opt = m.installer().job(jobId);
            if (opt.isPresent() && opt.get().state != org.jackhuang.hmcl.web.transcode.runtime.FfmpegInstaller.State.RUNNING) {
                return;
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static JsonObject jobJson(TranscodeModule m, String jobId) {
        var opt = m.installer().job(jobId);
        if (opt.isEmpty()) return new JsonObject();
        var j = opt.get();
        JsonObject o = new JsonObject();
        o.addProperty("id", j.id);
        o.addProperty("kind", j.kind);
        o.addProperty("state", j.state.name());
        o.addProperty("progress", j.progress);
        o.addProperty("message", j.message);
        o.addProperty("error", j.error);
        String log = j.log != null ? j.log : "";
        o.addProperty("logTail", log.length() > 6000 ? log.substring(log.length() - 6000) : log);
        return o;
    }

    private static org.jackhuang.hmcl.web.transcode.runtime.FfmpegToolchainManager.Preference parseCompiler(@Nullable String c) {
        if (c == null || c.isBlank()) return org.jackhuang.hmcl.web.transcode.runtime.FfmpegToolchainManager.Preference.AUTO;
        return org.jackhuang.hmcl.web.transcode.runtime.FfmpegToolchainManager.Preference.parse(c.trim());
    }

    private static void enableIfDisabled(TranscodeModule m) throws ToolException {
        if (!m.feature().enabled()) enable(m);
    }

    static List<String> stringList(JsonObject args, String key) {
        List<String> out = new ArrayList<>();
        if (args != null && args.has(key) && args.get(key).isJsonArray()) {
            for (JsonElement el : args.getAsJsonArray(key)) {
                if (el.isJsonPrimitive()) out.add(el.getAsString());
            }
        }
        return out;
    }

    private static JsonArray toJsonArray(List<String> list) {
        JsonArray arr = new JsonArray();
        for (String s : list) arr.add(s);
        return arr;
    }

    private static String strOr(JsonObject args, String key, String def) {
        String v = TranscodeInspectTool.str(args, key);
        return v == null || v.isBlank() ? def : v;
    }

    private static String describeInputs(JsonObject args) {
        List<String> inputs = stringList(args, "inputs");
        String single = TranscodeInspectTool.str(args, "input");
        if (single != null && !single.isBlank()) inputs.add(single);
        return inputs.isEmpty() ? strOr(args, "tool", "") : String.join(", ", inputs);
    }

    private static String describePresetOverride(JsonObject args) {
        String pid = TranscodeInspectTool.str(args, "presetId");
        return "（预设 " + (pid != null ? pid : "自定义") + (args.has("overrides") ? "，含参数覆盖" : "") + "）";
    }

    private static String describeTargets(JsonObject args) {
        List<String> ids = stringList(args, "ids");
        String id = TranscodeInspectTool.str(args, "id");
        if (id != null) ids.add(id);
        return ids.isEmpty() ? "(全部/队列级)" : String.join(",", ids);
    }

    private static final class TProp {
        static JsonObject prop(String type, String description) {
            JsonObject o = new JsonObject();
            o.addProperty("type", type);
            o.addProperty("description", description);
            return o;
        }
        static JsonObject arr(String itemType, String description) {
            JsonObject o = prop("array", description);
            o.add("items", prop(itemType, "item"));
            return o;
        }
        static JsonObject obj(String description) {
            return prop("object", description);
        }
        static JsonObject schema(JsonObject props, String... required) {
            JsonObject o = prop("object", "");
            o.remove("description");
            o.add("properties", props);
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            o.add("required", req);
            return o;
        }
    }
}
