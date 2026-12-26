// Rescue 工具调用与结果配对的纯逻辑（不依赖 React / DOM，可直接用 node --test 测）。
//
// 解决线上三类病灶：
//   1. 并行同名工具（如 4 个 Bash）按名字 LIFO 乱配结果，把先完成的塞给后一行，留下孤儿 pending；
//   2. 历史重建用 Map<callId, 单下标> 覆盖索引、重复 id 或网关改写 id 时配错槽位；
//   3. 整轮已结束（非 live）但残留 pending 时仍然无限转圈。

export interface PairableTool {
  kind: "tool";
  name: string;
  result: Record<string, unknown>;
  ms?: number;
  pending?: boolean;
  args?: Record<string, unknown>;
  prepared?: boolean;
  callId?: string;
}

export interface PairableText { kind: "text"; text: string }
export interface PairableThinking { kind: "thinking"; text: string }
export type PairableEntry = PairableTool | PairableText | PairableThinking;

export interface HistoryToolCall { id: string; name: string; arguments: string }
export interface HistoryMessageLike {
  role: string;
  content?: string;
  thinking?: string;
  model?: string;
  runtimeContext?: boolean;
  injectedContext?: boolean;
  toolCalls?: HistoryToolCall[];
  toolCallId?: string;
  name?: string;
}

/** 实时 tool_call 到达：把同名最早一条还没占位的 prepared 行升格；callId 已存在时幂等更新参数。 */
export function startToolForCall<T extends PairableEntry>(
  entries: T[], name: string, args?: Record<string, unknown>, callId?: string,
): T[] {
  if (callId) {
    const existingIdx = entries.findIndex(
      (entry) => entry.kind === "tool" && entry.pending && entry.callId === callId,
    );
    if (existingIdx >= 0) {
      const entry = entries[existingIdx] as PairableTool;
      const next = [...entries];
      next[existingIdx] = { ...entry, name, args, prepared: false, pending: true } as T;
      return next;
    }
  }
  for (let i = 0; i < entries.length; i++) {
    const entry = entries[i] as PairableEntry;
    if (entry.kind === "tool" && entry.pending && entry.prepared && entry.name === name) {
      const next = [...entries];
      next[i] = { ...entry, args, prepared: false, callId: callId || entry.callId, pending: true } as T;
      return next;
    }
  }
  const created: PairableTool = { kind: "tool", name, result: {}, pending: true, args, callId };
  return [...entries, created as T];
}

/** 实时 tool_result / tool_rejected 到达：按 callId 精确落位，退回同名 FIFO pending；不重复造孤儿行。 */
export function settleToolForCall<T extends PairableEntry>(
  entries: T[], name: string, callId: string | undefined,
  result: Record<string, unknown>, ms?: number,
): T[] {
  const apply = (i: number): T[] => {
    const entry = entries[i] as PairableTool;
    const settled: PairableTool = {
      ...entry, result, ms, pending: false, prepared: false,
      callId: entry.callId || callId,
    };
    const next = [...entries];
    next[i] = settled as T;
    return next;
  };
  if (callId) {
    // 只匹配还没落结果的 pending 行，防止同一结果重放时误覆盖下一轮同名工具。
    const exact = entries.findIndex(
      (entry) => entry.kind === "tool" && entry.pending && entry.callId === callId,
    );
    if (exact >= 0) return apply(exact);
  }
  for (let i = 0; i < entries.length; i++) {
    const entry = entries[i] as PairableEntry;
    if (entry.kind === "tool" && entry.pending && !entry.prepared && entry.name === name
        && (!entry.callId || !callId)) {
      return apply(i);
    }
  }
  // 退到最后手段：同名 prepared 占位行（参数还没到时结果就到了）或任意同名 pending。
  for (let i = 0; i < entries.length; i++) {
    const entry = entries[i] as PairableEntry;
    if (entry.kind === "tool" && entry.pending && entry.name === name) {
      return apply(i);
    }
  }
  // 结果找不到对应请求（例如断线重连丢过 tool_call）：作为已完成项追加，pending:false 绝不转圈。
  return [...entries, { kind: "tool", name, result, ms, pending: false } as T];
}

/** 一轮结束后收尾：未执行完的 prepared 占位行清掉；残留的已启动 pending 标记为已结束（由视图层显示未收到结果）。 */
export function finishTurnEntries<T extends PairableEntry>(entries: T[]): T[] {
  return entries
    .filter((entry) => !(entry.kind === "tool" && entry.pending && entry.prepared))
    .map((entry) => {
      if (entry.kind === "tool" && entry.pending) {
        // 保留 pending 原值不够区分中断：把 pending 置 false，并在 result 里写入 interrupted 标记。
        return { ...entry, pending: false, result: { ...entry.result, interrupted: true } } as T;
      }
      return entry;
    });
}


/** 统计列表里「真实用户提问」的条数（排除压缩摘要与模型交接这类 role=user 的内部块）。 */
export function countRealUserPrompts(texts: Iterable<string | undefined>): number {
  let n = 0;
  for (const raw of texts) {
    const t = raw ?? "";
    if (t.startsWith("[历史上下文压缩摘要]") || t.startsWith("[压缩前模型自己写的交接]")
        || t.startsWith("<system-reminder>\n")) continue;
    n++;
  }
  return n;
}
