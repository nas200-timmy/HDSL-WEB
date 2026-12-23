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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jackhuang.hmcl.web.transcode.TranscodeModule;
import org.jackhuang.hmcl.web.transcode.command.CommandBuilder;
import org.jackhuang.hmcl.web.transcode.preset.PresetSchema;
import org.jackhuang.hmcl.web.transcode.preset.TranscodePreset;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegCatalog;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Read-only half of the panel transcode tools. Runs in-process against the
 * server's single {@link TranscodeModule} instance, so it sees the exact queue,
 * ffmpeg runtime and presets the web page sees, with no browser login needed.
 */
@NotNullByDefault
final class TranscodeInspectTool implements Tool {

    static final Gson GSON = new GsonBuilder().create();

    @Override
    public String name() {
        return "transcode_inspect";
    }

    @Override
    public String description() {
        return "Inspect the panel's transcoding feature, media library, presets, queue and managed FFmpeg "
                + "runtimes — read-only, needs no developer scope. Actions: overview (feature state, active "
                + "ffmpeg binary/version/encoders/hwaccels, media root, queue summary, preset ids); "
                + "presets (list all or get one preset with presetId; action=schema gives field metadata and "
                + "valid enum options, optional query to filter); files (list media directory by path); "
                + "probe (ffprobe media file by path: streams, codecs, resolution, HDR info); "
                + "preview (dry-run command generation from presetId + overrides object {field: value} and "
                + "optional input path, plus outputDir — always preview unfamiliar parameters before submit); "
                + "queue (full queue jobs with progress/status, plus optional jobId and tail for logs); "
                + "ffmpeg_runtimes (active ffmpeg, installed managed versions, catalog candidates and running "
                + "install jobs); help (concise container/subtitle compatibility and encoder selection guide).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", TProp.prop("string",
                "overview | presets | schema | files | probe | preview | queue | ffmpeg_runtimes | help"));
        props.add("presetId", TProp.prop("string", "Preset id (for presets/preview; omit presetId in preview to use overrides only on defaults)"));
        props.add("query", TProp.prop("string", "Keyword filter for schema or presets"));
        props.add("path", TProp.prop("string", "Media-relative path (for files/probe/preview input)"));
        props.add("input", TProp.prop("string", "Optional media-relative input file for preview"));
        props.add("overrides", TProp.prop("object", "Partial preset fields to apply over presetId (e.g. {\"container\":\"mp4\",\"videoEncoder\":\"libx265\",\"qualityValue\":\"24\"})"));
        props.add("preset", TProp.prop("object", "Full preset object (alternative to presetId for preview)"));
        props.add("outputDir", TProp.prop("string", "Output directory relative to media root (preview)"));
        props.add("jobId", TProp.prop("string", "Queue job id for reading logs in queue action"));
        props.add("tail", TProp.prop("integer", "Log tail lines for queue logs (default 80, max 400)"));
        return TProp.objectSchema(props, "action");
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = requiredStr(args, "action").trim().toLowerCase(Locale.ROOT);
        TranscodeModule m = TranscodeModule.shared();
        if (m == null) {
            throw new ToolException("当前运行环境未挂载转码模块（可能处于独立 TUI/非完整面板进程），无法查询转码队列。");
        }
        try {
            return switch (action) {
                case "overview" -> overview(m).toString();
                case "presets" -> presets(m, args).toString();
                case "schema" -> schema(m, args).toString();
                case "files" -> GSON.toJson(m.media().list(m.mediaRoot(), str(args, "path"), 0, 200));
                case "probe" -> m.media().probe(m.mediaRoot(), requiredStr(args, "path")).toString();
                case "preview" -> TranscodePresets.preview(m, args).toString();
                case "queue" -> queue(m, args).toString();
                case "ffmpeg_runtimes" -> TranscodePresets.runtimeSummary(m).toString();
                case "help" -> guide();
                default -> throw new ToolException("unknown action '" + action
                        + "' (expected overview/presets/schema/files/probe/preview/queue/ffmpeg_runtimes/help)");
            };
        } catch (ToolException e) {
            throw e;
        } catch (IllegalArgumentException | java.io.IOException e) {
            throw new ToolException(String.valueOf(e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolException("查询被中断");
        }
    }

    static JsonObject overview(TranscodeModule m) throws Exception {
        JsonObject out = new JsonObject();
        out.addProperty("featureEnabled", m.feature().enabled());
        out.addProperty("featureState", m.feature().state().name());
        out.addProperty("mediaRoot", m.mediaRoot().toString());
        Path ffmpeg = m.runtime().info().ffmpeg();
        out.addProperty("ffmpegBinary", ffmpeg != null ? ffmpeg.toString() : "(未找到可用 ffmpeg)");
        out.addProperty("ffmpegVersion", m.runtime().info().version());
        if (m.runtime().info().error() != null) {
            out.addProperty("ffmpegProbeError", m.runtime().info().error());
        }
        JsonArray encoders = new JsonArray();
        m.runtime().info().encoders().stream().sorted().forEach(encoders::add);
        JsonObject encSummary = new JsonObject();
        for (String e : List.of("libx264", "libx265", "libsvtav1", "libaom-av1", "h264_nvenc",
                "hevc_nvenc", "av1_nvenc", "h264_qsv", "hevc_qsv", "h264_vaapi", "hevc_vaapi", "aac", "libopus", "libmp3lame")) {
            encSummary.addProperty(e, m.runtime().info().encoders().contains(e));
        }
        out.add("keyEncodersAvailable", encSummary);
        out.addProperty("hwaccels", String.join(",", m.runtime().info().hwaccels()));
        JsonObject q = m.queue().snapshot();
        JsonObject qSummary = new JsonObject();
        qSummary.addProperty("jobs", q.has("jobs") && q.get("jobs").isJsonArray() ? q.getAsJsonArray("jobs").size() : 0);
        if (q.has("running")) qSummary.add("running", q.get("running"));
        out.add("queueSummary", qSummary);
        out.add("presets", presetSummaries(m, null));
        out.addProperty("nextStepHint", m.feature().enabled()
                ? "转码功能已开启。先用 probe 探测片源、preview 预览命令，再用 transcode_manage submit 入队。"
                : "转码功能当前未开启（队列不消费任务）。需先用 transcode_manage action=enable 开启，再提交任务。");
        return out;
    }

    static JsonArray presetSummaries(TranscodeModule m, @Nullable String query) {
        JsonArray arr = new JsonArray();
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        for (var entry : m.presets().list()) {
            if (!q.isEmpty() && !entry.id().toLowerCase(Locale.ROOT).contains(q)
                    && !(entry.preset().name != null && entry.preset().name.toLowerCase(Locale.ROOT).contains(q))) {
                continue;
            }
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.id());
            item.addProperty("builtin", entry.builtin());
            item.addProperty("name", entry.preset().name);
            item.addProperty("description", entry.preset().description);
            arr.add(item);
        }
        return arr;
    }

    private static JsonObject presets(TranscodeModule m, JsonObject args) {
        JsonObject out = new JsonObject();
        String id = str(args, "presetId");
        if (id != null && !id.isBlank()) {
            var entry = m.presets().get(id).orElseThrow(() ->
                    new IllegalArgumentException("preset not found: " + id));
            out.addProperty("id", entry.id());
            out.addProperty("builtin", entry.builtin());
            out.add("preset", GSON.toJsonTree(entry.preset()));
        } else {
            out.add("presets", presetSummaries(m, str(args, "query")));
        }
        return out;
    }

    private static JsonObject schema(TranscodeModule m, JsonObject args) {
        JsonObject full = PresetSchema.json(m.runtime().info().encoders());
        String query = str(args, "query");
        if (query == null || query.isBlank() || !full.has("sections")) return full;
        // 关键词过滤：保留命中的字段所在分组与匹配字段，避免一次返回过多无关参数。
        JsonArray filteredSections = new JsonArray();
        String q = query.toLowerCase(Locale.ROOT);
        for (JsonElement se : full.getAsJsonArray("sections")) {
            JsonObject sec = se.getAsJsonObject().deepCopy();
            JsonArray kept = new JsonArray();
            if (sec.has("fields")) {
                for (JsonElement fe : sec.getAsJsonArray("fields")) {
                    String text = fe.toString().toLowerCase(Locale.ROOT);
                    if (text.contains(q)) kept.add(fe);
                }
            }
            if (!kept.isEmpty()) {
                sec.add("fields", kept);
                filteredSections.add(sec);
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("version", full.has("version") ? full.get("version").getAsInt() : 2);
        out.addProperty("filteredBy", query);
        out.add("sections", filteredSections);
        if (filteredSections.isEmpty()) out.add("hint", com.google.gson.JsonParser.parseString("\"未匹配到字段，请换关键词（如 crf、nvenc、字幕、滤镜、宽高、帧率）或省略 query 取全量\""));
        return out;
    }

    private static JsonObject queue(TranscodeModule m, JsonObject args) throws Exception {
        String jobId = str(args, "jobId");
        if (jobId != null && !jobId.isBlank()) {
            JsonObject out = new JsonObject();
            int tail = Math.max(1, Math.min(400, intVal(args, "tail", 80)));
            out.addProperty("jobId", jobId);
            out.add("job", m.queue().jobJson(jobId).orElse(new JsonObject()));
            out.addProperty("logTail", m.queue().log(jobId, tail));
            return out;
        }
        return m.queue().snapshot();
    }

    private static String guide() {
        return """
                # 面板转码使用与排障指南（按需参考）
                1. 工作流程：先 `transcode_inspect` overview（看 ffmpeg 编码器与队列状态）→ probe 探测片源编码/音轨字幕 →
                   preview（传 presetId + overrides）确认生成的命令与输出路径无误 → `transcode_manage` submit 入队。
                2. 正式批量压制一律走面板队列（有进度、暂停/重试、页面可见），不要直接用 Bash 后台跑长任务；
                   但验证画质可先 Bash 跑一条小样（如截取 10 秒或单帧截图到 /tmp）对比，满意后再批量入队。
                3. 容器与字幕铁律：MP4 不支持 ass/ssa/PGS 图形字幕，字幕模式选 copy 会失败——MP4 用 mov_text（软字幕文本）或换 MKV（万能容器）。
                   WebM 只支持 VP9/AV1 + Opus/Vorbis（不能装 AAC/H.264）。
                4. 编码器选择：CPU libx264（兼容最好，CRF 20~23）/ libx265（省体积，CRF 23~25）；
                   NVIDIA 有 h264_nvenc/hevc_nvenc/av1_nvenc 时速度最快但同画质码率偏高；老显卡 AV1 编码需 RTX 40+/50 系。
                   编码器名必须在 overview 的 encoders 或 schema 可用列表里，本机 ffmpeg 不支持的编码器会自动报错，别硬猜。
                5. 遇到效果不对/报错/缺编码器时，用 queue(jobId=..., tail=120) 读真实 ffmpeg 日志，不要蒙圈：
                   - 二进制缺某编码器/参数异常：用 transcode_manage 的 ffmpeg_install（auto 换构建、package 走系统包管理、source/full-source 源码编译）或 pkg 安装系统 ffmpeg，再用 ffmpeg_select 切换运行时；
                   - 某预设画质不理想：先用小样试不同 qualityValue/preset，对比后再批量。
                """;
    }

    static String requiredStr(JsonObject args, String key) throws ToolException {
        String v = str(args, key);
        if (v == null || v.isBlank()) throw new ToolException(key + " is required");
        return v;
    }

    static @Nullable String str(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }

    static int intVal(JsonObject args, String key, int fallback) {
        try {
            return args.has(key) && args.get(key).isJsonPrimitive() ? args.get(key).getAsInt() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static final class TProp {
        static JsonObject prop(String type, String description) {
            JsonObject o = new JsonObject();
            o.addProperty("type", type);
            o.addProperty("description", description);
            return o;
        }
        static JsonObject objectSchema(JsonObject props, String... required) {
            JsonObject o = new JsonObject();
            o.addProperty("type", "object");
            o.add("properties", props);
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            o.add("required", req);
            return o;
        }
    }
}
