/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// 纯函数 parts 处理管线（参考输出转换器思想自行实现）：
/// - `preview(parts)`：流式视觉预览用，不修改输入列表，扣掉未打完的标记尾巴、拆出内联思考。
/// - `finish(parts, interrupted)`：生成结束定稿用，清理文本伪工具标签（不执行、不伪造回灌），
///   转为简洁提示段；闭合未结束的工具槽。
/// - `derivedText` / `derivedReasoning`：由 parts 单向派生兼容列。
/// - 历史回放与旧行读取：同时支持新自包含 `tool` 段和旧 `tool_calls` 段。
final class PartsPipeline {

    static final String NOTICE_PSEUDO_TOOL = "模型曾尝试用文本标签调用工具，当前对话未执行该调用。";

    private PartsPipeline() {}

    // ---------------- 入口 ----------------

    static List<ChatPart> preview(List<ChatPart> parts) {
        List<ChatPart> expanded = expandInlineThink(parts);
        List<ChatPart> out = new ArrayList<>();
        for (ChatPart p : expanded) {
            if ("text".equals(p.type())) {
                String cleaned = cleanTextMarkup(p.text(), false);
                cleaned = stripPartialTagTail(cleaned);
                if (!cleaned.isBlank()) out.add(p.withText(cleaned));
            } else {
                out.add(p);
            }
        }
        return mergeAdjacentText(out);
    }

    static List<ChatPart> finish(List<ChatPart> parts, boolean interrupted) {
        List<ChatPart> expanded = expandInlineThink(parts);
        List<ChatPart> out = new ArrayList<>();
        boolean lastWasNotice = false;
        for (ChatPart p : expanded) {
            if ("text".equals(p.type())) {
                boolean[] hadMarkup = {false};
                String cleaned = cleanTextMarkup(p.text(), true, hadMarkup);
                if (!cleaned.isBlank()) {
                    out.add(p.withText(cleaned.trim()));
                    lastWasNotice = false;
                }
                if (hadMarkup[0] && !lastWasNotice) {
                    out.add(ChatPart.notice("nt-" + out.size(), "pseudo_tool", NOTICE_PSEUDO_TOOL));
                    lastWasNotice = true;
                }
            } else if ("tool".equals(p.type())) {
                String status = p.status();
                if ("running".equals(status) || "preparing".equals(status)) {
                    status = interrupted ? "error" : "done";
                    String content = p.content().isBlank() && interrupted ? "（工具执行未完成即中断）" : p.content();
                    out.add(p.withTool(content, status, p.hits(), p.sources()));
                } else {
                    out.add(p);
                }
                lastWasNotice = false;
            } else if ("thinking".equals(p.type())) {
                if (!p.text().isBlank()) out.add(p);
                lastWasNotice = false;
            } else {
                if (!p.text().isBlank()) out.add(p);
                lastWasNotice = false;
            }
        }
        return mergeAdjacentText(out);
    }

    static String derivedText(List<ChatPart> parts) {
        StringBuilder sb = new StringBuilder();
        for (ChatPart p : parts) {
            if ("text".equals(p.type()) && !p.text().isBlank()) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(p.text().trim());
            }
        }
        return sb.toString();
    }

    static String derivedReasoning(List<ChatPart> parts) {
        StringBuilder sb = new StringBuilder();
        for (ChatPart p : parts) {
            if ("thinking".equals(p.type()) && !p.text().isBlank()) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(p.text().trim());
            }
        }
        return sb.toString();
    }

    static String cleanTextOnly(String text) {
        if (text == null || text.isEmpty()) return "";
        String cleaned = cleanTextMarkup(text, false, new boolean[1]);
        // 历史文本里残留的 <mm:think> 整块不送回模型上下文
        return stripPartialTagTail(cleaned).trim();
    }

    // ---------------- JSON 编解码 ----------------

    static JsonArray toJson(List<ChatPart> parts) {
        JsonArray arr = new JsonArray();
        for (ChatPart p : parts) arr.add(p.toJson());
        return arr;
    }

    /// 读取时把旧格式 parts（tool_calls 与无名 tool 结果段分离）归一化为现行自包含段，
    /// 不改写库、不影响新格式；旧 tool 段按 id 补回 name/arguments/status，避免前端显示无名工具卡。
    static JsonArray normalizeStored(JsonArray arr) {
        Map<String, JsonObject> callById = new HashMap<>();
        Map<String, JsonObject> toolById = new HashMap<>();
        boolean legacy = false;
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String type = str(o, "type");
            if ("tool_calls".equals(type)) {
                legacy = true;
                JsonElement calls = o.get("calls");
                if (calls != null && calls.isJsonArray()) {
                    for (JsonElement c : calls.getAsJsonArray()) {
                        if (c.isJsonObject()) {
                            String id = str(c.getAsJsonObject(), "id");
                            if (!id.isEmpty()) callById.putIfAbsent(id, c.getAsJsonObject());
                        }
                    }
                }
            } else if ("tool".equals(type)) {
                JsonObject tool = o;
                String id = str(tool, "id");
                if (!id.isEmpty()) toolById.putIfAbsent(id, tool);
                if (str(tool, "name").isEmpty()) legacy = true;
            } else if (!"thinking".equals(type) && !"text".equals(type) && !"notice".equals(type)) {
                legacy = true;
            }
        }
        if (!legacy) return arr.deepCopy();

        JsonArray out = new JsonArray();
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String type = str(o, "type");
            switch (type) {
                case "tool_calls" -> {
                    JsonElement calls = o.get("calls");
                    if (calls != null && calls.isJsonArray()) {
                        for (JsonElement c : calls.getAsJsonArray()) {
                            if (!c.isJsonObject()) continue;
                            JsonObject call = c.getAsJsonObject();
                            String id = str(call, "id");
                            if (!id.isEmpty() && toolById.containsKey(id)) continue;
                            JsonObject tool = new JsonObject();
                            tool.addProperty("type", "tool");
                            tool.addProperty("id", id.isEmpty() ? "legacy-call-" + (out.size() + 1) : id);
                            tool.addProperty("name", str(call, "name"));
                            tool.addProperty("arguments", str(call, "arguments"));
                            tool.addProperty("content", "");
                            tool.addProperty("status", "error");
                            out.add(tool);
                        }
                    }
                }
                case "tool" -> {
                    JsonObject tool = new JsonObject();
                    tool.addProperty("type", "tool");
                    String id = str(o, "id");
                    if (!id.isEmpty()) tool.addProperty("id", id);
                    String name = str(o, "name");
                    String arguments = str(o, "arguments");
                    JsonObject call = id.isEmpty() ? null : callById.get(id);
                    if (name.isEmpty() && call != null) {
                        name = str(call, "name");
                        if (arguments.isEmpty()) arguments = str(call, "arguments");
                    }
                    tool.addProperty("name", name);
                    tool.addProperty("arguments", arguments);
                    tool.addProperty("content", str(o, "content"));
                    String status = o.has("status") && o.get("status").isJsonPrimitive()
                            ? o.get("status").getAsString() : "done";
                    tool.addProperty("status", status);
                    if (o.has("hits") && o.get("hits").isJsonPrimitive()) {
                        try {
                            tool.addProperty("hits", o.get("hits").getAsInt());
                        } catch (RuntimeException ignored) { }
                    }
                    if (o.has("sources") && o.get("sources").isJsonArray()) {
                        tool.add("sources", o.getAsJsonArray("sources").deepCopy());
                    }
                    if (o.has("durationMs") && o.get("durationMs").isJsonPrimitive()) {
                        tool.add("durationMs", o.get("durationMs"));
                    }
                    out.add(tool);
                }
                case "thinking", "text", "notice" -> {
                    JsonObject clean = new JsonObject();
                    clean.addProperty("type", type);
                    if (!str(o, "id").isEmpty()) clean.addProperty("id", str(o, "id"));
                    clean.addProperty("text", str(o, "text"));
                    if (o.has("durationMs") && o.get("durationMs").isJsonPrimitive()) {
                        clean.add("durationMs", o.get("durationMs"));
                    } else if (o.has("startedAt") && o.has("endedAt")
                            && o.get("startedAt").isJsonPrimitive() && o.get("endedAt").isJsonPrimitive()) {
                        try {
                            long dur = Math.max(0, o.get("endedAt").getAsLong() - o.get("startedAt").getAsLong());
                            clean.addProperty("durationMs", dur);
                        } catch (RuntimeException ignored) { }
                    }
                    out.add(clean);
                }
                default -> { }
            }
        }
        return out;
    }

    static List<ChatPart> fromJsonString(@Nullable String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonArray()) return List.of();
            List<ChatPart> out = new ArrayList<>();
            for (JsonElement item : el.getAsJsonArray()) {
                if (item.isJsonObject()) out.add(ChatPart.fromJson(item.getAsJsonObject()));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /// 旧库没有 parts_json 时，按 reasoning/content 现场派生（不反写库），保证前端一律拿到 parts。
    static List<ChatPart> fromLegacy(@Nullable String content, @Nullable String reasoning) {
        List<ChatPart> raw = new ArrayList<>();
        if (reasoning != null && !reasoning.isBlank()) raw.add(ChatPart.thinking("legacy-th", reasoning, null));
        if (content != null && !content.isBlank()) raw.add(ChatPart.text("legacy-tx", content));
        List<ChatPart> cleaned = new ArrayList<>();
        for (ChatPart p : expandInlineThink(raw)) {
            if ("text".equals(p.type())) {
                String t = cleanTextOnly(p.text());
                if (!t.isBlank()) cleaned.add(p.withText(t));
            } else if (!p.text().isBlank()) {
                cleaned.add(p);
            }
        }
        return cleaned;
    }

    // ---------------- 历史回放给模型 ----------------

    /// 把 parts 转成协议消息序列。新格式（自包含 tool 段）按「工具组」还原：
    /// 一组 tool 段前的 text 合并进一条 assistant(tool_calls)，随后紧跟每个 tool 的 tool 消息。
    static void appendReplay(List<ChatProtocol.ChatMessage> out, String partsJson) {
        if (partsJson == null || partsJson.isBlank()) return;
        JsonArray arr;
        try {
            JsonElement el = JsonParser.parseString(partsJson);
            if (!el.isJsonArray()) return;
            arr = el.getAsJsonArray();
        } catch (RuntimeException e) {
            return;
        }
        boolean hasLegacyToolCallsPart = false;
        for (JsonElement e : arr) {
            if (e.isJsonObject() && "tool_calls".equals(str(e.getAsJsonObject(), "type"))) {
                hasLegacyToolCallsPart = true;
                break;
            }
        }
        if (hasLegacyToolCallsPart) {
            appendLegacyReplay(out, arr);
            return;
        }

        StringBuilder groupText = new StringBuilder();
        List<JsonObject> groupTools = new ArrayList<>();
        Runnable flushGroup = () -> {
            if (groupText.isEmpty() && groupTools.isEmpty()) return;
            List<ChatProtocol.ToolCall> calls = new ArrayList<>();
            for (JsonObject t : groupTools) {
                String id = str(t, "id");
                String name = str(t, "name");
                String args = str(t, "arguments");
                calls.add(new ChatProtocol.ToolCall(id, name, args));
            }
            out.add(new ChatProtocol.ChatMessage("assistant", groupText.toString(), List.of(), calls, null));
            for (JsonObject t : groupTools) {
                out.add(new ChatProtocol.ChatMessage("tool", str(t, "content"), List.of(), List.of(), str(t, "id")));
            }
            groupText.setLength(0);
            groupTools.clear();
        };

        for (JsonElement e : arr) {
            if (!e.isJsonObject()) continue;
            JsonObject o = e.getAsJsonObject();
            String type = str(o, "type");
            switch (type) {
                case "text" -> {
                    if (!groupTools.isEmpty()) flushGroup.run();
                    String text = cleanTextOnly(str(o, "text"));
                    if (!text.isBlank()) {
                        if (!groupText.isEmpty()) groupText.append("\n\n");
                        groupText.append(text);
                    }
                }
                case "tool" -> {
                    String name = str(o, "name");
                    if (name.isEmpty()) {
                        // 无 name 的旧 tool 段没法配对，跳过（ensureToolResultPairs 会兜底）
                        continue;
                    }
                    groupTools.add(o);
                }
                default -> { /* thinking / notice 不进模型正文 */ }
            }
        }
        flushGroup.run();
    }

    private static void appendLegacyReplay(List<ChatProtocol.ChatMessage> out, JsonArray arr) {
        StringBuilder text = new StringBuilder();
        List<ChatProtocol.ToolCall> calls = new ArrayList<>();
        for (JsonElement e : arr) {
            if (!e.isJsonObject()) continue;
            JsonObject o = e.getAsJsonObject();
            String type = str(o, "type");
            if ("text".equals(type)) {
                String t = cleanTextOnly(str(o, "text"));
                if (!t.isBlank()) {
                    if (!text.isEmpty()) text.append("\n\n");
                    text.append(t);
                }
            } else if ("tool_calls".equals(type) && o.has("calls") && o.get("calls").isJsonArray()) {
                for (JsonElement c : o.getAsJsonArray("calls")) {
                    if (c.isJsonObject()) {
                        JsonObject co = c.getAsJsonObject();
                        calls.add(new ChatProtocol.ToolCall(str(co, "id"), str(co, "name"), str(co, "arguments")));
                    }
                }
            } else if ("tool".equals(type)) {
                if (!text.isEmpty() || !calls.isEmpty()) {
                    out.add(new ChatProtocol.ChatMessage("assistant", text.toString(), List.of(), List.copyOf(calls), null));
                    text.setLength(0);
                    calls.clear();
                }
                out.add(new ChatProtocol.ChatMessage("tool", str(o, "content"), List.of(), List.of(), str(o, "id")));
            }
        }
        if (!text.isEmpty() || !calls.isEmpty()) {
            out.add(new ChatProtocol.ChatMessage("assistant", text.toString(), List.of(), List.copyOf(calls), null));
        }
    }

    // ---------------- 内联思考提取（纯函数） ----------------

    private record ThinkSeg(String kind, String text) {}

    private static List<ChatPart> expandInlineThink(List<ChatPart> parts) {
        List<ChatPart> out = new ArrayList<>();
        boolean anyReasoningAlready = parts.stream().anyMatch(p -> "thinking".equals(p.type()) && !p.text().isBlank());
        for (ChatPart p : parts) {
            if (!"text".equals(p.type())) {
                out.add(p);
                continue;
            }
            for (ThinkSeg seg : splitThinkSegments(p.text(), anyReasoningAlready)) {
                if ("thinking".equals(seg.kind())) {
                    if (!seg.text().isBlank()) out.add(ChatPart.thinking(p.id() + "-th", seg.text(), p.durationMs()));
                } else if (!seg.text().isBlank()) {
                    out.add(ChatPart.text(p.id(), seg.text()));
                }
            }
        }
        return out;
    }

    private static List<ThinkSeg> splitThinkSegments(String text, boolean hasNativeReasoning) {
        List<ThinkSeg> segs = new ArrayList<>();
        List<int[]> codeSpans = codeSpans(text);
        int segStart = 0;
        int pos = 0;
        while (pos < text.length()) {
            int lt = indexOfOutsideCode(text, '<', pos, codeSpans);
            if (lt < 0) break;
            boolean isMmOpen = startsWithIgnoreCase(text, lt, "<mm:think>");
            boolean isThinkOpen = !isMmOpen && startsWithIgnoreCase(text, lt, "<think>");
            if (!isMmOpen && !isThinkOpen) {
                pos = lt + 1;
                continue;
            }
            // RikkaHub 式保守规则：<think> 只在段首识别且消息无原生思考段；<mm:think> 因 MiniMax 泄漏特性允许段中识别。
            boolean atStart = text.substring(0, lt).trim().isEmpty();
            if (isThinkOpen && (atStart == false || hasNativeReasoning)) {
                pos = lt + 1;
                continue;
            }
            int openLen = isMmOpen ? "<mm:think>".length() : "<think>".length();
            String closeTag = isMmOpen ? "</mm:think>" : "</think>";
            int closeStart = indexOfIgnoreCaseOutsideCode(text, closeTag, lt + openLen, codeSpans);
            String before = text.substring(segStart, lt);
            if (!before.isBlank()) segs.add(new ThinkSeg("text", before));
            if (closeStart >= 0) {
                String inner = text.substring(lt + openLen, closeStart).trim();
                if (!inner.isBlank()) segs.add(new ThinkSeg("thinking", inner));
                segStart = closeStart + closeTag.length();
                pos = segStart;
            } else {
                // 未闭合思考块：全部归思考，正文不再显示半截思考标签内容
                String inner = text.substring(lt + openLen).trim();
                if (!inner.isBlank()) segs.add(new ThinkSeg("thinking", inner));
                segStart = text.length();
                break;
            }
        }
        if (segStart < text.length()) {
            segs.add(new ThinkSeg("text", text.substring(segStart)));
        }
        return segs;
    }

    // ---------------- 文本伪工具标记清洗（只清洗，绝不执行） ----------------

    private static final Pattern[] COMPLETE_PATTERNS = {
        Pattern.compile("(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>.*?<\\/\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>"),
        Pattern.compile("(?is)<tool_call(?:\\s[^>]*)?>.*?</tool_call>"),
        Pattern.compile("(?is)<function\\s*=\\s*[^>]*?>.*?</function>"),
        // 标准、漏 < 的裸 invoke、畸形 </invoke name=...> 开标签统一处理
        Pattern.compile("(?is)(?:</?invoke|(?<![A-Za-z0-9_</])invoke)\\s+name\\s*=\\s*[\"'][^\"']+[\"'][^>]*>.*?</invoke>"),
        Pattern.compile("(?is)<search(?:\\s[^>]*)?>\\s*<query\\b[^>]*>.*?</search>"),
        Pattern.compile("(?is)<error>\\s*Model tried to call unavailable tool[^<]*</error>"),
    };

    private static final Pattern[] TAIL_PATTERNS = {
        Pattern.compile("(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>"),
        Pattern.compile("(?i)<tool_call\\b[^>]*>"),
        Pattern.compile("(?i)<function\\s*="),
        Pattern.compile("(?i)(?:<invoke\\s+|</invoke\\s+|(?<![A-Za-z0-9_</])invoke\\s+)name\\s*="),
    };

    private static final Pattern[] STRAY_TAGS = {
        Pattern.compile("(?i)</invoke\\b[^>]*>"),
        Pattern.compile("</content>"),
        Pattern.compile("<content>"),
        Pattern.compile("(?i)</mm:think>"),
    };

    private record Span(int start, int end) {}

    private static String cleanTextMarkup(String text, boolean addNoticeIrrelevant) {
        return cleanTextMarkup(text, addNoticeIrrelevant, new boolean[1]);
    }

    private static String cleanTextMarkup(String text, boolean addNoticeIrrelevant, boolean[] hadRemoved) {
        if (text == null || text.isEmpty()) return "";
        List<int[]> code = codeSpans(text);
        List<Span> spans = new ArrayList<>();

        for (Pattern p : COMPLETE_PATTERNS) {
            Matcher m = p.matcher(text);
            while (m.find()) {
                if (!overlapsCode(code, m.start(), m.end())) {
                    spans.add(new Span(m.start(), m.end()));
                    hadRemoved[0] = true;
                }
            }
        }
        // 未闭合伪工具块：只截断像调用的起始标签，且若该位置已被完整块覆盖则跳过
        for (Pattern p : TAIL_PATTERNS) {
            Matcher m = p.matcher(text);
            while (m.find()) {
                if (overlapsCode(code, m.start(), m.end()) || overlapsAny(spans, m.start())) continue;
                // <search>/<function= 半截若后面没有任何工具参数/调用结构，不误伤纯讨论文本
                if (!looksLikeRealTailCall(text, m.start(), m.end())) continue;
                spans.add(new Span(m.start(), text.length()));
                hadRemoved[0] = true;
            }
        }
        for (Pattern p : STRAY_TAGS) {
            Matcher m = p.matcher(text);
            while (m.find()) {
                if (!overlapsAny(spans, m.start()) && !overlapsCode(code, m.start(), m.end())) {
                    spans.add(new Span(m.start(), m.end()));
                }
            }
        }

        spans.sort((a, b) -> a.start() != b.start() ? Integer.compare(a.start(), b.start())
                : Integer.compare(b.end(), a.end()));
        StringBuilder out = new StringBuilder(text.length());
        int cursor = 0;
        for (Span s : spans) {
            if (s.start() < cursor) continue;
            out.append(text, cursor, s.start());
            cursor = Math.min(text.length(), s.end());
        }
        out.append(text.substring(cursor));
        return addNoticeIrrelevant ? out.toString().replaceAll("\\n{3,}", "\n\n") : out.toString();
    }

    private static boolean looksLikeRealTailCall(String text, int start, int matchEnd) {
        String after = text.substring(matchEnd, Math.min(text.length(), matchEnd + 600));
        if (after.trim().isEmpty()) return true; // 裸标签还在流式参数写入中
        if (text.substring(start, matchEnd).contains("<invoke") || text.substring(start, matchEnd).contains("</invoke")
                || text.substring(start, matchEnd).startsWith("invoke")) {
            return after.contains("<command") || after.contains("<parameter") || after.contains("<tool")
                    || after.contains("{") || after.contains("</invoke>");
        }
        return after.contains("<function") || after.contains("<parameter") || after.contains("\"name\"")
                || after.contains("command");
    }

    /// 流式预览：去掉末尾未打完的已知标签前缀（如 `<inv`、`<mm:th`），不碰普通 `<` 数学比较。
    private static String stripPartialTagTail(String text) {
        if (text.isEmpty()) return text;
        int lastLt = text.lastIndexOf('<');
        if (lastLt < 0) return text;
        String suffix = text.substring(lastLt).toLowerCase(Locale.ROOT);
        if (suffix.length() <= 1) return text; // 单独一个 < 可能是正常符号，保留
        String[] targets = {
            "<mm:think", "</mm:think", "<invoke", "</invoke", "<tool_call", "<function=", "<content", "</content",
        };
        List<int[]> code = codeSpans(text);
        if (overlapsCode(code, lastLt, text.length())) return text;
        for (String t : targets) {
            if (suffix.length() <= t.length() && t.startsWith(suffix)) {
                return text.substring(0, lastLt);
            }
        }
        if (suffix.matches("<\\|{1,2}(?:\\s*d(?:s(?:m)?)?)?\\s*\\|{0,2}")) {
            return text.substring(0, lastLt);
        }
        return text;
    }

    private static List<ChatPart> mergeAdjacentText(List<ChatPart> in) {
        List<ChatPart> out = new ArrayList<>();
        for (ChatPart p : in) {
            if ("text".equals(p.type()) && p.text().isBlank()) continue;
            if ("thinking".equals(p.type()) && p.text().isBlank()) continue;
            if (!out.isEmpty()) {
                ChatPart last = out.get(out.size() - 1);
                if ("text".equals(last.type()) && "text".equals(p.type())) {
                    out.set(out.size() - 1, last.withText(last.text() + p.text()));
                    continue;
                }
                if ("thinking".equals(last.type()) && "thinking".equals(p.type())) {
                    out.set(out.size() - 1, last.withText(last.text() + p.text()));
                    continue;
                }
            }
            out.add(p);
        }
        return out;
    }

    // ---------------- 代码区识别辅助 ----------------

    private static List<int[]> codeSpans(String text) {
        List<int[]> spans = new ArrayList<>();
        Matcher fence = Pattern.compile("(?s)(`{3,}|~{3,})[^\\n]*\\n.*?\\n\\1\\s*").matcher(text);
        while (fence.find()) spans.add(new int[] { fence.start(), fence.end() });
        Matcher inline = Pattern.compile("(`+)([^`\\n]|\\n(?!\\1))+?\\1").matcher(text);
        while (inline.find()) {
            if (!overlapsCode(spans, inline.start(), inline.end())) {
                spans.add(new int[] { inline.start(), inline.end() });
            }
        }
        return spans;
    }

    private static boolean overlapsCode(List<int[]> spans, int start, int end) {
        for (int[] s : spans) {
            if (start < s[1] && end > s[0]) return true;
        }
        return false;
    }

    private static boolean overlapsAny(List<Span> spans, int pos) {
        for (Span s : spans) {
            if (pos >= s.start() && pos < s.end()) return true;
        }
        return false;
    }

    private static int indexOfOutsideCode(String text, char target, int from, List<int[]> code) {
        int idx = text.indexOf(target, from);
        while (idx >= 0) {
            if (!overlapsCode(code, idx, idx + 1)) return idx;
            idx = text.indexOf(target, idx + 1);
        }
        return -1;
    }

    private static boolean startsWithIgnoreCase(String text, int pos, String token) {
        return pos + token.length() <= text.length() && text.regionMatches(true, pos, token, 0, token.length());
    }

    private static int indexOfIgnoreCaseOutsideCode(String text, String needle, int from, List<int[]> code) {
        int idx = from;
        while (idx <= text.length() - needle.length()) {
            if (text.regionMatches(true, idx, needle, 0, needle.length()) && !overlapsCode(code, idx, idx + needle.length())) {
                return idx;
            }
            idx++;
        }
        return -1;
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }
}
