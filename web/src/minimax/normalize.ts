import type {
  AccountState,
  MessageItem,
  ModelProviderRef,
  MessageUsage,
  ModelInfo,
  PermissionItem,
  QuestionItem,
  QuestionOption,
  QuestionStep,
  SessionItem,
  ToolCallItem,
} from "./types.ts";
import { extractContextUsage } from "./contextUsage.ts";

export type Dict = Record<string, unknown>;

export function rec(v: unknown): Dict {
  return v !== null && typeof v === "object" && !Array.isArray(v) ? (v as Dict) : {};
}

export function str(v: unknown, fallback = ""): string {
  if (typeof v === "string") return v;
  if (typeof v === "number" && Number.isFinite(v)) return String(v);
  return fallback;
}

export function num(v: unknown, fallback = 0): number {
  if (typeof v === "number" && Number.isFinite(v)) return v;
  if (typeof v === "string" && v.trim() !== "" && Number.isFinite(Number(v))) return Number(v);
  return fallback;
}

export function bool(v: unknown, fallback = false): boolean {
  if (typeof v === "boolean") return v;
  if (v === 1 || v === "1" || v === "true") return true;
  if (v === 0 || v === "0" || v === "false") return false;
  return fallback;
}

export function first(o: Dict, ...keys: string[]): unknown {
  for (const k of keys) {
    const v = o[k];
    if (v !== undefined && v !== null) return v;
  }
  return undefined;
}

function strList(v: unknown): string[] {
  if (!Array.isArray(v)) return [];
  return v.map((x) => str(x)).filter((x) => x.length > 0);
}

function numList(v: unknown): number[] {
  if (!Array.isArray(v)) return [];
  const out: number[] = [];
  for (const item of v) {
    const n = num(item);
    if (n > 0 && out.indexOf(n) < 0) out.push(n);
  }
  return out;
}

function strMap(v: unknown): Record<string, string> {
  const o = rec(v);
  const out: Record<string, string> = {};
  for (const k of Object.keys(o)) {
    const s = str(o[k]);
    if (s) out[k] = s;
  }
  return out;
}

/** 官方 i18n 映射的键是 zh-Hans / en；优先取中文，其次英文，最后任意一项。 */
const I18N_PREFERENCE = ["zh-Hans", "zh-CN", "zh", "zh-Hant", "zh-TW", "en"];

function pickI18n(v: unknown): string {
  const o = rec(v);
  const preferred = str(first(o, ...I18N_PREFERENCE));
  if (preferred) return preferred;
  const keys = Object.keys(o);
  return keys.length > 0 ? str(o[keys[0]]) : "";
}

/** 官方档位徽标是 {label:{en,zh-Hans}, style, link, tooltip:{en,zh-Hans}}。 */
function badgeFieldMap(v: unknown, field: "label" | "tooltip"): Record<string, string> {
  const o = rec(v);
  const out: Record<string, string> = {};
  for (const k of Object.keys(o)) {
    const picked = pickI18n(rec(o[k])[field]);
    if (picked) out[k] = picked;
  }
  return out;
}

export function normalizeModel(raw: unknown): ModelInfo {
  const o = rec(raw);
  const tc = rec(first(o, "thinking_config", "thinkingConfig"));
  const modalities = rec(o.modalities);
  const inputs = strList(modalities.input);
  // 线上 /models/list 返回扁平 context_limit / max_output_tokens；limit.{context,output} 只作兜底。
  const limit = rec(first(o, "limit"));
  return {
    providerId: str(first(o, "provider_id", "providerId")),
    modelId: str(first(o, "model_id", "modelId")),
    displayName: str(first(o, "display_name", "displayName"), str(first(o, "model_id", "modelId"))),
    providerName: str(first(o, "provider_name", "providerName"), str(first(o, "provider_id", "providerId"))),
    providerKind: str(first(o, "provider_kind", "providerKind")),
    providerSource: str(first(o, "provider_source", "providerSource")),
    configurationSource: str(first(o, "configuration_source", "configurationSource")),
    selected: bool(o.selected),
    variant: str(o.variant),
    supportedVariants: strList(first(o, "supported_variants", "supportedVariants")),
    effortOptions: strList(first(o, "effort_options", "effortOptions")),
    thinkingMode: str(first(tc, "mode"), ""),
    thinkingDefaultValue: str(first(tc, "default_value", "defaultValue"), ""),
    reasoning: typeof o.reasoning === "boolean" ? o.reasoning : undefined,
    defaultEffort: str(first(o, "default_effort", "defaultEffort"), ""),
    contextLimit: num(first(o, "context_limit", "contextLimit")) || num(first(limit, "context", "context_limit")),
    maxOutputTokens: num(first(o, "max_output_tokens", "maxOutputTokens")) || num(first(limit, "output", "output_tokens")),
    contextWindowOptions: numList(first(o, "context_window_options", "contextWindowOptions", "context_options")),
    contextWindowOptionHints: strMap(first(o, "context_window_option_hints", "contextWindowOptionHints", "context_option_hints")),
    contextWindowOptionBadges: badgeFieldMap(first(o, "context_window_option_badges", "contextWindowOptionBadges", "context_option_badges"), "label"),
    contextWindowOptionTooltips: badgeFieldMap(first(o, "context_window_option_badges", "contextWindowOptionBadges", "context_option_badges"), "tooltip"),
    defaultContextLimit: num(first(o, "default_context_limit", "defaultContextLimit")),
    advisorRecommended: bool(first(o, "advisor_recommended", "advisorRecommended")),
    imageInput: inputs.includes("image") || bool(first(o, "attachment")),
    enabled: bool(o.enabled, true),
  };
}

/** 供应商列表条目：模型选择器靠 source / kind 区分官方账号、面板账号与自建供应商。 */
export function normalizeProvider(raw: unknown): ModelProviderRef {
  const o = rec(raw);
  const id = str(first(o, "provider_id", "providerId", "id"));
  return {
    providerId: id,
    name: str(first(o, "name", "display_name", "provider_name"), id),
    source: str(first(o, "source", "provider_source", "providerSource")),
    kind: str(first(o, "kind", "provider_kind", "providerKind")),
    baseUrl: str(first(o, "base_url", "baseUrl", "baseURL")),
    enabled: bool(o.enabled, true),
  };
}

export function normalizeSession(raw: unknown): SessionItem {
  const o = rec(raw);
  const st = rec(o.status);
  const caps = rec(first(o, "conversation_capabilities", "conversationCapabilities"));
  const statusType = num(first(st, "status_type", "statusType"), -1);
  return {
    sessionId: str(first(o, "session_id", "sessionId")),
    agentName: str(first(o, "agent_name", "agentName"), "mavis"),
    title: str(o.title),
    workspaceDir: str(first(o, "workspace_dir", "workspaceDir")),
    archived: bool(o.archived),
    createdAt: num(first(o, "created_at", "createdAt")),
    updatedAt: num(first(o, "updated_at", "updatedAt")),
    lastActiveAt: num(first(o, "last_active_at", "lastActiveAt"), num(first(o, "updated_at", "updatedAt"))),
    running: statusType === 1,
    pinned: bool(first(o, "pinned", "is_pinned", "isPinned")),
    statusType,
    interactionMode: num(first(o, "interaction_mode", "interactionMode")),
    effectiveModel: str(first(o, "effective_model", "effectiveModel")),
    effectiveModelVariant: str(first(o, "effective_model_variant", "effectiveModelVariant")),
    canFork: bool(caps.fork, true),
    canRewind: bool(caps.rewind, true),
  };
}

export function normalizeToolCall(raw: unknown): ToolCallItem {
  const o = rec(raw);
  return {
    id: str(first(o, "tool_call_id", "toolCallId")),
    name: str(first(o, "tool_name", "toolName"), "tool"),
    status: num(first(o, "tool_call_status", "toolCallStatus"), 1),
    args: str(first(o, "tool_call_args", "toolCallArgs")),
    result: str(first(o, "tool_call_result_data", "toolCallResultData")),
    durationMs: num(first(o, "tool_call_duration_ms", "toolCallDurationMs")) || undefined,
    parentId: str(first(o, "parent_tool_call_id", "parentToolCallId")) || undefined,
  };
}

function normalizeMessageAttachments(raw: unknown): MessageItem["attachments"] {
  if (!Array.isArray(raw) || raw.length === 0) return undefined;
  const out: NonNullable<MessageItem["attachments"]> = [];
  for (const item of raw) {
    const a = rec(item);
    const meta = rec(a.meta);
    const local = rec(a.local);
    const fileName = str(first(meta, "file_name", "fileName") ?? first(a, "file_name", "fileName")) || "附件";
    const mimeType = str(first(meta, "mime_type", "mimeType") ?? first(a, "mime_type", "mimeType")) || "application/octet-stream";
    const filePath = str(first(local, "file_path", "filePath") ?? first(a, "file_path", "filePath")) || undefined;
    const dataUrlRaw = str(first(local, "data_url", "dataUrl") ?? first(a, "data_url", "preview_url")) || undefined;
    const dataUrl = dataUrlRaw && dataUrlRaw.startsWith("data:image/") ? dataUrlRaw : undefined;
    const sizeRaw = num(first(meta, "size_bytes", "sizeBytes") ?? first(a, "size_bytes", "file_size", "size"));
    out.push({
      fileName,
      mimeType,
      filePath,
      sizeBytes: sizeRaw > 0 ? sizeRaw : undefined,
      dataUrl,
      isImage: mimeType.toLowerCase().startsWith("image/"),
    });
  }
  return out.length > 0 ? out : undefined;
}

/** 上游运行时消息类型枚举（Ps）：AgentContent=1、AgentToolCall=2、SystemEvent=3。 */
const MSG_TYPE_SYSTEM_EVENT = 3;

/**
 * 判断一条原始消息是不是运行时的「系统事件」而不是对话消息。
 *
 * 上游（@minimax-ai/code）会把 todo_updated、runtime.warning、entitlement_limit_reached 等
 * 系统事件包装成 AgentMessage（外层 type=2）推送和落库：顶层没有 role、msg_type=3，
 * msg_content 是 {"eventType":..., ...} JSON。上游自己的客户端按 msg_type !== SystemEvent
 * 判定可见正文，把这些帧路由给待办/警告状态投影；网页工作台若不剔除，就会把 JSON 当助手正文渲染。
 */
export function isSystemEventMessage(raw: unknown): boolean {
  const o = rec(raw);
  const inner = rec(first(o, "agent_message", "agentMessage"));
  const src = Object.keys(inner).length > 0 ? inner : o;
  const msgType = num(first(src, "msg_type", "msgType", "message_type", "messageType"), -1);
  if (msgType === MSG_TYPE_SYSTEM_EVENT) return true;
  const id = str(first(src, "msg_id", "msgId"));
  if (id.startsWith("todo_") || id.startsWith("entitlement_")) return true;
  if (str(src.role)) return false;
  const content = str(first(src, "msg_content", "msgContent"));
  if (!content.startsWith("{")) return false;
  try {
    const parsed = JSON.parse(content) as Record<string, unknown> | null;
    return Boolean(parsed && typeof parsed === "object" && typeof parsed.eventType === "string");
  } catch {
    return false;
  }
}

/** 快照与分页接口的原始 messages 数组 → 对话消息列表（统一剔除系统事件行与无 id 项）。 */
export function normalizeConversationMessages(rawList: unknown[]): MessageItem[] {
  return rawList.map(normalizeMessage).filter((m) => m.id && !m.systemEvent);
}

export function normalizeMessage(raw: unknown): MessageItem {
  const o = rec(raw);
  const cu = extractContextUsage(o);
  const contextUsed = cu?.usedTokens;
  const contextWindow = cu?.contextWindowTokens;
  const contextSource = cu?.source;
  const contextComponents = cu?.components;
  const u = rec(o.usage);
  let usage: MessageUsage | undefined;
  if (Object.keys(u).length > 0) {
    usage = {
      totalTokens: num(first(u, "total_tokens", "totalTokens", "total")) || undefined,
      contextWindow: num(first(u, "context_window", "contextWindow")) || undefined,
      inputTokens: num(first(u, "input_tokens", "inputTokens", "input")) || undefined,
      outputTokens: num(first(u, "output_tokens", "outputTokens", "output")) || undefined,
    };
  }
  const resolvedContextWindow = contextWindow ?? usage?.contextWindow;
  const actions = rec(o.actions);
  const toolsRaw = first(o, "tool_calls", "toolCalls");
  const toolCalls = Array.isArray(toolsRaw) ? toolsRaw.map(normalizeToolCall) : [];
  const rawText = str(first(o, "msg_content", "msgContent"));
  const deliverables: string[] = [];
  let text = rawText;
  const blockRe = /<deliver-assets>([\s\S]*?)<\/deliver-assets>/g;
  let bm: RegExpExecArray | null;
  while ((bm = blockRe.exec(rawText)) !== null) {
    const inner = bm[1];
    const tagRe = /<media\b([^>]*)>/g;
    let tm: RegExpExecArray | null;
    while ((tm = tagRe.exec(inner)) !== null) {
      const attrs = tm[1];
      const cap = /caption\s*=\s*"([^"]*)"/.exec(attrs)?.[1] ?? "";
      const src = /src\s*=\s*"([^"]*)"/.exec(attrs)?.[1] ?? "";
      const name = cap || src.split("/").pop() || src;
      if (name) deliverables.push(name);
    }
  }
  if (deliverables.length > 0 || rawText.includes("<deliver-assets>")) {
    text = rawText.replace(/<deliver-assets>[\s\S]*?<\/deliver-assets>/g, "").trim();
  }
  const pe = o.preparation_error;
  const peRec = rec(pe);
  const errorText = str(o.error) || str(peRec.message) || (typeof pe === "string" ? pe.trim() : "");
  const und = rec(o.undelivered);
  const isUndelivered = o.kind === "undelivered" || Object.keys(und).length > 0;
  return {
    id: str(first(o, "msg_id", "msgId")),
    role: str(o.role, "assistant"),
    text,
    thinking: str(first(o, "thinking_content", "thinkingContent")),
    thinkingMs: num(first(o, "thinking_duration_ms", "thinkingDurationMs")) || undefined,
    timestamp: num(o.timestamp),
    toolCalls,
    kind: str(o.kind) || undefined,
    finishReason: str(first(o, "finish_reason", "finishReason")) || undefined,
    errorText: errorText || undefined,
    undeliveredReason: isUndelivered ? (str(und.reason) || str(und.failure) || "turn_ended") : undefined,
    turnId: str(first(o, "turn_id", "turnId")) || undefined,
    usage,
    contextUsed,
    contextWindow: resolvedContextWindow,
    contextSource,
    contextComponents,
    deliverables,
    canFork: bool(actions.fork),
    canRewind: bool(actions.rewind),
    attachments: normalizeMessageAttachments(o.attachments),
    ...(isSystemEventMessage(o) ? { systemEvent: true } : {}),
  };
}

export function normalizePermission(raw: unknown): PermissionItem {
  const o = rec(raw);
  return {
    requestId: str(first(o, "request_id", "requestId")),
    toolName: str(first(o, "tool_name", "toolName"), "工具"),
    description: str(first(o, "tool_description", "toolDescription")),
    input: str(first(o, "tool_input", "toolInput")),
    reason: str(o.reason),
    ruleContents: strList(first(o, "rule_contents", "ruleContents")),
    sessionId: str(first(o, "session_id", "sessionId")),
    agentName: str(first(o, "agent_name", "agentName"), "mavis"),
    allowAlways: bool(first(o, "allow_always_supported", "allowAlwaysSupported"), true),
    createdAt: num(first(o, "created_at", "createdAt")),
  };
}

function normalizeOption(raw: unknown): QuestionOption {
  const o = rec(raw);
  return {
    id: str(o.id),
    label: str(o.label),
    description: str(o.description),
    recommended: bool(o.recommended),
  };
}

function normalizeStep(raw: unknown, index: number): QuestionStep {
  const o = rec(raw);
  const rawMode = first(o, "selection_mode", "selectionMode");
  const selectionMode = rawMode === 1 || rawMode === "multiple" || rawMode === "Multiple" ? 1 : 0;
  const opts = first(o, "options");
  return {
    id: str(o.id, `step_${index}`),
    header: str(o.header),
    question: str(o.question, str(o.header, "请选择")),
    description: str(o.description),
    selectionMode,
    allowOther: bool(first(o, "allow_other", "allowOther")),
    otherPlaceholder: str(first(o, "other_placeholder", "otherPlaceholder"), "输入自定义回答…"),
    required: bool(o.required, true),
    options: Array.isArray(opts) ? opts.map(normalizeOption) : [],
  };
}

export function normalizeQuestionnaire(raw: unknown): QuestionItem {
  const o = rec(raw);
  const requester = rec(o.requester);
  const mp = rec(first(o, "mode_payload", "modePayload"));
  const pr = rec(first(mp, "plan_review", "planReview"));
  const pres = rec(o.presentation);
  const stepsRaw = o.steps;
  return {
    id: str(o.id),
    schemaVersion: num(first(o, "schema_version", "schemaVersion"), 2),
    title: str(o.title, "需要你确认"),
    agentName: str(first(requester, "agent_name", "agentName"), "mavis"),
    sessionId: str(first(requester, "session_id", "sessionId")),
    mode: str(o.mode),
    planMarkdown: str(pr.markdown),
    planPath: str(pr.path),
    steps: Array.isArray(stepsRaw) ? stepsRaw.map((s, i) => normalizeStep(s, i)) : [],
    presentation: {
      replaceComposer: bool(pres.replaceComposer, false),
      showProgress: bool(pres.showProgress, true),
      allowBackNavigation: bool(pres.allowBackNavigation, true),
    },
    expiresAt: num(first(o, "expires_at", "expiresAt")),
  };
}

export function normalizeAccount(raw: unknown): AccountState {
  const o = rec(raw);
  const plRaw = first(o, "pending_login", "pendingLogin");
  const pl = plRaw ? rec(plRaw) : null;
  const fRaw = o.failure;
  const f = fRaw ? rec(fRaw) : null;
  return {
    state: str(o.state, "unknown"),
    generation: num(o.generation),
    region: str(o.region) || undefined,
    buildEnv: str(first(o, "build_env", "buildEnv")) || undefined,
    pendingLogin: pl
      ? {
          loginId: str(pl.loginId ?? pl.login_id),
          userCode: str(pl.userCode ?? pl.user_code),
          expiresAtMs: num(pl.expiresAtMs ?? pl.expires_at_ms),
          verificationUri: str(pl.verificationUri ?? pl.verification_uri),
          verificationUriComplete: str(pl.verificationUriComplete ?? pl.verification_uri_complete) || undefined,
        }
      : undefined,
    failure: f
      ? {
          code: str(f.code),
          message: str(f.message),
          retryable: bool(f.retryable),
        }
      : undefined,
  };
}

export function isAccountLoggedIn(a: AccountState | null): boolean {
  if (!a) return false;
  // Upstream DesktopSshAccount.state 精确枚举：login_required / authorizing /
  // authenticated / reauthentication_required / temporarily_unavailable。
  return a.state === "authenticated";
}
