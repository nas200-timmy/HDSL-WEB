/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

/// Session workflow tools: TodoList, AskUserQuestion, ExitPlanMode, Agent,
/// background task controls, and FetchURL.
@NotNullByDefault
public final class RuntimeTools {

    private RuntimeTools() {
    }

    private static SessionRuntime runtime(ToolContext ctx) throws ToolException {
        SessionRuntime rt = ctx.runtime();
        if (rt == null) {
            throw new ToolException("session runtime is not available");
        }
        return rt;
    }

    public static final class TodoListTool implements Tool {
        @Override
        public String name() {
            return "TodoList";
        }

        @Override
        public String description() {
            return "Maintain a structured todo list for multi-step work; it is shown to the user as a live progress panel. "
                    + "Provide todos as an array of {title, status: pending|in_progress|done}; omit todos to read, pass [] to clear. "
                    + "Keep exactly one item in_progress and mark an item done as soon as it is finished; in plan mode write the "
                    + "plan to .rescue/plan.md instead of tracking it here. Skip this tool for trivial or conversational replies.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("todos", ToolSupport.prop("array", "Todo items"));
            return ToolSupport.objectSchema(props);
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws Exception {
            SessionRuntime rt = runtime(ctx);
            if (args.has("todos") && args.get("todos").isJsonArray()) {
                JsonArray items = args.getAsJsonArray("todos");
                JsonArray clean = new JsonArray();
                for (var el : items) {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    JsonObject item = new JsonObject();
                    item.addProperty("title", ToolSupport.str(o, "title") == null ? "" : ToolSupport.str(o, "title"));
                    String status = ToolSupport.str(o, "status");
                    item.addProperty("status", status == null ? "pending" : status);
                    clean.add(item);
                }
                rt.setTodos(clean);
            }
            return rt.todos().toString();
        }
    }

    public static final class AskUserQuestionTool implements Tool {
        @Override
        public String name() {
            return "AskUserQuestion";
        }

        @Override
        public String description() {
            return "Ask the user 1-4 structured multiple-choice questions during execution. Each question has "
                    + "question, header, options [{label, description}], optional multi_select. Only use when the answer "
                    + "genuinely changes your next action and cannot be inferred from code/config/context; do not use for "
                    + "trivial choices or to ask for plan approval in plan mode (use ExitPlanMode). Unavailable in full-auto "
                    + "permission mode: decide from context and state the assumption in your final reply.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("questions", ToolSupport.prop("array", "Questions to ask the user"));
            return ToolSupport.objectSchema(props, "questions");
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws Exception {
            SessionRuntime rt = runtime(ctx);
            Object q = args.get("questions");
            if (q == null || !((com.google.gson.JsonElement) q).isJsonArray()) {
                throw new ToolException("questions array is required");
            }
            String id = "q-" + UUID.randomUUID().toString().substring(0, 8);
            JsonObject payload = new JsonObject();
            payload.addProperty("id", id);
            payload.add("questions", ((com.google.gson.JsonElement) q).deepCopy());
            var future = rt.questions().await(id, payload);
            JsonObject askEvent = payload.deepCopy();
            askEvent.addProperty("type", "question_request");
            askEvent.addProperty("id", id);
            rt.emit(askEvent);
            JsonArray answers = future.get();
            return "用户回答: " + answers;
        }
    }

    public static final class ExitPlanModeTool implements Tool {
        @Override
        public String name() {
            return "ExitPlanMode";
        }

        @Override
        public String description() {
            return "Submit the plan written to .rescue/plan.md for user review and exit plan mode. "
                    + "If `plan` is omitted the tool reads .rescue/plan.md from the workspace. "
                    + "Optional options [{label, description}] when proposing alternative approaches.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("plan", ToolSupport.prop("string", "The plan to present (optional; defaults to .rescue/plan.md)"));
            props.add("options", ToolSupport.prop("array", "Optional alternative options"));
            return ToolSupport.objectSchema(props);
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws Exception {
            SessionRuntime rt = runtime(ctx);
            String plan = ToolSupport.str(args, "plan");
            if (plan == null || plan.isBlank()) {
                Path planFile = ctx.workspace().resolve(".rescue").resolve("plan.md");
                try {
                    if (java.nio.file.Files.isRegularFile(planFile)) {
                        plan = java.nio.file.Files.readString(planFile,
                                java.nio.charset.StandardCharsets.UTF_8);
                    }
                } catch (Exception ignored) {
                }
            }
            if (plan == null || plan.isBlank()) {
                plan = rt.planContent();
            }
            if (plan == null || plan.isBlank()) {
                throw new ToolException("plan is empty: write the plan to .rescue/plan.md before calling ExitPlanMode");
            }
            JsonArray options = args.has("options") && args.get("options").isJsonArray()
                    ? args.getAsJsonArray("options").deepCopy() : null;
            rt.submitPlan(plan, options);
            var future = rt.takePlanDecision();
            JsonObject decision = future == null ? new JsonObject() : future.get();
            boolean approved = decision.has("approved") && decision.get("approved").getAsBoolean();
            if (approved) {
                rt.setPlanMode(false);
            }
            return "计划审批结果: " + decision;
        }
    }

    public static final class AgentTool implements Tool {
        @Override
        public String name() {
            return "Agent";
        }

        @Override
        public String description() {
            return "Delegate a focused subtask to a sub-agent in its own context and return its final report. "
                    + "Types: coder (full local toolset, can edit), explore (read-only search/inspection), plan (read-only planning). "
                    + "Do not launch unless the user explicitly asks for a subagent or a project/skill instruction requires it; "
                    + "for large multi-part work brief the subagent with exact paths/commands you already know, and do not redo its "
                    + "work in parallel. Provide prompt and description; subagent_type defaults to coder.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("prompt", ToolSupport.prop("string", "Complete task description for the sub-agent"));
            props.add("description", ToolSupport.prop("string", "Short 3-5 word label"));
            props.add("subagent_type", ToolSupport.prop("string", "coder, explore, or plan"));
            return ToolSupport.objectSchema(props, "prompt", "description");
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws Exception {
            SessionRuntime rt = runtime(ctx);
            var runner = rt.subagents();
            if (runner == null) {
                throw new ToolException("sub-agents are not available in this host");
            }
            String prompt = ToolSupport.requireStr(args, "prompt", new ToolException("prompt is required"));
            String description = ToolSupport.str(args, "description");
            String type = ToolSupport.str(args, "subagent_type");
            return runner.run(description == null ? "subagent" : description,
                    type == null ? "coder" : type, prompt, "");
        }
    }

    public static final class TaskListTool implements Tool {
        @Override public String name() { return "TaskList"; }
        @Override public String description() { return "List background tasks for this session."; }
        @Override public JsonObject parametersSchema() { return ToolSupport.objectSchema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
            return runtime(ctx).tasks().toJson().toString();
        }
    }

    public static final class TaskOutputTool implements Tool {
        @Override public String name() { return "TaskOutput"; }
        @Override public String description() { return "Get the status and output of a background task."; }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("task_id", ToolSupport.prop("string", "Background task id"));
            return ToolSupport.objectSchema(p, "task_id");
        }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
            String id = ToolSupport.requireStr(args, "task_id", new ToolException("task_id is required"));
            SessionRuntime rt = runtime(ctx);
            var task = rt.tasks().find(id);
            if (task == null) throw new ToolException("unknown task: " + id);
            JsonObject o = new JsonObject();
            o.addProperty("id", task.id);
            o.addProperty("status", task.status);
            o.addProperty("exitCode", task.exitCode);
            o.addProperty("output", ToolSupport.bound(rt.tasks().output(id), 12000));
            return o.toString();
        }
    }

    public static final class TaskStopTool implements Tool {
        @Override public String name() { return "TaskStop"; }
        @Override public String description() { return "Stop a running background task."; }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("task_id", ToolSupport.prop("string", "Background task id"));
            return ToolSupport.objectSchema(p, "task_id");
        }
        @Override public boolean mutates() { return true; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
            String id = ToolSupport.requireStr(args, "task_id", new ToolException("task_id is required"));
            boolean ok = runtime(ctx).tasks().stop(id);
            return ok ? "stopped " + id : "unknown task: " + id;
        }
    }

    public static final class WaitForTool implements Tool {
        @Override public String name() { return "WaitFor"; }
        @Override public String description() { return "Wait until a background task finishes, or timeout (seconds, max 90)."; }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("task_id", ToolSupport.prop("string", "Optional task id"));
            p.add("timeout", ToolSupport.prop("integer", "Timeout seconds (max 90)"));
            return ToolSupport.objectSchema(p);
        }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
            SessionRuntime rt = runtime(ctx);
            String id = ToolSupport.str(args, "task_id");
            int timeout = Math.max(1, Math.min(90, ToolSupport.intOr(args, "timeout", 30)));
            long deadline = System.currentTimeMillis() + timeout * 1000L;
            while (System.currentTimeMillis() < deadline && !ctx.isCancelled()) {
                var list = rt.tasks().all();
                boolean anyRunning = false;
                for (var t : list) {
                    if (id != null && !id.isBlank() && !t.id.equals(id)) continue;
                    if ("running".equals(t.status)) anyRunning = true;
                    else if (id != null && !id.isBlank() && t.id.equals(id)) {
                        return "任务结束: " + t.id + " status=" + t.status + "\n" + ToolSupport.bound(rt.tasks().output(t.id), 4000);
                    }
                }
                if (!anyRunning) break;
                Thread.sleep(300);
            }
            return "等待结束；当前任务: " + rt.tasks().toJson();
        }
    }

    public static final class FetchUrlTool implements Tool {
        private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        @Override public String name() { return "FetchURL"; }
        @Override public String description() { return "Fetch a URL and return its text content (HTML tags stripped)."; }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("url", ToolSupport.prop("string", "http(s) URL"));
            return ToolSupport.objectSchema(p, "url");
        }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
            String url = ToolSupport.requireStr(args, "url", new ToolException("url is required"));
            URI uri = URI.create(url);
            if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new ToolException("only http/https URLs are supported");
            }
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "HDSL-Rescue/1.0").GET().build();
            HttpResponse<byte[]> res = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            String body = new String(res.body(), StandardCharsets.UTF_8);
            String text = body.replaceAll("(?is)<script.*?</script>", " ")
                    .replaceAll("(?is)<style.*?</style>", " ")
                    .replaceAll("(?s)<[^>]+>", " ")
                    .replaceAll("&nbsp;", " ").replaceAll("&amp;", "&")
                    .replaceAll("&lt;", "<").replaceAll("&gt;", ">")
                    .replaceAll("\\s+", " ").trim();
            return "HTTP " + res.statusCode() + "\n" + ToolSupport.bound(text, 12000);
        }
    }

    /// Lets the model itself ask for the conversation to be compacted — the
    /// user says "you can compact now, remember this requirement", or the model
    /// sees the window filling up and would rather summarise on its own terms
    /// than be cut off by the host's automatic compaction.
    ///
    /// The tool only records the request: rewriting the history in the middle
    /// of a tool round would leave an assistant `tool_calls` message without its
    /// results. The loop drains it at the next step boundary and calls the
    /// host's compactor, which replaces the history in place.
    public static final class CompactContextTool implements Tool {
        @Override
        public String name() {
            return "CompactContext";
        }

        @Override
        public String description() {
            return "Ask the host to compact the conversation context before the next model step. "
                    + "Use it when the user asks to free context (e.g. \"压缩一下上下文\") or when you "
                    + "judge the window is filling up and want a controlled hand-over summary. "
                    + "Pass `keep`: what the summary must preserve — the user's current requirements "
                    + "and constraints, key decisions, file paths, open items. The conversation is "
                    + "replaced by a hand-over summary plus the latest user request; the summary is "
                    + "not live state, so re-check files and processes with tools before relying on it.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("keep", ToolSupport.prop("string",
                    "What the summary must preserve (requirements, constraints, decisions, paths, open items)"));
            return ToolSupport.objectSchema(props, "keep");
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws Exception {
            SessionRuntime rt = runtime(ctx);
            if (rt.contextCompactor() == null) {
                throw new ToolException("context compaction is not available in this host "
                        + "(only the main panel session can compact); answer the user without it");
            }
            String keep = ToolSupport.requireStr(args, "keep",
                    new ToolException("keep is required: name what the summary must preserve"));
            if (keep.length() > 8000) {
                keep = keep.substring(0, 8000) + "\n…(truncated)";
            }
            rt.requestContextCompaction(keep);
            return "context compaction scheduled: it runs before your next step and replaces the "
                    + "earlier conversation with a hand-over summary that must preserve: " + keep
                    + " — the latest user request stays verbatim. Do not repeat this call; "
                    + "continue with the user's request after the compaction.";
        }
    }
}
