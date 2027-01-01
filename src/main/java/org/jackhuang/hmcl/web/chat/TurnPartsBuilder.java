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
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/// 单轮对话的有序 parts 累积器。每次正文/思考切换或工具边界都会闭合上一个分段，
/// 因此 `思考 → 工具 → 思考 → 正文` 的原始顺序在 parts 中原样保留，而不是拼成两条大字符串。
final class TurnPartsBuilder {

    private static final class Slot {
        String type;
        String id;
        final StringBuilder text = new StringBuilder();
        String name = "";
        String arguments = "";
        final StringBuilder output = new StringBuilder();
        String status;
        long startedAt = System.currentTimeMillis();
        Long endedAt;
        Integer hits;
        JsonArray sources;
    }

    private final List<Slot> slots = new ArrayList<>();
    private Slot openReasoning;
    private Slot openText;
    private int roundStartSlot = 0;
    private int seq = 0;

    public void beginRound() {
        closeOpen();
        roundStartSlot = slots.size();
    }

    public void closeReasoningBoundary() {
        if (openReasoning != null) {
            openReasoning.endedAt = System.currentTimeMillis();
            openReasoning = null;
        }
    }

    public void appendReasoning(String delta) {
        if (delta == null || delta.isEmpty()) return;
        if (openReasoning == null) {
            closeOpen();
            Slot s = new Slot();
            s.type = "thinking";
            s.id = "th-" + (++seq);
            slots.add(s);
            openReasoning = s;
        }
        openReasoning.text.append(delta);
    }

    public void appendText(String delta) {
        if (delta == null || delta.isEmpty()) return;
        if (openText == null) {
            closeOpen();
            Slot s = new Slot();
            s.type = "text";
            s.id = "tx-" + (++seq);
            slots.add(s);
            openText = s;
        }
        openText.text.append(delta);
    }

    /// 流式刚写出工具名、参数还没到：先放一个 preparing 占位槽，参数齐了就地升级。
    public void prepareTool(String name, int index) {
        closeOpen();
        String placeholderId = "preparing-" + index;
        for (Slot s : slots) {
            if ("preparing".equals(s.status) && placeholderId.equals(s.id)) {
                s.name = name == null ? "" : name;
                return;
            }
        }
        Slot s = new Slot();
        s.type = "tool";
        s.id = placeholderId;
        s.name = name == null ? "" : name;
        s.status = "preparing";
        slots.add(s);
    }

    /// 原生 tool_calls 到达：把 preparing 占位按顺序升级成正式工具槽，多余占位清掉。
    public void addToolCalls(List<ChatProtocol.ToolCall> calls) {
        closeOpen();
        if (calls == null || calls.isEmpty()) {
            clearPreparingSlots();
            return;
        }
        List<Slot> placeholders = new ArrayList<>();
        for (Slot s : slots) {
            if ("preparing".equals(s.status)) placeholders.add(s);
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < calls.size(); i++) {
            ChatProtocol.ToolCall call = calls.get(i);
            if (hasRealTool(call.id())) continue;
            Slot s;
            if (i < placeholders.size()) {
                s = placeholders.get(i);
                s.text.setLength(0);
                s.startedAt = now;
            } else {
                s = new Slot();
                slots.add(s);
            }
            s.type = "tool";
            s.id = call.id();
            s.name = call.name();
            s.arguments = call.arguments() == null ? "" : call.arguments();
            s.output.setLength(0);
            s.status = "running";
            s.endedAt = null;
            s.hits = null;
            s.sources = null;
        }
        clearPreparingSlots();
    }

    private boolean hasRealTool(String id) {
        if (id == null || id.isEmpty()) return false;
        for (Slot s : slots) {
            if ("tool".equals(s.type) && id.equals(s.id) && !"preparing".equals(s.status)) return true;
        }
        return false;
    }

    private void clearPreparingSlots() {
        slots.removeIf(s -> "preparing".equals(s.status));
    }

    public void completeTool(String toolCallId, String output, String status, @Nullable Integer hits,
                             @Nullable JsonArray sources) {
        closeOpen();
        for (int i = slots.size() - 1; i >= 0; i--) {
            Slot s = slots.get(i);
            if ("tool".equals(s.type) && s.id.equals(toolCallId) && !"preparing".equals(s.status)) {
                s.output.setLength(0);
                s.output.append(output == null ? "" : output);
                s.status = status == null ? "done" : status;
                s.endedAt = System.currentTimeMillis();
                if (hits != null) s.hits = hits;
                if (sources != null) s.sources = sources.deepCopy();
                return;
            }
        }
        Slot s = new Slot();
        s.type = "tool";
        s.id = toolCallId == null ? "tool-" + (++seq) : toolCallId;
        s.output.append(output == null ? "" : output);
        s.status = status == null ? "done" : status;
        s.endedAt = System.currentTimeMillis();
        if (hits != null) s.hits = hits;
        if (sources != null) s.sources = sources.deepCopy();
        slots.add(s);
    }

    /// 服务端工具（DeepSeek server_tool_use 等）：按 provider 块 id 原地更新同一工具槽。
    public void upsertServerTool(String providerBlockId, String name, String argumentsJson, String status,
                                 @Nullable String output, @Nullable Integer hits, @Nullable JsonArray sources) {
        closeOpen();
        Slot found = null;
        for (Slot s : slots) {
            if ("tool".equals(s.type) && s.id.equals(providerBlockId)) {
                found = s;
                break;
            }
        }
        Slot s = found;
        if (s == null) {
            s = new Slot();
            s.type = "tool";
            s.id = providerBlockId == null || providerBlockId.isEmpty() ? "srv-" + (++seq) : providerBlockId;
            s.startedAt = System.currentTimeMillis();
            slots.add(s);
        }
        if (name != null && !name.isEmpty()) s.name = name;
        if (argumentsJson != null) s.arguments = argumentsJson;
        s.status = status;
        if (output != null) {
            s.output.setLength(0);
            s.output.append(output);
        }
        if (hits != null) s.hits = hits;
        if (sources != null) s.sources = sources.deepCopy();
        if (!"running".equals(status) && !"preparing".equals(status)) {
            s.endedAt = System.currentTimeMillis();
        }
    }

    public void markRunningToolsInterrupted() {
        closeOpen();
        long now = System.currentTimeMillis();
        for (Slot s : slots) {
            if ("tool".equals(s.type) && ("running".equals(s.status) || "preparing".equals(s.status))) {
                s.status = "error";
                if (s.output.isEmpty()) s.output.append("（工具执行未完成即中断）");
                s.endedAt = now;
            }
        }
    }

    private void closeOpen() {
        if (openReasoning != null) {
            openReasoning.endedAt = System.currentTimeMillis();
            openReasoning = null;
        }
        openText = null;
    }

    public List<ChatPart> snapshot() {
        List<ChatPart> out = new ArrayList<>(slots.size());
        long now = System.currentTimeMillis();
        for (Slot s : slots) {
            switch (s.type) {
                case "thinking" -> {
                    Long dur = s.endedAt != null ? Math.max(0, s.endedAt - s.startedAt) : null;
                    out.add(ChatPart.thinking(s.id, s.text.toString(), dur));
                }
                case "text" -> out.add(ChatPart.text(s.id, s.text.toString()));
                case "tool" -> {
                    Long dur = s.endedAt != null ? Math.max(0, s.endedAt - s.startedAt) : null;
                    out.add(new ChatPart("tool", s.id, "", s.name, s.arguments,
                            s.output.toString(), s.status, dur, s.hits, s.sources));
                }
                case "notice" -> out.add(ChatPart.notice(s.id, s.name, s.text.toString()));
                default -> { /* ignore unknown slot type */ }
            }
        }
        return out;
    }

    public String currentRoundText() {
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, roundStartSlot); i < slots.size(); i++) {
            Slot s = slots.get(i);
            if ("text".equals(s.type) && !s.text.toString().isBlank()) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(s.text);
            }
        }
        return sb.toString();
    }

    public int totalReasoningChars() {
        int total = 0;
        for (Slot s : slots) {
            if ("thinking".equals(s.type)) total += s.text.length();
        }
        return total;
    }

    public int textChars() {
        int total = 0;
        for (Slot s : slots) {
            if ("text".equals(s.type)) total += s.text.length();
        }
        return total;
    }
}
