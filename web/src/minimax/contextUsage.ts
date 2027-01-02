import type { ContextComponent, ContextSnapshot, MessageItem } from "./types.ts";

type Dict = Record<string, unknown>;

function rec(v: unknown): Dict {
  return v !== null && typeof v === "object" && !Array.isArray(v) ? (v as Dict) : {};
}

function str(v: unknown, fallback = ""): string {
  if (typeof v === "string") return v;
  if (typeof v === "number" && Number.isFinite(v)) return String(v);
  return fallback;
}

function num(v: unknown, fallback = 0): number {
  if (typeof v === "number" && Number.isFinite(v)) return v;
  if (typeof v === "string" && v.trim() !== "" && Number.isFinite(Number(v))) return Number(v);
  return fallback;
}

function first(o: Dict, ...keys: string[]): unknown {
  for (const k of keys) {
    const v = o[k];
    if (v !== undefined && v !== null) return v;
  }
  return undefined;
}

/** 上游 context_usage 允许的组件类型（对齐 MiniMax Code runtime tHm）。 */
const KNOWN_COMPONENT_KINDS = new Set([
  "SYSTEM_PROMPT",
  "MEMORY",
  "TOOLS",
  "SKILLS",
  "MESSAGES",
  "OTHER",
]);

function nonNegativeOrUndefined(v: unknown): number | undefined {
  const n = num(v, NaN);
  return Number.isFinite(n) && n >= 0 ? n : undefined;
}

export function normalizeContextComponents(raw: unknown): ContextComponent[] {
  if (!Array.isArray(raw)) return [];
  const out: ContextComponent[] = [];
  for (const item of raw) {
    const o = rec(item);
    const kind = str(o.kind).toUpperCase();
    const tokens = nonNegativeOrUndefined(o.tokens);
    if (!KNOWN_COMPONENT_KINDS.has(kind) || tokens === undefined) continue;
    out.push({ kind, tokens });
  }
  return out;
}

export interface RawContextUsage {
  usedTokens: number;
  contextWindowTokens: number;
  source?: string;
  components: ContextComponent[];
}

function parseContextUsageObject(v: unknown): RawContextUsage | undefined {
  const o = rec(v);
  if (Object.keys(o).length === 0) return undefined;
  const used = nonNegativeOrUndefined(first(o, "used_tokens", "usedTokens"));
  const win = nonNegativeOrUndefined(first(o, "context_window_tokens", "contextWindowTokens"));
  if (used === undefined || win === undefined || win <= 0) return undefined;
  return {
    usedTokens: used,
    contextWindowTokens: win,
    source: str(first(o, "total_count_source", "totalCountSource")) || undefined,
    components: normalizeContextComponents(o.components),
  };
}

/**
 * 从一条消息或流式 chunk 的原始 JSON 对象提取 context_usage。
 * 上游 bWd 会把 context_usage 挂在 agent_message / agent_message_chunk 顶层，
 * 历史落库消息也可能只在 raw_json 里保留 context_usage。
 */
export function extractContextUsage(raw: unknown): RawContextUsage | undefined {
  const o = rec(raw);
  const direct = parseContextUsageObject(first(o, "context_usage", "contextUsage"));
  if (direct) return direct;
  const rawJson = first(o, "raw_json", "rawJson");
  if (typeof rawJson === "string" && rawJson.trim()) {
    try {
      const parsed = rec(JSON.parse(rawJson));
      return parseContextUsageObject(first(parsed, "context_usage", "contextUsage"));
    } catch {
      return undefined;
    }
  }
  if (rawJson && typeof rawJson === "object") {
    const parsed = rec(rawJson);
    return parseContextUsageObject(first(parsed, "context_usage", "contextUsage"));
  }
  return undefined;
}

/**
 * 与官方 getContextSnapshot (swa) 同口径：从消息列表末尾往前找第一条带 context_usage 的消息。
 */
export function snapshotFromMessages(messages: MessageItem[], fallbackWindow?: number): ContextSnapshot | null {
  for (let i = messages.length - 1; i >= 0; i--) {
    const m = messages[i];
    if (m.contextUsed !== undefined && m.contextUsed >= 0) {
      const win = m.contextWindow || fallbackWindow || 0;
      if (win > 0) {
        return {
          usedTokens: m.contextUsed,
          contextWindowTokens: win,
          source: m.contextSource,
          components: m.contextComponents ?? [],
        };
      }
    }
  }
  return null;
}

export function formatTokenCount(n: number | undefined): string {
  if (n === undefined || !Number.isFinite(n)) return "—";
  const v = Math.max(0, Math.round(n));
  if (v >= 1_000_000) return (v / 1_000_000).toFixed(2) + "M";
  if (v >= 1_000) return (v / 1_000).toFixed(1) + "K";
  return String(v);
}

export function formatTokensExact(n: number | undefined): string {
  if (n === undefined || !Number.isFinite(n)) return "未知";
  return String(Math.max(0, Math.round(n))).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

/** 官方上下文窗口档位文案：400000 → 400K，1000000 → 1M。 */
export function formatContextWindowLabel(tokens: number | undefined): string {
  if (!tokens || !Number.isFinite(tokens) || tokens <= 0) return "—";
  if (tokens % 1000000 === 0) return `${tokens / 1000000}M`;
  if (tokens % 1000 === 0) return `${tokens / 1000}K`;
  return formatTokenCount(tokens);
}

const COMPONENT_LABELS: Record<string, string> = {
  SYSTEM_PROMPT: "系统提示",
  MEMORY: "记忆",
  TOOLS: "工具定义",
  SKILLS: "技能",
  MESSAGES: "对话消息",
  OTHER: "其他",
};

const COMPONENT_COLORS: Record<string, string> = {
  SYSTEM_PROMPT: "#0094FC",
  MEMORY: "#6E5AE6",
  TOOLS: "#008E94",
  SKILLS: "#D97706",
  MESSAGES: "#3B82F6",
  OTHER: "#9CA3AF",
};

export function contextComponentLabel(kind: string): string {
  return COMPONENT_LABELS[kind] ?? kind;
}

export interface ContextSegment {
  kind: string;
  label: string;
  tokens: number;
  /** 占总窗口比例 0~1（用于堆叠条宽度）。 */
  windowRatio: number;
  color: string;
}

/** 把 context_usage.components 转成弹层分段条数据；异常总和不超窗口。 */
export function buildContextSegments(snapshot: ContextSnapshot | null): ContextSegment[] {
  if (!snapshot || snapshot.contextWindowTokens <= 0) return [];
  const win = snapshot.contextWindowTokens;
  const valid = snapshot.components.filter((c) => c.tokens > 0);
  if (valid.length === 0) {
    return [{
      kind: "USED",
      label: "已用上下文",
      tokens: snapshot.usedTokens,
      windowRatio: Math.min(1, Math.max(0, snapshot.usedTokens / win)),
      color: COMPONENT_COLORS.MESSAGES,
    }];
  }
  const total = valid.reduce((sum, c) => sum + c.tokens, 0);
  // 组件求和若超过窗口或明显偏离 usedTokens，按 usedTokens 归一，保证分段之和不超过实际占用。
  const target = total > snapshot.usedTokens && snapshot.usedTokens > 0 ? snapshot.usedTokens : total;
  const scale = target / total;
  let remainingRatio = Math.min(1, Math.max(0, snapshot.usedTokens / win));
  return valid.map((c, idx) => {
    const tokens = Math.round(c.tokens * scale);
    let ratio = idx === valid.length - 1
      ? Math.max(0, remainingRatio)
      : Math.min(remainingRatio, Math.max(0, (c.tokens * scale) / win));
    if (idx === valid.length - 1) ratio = Math.min(ratio, remainingRatio);
    remainingRatio = Math.max(0, remainingRatio - ratio);
    return {
      kind: c.kind,
      label: contextComponentLabel(c.kind),
      tokens,
      windowRatio: ratio,
      color: COMPONENT_COLORS[c.kind] ?? "#9CA3AF",
    };
  });
}

export interface CompactionErrorInfo {
  kind: "nothing" | "compacting" | "busy" | "timeout" | "error";
  message: string;
}

/** 把 request-compaction 的失败响应映射成人话提示（上游 key 由 api.ts 放进 err.code）。 */
export function classifyCompactionError(status: number | undefined, code: string | undefined, rawMessage: string): CompactionErrorInfo {
  const c = code || "";
  const m = rawMessage || "";
  const hay = `${c} ${m}`.toLowerCase();
  if (c === "NOTHING_TO_COMPACT" || hay.includes("nothing_to_compact") || hay.includes("nothing to compact")) {
    return { kind: "nothing", message: "当前上下文内容还不多，暂无可压缩的部分。" };
  }
  if (c === "local_session_compacting" || hay.includes("local_session_compacting") || hay.includes("compaction is active")) {
    return { kind: "compacting", message: "正在压缩上下文中，请稍候，不要重复提交。" };
  }
  if (
    c === "local_session_busy"
    || c === "local_session_has_queued_messages"
    || c === "local_session_mutating"
    || hay.includes("local_session_busy")
    || hay.includes("local_session_has_queued_messages")
    || hay.includes("session is busy")
    || hay.includes("active turn")
  ) {
    return { kind: "busy", message: "会话正在执行任务，请等当前回合结束或先点停止后再压缩。" };
  }
  if (status === 502 || status === 504 || hay.includes("响应头超时") || hay.includes("timeout") || hay.includes("timed out")) {
    return { kind: "timeout", message: "等待压缩结果超时：运行时可能仍在后台压缩，请稍后刷新上下文占用确认，不要立即重复点击。" };
  }
  return { kind: "error", message: `上下文压缩失败：${m || "未知错误"}` };
}
