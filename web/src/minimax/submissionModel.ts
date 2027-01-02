import { normalizeSession, rec, str } from "./normalize.ts";

export type AdmissionFailureAction = "queue" | "paused-prompt" | "fail";

export interface QueueItemView {
  itemId: string;
  content: string;
  status: string;
  failedReason: string;
  source: string;
}

export interface QueueSnapshotView {
  items: QueueItemView[];
  paused: boolean;
  pendingCount: number;
}

export interface TurnErrorInfo {
  message?: string;
  errorDetail?: string;
  errorCode?: number;
  errorSource?: string;
}

/** 从 Error / 响应对象中提取上游应用错误码（如 local_session_queue_paused）。 */
export function extractErrorKey(error: unknown): string {
  const o = rec(error);
  const direct = str(o.code) || str(o.key);
  if (direct && !/^\d+$/.test(direct)) return direct;
  const message = error instanceof Error ? error.message : str(o.message);
  const m = /\blocal_[a-z0-9_]+\b/.exec(message);
  return m ? m[0] : "";
}

/**
 * SendMessage 准入失败时的官方对齐处理（对应 local-runtime-v2 session-stream-delivery.ts）：
 * - queue-paused：必须先让用户选择（取消 / 保留队列继续 / 清空队列继续），绝不静默重试或丢草稿。
 * - busy / priority-blocked / compaction-active / 模式要求新回合：转入 /queue 排队，不丢提示词。
 * - 另一个 MCode 进程占用（消息含 another MCode process）不能往本进程队列塞，直接报错。
 */
export function classifyAdmissionFailure(status: number | undefined, code: string | undefined, message: string): AdmissionFailureAction {
  const c = (code || "").toLowerCase();
  const m = (message || "").toLowerCase();
  if (c === "local_session_queue_paused" || m.includes("queue is paused")) return "paused-prompt";
  if (m.includes("another mcode process")) return "fail";
  if (
    c === "local_session_busy"
    || c === "local_session_has_queued_messages"
    || c === "local_session_compacting"
    || c === "local_computer_use_requires_new_turn"
    || c === "local_plan_mode_requires_new_turn"
  ) {
    return "queue";
  }
  if (status === 409 && (m.includes("already has an active turn") || m.includes("queued message") || m.includes("compaction is active"))) {
    return "queue";
  }
  return "fail";
}

export function friendlyAdmissionError(status: number | undefined, code: string | undefined, message: string): string {
  const raw = (message || "").trim();
  const c = (code || "").toLowerCase();
  if (c === "local_session_queue_paused" || raw.toLowerCase().includes("queue is paused")) {
    return "会话队列处于暂停状态（手动停止或上次回合失败后会自动暂停），请选择继续方式后再发送。";
  }
  if (raw) return raw;
  return status ? `发送失败（HTTP ${status}）` : "发送失败，请检查网络与后端运行状态";
}

/** 回合终态 error 转可读中文；user-stop 是用户主动停止，不算错误（返回空串）。 */
export function describeTurnError(info: TurnErrorInfo): string {
  if ((info.errorSource || "").toLowerCase() === "user-stop") return "";
  const detail = (info.message || "").trim() || (info.errorDetail || "").trim();
  const lower = detail.toLowerCase();
  let prefix = "";
  if (lower.includes("context length") || lower.includes("context window") || lower.includes("maximum context") || lower.includes("上下文")) {
    prefix = "上下文超出或接近模型窗口限制";
  } else if (lower.includes("401") || lower.includes("unauthorized") || lower.includes("invalid api key") || lower.includes("authentication")) {
    prefix = "模型认证失败（请检查登录状态或 API Key）";
  } else if (lower.includes("429") || lower.includes("rate limit") || lower.includes("too many requests") || lower.includes("quota")) {
    prefix = "模型限流或额度不足";
  } else if (lower.includes("timeout") || lower.includes("timed out")) {
    prefix = "模型响应超时";
  } else if (lower.includes("compact")) {
    prefix = "上下文压缩未完成";
  }
  if (prefix && detail) return `${prefix}：${detail}`;
  if (detail) return detail;
  if (info.errorCode !== undefined && info.errorCode !== 0) return `任务执行失败（错误码 ${info.errorCode}）`;
  return "任务执行失败，模型未返回具体错误信息";
}

export function parseQueueSnapshot(raw: unknown): QueueSnapshotView {
  const o = rec(raw);
  const rawItems = Array.isArray(o.items) ? o.items : Array.isArray(raw) ? raw : [];
  const items: QueueItemView[] = rawItems.map((item) => {
    const it = rec(item);
    return {
      itemId: str(it.item_id ?? it.itemId ?? it.id),
      content: str(it.content ?? it.text ?? it.prompt),
      status: str(it.status, "queued"),
      failedReason: str(it.failed_reason ?? it.failedReason),
      source: str(it.source),
    };
  });
  const pending = items.filter((i) => i.status === "queued" || i.status === "paused" || i.status === "pending").length;
  const rawCount = o.pending_count ?? o.pendingCount;
  return {
    items,
    paused: o.paused === true,
    pendingCount: typeof rawCount === "number" && Number.isFinite(rawCount) ? rawCount : pending,
  };
}

export function pausedQueueBody(choice: "keep" | "clear"): Record<string, unknown> {
  const intent = choice === "clear" ? "paused-queue-clear" : "paused-queue-keep";
  return { client_intent: intent, clientIntent: intent };
}

export function enqueueBody(input: {
  content: string;
  model?: Record<string, unknown>;
  attachments?: Record<string, unknown>[];
  clientRequestId: string;
}): Record<string, unknown> {
  return {
    content: input.content,
    ...(input.model ? { model: input.model } : {}),
    ...(input.attachments && input.attachments.length > 0 ? { attachments: input.attachments } : {}),
    client_request_id: input.clientRequestId,
  };
}

/** 从会话列表响应里读取某个会话服务端真实 running 状态；找不到返回 null。 */
export function readSessionRunning(raw: unknown, sessionId: string): boolean | null {
  const o = rec(raw);
  const list = Array.isArray(o.sessions) ? o.sessions : Array.isArray(o.items) ? o.items : null;
  if (!list) return null;
  for (const item of list) {
    const s = normalizeSession(item);
    if (s.sessionId === sessionId) return s.running;
  }
  return null;
}
