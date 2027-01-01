import type { MessageItem, MessageUsage, ToolCallItem } from "./types.ts";
import { bool, first, normalizeMessage, normalizeToolCall, num, rec, str } from "./normalize.ts";
import { extractContextUsage } from "./contextUsage.ts";

/** 合并工具调用增量：tool_call_args_delta 片段拼接，完整 tool_call_args / 结果到达时覆盖。 */
export function applyToolCallDelta(existing: ToolCallItem[], rawTools: unknown): ToolCallItem[] {
  if (!Array.isArray(rawTools) || rawTools.length === 0) return existing;
  const next = existing.map((t) => ({ ...t }));
  const byId = new Map<string, number>();
  next.forEach((t, i) => {
    if (t.id) byId.set(t.id, i);
  });
  for (let i = 0; i < rawTools.length; i++) {
    const raw = rec(rawTools[i]);
    const t = normalizeToolCall(raw);
    const delta = str(raw.tool_call_args_delta ?? raw.toolCallArgsDelta);
    const full = str(raw.tool_call_args ?? raw.toolCallArgs);
    const result = str(raw.tool_call_result_data ?? raw.toolCallResultData);
    const key = t.id || `anon-${i}-${t.name}`;
    const idx = t.id ? byId.get(t.id) : undefined;
    if (idx === undefined) {
      byId.set(t.id || key, next.length);
      next.push({ ...t, args: full || delta });
      continue;
    }
    const prev = next[idx];
    next[idx] = {
      ...prev,
      name: t.name && t.name !== "tool" ? t.name : prev.name,
      status: Number.isFinite(t.status) ? t.status : prev.status,
      args: delta ? prev.args + delta : full || prev.args,
      result: result || prev.result,
      durationMs: t.durationMs ?? prev.durationMs,
      parentId: t.parentId ?? prev.parentId,
    };
  }
  return next;
}

export function applyStreamChunk(list: MessageItem[], rawChunk: unknown): MessageItem[] {
  const c = rec(rawChunk);
  const id = str(c.msg_id ?? c.msgId);
  if (!id) return list;
  if (str(c.role) === "user") return list;
  const textDelta = str(c.msg_content ?? c.msgContent);
  const thinkDelta = str(c.thinking_content ?? c.thinkingContent);
  // 上游流式装饰器会在每个模型步骤的 agent_message_chunk 顶层附带 context_usage，
  // 这是上下文占用环能实时自动刷新的关键来源。
  const cu = extractContextUsage(c);
  const uRaw = rec(c.usage);
  const chunkUsage: MessageUsage | undefined = Object.keys(uRaw).length > 0
    ? {
        totalTokens: num(first(uRaw, "total_tokens", "totalTokens", "total")) || undefined,
        contextWindow: num(first(uRaw, "context_window", "contextWindow")) || undefined,
        inputTokens: num(first(uRaw, "input_tokens", "inputTokens", "input")) || undefined,
        outputTokens: num(first(uRaw, "output_tokens", "outputTokens", "output")) || undefined,
      }
    : undefined;
  const idx = list.findIndex((m) => m.id === id);
  if (idx < 0) {
    const created: MessageItem = {
      id,
      role: "assistant",
      text: textDelta,
      thinking: thinkDelta,
      timestamp: num(c.timestamp) || Date.now(),
      toolCalls: applyToolCallDelta([], c.tool_calls ?? c.toolCalls),
      turnId: str(c.turn_id ?? c.turnId) || undefined,
      kind: str(c.kind) || undefined,
      finishReason: bool(c.finish) ? str(c.finish_reason ?? c.finishReason, "stop") : undefined,
      usage: chunkUsage,
      contextUsed: cu?.usedTokens,
      contextWindow: cu?.contextWindowTokens,
      contextSource: cu?.source,
      contextComponents: cu?.components,
      deliverables: [],
      canFork: false,
      canRewind: false,
    };
    return [...list, created];
  }
  const prev = list[idx];
  const nextTurn = str(c.turn_id ?? c.turnId);
  const mergedUsage: MessageUsage | undefined = chunkUsage
    ? {
        totalTokens: chunkUsage.totalTokens ?? prev.usage?.totalTokens,
        contextWindow: chunkUsage.contextWindow ?? prev.usage?.contextWindow,
        inputTokens: chunkUsage.inputTokens ?? prev.usage?.inputTokens,
        outputTokens: chunkUsage.outputTokens ?? prev.usage?.outputTokens,
      }
    : prev.usage;
  const updated: MessageItem = {
    ...prev,
    text: prev.text + textDelta,
    thinking: prev.thinking + thinkDelta,
    timestamp: prev.timestamp || num(c.timestamp) || Date.now(),
    toolCalls: applyToolCallDelta(prev.toolCalls, c.tool_calls ?? c.toolCalls),
    turnId: prev.turnId ?? (nextTurn || undefined),
    finishReason: bool(c.finish) ? str(c.finish_reason ?? c.finishReason, "stop") : prev.finishReason,
    usage: mergedUsage,
    contextUsed: cu ? cu.usedTokens : prev.contextUsed,
    contextWindow: cu ? cu.contextWindowTokens : prev.contextWindow,
    contextSource: cu ? cu.source : prev.contextSource,
    contextComponents: cu ? cu.components : prev.contextComponents,
  };
  const next = list.slice();
  next[idx] = updated;
  return next;
}

export function applyCompleteMessage(list: MessageItem[], rawMsg: unknown): MessageItem[] {
  const full = normalizeMessage(rawMsg);
  if (!full.id) return list;
  const idx = list.findIndex((m) => m.id === full.id);
  if (idx < 0) return [...list, full];
  const prev = list[idx];
  const merged: MessageItem = {
    ...full,
    thinking: full.thinking || prev.thinking,
    text: full.text || prev.text,
    toolCalls: full.toolCalls.length > 0 ? full.toolCalls : prev.toolCalls,
    usage: full.usage ?? prev.usage,
    contextUsed: full.contextUsed ?? prev.contextUsed,
    contextWindow: full.contextWindow ?? prev.contextWindow,
    contextSource: full.contextSource ?? prev.contextSource,
    contextComponents: full.contextComponents && full.contextComponents.length > 0
      ? full.contextComponents
      : prev.contextComponents,
  };
  const next = list.slice();
  next[idx] = merged;
  return next;
}

function mergeServerToolLists(serverTools: ToolCallItem[], liveTools: ToolCallItem[]): ToolCallItem[] {
  if (serverTools.length === 0) return liveTools;
  const liveById = new Map(liveTools.filter((t) => t.id).map((t) => [t.id, t]));
  const merged = serverTools.map((st) => {
    const lt = st.id ? liveById.get(st.id) : undefined;
    if (!lt) return st;
    return {
      ...st,
      args: st.args || lt.args,
      result: st.result || lt.result,
      status: st.result ? st.status : lt.status,
    };
  });
  const serverCallIds = new Set(serverTools.map((t) => t.id).filter(Boolean));
  for (const lt of liveTools) {
    if (lt.id && !serverCallIds.has(lt.id)) merged.push(lt);
  }
  return merged;
}

/** 把服务端 GetMessages 快照与仍在进行的流式草稿合并，避免本地已显示文本被旧快照冲掉或重复追加。 */
export function mergeServerMessages(
  serverItems: MessageItem[],
  liveItems: MessageItem[],
  running: boolean,
): MessageItem[] {
  if (!running) return serverItems;
  const serverIds = new Set(serverItems.map((m) => m.id));
  const liveById = new Map(liveItems.map((m) => [m.id, m]));
  const merged = serverItems.map((srv) => {
    const live = liveById.get(srv.id);
    if (!live) return srv;
    return {
      ...srv,
      text: live.text.length > srv.text.length ? live.text : srv.text,
      thinking: live.thinking.length > srv.thinking.length ? live.thinking : srv.thinking,
      toolCalls: mergeServerToolLists(srv.toolCalls, live.toolCalls),
      usage: live.usage ?? srv.usage,
      contextUsed: live.contextUsed ?? srv.contextUsed,
      contextWindow: live.contextWindow ?? srv.contextWindow,
      contextSource: live.contextSource ?? srv.contextSource,
      contextComponents: live.contextComponents && live.contextComponents.length > 0
        ? live.contextComponents
        : srv.contextComponents,
    };
  });
  for (const live of liveItems) {
    if (!serverIds.has(live.id)) merged.push(live);
  }
  return merged;
}

export type StreamFrameAction =
  | { kind: "noop" }
  | { kind: "done" }
  | { kind: "chunk"; chunk: Record<string, unknown> }
  | { kind: "complete"; message: Record<string, unknown> }
  | { kind: "status"; running: boolean };

export function interpretSseData(rawData: string): StreamFrameAction {
  const text = rawData.trim();
  if (!text) return { kind: "noop" };
  if (text === "[DONE]") return { kind: "done" };
  let outer: Record<string, unknown>;
  try {
    outer = rec(JSON.parse(text));
  } catch {
    return { kind: "noop" };
  }
  const dataJson = outer.data_json ?? outer.dataJson;
  if (typeof dataJson === "string") {
    if (dataJson.trim() === "[DONE]") return { kind: "done" };
    try {
      return classifyInnerEvent(JSON.parse(dataJson));
    } catch {
      return { kind: "noop" };
    }
  }
  return classifyInnerEvent(outer);
}

function classifyInnerEvent(raw: unknown): StreamFrameAction {
  const ev = rec(raw);
  const t = ev.type;
  if (t === 6 && ev.agent_message_chunk && typeof ev.agent_message_chunk === "object") {
    return { kind: "chunk", chunk: rec(ev.agent_message_chunk) };
  }
  if (t === 2 && ev.agent_message && typeof ev.agent_message === "object") {
    return { kind: "complete", message: rec(ev.agent_message) };
  }
  if (t === 10) return { kind: "noop" };
  if (t === "session_status") {
    const ss = rec(ev.session_status);
    const s = str(ss.type ?? ss.status).toLowerCase();
    if (["finished", "aborted", "error", "interrupted", "failed", "stopped"].includes(s)) {
      return { kind: "status", running: false };
    }
    if (["running", "started", "working"].includes(s)) {
      return { kind: "status", running: true };
    }
  }
  return { kind: "noop" };
}
