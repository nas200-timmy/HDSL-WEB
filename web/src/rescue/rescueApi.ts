/*
 * Rescue（应急修复）前端 API 封装：REST + SSE 事件流。
 *
 * 与面板其他模块一致走同源 cookie 鉴权与相对路径（由后端注入的 <base> 解析），
 * SSE 用 fetch + ReadableStream 自己解析，避免 EventSource 的重连行为不可控。
 */

export interface RescueConnection {
  id: string;
  displayName: string;
  protocol: string;
  maskedKey: string;
  defaultModel?: string;
  models: string[];
  source: string;
  billingKind?: string;
  vendor?: string;
  modelCapabilities?: Record<string, import("../types").ChatModelCapabilities>;
}

export interface RescueSessionItem {
  id: string;
  title: string;
  model: string;
  createdAt: number;
  running: boolean;
}

export interface RescueHistoryMessage {
  role: string;
  content?: string;
  images?: string[];
  /** 附件元数据（与聊天页 ChatAttachment 同形；图片缩略图/预览走附件 URL） */
  attachments?: import("../types").ChatAttachment[];
  runtimeContext?: boolean;
  injectedContext?: boolean;
  toolCalls?: { id: string; name: string; arguments: string }[];
  toolCallId?: string;
  name?: string;
  isError?: boolean;
}

export interface RescueSession {
  id: string;
  title: string;
  model: string;
  connectionId?: string;
  workspace?: string;
  contextWindow?: number;
  contextTokens?: number;
  contextPercent?: number;
  protocol: string;
  baseUrl: string;
  permissionMode: string;
  /** 思考挡位；空字符串 = 模型默认。与聊天页 ThinkingPicker 的取值一致。 */
  reasoningLevel?: string;
  running: boolean;
  elevated: boolean;
  elevatedUntil: number;
  history: RescueHistoryMessage[];
  pendingApproval?: RescueEvent;
  todos?: { title: string; status: string }[];
  planMode?: boolean;
  planContent?: string;
  tasks?: { id: string; command: string; status: string; exitCode: number; startedAt: number; finishedAt: number }[];
  pendingQuestion?: RescueEvent;
  pendingPlan?: RescueEvent;
}

export interface RescueStatus {
  enabled: boolean;
  running: boolean;
  acknowledgedAt: number;
  lastStartedAt: number;
  activeSessions: number;
  workspace: string;
}

export interface RescueBootstrap {
  connections: RescueConnection[];
  defaultConnectionId?: string;
  sessions: RescueSessionItem[];
  workspace: string;
  workspaces?: string[];
  defaultWorkspace?: string;
  dataDir: string;
  status: RescueStatus;
}

export interface RescueEvent {
  type: string;
  text?: string;
  name?: string;
  id?: string;
  arguments?: string;
  result?: string;
  isError?: boolean;
  reason?: string;
  approvalId?: string;
  choice?: string;
  tool?: string;
  preview?: string;
  summary?: string;
  risk?: string;
  scope?: string;
  context?: {
    command?: string;
    cwd?: string;
    purpose?: string;
    scopeKey?: string;
    outsideWorkspace?: boolean;
    workspace?: string;
  };
  inputTokens?: number;
  outputTokens?: number;
  message?: string;
  kind?: string;
  mode?: string;
  model?: string;
  connectionId?: string;
  /** reasoning_changed 事件：新的思考挡位（空字符串 = 模型默认） */
  level?: string;
  title?: string;
  workspace?: string;
  command?: string;
  contextWindow?: number;
  contextTokens?: number;
  contextPercent?: number;
  todos?: { title: string; status: string }[];
  planMode?: boolean;
  planContent?: string;
  tasks?: { id: string; command: string; status: string; exitCode: number; startedAt: number; finishedAt: number }[];
  questions?: { question: string; header?: string; options?: { label: string; description?: string }[]; multi_select?: boolean }[];
  plan?: string;
  options?: { label: string; description?: string }[];
  description?: string;
  subagentType?: string;
  status?: string;
  questionId?: string;
  images?: string[];
}

class RescueApiError extends Error {
  constructor(public status: number, message: string) {
    super(message);
  }
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  let res: Response;
  try {
    res = await fetch(path, { credentials: "same-origin", cache: "no-store", ...init });
  } catch {
    throw new RescueApiError(0, "无法连接服务器");
  }
  const text = res.status === 204 ? "" : await res.text();
  const body = text ? safeJson(text) : null;
  if (!res.ok) {
    const message =
      body && typeof body === "object" && typeof (body as { error?: unknown }).error === "string"
        ? (body as { error: string }).error
        : `请求失败（HTTP ${res.status}）`;
    throw new RescueApiError(res.status, message);
  }
  return body as T;
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

function jsonInit(method: string, body: unknown): RequestInit {
  return { method, headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) };
}

export interface RescueOverview {
  status: RescueStatus;
  statusText: string;
  launchLog: string;
}

export interface RescueCheckpoint {
  backupName: string;
  originalPath?: string;
  size: number;
  modifiedAt: number;
}

export const rescueApi = {
  status: () => request<RescueStatus>("/api/rescue/status"),
  start: (acknowledge: boolean) =>
    request<RescueStatus>("/api/rescue/start", jsonInit("POST", { acknowledge })),
  stop: () => request<RescueStatus>("/api/rescue/stop", jsonInit("POST", {})),
  setPolicy: (enabled: boolean) =>
    request<RescueStatus>("/api/rescue/policy", jsonInit("PUT", { enabled })),
  overview: () => request<RescueOverview>("/api/rescue/overview"),
  checkpoints: () => request<{ checkpoints: RescueCheckpoint[] }>("/api/rescue/checkpoints"),
  restoreCheckpoint: (sessionId: string | null | undefined, file: string) =>
    request<{ ok: boolean }>(
      "/api/rescue/checkpoints/restore",
      jsonInit("POST", sessionId ? { sessionId, file } : { file }),
    ),
  bootstrap: () => request<RescueBootstrap>("/api/rescue/bootstrap"),
  listSessions: () => request<{ sessions: RescueSessionItem[] }>("/api/rescue/sessions"),
  createSession: (title: string, connectionId: string, model: string | null, permissionMode: string, workspace?: string,
                  reasoningLevel?: string) =>
    request<RescueSession>("/api/rescue/sessions", jsonInit("POST", {
      title, connectionId, model, permissionMode, workspace,
      ...(reasoningLevel ? { reasoningLevel } : {}),
    })),
  openSession: (id: string) => request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}`),
  deleteSession: (id: string) =>
    request<{ deleted: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}`, { method: "DELETE" }),
  sendMessage: (id: string, text: string, opts?: { images?: string[]; attachments?: string[]; delivery?: string }) =>
    request<{ started: boolean }>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/messages`,
      jsonInit("POST", {
        text,
        ...(opts?.images && opts.images.length > 0 ? { images: opts.images } : {}),
        ...(opts?.attachments && opts.attachments.length > 0 ? { attachments: opts.attachments } : {}),
        ...(opts?.delivery ? { delivery: opts.delivery } : {}),
      }),
    ),
  setModel: (id: string, connectionId: string | undefined, model: string | undefined) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/model`, jsonInit("POST", { connectionId, model })),
  setReasoning: (id: string, level: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/reasoning`, jsonInit("POST", { level })),
  uploadAttachment: (sessionId: string | undefined, file: File) => {
    const fd = new FormData();
    fd.append("file", file);
    return request<import("../types").ChatAttachment>(
      `/api/rescue/attachments${sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ""}`,
      { method: "POST", body: fd },
    );
  },
  attachmentUrl: (id: string) => `/api/rescue/attachments/${encodeURIComponent(id)}`,
  attachmentDownloadUrl: (id: string) =>
    `/api/rescue/attachments/${encodeURIComponent(id)}?download=1`,
  attachmentText: (id: string, offset = 0, limit = 65536) =>
    request<import("../types").ChatAttachmentText>(
      `/api/rescue/attachments/${encodeURIComponent(id)}/text?offset=${offset}&limit=${limit}`,
    ),
  searchFiles: (q: string, sessionId?: string) =>
    request<{ paths: string[] }>(
      `/api/rescue/files/search?q=${encodeURIComponent(q)}${sessionId ? `&sessionId=${encodeURIComponent(sessionId)}` : ""}`,
    ),
  workspaceFiles: (path?: string, sessionId?: string) => {
    const q = new URLSearchParams();
    if (path) q.set("path", path);
    if (sessionId) q.set("sessionId", sessionId);
    const s = q.toString();
    return request<{ path: string; entries: { name: string; path: string; dir: boolean; size?: number }[] }>(
      `/api/rescue/files${s ? `?${s}` : ""}`,
    );
  },
  workspaceFile: (path: string, sessionId?: string) =>
    request<{ path: string; size: number; content: string }>(
      `/api/rescue/file?path=${encodeURIComponent(path)}${sessionId ? `&sessionId=${encodeURIComponent(sessionId)}` : ""}`,
    ),
  addWorkspace: (path: string) =>
    request<{ workspaces: string[] }>("/api/rescue/workspaces", jsonInit("POST", { path })),
  setWorkspace: (id: string, workspace: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/workspace`, jsonInit("POST", { workspace })),
  cancel: (id: string) =>
    request<{ ok: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/cancel`, jsonInit("POST", {})),
  setMode: (id: string, mode: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/mode`, jsonInit("POST", { mode })),
  approve: (id: string, approvalId: string, choice: string, reason?: string) =>
    request<{ resolved: boolean }>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/approval`,
      jsonInit("POST", { approvalId, choice, reason }),
    ),
  setPlanMode: (id: string, enabled: boolean) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/plan-mode`, jsonInit("POST", { enabled })),
  answerQuestion: (id: string, questionId: string, answers: unknown[]) =>
    request<{ resolved: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/answer`, jsonInit("POST", { questionId, answers })),
  resolvePlan: (id: string, decision: Record<string, unknown>) =>
    request<{ ok: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/plan`, jsonInit("POST", { decision })),
  renameSession: (id: string, title: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/rename`, jsonInit("POST", { title })),
  forkSession: (id: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/fork`, jsonInit("POST", {})),
  undo: (id: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/undo`, jsonInit("POST", {})),
  compact: (id: string, instruction?: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/compact`, jsonInit("POST", { instruction })),
  exportMd: (id: string) =>
    request<{ markdown: string }>(`/api/rescue/sessions/${encodeURIComponent(id)}/export`, jsonInit("POST", {})),
  elevate: (id: string, password: string) =>
    request<{ elevated: boolean; until?: number; scopes?: string; error?: string }>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/elevate`,
      jsonInit("POST", { password }),
    ),
};

export interface RescueStreamHandle {
  stop: () => void;
  /** Resolves once the SSE connection's headers arrived (listener is registered server-side). */
  ready: Promise<void>;
}

/// 订阅一个会话的 SSE 事件流。`ready` 让调用方在发送第一条消息前确认监听
/// 已经挂上——否则「新建会话后立即发送」会在监听建立前丢掉整轮事件。
export function subscribeRescueStream(
  sessionId: string,
  onEvent: (event: RescueEvent) => void,
  onClosed?: () => void,
): RescueStreamHandle {
  const controller = new AbortController();
  let stopped = false;
  let resolveReady: () => void = () => {};
  const ready = new Promise<void>((resolve) => {
    resolveReady = resolve;
  });

  (async () => {
    try {
      const res = await fetch(`/api/rescue/sessions/${encodeURIComponent(sessionId)}/stream`, {
        credentials: "same-origin",
        cache: "no-store",
        signal: controller.signal,
        headers: { Accept: "text/event-stream" },
      });
      if (!res.ok || !res.body) {
        resolveReady();
        onClosed?.();
        return;
      }
      resolveReady();
      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = "";
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        let idx;
        while ((idx = buffer.indexOf("\n\n")) >= 0) {
          const rawEvent = buffer.slice(0, idx);
          buffer = buffer.slice(idx + 2);
          for (const line of rawEvent.split("\n")) {
            if (line.startsWith("data:")) {
              const data = line.slice("data:".length).replace(/^ /, "");
              if (data && data !== "[DONE]") {
                const parsed = safeJson(data);
                if (parsed && typeof parsed === "object") {
                  onEvent(parsed as RescueEvent);
                }
              }
            }
          }
        }
      }
      if (!stopped) onClosed?.();
    } catch {
      resolveReady();
      if (!stopped) onClosed?.();
    }
  })();

  return {
    stop: () => {
      stopped = true;
      controller.abort();
    },
    ready,
  };
}
