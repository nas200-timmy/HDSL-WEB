// API client. All paths are relative so the app works under any mount point
// (docs/studio.md §0 boundary 2).

export class ApiError extends Error {
  code: string;
  status: number;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch(`api/${path}`, {
    method,
    headers: body ? { "Content-Type": "application/json" } : undefined,
    body: body ? JSON.stringify(body) : undefined,
    credentials: "same-origin",
  });
  const text = await res.text();
  const data = text ? JSON.parse(text) : {};
  if (!res.ok) throw new ApiError(res.status, data.error ?? "internal", data.message ?? res.statusText);
  return data as T;
}

export const api = {
  get: <T>(path: string) => request<T>("GET", path),
  post: <T>(path: string, body?: unknown) => request<T>("POST", path, body),
};

/** 模型能力标签（vision/reasoning/tools）；只返回 models.dev 查得到的模型。 */
export async function llmModelCaps(
  serviceId: string
): Promise<Record<string, { vision?: boolean; reasoning?: boolean; tools?: boolean }>> {
  return request("GET", `llm/models/caps?service=${encodeURIComponent(serviceId)}`);
}

/** 拉取（或读缓存）某个语言模型服务的模型列表；后端落盘，refresh=true 才走网络。 */
export async function llmModels(
  serviceId: string,
  refresh = false
): Promise<{ models: string[]; fetchedAt: number }> {
  return request("POST", "llm/services/models", { id: serviceId, refresh });
}

export interface Job {
  id: string;
  projectId: string | null;
  actor: string;
  kind: string;
  provider: string;
  model: string;
  requestJson: string;
  state: string;
  progress: number;
  queuePosition: number | null;
  costEstimate: number;
  costActual: number | null;
  errorCode: string | null;
  errorMessage: string | null;
  clientRequestId: string;
  attempts: number;
  createdAt: number;
  startedAt: number | null;
  finishedAt: number | null;
}

export interface Asset {
  id: string;
  kind: string;
  mime: string;
  width: number | null;
  height: number | null;
  dominantColor: string | null;
  prompt: string | null;
  model: string | null;
  provider: string | null;
  seed: number | null;
  paramsJson: string | null;
  parentAssetId: string | null;
  source: string;
  rating: number;
  favorite: boolean;
  createdAt: number;
}

export interface ProviderInfo {
  id: string;
  capabilities: string[];
  configured: boolean;
  keys: { id: string; label: string; keyTail: string; baseUrl: string | null }[];
  models: {
    id: string;
    version: string;
    inputSchema: Record<string, unknown>;
    pricing: { unitCents: number; unit: string };
    supportsChinesePrompt: boolean;
    chineseTextRender: boolean;
  }[];
}

export const fmtCents = (cents: number) => `¥${(cents / 100).toFixed(2)}`;

export function newClientRequestId(): string {
  return crypto.randomUUID();
}

export interface Board {
  id: string;
  name: string;
  kind: "normal" | "smart";
  rule: string | null;
  count: number;
}

export interface LlmProfileInfo {
  id: string;
  label: string;
  defaultModel: string;
  configured: boolean;
  baseUrl?: string;
  model?: string;
  keyTail?: string;
}

export interface ChatLine {
  role: "user" | "assistant";
  text: string;
  reasoning?: string;
  tools?: { name: string; result: Record<string, unknown> }[];
}

/** 会话（后端 /api/chat/conversations）。 */
export interface ChatSession {
  id: string;
  title: string;
  createdAt: number;
  updatedAt: number;
  llmService?: string | null;
  llmModel?: string | null;
  mediaProvider?: string | null;
  mediaModel?: string | null;
  reasoningEffort?: string | null;
  lastMessage?: string | null;
  messageCount?: number;
}

export interface ChatMessage {
  id: string;
  role: string;
  content: string;
  reasoning?: string | null;
  toolCalls?: string | null;
  createdAt: number;
}

export interface ChatSessionDetail extends ChatSession {
  messages: ChatMessage[];
}

/** POST /api/chat 是 SSE——POST 的 SSE 不能用 EventSource，得手撕流。 */
export async function streamChat(
  body: {
    message: string;
    conversationId?: string | null;
    projectId?: string | null;
    llm?: string | null;
    /** 语言模型 id 覆盖（会话/输入条上的模型下拉） */
    model?: string | null;
    reasoningEffort?: string | null;
    mediaProvider?: string | null;
    mediaModel?: string | null;
  },
  on: {
    meta?: (conversationId: string, title?: string) => void;
    delta?: (text: string) => void;
    toolStart?: (name: string, args: Record<string, unknown>) => void;
    tool?: (name: string, result: Record<string, unknown>) => void;
    approval?: (info: {
      id: string;
      tool: string;
      summary: string;
      context?: { command?: string; cwd?: string; purpose?: string };
      timeoutSeconds: number;
    }) => void;
    reasoning?: (text: string) => void;
    error?: (code: string, message: string) => void;
  },
  signal?: AbortSignal
): Promise<void> {
  const res = await fetch("api/chat", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    credentials: "same-origin",
    signal,
  });
  if (!res.ok || !res.body) {
    const text = await res.text();
    let parsed: { error?: string; message?: string } = {};
    try {
      parsed = JSON.parse(text);
    } catch {
      /* not json */
    }
    throw new ApiError(res.status, parsed.error ?? "internal", parsed.message ?? res.statusText);
  }
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let event = "";
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split("\n");
    buffer = lines.pop() ?? "";
    for (const line of lines) {
      if (line.startsWith("event:")) {
        event = line.slice(6).trim();
      } else if (line.startsWith("data:")) {
        const data = JSON.parse(line.slice(5).trim());
        if (event === "meta") on.meta?.(data.conversationId, data.title);
        else if (event === "delta") on.delta?.(data.text);
        else if (event === "tool_start") on.toolStart?.(data.name, data.args ?? {});
        else if (event === "tool") on.tool?.(data.name, data.result);
        else if (event === "reasoning") on.reasoning?.(data.text);
        else if (event === "approval") on.approval?.(data);
        else if (event === "error") on.error?.(data.code, data.message);
      } else if (line === "") {
        event = "";
      }
    }
  }
}
