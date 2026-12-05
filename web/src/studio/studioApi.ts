// Studio API 客户端——走面板的实例代理（/i/<instanceId>/api/...）
// Studio 的后端仍然独立运行，但前端已经合并进面板 SPA，
// 所有 API 调用都通过面板的 Jetty 反代到 Studio 的进程。

import { withBase } from "../base";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import type {
  ChatAttachment, ChatAttachmentText, ChatModelCapabilities, ChatModelInfo,
} from "../types";

export class StudioApiError extends Error {
  code: string;
  status: number;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
    this.name = "StudioApiError";
  }
}

/** 创建一个绑定到特定实例的 Studio API 客户端 */
export function createStudioApi(instanceId: string) {
  const prefix = `/i/${instanceId}/`;

  async function fetchOnce<T>(method: string, path: string, body?: unknown): Promise<T> {
    const url = withBase(`${prefix}api/${path}`);
    const res = await fetch(url, {
      method,
      headers: body ? { "Content-Type": "application/json" } : undefined,
      body: body ? JSON.stringify(body) : undefined,
      credentials: "same-origin",
    });
    const text = await res.text();
    const data = text ? JSON.parse(text) : {};
    if (!res.ok) {
      const code = data.error ?? "internal";
      const message = data.message ?? res.statusText;
      // 把 code 带进 message：面板的 isElevationRequired 按文案识别提权要求。
      throw new StudioApiError(res.status, code, `${code}: ${message}`);
    }
    return data as T;
  }

  /** multipart 上传（输入条附件）：不走 JSON，也要跟普通请求一样处理提权重试。 */
  async function uploadOnce<T>(path: string, form: FormData): Promise<T> {
    const url = withBase(`${prefix}api/${path}`);
    const res = await fetch(url, {
      method: "POST",
      body: form,
      credentials: "same-origin",
    });
    const text = await res.text();
    const data = text ? JSON.parse(text) : {};
    if (!res.ok) {
      const code = data.error ?? "internal";
      const message = data.message ?? res.statusText;
      throw new StudioApiError(res.status, code, `${code}: ${message}`);
    }
    return data as T;
  }

  async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
    try {
      return await fetchOnce<T>(method, path, body);
    } catch (error) {
      // 开发者守卫（scope=all）会连 /i/* 读一起拦下。既然 Studio 已经是面板的
      // 一部分，就沿用面板的提权弹窗：输一次密码，重试这一条请求。
      if (isElevationRequired(error) && (await requestDeveloperPassword())) {
        return await fetchOnce<T>(method, path, body);
      }
      throw error;
    }
  }

  async function upload<T>(path: string, file: File): Promise<T> {
    const form = new FormData();
    form.append("file", file);
    try {
      return await uploadOnce<T>(path, form);
    } catch (error) {
      if (isElevationRequired(error) && (await requestDeveloperPassword())) {
        return await uploadOnce<T>(path, form);
      }
      throw error;
    }
  }

  return {
    get: <T>(path: string) => request<T>("GET", path),
    post: <T>(path: string, body?: unknown) => request<T>("POST", path, body),
    put: <T>(path: string, body?: unknown) => request<T>("PUT", path, body),
    delete: <T>(path: string) => request<T>("DELETE", path),
    /** multipart 上传单个文件（输入条附件） */
    upload: <T>(path: string, file: File) => upload<T>(path, file),
    /** 获取实例代理下的资源 URL（缩略图、产物文件等） */
    assetUrl: (path: string) => withBase(`${prefix}${path}`),
    /** 实例代理下的 API URL（给 SSE/fetch 用） */
    apiUrl: (path: string) => withBase(`${prefix}api/${path}`),
  };
}

export type StudioApi = ReturnType<typeof createStudioApi>;

// ============ 类型定义（从 Studio 原版 api.ts 搬过来）============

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
  jobId: string | null;
  /** generated / uploaded / derived；上传的参考图不能被当成任务产物。 */
  source?: string | null;
  favorite: boolean;
  rating: number;
  tags: string;
  createdAt: number;
}

/** 风格档案/角色卡的一张参考图；role 决定它在生成配方里的位置。 */
export interface StyleReference {
  assetId: string;
  role: "style" | "subject";
}

/** GET/POST /api/styles、/api/characters 的档案形状（kind 区分两张表）。 */
export interface StyleProfile {
  id: string;
  kind: "style" | "character";
  name: string;
  description: string;
  /** 风格片段 / 角色卡正向片段。 */
  positive: string;
  negative: string;
  references: StyleReference[];
  referenceAssetIds: string[];
  aliases: string[];
  /** 角色卡外观锚点（风格档案为空串）。 */
  appearance: string;
  defaultSize: string;
  defaultQuality: "" | "draft" | "final" | string;
  enabled: boolean;
  /** 内置预设：可停用、可改内容，不可删除。 */
  builtin: boolean;
  paramsOverride?: Record<string, unknown>;
  createdAt: number;
}

export interface ProviderModel {
  id: string;
  /** image / video / audio / text / unknown（后端按 id 判定）。 */
  kind?: string;
  version?: string;
  inputSchema?: Record<string, unknown>;
  pricing?: { unitCents: number; unit: string };
  supportsChinesePrompt?: boolean;
  chineseTextRender?: boolean;
  deprecatedAt?: string | null;
}

export interface ProviderKey {
  id: string;
  label: string;
  keyTail: string;
  baseUrl: string | null;
}

export interface ProviderInfo {
  id: string;
  /** 后端的 provider 只有 id；显示名走 providerLabel()。 */
  label?: string;
  configured: boolean;
  capabilities: string[];
  keys?: ProviderKey[];
  models: ProviderModel[];
  /** 最近一次「拉取模型」的结果（含 kind），落盘在实例数据目录。 */
  pulled?: { id: string; kind?: string }[];
}

/** 供应商中文名；后端只给 id。 */
export function providerLabel(id: string): string {
  const names: Record<string, string> = {
    placeholder: "内置演示",
    siliconflow: "硅基流动",
    fal: "fal.ai",
    qianwen: "千问 MaaS（订阅）",
    "qianwen-paid": "千问 MaaS（按量）",
    runway: "Runway",
    ark: "火山方舟（Seedance）",
    luma: "Luma（Ray）",
    vidu: "Vidu",
    kling: "可灵 Kling",
    minimax: "MiniMax（海螺）",
    "minimax-image": "MiniMax（H3 Image）",
    bailian: "阿里云百炼",
    comfyui: "ComfyUI",
  };
  return names[id] ?? id;
}

/**
 * 模型能不能干这类活。后端 ModelSpec 不带 capability，只能按模型 id 判断——
 * 与老 Studio 的 modelSupports 同一套规则（视频/音频/重绘关键词）。
 */
export function modelSupports(capability: string, modelId: string): boolean {
  const id = modelId.toLowerCase();
  const video = /t2v|i2v|flf|frame|video|kling|hailuo|seedance|gen4(?!_image)|ray-|veo|sora|pika|luma|vidu|pixverse/.test(id);
  const audio = /tts|music|sfx|audio/.test(id);
  const inpaint = /inpaint/.test(id);
  switch (capability) {
    case "T2I":
      return !video && !audio && !inpaint;
    case "T2V":
    case "I2V":
    case "V2V":
      return video;
    case "FLF2V":
      return /flf|frame/.test(id);
    case "INPAINT":
      return inpaint;
    case "TTS":
    case "MUSIC":
    case "SFX":
      return audio;
    default:
      return false;
  }
}

/** 某供应商在某个能力下可用的模型（provider 声明能力 + 模型 id 规则）。 */
export function modelsFor(provider: ProviderInfo, capability: "T2I" | "T2V"): ProviderModel[] {
  const caps = provider.capabilities ?? [];
  if (!caps.includes(capability)) return [];
  return (provider.models ?? []).filter((m) => modelSupports(capability, m.id));
}

/** 语言模型能力：直接复用面板的 ChatModelCapabilities（来源由面板交接给出）。 */
export type LlmCapabilities = ChatModelCapabilities;

export interface LlmProfileInfo {
  id: string;
  label: string;
  builtin: boolean;
  configured: boolean;
  model: string;
  baseUrl: string;
  keyTail: string;
  /** 是否面板继承账户；面板账户的 models 随启动交接到达，首屏不再拉 /models。 */
  panel?: boolean;
  /** 与面板聊天 ModelPicker 相同的形状：模型 + 能力徽标。 */
  models?: ChatModelInfo[];
  /** 服务默认模型的能力；查不到时后端返回保守值（全 false / source=unknown）。 */
  capabilities?: LlmCapabilities;
}

export interface ChatSession {
  id: string;
  title: string;
  createdAt: number;
  updatedAt: number;
  llmService: string | null;
  llmModel: string | null;
  mediaProvider: string | null;
  mediaModel: string | null;
  /** 服务端按模型 id 分类出的图片/视频类型；用于切回会话时恢复输入条模式。 */
  mediaKind?: string | null;
  /** 会话级联网搜索开关；输入条按钮据此恢复开启态。 */
  webSearch?: boolean;
  messageCount?: number;
  lastMessage?: string | null;
}

export interface ChatMessage {
  id: string;
  role: "user" | "assistant" | "system";
  content: string | null;
  reasoning: string | null;
  toolCalls: string | null;
  createdAt: number;
  /** 输入条附件与消息的关联（图片/视频/文本），刷新后仍能显示缩略图。 */
  attachments?: {
    assetId?: string;
    id?: string;
    name?: string;
    mime?: string;
    kind?: string;
    size?: number;
    role?: string;
  }[] | null;
  /** 会话读取时按 tool_calls_json 里的 jobId 对账出来的任务信息。 */
  jobId?: string | null;
  /** 一条消息里的全部任务（分镜/批量），轮询到的产物按 jobId 归位。 */
  jobIds?: string[] | null;
  jobState?: string | null;
  jobError?: string | null;
  /**
   * 仍在等审批的任务。审批卡是瞬时 UI，流结束后会用服务端消息覆盖本地消息；
   * 服务端把待审批任务一并带回，刷新/重载后审批卡才不会消失。
   */
  pendingApprovals?: {
    jobId: string;
    prompt?: string;
    model?: string;
    costEstimate?: number;
    index?: number;
    total?: number;
    shot?: number;
  }[];
  /** DONE 任务的产物（按 job_id 查 asset 表），刷新后直接渲染。 */
  assets?: {
    id: string;
    kind: string;
    mime?: string | null;
    width?: number | null;
    height?: number | null;
    prompt?: string | null;
  }[];
  /** 按任务分组的产物（jobId → assets），用于同一条消息里多次生成的分段展示。 */
  jobAssets?: Record<string, {
    id: string;
    kind: string;
    mime?: string | null;
    width?: number | null;
    height?: number | null;
    prompt?: string | null;
  }[]> | null;
}

export interface ChatSessionDetail {
  id: string;
  title: string;
  mediaProvider?: string | null;
  mediaModel?: string | null;
  mediaKind?: string | null;
  /** 会话级联网搜索开关。 */
  webSearch?: boolean;
  /** 这一轮还在服务端跑：内容边流边落库，前端据此继续跟着读。 */
  streaming?: boolean;
  messages: ChatMessage[];
}

/** 附件上传结果（POST /api/assets/upload）；`id` 与 `assetId` 同值。 */
export interface UploadedAsset {
  id: string;
  assetId?: string;
  kind: string;
  mime: string;
  width?: number | null;
  height?: number | null;
  deduplicated?: boolean;
}

/** GET/POST /api/chat/settings */
export interface ChatSettings {
  directInContext: boolean;
}

/**
 * 输入条附件：与面板同一个接口契约（POST /api/chat/attachments，multipart
 * 字段 file），返回的 `id` 同时就是 Studio 素材 id，可当 references 的 assetId。
 */
export function uploadChatAttachment(api: StudioApi, file: File): Promise<ChatAttachment> {
  return api.upload<ChatAttachment>("chat/attachments", file);
}

/** 附件的原文件 URL（图片/视频/PDF 预览、文本读取都走它）。 */
export function chatAttachmentUrl(api: StudioApi, id: string): string {
  return api.assetUrl(`api/chat/attachments/${encodeURIComponent(id)}`);
}

/** 附件下载 URL（Content-Disposition: attachment）。 */
export function chatAttachmentDownloadUrl(api: StudioApi, id: string): string {
  return api.assetUrl(`api/chat/attachments/${encodeURIComponent(id)}?download=1`);
}

/** 文本附件分页读取（AttachmentPreview 复用面板组件时用）。 */
export function chatAttachmentText(
  api: StudioApi,
  id: string,
  offset: number,
  limit: number
): Promise<ChatAttachmentText> {
  return api.get<ChatAttachmentText>(
    `chat/attachments/${encodeURIComponent(id)}/text?offset=${offset}&limit=${limit}`
  );
}

/** `/api/assets` 直接返回数组；历史实现也有 `{assets}` 的包法，两种都收。 */
export function assetList(res: Asset[] | { assets?: Asset[] } | null | undefined): Asset[] {
  if (Array.isArray(res)) return res;
  return res?.assets ?? [];
}

export function fmtCents(cents: number): string {
  return `¥${(cents / 100).toFixed(2)}`;
}

export function newClientRequestId(): string {
  return crypto.randomUUID();
}

/** 模型能力标签（vision/reasoning/tools + 上下文），来自面板交接的能力表。 */
export async function llmModelCaps(
  api: StudioApi,
  serviceId: string
): Promise<Record<string, LlmCapabilities>> {
  return api.get(`llm/models/caps?service=${encodeURIComponent(serviceId)}`);
}

/** 拉取（或读缓存）某个语言模型服务的模型列表；面板账户直接读交接数据。 */
export async function llmModels(
  api: StudioApi,
  serviceId: string,
  refresh = false
): Promise<{ models: string[]; fetchedAt: number }> {
  return api.post("llm/services/models", { id: serviceId, refresh });
}

/** 流式聊天（SSE） */
export function streamChat(
  apiUrl: (path: string) => string,
  body: {
    conversationId: string | null;
    content: string;
    llm?: string;
    model?: string;
    reasoningEffort?: string;
    mediaProvider?: string;
    mediaModel?: string;
    /** 输入条上的生成参数：画幅、张数、草稿/正式。 */
    size?: string;
    n?: number;
    quality?: string;
    clientRequestId?: string;
    /** 生成参考：直出/生成工具用的 image/video（role=subject/first）。 */
    references?: {
      role: string;
      assetId: string;
      name?: string;
      mime?: string;
      kind?: string;
      size?: number;
    }[];
    /** 会话级联网搜索开关：agent 据此决定是否下发 web_search 工具。 */
    webSearch?: boolean;
    /** 这一轮用哪个搜索服务商（bocha/deepseek/...）；不填 = 跟随面板默认。 */
    searchProvider?: string;
    /** 重新生成：沿用会话里最后一条 user 消息，不再追加重复的 user。 */
    regenerate?: boolean;
    /** 输入条上的全部附件（含文本），只用于把附件与消息关联、刷新后显示。 */
    attachments?: {
      assetId: string;
      name?: string;
      mime?: string;
      kind?: string;
      size?: number;
    }[];
  },
  onEvent: (event: string, data: unknown) => void,
  signal?: AbortSignal
): Promise<string> {
  return new Promise((resolve, reject) => {
    const url = apiUrl("chat");
    const fetchPromise = fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
      credentials: "same-origin",
      signal,
    });

    fetchPromise
      .then(async (res) => {
        if (!res.ok) {
          const text = await res.text();
          reject(new Error(`HTTP ${res.status}: ${text}`));
          return;
        }
        const reader = res.body?.getReader();
        if (!reader) {
          reject(new Error("No response body"));
          return;
        }
        const decoder = new TextDecoder();
        let buffer = "";
        let conversationId = "";
        let currentEvent = "message";

        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          const lines = buffer.split("\n");
          buffer = lines.pop() || "";

          for (const line of lines) {
            if (line.startsWith("event:")) {
              currentEvent = line.slice(6).trim();
            } else if (line.startsWith("data:")) {
              const data = line.slice(5).trim();
              try {
                const parsed = JSON.parse(data);
                if (parsed.conversationId) conversationId = parsed.conversationId;
                // 把 SSE 事件名一起交给回调：delta / reasoning / tool / meta / error。
                onEvent(currentEvent, parsed);
              } catch {
                onEvent(currentEvent, data);
              }
            }
          }
        }
        resolve(conversationId);
      })
      .catch(reject);
  });
}

// ============ 外观：聊天头像（后端 AppearanceServlet）============

/** 谁的头像：美术 agent 或用户自己。 */
export type AvatarWho = "assistant" | "user";

export interface AppearanceState {
  background: boolean;
  avatars: Record<AvatarWho, { set: boolean; version: number }>;
}

export async function appearanceState(api: StudioApi): Promise<AppearanceState> {
  const state = await api.get<AppearanceState>("appearance/state");
  return {
    background: Boolean(state?.background),
    avatars: {
      assistant: {
        set: Boolean(state?.avatars?.assistant?.set),
        version: state?.avatars?.assistant?.version ?? 0,
      },
      user: {
        set: Boolean(state?.avatars?.user?.set),
        version: state?.avatars?.user?.version ?? 0,
      },
    },
  };
}

/** 上传裁剪好的头像，返回新的版本号（给 <img> 做 cache busting）。 */
export async function uploadAvatar(
  api: StudioApi, who: AvatarWho, file: File
): Promise<number> {
  const result = await api.upload<{ version?: number }>(`appearance/avatar/${who}`, file);
  return result?.version ?? Date.now();
}

export async function removeAvatar(api: StudioApi, who: AvatarWho): Promise<void> {
  await api.post(`appearance/avatar/${who}/remove`, {});
}

/** 头像图片地址；`version` 变了浏览器才会重取。 */
export function avatarImageUrl(api: StudioApi, who: AvatarWho, version: number): string {
  return api.assetUrl(`api/appearance/avatar/${who}?v=${version}`);
}
