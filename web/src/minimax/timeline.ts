import type { MessageItem, MessageUsage, ToolCallItem } from "./types.ts";
import { bool, first, isSystemEventMessage, normalizeMessage, normalizeToolCall, num, rec, str } from "./normalize.ts";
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
  if (isSystemEventMessage(rawChunk)) return list;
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
  if (isSystemEventMessage(rawMsg)) return list;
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

/** 乐观插入的本地用户消息多久没被服务端确认就无条件丢弃（防止永久残留）。 */
const PENDING_TTL_MS = 15 * 60 * 1000;

function isPendingItem(m: MessageItem): boolean {
  return m.pending === true;
}

/** 服务端已出现同文用户消息时，本地乐观副本视为已落库；按时间就近一对一匹配。 */
function landedPendingIds(serverItems: MessageItem[], liveItems: MessageItem[]): Set<string> {
  const landed = new Set<string>();
  const pendings = liveItems.filter((m) => isPendingItem(m) && m.role === "user");
  if (pendings.length === 0) return landed;
  const now = Date.now();
  const pool = serverItems.filter((m) => m.role === "user");
  for (const p of pendings) {
    const at = p.pendingAt || p.timestamp || 0;
    if (at > 0 && now - at > PENDING_TTL_MS) {
      landed.add(p.id);
      continue;
    }
    const text = p.text.trim();
    const idx = pool.findIndex((s) => s.text.trim() === text && (at === 0 || s.timestamp === 0 || s.timestamp >= at - 60000));
    if (idx >= 0) {
      pool.splice(idx, 1);
      landed.add(p.id);
    }
  }
  return landed;
}

function mergeOneMessage(srv: MessageItem, live: MessageItem): MessageItem {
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
}

export interface MergeServerOptions {
  /** 已主动加载过更早分页时为 true：快照窗口之前的缓存是用户要看的历史，不能当过期缓存丢弃。 */
  keepHead?: boolean;
}

/**
 * 把服务端 GetMessages 快照与仍在进行的流式草稿合并。
 *
 * 顺序规则（服务端按 row id 升序返回最新 limit 条，窗口会随会话增长往前滑）：
 * - 缓存里「第一个快照里也有的条目」之前的，都是已经滑出窗口的旧消息，直接丢弃。
 *   旧实现把它们当成「尚未落库的草稿」追加到末尾，整段旧历史会倒挂在新消息下面。
 * - 快照里没有、但排在最后一个已知条目之后的，是真正还没落库的流式草稿，保留在末尾。
 * - 窗口中间服务端暂时没有的条目（典型是刚落库的插话消息）按缓存顺序插回原位。
 * - 主动加载过的更早分页（keepHead）原样保留在头部。
 */
export function mergeServerMessages(
  serverItemsRaw: MessageItem[],
  liveItemsRaw: MessageItem[],
  running: boolean,
  options: MergeServerOptions = {},
): MessageItem[] {
  // 防御：即便旧缓存或某次归一化把系统事件行带了进来，合并时也一并清掉（页面刷新/轮询后自愈）。
  const serverItems = serverItemsRaw.filter((m) => !m.systemEvent);
  const liveItems = liveItemsRaw.filter((m) => !m.systemEvent);
  if (serverItems.length === 0) {
    // 会话刚建、快照还没有任何落库消息：运行中保留本地流式草稿，否则只留未确认的乐观消息。
    return running ? liveItems.slice() : liveItems.filter(isPendingItem);
  }
  const serverIds = new Set(serverItems.map((m) => m.id));
  const liveById = new Map(liveItems.map((m) => [m.id, m]));
  const landed = landedPendingIds(serverItems, liveItems);

  let firstKnownIdx = -1;
  let lastKnownIdx = -1;
  for (let i = 0; i < liveItems.length; i++) {
    if (serverIds.has(liveItems[i].id)) {
      if (firstKnownIdx < 0) firstKnownIdx = i;
      lastKnownIdx = i;
    }
  }
  if (firstKnownIdx < 0) {
    // 缓存与快照毫无交集：无法判断先后，以快照为准，只保留未确认的乐观消息。
    const extra = liveItems.filter((m) => isPendingItem(m) && !landed.has(m.id));
    return extra.length > 0 ? serverItems.concat(extra) : serverItems;
  }

  const head: MessageItem[] = [];
  if (options.keepHead) {
    for (let i = 0; i < firstKnownIdx; i++) {
      const m = liveItems[i];
      if (!isPendingItem(m) && !landed.has(m.id)) head.push(m);
    }
  }

  const midAfter = new Map<string, MessageItem[]>();
  const trailing: MessageItem[] = [];
  let anchorId = liveItems[firstKnownIdx].id;
  for (let i = firstKnownIdx; i < liveItems.length; i++) {
    const m = liveItems[i];
    if (serverIds.has(m.id)) {
      anchorId = m.id;
      continue;
    }
    if (landed.has(m.id)) continue;
    if (!running && !isPendingItem(m)) continue;
    if (i > lastKnownIdx) {
      trailing.push(m);
      continue;
    }
    const list = midAfter.get(anchorId);
    if (list) list.push(m);
    else midAfter.set(anchorId, [m]);
  }

  const merged = head.slice();
  for (const srv of serverItems) {
    const live = liveById.get(srv.id);
    merged.push(live ? mergeOneMessage(srv, live) : srv);
    const extra = midAfter.get(srv.id);
    if (extra) for (const m of extra) merged.push(m);
  }
  for (const m of trailing) merged.push(m);
  return merged;
}

export type StreamFrameAction =
  | { kind: "noop" }
  | { kind: "done" }
  | { kind: "chunk"; chunk: Record<string, unknown> }
  | { kind: "complete"; message: Record<string, unknown> }
  | { kind: "status"; running: boolean; errorMessage?: string; errorSource?: string; errorDetail?: string; errorCode?: number }
  | { kind: "queue-fallback"; itemId: string; reason: string };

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
  if (t === "queue_fallback") {
    const qf = rec(ev.queue_fallback);
    return {
      kind: "queue-fallback",
      itemId: str(qf.item_id ?? qf.itemId),
      reason: str(qf.reason),
    };
  }
  if (t === "session_status") {
    const ss = rec(ev.session_status);
    const s = str(ss.type ?? ss.status).toLowerCase();
    if (["finished", "aborted", "error", "interrupted", "failed", "stopped"].includes(s)) {
      if (s === "error") {
        const code = num(ss.error_code ?? ss.errorCode);
        return {
          kind: "status",
          running: false,
          errorMessage: str(ss.message),
          errorSource: str(ss.error_source ?? ss.errorSource) || undefined,
          errorDetail: str(ss.detail) || undefined,
          ...(code ? { errorCode: code } : {}),
        };
      }
      return { kind: "status", running: false };
    }
    if (["running", "started", "working"].includes(s)) {
      return { kind: "status", running: true };
    }
  }
  return { kind: "noop" };
}
