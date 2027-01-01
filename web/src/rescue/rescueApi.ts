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
  archived?: boolean;
  pinned?: boolean;
}

export interface RescueHistoryMessage {
  role: string;
  content?: string;
  /** 模型这一步的思考过程文本（只供审查，不回传给模型；旧会话没有该字段） */
  thinking?: string;
  /** 产生该条 assistant 回复的模型 id（多模型会话按归属区分展示） */
  model?: string;
  images?: string[];
  /** 附件元数据（与聊天页 ChatAttachment 同形；图片缩略图/预览走附件 URL） */
  attachments?: import("../types").ChatAttachment[];
  runtimeContext?: boolean;
  injectedContext?: boolean;
  /** 服务端写入的用户消息来源；外部无头调用为 external_headless。 */
  origin?: string;
  toolCalls?: { id: string; name: string; arguments: string }[];
  toolCallId?: string;
  name?: string;
  isError?: boolean;
}

/** 上下文构成估算（与聊天页 ChatContextUsage 同形；用于占用浮窗的三块拆分）。 */
export interface RescueContextBreakdown {
  system: number;
  history: number;
  attachments: number;
  images?: number;
  max?: number;
  source?: string;
}

/** 子代理记录的转录步骤（与 ChatItem 时间线的 TimelineEntry 同形，由前端转换成时间线）。 */
export interface RescueSubagentEntry {
  kind: "text" | "thinking" | "tool";
  text?: string;
  id?: string;
  name?: string;
  args?: Record<string, unknown>;
  argsRaw?: string;
  pending?: boolean;
  result?: string;
  isError?: boolean;
}

/** 子代理的一次运行；agent_id 不变，每轮使用新的 task_id。 */
export interface RescueSubagentRun {
  prompt: string;
  taskId: string;
  callId?: string;
  status: string;
  startedAt: number;
  endedAt?: number;
  result?: string;
}

/** 一个子代理的完整记录：快照/JSONL 的 `subagent` 行，也用于 SSE 事件。 */
export interface RescueSubagent {
  id: string;
  description: string;
  subagentType: string;
  callId?: string;
  callIds?: string[];
  prompt?: string;
  status: string;
  taskId?: string;
  runInBackground?: boolean;
  resumed?: boolean;
  runCount?: number;
  stopReason?: string;
  error?: string;
  runs?: RescueSubagentRun[];
  startedAt?: number;
  endedAt?: number;
  entries?: RescueSubagentEntry[];
  result?: string;
  /** 子 Agent 继承的模型 id 与思考挡位（展示在任务标签下方） */
  model?: string;
  reasoningLevel?: string;
}

export interface RescueTask {
  id: string;
  kind: "process" | "agent" | string;
  command: string;
  status: string;
  exitCode: number;
  startedAt: number;
  finishedAt: number;
  description?: string;
  agentId?: string;
  subagentType?: string;
  callId?: string;
  detached?: boolean;
}

export interface PresentedArtifact {
  path: string;
  name?: string;
  size?: number;
  mime?: string;
  description?: string;
  isHtml?: boolean;
  downloadUrl?: string;
  rawUrl?: string;
}

export interface RescueSession {
  id: string;
  title: string;
  model: string;
  connectionId?: string;
  workspace?: string;
  archiveCount?: number;
  contextWindow?: number;
  contextTokens?: number;
  contextPercent?: number;
  /** 上下文上限来源（manual/probe/vendor/builtin/catalog/table）。 */
  contextSource?: string;
  contextBreakdown?: RescueContextBreakdown;
  /** 会话累计计费用量（跨回合、跨压缩保留）。 */
  sessionInputTokens?: number;
  sessionOutputTokens?: number;
  /** used 是不是纯估算（服务商还没返回过用量）。 */
  contextEstimated?: boolean;
  /** 最近一步的 completion tokens（浮窗「本轮输出」）。 */
  lastOutputTokens?: number;
  protocol: string;
  baseUrl: string;
  permissionMode: string;
  /** 思考挡位；空字符串 = 模型默认。与聊天页 ThinkingPicker 的取值一致。 */
  reasoningLevel?: string;
  /** 会话级子 Agent 模型（空 = 不设置，默认跟随主会话）。 */
  subagentModel?: string;
  subagentModelConnectionId?: string;
  /** `preferred` = 常用默认模型，仍可显式覆盖；`enforced` = 强制锁定；`inherit` = 跟随主会话。 */
  subagentModelMode?: string;
  /** `preferred` 模式下多选的常用候选模型池（首选排第一）。 */
  subagentModelPool?: { connectionId?: string; model: string }[];
  running: boolean;
  /** 当前这一步模型正在流式输出的思考/正文（尚未写入 history，断线重连快照用）。 */
  liveThinking?: string;
  liveText?: string;
  elevated: boolean;
  elevatedUntil: number;
  /** B（实例管理 scope）与 C（面板 API token）的授权状态；token 原文永不下发。 */
  auth?: RescueAuthStatus;
  panelApiBase?: string;
  history: RescueHistoryMessage[];
  stagedQueue?: StagedQueueItem[];
  pendingApproval?: RescueEvent;
  /** 并行子代理可同时产生多张待审批卡：完整队列（旧的在前） */
  pendingApprovals?: RescueEvent[];
  todos?: { title: string; status: string }[];
  planMode?: boolean;
  planContent?: string;
  tasks?: RescueTask[];
  /** 子代理记录（含转录：思考/正文/工具调用与结果）。 */
  subagents?: RescueSubagent[];
  /** 模型通过 present 交付的文件汇总。 */
  deliverables?: PresentedArtifact[];
  pendingQuestion?: RescueEvent;
  pendingPlan?: RescueEvent;
}

export interface StagedQueueItem {

  id: string;
  kind: "steer" | "queue";
  text: string;
  addedAt: number;
}

export interface RescueAuthStatus {
  developerElevated: boolean;
  developerUntil: number;
  developerScopes: string[];
  panelToken: {
    configured: boolean;
    scopes?: string[];
    expiresAt?: number;
  };
  panelApiBase?: string;
}

export interface RescueAuthResult {
  ok?: boolean;
  elevated?: boolean;
  error?: string;
  scopes?: string[];
  expiresAt?: number;
  auth?: RescueAuthStatus;
}

export interface PermissionRuleItem {
  decision: "allow" | "ask" | "deny";
  pattern: string;
  reason?: string;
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

/// AskUserQuestion 的一道结构化选择题（kimi-code 同款：2-4 个选项，
/// UI 自动补一个自由输入的「其他」）。
export interface RescueQuestionItem {
  question: string;
  header?: string;
  options?: { label: string; description?: string }[];
  multi_select?: boolean;
}

export interface RescueEvent {
  stagedQueue?: StagedQueueItem[];
  type: string;
  running?: boolean;
  text?: string;
  /** 外部无头调用注入的用户消息事件带服务端来源标记。 */
  origin?: string;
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
    /** false = 解释器/高风险程序，不提供「本会话同意」。 */
    sessionApprovable?: boolean;
    alwaysAllowRule?: string;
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
  archiveCount?: number;
  contextWindow?: number;
  contextTokens?: number;
  contextPercent?: number;
  contextSource?: string;
  contextBreakdown?: RescueContextBreakdown;
  sessionInputTokens?: number;
  sessionOutputTokens?: number;
  contextEstimated?: boolean;
  lastOutputTokens?: number;
  todos?: { title: string; status: string }[];
  planMode?: boolean;
  planContent?: string;
  tasks?: RescueTask[];
  questions?: RescueQuestionItem[];
  plan?: string;
  options?: { label: string; description?: string }[];
  description?: string;
  subagentType?: string;
  /** subagent_* 事件：对应主会话里的 Agent 工具调用 id */
  callId?: string;
  /** subagent_start 事件：子代理收到的完整任务提示词 */
  prompt?: string;
  /** subagent_start / subagent_end 事件：开始与结束的时间戳 */
  startedAt?: number;
  endedAt?: number;
  taskId?: string;
  agentId?: string;
  runInBackground?: boolean;
  resumed?: boolean;
  runCount?: number;
  stopReason?: string;
  error?: string;
  /** subagent_start 事件：子代理继承的思考挡位（model 字段见上方） */
  reasoningLevel?: string;
  status?: string;
  questionId?: string;
  images?: string[];
  /** user / user_injected 事件携带的附件（与历史消息同形的 ChatAttachment） */
  attachments?: import("../types").ChatAttachment[];
  state?: string; // ssh_connect_status: connecting/connected/failed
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
    const humanMsg = body && typeof body === "object" && typeof (body as { message?: unknown }).message === "string"
      ? (body as { message: string }).message : "";
    const errCode = body && typeof body === "object" && typeof (body as { error?: unknown }).error === "string"
      ? (body as { error: string }).error : "";
    const message = humanMsg || errCode || `请求失败（HTTP ${res.status}）`;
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
  sshCards: () =>
    request<{ cards: import("./SshHostCards").SshCardInfo[]; history: import("./SshHostCards").SshHistoryItem[] }>("/api/rescue/ssh/cards"),
  sshConnect: async (body: {
    host: string; port: number; username: string; authType: "password" | "publickey";
    password?: string; keyPath?: string; passphrase?: string; keyManaged?: boolean; label?: string; backend?: string;
  }) => {
    const card = await request<import("./SshHostCards").SshCardInfo & { error?: string; message?: string }>(
      "/api/rescue/ssh/connect", jsonInit("POST", body));
    // Defense in depth: never treat an error payload or non-card object as a successful connect,
    // even if an upstream handler returned HTTP 200 by mistake.
    if (!card || card.error || typeof card.id !== "string" || !card.id.startsWith("sshs-")) {
      throw new Error(card?.message || card?.error || "连接未成功建立（未返回有效会话卡片）");
    }
    return card;
  },
  cancelStaged: (sessionId: string, itemId: string) =>
    request<{ removed: boolean; stagedQueue: import("./rescueApi").StagedQueueItem[] }>(
      `/api/rescue/sessions/${encodeURIComponent(sessionId)}/staged/${encodeURIComponent(itemId)}`,
      { method: "DELETE" }),
  injectQueued: (sessionId: string, itemIds?: string[]) =>
    request<{ injected: number; running: boolean; startedTurn?: boolean; stagedQueue: StagedQueueItem[] }>(
      `/api/rescue/sessions/${encodeURIComponent(sessionId)}/inject-staged`,
      jsonInit("POST", itemIds && itemIds.length > 0 ? { itemIds } : {})),
  sshStopCard: (id: string) =>
    request<import("./SshHostCards").SshCardInfo>(`/api/rescue/ssh/cards/${encodeURIComponent(id)}/stop`, jsonInit("POST", {})),
  sshBrowse: (path: string) =>
    request<{ path: string; parent: string; entries: { name: string; path: string; isDirectory: boolean; size: number; looksLikeKey: boolean }[] }>(
      `/api/rescue/ssh/browse?path=${encodeURIComponent(path)}`),
  sshSftpList: (cardId: string, remotePath: string) =>
    request<{ remotePath: string; entries: { name: string; isDirectory: boolean; size: number }[] }>(
      `/api/rescue/ssh/cards/${encodeURIComponent(cardId)}/sftp/ls?remotePath=${encodeURIComponent(remotePath)}`),
  sshSftpUpload: async (cardId: string, file: File, remoteDir: string) => {
    const fd = new FormData();
    fd.append("file", file);
    fd.append("remotePath", remoteDir);
    const resp = await fetch(`/api/rescue/ssh/cards/${encodeURIComponent(cardId)}/sftp/upload`, { method: "POST", body: fd });
    const data = await resp.json();
    if (!resp.ok || data.error) throw new Error(data.message || "上传失败");
    return data as { uploaded: boolean; remotePath: string; size: number };
  },
  sshSftpDownloadUrl: (cardId: string, remotePath: string) =>
    `/api/rescue/ssh/cards/${encodeURIComponent(cardId)}/sftp/download?remotePath=${encodeURIComponent(remotePath)}`,
  sshDeleteHistory: (historyId: string) =>
    request<{ removed: boolean }>(`/api/rescue/ssh/history/${encodeURIComponent(historyId)}`, { method: "DELETE" }),
  sshDismissCard: (cardId: string) =>
    request<{ removed?: boolean; error?: string; message?: string }>(`/api/rescue/ssh/cards/${encodeURIComponent(cardId)}`, { method: "DELETE" }),

  listSessions: () => request<{ sessions: RescueSessionItem[] }>("/api/rescue/sessions"),
  createSession: (title: string, connectionId: string, model: string | null, permissionMode: string, workspace?: string,
                  reasoningLevel?: string) =>
    request<RescueSession>("/api/rescue/sessions", jsonInit("POST", {
      title, connectionId, model, permissionMode, workspace,
      ...(reasoningLevel ? { reasoningLevel } : {}),
    })),
  openSession: (id: string) => request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}`),
  archiveSession: (id: string, archived: boolean) =>
    request<{ ok: boolean; archived: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/archive`,
      jsonInit("POST", { archived })),
  pinSession: (id: string, pinned: boolean) =>
    request<{ ok: boolean; pinned: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/pin`,
      jsonInit("POST", { pinned })),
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
  setSubagentModelPolicy: (id: string, mode: string, models: { connectionId?: string; model: string }[]) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/subagent-model`, jsonInit("POST", { mode, models })),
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
  artifactPreviewText: (path: string, sessionId?: string) =>
    request<{ path: string; name: string; size: number; mime: string; content: string }>(
      `/api/rescue/artifact-preview?path=${encodeURIComponent(path)}${sessionId ? `&sessionId=${encodeURIComponent(sessionId)}` : ""}`,
    ),
  deliverables: (sessionId?: string) =>
    request<{ files: PresentedArtifact[] }>(
      `/api/rescue/deliverables${sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ""}`,
    ),
  addWorkspace: (path: string) =>
    request<{ workspaces: string[] }>("/api/rescue/workspaces", jsonInit("POST", { path })),
  setWorkspace: (id: string, workspace: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/workspace`, jsonInit("POST", { workspace })),
  cancel: (id: string) =>
    request<{ ok: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/cancel`, jsonInit("POST", {})),
  stopTask: (id: string, taskId: string) =>
    request<{ stopped: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/stop-task`, jsonInit("POST", { taskId })),
  resumeAgent: (id: string, agentId: string, prompt: string) =>
    request<{ started: boolean; agentId: string; taskId: string; status: string }>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/resume-agent`, jsonInit("POST", { agentId, prompt }),
    ),
  setMode: (id: string, mode: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/mode`, jsonInit("POST", { mode })),
  approve: (id: string, approvalId: string, choice: string, reason?: string) =>
    request<{ resolved: boolean }>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/approval`,
      jsonInit("POST", { approvalId, choice, reason }),
    ),
  listPermissionRules: () => request<{ rules: PermissionRuleItem[] }>("/api/rescue/permission-rules"),
  addPermissionRule: (decision: string, pattern: string, reason?: string) =>
    request<{ rules: PermissionRuleItem[] }>(
      "/api/rescue/permission-rules", jsonInit("POST", { decision, pattern, reason })),
  removePermissionRule: (decision: string, pattern: string) =>
    request<{ rules: PermissionRuleItem[] }>(
      "/api/rescue/permission-rules", jsonInit("DELETE", { decision, pattern })),
  setPlanMode: (id: string, enabled: boolean) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/plan-mode`, jsonInit("POST", { enabled })),
  answerQuestion: (id: string, questionId: string, answers: unknown[]) =>
    request<{ resolved: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/answer`, jsonInit("POST", { questionId, answers })),
  resolvePlan: (id: string, decision: Record<string, unknown>) =>
    request<{ ok: boolean }>(`/api/rescue/sessions/${encodeURIComponent(id)}/plan`, jsonInit("POST", { decision })),
  renameSession: (id: string, title: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/rename`, jsonInit("POST", { title })),
  forkSession: (id: string, afterUserTurnOrdinal?: number) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/fork`,
      jsonInit("POST", afterUserTurnOrdinal != null ? { afterUserTurnOrdinal } : {})),
  undo: (id: string, opts?: number | { userTurnOrdinal?: number; count?: number }) => {
    const body = typeof opts === "number"
      ? { userTurnOrdinal: opts }
      : (opts ?? {});
    return request<RescueSession & {
      undoPrompt?: string;
      undoImages?: string[];
      undoAttachments?: import("../types").ChatAttachment[];
      undoFiles?: { path: string; action: string; times: number }[];
    }>(`/api/rescue/sessions/${encodeURIComponent(id)}/undo`, jsonInit("POST", body));
  },
  compact: (id: string, instruction?: string) =>
    request<RescueSession>(`/api/rescue/sessions/${encodeURIComponent(id)}/compact`, jsonInit("POST", { instruction })),
  exportMd: (id: string) =>
    request<{ markdown: string }>(`/api/rescue/sessions/${encodeURIComponent(id)}/export`, jsonInit("POST", {})),
  elevate: (id: string, password: string) =>
    request<RescueAuthResult & { until?: number; scopes?: string }>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/elevate`,
      jsonInit("POST", { password }),
    ),
  /** 部分授权：用 agent 密码按面板设置里允许的上限生成细粒度 token（需已有开发者提权窗口）。 */
  agentAuth: (id: string, password: string, scopes: string[]) =>
    request<RescueAuthResult>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/agent-auth`,
      jsonInit("POST", { password, scopes }),
    ),
  /** 粘贴已有 token（或设置页复制的整段提示词）解析并保存到会话。 */
  setPanelToken: (id: string, text: string) =>
    request<RescueAuthResult>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/panel-token`,
      jsonInit("POST", { text }),
    ),
  /** 撤销本会话的 B scope 与 C token。 */
  revokeAuth: (id: string) =>
    request<RescueAuthResult>(
      `/api/rescue/sessions/${encodeURIComponent(id)}/revoke-auth`,
      jsonInit("POST", {}),
    ),
};

export interface RescueStreamHandle {
  stop: () => void;
  /**
   * Resolves once the connection is usable: the initial `snapshot` event has
   * been delivered (so the caller can safely send a message right after), or
   * the connection failed / timed out waiting for it.
   */
  ready: Promise<void>;
  /** Timestamp (ms) of the last bytes received — heartbeat events included. */
  lastActivity: () => number;
}

/// 服务端每 15 秒发一次 heartbeat 事件（带会话 running，兼作保活）；超过这个时间
/// 连心跳都没收到，说明连接已经半开（手机切网、休眠唤醒后常见），主动断开让上层重连。
const STREAM_IDLE_TIMEOUT_MS = 45_000;
/// 兼容不发送初始 snapshot 的旧服务端：等待首个事件的上限。
const STREAM_READY_FALLBACK_MS = 8_000;

/// 订阅一个会话的 SSE 事件流。
///
/// `ready` 在收到服务端的首个 `snapshot` 事件（或超时/失败）后才 resolve，
/// 让调用方在发送第一条消息前确认：监听已挂上且当前状态已应用——否则
/// 「断线重连后立刻发送」可能被快照覆盖刚加的乐观气泡，或在监听建立前丢事件。
///
/// 连接被服务端关闭、网络错误或 45 秒收不到任何字节（包括 heartbeat）时
/// 触发 `onClosed`（只会触发一次；调用 `stop()` 主动停止时不会触发），
/// 上层据此自动重连并重新拿到快照。旧实现没有重连，手机切网/锁屏后连接
/// 悄悄死掉，界面就一直停在「正在处理…」，直到刷新页面。
export function subscribeRescueStream(
  sessionId: string,
  onEvent: (event: RescueEvent) => void,
  onClosed?: (info?: { status?: number }) => void,
): RescueStreamHandle {
  const controller = new AbortController();
  let stopped = false;
  let readyResolved = false;
  let closedReported = false;
  let lastActivity = Date.now();
  let idleTimer: ReturnType<typeof setTimeout> | null = null;
  let readyTimer: ReturnType<typeof setTimeout> | null = null;
  let resolveReady: () => void = () => {};
  const ready = new Promise<void>((resolve) => {
    resolveReady = resolve;
  });

  const clearTimers = () => {
    if (idleTimer != null) {
      clearTimeout(idleTimer);
      idleTimer = null;
    }
    if (readyTimer != null) {
      clearTimeout(readyTimer);
      readyTimer = null;
    }
  };
  const finishReady = () => {
    if (readyResolved) return;
    readyResolved = true;
    if (readyTimer != null) {
      clearTimeout(readyTimer);
      readyTimer = null;
    }
    resolveReady();
  };
  const reportClosed = (info?: { status?: number }) => {
    if (stopped || closedReported) return;
    closedReported = true;
    clearTimers();
    finishReady();
    onClosed?.(info);
  };
  const armIdle = () => {
    if (idleTimer != null) clearTimeout(idleTimer);
    idleTimer = setTimeout(() => {
      if (stopped || closedReported) return;
      controller.abort();
      reportClosed();
    }, STREAM_IDLE_TIMEOUT_MS);
  };
  armIdle();
  readyTimer = setTimeout(finishReady, STREAM_READY_FALLBACK_MS);

  (async () => {
    try {
      const res = await fetch(`/api/rescue/sessions/${encodeURIComponent(sessionId)}/stream`, {
        credentials: "same-origin",
        cache: "no-store",
        signal: controller.signal,
        headers: { Accept: "text/event-stream" },
      });
      if (!res.ok || !res.body) {
        reportClosed({ status: res.status });
        return;
      }
      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = "";
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        lastActivity = Date.now();
        armIdle();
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
                  // The server always leads with its snapshot; once applied
                  // the send path may proceed.
                  finishReady();
                }
              }
            }
          }
        }
      }
      reportClosed();
    } catch {
      reportClosed();
    }
  })();

  return {
    stop: () => {
      stopped = true;
      clearTimers();
      finishReady();
      controller.abort();
    },
    ready,
    lastActivity: () => lastActivity,
  };
}
