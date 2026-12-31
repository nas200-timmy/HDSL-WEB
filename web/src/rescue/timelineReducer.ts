// Rescue 时间线单一事件 fold 核心：实时 SSE 事件与快照（history + liveText）重放
// 都通过同一个 foldOne 函数构建 chatItems 与 subagents 视图。
//
// 纯逻辑模块：不 import React / tsx 组件，可在 node --test 下直接单测，用
// 「同一段对话：实时事件序列 fold 结果 vs 落盘后快照 fold 结果结构一致」做回归保障。

export type TEntry =
  | { kind: "text"; text: string }
  | { kind: "thinking"; text: string }
  | {
      kind: "tool";
      name: string;
      result: Record<string, unknown>;
      ms?: number;
      pending?: boolean;
      args?: Record<string, unknown>;
      prepared?: boolean;
      callId?: string;
    };

export type TItem =
  | { key: string; role: "user"; text: string; images?: string[]; attachments?: unknown[]; origin?: string; turnOrdinal?: number }
  | { key: string; role: "assistant"; entries: TEntry[]; live?: boolean; model?: string; userTurnOrdinal?: number }
  | { key: string; role: "notice"; kind: "error" | "compaction" | "info"; text: string };

export interface TAgentRow {
  id: string;
  description: string;
  type: string;
  status: string;
  result?: string;
  callId?: string;
  callIds?: string[];
  prompt?: string;
  taskId?: string;
  runInBackground?: boolean;
  resumed?: boolean;
  runCount?: number;
  stopReason?: string;
  error?: string;
  runs?: { taskId: string; callId?: string; prompt?: string; status: string; startedAt: number; endedAt?: number; result?: string }[];
  startedAt?: number;
  endedAt?: number;
  model?: string;
  reasoningLevel?: string;
  entries: TEntry[];
}

export interface TimelineFoldState {
  items: TItem[];
  agents: Record<string, TAgentRow>;
  running: boolean;
}

type MakeKey = () => string;

let autoKey = 0;
const defaultMakeKey: MakeKey = () => `tr-${++autoKey}`;

export function initialTimelineFoldState(): TimelineFoldState {
  return { items: [], agents: {}, running: false };
}

function isInternalUserText(text: string): boolean {
  return text.startsWith("[历史上下文压缩摘要]")
    || text.startsWith("[压缩前模型自己写的交接]")
    || text.startsWith("<system-reminder>\n");
}

function realPromptCount(items: TItem[]): number {
  return items.filter((it) => it.role === "user" && it.turnOrdinal !== undefined).length;
}

function pushTextOrThinking(entries: TEntry[], kind: "text" | "thinking", delta: string): TEntry[] {
  if (!delta) return entries;
  const last = entries[entries.length - 1];
  if (last && last.kind === kind) {
    return [...entries.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...entries, { kind, text: delta } as TEntry];
}

export function parseToolResult(raw: string | undefined, isError: boolean): Record<string, unknown> {
  if (!raw) return isError ? { error: "tool_failed", message: "工具执行失败" } : {};
  const text = raw.trim();
  try {
    const parsed: unknown = JSON.parse(text);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
  } catch {
    // plain text result
  }
  if (isError) {
    return { error: "tool_failed", message: text.startsWith("error:") ? text.slice(6).trim() : text };
  }
  const diffAt = text.indexOf("--- a/");
  if (diffAt >= 0) return { output: text.slice(0, diffAt).trim(), diff: text.slice(diffAt) };
  return { output: text };
}

function safeObj(raw: unknown): Record<string, unknown> | undefined {
  if (raw && typeof raw === "object") return raw as Record<string, unknown>;
  if (typeof raw !== "string" || !raw.trim()) return undefined;
  try {
    const p: unknown = JSON.parse(raw);
    return p && typeof p === "object" && !Array.isArray(p) ? p as Record<string, unknown> : undefined;
  } catch {
    return undefined;
  }
}

/** 找或建当前活跃的 assistant 分组（实时流：当前 user 提问之后的 live 分组；若末尾已有非 live 组则新建，保证与快照一致）。 */
function ensureLiveAssistant(state: TimelineFoldState, mk: MakeKey, model?: string): { items: TItem[]; index: number } {
  const items = [...state.items];
  // 从末尾向前找，只在最后一个 item 是 assistant 时复用（若中间隔着 notice 或 user，新建分组）。
  const lastIdx = items.length - 1;
  const last = items[lastIdx];
  if (last && last.role === "assistant" && (last.live || state.running)) {
    let ord = last.userTurnOrdinal;
    for (let i = lastIdx - 1; i >= 0; i--) {
      const it = items[i];
      if (it.role === "user" && it.turnOrdinal !== undefined) { ord = it.turnOrdinal; break; }
    }
    items[lastIdx] = { ...last, live: true, model: last.model ?? model, userTurnOrdinal: ord };
    return { items, index: lastIdx };
  }
  let ord: number | undefined;
  for (let i = items.length - 1; i >= 0; i--) {
    const it = items[i];
    if (it.role === "user" && it.turnOrdinal !== undefined) { ord = it.turnOrdinal; break; }
  }
  items.push({ key: mk(), role: "assistant", entries: [], live: true, model, userTurnOrdinal: ord });
  return { items, index: items.length - 1 };
}

function startToolInEntries(entries: TEntry[], name: string, args: Record<string, unknown> | undefined, callId?: string): TEntry[] {
  if (callId) {
    const idx = entries.findIndex((e) => e.kind === "tool" && e.pending && e.callId === callId);
    if (idx >= 0) {
      const e = entries[idx] as Extract<TEntry, { kind: "tool" }>;
      const next = [...entries];
      next[idx] = { ...e, name, args, prepared: false, pending: true };
      return next;
    }
  }
  for (let i = 0; i < entries.length; i++) {
    const e = entries[i];
    if (e.kind === "tool" && e.pending && e.prepared && e.name === name) {
      const next = [...entries];
      next[i] = { ...e, args, prepared: false, callId: callId || e.callId, pending: true };
      return next;
    }
  }
  return [...entries, { kind: "tool", name, result: {}, pending: true, args, callId }];
}

function settleToolInEntries(
  entries: TEntry[], name: string, callId: string | undefined,
  result: Record<string, unknown>, ms?: number,
): TEntry[] {
  const apply = (i: number): TEntry[] => {
    const e = entries[i] as Extract<TEntry, { kind: "tool" }>;
    const next = [...entries];
    next[i] = { ...e, result, ms, pending: false, prepared: false, callId: e.callId || callId };
    return next;
  };
  if (callId) {
    const exact = entries.findIndex((e) => e.kind === "tool" && e.pending && e.callId === callId);
    if (exact >= 0) return apply(exact);
  }
  for (let i = 0; i < entries.length; i++) {
    const e = entries[i];
    if (e.kind === "tool" && e.pending && !e.prepared && e.name === name && (!e.callId || !callId)) return apply(i);
  }
  for (let i = 0; i < entries.length; i++) {
    const e = entries[i];
    if (e.kind === "tool" && e.pending && e.name === name) return apply(i);
  }
  return [...entries, { kind: "tool", name, result, ms, pending: false, callId }];
}

function finishAssistantItems(items: TItem[]): TItem[] {
  return items
    .map((it) => {
      if (it.role !== "assistant") return it;
      if (!it.live) return it;
      const entries: TEntry[] = [];
      for (const e of it.entries) {
        if (e.kind === "tool" && e.pending && e.prepared) continue;
        if (e.kind === "tool" && e.pending) entries.push({ ...e, pending: false, result: { ...e.result, interrupted: true } });
        else entries.push(e);
      }
      return { ...it, entries, live: false };
    })
    .filter((it) => !(it.role === "assistant" && it.entries.length === 0));
}

export interface HistoryLikeMessage {
  role: string;
  content?: string;
  thinking?: string;
  model?: string;
  images?: string[];
  attachments?: unknown[];
  runtimeContext?: boolean;
  injectedContext?: boolean;
  isError?: boolean;
  origin?: string;
  toolCalls?: { id: string; name: string; arguments: string }[];
  toolCallId?: string;
  name?: string;
}

export interface SnapshotLike {
  history: HistoryLikeMessage[];
  running?: boolean;
  model?: string;
  liveThinking?: string;
  liveText?: string;
  subagents?: unknown[];
}

/** 历史快照重放：把每条 history 转成与实时流完全一致的 fold 事件喂进同一个 foldHistoryStep。 */
export function stateFromSnapshot(session: SnapshotLike, mk: MakeKey = defaultMakeKey): TimelineFoldState {
  let state = initialTimelineFoldState();
  let curAssistant: number = -1;
  let realUserOrdinal = 0;

  const appendEntryToIndex = (idx: number, fn: (entries: TEntry[]) => TEntry[], model?: string) => {
    const items = [...state.items];
    const it = items[idx];
    if (it && it.role === "assistant") {
      items[idx] = { ...it, entries: fn(it.entries), model: it.model ?? model };
      state = { ...state, items };
    }
  };

  for (const m of session.history) {
    if (m.runtimeContext || m.injectedContext || (m.content ?? "").startsWith("<system-reminder>\n")) continue;
    if (m.role === "user" && (m.content || (m.images?.length) || (m.attachments?.length))) {
      const internal = isInternalUserText(m.content ?? "");
      if (!internal) realUserOrdinal += 1;
      state = {
        ...state,
        items: [...state.items, {
          key: mk(), role: "user", text: m.content ?? "",
          images: m.images, attachments: m.attachments, origin: m.origin,
          turnOrdinal: internal ? undefined : realUserOrdinal,
        }],
      };
      curAssistant = -1;
      continue;
    }
    if (m.role === "assistant") {
      if (curAssistant < 0) {
        state = {
          ...state,
          items: [...state.items, {
            key: mk(), role: "assistant", entries: [], model: m.model,
            userTurnOrdinal: realUserOrdinal || undefined,
          }],
        };
        curAssistant = state.items.length - 1;
      }
      const idx = curAssistant;
      if (m.thinking) appendEntryToIndex(idx, (e) => pushTextOrThinking(e, "thinking", m.thinking!), m.model);
      if (m.content) appendEntryToIndex(idx, (e) => pushTextOrThinking(e, "text", m.content!), m.model);
      for (const tc of m.toolCalls ?? []) {
        appendEntryToIndex(idx, (e) => [...e, {
          kind: "tool", name: tc.name, callId: tc.id || undefined,
          args: safeObj(tc.arguments), result: {}, pending: true,
        } as TEntry], m.model);
      }
      continue;
    }
    if (m.role === "tool") {
      // 工具结果复用与实时完全一致的 settleToolInEntries 配对函数（在最后一条 assistant 内按 callId/FIFO 配对）。
      const targetIdx = curAssistant >= 0 ? curAssistant
        : (() => { for (let i = state.items.length - 1; i >= 0; i--) if (state.items[i].role === "assistant") return i; return -1; })();
      const result = parseToolResult(m.content, !!m.isError);
      const name = m.name ?? "tool";
      if (targetIdx >= 0) {
        appendEntryToIndex(targetIdx, (e) => settleToolInEntries(e, name, m.toolCallId, result));
      } else {
        state = {
          ...state,
          items: [...state.items, {
            key: mk(), role: "assistant", entries: [{ kind: "tool", name, result, pending: false }],
          }],
        };
        curAssistant = state.items.length - 1;
      }
    }
  }

  if (session.running) {
    state = { ...state, running: true };
    const lastIdx = state.items.length - 1;
    const last = state.items[lastIdx];
    if (last && last.role === "assistant") {
      state = { ...state, items: state.items.map((it, i) => i === lastIdx && it.role === "assistant" ? { ...it, live: true, model: it.model ?? session.model } : it) };
    } else {
      state = {
        ...state,
        items: [...state.items, { key: mk(), role: "assistant", entries: [], live: true, model: session.model }],
      };
    }
    const lastAssistantIdx = state.items.length - 1;
    if (session.liveThinking) appendEntryToIndex(lastAssistantIdx, (e) => pushTextOrThinking(e, "thinking", session.liveThinking!));
    if (session.liveText) appendEntryToIndex(lastAssistantIdx, (e) => pushTextOrThinking(e, "text", session.liveText!));
  } else {
    state = { ...state, running: false, items: finishAssistantItems(state.items) };
  }
  state = { ...state, agents: agentsFromSnapshot(session.subagents) };
  return state;
}

function subagentEntries(entries: { kind: string; text?: string; id?: string; name?: string; args?: Record<string, unknown>; argsRaw?: string; pending?: boolean; result?: string; isError?: boolean }[] | undefined): TEntry[] {
  const out: TEntry[] = [];
  for (const e of entries ?? []) {
    if (e.kind === "thinking" && e.text) out.push({ kind: "thinking", text: e.text });
    else if (e.kind === "text" && e.text) out.push({ kind: "text", text: e.text });
    else if (e.kind === "tool" && e.name) {
      out.push({ kind: "tool", name: e.name, callId: e.id, args: e.args ?? safeObj(e.argsRaw), result: e.pending ? {} : parseToolResult(e.result, !!e.isError), pending: !!e.pending });
    }
  }
  return out;
}

function agentsFromSnapshot(list: unknown[] | undefined): Record<string, TAgentRow> {
  const out: Record<string, TAgentRow> = {};
  for (const raw of list ?? []) {
    const a = raw as Record<string, unknown> & { id?: string };
    if (!a || typeof a.id !== "string") continue;
    out[a.id] = {
      id: a.id,
      description: (a.description as string) ?? "subagent",
      type: (a.subagentType as string) ?? "coder",
      status: (a.status as string) ?? "done",
      result: a.result as string | undefined,
      callId: a.callId as string | undefined,
      callIds: a.callIds as string[] | undefined,
      prompt: a.prompt as string | undefined,
      taskId: a.taskId as string | undefined,
      runInBackground: a.runInBackground as boolean | undefined,
      resumed: a.resumed as boolean | undefined,
      runCount: a.runCount as number | undefined,
      stopReason: a.stopReason as string | undefined,
      error: a.error as string | undefined,
      runs: a.runs as TAgentRow["runs"],
      startedAt: a.startedAt as number | undefined,
      endedAt: a.endedAt as number | undefined,
      model: a.model as string | undefined,
      reasoningLevel: a.reasoningLevel as string | undefined,
      entries: subagentEntries(a.entries as Parameters<typeof subagentEntries>[0]),
    };
  }
  return out;
}

function updateAgent(agents: Record<string, TAgentRow>, id: string, fn: (row: TAgentRow) => TAgentRow): Record<string, TAgentRow> {
  const existing = agents[id];
  if (!existing) return agents;
  return { ...agents, [id]: fn(existing) };
}

/** 实时 SSE 事件统一 fold 入口：所有事件只通过本函数折叠进 TimelineFoldState。 */
export function reduceSseEvent(state: TimelineFoldState, event: Record<string, unknown> & { type?: string }, mk: MakeKey = defaultMakeKey): TimelineFoldState {
  const type = event.type ?? "";
  switch (type) {
    case "snapshot": {
      const s = event as unknown as SnapshotLike;
      return stateFromSnapshot(s, mk);
    }
    case "user_injected": {
      // 乐观发送已插入同名 user 气泡时原位保留（避免把助手正在输出的回复顺序打乱）；
      // 其他标签页/无乐观气泡场景下才追加该条已注入消息。
      const text = (event.text as string) ?? "";
      const last24 = state.items.slice(Math.max(0, state.items.length - 24));
      const exists = last24.some((it) => it.role === "user" && it.text === text);
      if (exists) return state;
      const ord = realPromptCount(state.items) + 1;
      return { ...state, items: [...state.items, { key: mk(), role: "user", text, turnOrdinal: ord }] };
    }
    case "user": {
      const text = (event.text as string) ?? "";
      const images = event.images as string[] | undefined;
      const attachments = event.attachments as unknown[] | undefined;
      const origin = event.origin as string | undefined;
      const last24 = state.items.slice(Math.max(0, state.items.length - 24));
      const exists = last24.some((it) => it.role === "user" && it.text === text
        && ((it.attachments?.length ?? 0) === (attachments?.length ?? 0)));
      if (exists) return state;
      const ord = realPromptCount(state.items) + 1;
      return { ...state, items: [...state.items, { key: mk(), role: "user", text, images, attachments, origin, turnOrdinal: ord }] };
    }
    case "thinking_delta":
    case "assistant_delta": {
      const { items, index } = ensureLiveAssistant(state, mk);
      const it = items[index] as Extract<TItem, { role: "assistant" }>;
      const kind = type === "thinking_delta" ? "thinking" : "text";
      const nextItems = [...items];
      nextItems[index] = { ...it, entries: pushTextOrThinking(it.entries, kind, (event.text as string) ?? "") };
      return { ...state, items: nextItems };
    }
    case "model_step_started": {
      const model = event.model as string | undefined;
      if (!model) return state;
      const lastIdx = state.items.length - 1;
      const last = state.items[lastIdx];
      if (last && last.role === "assistant" && (last.live || state.running)) {
        return { ...state, items: state.items.map((it, i) => i === lastIdx && it.role === "assistant" ? { ...it, model: model } : it) };
      }
      const { items, index } = ensureLiveAssistant(state, mk, model);
      return { ...state, items: items.map((it, i) => i === index && it.role === "assistant" ? { ...it, model } : it) };
    }
    case "tool_prepare": {
      const name = event.name as string | undefined;
      if (!name) return state;
      const { items, index } = ensureLiveAssistant(state, mk);
      const it = items[index] as Extract<TItem, { role: "assistant" }>;
      const next = [...items];
      next[index] = { ...it, entries: [...it.entries, { kind: "tool", name, result: {}, pending: true, prepared: true }] };
      return { ...state, items: next };
    }
    case "tool_call": {
      const name = (event.name as string) ?? "tool";
      const { items, index } = ensureLiveAssistant(state, mk);
      const it = items[index] as Extract<TItem, { role: "assistant" }>;
      const next = [...items];
      next[index] = { ...it, entries: startToolInEntries(it.entries, name, safeObj(event.arguments), event.id as string | undefined) };
      return { ...state, items: next };
    }
    case "tool_result":
    case "tool_rejected": {
      const name = (event.name as string) ?? "tool";
      const result = type === "tool_rejected"
        ? { error: "denied_by_user", message: (event.reason as string) ?? "已拒绝" }
        : parseToolResult(event.result as string | undefined, !!event.isError);
      const items = [...state.items];
      let target = -1;
      for (let i = items.length - 1; i >= 0; i--) {
        const it = items[i];
        if (it.role === "assistant" && it.live) { target = i; break; }
      }
      if (target < 0) for (let i = items.length - 1; i >= 0; i--) if (items[i].role === "assistant") { target = i; break; }
      if (target >= 0) {
        const it = items[target] as Extract<TItem, { role: "assistant" }>;
        items[target] = { ...it, entries: settleToolInEntries(it.entries, name, event.id as string | undefined, result) };
      } else {
        items.push({ key: mk(), role: "assistant", entries: [{ kind: "tool", name, result, pending: false }] });
      }
      return { ...state, items };
    }
    case "compaction":
    case "notice": {
      const text = (event.summary as string) ?? (event.message as string) ?? "上下文已压缩";
      return { ...state, items: [...state.items, { key: mk(), role: "notice", kind: type === "compaction" ? "compaction" : "info", text }] };
    }
    case "background_task": {
      const text = `后台任务 ${(event.id as string) ?? ""} ${(event.status as string) ?? "结束"}${event.command ? `：${event.command as string}` : ""}`;
      return { ...state, items: [...state.items, { key: mk(), role: "notice", kind: "info", text }] };
    }
    case "error": {
      return { ...state, running: false, items: [...finishAssistantItems(state.items), { key: mk(), role: "notice", kind: "error", text: (event.message as string) ?? "发生错误" }] };
    }
    case "turn_finished":
    case "turn_end": {
      return { ...state, running: false, items: finishAssistantItems(state.items) };
    }
    case "subagent_start": {
      const id = event.id as string | undefined;
      if (!id) return state;
      const prevAgents = { ...state.agents };
      const existing = prevAgents[id];
      const callIds = [...(existing?.callIds ?? [])];
      const callId = event.callId as string | undefined;
      if (callId && !callIds.includes(callId)) callIds.push(callId);
      const runs = [...(existing?.runs ?? [])];
      const taskId = event.taskId as string | undefined;
      if (taskId && !runs.some((r) => r.taskId === taskId)) {
        runs.push({ taskId, callId, prompt: (event.prompt as string) ?? "", status: "running", startedAt: (event.startedAt as number) ?? Date.now() });
      }
      prevAgents[id] = {
        id,
        description: (event.description as string) ?? existing?.description ?? "subagent",
        type: (event.subagentType as string) ?? existing?.type ?? "coder",
        status: "running",
        callId: callId ?? existing?.callId,
        callIds, prompt: (event.prompt as string) ?? existing?.prompt, taskId,
        runInBackground: event.runInBackground as boolean | undefined,
        resumed: event.resumed as boolean | undefined,
        runCount: event.runCount as number | undefined,
        startedAt: event.startedAt as number | undefined,
        model: (event.model as string | undefined) ?? existing?.model,
        reasoningLevel: (event.reasoningLevel as string | undefined) ?? existing?.reasoningLevel,
        entries: existing?.entries ?? [],
        runs,
      };
      return { ...state, agents: prevAgents };
    }
    case "subagent_thinking":
    case "subagent_delta":
      if (!event.id) return state;
      return { ...state, agents: updateAgent(state.agents, event.id as string, (row) => ({
        ...row, entries: pushTextOrThinking(row.entries, type === "subagent_thinking" ? "thinking" : "text", (event.text as string) ?? ""),
      })) };
    case "subagent_tool_request":
      if (!event.id || !event.name) return state;
      return { ...state, agents: updateAgent(state.agents, event.id as string, (row) => ({
        ...row, entries: startToolInEntries(row.entries, event.name as string, safeObj(event.arguments), event.callId as string | undefined),
      })) };
    case "subagent_tool_result":
      if (!event.id || !event.name) return state;
      return { ...state, agents: updateAgent(state.agents, event.id as string, (row) => ({
        ...row, entries: settleToolInEntries(row.entries, event.name as string, event.callId as string | undefined, parseToolResult(event.result as string | undefined, !!event.isError)),
      })) };
    case "subagent_end": {
      const id = event.id as string | undefined;
      if (!id) return state;
      const status = (event.status as string) ?? "done";
      return { ...state, agents: updateAgent(state.agents, id, (row) => ({
        ...row, status,
        result: event.result as string | undefined,
        taskId: (event.taskId as string) ?? row.taskId,
        stopReason: event.stopReason as string | undefined,
        error: event.error as string | undefined,
        endedAt: event.endedAt as number | undefined,
        runs: row.runs?.map((r) => r.taskId === ((event.taskId as string) ?? row.taskId)
          ? { ...r, status, result: event.result as string | undefined, endedAt: event.endedAt as number | undefined } : r),
      })) };
    }
    default:
      return state;
  }
}

/** 把实时 fold 出的 TItem[] 安全转成组件 ChatItem[]（结构完全兼容，仅类型收窄）。 */
export function asChatItems<T>(items: TItem[]): T {
  return items as unknown as T;
}
