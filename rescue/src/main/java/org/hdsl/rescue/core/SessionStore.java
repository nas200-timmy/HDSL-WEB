/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/// Append-only JSONL session storage.
///
/// A session is one file, one JSON object per line: the metadata line, then
/// every message in order. Appending is atomic at the line level; a crash that
/// tears the last line is repaired by truncating back to the last complete
/// newline, so a session is never unreadable because the power went out.
///
/// This mirrors the same "simple file, human-readable, repairable by hand"
/// property the Pi reference gets right — there is no database to corrupt.
@NotNullByDefault
public final class SessionStore {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final Path root;

    public SessionStore(Path root) {
        this.root = root;
    }

    public Path root() {
        return root;
    }

    /// The file holding one session.
    public Path file(String sessionId) {
        return root.resolve(sessionId + ".jsonl");
    }

    /// Creates a new session file with a metadata line, returning its id.
    public String create(String title, String model, String permissionMode) throws IOException {
        return create(title, model, permissionMode, null);
    }

    /// Creates a new session file, carrying extra metadata fields (e.g. the
    /// connection id) in the meta line.
    public String create(String title, String model, String permissionMode,
                         @Nullable java.util.Map<String, String> extraMeta) throws IOException {
        Files.createDirectories(root);
        String id = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        JsonObject meta = new JsonObject();
        meta.addProperty("type", "meta");
        meta.addProperty("id", id);
        meta.addProperty("title", title == null || title.isBlank() ? "rescue" : title);
        meta.addProperty("model", model);
        meta.addProperty("permissionMode", permissionMode);
        meta.addProperty("createdAt", System.currentTimeMillis());
        if (extraMeta != null) {
            for (var entry : extraMeta.entrySet()) {
                meta.addProperty(entry.getKey(), entry.getValue());
            }
        }
        append(id, meta);
        return id;
    }

    /// Appends one event line to a session.
    public synchronized void append(String sessionId, JsonObject event) throws IOException {
        Files.createDirectories(root);
        Files.writeString(file(sessionId), GSON.toJson(event) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /// Appends a conversation message.
    public synchronized void appendMessage(String sessionId, Message message) throws IOException {
        append(sessionId, messageToJson(message));
    }

    /// Reads the metadata line of a session, or null.
    public @Nullable JsonObject meta(String sessionId) throws IOException {
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "meta".equals(line.get("type").getAsString())) {
                return line;
            }
        }
        return null;
    }

    /// The archive file holding the messages an earlier compaction dropped
    /// from the active conversation. Append-only, so a message keeps its
    /// index across compactions and `RecallContext` can page through it.
    public Path archiveFile(String sessionId) {
        return root.resolve(sessionId + ".archive.jsonl");
    }

    /// Appends one message dropped by compaction to the session's archive.
    public synchronized void appendArchive(String sessionId, Message message) throws IOException {
        Files.createDirectories(root);
        Files.writeString(archiveFile(sessionId), GSON.toJson(messageToJson(message)) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /// Replays every message an earlier compaction dropped, oldest first.
    public List<Message> readArchive(String sessionId) throws IOException {
        List<Message> messages = new ArrayList<>();
        for (JsonObject line : readAllFile(archiveFile(sessionId))) {
            Message m = jsonToMessage(line);
            if (m != null) {
                messages.add(m);
            }
        }
        return messages;
    }

    /// Replaces the session file with one meta line and the given messages
    /// (used after compaction/undo so reloads see the trimmed history). What a
    /// compaction drops belongs in the archive ([appendArchive]), not here.
    public synchronized void rewrite(String sessionId, JsonObject meta, List<Message> messages) throws IOException {
        rewriteWithUsage(sessionId, meta, messages, null);
    }

    /// The same rewrite, optionally recording a `usage` baseline line right
    /// after the meta line: the session's cumulative billed totals must survive
    /// the file rewrite (compaction), and the live context can be recorded or
    /// reset (`contextInput` absent = reset).
    public synchronized void rewriteWithUsage(String sessionId, JsonObject meta, List<Message> messages,
                                              @Nullable JsonObject usageBaseline) throws IOException {
        Files.createDirectories(root);
        StringBuilder sb = new StringBuilder();
        JsonObject m = meta == null ? new JsonObject() : meta;
        m.addProperty("type", "meta");
        m.addProperty("id", sessionId);
        sb.append(GSON.toJson(m)).append('\n');
        if (usageBaseline != null) {
            sb.append(GSON.toJson(usageBaseline)).append('\n');
        }
        // Session-level settings carried as append-only events are otherwise
        // dropped by compaction/undo rewrites. Preserve the latest sub-agent
        // model policy right next to the meta line.
        JsonObject policyEvent = lastSubagentModelPolicyEvent(sessionId);
        if (policyEvent != null) {
            sb.append(GSON.toJson(policyEvent)).append('\n');
        }
        for (Message message : messages) {
            sb.append(GSON.toJson(messageToJson(message))).append('\n');
        }
        // Write to a sibling temp file, fsync it, then atomically replace: a
        // crash mid-write leaves the previous session file intact instead of a
        // truncated one (compaction rewrites the whole file).
        Path target = file(sessionId);
        Path temp = root.resolve(sessionId + ".jsonl.tmp");
        Files.writeString(temp, sb.toString(), StandardCharsets.UTF_8);
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                temp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        try {
            Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /// The most recent persisted title event for a session, or null.
    public @Nullable String lastTitle(String sessionId) throws IOException {
        String title = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "title".equals(line.get("type").getAsString())
                    && line.has("title")) {
                title = line.get("title").getAsString();
            }
        }
        return title;
    }

    /// Whether a persisted title came from an explicit user rename (rather than
    /// auto-title generation), so reloading the session keeps `titleAuto=false`
    /// even when the user renamed it back to "新会话".
    public boolean hasManualTitle(String sessionId) throws IOException {
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "title".equals(line.get("type").getAsString())
                    && line.has("manual") && line.get("manual").isJsonPrimitive()
                    && line.get("manual").getAsBoolean()) {
                return true;
            }
        }
        return false;
    }

    /// The most recent persisted model/connection change for a session, or null.
    public @Nullable String[] lastModelChange(String sessionId) throws IOException {
        String[] out = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "model_changed".equals(line.get("type").getAsString())) {
                out = new String[]{
                        line.has("connectionId") ? line.get("connectionId").getAsString() : null,
                        line.has("model") ? line.get("model").getAsString() : null
                };
            }
        }
        return out;
    }

    /// The most recent persisted session sub-agent model policy, or null when
    /// never set. Returns `{connectionId, model}` where an empty `model` means
    /// the policy was explicitly cleared (inherit main session model again).
    public @Nullable String[] lastSubagentModelPolicy(String sessionId) throws IOException {
        JsonObject line = lastSubagentModelPolicyEvent(sessionId);
        if (line == null) return null;
        return new String[]{
                line.has("connectionId") && !line.get("connectionId").isJsonNull()
                        ? line.get("connectionId").getAsString() : null,
                line.has("model") && !line.get("model").isJsonNull()
                        ? line.get("model").getAsString() : ""
        };
    }

    private @Nullable JsonObject lastSubagentModelPolicyEvent(String sessionId) throws IOException {
        JsonObject out = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "subagent_model_policy".equals(line.get("type").getAsString())) {
                out = line;
            }
        }
        return out;
    }

    public List<String> lastSubagentModelPolicyPool(String sessionId) throws IOException {
        JsonObject line = lastSubagentModelPolicyEvent(sessionId);
        if (line == null || !line.has("models") || !line.get("models").isJsonArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonElement el : line.getAsJsonArray("models")) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String m = o.has("model") && !o.get("model").isJsonNull() ? o.get("model").getAsString() : "";
            String c = o.has("connectionId") && !o.get("connectionId").isJsonNull() ? o.get("connectionId").getAsString() : null;
            if (!m.isBlank()) out.add((c == null ? "" : c) + "\u0000" + m);
        }
        return out;
    }

    public @Nullable String lastSubagentModelPolicyMode(String sessionId) throws IOException {
        String mode = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "subagent_model_policy".equals(line.get("type").getAsString())
                    && line.has("mode")) {
                mode = line.get("mode").getAsString();
            }
        }
        return mode;
    }

    /// The most recent persisted permission mode for a session, or null.
    public @Nullable String lastPermissionMode(String sessionId) throws IOException {
        String mode = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "permission_mode".equals(line.get("type").getAsString())
                    && line.has("mode")) {
                mode = line.get("mode").getAsString();
            }
        }
        return mode;
    }

    /// The most recent persisted thinking level for a session, or null when
    /// none was ever set (the model's own default applies).
    public @Nullable String lastReasoningLevel(String sessionId) throws IOException {
        String level = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "reasoning".equals(line.get("type").getAsString())
                    && line.has("level")) {
                level = line.get("level").getAsString();
            }
        }
        return level;
    }

    /// The most recent persisted plan-mode toggle for a session, or null.
    public @Nullable Boolean lastPlanMode(String sessionId) throws IOException {
        Boolean on = null;
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "plan_mode".equals(line.get("type").getAsString())
                    && line.has("enabled")) {
                on = line.get("enabled").getAsBoolean();
            }
        }
        return on;
    }

    /// The session's cumulative billed usage, summed from the persisted `usage`
    /// lines: each model step appends `{type:"usage", input, output}`, and a
    /// baseline line (`{baseline:true, totalInput, totalOutput}`) replaces the
    /// running totals after a file rewrite (compaction) so earlier steps are
    /// not lost.
    ///
    /// @return `{inputTokens, outputTokens}`; zeros when nothing was recorded
    public long[] usageTotals(String sessionId) throws IOException {
        long input = 0;
        long output = 0;
        for (JsonObject line : readAll(sessionId)) {
            if (!line.has("type") || !"usage".equals(line.get("type").getAsString())) {
                continue;
            }
            if (line.has("baseline") && line.get("baseline").getAsBoolean()) {
                input = longField(line, "totalInput");
                output = longField(line, "totalOutput");
                continue;
            }
            input += longField(line, "input");
            output += longField(line, "output");
        }
        return new long[]{input, output};
    }

    /// The persisted sub-agent records of a session, one per sub-agent id
    /// (later lines win, so a start line followed by an end line yields the
    /// finished transcript). Each record is `{id, description, subagentType,
    /// status, prompt, entries?, result?, ...}` as written by the host.
    public JsonArray lastSubagents(String sessionId) throws IOException {
        java.util.LinkedHashMap<String, JsonObject> byId = new java.util.LinkedHashMap<>();
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "subagent".equals(line.get("type").getAsString())
                    && line.has("id") && line.get("id").isJsonPrimitive()) {
                byId.put(line.get("id").getAsString(), line);
            }
        }
        JsonArray out = new JsonArray();
        for (JsonObject record : byId.values()) {
            JsonObject copy = record.deepCopy();
            copy.remove("type");
            out.add(copy);
        }
        return out;
    }

    /// Replays durable `type="presented"` delivery events from a session JSONL,
    /// newest declaration last (keyed by normalized path so re-presenting the
    /// same file updates its description/order). Pure metadata, never loaded
    /// into model history (`jsonToMessage` ignores lines without `role`).
    public JsonArray presentedFiles(String sessionId, @Nullable java.nio.file.Path workspace) throws IOException {
        java.util.LinkedHashMap<String, JsonObject> byPath = new java.util.LinkedHashMap<>();
        for (JsonObject line : readAll(sessionId)) {
            if (line.has("type") && "presented".equals(line.get("type").getAsString())
                    && line.has("path") && line.get("path").isJsonPrimitive()) {
                String p = line.get("path").getAsString();
                byPath.remove(p);
                JsonObject copy = new JsonObject();
                copy.addProperty("path", p);
                String name = java.nio.file.Path.of(p).getFileName().toString();
                copy.addProperty("name", name);
                if (workspace != null) {
                    try {
                        java.nio.file.Path f = workspace.resolve(p).normalize();
                        if (f.startsWith(workspace.normalize()) && java.nio.file.Files.isRegularFile(f)) {
                            copy.addProperty("size", java.nio.file.Files.size(f));
                            String lower = name.toLowerCase(java.util.Locale.ROOT);
                            copy.addProperty("isHtml", lower.endsWith(".html") || lower.endsWith(".htm"));
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (line.has("description") && line.get("description").isJsonPrimitive()) {
                    copy.addProperty("description", line.get("description").getAsString());
                }
                if (line.has("at")) copy.add("at", line.get("at"));
                byPath.put(p, copy);
            }
        }
        JsonArray out = new JsonArray();
        for (JsonObject item : byPath.values()) out.add(item);
        return out;
    }

    /// The most recent persisted context usage: `{input, output, at}` of the
    /// last model step (the live context size), or of the baseline's saved
    /// context after a rewrite; null when the live context was reset
    /// (compaction/undo).
    ///
    /// `at` is how many history messages existed when that usage sample was
    /// taken (the prompt that the provider measured); messages loaded after
    /// that index are trailing content that was not part of the measured
    /// prompt and must be estimated on top of it. `-1` when unknown (old
    /// session files or a baseline without `contextAt`).
    public @Nullable long[] lastUsage(String sessionId) throws IOException {
        long[] last = null;
        for (JsonObject line : readAll(sessionId)) {
            if (!line.has("type") || !"usage".equals(line.get("type").getAsString())) {
                continue;
            }
            if (line.has("baseline") && line.get("baseline").getAsBoolean()) {
                last = line.has("contextInput")
                        ? new long[]{longField(line, "contextInput"), longField(line, "contextOutput"),
                                line.has("contextAt") ? longField(line, "contextAt") : -1L}
                        : null;
                continue;
            }
            last = new long[]{longField(line, "input"), longField(line, "output"),
                    line.has("at") ? longField(line, "at") : -1L};
        }
        return last;
    }

    private static long longField(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsLong() : 0L;
    }

    /// Replays the whole conversation of a session.
    public List<Message> load(String sessionId) throws IOException {
        List<Message> messages = new ArrayList<>();
        for (JsonObject line : readAll(sessionId)) {
            Message m = jsonToMessage(line);
            if (m != null) {
                messages.add(m);
            }
        }
        return messages;
    }

    /// Lists every session id, newest file first.
    public List<String> list() {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var stream = Files.list(root)) {
            return stream.filter(p -> {
                        String name = p.getFileName().toString();
                        // A compaction archive is not a session of its own.
                        return name.endsWith(".jsonl") && !name.endsWith(".archive.jsonl");
                    })
                    .sorted((a, b) -> {
                        try {
                            return Long.compare(
                                    Files.getLastModifiedTime(b).toMillis(),
                                    Files.getLastModifiedTime(a).toMillis());
                        } catch (IOException e) {
                            return 0;
                        }
                    })
                    .map(p -> p.getFileName().toString().replace(".jsonl", ""))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /// Deletes a session file and its compaction archive.
    public boolean delete(String sessionId) {
        try {
            Files.deleteIfExists(archiveFile(sessionId));
            return Files.deleteIfExists(file(sessionId));
        } catch (IOException e) {
            return false;
        }
    }

    /// Reads and repairs a session file: parses complete lines, drops a torn
    /// tail (the partial write left by a crash).
    private List<JsonObject> readAll(String sessionId) throws IOException {
        return readAllFile(file(sessionId));
    }

    /// The same torn-tail-safe read against any conversation JSONL file
    /// (a session file or its compaction archive).
    private List<JsonObject> readAllFile(Path f) throws IOException {
        List<JsonObject> out = new ArrayList<>();
        if (!Files.isRegularFile(f)) {
            return out;
        }
        byte[] bytes = Files.readAllBytes(f);
        // Repair: if the file does not end in a newline, a crash interrupted
        // the last write. Truncate back to the last complete newline.
        if (bytes.length > 0 && bytes[bytes.length - 1] != '\n') {
            int lastNl = -1;
            for (int i = bytes.length - 1; i >= 0; i--) {
                if (bytes[i] == '\n') {
                    lastNl = i;
                    break;
                }
            }
            byte[] truncated = lastNl < 0 ? new byte[0]
                    : java.util.Arrays.copyOf(bytes, lastNl + 1);
            Files.write(f, truncated, StandardOpenOption.TRUNCATE_EXISTING);
            bytes = truncated;
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                JsonElement el = JsonParser.parseString(trimmed);
                if (el.isJsonObject()) {
                    out.add(el.getAsJsonObject());
                }
            } catch (RuntimeException ignored) {
                // A line that is not valid JSON is skipped, not fatal.
            }
        }
        return out;
    }

    public static JsonObject messageToJson(Message m) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "message");
        o.addProperty("role", m.role().name().toLowerCase(java.util.Locale.ROOT));
        if (m.content() != null && !m.content().isEmpty()) {
            o.addProperty("content", m.content());
        }
        // The model's thinking text is persisted so a reopened session can show
        // it for review (the model clients never send it back to the provider).
        if (m.thinking() != null && !m.thinking().isBlank()) {
            o.addProperty("thinking", m.thinking());
        }
        if (m.model() != null && !m.model().isBlank()) {
            o.addProperty("model", m.model());
        }
        if (m.origin() != null && !m.origin().isBlank()) {
            o.addProperty("origin", m.origin());
        }
        if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
            JsonArray calls = new JsonArray();
            for (ToolCall c : m.toolCalls()) {
                JsonObject call = new JsonObject();
                call.addProperty("id", c.id());
                call.addProperty("name", c.name());
                call.addProperty("arguments", c.argumentsJson());
                calls.add(call);
            }
            o.add("toolCalls", calls);
        }
        if (m.toolCallId() != null) {
            o.addProperty("toolCallId", m.toolCallId());
        }
        if (m.name() != null) {
            o.addProperty("name", m.name());
        }
        if (m.isError()) {
            o.addProperty("isError", true);
        }
        // Attached files are persisted as metadata; when a message carries
        // attachments the image data URLs are left out of the JSONL too (they
        // are rebuilt from the attachment store on load), which keeps large
        // base64 payloads and document text out of the session file.
        java.util.List<Message.Attachment> attachments = m.attachments();
        if (attachments.isEmpty() && m.images() != null && !m.images().isEmpty()) {
            JsonArray imgs = new JsonArray();
            for (String img : m.images()) imgs.add(img);
            o.add("images", imgs);
        }
        if (!attachments.isEmpty()) {
            JsonArray arr = new JsonArray();
            for (Message.Attachment a : attachments) {
                JsonObject entry = new JsonObject();
                entry.addProperty("id", a.id());
                entry.addProperty("name", a.name());
                entry.addProperty("mime", a.mime());
                entry.addProperty("kind", a.kind());
                entry.addProperty("size", a.size());
                arr.add(entry);
            }
            o.add("attachments", arr);
        }
        return o;
    }

    public static @Nullable Message jsonToMessage(JsonObject o) {
        if (!o.has("role")) {
            return null;
        }
        String role = o.get("role").getAsString();
        String content = o.has("content") ? o.get("content").getAsString() : "";
        switch (role) {
            case "system":
                return Message.system(content);
            case "user": {
                java.util.List<String> images = new ArrayList<>();
                if (o.has("images") && o.get("images").isJsonArray()) {
                    for (JsonElement el : o.getAsJsonArray("images")) {
                        if (el.isJsonPrimitive()) images.add(el.getAsString());
                    }
                }
                // Attachments are stored as metadata only (id/name/mime/kind/
                // size); the rescue service rehydrates image data URLs and
                // extracted text from the attachment store when the session is
                // used, so the JSONL never carries base64 or document text.
                java.util.List<Message.Attachment> attachments = new ArrayList<>();
                if (o.has("attachments") && o.get("attachments").isJsonArray()) {
                    for (JsonElement el : o.getAsJsonArray("attachments")) {
                        if (!el.isJsonObject()) {
                            continue;
                        }
                        JsonObject a = el.getAsJsonObject();
                        String id = a.has("id") && a.get("id").isJsonPrimitive()
                                ? a.get("id").getAsString() : "";
                        if (id.isBlank()) {
                            continue;
                        }
                        attachments.add(new Message.Attachment(
                                id,
                                a.has("name") && a.get("name").isJsonPrimitive()
                                        ? a.get("name").getAsString() : "附件",
                                a.has("mime") && a.get("mime").isJsonPrimitive()
                                        ? a.get("mime").getAsString() : "",
                                a.has("kind") && a.get("kind").isJsonPrimitive()
                                        ? a.get("kind").getAsString() : "text",
                                a.has("size") && a.get("size").isJsonPrimitive()
                                        ? a.get("size").getAsLong() : 0L));
                    }
                }
                String origin = o.has("origin") && o.get("origin").isJsonPrimitive()
                        ? o.get("origin").getAsString() : null;
                return Message.user(content, images, attachments, origin);
            }
            case "assistant": {
                List<ToolCall> calls = new ArrayList<>();
                if (o.has("toolCalls") && o.get("toolCalls").isJsonArray()) {
                    for (JsonElement el : o.getAsJsonArray("toolCalls")) {
                        JsonObject c = el.getAsJsonObject();
                        calls.add(new ToolCall(
                                c.get("id").getAsString(),
                                c.get("name").getAsString(),
                                c.has("arguments") ? c.get("arguments").getAsString() : "{}"));
                    }
                }
                String thinking = o.has("thinking") && o.get("thinking").isJsonPrimitive()
                        ? o.get("thinking").getAsString() : null;
                String model = o.has("model") && o.get("model").isJsonPrimitive()
                        ? o.get("model").getAsString() : null;
                return Message.assistant(content, calls.isEmpty() ? null : calls, thinking, model);
            }
            case "tool":
                return new Message(Message.Role.TOOL, content, null,
                        o.has("toolCallId") ? o.get("toolCallId").getAsString() : null,
                        o.has("name") ? o.get("name").getAsString() : null,
                        o.has("isError") && o.get("isError").getAsBoolean(), null);
            default:
                return null;
        }
    }
}
