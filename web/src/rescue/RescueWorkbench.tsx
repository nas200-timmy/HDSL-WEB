/*
 * 应急 Agent 独立整页工作台（/rescue）。
 *
 * 布局与展示沿用 Studio 写作台：左侧会话栏 + 居中对话时间线 + 底部输入条，
 * 复用 AssistantTimeline / ShellStep / ToolApprovalDock / ModelPicker / AccountsManager，
 * 并保留应急 Agent 独有的工作区、权限模式、计划/待办、文件/改动/任务抽屉、终端与提权。
 */
import type { SshCardInfo } from "./SshHostCards";
import { MaskedMarkdown, maskPlainText } from "./SecretChip";
import { redactToMaskString } from "./secretPatterns";
const SshHostCards = lazy(() => import("./SshHostCards").then((m) => ({ default: m.SshHostCards })));
const SubagentModelPolicyDialog = lazy(() => import("./SubagentModelPolicyDialog").then((m) => ({ default: m.SubagentModelPolicyDialog })));
import {lazy, Suspense,  memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { withBase } from "../base";
import {
  AddIcon,
  ArrowBackIcon,
  BoltIcon,
  CloseIcon,
  ContentCopyIcon,
  DockToRightIcon,
  InfoIcon,
  MenuIcon,
  MoreVertIcon,
  RescueSparkIcon,
  SettingsIcon,
  TerminalIcon,
} from "../components/icons";
import { TerminalWindow, type TerminalTargetInfo } from "../components/TerminalWindow";
import { FullAnswerCopyActions } from "./AssistantCopyActions";
import { tryCopyClipboardText } from "./clipboard";
import { toast } from "../store";
import { QuestionWizard } from "./QuestionWizard";
import { RescueComposer, type ComposerHandle } from "./RescueComposer";
import { runSlashCommand } from "./slashCommands";
import { runningTranscodeCount } from "./transcodeQueue";
import { TranscodeQueuePanel, useTranscodeQueue } from "./TranscodeQueuePanel";
import { AccountsManager } from "../components/AccountsManager";
import { SnackbarHost } from "../components/Snackbar";
import { api } from "../api";
import { Markdown } from "../pages/chat/Markdown";
import { ContextMeter } from "../pages/chat/ContextMeter";
import { ModelPicker, type ModelGroup } from "../pages/chat/ModelPicker";
import { ThinkingPicker, thinkingLabel } from "../pages/chat/ThinkingPicker";
import { modelDisplayName } from "../pages/chat/modelDisplay";
import { AttachmentChips } from "../pages/chat/AttachmentChips";
import { AttachmentPreview } from "../pages/chat/AttachmentPreview";
import { isImageFile, prepareImage } from "../pages/chat/attachmentFiles";
import { MAX_ATTACHMENTS } from "../pages/chat/attachmentLimits";
import type { ChatAttachment, ChatModelCapabilities, ChatReasoningMode, ChatSearchHit } from "../types";
import { AssistantTimeline, type TimelineEntry } from "../studio/AssistantTimeline";
import { countRealUserPrompts } from "./toolPairing";
import { clearDraft } from "./draftStore";
import { collectUndoWorkspaceImpact, type UndoToolCallView } from "./undoImpact";
import { appendOptimisticPrompt, rollbackOptimisticPrompt } from "./optimisticPrompt";
import {
  ArtifactPreviewModal,
  PresentedArtifactCards,
  presentedFromToolResult,
} from "./ArtifactDelivery";
const RescueAppearancePanel = lazy(() => import("./RescueAppearancePanel").then((m) => ({ default: m.RescueAppearancePanel })));
const RescueExternalPanel = lazy(() => import("./RescueExternalPanel").then((m) => ({ default: m.RescueExternalPanel })));
import { PermissionRulesPanel } from "./PermissionRulesPanel";
import { ContextArchiveDialog } from "./ContextArchiveDialog";
import {
  initialTimelineFoldState,
  reduceSseEvent,
  stateFromSnapshot,
  type TimelineFoldState,
} from "./timelineReducer";
import {
  decorateResolvedVars,
  presetById,
  useRescueAppearance,
} from "./rescueAppearance";
import { getSeed, monetCssVars, useThemeMode, useThemeSeed } from "../theme";
import { refreshWallpapers, useWallpaperUrl } from "../wallpaper";
import { ConfirmDialog } from "../components/Dialog";
import {
  ToolApprovalDock,
  type ApprovalChoice,
  type ToolApprovalRequest,
} from "../studio/ToolApprovalDock";
import { DiffView } from "../studio/DiffView";
import { WriteFileCard } from "../studio/WriteFileCard";
import {
  rescueApi,
  subscribeRescueStream,
  type RescueAuthStatus,
  type RescueBootstrap,
  type RescueCheckpoint,
  type RescueEvent,
  type PresentedArtifact,
  type RescueOverview,
  type RescueSession,
  type RescueSessionItem,
  type RescueStatus,
  type RescueStreamHandle,
  type RescueSubagentEntry,
  type RescueSubagentRun,
  type RescueTask,
} from "./rescueApi";
import "./workbench.css";

type AssistantItem = {
  key: string;
  role: "assistant";
  entries: TimelineEntry[];
  live?: boolean;
  model?: string;
  /** 触发本组回答的「第几个真实用户提问」（从 1 数起，排除压缩摘要/reminder），供撤回/分叉定位。 */
  userTurnOrdinal?: number;
};
type ChatItem =
  | { key: string; role: "user"; text: string; images?: string[]; attachments?: ChatAttachment[]; origin?: string; turnOrdinal?: number }
  | AssistantItem
  | { key: string; role: "notice"; kind: "error" | "compaction" | "info"; text: string };

type AgentRow = {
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
  runs?: RescueSubagentRun[];
  startedAt?: number;
  endedAt?: number;
  /** 子 Agent 继承的模型与思考挡位（卡片第二行显示） */
  model?: string;
  reasoningLevel?: string;
  entries: TimelineEntry[];
};
type TaskRow = RescueTask;

let seq = 0;
const nk = () => `k${++seq}`;
const EMPTY_CITATIONS: Record<string, string> = {};
const EMPTY_SOURCES: ChatSearchHit[] = [];

const MODES = [
  { id: "ask", label: "始终询问", desc: "只读自动放行（git 工作树里的文件编辑也自动）；其余操作逐一向你确认" },
  { id: "auto_edit", label: "必要时询问", desc: "自动完成常规修改和命令；只有危险命令（关机、rm -rf 非 /tmp 等）与 .git 控制路径仍会问你" },
  { id: "yolo", label: "完全自动", desc: "所有操作和判断自动完成；只有计划模式下的计划仍会等你审阅" },
];

const TOOL_LABEL: Record<string, string> = {
  Read: "读取文件",
  Write: "写入文件",
  Edit: "编辑文件",
  Bash: "执行命令",
  Grep: "搜索内容",
  Glob: "查找文件",
  TodoList: "待办清单",
  AskUserQuestion: "提问",
  ExitPlanMode: "提交计划",
  Agent: "子 Agent",
  TaskList: "任务列表",
  TaskOutput: "读取任务输出",
  TaskStop: "停止任务",
  WaitFor: "等待任务",
  WebSearch: "联网搜索",
  FetchURL: "抓取网页",
  CompactContext: "压缩上下文",
  RecallContext: "检索压缩归档",
  Git: "Git 版本管理",
  http_request: "HTTP 请求",
  pkg: "系统包管理",
  root_file: "Root 文件读写",
  panel_status: "面板状态",
  panel_self_check: "面板自检",
  panel_logs: "面板日志",
  panel_diagnose_instance: "诊断实例",
  panel_instance_action: "实例操作",
  panel_instances_list: "实例列表",
  panel_accounts_list: "账户列表",
  panel_models_list: "模型列表",
  panel_config_show: "查看配置",
  panel_audit_log: "审计日志",
  panel_transcode_status: "转码状态",
  panel_transcode_action: "转码操作",
  panel_node_status: "节点状态",
  panel_mc_status: "MC 状态",
  panel_mc_action: "MC 操作",
  panel_disk_cleanup: "磁盘清理",
  build_panel: "构建面板",
};

const labelOf = (name: string) => TOOL_LABEL[name] ?? name;

const AGENT_SCOPE_LABEL: Record<string, string> = {
  read: "查看面板",
  mc: "Minecraft 服务器",
  "mc-console": "MC 控制台",
  system: "系统负载",
  instances: "实例启停/增删",
  config: "面板设置",
  plugins: "插件与整合包",
  transcode: "转码队列",
  "transcode-raw": "转码原文件",
  "chat-read": "读聊天记录",
  "chat-write": "发聊天消息",
  "chat-search": "联网搜索",
  "chat-probe": "模型探测",
};

const AGENT_SCOPE_HINT: Record<string, string> = {
  read: "查看实例、任务、设置页面",
  mc: "启停 MC 服务器、发控制台命令、看日志",
  "mc-console": "连上 MC 服务器终端（实时读写）",
  system: "看 CPU、内存、磁盘、网络占用",
  instances: "创建、删除、启停其它实例",
  config: "改账号、模型、TLS、网络",
  plugins: "安装/卸载插件与整合包",
  transcode: "看转码队列、预设、启停任务",
  "transcode-raw": "浏览媒体目录、改原始参数、删文件",
  "chat-read": "看聊天助手、会话与消息",
  "chat-write": "新建会话、发消息、上传附件",
  "chat-search": "执行联网搜索（会消耗搜索额度）",
  "chat-probe": "测试模型思考档位（会发测试请求，不返回密钥）",
};

const ALL_SCOPES_COUNT = Object.keys(AGENT_SCOPE_LABEL).length;

function agentStatusLabel(status: string): string {
  switch (status) {
    case "running": return "运行中";
    case "error": return "失败";
    case "stopped": return "已停止";
    case "lost": return "中断，可恢复";
    default: return "已完成";
  }
}

function remainingMinutes(until: number | undefined): number {
  if (!until || until <= 0) return 0;
  return Math.max(0, Math.floor((until - Date.now()) / 60000));
}

/// 把 scope 列表翻成人话摘要："查看面板、实例启停/增删 等 5 项" / "全部 12 项"。
function scopeSummary(scopes: string[] | undefined): string {
  const list = scopes ?? [];
  if (list.length === 0) return "没有可用权限";
  if (list.length >= ALL_SCOPES_COUNT) return "全部权限";
  const names = list.slice(0, 3).map((s) => AGENT_SCOPE_LABEL[s] ?? s);
  return list.length > 3 ? `${names.join("、")} 等 ${list.length} 项` : names.join("、");
}

const UNKNOWN_CAPS: ChatModelCapabilities = {
  vision: false,
  files: false,
  reasoning: false,
  tools: true,
  maxContext: 0,
  maxOutput: 0,
  source: "unknown",
};

function safeParseObject(text?: string | null): Record<string, unknown> {
  if (!text || !text.trim()) return {};
  try {
    const parsed = JSON.parse(text);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

function parseToolResult(raw: string | undefined, isError: boolean): Record<string, unknown> {
  if (!raw) return isError ? { error: "tool_failed", message: "工具执行失败" } : {};
  const text = raw.trim();
  try {
    const parsed = JSON.parse(text);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
  } catch {
    // Plain text result; wrap below.
  }
  if (isError) {
    return { error: "tool_failed", message: text.startsWith("error:") ? text.slice(6).trim() : text };
  }
  const diffAt = text.indexOf("--- a/");
  if (diffAt >= 0) {
    return { output: text.slice(0, diffAt).trim(), diff: text.slice(diffAt) };
  }
  return { output: text };
}

/// 把后端记录里的子代理转录（thinking/text/tool）转成时间线条目。
function subagentEntriesToTimeline(entries: RescueSubagentEntry[] | undefined): TimelineEntry[] {
  const out: TimelineEntry[] = [];
  for (const entry of entries ?? []) {
    if (entry.kind === "thinking" && entry.text) {
      out.push({ kind: "thinking", text: entry.text });
    } else if (entry.kind === "text" && entry.text) {
      out.push({ kind: "text", text: entry.text });
    } else if (entry.kind === "tool" && entry.name) {
      out.push({
        kind: "tool",
        name: entry.name,
        callId: entry.id,
        args: entry.args ?? safeParseObject(entry.argsRaw),
        result: entry.pending ? {} : parseToolResult(entry.result, !!entry.isError),
        pending: !!entry.pending,
      });
    }
  }
  return out;
}

/// 把 snapshot/会话里的 subagents 数组转成 Record<id, AgentRow>。
function agentsFromSession(session: RescueSession): Record<string, AgentRow> {
  const out: Record<string, AgentRow> = {};
  for (const agent of session.subagents ?? []) {
    out[agent.id] = {
      id: agent.id,
      description: agent.description ?? "subagent",
      type: agent.subagentType ?? "coder",
      status: agent.status ?? "done",
      result: agent.result,
      callId: agent.callId,
      callIds: agent.callIds,
      prompt: agent.prompt,
      taskId: agent.taskId,
      runInBackground: agent.runInBackground,
      resumed: agent.resumed,
      runCount: agent.runCount,
      stopReason: agent.stopReason,
      error: agent.error,
      runs: agent.runs,
      startedAt: agent.startedAt,
      endedAt: agent.endedAt,
      model: agent.model,
      reasoningLevel: agent.reasoningLevel,
      entries: subagentEntriesToTimeline(agent.entries),
    };
  }
  return out;
}

/// 主时间线 Agent 卡片用的摘要映射：按工具调用 id 关联到子 Agent 记录。
function agentCardsOf(agents: Record<string, AgentRow>): Record<string, {
  id: string; status: string; model?: string | null; reasoningLevel?: string | null;
  subagentType?: string | null; runInBackground?: boolean; runCount?: number;
}> {
  const out: Record<string, {
    id: string; status: string; model?: string | null; reasoningLevel?: string | null;
    subagentType?: string | null; runInBackground?: boolean; runCount?: number;
  }> = {};
  for (const agent of Object.values(agents)) {
    const callIds = [...(agent.callIds ?? []), ...(agent.callId ? [agent.callId] : [])];
    for (const callId of new Set(callIds)) {
      out[callId] = {
        id: agent.id,
        status: agent.status,
        model: agent.model,
        reasoningLevel: agent.reasoningLevel,
        subagentType: agent.type,
        runInBackground: agent.runInBackground,
        runCount: agent.runCount,
      };
    }
  }
  return out;
}

function parseApprovalRequest(approval: RescueEvent | null, fallbackWorkspace?: string): ToolApprovalRequest | null {
  if (!approval || !approval.approvalId) return null;
  const args = safeParseObject(approval.arguments);
  const ctx = approval.context ?? {};
  return {
    id: approval.approvalId,
    tool: approval.tool ?? "tool",
    summary: approval.summary ?? approval.preview ?? "",
    context: {
      command: ctx.command ?? (typeof args.command === "string" ? args.command : undefined),
      cwd: ctx.cwd ?? ctx.workspace ?? fallbackWorkspace,
      purpose: ctx.purpose ?? (typeof args.purpose === "string" ? args.purpose : undefined),
      scopeKey: ctx.scopeKey,
      outsideWorkspace: ctx.outsideWorkspace === true,
      sessionApprovable: ctx.sessionApprovable !== false,
      alwaysAllowRule: ctx.alwaysAllowRule ?? undefined,
      workspace: ctx.workspace ?? fallbackWorkspace,
    },
  };
}

function pinScrollToBottom(el: HTMLDivElement): void {
  const prev = el.style.scrollBehavior;
  el.style.scrollBehavior = "auto";
  el.scrollTop = el.scrollHeight;
  el.style.scrollBehavior = prev;
}

/// External Rescue messages carry a server-injected source envelope as the
/// prefix of the user message. Only the server-authored `origin` marker makes
/// it render as a separate envelope block; a human typing the same text in a
/// session is just a normal user bubble and cannot spoof the server banner.
function splitServerEnvelope(text: string): { envelope: string; prompt: string } {
  const sep = text.indexOf("\n---\n");
  if (sep < 0) return { envelope: text, prompt: "" };
  return { envelope: text.slice(0, sep), prompt: text.slice(sep + 5) };
}

export function RescueWorkbench() {
  const [status, setStatus] = useState<RescueStatus | null>(null);
  const [bootstrap, setBootstrap] = useState<RescueBootstrap | null>(null);
  const [sessions, setSessions] = useState<RescueSessionItem[]>([]);
  const [current, setCurrent] = useState<RescueSession | null>(null);
  const [subModelDialogOpen, setSubModelDialogOpen] = useState(false);
  const [chatItems, setChatItems] = useState<ChatItem[]>([]);
  const timelineFoldRef = useRef<TimelineFoldState>(initialTimelineFoldState());
  const commitChatItems = useCallback((action: React.SetStateAction<ChatItem[]>) => {
    const prev = timelineFoldRef.current.items as unknown as ChatItem[];
    const next = typeof action === "function" ? (action as (p: ChatItem[]) => ChatItem[])(prev) : action;
    timelineFoldRef.current = { ...timelineFoldRef.current, items: next as unknown as TimelineFoldState["items"] };
    setChatItems(next);
  }, []);
  const composerRef = useRef<ComposerHandle>(null);
  // chatItems 的 ref 镜像，供 runCommand 等 useCallback 读取最新可撤回轮次。
  const chatItemsRef = useRef(chatItems);
  chatItemsRef.current = chatItems;

  const [error, setError] = useState<string | null>(null);
  const [sending, setSending] = useState(false);
  const [stopping, setStopping] = useState(false);
  const stoppingRef = useRef(false);
  const stopTimerRef = useRef<number | null>(null);
  /// 待审批队列：并行子 Agent 可以同时产生多张审批卡，一次只显示最旧的一张。
  const [approvalQueue, setApprovalQueue] = useState<RescueEvent[]>([]);
  const approval = approvalQueue[0] ?? null;
  const [question, setQuestion] = useState<RescueEvent | null>(null);
  const [questionBusy, setQuestionBusy] = useState(false);
  const [planRequest, setPlanRequest] = useState<RescueEvent | null>(null);
  const [planFeedback, setPlanFeedback] = useState("");
  const [todos, setTodos] = useState<{ title: string; status: string }[]>([]);
  const [planMode, setPlanMode] = useState(false);
  const [tasks, setTasks] = useState<TaskRow[]>([]);
  const [agents, setAgents] = useState<Record<string, AgentRow>>({});
  const commitAgents = useCallback((action: React.SetStateAction<Record<string, AgentRow>>) => {
    const prev = timelineFoldRef.current.agents as unknown as Record<string, AgentRow>;
    const next = typeof action === "function" ? (action as (p: Record<string, AgentRow>) => Record<string, AgentRow>)(prev) : action;
    timelineFoldRef.current = { ...timelineFoldRef.current, agents: next as unknown as TimelineFoldState["agents"] };
    setAgents(next);
  }, []);
  const applyFoldEvent = useCallback((ev: Record<string, unknown> & { type?: string }) => {
    const next = reduceSseEvent(timelineFoldRef.current, ev, nk);
    timelineFoldRef.current = next;
    setChatItems(next.items as unknown as ChatItem[]);
    setAgents(next.agents as unknown as Record<string, AgentRow>);
  }, []);
  /// 右侧统一面板里打开的子 Agent 标签页（按打开顺序）；agentViewId 是当前激活的一个。
  /// 关闭标签只移出标签列表，子 Agent 记录仍在「子 Agent」列表里，可再次打开。
  const refreshSshCards = useCallback(async (): Promise<import("./SshHostCards").SshSnapshot | void> => {
    try {
      const snap = await rescueApi.sshCards();
      setSshCards(snap.cards);
      setSshHistory(snap.history);
      return snap;
    } catch { /* ignore when rescue not ready */ }
  }, []);

  // Poll SSH cards gently as a fallback so a card connected by the Agent from another
  // session or after a reconnect shows up immediately on this page too.
  useEffect(() => {
    void refreshSshCards();
    const timer = window.setInterval(() => { void refreshSshCards(); }, 6000);
    return () => window.clearInterval(timer);
  }, [refreshSshCards]);

  const [agentTabs, setAgentTabs] = useState<string[]>([]);
  const [agentViewId, setAgentViewId] = useState<string | null>(null);
  const [agentResumeDrafts, setAgentResumeDrafts] = useState<Record<string, string>>({});
  const [agentActionBusy, setAgentActionBusy] = useState<string | null>(null);
  const [rightOpen, setRightOpen] = useState(false);
  const [rightTab, setRightTab] = useState<"files" | "changes" | "deliverables" | "tasks" | "agents" | "preview" | "transcode">("files");
  const [sshCards, setSshCards] = useState<SshCardInfo[]>([]);
  const [sshHistory, setSshHistory] = useState<import("./SshHostCards").SshHistoryItem[]>([]);
  const [stagedQueue, setStagedQueue] = useState<import("./rescueApi").StagedQueueItem[]>([]);
  const [sshNotice, setSshNotice] = useState<{ kind: "connecting" | "connected" | "failed"; text: string; at: number } | null>(null);
  const sshNoticeTimerRef = useRef<number | null>(null);
  const pushSshNotice = useCallback((kind: "connecting" | "connected" | "failed", text: string) => {
    setSshNotice({ kind, text, at: Date.now() });
    if (sshNoticeTimerRef.current !== null) window.clearTimeout(sshNoticeTimerRef.current);
    const duration = kind === "failed" ? 12000 : kind === "connected" ? 4000 : 60000;
    sshNoticeTimerRef.current = window.setTimeout(() => {
      setSshNotice((cur) => (cur && cur.text === text ? null : cur));
    }, duration);
  }, []);
  const [deliverables, setDeliverables] = useState<PresentedArtifact[]>([]);
  const [artifactPreviewFile, setArtifactPreviewFile] = useState<PresentedArtifact | null>(null);
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [menuOpen, setMenuOpen] = useState(false);
  /** 待发送附件（与聊天页同一套 ChatAttachment，走 /api/rescue/attachments 存储与抽取） */
  const [attachments, setAttachments] = useState<ChatAttachment[]>([]);
  const [uploading, setUploading] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  /** 正在右侧栏预览的附件（点击输入区 chip 或消息里的附件） */
  const [previewAttachment, setPreviewAttachment] = useState<ChatAttachment | null>(null);
  const [activeWorkspace, setActiveWorkspace] = useState("");
  const [workspaces, setWorkspaces] = useState<string[]>([]);
  const [workspaceModal, setWorkspaceModal] = useState(false);
  const [workspaceInput, setWorkspaceInput] = useState("");
  const [elevatePassword, setElevatePassword] = useState("");
  const [elevateError, setElevateError] = useState<string | null>(null);
  const [elevateBusy, setElevateBusy] = useState(false);
  const [agentPwStatus, setAgentPwStatus] = useState<{ set: boolean; applicable: boolean; scopes: string[] } | null>(null);
  const [agentPassword, setAgentPassword] = useState("");
  const [agentScopes, setAgentScopes] = useState<string[]>([]);
  const [agentAuthBusy, setAgentAuthBusy] = useState(false);
  const [agentAuthMsg, setAgentAuthMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [panelTokenText, setPanelTokenText] = useState("");
  const [panelTokenBusy, setPanelTokenBusy] = useState(false);
  const [panelTokenMsg, setPanelTokenMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [revokeBusy, setRevokeBusy] = useState(false);
  const [renameOpen, setRenameOpen] = useState(false);
  const [undoPickerOpen, setUndoPickerOpen] = useState(false);
  const [renameValue, setRenameValue] = useState("");
  const [renameBusy, setRenameBusy] = useState(false);
  const [menuAnchor, setMenuAnchor] = useState<{ top: number; right: number } | null>(null);
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [renameTarget, setRenameTarget] = useState<{ id: string; title: string } | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<{ id: string; title: string } | null>(null);
  const [sessionMenuId, setSessionMenuId] = useState<string | null>(null);
  const [sessionMenuPos, setSessionMenuPos] = useState<{ top: number; right: number } | null>(null);
  const [showArchived, setShowArchived] = useState(false);
  const [diffPath, setDiffPath] = useState<string | null>(null);
  const [todoOpen, setTodoOpen] = useState(false);
  const [draftMode, setDraftMode] = useState("ask");
  const [modeMenuOpen, setModeMenuOpen] = useState(false);
  const [draftReasoningLevel, setDraftReasoningLevel] = useState("");
  const [draftConnectionId, setDraftConnectionId] = useState<string | null>(null);
  const [draftModel, setDraftModel] = useState<string | null>(null);
  const [fileEntries, setFileEntries] = useState<{ name: string; path: string; dir: boolean; size?: number }[]>([]);
  const [filePath, setFilePath] = useState("");
  const [openFile, setOpenFile] = useState<{ path: string; content: string; size: number } | null>(null);
  const [previewMode, setPreviewMode] = useState(true);
  const [fileError, setFileError] = useState<string | null>(null);
  const [diagOpen, setDiagOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [archiveCount, setArchiveCount] = useState(0);
  const [archiveOpen, setArchiveOpen] = useState(false);
  const [settingsTab, setSettingsTab] = useState<"models" | "settings" | "appearance" | "ssh" | "external">("models");
  const [overview, setOverview] = useState<RescueOverview | null>(null);
  const [checkpoints, setCheckpoints] = useState<RescueCheckpoint[]>([]);
  const [terminalTarget, setTerminalTarget] = useState<TerminalTargetInfo | null>(null);
  const streamRef = useRef<(RescueStreamHandle & { sessionId: string; token: number }) | null>(null);
  const streamTokenRef = useRef(0);
  const reconnectTimerRef = useRef<number | null>(null);
  const reconnectAttemptRef = useRef(0);
  const applySessionRef = useRef<(session: RescueSession, opts?: { keepPanels?: boolean }) => void>(() => {});
  const openStreamRef = useRef<(sessionId: string) => Promise<void>>(async () => {});
  const toolStartsRef = useRef<Record<string, number>>({});
  const innerRef = useRef<HTMLDivElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  /// 是否还在跟随最新内容：用户往上翻时立刻放开，滚回底部（或点“查看完成结果”）才重新接管。
  /// 跑工具/流式输出期间绝不把正在看历史结果的用户拽回底部。
  const followRef = useRef(true);
  /// 上一次由程序写入的 scrollTop，用来区分“是我们在滚”还是“用户在滚”（避免跟滚被自己的事件打断）。
  const expectedTopRef = useRef(-1);
  const wasRunningRef = useRef(false);
  /// 回合完成时用户不在底部：浮出「查看完成结果」按钮，点了才回到底部。
  const [doneNotice, setDoneNotice] = useState(false);
  const currentRef = useRef<RescueSession | null>(null);
  currentRef.current = current;
  const bootstrapRef = useRef<RescueBootstrap | null>(null);
  bootstrapRef.current = bootstrap;
  const runningRef = useRef(false);
  runningRef.current = !!status?.running;

  const scrollBottom = useCallback(() => {
    requestAnimationFrame(() => {
      const el = scrollRef.current;
      // 用户正在往上翻（followRef=false）时不跟滚，绝不把视口拽回底部。
      if (!el || !followRef.current) return;
      pinScrollToBottom(el);
      expectedTopRef.current = el.scrollTop;
    });
  }, []);

  /// 点「查看完成结果」：重新接管跟滚并回到最底部。
  const jumpToBottom = useCallback(() => {
    followRef.current = true;
    setDoneNotice(false);
    requestAnimationFrame(() => {
      const el = scrollRef.current;
      if (!el) return;
      pinScrollToBottom(el);
      expectedTopRef.current = el.scrollTop;
    });
  }, []);

  // 流式结束后 Markdown 代码块/公式/图片仍可能晚一帧完成排版长高；只要用户还在底部跟随，
  // 内容盒子尺寸变化就补一次即时贴底，避免最后一行停在视口边缘只露出半截。
  useEffect(() => {
    const inner = innerRef.current;
    if (!inner || typeof ResizeObserver === "undefined") return;
    let raf = 0;
    const observer = new ResizeObserver(() => {
      if (!followRef.current) return;
      if (raf) cancelAnimationFrame(raf);
      raf = requestAnimationFrame(() => {
        raf = 0;
        const el = scrollRef.current;
        if (!el || !followRef.current) return;
        pinScrollToBottom(el);
        expectedTopRef.current = el.scrollTop;
      });
    });
    observer.observe(inner);
    return () => {
      observer.disconnect();
      if (raf) cancelAnimationFrame(raf);
    };
  }, []);

  const beginTool = useCallback((name: string, callId?: string) => {
    const key = callId || name;
    toolStartsRef.current[key] = Date.now();
  }, []);

  const endTool = useCallback((name: string, callId?: string): number | undefined => {
    const key = callId || name;
    const started = toolStartsRef.current[key] as unknown as number | undefined;
    if (started === undefined) return undefined;
    delete toolStartsRef.current[key];
    return Math.max(0, Date.now() - started);
  }, []);

  const clearStopTimer = useCallback(() => {
    if (stopTimerRef.current !== null) {
      window.clearTimeout(stopTimerRef.current);
      stopTimerRef.current = null;
    }
  }, []);

  useEffect(() => () => {
    if (stopTimerRef.current !== null) window.clearTimeout(stopTimerRef.current);
  }, []);

  const requestStop = useCallback(() => {
    const cur = currentRef.current;
    if (!cur || !cur.running || stoppingRef.current) return;
    stoppingRef.current = true;
    setStopping(true);
    setApprovalQueue([]);
    setQuestion(null);
    setPlanRequest(null);
    const id = cur.id;
    clearStopTimer();
    rescueApi.cancel(id).then(() => {
      if (!stoppingRef.current || stopTimerRef.current !== null) return;
      stopTimerRef.current = window.setTimeout(() => {
        stopTimerRef.current = null;
        rescueApi.openSession(id).then((session) => {
          setStagedQueue(session.stagedQueue ?? []);
          stoppingRef.current = false;
          setStopping(false);
          if (currentRef.current?.id !== id) return;
          if (!session.running) {
            applySessionRef.current?.(session, { keepPanels: true });
          } else {
            setError("停止超时：后台仍有任务未结束，可再次点击停止");
          }
        }).catch(() => {
          stoppingRef.current = false;
          setStopping(false);
        });
      }, 6000);
    }).catch((e) => {
      clearStopTimer();
      stoppingRef.current = false;
      setStopping(false);
      setError(e instanceof Error ? e.message : "停止失败");
    });
  }, [clearStopTimer]);

  // Stream delta batching: merge per-token SSE deltas into at most one React update
  // per animation frame so the main thread stays responsive to typing (especially IME).
  const deltaBufRef = useRef<{ thinking: string; text: string; model?: string }>({ thinking: "", text: "" });
  const deltaRafRef = useRef<number | null>(null);
  const flushDeltas = useCallback(() => {
    if (deltaRafRef.current !== null) {
      window.cancelAnimationFrame(deltaRafRef.current);
      deltaRafRef.current = null;
    }
    const { thinking, text } = deltaBufRef.current;
    if (!thinking && !text) return;
    deltaBufRef.current = { thinking: "", text: "" };
    const evs: { type: string; text?: string }[] = [];
    if (thinking) evs.push({ type: "thinking_delta", text: thinking });
    if (text) evs.push({ type: "assistant_delta", text });
    const folded = evs.reduce((acc, ev) => reduceSseEvent(acc, ev, nk), timelineFoldRef.current);
    timelineFoldRef.current = folded;
    setChatItems(folded.items as unknown as ChatItem[]);
    scrollBottom();
  }, [scrollBottom]);
  useEffect(() => () => {
    if (deltaRafRef.current !== null) window.cancelAnimationFrame(deltaRafRef.current);
  }, []);

  const handleEvent = useCallback(
    (event: RescueEvent) => {
      if (event.type === "ssh_card_changed") {
        void refreshSshCards();
        return;
      }
      if (event.type === "ssh_connect_status") {
        const ev = event as unknown as { state?: string; target?: string; message?: string; source?: string };
        const target = ev.target || "未知主机";
        if (ev.state === "connecting") {
          pushSshNotice("connecting", `正在连接 SSH：${target} …`);
        } else if (ev.state === "connected") {
          pushSshNotice("connected", `SSH 连接成功：${target}`);
          void refreshSshCards();
          if (ev.source === "manual") toast("success", `SSH 连接成功：${target}`);
        } else if (ev.state === "failed") {
          const msg = ev.message || "未知原因";
          pushSshNotice("failed", `SSH 连接失败：${target} — ${msg}`);
          toast("error", `SSH 连接失败（${target}）：${msg}`);
          void refreshSshCards();
        }
        return;
      }
      if (event.type === "thinking_delta" || event.type === "assistant_delta") {
        if (event.type === "thinking_delta") deltaBufRef.current.thinking += event.text ?? "";
        else deltaBufRef.current.text += event.text ?? "";
        if (deltaRafRef.current === null) {
          deltaRafRef.current = window.requestAnimationFrame(() => {
            deltaRafRef.current = null;
            flushDeltas();
          });
        }
        return;
      }
      // Preserve ordering: any non-delta event (tool call/result, turn end, snapshot...)
      // must observe all text/thinking deltas that arrived before it.
      flushDeltas();
      if (
        event.contextWindow != null
        || event.contextTokens != null
        || event.contextPercent != null
        || event.contextSource != null
        || event.contextBreakdown != null
        || event.sessionInputTokens != null
        || event.sessionOutputTokens != null
        || event.contextEstimated != null
        || event.lastOutputTokens != null
      ) {
        setCurrent((c) => (c ? {
          ...c,
          contextWindow: event.contextWindow ?? c.contextWindow,
          contextTokens: event.contextTokens ?? c.contextTokens,
          contextPercent: event.contextPercent ?? c.contextPercent,
          contextSource: event.contextSource ?? c.contextSource,
          contextBreakdown: event.contextBreakdown ?? c.contextBreakdown,
          sessionInputTokens: event.sessionInputTokens ?? c.sessionInputTokens,
          sessionOutputTokens: event.sessionOutputTokens ?? c.sessionOutputTokens,
          contextEstimated: event.contextEstimated ?? c.contextEstimated,
          lastOutputTokens: event.lastOutputTokens ?? c.lastOutputTokens,
        } : c));
      }
      switch (event.type) {
        case "snapshot": {
          const snap = event as unknown as RescueSession;
          if (snap.id && currentRef.current && snap.id !== currentRef.current.id) break;
          // Reconnect snapshot is authoritative for liveness. Previously `running`
          // was omitted here, so missing one turn_end on mobile/weak networks left
          // "正在处理…" and the stop button stuck forever after the model finished.
          if (typeof snap.running === "boolean") {
            setCurrent((c) => (c ? { ...c, running: snap.running! } : c));
            if (!snap.running) {
              clearStopTimer();
              stoppingRef.current = false;
              setStopping(false);
            }
          }
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          setApprovalQueue(snap.pendingApprovals && snap.pendingApprovals.length > 0
            ? snap.pendingApprovals : snap.pendingApproval ? [snap.pendingApproval] : []);
          setQuestion(snap.pendingQuestion ?? null);
          setPlanRequest(snap.pendingPlan ?? null);
          if (snap.todos) setTodos(snap.todos);
          if (snap.tasks) setTasks(snap.tasks);
          scrollBottom();
          break;
        }
        case "user": {
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          scrollBottom();
          break;
        }
        case "staged_changed": {
          if (Array.isArray(event.stagedQueue)) setStagedQueue(event.stagedQueue as import("./rescueApi").StagedQueueItem[]);
          break;
        }
        case "staged_consumed":
          // 服务端广播 staged_changed 也会更新；这里兜底按 text 清理本地残留乐观项
          setStagedQueue((prev) => {
            const idx = prev.findIndex((it) => it.text === event.text);
            return idx >= 0 ? prev.filter((_, i) => i !== idx) : prev;
          });
          break;
        case "inject_accepted":
          
          break;
        case "queued":
          
          break;
        case "user_injected":
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          
          scrollBottom();
          break;
        case "thinking_delta":
        case "assistant_delta":
          // 已在 handleEvent 入口进入 RAF delta 缓冲，由 flushDeltas 折叠
          break;
        case "tool_prepare":
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          if (event.name) scrollBottom();
          break;
        case "tool_call":
          beginTool(event.name ?? "tool", event.id);
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          scrollBottom();
          break;
        case "tool_result":
          endTool(event.name ?? "tool", event.id);
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          scrollBottom();
          break;
        case "tool_rejected":
          endTool(event.name ?? "tool", event.id);
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          break;
        case "approval_request":
          setApprovalQueue((prev) => (
            event.approvalId && prev.some((a) => a.approvalId === event.approvalId)
              ? prev : [...prev, event]
          ));
          scrollBottom();
          break;
        case "approval_resolved":
          setApprovalQueue((prev) => (
            !event.approvalId ? prev : prev.filter((a) => a.approvalId !== event.approvalId)
          ));
          break;
        case "question_request":
          setQuestion(event);
          scrollBottom();
          break;
        case "plan_request":
          setPlanRequest(event);
          setPlanFeedback("");
          scrollBottom();
          break;
        case "state":
          if (typeof event.running === "boolean") {
            setCurrent((c) => (c ? { ...c, running: event.running! } : c));
            timelineFoldRef.current = { ...timelineFoldRef.current, running: event.running };
            if (!event.running) {
              clearStopTimer();
              stoppingRef.current = false;
              setStopping(false);
            }
          }
          if (event.todos) setTodos(event.todos);
          if (typeof event.planMode === "boolean") setPlanMode(event.planMode);
          if (event.tasks) setTasks(event.tasks);
          break;
        case "heartbeat":
          // 服务端心跳携带会话 running；连接活着但漏掉最终 turn_end 时，
          // 下一拍也能把“正在处理…”和停止状态收敛掉。
          if (typeof event.running === "boolean") {
            setCurrent((c) => (c ? { ...c, running: event.running! } : c));
            timelineFoldRef.current = { ...timelineFoldRef.current, running: event.running };
            if (!event.running) {
              clearStopTimer();
              stoppingRef.current = false;
              setStopping(false);
            }
          }
          break;
        case "title_changed":
        case "title":
          if (event.title) {
            if (event.id && currentRef.current && event.id !== currentRef.current.id) break;
            setCurrent((c) => (c && (!event.id || c.id === event.id) ? { ...c, title: event.title! } : c));
            if (event.id) {
              setSessions((prev) => prev.map((s) => (
                s.id === event.id ? { ...s, title: event.title! } : s
              )));
            } else {
              setSessions((prev) => prev.map((s) => (
                s.id === currentRef.current?.id ? { ...s, title: event.title! } : s
              )));
            }
          }
          break;
        case "workspace_changed":
          if (event.workspace) {
            setCurrent((c) => (c ? { ...c, workspace: event.workspace } : c));
            setActiveWorkspace(event.workspace);
          }
          break;
        case "background_task":
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          if (currentRef.current) {
            void rescueApi.openSession(currentRef.current.id)
              .then((sess) => setTasks(sess.tasks ?? []))
              .catch(() => {});
          }
          break;
        case "model_step_started":
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          break;
        case "model_changed":
          if (event.model) setCurrent((c) => (c ? { ...c, model: event.model! } : c));
          if (event.connectionId) setCurrent((c) => (c ? { ...c, connectionId: event.connectionId } : c));
          break;
        case "reasoning_changed":
          if (typeof event.level === "string") {
            setCurrent((c) => (c ? { ...c, reasoningLevel: event.level as string } : c));
            setDraftReasoningLevel(event.level);
          }
          break;
        case "subagent_model_policy": {
          if (currentRef.current) {
            void rescueApi.openSession(currentRef.current.id)
              .then((s) => setCurrent(s))
              .catch(() => {});
          }
          break;
        }
        case "mode_changed":
        case "permission_mode":
          if (event.mode) setCurrent((c) => (c ? { ...c, permissionMode: event.mode! } : c));
          break;
        case "subagent_start":
        case "subagent_thinking":
        case "subagent_delta":
        case "subagent_tool_request":
        case "subagent_tool_result":
        case "subagent_end":
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          if (event.type === "subagent_end" && currentRef.current) {
            void rescueApi.openSession(currentRef.current.id)
              .then((sess) => setTasks(sess.tasks ?? []))
              .catch(() => {});
          }
          break;
        case "presented": {
          const file = (event as RescueEvent & { file?: PresentedArtifact }).file;
          if (file && typeof file.path === "string") {
            setDeliverables((prev) => [
              ...prev.filter((f) => f.path !== file.path),
              file,
            ]);
          }
          break;
        }
        case "compaction":
          if (typeof event.archiveCount === "number") setArchiveCount(event.archiveCount);
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          break;
        case "cancel_requested":
          stoppingRef.current = true;
          setStopping(true);
          setApprovalQueue([]);
          setPlanRequest(null);
          setQuestion(null);
          break;
        case "turn_finished":
        case "turn_end":
          clearStopTimer();
          stoppingRef.current = false;
          setStopping(false);
          toolStartsRef.current = {};
          setApprovalQueue([]);
          setPlanRequest(null);
          setQuestion(null);
          setCurrent((c) => (c ? { ...c, running: false } : c));
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          scrollBottom();
          break;
        case "notice":
          if (event.message) applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          break;
        case "error":
          clearStopTimer();
          stoppingRef.current = false;
          setStopping(false);
          setCurrent((c) => (c ? { ...c, running: false } : c));
          applyFoldEvent(event as unknown as Record<string, unknown> & { type: string });
          break;
        default:
          break;
      }
    },
    [applyFoldEvent, clearStopTimer, endTool, flushDeltas, scrollBottom],
  );

  const clearReconnectTimer = useCallback(() => {
    if (reconnectTimerRef.current != null) {
      window.clearTimeout(reconnectTimerRef.current);
      reconnectTimerRef.current = null;
    }
  }, [refreshSshCards, pushSshNotice]);

  const stopStream = useCallback(() => {
    clearReconnectTimer();
    reconnectAttemptRef.current = 0;
    streamTokenRef.current += 1;
    const h = streamRef.current;
    streamRef.current = null;
    h?.stop();
  }, [clearReconnectTimer]);

  const scheduleReconnect = useCallback((sessionId: string) => {
    if (reconnectTimerRef.current != null) return;
    if (!runningRef.current) return;
    if (currentRef.current?.id !== sessionId) return;
    const attempt = ++reconnectAttemptRef.current;
    const delay = Math.min(1000 * 2 ** Math.min(attempt - 1, 3), 8000);
    reconnectTimerRef.current = window.setTimeout(() => {
      reconnectTimerRef.current = null;
      const cur = currentRef.current;
      if (!cur || cur.id !== sessionId || !runningRef.current) return;
      void openStreamRef.current(sessionId);
    }, delay);
  }, []);

  const openStream = useCallback((sessionId: string): Promise<void> => {
    clearReconnectTimer();
    const token = ++streamTokenRef.current;
    const prev = streamRef.current;
    streamRef.current = null;
    prev?.stop();
    const handle = subscribeRescueStream(
      sessionId,
      (event) => {
        if (streamTokenRef.current !== token) return;
        reconnectAttemptRef.current = 0;
        handleEvent(event);
      },
      (info) => {
        if (streamTokenRef.current !== token) return;
        if (streamRef.current?.token === token) streamRef.current = null;
        // 4xx（会话不存在、登录过期等）重连也不会好，交给用户操作/刷新；
        // 网络错误与 5xx 才自动重连。
        const status = info?.status;
        if (status != null && status >= 400 && status < 500
            && status !== 408 && status !== 429) {
          return;
        }
        scheduleReconnect(sessionId);
      },
    );
    streamRef.current = { ...handle, sessionId, token };
    return handle.ready;
  }, [clearReconnectTimer, handleEvent, scheduleReconnect]);

  openStreamRef.current = openStream;

  const ensureStream = useCallback(
    (sessionId: string): Promise<void> => {
      const existing = streamRef.current;
      if (existing && existing.sessionId === sessionId) return existing.ready;
      return openStream(sessionId);
    },
    [openStream],
  );

  useEffect(() => () => stopStream(), [stopStream]);

  // 手机切网、锁屏唤醒后旧连接往往已经半开：回到前台或网络恢复时检查心跳
  // 是否还在流动，不新鲜就主动重连（新连接会先收到快照，把断线期间的输出补齐）。
  useEffect(() => {
    const revive = () => {
      if (document.visibilityState === "hidden") return;
      const cur = currentRef.current;
      if (!cur || !runningRef.current) return;
      const h = streamRef.current;
      if (h && h.sessionId === cur.id && Date.now() - h.lastActivity() < 30_000) return;
      void openStream(cur.id);
    };
    document.addEventListener("visibilitychange", revive);
    window.addEventListener("online", revive);
    return () => {
      document.removeEventListener("visibilitychange", revive);
      window.removeEventListener("online", revive);
    };
  }, [openStream]);

  const applySession = useCallback((session: RescueSession, opts?: { keepPanels?: boolean }) => {
    setCurrent(session);
    setArchiveCount(session.archiveCount ?? 0);
    setArchiveOpen(false);
    toolStartsRef.current = {};
    const folded = stateFromSnapshot(session, nk);
    setStagedQueue(session.stagedQueue ?? []);
    timelineFoldRef.current = folded;
    setChatItems(folded.items as unknown as ChatItem[]);
    setTodos(session.todos ?? []);
    setPlanMode(!!session.planMode);
    setTasks(session.tasks ?? []);
    commitAgents(agentsFromSession(session));
    setDeliverables(session.deliverables ?? []);
    if (!opts?.keepPanels) {
      setAgentTabs([]);
      setAgentViewId(null);
      setPreviewAttachment(null);
      setRightTab((tab) => (tab === "preview" ? "files" : tab));
    }
    if (session.workspace) setActiveWorkspace(session.workspace);
    if (session.permissionMode) setDraftMode(session.permissionMode);
    setDraftReasoningLevel(session.reasoningLevel ?? "");
    setApprovalQueue(session.pendingApprovals && session.pendingApprovals.length > 0
      ? session.pendingApprovals
      : session.pendingApproval ? [session.pendingApproval] : []);
    setQuestion(session.pendingQuestion ?? null);
    setPlanRequest(session.pendingPlan ?? null);
  }, []);
  applySessionRef.current = applySession;

  useEffect(() => {
    const timer = window.setInterval(() => {
      const cur = currentRef.current;
      if (!cur || !cur.running || !runningRef.current) return;
      const h = streamRef.current;
      if (h && Date.now() - h.lastActivity() < 20_000) return;
      // Lightweight liveness convergence when SSE is half-open or suspended.
      void rescueApi.openSession(cur.id).then((session) => {
        if (currentRef.current?.id !== cur.id || !session.running) {
          setCurrent((c) => (c && session.id === c.id ? { ...c, running: !!session.running } : c));
        }
      }).catch(() => {});
    }, 10_000);
    return () => window.clearInterval(timer);
  }, []);

  const openSession = useCallback(
    async (id: string) => {
      setError(null);
      setSidebarOpen(false);
      clearStopTimer();
      stoppingRef.current = false;
      setStopping(false);
      try {
        const session = await rescueApi.openSession(id);
        applySession(session);
        // 服务端说这个会话仍在跑就必须挂流，不能只依赖全局 status 的渲染时机：
        // 首次加载自动选中会话时 runningRef 可能还是旧值，漏流会让页面停在转圈。
        if (runningRef.current || session.running) await ensureStream(id);
        followRef.current = true;
        setDoneNotice(false);
        setTimeout(scrollBottom, 60);
      } catch (e) {
        setError(e instanceof Error ? e.message : "打开会话失败");
      }
    },
    [applySession, clearStopTimer, ensureStream, scrollBottom],
  );

  const refreshStatus = useCallback(async () => {
    try {
      const st = await rescueApi.status();
      setStatus(st);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取状态失败");
    }
  }, []);

  const createNewSession = useCallback(async (boot?: RescueBootstrap | null) => {
    const b = boot ?? bootstrapRef.current;
    if (!b) return null;
    const connectionId = draftConnectionId ?? b.defaultConnectionId ?? b.connections[0]?.id;
    if (!connectionId) {
      setError("没有可用模型账户，请先在「模型管理」中添加");
      return null;
    }
    try {
      const session = await rescueApi.createSession(
        "新会话",
        connectionId,
        draftModel,
        draftMode,
        activeWorkspace || b.defaultWorkspace || b.workspace,
        draftReasoningLevel || undefined,
      );
      setSessions((prev) => [
        { id: session.id, title: session.title, model: session.model, createdAt: Date.now(), running: false },
        ...prev,
      ]);
      applySession(session);
      followRef.current = true;
      setDoneNotice(false);
      if (status?.running) await ensureStream(session.id);
      setTimeout(() => composerRef.current?.focus(), 50);
      return session;
    } catch (e) {
      setError(e instanceof Error ? e.message : "创建会话失败");
      return null;
    }
  }, [activeWorkspace, applySession, draftConnectionId, draftMode, draftModel, draftReasoningLevel, ensureStream, status?.running]);

  const loadBootstrap = useCallback(async () => {
    try {
      const b = await rescueApi.bootstrap();
      setBootstrap(b);
      setStatus(b.status);
      setSessions(b.sessions);
      setWorkspaces(b.workspaces ?? [b.workspace]);
      setActiveWorkspace((prev) => prev || b.defaultWorkspace || b.workspace);
      return b;
    } catch (e) {
      setError(e instanceof Error ? e.message : "加载失败");
      return null;
    }
  }, []);

  useEffect(() => {
    void loadBootstrap().then((b) => {
      if (!b || currentRef.current) return;
      if (b.sessions.length > 0) {
        void openSession(b.sessions[0].id);
      } else if (b.status.running) {
        void createNewSession(b);
      }
    });
    const timer = window.setInterval(() => void refreshStatus(), 10000);
    return () => window.clearInterval(timer);
  }, [loadBootstrap, openSession, refreshStatus, createNewSession]);

  useEffect(() => {
    if (!status?.running) stopStream();
  }, [status?.running, stopStream]);

  const runCommand = useCallback(
    (raw: string): Promise<boolean | "keep"> => runSlashCommand(raw, {
      current: () => {
        const c = currentRef.current;
        return c
          ? { id: c.id, title: c.title, model: c.model, permissionMode: c.permissionMode, workspace: c.workspace }
          : null;
      },
      planMode: () => planMode,
      workspaceFallback: () => status?.workspace ?? "—",
      running: () => runningRef.current,
      hasUndoablePrompt: () => chatItemsRef.current.some((it) => it.role === "user" && it.turnOrdinal),
      notify: (kind, text) => toast(kind, text),
      pushNotice: (text) => {
        commitChatItems((prev) => [...prev, { key: nk(), role: "notice", kind: "info", text }]);
      },
      createNewSession: async () => { await createNewSession(); },
      refreshSessionList: () => { void refreshSessionList(); },
      openSidebar: () => setSidebarOpen(true),
      onSessionRenamed: (id, title) => {
        setSessions((prev) => prev.map((it) => it.id === id ? { ...it, title } : it));
        setCurrent((c) => (c && c.id === id ? { ...c, title } : c));
      },
      applySession: (session, opts) => applySession(session, opts),
      setPlanMode: async (id, on) => { await rescueApi.setPlanMode(id, on); },
      onPlanModeChanged: (on) => setPlanMode(on),
      setAttachments: (files) => setAttachments(files),
      setComposerValue: (value) => composerRef.current?.setValue(value),
      openUndoPicker: () => setUndoPickerOpen(true),
      openSettings: (tab) => openSettings(tab),
      onSessionForked: (fork) => {
        setSessions((prev) => [
          { id: fork.id, title: fork.title, model: fork.model, createdAt: Date.now(), running: false },
          ...prev,
        ]);
      },
      ensureStream: async (id) => { await ensureStream(id); },
      downloadMarkdown: (filename, markdown) => {
        const blob = new Blob([markdown], { type: "text/markdown;charset=utf-8" });
        const a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = filename;
        a.click();
        URL.revokeObjectURL(a.href);
      },
      api: {
        renameSession: (id, title) => rescueApi.renameSession(id, title),
        compact: (id, instruction) => rescueApi.compact(id, instruction),
        undo: (id, opts) => rescueApi.undo(id, opts),
        fork: (id) => rescueApi.forkSession(id),
        exportMd: (id) => rescueApi.exportMd(id),
      },
    }),
    [applySession, createNewSession, ensureStream, planMode, status?.workspace],
  );

  const openSettings = useCallback((tab: "models" | "settings" | "appearance" | "ssh") => {
    setSettingsTab(tab);
    setSettingsOpen(true);
    if (tab === "settings") {
      void api.agentPassword().then((st) => {
        // 这里只给当前 Rescue 会话换“面板 API”权限；rescue-* 是外部票专用
        // 能力，不走这个会话级入口，也不应出现在这张勾选表里。
        const scopes = (st.scopes ?? []).filter((s) => s in AGENT_SCOPE_LABEL);
        setAgentPwStatus({ set: !!st.set, applicable: !!st.applicable, scopes });
        setAgentScopes((prev) => (prev.length ? prev.filter((s) => scopes.includes(s)) : scopes));
      }).catch(() => setAgentPwStatus(null));
    }
  }, []);

  const closeSettings = useCallback(() => {
    setSettingsOpen(false);
    void loadBootstrap();
    // 模型管理里可能刚改过上下文上限/能力：刷新当前会话，让占用环立刻按新窗口算。
    const cur = currentRef.current;
    if (cur) {
      void rescueApi.openSession(cur.id)
        .then((session) => applySession(session, { keepPanels: true }))
        .catch(() => {});
    }
  }, [loadBootstrap, applySession]);

  type UndoRequest = { ordinal?: number; promptPreview?: string };
  const [undoConfirm, setUndoConfirm] = useState<UndoRequest | null>(null);
  const [undoBusy, setUndoBusy] = useState(false);

  // 预估本次撤回会回退掉的轮次里动过哪些文件（服务端还会按真实成功落盘的工具结果再核一遍并通知模型）。
  const undoImpactPreview = useMemo(() => {
    if (!undoConfirm) return null;
    let minOrd = undoConfirm.ordinal;
    if (minOrd === undefined) {
      for (let i = chatItems.length - 1; i >= 0; i--) {
        const it = chatItems[i];
        if (it.role === "user" && it.turnOrdinal !== undefined) {
          minOrd = it.turnOrdinal;
          break;
        }
      }
    }
    const calls: UndoToolCallView[] = [];
    for (const item of chatItems) {
      if (item.role !== "assistant") continue;
      if (minOrd !== undefined && item.userTurnOrdinal !== undefined && item.userTurnOrdinal < minOrd) continue;
      for (const e of item.entries) {
        if (e.kind === "tool" && e.name) {
          calls.push({
            name: e.name,
            args: e.args,
            result: e.result as Record<string, unknown> | undefined,
            pending: e.pending,
            prepared: (e as { prepared?: boolean }).prepared,
          });
        }
      }
    }
    return collectUndoWorkspaceImpact(calls);
  }, [undoConfirm, chatItems]);

  // Kimi Code 语义：撤回指定真实用户轮次（不传 ordinal 则撤最后一轮），
  // 原文与附件放回输入框并写入草稿持久化。实际执行前统一经确认框。
  const executeUndo = useCallback(async (req: UndoRequest) => {
    const cur = currentRef.current;
    if (!cur) return false;
    try {
      const updated = await rescueApi.undo(cur.id, req.ordinal != null ? { userTurnOrdinal: req.ordinal } : undefined);
      setSending(false);
      applySession(updated, { keepPanels: true });
      setAttachments(updated.undoAttachments ?? []);
      composerRef.current?.setValue(updated.undoPrompt ?? "");
      setUndoConfirm(null);
      setUndoPickerOpen(false);
      const nFiles = Array.isArray(updated.undoFiles) ? updated.undoFiles.length : 0;
      toast("success", nFiles > 0
        ? `已撤销，原文已放回输入框；${nFiles} 个残留改动文件已列名单通知模型`
        : "已撤销，原文已放回输入框");
      return true;
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "撤销失败");
      return false;
    }
  }, [applySession]);

  const requestUndoLast = useCallback(() => {
    setUndoConfirm({ ordinal: undefined });
  }, []);

  const [turnConfirm, setTurnConfirm] = useState<
    { kind: "fork"; ordinal: number } | null
  >(null);
  const [turnActionBusy, setTurnActionBusy] = useState(false);

  const runConfirmedTurnAction = useCallback(async () => {
    const action = turnConfirm;
    if (!action) return;
    const cur = currentRef.current;
    if (!cur) { setTurnConfirm(null); return; }
    setTurnActionBusy(true);
    try {
      const fork = await rescueApi.forkSession(cur.id, action.ordinal);
      setSessions((prev) => [
        { id: fork.id, title: fork.title, model: fork.model, createdAt: Date.now(), running: false },
        ...prev.filter((s) => s.id !== fork.id),
      ]);
      setTurnConfirm(null);
      applySession(fork, { keepPanels: false });
      toast("success", "已从这里分叉创建新会话");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    } finally {
      setTurnActionBusy(false);
    }
  }, [turnConfirm, applySession]);

  const effectiveMode = current?.permissionMode ?? draftMode;

  const selectMode = async (mode: string) => {
    setModeMenuOpen(false);
    setDraftMode(mode);
    if (!status?.running) return;
    const cur = currentRef.current;
    if (!cur) return;
    try {
      const updated = await rescueApi.setMode(cur.id, mode);
      setCurrent((c) => (c ? { ...c, permissionMode: updated.permissionMode ?? mode } : c));
    } catch (e) {
      setError(e instanceof Error ? e.message : "切换权限模式失败");
    }
  };

  const send = async (delivery: "queue" | "steer" = "queue", textOverride?: string) => {
    // 输入框为空时点「注入」/ Ctrl+S：若预备队列里已有排队项，直接全部立即注入当前回合
    if (delivery === "steer" && !(textOverride ?? "").trim() && attachments.length === 0
        && current?.running && stagedQueue.some((it) => it.kind === "queue")) {
      try {
        const res = await rescueApi.injectQueued(current.id);
        if (res?.stagedQueue) setStagedQueue(res.stagedQueue);
        if (res?.injected) toast("success", `已将 ${res.injected} 条排队消息立即注入当前回合`);
      } catch (e) {
        toast("error", "注入失败：" + (e instanceof Error ? e.message : ""));
      }
      return;
    }
    const text = (textOverride ?? "").trim();
    if ((!text && attachments.length === 0) || sending || !status?.running || !bootstrap) return;
    if (text.startsWith("/") && attachments.length === 0 && !current?.running) {
      try {
        const handled = await runCommand(text);
        if (handled) {
          // runCommand 返回 "keep" 表示已回填原文到输入框，此时不 clear。
          if (handled !== "keep") composerRef.current?.clear();
          return;
        }
      } catch (e) {
        setError(e instanceof Error ? e.message : "命令执行失败");
        return;
      }
    }
    const pendingAttachments = attachments;
    const attachmentIds = pendingAttachments.map((a) => a.id);
    if (current?.running) {
      const submittedText = text;
      try {
        // 不往正式对话流塞临时假气泡，只交给后端写入预备队列；服务端广播 staged_changed 后渲染队列卡片。
        // 在返回前做一个本地乐观队列行，服务端回包/广播会立即以真实 ID 覆盖。
        const optimisticId = "stg-local-" + Date.now();
        setStagedQueue((prev) => [...prev, { id: optimisticId, kind: delivery === "steer" ? "steer" : "queue", text: submittedText, addedAt: Date.now() }]);
        composerRef.current?.clear();
        setAttachments([]);
        await rescueApi.sendMessage(current.id, submittedText, { attachments: attachmentIds, delivery });
        // 拉一次 openSession 确保本地乐观 ID 被服务端真实 stagedQueue 替换（避免服务端事件先到导致乐观行残留）
        const sess = await rescueApi.openSession(current.id);
        if (sess?.stagedQueue) setStagedQueue(sess.stagedQueue);
      } catch (e) {
        setStagedQueue((prev) => prev.filter((it) => it.text !== submittedText));
        composerRef.current?.setValue(text);
        toast("error", `加入预备队列失败（提示词已保留在输入框）：${e instanceof Error ? e.message : ""}`);
      }
      return;
    }
    setSending(true);
    setError(null);
    let optimisticKey = "";
    try {
      let target = current;
      if (!target) {
        const connectionId = draftConnectionId ?? bootstrap.defaultConnectionId ?? bootstrap.connections[0]?.id;
        if (!connectionId) throw new Error("没有可用模型账户，请先在「模型管理」中添加");
        const created = await rescueApi.createSession(
          "新会话", connectionId, draftModel, draftMode, activeWorkspace,
          draftReasoningLevel || undefined,
        );
        setSessions((prev) => [
          { id: created.id, title: created.title, model: created.model, createdAt: Date.now(), running: true },
          ...prev,
        ]);
        commitChatItems([]);
        applySession(created);
        target = created;
        await ensureStream(created.id);
      } else {
        await ensureStream(target.id);
      }
      // 乐观气泡在发 HTTP 请求前插入（SSE user 事件若先到也不会重复添加）；
      // 若发送失败则按唯一 key 精准回滚这两个乐观元素，草稿在确认成功后才清空。
      optimisticKey = `opt-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const oUserKey = optimisticKey;
      const oAsstKey = `${optimisticKey}-asst`;
      commitChatItems((prev) => {
        const ord = countRealUserPrompts(prev.map((it) => it.role === "user" ? it.text : undefined)) + 1;
        return appendOptimisticPrompt(prev,
          { key: oUserKey, role: "user", text,
            attachments: pendingAttachments.length > 0 ? pendingAttachments : undefined,
            turnOrdinal: ord },
          { key: oAsstKey, role: "assistant", entries: [], live: true, userTurnOrdinal: ord });
      });
      setCurrent((c) => (c ? { ...c, running: true } : c));
      followRef.current = true;
      setDoneNotice(false);
      scrollBottom();

      const res = await rescueApi.sendMessage(target.id, text, { attachments: attachmentIds });
      if (!res.started) {
        commitChatItems((prev) => rollbackOptimisticPrompt(prev, oUserKey, oAsstKey));
        setCurrent((c) => (c ? { ...c, running: false } : c));
        toast("error", "当前会话仍有上一回合在执行（提示词已保留在输入框）");
        return;
      }
      // 发送成功：清当前会话草稿与未落库前的 __new__ 草稿（乐观气泡已在列表中，SSE 重发也走查重）。
      composerRef.current?.clear();
      clearDraft(null);
      setAttachments([]);
    } catch (e) {
      if (optimisticKey) {
        const oUserKey = optimisticKey;
        commitChatItems((prev) => rollbackOptimisticPrompt(prev, oUserKey, `${oUserKey}-asst`));
      }
      // 失败时回填原文并持久化为草稿，绝不丢字。
      composerRef.current?.setValue(text);
      clearDraft(null);
      commitChatItems((prev) => [...prev, {
        key: nk(),
        role: "notice",
        kind: "error",
        text: `${e instanceof Error ? e.message : "发送失败"}（提示词已保留在输入框）`,
      }]);
      setCurrent((c) => (c ? { ...c, running: false } : c));
    } finally {
      setSending(false);
    }
  };

  const resolveApprovalDock = useCallback(
    (choice: ApprovalChoice, reason: string) => {
      const cur = currentRef.current;
      const approvalId = approval?.approvalId;
      if (!cur || !approvalId) return;
      const mapped = choice === 1 ? "once"
        : choice === 2 ? "session"
          : choice === 3 ? "reject"
            : choice === 5 ? "always" : "reject_with_reason";
      rescueApi
        .approve(cur.id, approvalId, mapped, choice === 4 ? reason : undefined)
        .then(() => setApprovalQueue((prev) => prev.filter((a) => a.approvalId !== approvalId)))
        .catch((e) => setError(e instanceof Error ? e.message : "提交审批失败"));
    },
    [approval?.approvalId],
  );

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      // Never hijack IME composition keys (e.g. Esc closing the candidate popup).
      if (e.isComposing || e.keyCode === 229) return;
      const modalOpen = settingsOpen || workspaceModal || renameOpen || deleteOpen
          || diagOpen || undoPickerOpen || undoConfirm !== null || turnConfirm !== null;
      if (e.key === "Tab" && e.shiftKey && !modalOpen && !approval && status?.running) {
        e.preventDefault();
        const currentMode = currentRef.current?.permissionMode ?? draftMode;
        const index = MODES.findIndex((mode) => mode.id === currentMode);
        const next = MODES[(index + 1) % MODES.length];
        void selectMode(next.id);
        return;
      }
      if (e.key === "Escape" && !approval && !modalOpen && currentRef.current?.running) {
        e.preventDefault();
        requestStop();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [approval, deleteOpen, diagOpen, draftMode, renameOpen, requestStop,
      selectMode, settingsOpen, status?.running, workspaceModal, undoPickerOpen, undoConfirm, turnConfirm]);

  /// 提交整组答案；空数组 = 放弃（后端给模型 dismissed note，模型自行决策）。
  const submitQuestion = async (payload: { question: string; answer: string }[]) => {
    const cur = currentRef.current;
    if (!cur || !question?.id || questionBusy) return;
    setQuestionBusy(true);
    try {
      const answeredId = question.id;
      await rescueApi.answerQuestion(cur.id, answeredId, payload);
      setQuestion((prev) => (prev?.id === answeredId ? null : prev));
    } catch (e) {
      setError(e instanceof Error ? e.message : "提交回答失败");
    } finally {
      setQuestionBusy(false);
    }
  };

  const submitPlan = async (approved: boolean) => {
    const cur = currentRef.current;
    if (!cur) return;
    try {
      await rescueApi.resolvePlan(cur.id, { approved, feedback: planFeedback });
      setPlanRequest((prev) => (prev === planRequest ? null : prev));
      setPlanFeedback("");
      if (approved) setPlanMode(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : "提交计划审批失败");
    }
  };

  const openDiag = async () => {
    setDiagOpen(true);
    try {
      const [ov, cp] = await Promise.all([rescueApi.overview(), rescueApi.checkpoints()]);
      setOverview(ov);
      setCheckpoints(cp.checkpoints);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取诊断失败");
    }
  };

  const changedFiles = useMemo(() => {
    const map = new Map<string, { kind: string; diff: string; content?: string }>();
    for (const item of chatItems) {
      if (item.role !== "assistant") continue;
      for (const entry of item.entries) {
        if (entry.kind !== "tool" || (entry.name !== "Write" && entry.name !== "Edit")) continue;
        const path = typeof entry.args?.path === "string" ? entry.args.path : "";
        if (!path) continue;
        const result = entry.result ?? {};
        const diff = typeof result.diff === "string" ? result.diff
          : typeof result.output === "string" && result.output.includes("--- a/")
            ? result.output.slice(result.output.indexOf("--- a/")) : "";
        const content = entry.name === "Write" && typeof entry.args?.content === "string"
          ? entry.args.content : undefined;
        map.set(path, { kind: entry.name === "Write" ? "写入" : "编辑", diff, content });
      }
    }
    return Array.from(map.entries());
  }, [chatItems]);

  const loadFiles = useCallback(async (path?: string) => {
    try {
      const res = await rescueApi.workspaceFiles(path, currentRef.current?.id);
      setFileEntries(res.entries);
      setFilePath(res.path);
      setFileError(null);
    } catch (e) {
      setFileError(e instanceof Error ? e.message : "读取目录失败");
    }
  }, []);

  const openPreview = useCallback(async (path: string) => {
    try {
      const res = await rescueApi.workspaceFile(path, currentRef.current?.id);
      setOpenFile(res);
      setPreviewMode(true);
      setRightOpen(true);
      setRightTab("files");
      setFileError(null);
    } catch (e) {
      setFileError(e instanceof Error ? e.message : "读取文件失败");
    }
  }, []);

  useEffect(() => {
    if (rightOpen && rightTab === "files") {
      setOpenFile(null);
      setDiffPath(null);
      void loadFiles();
    }
  }, [rightOpen, rightTab, current?.id, loadFiles]);

  // 转码队列侧边栏已拆到 TranscodeQueuePanel（仅页签激活时 2s 轮询）
  const transcodeQueueController = useTranscodeQueue(rightOpen && rightTab === "transcode");

  /// 上传一个附件到救援附件存储（服务端做类型/大小校验与 PDF/Office 文本抽取），
  /// 成功后进入待发送列表。与聊天页同一套限制：图片 20 MB，其它 50 MB，最多 8 个。
  const uploadOne = async (file: File, sessionId: string | undefined): Promise<ChatAttachment | null> => {
    try {
      const uploaded = await rescueApi.uploadAttachment(sessionId, file);
      setAttachments((prev) => (prev.length >= MAX_ATTACHMENTS ? prev : [...prev, uploaded]));
      return uploaded;
    } catch (e) {
      setError(e instanceof Error ? e.message : `上传 ${file.name} 失败`);
      return null;
    }
  };

  const addFiles = async (files: FileList | File[] | null) => {
    if (!files || files.length === 0) return;
    setUploading(true);
    setError(null);
    try {
      for (const raw of Array.from(files)) {
        if (attachments.length >= MAX_ATTACHMENTS) {
          setError(`单条消息最多 ${MAX_ATTACHMENTS} 个附件`);
          break;
        }
        const image = isImageFile(raw);
        const limit = image ? 20 * 1024 * 1024 : 50 * 1024 * 1024;
        if (raw.size > limit) {
          setError(`${raw.name} 超过 ${image ? 20 : 50} MB`);
          continue;
        }
        // 大图在浏览器里压到最长边 2048（与聊天页一致），GIF 原样上传
        const file = image ? await prepareImage(raw) : raw;
        await uploadOne(file, currentRef.current?.id);
      }
    } finally {
      setUploading(false);
    }
  };

  /// 粘贴的长文本不灌满输入框：超过阈值转成 .txt 附件（与聊天页相同的 1800 字阈值）。
  const uploadLongText = async (text: string) => {
    const file = new File([text], `粘贴文本-${Date.now()}.txt`, { type: "text/plain" });
    setUploading(true);
    try {
      await uploadOne(file, currentRef.current?.id);
    } finally {
      setUploading(false);
    }
  };

  const openAttachmentPreview = (attachment: ChatAttachment) => {
    setPreviewAttachment(attachment);
    setRightTab("preview");
    setRightOpen(true);
  };

  const removeAttachment = (id: string) => {
    setAttachments((prev) => prev.filter((a) => a.id !== id));
  };

  const applyAuth = useCallback((auth?: RescueAuthStatus) => {
    if (!auth) return;
    setCurrent((c) => (c ? {
      ...c,
      auth,
      elevated: auth.developerElevated,
      elevatedUntil: auth.developerUntil,
    } : c));
  }, []);

  // 统一入口：不再单独弹授权窗口，直接打开「设置 → 授权与设置」页签里的内嵌授权面板。
  const openAuthModal = useCallback(() => {
    setElevatePassword("");
    setElevateError(null);
    setAgentPassword("");
    setAgentAuthMsg(null);
    setPanelTokenText("");
    setPanelTokenMsg(null);
    setSettingsTab("settings");
    setSettingsOpen(true);
    void api.agentPassword().then((st) => {
      const scopes = (st.scopes ?? []).filter((s) => s in AGENT_SCOPE_LABEL);
      setAgentPwStatus({ set: !!st.set, applicable: !!st.applicable, scopes });
      setAgentScopes(scopes);
    }).catch(() => setAgentPwStatus(null));
  }, []);

  const doElevate = async () => {
    if (!elevatePassword || elevateBusy) return;
    const cur = currentRef.current;
    if (!cur) {
      setElevateError("请先打开或新建一个会话");
      return;
    }
    setElevateBusy(true);
    setElevateError(null);
    try {
      await api.elevateDeveloper(elevatePassword);
      const resp = await rescueApi.elevate(cur.id, elevatePassword);
      if (resp.elevated === false) {
        setElevateError(resp.error ?? "验证失败");
        return;
      }
      applyAuth(resp.auth);
      setElevatePassword("");
      setAgentAuthMsg({ ok: true, text: "已验证开发者密码：实例管理与全部面板 API 权限已开启，30 分钟内有效" });
      setError(null);
    } catch (e) {
      setElevateError(e instanceof Error ? e.message : "验证失败");
    } finally {
      setElevateBusy(false);
    }
  };

  const doAgentAuth = async () => {
    const cur = currentRef.current;
    if (!cur || !agentPassword || agentScopes.length === 0 || agentAuthBusy) return;
    setAgentAuthBusy(true);
    setAgentAuthMsg(null);
    try {
      const resp = await rescueApi.agentAuth(cur.id, agentPassword, agentScopes);
      if (resp.ok === false) {
        setAgentAuthMsg({ ok: false, text: resp.error ?? "agent 授权失败" });
        return;
      }
      setAgentPassword("");
      applyAuth(resp.auth);
      setAgentAuthMsg({
        ok: true,
        text: `已开启面板 API 权限：${scopeSummary(resp.scopes)}，剩余 ${remainingMinutes(resp.expiresAt)} 分钟`,
      });
    } catch (e) {
      setAgentAuthMsg({ ok: false, text: e instanceof Error ? e.message : "agent 授权失败" });
    } finally {
      setAgentAuthBusy(false);
    }
  };

  const doSetPanelToken = async () => {
    const cur = currentRef.current;
    if (!cur || !panelTokenText.trim() || panelTokenBusy) return;
    setPanelTokenBusy(true);
    setPanelTokenMsg(null);
    try {
      const resp = await rescueApi.setPanelToken(cur.id, panelTokenText);
      if (resp.ok === false) {
        setPanelTokenMsg({ ok: false, text: resp.error ?? "token 无效" });
        return;
      }
      setPanelTokenText("");
      applyAuth(resp.auth);
      setPanelTokenMsg({
        ok: true,
        text: `已启用这张授权票：${scopeSummary(resp.scopes)}，剩余 ${remainingMinutes(resp.expiresAt)} 分钟`,
      });
    } catch (e) {
      setPanelTokenMsg({ ok: false, text: e instanceof Error ? e.message : "token 解析失败" });
    } finally {
      setPanelTokenBusy(false);
    }
  };

  const doRevokeAuth = async () => {
    const cur = currentRef.current;
    if (!cur || revokeBusy) return;
    setRevokeBusy(true);
    setAgentAuthMsg(null);
    setPanelTokenMsg(null);
    try {
      const resp = await rescueApi.revokeAuth(cur.id);
      applyAuth(resp.auth);
      setAgentAuthMsg({ ok: true, text: "已撤销本会话的全部授权" });
    } catch (e) {
      setAgentAuthMsg({ ok: false, text: e instanceof Error ? e.message : "撤销失败" });
    } finally {
      setRevokeBusy(false);
    }
  };

  const auth = current?.auth;
  let authBadge = "未授权";
  if (auth?.developerElevated && auth?.panelToken?.configured) authBadge = "全部权限";
  else if (auth?.developerElevated) authBadge = "仅实例管理";
  else if (auth?.panelToken?.configured) authBadge = "仅面板 API";

  const modelGroups = useMemo<ModelGroup[]>(() => {
    return (bootstrap?.connections ?? []).map((c) => {
      const billing = c.billingKind === "plan" ? "订阅"
        : c.billingKind === "payg" ? "按量"
          : c.source === "env" ? "环境变量" : "面板账户";
      const modelIds = Array.from(new Set([
        ...(c.models ?? []),
        ...(c.defaultModel ? [c.defaultModel] : []),
      ])).filter(Boolean);
      return {
        name: c.id,
        label: `${c.displayName} · ${billing}`,
        vendor: c.vendor || c.source,
        models: modelIds.map((id) => ({
          id,
          capabilities: c.modelCapabilities?.[id] ?? UNKNOWN_CAPS,
        })),
      };
    }).filter((group) => group.models.length > 0);
  }, [bootstrap]);

  const activeConnectionId = current?.connectionId
    ?? draftConnectionId
    ?? bootstrap?.defaultConnectionId
    ?? bootstrap?.connections[0]?.id
    ?? null;
  const activeModel = current?.model
    ?? draftModel
    ?? bootstrap?.connections.find((c) => c.id === activeConnectionId)?.defaultModel
    ?? bootstrap?.connections[0]?.defaultModel
    ?? null;

  // 思考挡位：能力声明来自与聊天页同一套 modelCapabilities（reasoningMode），
  // 所以同一个模型在应急页和聊天页给出的挡位选项一致。
  const activeConn = bootstrap?.connections.find((c) => c.id === activeConnectionId)
    ?? bootstrap?.connections.find((c) => (c.models ?? []).includes(activeModel ?? ""));
  const activeCaps: ChatModelCapabilities | undefined = activeModel
    ? activeConn?.modelCapabilities?.[activeModel]
    : undefined;
  const reasoningMode: ChatReasoningMode | undefined = activeCaps?.reasoningMode
    ?? (activeCaps?.reasoning
      ? { kind: "effort", canDisable: true, efforts: ["low", "medium", "high"],
          minBudget: 0, maxBudget: 0, source: "builtin" }
      : undefined);
  const effectiveReasoning = current?.reasoningLevel ?? draftReasoningLevel;

  const selectReasoning = async (level: string) => {
    setDraftReasoningLevel(level);
    const cur = currentRef.current;
    if (!cur || !status?.running) return;
    try {
      const updated = await rescueApi.setReasoning(cur.id, level);
      setCurrent((c) => (c ? { ...c, reasoningLevel: updated.reasoningLevel ?? level } : c));
    } catch (err) {
      setError(err instanceof Error ? err.message : "切换思考挡位失败");
    }
  };

  const pickModel = async (connectionId: string, model: string) => {
    setDraftConnectionId(connectionId);
    setDraftModel(model);
    const cur = currentRef.current;
    if (!cur) return;
    if (cur.running) {
      setError("回合进行中，结束后可切换模型");
      return;
    }
    try {
      const updated = await rescueApi.setModel(cur.id, connectionId, model);
      setCurrent((c) => (c ? {
        ...c,
        model: updated.model,
        connectionId: updated.connectionId,
        contextWindow: updated.contextWindow ?? c.contextWindow,
        contextTokens: updated.contextTokens ?? c.contextTokens,
        contextPercent: updated.contextPercent ?? c.contextPercent,
        contextSource: updated.contextSource ?? c.contextSource,
        contextBreakdown: updated.contextBreakdown ?? c.contextBreakdown,
        contextEstimated: updated.contextEstimated ?? c.contextEstimated,
      } : c));
      setDraftModel(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : "切换模型失败");
    }
  };

  const approvalRequest = useMemo(
    () => parseApprovalRequest(approval, current?.workspace ?? status?.workspace),
    [approval, current?.workspace, status?.workspace],
  );

  const refreshSessionList = () => {
    void rescueApi.listSessions().then((r) => setSessions(r.sessions)).catch(() => {});
  };
  const handleForkSession = (id: string) => {
    setSessionMenuId(null);
    setMenuOpen(false);
    void rescueApi.forkSession(id).then(async (f) => {
      refreshSessionList();
      applySession(f);
      if (runningRef.current) await ensureStream(f.id);
      setSidebarOpen(false);
    }).catch((err) => setError(err instanceof Error ? err.message : "分叉失败"));
  };
  const handleToggleArchive = (item: { id: string; archived?: boolean }) => {
    setSessionMenuId(null);
    setMenuOpen(false);
    void rescueApi.archiveSession(item.id, !item.archived)
      .then(() => {
        setSessions((prev) => prev.map((s) => s.id === item.id ? { ...s, archived: !item.archived } : s));
      })
      .catch((err) => setError(err instanceof Error ? err.message : "归档失败"));
  };
  const handleTogglePin = (item: { id: string; pinned?: boolean }) => {
    setSessionMenuId(null);
    setMenuOpen(false);
    void rescueApi.pinSession(item.id, !item.pinned)
      .then((res) => {
        setSessions((prev) => prev.map((s) => s.id === item.id ? { ...s, pinned: res.pinned } : s));
        toast("success", res.pinned ? "已置顶会话" : "已取消置顶");
      })
      .catch((err) => setError(err instanceof Error ? err.message : "置顶失败"));
  };
  const handleExportSessionById = (id: string, fallbackTitle?: string) => {
    setSessionMenuId(null);
    setMenuOpen(false);
    void rescueApi.exportMd(id).then(({ markdown }) => {
      const blob = new Blob([markdown], { type: "text/markdown;charset=utf-8" });
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = `${fallbackTitle || "rescue"}.md`;
      a.click();
      URL.revokeObjectURL(a.href);
      toast("success", "已导出 Markdown");
    }).catch((err) => toast("error", err instanceof Error ? err.message : "导出失败"));
  };
  const handleCopySessionId = (id: string) => {
    setSessionMenuId(null);
    setMenuOpen(false);
    void tryCopyClipboardText(id).then((ok) => {
      toast(ok ? "success" : "info", ok ? "已复制会话 ID" : `会话 ID：${id}`);
    });
  };
  const handleDeleteTarget = () => {
    if (!deleteTarget) return;
    const target = deleteTarget;
    void rescueApi.deleteSession(target.id).then(() => {
      clearDraft(target.id);
      setSessions((prev) => prev.filter((it) => it.id !== target.id));
      if (currentRef.current?.id === target.id) {
        stopStream();
        setCurrent(null);
        commitChatItems([]);
      }
    }).catch((err) => setError(err instanceof Error ? err.message : "删除失败"));
    setDeleteTarget(null);
    setDeleteOpen(false);
  };
  const openRenameModal = (id: string, title: string) => {
    setRenameTarget({ id, title });
    setRenameValue(title || "");
    setRenameOpen(true);
    setSessionMenuId(null);
    setMenuOpen(false);
  };
  const handleRenameTarget = () => {
    const nextTitle = renameValue.trim();
    if (!renameTarget || !nextTitle || renameBusy) return;
    const targetId = renameTarget.id;
    setRenameBusy(true);
    void rescueApi.renameSession(targetId, nextTitle).then((updated) => {
      const applied = updated?.title || nextTitle;
      setSessions((prev) => prev.map((it) => it.id === targetId ? { ...it, title: applied } : it));
      setCurrent((c) => (c && c.id === targetId ? { ...c, title: applied } : c));
      setRenameTarget(null);
      setRenameOpen(false);
      toast("success", "会话已重命名");
    }).catch((err) => {
      // 保留弹窗与已输入内容，方便用户修正后重试，不再“点了没反应”。
      setError(err instanceof Error ? err.message : "重命名失败");
    }).finally(() => setRenameBusy(false));
  };
  const handleCompactSession = (id: string) => {
    setSessionMenuId(null);
    setMenuOpen(false);
    void rescueApi.compact(id).then(applySession)
      .catch((err) => setError(err instanceof Error ? err.message : "压缩上下文失败"));
  };
  const archivedCount = sessions.filter((s) => s.archived).length;
  const filteredSessions = sessions.filter((s) => (
    (showArchived || !s.archived)
    && (!search.trim() || s.title.toLowerCase().includes(search.trim().toLowerCase()))
  )).sort((a, b) => Number(!!b.pinned) - Number(!!a.pinned) || b.createdAt - a.createdAt);
  const running = !!(current?.running || sending);
  const agentView = agentViewId ? agents[agentViewId] ?? null : null;
  const agentCards = useMemo(() => agentCardsOf(agents), [agents]);
  const agentsRef = useRef<Record<string, AgentRow>>({});
  const onOpenAgentByCall = useCallback((callId: string) => {
    const hit = agentsRef.current[callId];
    if (hit) openAgentViewRef.current(hit.id);
  }, []);
  const openAgentViewRef = useRef<(id: string) => void>(() => {});
  /// 打开（或聚焦）一个子 Agent 标签页：右侧统一面板切到子 Agent 视图。
  const openAgentView = (id: string) => {
    setAgentTabs((prev) => (prev.includes(id) ? prev : [...prev, id]));
    setAgentViewId(id);
    setRightTab("agents");
    setRightOpen(true);
  };
  openAgentViewRef.current = openAgentView;
  agentsRef.current = agents;
  /// 关闭一个子 Agent 标签页：只关标签，不删记录。关的是激活页就切到相邻标签；
  /// 一个标签都不剩时退回「子 Agent」列表（面板本身用右上角 × 关闭）。
  const closeAgentView = (id: string) => {
    const rest = agentTabs.filter((t) => t !== id && agents[t]);
    setAgentTabs(rest);
    if (agentViewId === id) {
      if (rest.length > 0) {
        const idx = agentTabs.indexOf(id);
        setAgentViewId(rest[Math.min(Math.max(idx - 1, 0), rest.length - 1)]);
      } else {
        setAgentViewId(null);
      }
    }
  };
  const stopManagedTask = async (taskId: string) => {
    if (!current || agentActionBusy) return;
    setAgentActionBusy(taskId);
    setError(null);
    try {
      const result = await rescueApi.stopTask(current.id, taskId);
      const session = await rescueApi.openSession(current.id);
      setTasks(session.tasks ?? []);
      if (!result.stopped) setError("任务已经结束，无需停止");
    } catch (err) {
      setError(err instanceof Error ? err.message : "停止任务失败");
    } finally {
      setAgentActionBusy(null);
    }
  };
  const resumeManagedAgent = async (agentId: string) => {
    const prompt = (agentResumeDrafts[agentId] ?? "").trim();
    if (!current || !prompt || agentActionBusy) return;
    setAgentActionBusy(agentId);
    setError(null);
    try {
      await rescueApi.resumeAgent(current.id, agentId, prompt);
      setAgentResumeDrafts((prev) => ({ ...prev, [agentId]: "" }));
      openAgentView(agentId);
      const session = await rescueApi.openSession(current.id);
      setTasks(session.tasks ?? []);
    } catch (err) {
      setError(err instanceof Error ? err.message : "继续子 Agent 失败");
    } finally {
      setAgentActionBusy(null);
    }
  };

  // 跟滚：内容变化或回合状态变化时，只要用户没往上翻（followRef=true），当帧贴到底部。
  // 用户在读历史结果时 followRef=false，这里什么都不做——运行工具/流式输出都不打扰。
  useLayoutEffect(() => {
    if (!followRef.current) return;
    const el = scrollRef.current;
    if (!el) return;
    el.scrollTop = el.scrollHeight;
    expectedTopRef.current = el.scrollTop;
  }, [chatItems, running]);

  // 回合结束（模型停止输出）：仍停在底部就直接贴底；用户在上面看结果时绝不拽回去，
  // 只在底部浮出「查看完成结果」按钮，点了才回到最新。
  useEffect(() => {
    const was = wasRunningRef.current;
    wasRunningRef.current = running;
    if (!was || running) return;
    const el = scrollRef.current;
    if (!el) return;
    const away = el.scrollHeight - el.scrollTop - el.clientHeight > 8;
    if (away) {
      setDoneNotice(true);
    } else {
      followRef.current = true;
    }
  }, [running]);

  const renderChatItem = (item: ChatItem): ReactNode => {

                if (item.role === "user") {
                  const isExternal = item.origin === "external_headless";
                  const serverEnvelope = isExternal ? splitServerEnvelope(item.text) : null;
                  const promptText = serverEnvelope ? serverEnvelope.prompt : item.text;
                  return (
                    <div key={item.key} className="chat-msg user">
                      {/* 与写作台一致：头部行（名字 + 头像）在气泡上方整行右对齐，
                          气泡与操作行在 body 里靠右，用户消息因此自动贴右，助手消息贴左。 */}
                      <div className="chat-msg-user-head">
                        <span className="chat-msg-name">{isExternal ? "外部无头调用" : "你"}</span>
                        <span className="studio-avatar">{isExternal ? "外" : "你"}</span>
                      </div>
                      <div className="chat-msg-body">
                        {serverEnvelope && (
                          <div className="rw-server-envelope" role="note" aria-label="服务端注入的不可信来源信封">
                            <div className="rw-server-envelope-title">服务端注入 · 外部无头调用 · 不可信来源信封</div>
                            <pre className="rw-server-envelope-body">{serverEnvelope.envelope}</pre>
                          </div>
                        )}
                        <div className="chat-bubble">
                          {item.attachments && item.attachments.length > 0 ? (
                            <div className="rescue-user-attachments">
                              {item.attachments.map((a) => (
                                <button
                                  key={a.id}
                                  type="button"
                                  className="rw-msg-attachment"
                                  title={`${a.name}（点击预览）`}
                                  onClick={() => openAttachmentPreview(a)}
                                >
                                  {a.kind === "image" ? (
                                    <img
                                      src={rescueApi.attachmentUrl(a.id)}
                                      alt={a.name}
                                      className="rw-msg-attachment-thumb"
                                    />
                                  ) : (
                                    <span className="rw-msg-attachment-kind">
                                      {a.kind === "document" ? "DOC"
                                        : a.kind === "audio" ? "AUD"
                                          : a.kind === "video" ? "VID" : "TXT"}
                                    </span>
                                  )}
                                  <span className="rw-msg-attachment-name">{a.name}</span>
                                </button>
                              ))}
                            </div>
                          ) : (
                            item.images && item.images.length > 0 && (
                              <div className="rescue-user-images">
                                {item.images.map((src, i) => (
                                  <img
                                    key={i}
                                    src={src}
                                    alt={`图片 ${i + 1}`}
                                    onClick={() => window.open(src, "_blank", "noopener")}
                                  />
                                ))}
                              </div>
                            )
                          )}
                          {promptText && <UserPromptText text={promptText} />}
                        </div>
                        <div className="chat-msg-actions studio-user-actions">
                          <button
                            type="button"
                            className="chat-msg-action"
                            title="复制"
                            onClick={() => {
                              void tryCopyClipboardText(item.text).then((ok) => {
                                if (ok) toast("success", `已复制你的消息（${item.text.length} 字）`);
                                else toast("info", "剪贴板不可用，请长按消息文本手动复制");
                              });
                            }}
                          >
                            <ContentCopyIcon size={13} /> 复制
                          </button>
                          {item.turnOrdinal !== undefined && (
                            <button
                              type="button"
                              className="chat-msg-action"
                              title="撤回这条消息（及之后内容），把原文放回输入框；运行中会先自动停止"
                              onClick={() => setUndoConfirm({ ordinal: item.turnOrdinal, promptPreview: item.text })}
                            >
                              撤回
                            </button>
                          )}
                        </div>
                      </div>
                    </div>
                  );
                }
                if (item.role === "assistant") {
                  const live = !!item.live && running;
                  return (
                    <div key={item.key} className="chat-msg assistant">
                      <div className="chat-msg-avatar studio-avatar-wrap">
                        <span className="studio-avatar"><BoltIcon size={17} /></span>
                      </div>
                      <div className="chat-msg-body rw-assistant-body">
                        <div className="chat-msg-name">
                          应急 Agent
                          {(item.model || (item.live ? current?.model : undefined)) && (
                            <span className="rw-model-badge" title="产生这条回复的模型">
                              {item.model || current?.model}
                            </span>
                          )}
                        </div>
                        {item.entries.length > 0 ? (
                          <>
                            <AssistantTimeline
                              entries={item.entries}
                              citations={EMPTY_CITATIONS}
                              sources={EMPTY_SOURCES}
                              labelOf={labelOf}
                              live={live}
                              agents={agentCards}
                              onOpenAgent={onOpenAgentByCall}
                              variant="prose"
                              toolExtra={(items) => {
                                const files = items.flatMap((it) => it.name === "present" && !it.pending ? presentedFromToolResult(it.result) : []);
                                if (files.length === 0) return null;
                                return <PresentedArtifactCards files={files} sessionId={current?.id} onPreview={setArtifactPreviewFile} />;
                              }}
                            />
                            <FullAnswerCopyActions
                              entries={item.entries}
                              labelOf={labelOf}
                              busy={turnActionBusy}
                              canFork={!running && item.userTurnOrdinal !== undefined}
                              canUndoTurn={item.userTurnOrdinal !== undefined}
                              onFork={() => item.userTurnOrdinal && setTurnConfirm({ kind: "fork", ordinal: item.userTurnOrdinal })}
                              onUndoTurn={() => item.userTurnOrdinal && setUndoConfirm({ ordinal: item.userTurnOrdinal })}
                              onUndoLast={requestUndoLast}
                            />
                          </>
                        ) : (
                          <div className="chat-bubble chat-thinking">
                            <span className="chat-dot" />
                            <span className="chat-dot" />
                            <span className="chat-dot" />
                          </div>
                        )}
                      </div>
                    </div>
                  );
                }
                return (
                  <div key={item.key} className={`rw-notice-row is-${item.kind}`}>
                    <InfoIcon size={14} />
                    <span>{item.kind === "compaction" ? `上下文已压缩：${item.text}` : item.text}</span>
                  </div>
                );
              
  };

  // Windowed message list: only mount items near the viewport once the conversation
  // exceeds 40 messages; measured heights come from ResizeObserver so content never
  // overlaps and estimated heights only apply to off-screen unmeasured items.
  // Off-screen rendering is skipped natively by CSS `content-visibility: auto`
  // on `.rw-virtual-item` (see rescue.css). Unlike manual spacer + estimated
  // heights, native containment never compresses scrollHeight or clamps
  // scrollTop on mount, so scrolling up never jumps to the first bubble.
  const renderedItems = chatItems;

  const appearance = useRescueAppearance();
  const panelThemeMode = useThemeMode();
  const panelThemeSeed = useThemeSeed();
  const panelWallpaperUrl = useWallpaperUrl();

  useEffect(() => {
    if (appearance.wallpaper) void refreshWallpapers();
  }, [appearance.wallpaper]);

  const rwResolved = useMemo(() => {
    const resolvedDark = document.documentElement.dataset.theme === "dark";
    const isDark = appearance.mode === "panel"
      ? resolvedDark
      : appearance.mode === "dark";
    const meta = presetById(appearance.palette, appearance.customSeed);
    const seed = appearance.palette === "panel"
      ? (getSeed() || panelThemeSeed)
      : meta.seed;
    const baseVars = monetCssVars(seed, isDark);
    return decorateResolvedVars(appearance, isDark, baseVars);
    // panelThemeMode / panelThemeSeed 触发 memo 重算（documentElement.dataset.theme 已同步更新）。
  }, [appearance, panelThemeMode, panelThemeSeed]);

  const rwRootStyle = {
    ...rwResolved.vars,
    ...(appearance.wallpaper && panelWallpaperUrl ? { backgroundImage: `url(${panelWallpaperUrl})` } : {}),
    "--rw-bubble-bg": rwResolved.bubbleBg ?? "",
    "--rw-user-bubble-bg": rwResolved.userBubbleBg ?? "",
    "--rw-wallpaper-scrim": rwResolved.scrimBg ?? "",
    "--rw-think-bg": rwResolved.thinkBg ?? "",
    "--rw-tool-bg": rwResolved.toolBg ?? "",
    // 100 对应当前 90% 填充；最低 40 对应 36% 填充（即 0.9 * ratio）。
    "--rw-card-fill-alpha": String(((appearance.chatBgOpacity ?? 100) / 100) * 0.9),
    "--rw-card-blur": `${appearance.wallpaperBlur ?? 0}px`,
  } as CSSProperties;

  const rwRootClass = [
    "rw-root rescue-shell studio-shell rescue-theme",
    appearance.frost ? "rw-frost-on" : "",
    appearance.wallpaper ? "rw-wallpaper-on" : "",
  ].filter(Boolean).join(" ");

  return (
    <div
      className={rwRootClass}
      style={rwRootStyle}
      data-rw-theme={rwResolved.isDark ? "dark" : "light"}
      data-rw-palette={appearance.palette}
    >
      {sidebarOpen && <div className="studio-scrim" onClick={() => setSidebarOpen(false)} />}
      <div className={`studio-left rescue-left${sidebarOpen ? " is-open" : ""}`}>
        <div className="studio-brand">
          <span className="rescue-brand-mark"><RescueSparkIcon size={16} /></span>
          <span className="studio-brand-text">应急 Agent</span>
          <span className={`rw-dot ${status?.running ? "on" : ""}`} title={status?.running ? "运行中" : "已停止"} />
          <button
            className="rw-icon-btn"
            title="返回面板"
            onClick={() => { window.location.href = withBase("/instances?view=brands&brand=rescue"); }}
          >
            <ArrowBackIcon size={16} />
          </button>
        </div>
        <div className="studio-left-body">
          <aside className="studio-secondary rescue-secondary">
            <div className="studio-secondary-head">
              <span className="studio-secondary-title">会话</span>
            </div>
            <div className="studio-secondary-body">
              <div className="studio-secondary-panel studio-session-panel">
                <div className="studio-secondary-section">
                  <button
                    className="chat-new-btn ripple-host"
                    disabled={!status?.running}
                    onClick={() => void createNewSession()}
                  >
                    <AddIcon size={16} /> 新建会话
                  </button>
                  <label className="chat-search">
                    <input
                      type="search"
                      autoComplete="off"
                      name="session-search"
                      data-1p-ignore="true"
                      data-lpignore="true"
                      placeholder="搜索会话"
                      value={search}
                      onChange={(e) => setSearch(e.target.value)}
                    />
                  </label>
                  <div className="rescue-workspace-row">
                    <span className="studio-secondary-label">项目 / 工作区</span>
                    <div className="rescue-workspace-controls">
                      <select
                        className="input"
                        value={activeWorkspace}
                        title="当前工作区"
                        onChange={(e) => {
                          const next = e.target.value;
                          setActiveWorkspace(next);
                          if (current) {
                            void rescueApi.setWorkspace(current.id, next)
                              .then((sess) => setCurrent((c) => (c ? { ...c, workspace: sess.workspace } : c)))
                              .catch((err) => setError(err instanceof Error ? err.message : "切换工作区失败"));
                          }
                        }}
                      >
                        {Array.from(new Set([
                          ...(workspaces.length ? workspaces : []),
                          activeWorkspace,
                        ].filter(Boolean))).map((w) => (
                          <option key={w} value={w}>{w}</option>
                        ))}
                      </select>
                      <button
                        className="rw-icon-btn"
                        title="添加工作区"
                        onClick={() => { setWorkspaceInput(""); setWorkspaceModal(true); }}
                      >＋</button>
                    </div>
                  </div>
                </div>
                
                  <div className="rw-archive-bar">
                    <button
                      type="button"
                      className={`rw-archive-toggle${showArchived ? " active" : ""}`}
                      onClick={() => setShowArchived((v) => !v)}
                    >
                      {showArchived ? "收起已归档" : "显示已归档"} ({archivedCount})
                    </button>
                  </div>
                  <div className="chat-session-list scroll" onScroll={() => setSessionMenuId(null)}>
                    {filteredSessions.length === 0 ? (
                      <div className="chat-session-empty">
                        {sessions.length === 0 ? "暂无会话" : "没有匹配的会话（已归档会话可点上方按钮查看）"}
                      </div>
                    ) : filteredSessions.map((s) => (
                      <div
                        key={s.id}
                        className={`chat-session-item${current?.id === s.id ? " selected" : ""}${s.archived ? " rw-session-archived" : ""}`}
                        role="button"
                        tabIndex={0}
                        onClick={() => { setSessionMenuId(null); void openSession(s.id); }}
                        onKeyDown={(e) => {
                          if (e.key === "Enter" || e.key === " ") {
                            e.preventDefault();
                            void openSession(s.id);
                          }
                        }}
                      >
                        <div className="chat-session-main">
                          <div className="chat-session-title">
                            {s.pinned ? "📌 " : s.archived ? "📦 " : ""}{s.title || "新会话"}
                          </div>
                          <div className="chat-session-preview">{s.model || "—"}</div>
                        </div>
                        {current?.id === s.id && current.running && <span className="rw-dot on small" />}
                        <button
                          type="button"
                          className={`rw-session-pin-btn${s.pinned ? " is-pinned" : ""}`}
                          title={s.pinned ? "取消置顶" : "置顶会话"}
                          aria-label={s.pinned ? "取消置顶" : "置顶会话"}
                          onClick={(e) => { e.stopPropagation(); handleTogglePin(s); }}
                        >
                          {s.pinned ? "📌" : "⇧"}
                        </button>
                        {!s.archived && (
                          <button
                            type="button"
                            className="rw-session-pin-btn rw-session-archive-btn"
                            title="归档会话（收起到已归档列表，不删除内容）"
                            aria-label="归档会话"
                            onClick={(e) => { e.stopPropagation(); handleToggleArchive(s); }}
                          >
                            收
                          </button>
                        )}
                        <button
                          type="button"
                          className="rw-session-more-btn"
                          title="会话操作：重命名 / 分叉 / 置顶 / 归档 / 导出 / 删除"
                          aria-label="会话操作"
                          onClick={(e) => {
                            e.stopPropagation();
                            const rect = e.currentTarget.getBoundingClientRect();
                            // 挂在 document.body 下的 fixed 弹层：不再被 .chat-session-list 的 overflow 滚动区裁掉下半截菜单。
                            const estHeight = 266;
                            const spaceBelow = window.innerHeight - rect.bottom - 8;
                            const top = spaceBelow >= estHeight || spaceBelow >= (rect.top - estHeight)
                              ? Math.min(rect.bottom + 4, window.innerHeight - estHeight - 8)
                              : Math.max(8, rect.top - estHeight - 4);
                            setSessionMenuPos({ top: Math.max(8, top), right: Math.max(8, window.innerWidth - rect.right) });
                            setSessionMenuId((id) => (id === s.id ? null : s.id));
                          }}
                        >
                          ⋯
                        </button>
                        {sessionMenuId === s.id && sessionMenuPos && createPortal(
                          <div className="rw-root">
                            <div
                              className="rw-session-menu-backdrop"
                              style={{ position: "fixed", inset: 0, zIndex: 1100, background: "transparent" }}
                              onClick={() => setSessionMenuId(null)}
                              onContextMenu={(e) => { e.preventDefault(); setSessionMenuId(null); }}
                            />
                            <div
                              className="rw-menu rw-session-row-menu"
                              style={{
                                position: "fixed",
                                top: sessionMenuPos.top,
                                right: sessionMenuPos.right,
                                left: "auto",
                                bottom: "auto",
                                zIndex: 1101,
                                minWidth: 148,
                                maxHeight: "calc(100vh - 16px)",
                                overflowY: "auto",
                              }}
                            >
                              <button type="button" onClick={() => openRenameModal(s.id, s.title)}>重命名</button>
                              <button type="button" onClick={() => { setSessionMenuId(null); handleForkSession(s.id); }}>分叉</button>
                              <button type="button" onClick={() => { setSessionMenuId(null); handleTogglePin(s); }}>
                                {s.pinned ? "取消置顶" : "置顶"}
                              </button>
                              <button type="button" onClick={() => { setSessionMenuId(null); handleToggleArchive(s); }}>
                                {s.archived ? "取消归档" : "归档"}
                              </button>
                              <button type="button" onClick={() => { setSessionMenuId(null); handleExportSessionById(s.id, s.title); }}>导出 Markdown</button>
                              <button type="button" onClick={() => { setSessionMenuId(null); handleCopySessionId(s.id); }}>复制会话 ID</button>
                              <button type="button" className="danger" onClick={() => {
                                setDeleteTarget({ id: s.id, title: s.title });
                                setDeleteOpen(true);
                                setSessionMenuId(null);
                              }}>删除会话</button>
                            </div>
                          </div>,
                          document.body,
                        )}
                      </div>
                    ))}
                  </div>
                <div className="studio-secondary-foot rescue-side-foot">
                  <button
                    className={`rw-auth-card ${status?.running ? "on" : ""}`}
                    title="点击管理授权（开发者密码＝全部权限，agent 密码/授权票＝部分面板 API 权限）"
                    onClick={() => openAuthModal()}
                  >
                    <span className={`rw-dot ${status?.running ? "on" : ""}`} />
                    <span className="rw-auth-card-text">
                      <b>{status?.running ? "运行中" : "已停止"}</b>
                      <span>{authBadge}</span>
                    </span>
                    <span className="rw-auth-card-arrow">›</span>
                  </button>
                  <button className={`chat-foot-btn ripple-host ssh-foot-btn${sshNotice?.kind === "failed" ? " has-error" : sshCards.some((c) => c.connected) ? " has-online" : ""}`} onClick={() => openSettings("ssh")} title={sshNotice ? sshNotice.text : "管理 SSH 连接、私钥与主机卡片"}>
                    <span className={`ssh-foot-dot ${sshNotice?.kind === "failed" ? "err" : sshCards.some((c) => c.connected && c.state === "ready") ? "on" : ""}`} />
                    SSH{sshCards.some((c) => c.connected && c.state === "ready") ? ` · ${sshCards.filter((c) => c.connected && c.state === "ready").length}` : ""}
                    {sshNotice?.kind === "connecting" ? " 连接中…" : sshNotice?.kind === "failed" ? " 有连接失败" : ""}
                  </button>
                  <button className="chat-foot-btn ripple-host" onClick={() => openSettings("appearance")}>
                    外观
                  </button>
                  <button className="chat-foot-btn ripple-host" onClick={() => openSettings("settings")}>
                    <SettingsIcon size={15} /> 设置与授权
                  </button>
                  <button
                    className="chat-foot-btn ripple-host"
                    onClick={() => setTerminalTarget({ kind: "rescue", id: "rescue", name: "应急 Agent" })}
                  >
                    <TerminalIcon size={15} /> 终端
                  </button>
                </div>
              </div>
            </div>
          </aside>
        </div>
      </div>

      <div className="studio-main">
        <div className="rw-split">
        <div className="rw-chat-col">
        <header className="studio-topbar">
          <button
            className="studio-menu-btn icon-btn"
            aria-label="打开导航"
            onClick={() => setSidebarOpen(true)}
          >
            <MenuIcon size={20} />
          </button>
          <div className="rescue-breadcrumb">
            <span className="rescue-crumb-ws">{current?.workspace ?? status?.workspace ?? "/data"}</span>
            <span className="rescue-crumb-sep">/</span>
            <span className="studio-topbar-title rescue-crumb-title">{current?.title ?? "新会话"}</span>
          </div>
          <span className="studio-topbar-spacer" />
          <button
            className={`rw-tag${planMode ? " plan" : ""}`}
            title={planMode ? "Plan 模式开启中，点击关闭" : "开启 Plan 模式（只读规划）"}
            disabled={!status?.running}
            onClick={() => {
              if (!current) return;
              const next = !planMode;
              void rescueApi.setPlanMode(current.id, next).then(() => {
                setPlanMode(next);
                setCurrent((c) => (c ? { ...c, planMode: next } : c));
              }).catch((err) => setError(err instanceof Error ? err.message : "切换 Plan 模式失败"));
            }}
          >
            {planMode ? "Plan 模式" : "Plan"}
          </button>
          <button
            className={`rw-tag${current?.subagentModel ? " plan" : ""}`}
            title="子 Agent 模型策略"
            disabled={!current}
            onClick={() => setSubModelDialogOpen(true)}
          >
            {(() => {
              const n = current?.subagentModelPool?.length ?? 0;
              return current?.subagentModelMode === "preferred" && n > 1
                ? `子模型·${n}选`
                : `子模型${current?.subagentModel ? `·${current.subagentModel}` : ""}`;
            })()}
          </button>
          <button className="rw-icon-btn" title="诊断 / 检查点" onClick={() => void openDiag()}>
            <InfoIcon size={17} />
          </button>
          <button
            className={`rw-icon-btn${menuOpen ? " active" : ""}`}
            title="会话操作"
            aria-label="会话操作"
            aria-expanded={menuOpen}
            onClick={(e) => {
              if (menuOpen) {
                setMenuOpen(false);
                return;
              }
              const rect = e.currentTarget.getBoundingClientRect();
              setMenuAnchor({
                top: rect.bottom + 4,
                right: Math.max(8, window.innerWidth - rect.right),
              });
              setSessionMenuId(null);
              setMenuOpen(true);
            }}
          >
            <MoreVertIcon size={17} />
          </button>
          <button
            className={`rw-icon-btn${rightOpen ? " active" : ""}`}
            title="文件 / 改动 / 任务 / 子 Agent"
            onClick={() => {
              if (rightOpen) {
                setRightOpen(false);
              } else {
                // 有打开的子 Agent 标签就回到子 Agent 视图，否则回到上次的工具标签。
                if (agentViewId && agentTabs.includes(agentViewId)) setRightTab("agents");
                setRightOpen(true);
              }
            }}
          >
            <DockToRightIcon size={17} />
          </button>
        </header>
        {menuOpen && current && menuAnchor && createPortal(
          <div className="rw-root">
            <div
              className="rw-session-menu-backdrop"
              style={{ position: "fixed", inset: 0, zIndex: 1100, background: "transparent" }}
              onClick={() => setMenuOpen(false)}
              onContextMenu={(e) => { e.preventDefault(); setMenuOpen(false); }}
            />
            <div
              className="rw-menu rw-topbar-menu"
              style={{
                position: "fixed",
                top: menuAnchor.top,
                right: menuAnchor.right,
                left: "auto",
                bottom: "auto",
                zIndex: 1101,
                minWidth: 168,
              }}
            >
              <button type="button" onClick={() => openRenameModal(current.id, current.title)}>
                重命名
              </button>
              <button type="button" onClick={() => { requestUndoLast(); setMenuOpen(false); }}>
                撤回上一条并编辑
              </button>
              <button type="button" onClick={() => handleTogglePin({ id: current.id, pinned: !!sessions.find((it) => it.id === current.id)?.pinned })}>
                {sessions.find((it) => it.id === current.id)?.pinned ? "取消置顶" : "置顶会话"}
              </button>
              <button type="button" onClick={() => handleCopySessionId(current.id)}>
                复制会话 ID
              </button>
              <button type="button" onClick={() => handleForkSession(current.id)}>
                分叉
              </button>
              <button type="button" onClick={() => handleExportSessionById(current.id, current.title)}>
                导出 Markdown
              </button>
              <button type="button" onClick={() => handleCompactSession(current.id)}>
                压缩上下文
              </button>
              <button type="button" onClick={() => handleToggleArchive({
                id: current.id,
                archived: !!sessions.find((it) => it.id === current.id)?.archived,
              })}>
                {sessions.find((it) => it.id === current.id)?.archived ? "取消归档" : "归档"}
              </button>
              <button type="button" className="danger" onClick={() => {
                setDeleteTarget({ id: current.id, title: current.title });
                setDeleteOpen(true);
                setMenuOpen(false);
              }}>
                删除
              </button>
            </div>
          </div>,
          document.body,
        )}
        {sshNotice && (
          <div className={`ssh-notice-banner-row ${sshNotice.kind}`} role="status">
            <span className="ssh-notice-dot" />
            <span className="ssh-notice-text">{sshNotice.text}</span>
            {sshNotice.kind === "failed" && (
              <button type="button" className="btn btn-text" style={{ height: 24, fontSize: 12, marginLeft: "auto" }} onClick={() => openSettings("ssh")}>去检查</button>
            )}
            <button type="button" className="btn btn-text" style={{ height: 24, fontSize: 12 }} onClick={() => setSshNotice(null)}>×</button>
          </div>
        )}

        <main className="studio-body rescue-body">
          <div className="studio-create">
            {appearance.wallpaper ? (
              <div className="rw-wallpaper-layer" aria-hidden="true">
                <div className="rw-wallpaper-image" style={{ backgroundImage: `url(${panelWallpaperUrl})` }} />
                <div className="rw-wallpaper-scrim" />
              </div>
            ) : null}
            <div className="rescue-scroll-wrap">
            <div
              className="rescue-chat-scroll chat-scroll"
              ref={scrollRef}
              onWheel={(e) => {
                // 一有上翻意图立刻放开跟滚，不留余量——否则会被先拽回底部一段才挣脱。
                if (e.deltaY < 0) followRef.current = false;
              }}
              onTouchMove={() => {
                // 手指一动就交出跟滚，避免跟滚和惯性滚动抢位置；拖回底部时 onScroll 重新接手。
                followRef.current = false;
              }}
              onScroll={(e) => {
                const el = e.currentTarget;
                // 这个位置是我们自己写进去的 → 不是用户在滚，保持现状。
                if (Math.abs(el.scrollTop - expectedTopRef.current) <= 2) return;
                const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 4;
                followRef.current = atBottom;
                if (atBottom) setDoneNotice(false);
              }}
            >
              {!status?.running && (
                <div className="rescue-empty">
                  <div className="rescue-empty-logo"><BoltIcon size={22} /></div>
                  <div className="rescue-empty-title">应急 Agent 当前已停止</div>
                  <div className="rescue-empty-sub">在面板「实例 → 品牌实例 → 应急 Agent」点击启动后即可使用。</div>
                </div>
              )}
              {status?.running && chatItems.length === 0 && (
                <div className="rescue-empty">
                  <div className="rescue-empty-logo"><BoltIcon size={22} /></div>
                  <div className="rescue-empty-sub">还没有消息 —— 在下方输入开始对话</div>
                </div>
              )}
              <div className="rescue-chat-inner" ref={innerRef}>
                {archiveCount > 0 && current && (
                  <button
                    type="button"
                    className="btn btn-text rw-view-archive-banner"
                    style={{ alignSelf: "center", fontSize: 12, border: "1px dashed var(--monet-outline-variant)", borderRadius: 999, padding: "4px 14px", marginBottom: 4 }}
                    title="查看历次上下文压缩时被归档的早期消息原文"
                    onClick={() => setArchiveOpen(true)}
                  >
                    查看归档上下文（{archiveCount} 条早期消息）
                  </button>
                )}
                {renderedItems.map((item) => (
                  <div key={item.key} className="rw-virtual-item">
                    {renderChatItem(item)}
                  </div>
                ))}
                {running && (
                  <div className="studio-timeline-live rescue-working">
                    <span className="studio-timeline-spinner" aria-hidden="true" />
                    <span>{stopping ? "正在停止…" : "正在处理…"}</span>
                  </div>
                )}
              </div>
            </div>
            {doneNotice && (
              <button
                type="button"
                className="rw-jump-bottom"
                title="本回合已完成，点击回到最新结果"
                onClick={jumpToBottom}
              >
                ↓ 查看完成结果
              </button>
            )}
            </div>

            {stagedQueue.length > 0 && (
              <div className="rw-staged-box" aria-label="待发送预备队列">
                <div className="rw-staged-head">
                  <span>预备队列（{stagedQueue.length} 条等待处理）</span>
                  {stagedQueue.some((it) => it.kind === "queue") && (
                    <button
                      type="button"
                      className="btn btn-raised btn-sm rw-staged-inject-all"
                      disabled={!current?.running}
                      title="把预备队列里的全部排队消息一次性注入当前回合，模型在下一个工具步边界一起读取"
                      onClick={() => {
                        if (!current) return;
                        void rescueApi.injectQueued(current.id).then((res) => {
                          if (res?.stagedQueue) setStagedQueue(res.stagedQueue);
                          if (res?.injected) toast("success", `已将 ${res.injected} 条排队消息注入当前回合`);
                        }).catch((e) => toast("error", "注入失败：" + (e instanceof Error ? e.message : "")));
                      }}
                    >
                      ⚡ 全部立即注入
                    </button>
                  )}
                  <span className="rw-staged-hint">被模型读取后自动转入正式对话，未读前可撤回或立即注入</span>
                </div>
                {stagedQueue.map((it) => (
                  <div key={it.id} className="rw-staged-item">
                    <span className="rw-staged-badge">{it.kind === "steer" ? "回合注入" : "排队下轮"}</span>
                    <span className="rw-staged-text" title={it.text}>{it.text}</span>
                    <span className="rw-staged-status">待读取</span>
                    {it.kind === "queue" && (
                      <button
                        type="button"
                        className="btn btn-text rw-staged-inject-one"
                        disabled={!current?.running}
                        title="不等当前回合结束，立即把这条消息插入当前回合"
                        onClick={() => {
                          if (!current) return;
                          void rescueApi.injectQueued(current.id, [it.id]).then((res) => {
                            if (res?.stagedQueue) setStagedQueue(res.stagedQueue);
                          }).catch((e) => toast("error", "注入失败：" + (e instanceof Error ? e.message : "")));
                        }}
                      >
                        立即注入
                      </button>
                    )}
                    <button
                      type="button"
                      className="btn btn-text rw-staged-cancel"
                      onClick={() => {
                        if (it.id.startsWith("stg-local-") || !current) {
                          setStagedQueue((prev) => prev.filter((x) => x.id !== it.id));
                        } else {
                          void rescueApi.cancelStaged(current.id, it.id).then((res) => {
                            if (res?.stagedQueue) setStagedQueue(res.stagedQueue);
                          }).catch(() => {});
                        }
                      }}
                    >撤回</button>
                  </div>
                ))}
              </div>
            )}

            <div className="rescue-dock">
              {tasks.some((t) => t.status === "running") && (
                <div className="rw-task-chip">
                  <span className="rw-task-chip-icon">▣</span>
                  后台 Bash
                  <span className="rw-task-chip-count">
                    当前进度 {tasks.filter((t) => t.status === "done").length}/{tasks.length}
                  </span>
                </div>
              )}
              {todos.length > 0 && (
                <div className="rw-todo-dock">
                  <button className="rw-todo-head" onClick={() => setTodoOpen((v) => !v)}>
                    待办清单
                    <span className="rw-todo-count">
                      {todos.filter((t) => t.status === "done").length}/{todos.length}
                    </span>
                    <span className="rw-tool-caret">{todoOpen ? "▾" : "▸"}</span>
                  </button>
                  {todoOpen && todos.map((t, i) => (
                    <div key={i} className={`rw-todo-item ${t.status}`}>
                      <span className="rw-todo-mark">
                        {t.status === "done" ? "✓" : t.status === "in_progress" ? "◐" : "○"}
                      </span>
                      {t.title}
                    </div>
                  ))}
                </div>
              )}
              {question && (
                <QuestionWizard
                  questionId={question.id ?? "q"}
                  questions={question.questions ?? []}
                  busy={questionBusy}
                  onSubmit={(payload) => void submitQuestion(payload)}
                  onDismiss={() => void submitQuestion([])}
                />
              )}
              {planRequest && (
                <div className="rw-dock-card plan">
                  <div className="rw-dock-title">计划审批</div>
                  <pre className="rw-plan-preview">{planRequest.plan ?? ""}</pre>
                  {(planRequest.options ?? []).length > 0 && (
                    <div className="rw-plan-options">
                      {(planRequest.options ?? []).map((o) => (
                        <span key={o.label} className="rw-tag">{o.label}：{o.description}</span>
                      ))}
                    </div>
                  )}
                  <input
                    className="input"
                    placeholder="修改意见（可选）"
                    value={planFeedback}
                    onChange={(e) => setPlanFeedback(e.target.value)}
                  />
                  <div className="rw-dock-actions">
                    <button className="btn btn-raised" onClick={() => void submitPlan(true)}>1 批准执行</button>
                    <button className="btn btn-outline" onClick={() => void submitPlan(false)}>3 拒绝</button>
                  </div>
                </div>
              )}
            </div>

            {approvalRequest && (
              <div className="studio-approval-dock" aria-live="polite">
                {approvalQueue.length > 1 && (
                  <div className="rw-approval-queue">
                    还有 {approvalQueue.length - 1} 项待审批（{approvalQueue.slice(1, 3).map((a) => labelOf(a.tool ?? "tool")).join("、")}
                    {approvalQueue.length > 3 ? "…" : ""}）
                  </div>
                )}
                <ToolApprovalDock
                  request={approvalRequest}
                  labelOf={labelOf}
                  onResolve={resolveApprovalDock}
                />
              </div>
            )}

            <div className="chat-composer-wrap chat-composer-wrap--conversation rescue-chat-composer-wrap">
            <div
              className={`chat-composer rescue-chat-composer${dragOver ? " is-dragging" : ""}`}
              onDragOver={(e) => { e.preventDefault(); setDragOver(true); }}
              onDragLeave={() => setDragOver(false)}
              onDrop={(e) => {
                e.preventDefault();
                setDragOver(false);
                void addFiles(e.dataTransfer.files);
              }}
            >
              {dragOver && <div className="chat-drop-hint">松开上传附件</div>}
              <RescueComposer
                ref={composerRef}
                hasQueuedStaged={stagedQueue.some((it) => it.kind === "queue")}
                disabled={!status?.running}
                running={!!current?.running}
                sending={sending}
                stopping={stopping}
                sessionId={current?.id ?? null}
                hasAttachments={attachments.length > 0}
                placeholder={status?.running ? "输入 @ 引用文件，以 / 开头使用命令或技能" : "应急 Agent 未启动"}
                onSubmit={(text, delivery) => void send(delivery, text)}
                onRunCommand={(cmd) => {
                  return runCommand(cmd)
                    .then((handled) => handled === "keep" ? "keep" : undefined)
                    .catch((err) => {
                      setError(err instanceof Error ? err.message : String(err));
                      return "keep";
                    });
                }}
                onRequestUndo={(all) => {
                  if (all) setUndoPickerOpen(true);
                  else requestUndoLast();
                }}
                onFilesSelected={(files) => void addFiles(files)}
                onUploadLongText={(text) => void uploadLongText(text)}
                onStop={requestStop}
                topSlot={attachments.length > 0 ? (
                  <AttachmentChips
                    attachments={attachments}
                    resolveUrl={(id) => rescueApi.attachmentUrl(id)}
                    onRemove={removeAttachment}
                    onPreview={openAttachmentPreview}
                  />
                ) : undefined}
                leftTools={<>
                  <div className="studio-composer-tools">
                    <button
                      type="button"
                      className="studio-tool-btn studio-attach-btn"
                      title="添加图片 / PDF / Office / 文本"
                      aria-label="添加附件"
                      disabled={!status?.running || uploading}
                      onClick={() => document.getElementById("rescue-composer-file-input")?.click()}
                    >
                      <span aria-hidden="true">＋</span>
                      <span className="rescue-attach-label">{uploading ? "上传中…" : "附件"}</span>
                    </button>
                  </div>
                  <div className="rw-mode-wrap">
                    <button
                      className="rw-mode-btn"
                      disabled={!status?.running}
                      title="审批权限模式"
                      onClick={() => setModeMenuOpen((v) => !v)}
                    >
                      <span className="rw-mode-shield">◈</span>
                      {MODES.find((m) => m.id === effectiveMode)?.label ?? "始终询问"}
                      <span className="rw-caret">⌄</span>
                    </button>
                    {modeMenuOpen && (
                      <div className="rw-mode-menu">
                        {MODES.map((m) => (
                          <button
                            key={m.id}
                            className={m.id === effectiveMode ? "selected" : ""}
                            onClick={() => void selectMode(m.id)}
                          >
                            <span className="rw-mode-item-label">
                              {m.id === effectiveMode ? "✓ " : ""}{m.label}
                            </span>
                            <span className="rw-mode-item-desc">{m.desc}</span>
                          </button>
                        ))}
                        <div className="rw-mode-hint">Shift+Tab 快速切换权限模式</div>
                      </div>
                    )}
                  </div>
                  {reasoningMode && reasoningMode.kind !== "none" && (
                    <div className="studio-field rescue-thinking-field">
                      <ThinkingPicker
                        level={effectiveReasoning}
                        mode={reasoningMode}
                        disabled={!status?.running}
                        onPick={(level) => void selectReasoning(level)}
                      />
                    </div>
                  )}
                  <span className="studio-composer-spacer" />
                  <ContextMeter
                    used={contextUsedOf(current, chatItems)}
                    max={contextWindowOf(current, activeCaps)}
                    maxSource={current?.contextSource || activeCaps?.source || null}
                    estimated={current?.contextEstimated ?? current?.contextTokens == null}
                    context={current?.contextBreakdown ?? null}
                    lastOutput={current?.lastOutputTokens ?? null}
                    sessionInput={current?.sessionInputTokens ?? 0}
                    sessionOutput={current?.sessionOutputTokens ?? 0}
                    disabled={!current}
                    popupClassName="rescue-theme"
                    hint="当前占用是模型这一轮实际看到的 tokens（含缓存前缀；上一次服务商用量 + 之后新增内容的估算）；构成按字符估算（约 3 字符/token，图片按 1K/张），接近窗口上限前自动压缩。"
                  />
                </>}
                modelTools={
                  <div className="studio-field rescue-model-field">
                    <span>模型</span>
                    <ModelPicker
                      groups={modelGroups}
                      account={activeConnectionId}
                      model={activeModel}
                      disabled={!status?.running || !!current?.running}
                      onPick={(connectionId, model) => void pickModel(connectionId, model)}
                      onManage={() => openSettings("models")}
                      onAdd={() => openSettings("models")}
                    />
                  </div>
                }
              />
              {error && (
                <div className="rw-error">
                  <span>{error}</span>
                  {error.includes("developer_elevation_required") && (
                    <button
                      className="btn btn-outline"
                      onClick={() => openAuthModal()}
                    >
                      授权
                    </button>
                  )}
                  <button className="rw-icon-btn" onClick={() => setError(null)}>
                    <CloseIcon size={14} />
                  </button>
                </div>
              )}
            </div>
            {sshNotice && sshNotice.kind === "connecting" && (
              <div className="ssh-status-bar connecting" onClick={() => { openSettings("ssh"); }}>
                <span className="ssh-plain-dot" /> {sshNotice.text}
              </div>
            )}
            {sshCards.some((c) => c.connected && c.state === "ready") && (
              <div className="ssh-status-bar" onClick={() => { openSettings("ssh"); }} title="打开 设置 → SSH 连接 管理连接">
                {sshCards.filter((c) => c.connected && c.state === "ready").map((c, i) => (
                  <span key={c.id} className="ssh-status-bar-item">
                    {i > 0 ? " · " : ""}
                    <span className="ssh-plain-dot on" /> {c.username}@{c.host}
                    {c.currentCommand ? `（执行中）` : ""}
                  </span>
                ))}
                <span className="ssh-status-bar-link">SSH 管理 →</span>
              </div>
            )}
            </div>
          </div>
        </main>
        </div>

        {rightOpen && (
          <aside className="rw-agent-pane" aria-label="工作区与子 Agent 面板">
            <div className="rw-agent-pane-tabs" role="tablist">
              <button className={rightTab === "files" ? "active" : ""} onClick={() => setRightTab("files")}>文件</button>
              <button className={rightTab === "deliverables" ? "active" : ""} onClick={() => setRightTab("deliverables")}>
                交付 {deliverables.length > 0 && <span className="rw-badge">{deliverables.length}</span>}
              </button>
              <button className={rightTab === "changes" ? "active" : ""} onClick={() => setRightTab("changes")}>
                改动 {changedFiles.length > 0 && <span className="rw-badge">{changedFiles.length}</span>}
              </button>
              <button className={rightTab === "tasks" ? "active" : ""} onClick={() => setRightTab("tasks")}>
                任务 {tasks.length > 0 && <span className="rw-badge">{tasks.length}</span>}
              </button>
              <button className={rightTab === "agents" && !agentView ? "active" : ""} onClick={() => { setAgentViewId(null); setRightTab("agents"); }}>
                子 Agent {Object.keys(agents).length > 0 && <span className="rw-badge">{Object.keys(agents).length}</span>}
              </button>
              <button className={rightTab === "transcode" ? "active" : ""} onClick={() => setRightTab("transcode")} title="转码队列">
                转码 {runningTranscodeCount(transcodeQueueController.queue) > 0 && (
                  <span className="rw-badge">{runningTranscodeCount(transcodeQueueController.queue)}</span>
                )}
              </button>
              {previewAttachment && (
                <button className={rightTab === "preview" ? "active" : ""} onClick={() => setRightTab("preview")}>
                  预览
                </button>
              )}
              {agentTabs.filter((id) => agents[id]).map((id) => {
                const a = agents[id];
                const active = rightTab === "agents" && agentViewId === id;
                return (
                  <button
                    key={id}
                    type="button"
                    role="tab"
                    aria-selected={active}
                    className={`rw-agent-pane-tab${active ? " active" : ""}${a.status === "running" ? " running" : ""}`}
                    onClick={() => { setRightTab("agents"); setAgentViewId(id); }}
                    title={`${a.description || a.id} · ${a.type}`}
                  >
                    {a.status === "running"
                      ? <span className="studio-timeline-spinner" aria-hidden="true" />
                      : <span className="rw-agent-pane-tab-dot" aria-hidden="true" />}
                    <span className="rw-agent-pane-tab-name">{a.description || a.id}</span>
                    <span
                      className="rw-agent-pane-tab-close"
                      role="button"
                      aria-label="关闭标签"
                      onClick={(e) => {
                        e.stopPropagation();
                        closeAgentView(id);
                      }}
                    >×</span>
                  </button>
                );
              })}
              <span className="rw-agent-pane-tabs-spacer" />
              <button
                type="button"
                className="rw-icon-btn rw-agent-pane-close"
                title="关闭侧边栏"
                aria-label="关闭侧边栏"
                onClick={() => setRightOpen(false)}
              >
                <CloseIcon size={15} />
              </button>
            </div>
            {rightTab === "agents" && agentView ? (
            <div className="rw-agent-pane-body">
              <div className="rw-agent-meta">
                <span className={`rw-tag ${agentView.status === "running" ? "on" : ""}`}>
                  {agentStatusLabel(agentView.status)}
                </span>
                <span className="rw-tag">{agentView.runInBackground ? "后台" : "前台"}</span>
                {(agentView.runCount ?? 1) > 1 && <span>第 {agentView.runCount} 轮</span>}
                <span className="rw-mono">{agentView.type}</span>
                {agentView.model && (
                  <span className="rw-agent-model" title={agentView.model}>
                    {modelDisplayName(agentView.model)}
                    {agentView.reasoningLevel ? ` · 思考 ${thinkingLabel(agentView.reasoningLevel)}` : ""}
                  </span>
                )}
                {agentView.endedAt && agentView.startedAt && (
                  <span className="rw-agent-duration">{Math.max(0, Math.round((agentView.endedAt - agentView.startedAt) / 1000))} 秒</span>
                )}
                <span className="rw-mono rw-agent-id">{agentView.id}</span>
                {agentView.taskId && <span className="rw-mono rw-agent-id">本轮 {agentView.taskId}</span>}
              </div>
              {agentView.status === "running" && agentView.taskId && (
                <div className="rw-agent-actions">
                  <button
                    type="button"
                    className="btn btn-outline"
                    disabled={agentActionBusy === agentView.taskId}
                    onClick={() => void stopManagedTask(agentView.taskId!)}
                  >
                    {agentActionBusy === agentView.taskId ? "正在停止…" : "停止此子 Agent"}
                  </button>
                  <span>只停止这个子 Agent，不取消主会话或其它任务。</span>
                </div>
              )}
              {agentView.stopReason && (
                <div className="rw-agent-stop-reason">停止原因：{agentView.stopReason}</div>
              )}
              {agentView.error && (
                <div className="rw-agent-stop-reason">错误：{agentView.error}</div>
              )}
              {agentView.prompt && (
                <details className="rw-agent-prompt">
                  <summary>本轮任务提示词（{agentView.prompt.length} 字）</summary>
                  <pre className="rw-pre">{agentView.prompt}</pre>
                </details>
              )}
              {(agentView.runs?.length ?? 0) > 1 && (
                <details className="rw-agent-runs">
                  <summary>运行记录（{agentView.runs!.length} 轮）</summary>
                  <div className="rw-agent-run-list">
                    {agentView.runs!.map((run, index) => (
                      <details key={run.taskId} className="rw-agent-run">
                        <summary>
                          第 {index + 1} 轮 · {agentStatusLabel(run.status)} · {run.taskId}
                        </summary>
                        <pre className="rw-pre">{run.prompt}</pre>
                        {run.result && <pre className="rw-agent-result">{run.result}</pre>}
                      </details>
                    ))}
                  </div>
                </details>
              )}
              {agentView.entries.length > 0 ? (
                <>
                  <AssistantTimeline
                    entries={agentView.entries}
                    citations={EMPTY_CITATIONS}
                    sources={EMPTY_SOURCES}
                    labelOf={labelOf}
                    live={agentView.status === "running"}
                    variant="prose"
                  />
                  <FullAnswerCopyActions entries={agentView.entries} labelOf={labelOf} />
                </>
              ) : (
                <div className="rw-empty-small">
                  {agentView.status === "running" ? "等待模型开始输出…" : "这次子 Agent 没有可展示的过程记录（旧版本会话只保存了结果）。"}
                </div>
              )}
              {agentView.result && (
                <div className="rw-agent-final">
                  <div className="rw-right-section-title">
                    {agentView.status === "done" ? "最终汇报" : "部分输出"}
                  </div>
                  <pre className="rw-agent-result">{agentView.result}</pre>
                </div>
              )}
              {agentView.status !== "running" && (
                <div className="rw-agent-resume">
                  <label htmlFor={`resume-${agentView.id}`}>继续这个子 Agent</label>
                  <textarea
                    id={`resume-${agentView.id}`}
                    value={agentResumeDrafts[agentView.id] ?? ""}
                    placeholder="补充下一步指令；会保留它此前的完整上下文"
                    disabled={!status?.running || agentActionBusy === agentView.id}
                    onChange={(e) => setAgentResumeDrafts((prev) => ({
                      ...prev, [agentView.id]: e.target.value,
                    }))}
                    onKeyDown={(e) => {
                      if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) {
                        e.preventDefault();
                        void resumeManagedAgent(agentView.id);
                      }
                    }}
                  />
                  <div className="rw-agent-resume-foot">
                    <span>同一个 agent_id，新起一轮 task_id；完成后自动通知主 Agent。</span>
                    <button
                      type="button"
                      className="btn btn-raised"
                      disabled={!status?.running || !(agentResumeDrafts[agentView.id] ?? "").trim()
                        || agentActionBusy === agentView.id}
                      onClick={() => void resumeManagedAgent(agentView.id)}
                    >
                      {agentActionBusy === agentView.id ? "正在继续…" : "继续"}
                    </button>
                  </div>
                </div>
              )}
            </div>
            ) : (
            <div className="rw-right-body">
              {fileError && <div className="rw-error"><span>{fileError}</span></div>}
              {rightTab === "preview" && previewAttachment && (
                <AttachmentPreview
                  key={previewAttachment.id}
                  attachment={previewAttachment}
                  onClose={() => {
                    setPreviewAttachment(null);
                    setRightTab("files");
                  }}
                  resolveUrl={(id) => rescueApi.attachmentUrl(id)}
                  downloadUrl={(id) => rescueApi.attachmentDownloadUrl(id)}
                  loadText={(id, offset, limit) => rescueApi.attachmentText(id, offset, limit)}
                />
              )}
              {rightTab === "files" && (
                <>
                  {openFile ? (
                    <div className="rw-preview">
                      <div className="rw-preview-head">
                        <button
                          className="rw-icon-btn"
                          title="返回文件列表"
                          onClick={() => { setOpenFile(null); void loadFiles(); }}
                        >←</button>
                        <span className="rw-mono rw-preview-path">{openFile.path}</span>
                        <button className={`rw-chip-btn${previewMode ? " active" : ""}`} onClick={() => setPreviewMode(true)}>预览</button>
                        <button className={`rw-chip-btn${!previewMode ? " active" : ""}`} onClick={() => setPreviewMode(false)}>源码</button>
                      </div>
                      <div className="rw-preview-body">
                        {previewMode && /\.(md|markdown)$/i.test(openFile.path) ? (
                          <Markdown content={openFile.content} />
                        ) : (
                          <pre className="rw-preview-pre">{openFile.content}</pre>
                        )}
                      </div>
                    </div>
                  ) : (
                    <>
                      <div className="rw-file-crumb">
                        {filePath && (
                          <button
                            className="rw-icon-btn"
                            title="上一级"
                            onClick={() => {
                              const parent = filePath.includes("/") ? filePath.slice(0, filePath.lastIndexOf("/")) : "";
                              void loadFiles(parent || undefined);
                            }}
                          >←</button>
                        )}
                        <span className="rw-mono">/{filePath}</span>
                      </div>
                      <div className="rw-right-section-title">可打开</div>
                      {changedFiles.length > 0 ? changedFiles.map(([path, info]) => (
                        <button
                          key={path}
                          className="rw-file-row clickable"
                          onClick={() => { setDiffPath(path); setOpenFile(null); setRightTab("changes"); }}
                        >
                          <span className="rw-tag">{info.kind}</span><span className="rw-mono">{path}</span>
                        </button>
                      )) : <div className="rw-empty-small">本轮暂无改动文件</div>}
                      <div className="rw-right-section-title">文件</div>
                      {fileEntries.length === 0 && <div className="rw-empty-small">目录为空</div>}
                      {fileEntries.map((e) => (
                        <div key={e.path} className="rw-file-row rw-file-row-with-dl">
                          <button
                            type="button"
                            className="rw-file-open-btn"
                            onClick={() => (e.dir ? void loadFiles(e.path) : void openPreview(e.path))}
                          >
                            <span className="rw-file-icon">{e.dir ? "▸" : "·"}</span>
                            <span className="rw-mono">{e.name}{e.dir ? "/" : ""}</span>
                            {!e.dir && e.size != null && <span className="rw-file-size">{e.size} B</span>}
                          </button>
                          {!e.dir && (
                            <a
                              className="btn btn-text btn-sm rw-file-dl-btn"
                              href={`/api/rescue/artifact-file?sessionId=${encodeURIComponent(current?.id ?? "")}&path=${encodeURIComponent(e.path)}&download=1`}
                              download={e.name}
                              title="下载到本地"
                            >下载</a>
                          )}
                        </div>
                      ))}
                    </>
                  )}
                </>
              )}
              {rightTab === "deliverables" && (
                deliverables.length === 0 ? (
                  <div className="rw-empty-small">本次会话还没有通过 present 交付的文件。你也可以在「文件」页签直接下载任意文件。</div>
                ) : (
                  <PresentedArtifactCards
                    files={deliverables.slice().reverse()}
                    sessionId={current?.id}
                    onPreview={setArtifactPreviewFile}
                  />
                )
              )}
              {rightTab === "changes" && (
                changedFiles.length === 0 ? <div className="rw-empty-small">本轮还没有文件改动</div> :
                changedFiles.map(([path, info]) => (
                  <div key={path} className="rw-change-block">
                    <button
                      className="rw-file-row clickable"
                      onClick={() => setDiffPath(diffPath === path ? null : path)}
                    >
                      <span className="rw-tag">{info.kind}</span><span className="rw-mono">{path}</span>
                    </button>
                    {diffPath === path && (
                      info.diff
                        ? <DiffPre text={info.diff} />
                        : info.content !== undefined
                          ? <WriteFileCard path={path} content={info.content} />
                          : <div className="rw-empty-small">该工具没有附带 diff（旧会话未保留正文）</div>
                    )}
                  </div>
                ))
              )}
              {rightTab === "transcode" && <TranscodeQueuePanel controller={transcodeQueueController} />}
              {rightTab === "tasks" && (
                tasks.length === 0 ? <div className="rw-empty-small">暂无任务</div> :
                tasks.map((t) => (
                  <div key={t.id} className="rw-task-card">
                    <div className="rw-task-head">
                      <b>{t.kind === "agent" ? (t.description ?? "子 Agent") : t.id}</b>
                      <span className={`rw-tag ${t.status === "running" ? "on" : ""}`}>
                        {t.kind === "agent" ? agentStatusLabel(t.status) : t.status}
                      </span>
                    </div>
                    <div className="rw-mono rw-task-cmd">
                      {t.kind === "agent" ? `${t.id} · ${t.agentId ?? ""}` : t.command}
                    </div>
                    <div className="rw-agent-card-foot">
                      {t.kind === "agent" && t.agentId && agents[t.agentId] && (
                        <button
                          type="button"
                          className="btn btn-outline rw-agent-open"
                          onClick={() => openAgentView(t.agentId!)}
                        >
                          查看子 Agent
                        </button>
                      )}
                      {t.status === "running" && (
                        <button
                          type="button"
                          className="btn btn-outline rw-agent-open"
                          disabled={agentActionBusy === t.id}
                          onClick={() => void stopManagedTask(t.id)}
                        >
                          {agentActionBusy === t.id ? "正在停止…" : "停止"}
                        </button>
                      )}
                    </div>
                  </div>
                ))
              )}
              {rightTab === "agents" && (
                Object.values(agents).length === 0 ? <div className="rw-empty-small">暂无子 Agent</div> :
                Object.values(agents).map((a) => (
                  <div key={a.id} className="rw-task-card">
                    <div className="rw-task-head">
                      <b>{a.description}</b>
                      <span className={`rw-tag ${a.status === "running" ? "on" : ""}`}>
                        {agentStatusLabel(a.status)}
                      </span>
                    </div>
                    <div className="rw-mono">
                      {a.type}
                      {a.runInBackground ? " · 后台" : " · 前台"}
                      {(a.runCount ?? 1) > 1 ? ` · ${a.runCount} 轮` : ""}
                      {a.model ? ` · ${modelDisplayName(a.model)}` : ""}
                      {a.reasoningLevel ? ` · 思考 ${thinkingLabel(a.reasoningLevel)}` : ""}
                    </div>
                    <div className="rw-agent-card-foot">
                      <button
                        type="button"
                        className="btn btn-outline rw-agent-open"
                        onClick={() => openAgentView(a.id)}
                      >
                        {a.status === "running" ? "查看过程" : "继续"}
                      </button>
                      {a.status === "running" && a.taskId && (
                        <button
                          type="button"
                          className="btn btn-outline rw-agent-open"
                          disabled={agentActionBusy === a.taskId}
                          onClick={() => void stopManagedTask(a.taskId!)}
                        >
                          停止
                        </button>
                      )}
                      {a.entries.length > 0 && (
                        <span className="rw-agent-steps">已 {a.entries.length} 步</span>
                      )}
                    </div>
                    {a.result && <pre className="rw-agent-result">{a.result}</pre>}
                  </div>
                ))
              )}
            </div>
            )}
          </aside>
        )}
        </div>
      </div>


      {subModelDialogOpen && (
        <Suspense fallback={null}>
          <SubagentModelPolicyDialog
            open={subModelDialogOpen}
            session={current}
            connections={bootstrap?.connections ?? []}
            onClose={() => setSubModelDialogOpen(false)}
            onUpdated={(updated) => setCurrent(updated)}
            onError={(msg) => setError(msg)}
          />
        </Suspense>
      )}
      <RwModal open={diagOpen} title="诊断、日志与检查点" onClose={() => setDiagOpen(false)} wide>
        <div className="rw-diag">
          <div className="rw-diag-section">
            <h4>面板与工具链诊断</h4>
            <pre className="rw-pre">{overview?.statusText ?? "加载中…"}</pre>
          </div>
          <div className="rw-diag-section">
            <h4>启动 / 停止日志</h4>
            <pre className="rw-pre">{overview?.launchLog ?? "加载中…"}</pre>
          </div>
          <div className="rw-diag-section">
            <h4>文件编辑检查点（{checkpoints.length}）</h4>
            {checkpoints.length === 0 ? <div className="rw-empty-small">暂无备份</div> : checkpoints.map((cp) => (
              <div key={cp.backupName} className="rw-file-row">
                <span className="rw-mono">{cp.originalPath ?? cp.backupName}</span>
                <button
                  className="btn btn-outline"
                  disabled={!status?.running || !cp.originalPath}
                  onClick={() => {
                    void rescueApi.restoreCheckpoint(undefined, cp.backupName)
                      .then(() => openDiag())
                      .catch((e) => setError(String(e)));
                  }}
                >
                  恢复
                </button>
              </div>
            ))}
          </div>
        </div>
      </RwModal>

      <RwModal
        open={settingsOpen}
        title={settingsTab === "models" ? "设置 · 模型管理" : settingsTab === "appearance" ? "设置 · 外观" : settingsTab === "ssh" ? "设置 · SSH 连接" : settingsTab === "external" ? "外部接入 · 回环调用通道" : "设置 · 授权与权限"}
        onClose={closeSettings}
        wide
        className={settingsTab === "settings" ? "rw-modal-settings rw-modal-auth" : settingsTab === "external" ? "rw-modal-settings rw-modal-external" : "rw-modal-settings"}
      >
        <div className="rescue-settings">
          <div className="rescue-settings-tabs">
            <button
              className={`btn ${settingsTab === "models" ? "btn-raised" : "btn-text"}`}
              onClick={() => setSettingsTab("models")}
            >模型管理</button>
            <button
              className={`btn ${settingsTab === "ssh" ? "btn-raised" : "btn-text"}`}
              onClick={() => { setSettingsTab("ssh"); void refreshSshCards(); }}
            >SSH 连接{sshCards.some((c) => c.connected) ? ` (${sshCards.filter((c) => c.connected).length})` : ""}</button>
            <button
              className={`btn ${settingsTab === "appearance" ? "btn-raised" : "btn-text"}`}
              onClick={() => setSettingsTab("appearance")}
            >外观</button>
            <button
              className={`btn ${settingsTab === "settings" ? "btn-raised" : "btn-text"}`}
              onClick={() => openAuthModal()}
            >授权与设置</button>
            <button
              className={`btn ${settingsTab === "external" ? "btn-raised" : "btn-text"}`}
              onClick={() => setSettingsTab("external")}
            >外部接入</button>
            <span className="studio-composer-spacer" />
            {settingsTab === "models" && (
              <button className="btn btn-text" onClick={() => void loadBootstrap()}>
                刷新连接
              </button>
            )}
          </div>
          {settingsTab === "models" ? (
            <div className="rescue-accounts">
              <p className="chat-settings-hint">
                面板账户是唯一事实来源：在这里添加 / 验证 / 拉取模型 / 设置默认模型；
                列表会按「订阅 / 按量」标注计费方式，输入条模型选择器同步显示。
              </p>
              <AccountsManager onClose={closeSettings} />
            </div>
          ) : settingsTab === "ssh" ? (
            <Suspense fallback={<div className="rw-loading">加载中…</div>}>
              <SshHostCards
                cards={sshCards}
                history={sshHistory}
                onChanged={refreshSshCards}
                showFormInitially={true}
              />
            </Suspense>
          ) : settingsTab === "appearance" ? (
            <Suspense fallback={<div className="rw-loading">加载中…</div>}><RescueAppearancePanel panelModeLabel={rwResolved.isDark ? "深色" : "浅色"} /></Suspense>
          ) : settingsTab === "external" ? (
            <Suspense fallback={<div className="rw-loading">加载中…</div>}><RescueExternalPanel /></Suspense>
          ) : (
            <div className="rw-settings">
            <div className="rw-auth-dialog">
              <div className="rw-auth-banner">
                <div className="rw-auth-banner-text">
                  授权只对当前会话有效，最长 30 分钟到期自动失效。密码仅发给面板校验，不会出现在对话里，模型也看不到。
                </div>
                <div className="rw-auth-status-grid">
                  <div className={`rw-auth-status-pill ${auth?.developerElevated ? "ok" : ""}`}>
                    <span className="rw-auth-status-title">实例与系统权限</span>
                    <b>{auth?.developerElevated
                      ? `已开启 · 剩 ${remainingMinutes(auth.developerUntil)} 分钟`
                      : "未开启"}</b>
                    <small>启停/修复实例、系统软件与文件</small>
                  </div>
                  <div className={`rw-auth-status-pill ${auth?.panelToken?.configured ? "ok" : ""}`}>
                    <span className="rw-auth-status-title">面板 API 权限</span>
                    <b>{auth?.panelToken?.configured ? "已开启" : "未开启"}</b>
                    {auth?.panelToken?.configured && (
                      <small>{scopeSummary(auth.panelToken.scopes)} · 剩 {remainingMinutes(auth.panelToken.expiresAt)} 分</small>
                    )}
                  </div>
                </div>
                {auth?.panelApiBase && (
                  <div className="rw-auth-api-base">
                    <span className="rw-mono">{auth.panelApiBase}</span>
                    <span>（授权只发给此回环地址，不会发给外部网站）</span>
                  </div>
                )}
              </div>

              <section className="rw-auth-card-block">
                <div className="rw-auth-block-head">
                  <span className="rw-auth-step">1</span>
                  <div>
                    <h4>开发者密码：一键开启全部权限</h4>
                    <p>开启后 Agent 可启停/修复实例、安装软件包、读写系统文件及调用全部面板接口（有效期 30 分钟）。危险操作仍需你确认，硬阻断规则始终生效。</p>
                  </div>
                </div>
                <div className="rw-auth-inline-row">
                  <input
                    className="input"
                    type="password"
                    autoComplete="new-password"
                    data-1p-ignore="true"
                    data-lpignore="true"
                    placeholder="输入开发者密码"
                    value={elevatePassword}
                    onChange={(e) => setElevatePassword(e.target.value)}
                    onKeyDown={(e) => { if (e.key === "Enter") void doElevate(); }}
                  />
                  <button
                    className="btn btn-raised rw-auth-submit"
                    disabled={!elevatePassword || elevateBusy}
                    onClick={() => void doElevate()}
                  >
                    {elevateBusy ? "验证中…" : "验证并开启全部权限"}
                  </button>
                </div>
                {elevateError && <div className="rw-form-warn" style={{ color: "var(--monet-error)" }}>{elevateError}</div>}
                {agentAuthMsg && (
                  <div className={`rw-auth-msg ${agentAuthMsg.ok ? "ok" : "err"}`}>{agentAuthMsg.text}</div>
                )}
              </section>

              <section className="rw-auth-card-block">
                <div className="rw-auth-block-head">
                  <span className="rw-auth-step">2</span>
                  <div>
                    <h4>agent 密码：按需勾选面板 API 权限</h4>
                    <p>不想交出开发者密码时使用。输入面板里设置的 agent 密码并勾选开放的能力（仅限面板「设置 → 开发者模式 → agent 访问」允许的范围）。</p>
                  </div>
                </div>
                <div className="rw-auth-prereq">
                  前提：开发者守卫开启「实例/全部」档 · 本会话已先输入开发者密码（提权窗口内） · 已设置 agent 密码
                </div>
                {agentPwStatus && !agentPwStatus.applicable && (
                  <div className="rw-auth-msg err">当前面板的开发者守卫档位不是「实例 / 全部」，agent 密码不能使用。</div>
                )}
                {agentPwStatus && agentPwStatus.applicable && !agentPwStatus.set && (
                  <div className="rw-auth-msg err">
                    还没设置 agent 密码：请先到「设置 → 开发者模式 → agent 访问」设置密码并勾选可授予权限。
                  </div>
                )}
                {agentPwStatus?.set && agentPwStatus.applicable && (
                  <>
                    <div className="rw-auth-inline-row">
                      <input
                        className="input"
                        type="password"
                        autoComplete="new-password"
                        data-1p-ignore="true"
                        data-lpignore="true"
                        placeholder="输入 agent 密码"
                        value={agentPassword}
                        onChange={(e) => setAgentPassword(e.target.value)}
                        onKeyDown={(e) => { if (e.key === "Enter") void doAgentAuth(); }}
                      />
                      <button
                        className="btn btn-raised rw-auth-submit"
                        disabled={!agentPassword || agentScopes.length === 0 || agentAuthBusy}
                        onClick={() => void doAgentAuth()}
                      >
                        {agentAuthBusy ? "验证中…" : "验证并开启所选权限"}
                      </button>
                    </div>
                    <div className="rw-auth-scope-head">
                      <span>选择开放范围（已选 {agentScopes.length} 项）</span>
                      <span className="rw-auth-scope-actions">
                        <button type="button" onClick={() => setAgentScopes(agentPwStatus.scopes)}>全选</button>
                        <button type="button" onClick={() => setAgentScopes([])}>清空</button>
                      </span>
                    </div>
                    <div className="rw-auth-scopes">
                      {agentPwStatus.scopes.map((scope) => {
                        const checked = agentScopes.includes(scope);
                        return (
                          <label
                            key={scope}
                            className={`rw-auth-scope-item${checked ? " checked" : ""}`}
                            title={AGENT_SCOPE_HINT[scope] ?? scope}
                          >
                            <input
                              type="checkbox"
                              checked={checked}
                              onChange={(e) => {
                                setAgentScopes((prev) => e.target.checked
                                  ? [...prev, scope]
                                  : prev.filter((s) => s !== scope));
                              }}
                            />
                            <span className="rw-auth-scope-name">{AGENT_SCOPE_LABEL[scope] ?? scope}</span>
                            <span className="rw-auth-scope-key">{scope}</span>
                          </label>
                        );
                      })}
                    </div>
                  </>
                )}
                {panelTokenMsg && (
                  <div className={`rw-auth-msg ${panelTokenMsg.ok ? "ok" : "err"}`}>{panelTokenMsg.text}</div>
                )}

                <details className="rw-auth-ticket">
                  <summary>或者直接粘贴面板生成过的授权票</summary>
                  <div className="rw-empty-small" style={{ padding: "6px 0" }}>
                    粘贴「设置 → 开发者模式 → agent 访问」里生成的整段说明，或只有 token 本身（含 Authorization: Bearer）均可。
                  </div>
                  <textarea
                    className="input rw-auth-ticket-input"
                    rows={3}
                    placeholder="粘贴整段授权说明，或 Authorization: Bearer <token>"
                    value={panelTokenText}
                    onChange={(e) => setPanelTokenText(e.target.value)}
                  />
                  <div className="rw-form-actions" style={{ marginTop: 8 }}>
                    <button
                      className="btn btn-outline"
                      disabled={!panelTokenText.trim() || panelTokenBusy}
                      onClick={() => void doSetPanelToken()}
                    >
                      {panelTokenBusy ? "验证中…" : "使用这张票"}
                    </button>
                  </div>
                </details>
              </section>

              <PermissionRulesPanel />
              <div className="rw-auth-footer">
                <button
                  className="btn btn-text rw-auth-revoke"
                  disabled={!current || revokeBusy}
                  onClick={() => void doRevokeAuth()}
                >
                  {revokeBusy ? "撤销中…" : "撤销本会话全部授权"}
                </button>
                <button className="btn btn-raised" onClick={closeSettings}>完成</button>
              </div>
            </div>
            <details className="rw-auth-ticket rw-settings-adv">
              <summary>运行约束与高级说明（工作区、权限模式、Harness 约束、TUI）</summary>
              <div className="rw-settings">
                <p>工作区：<span className="rw-mono">{current?.workspace ?? status?.workspace ?? "—"}</span></p>
                <p>
                  权限模式：始终询问（仅自动读取）/ 必要时询问（自动完成常规修改和命令，高危操作/提问/计划仍询问）/
                  完全自动（全部自动完成，计划模式下计划仍需审阅）；敏感文件、面板进程与运行中 jar 在任何模式下都硬阻断。
                </p>
                <p>
                  Harness 约束：命令与文件工具都在降权身份（与品牌实例同一 uid）下执行、最小环境（保留 CA 与工具链缓存）、
                  工作区外操作在审批卡提示、所有审批与工具执行写入审计日志。
                </p>
                <p>
                  面板以 root 运行时额外提供 <span className="rw-mono">pkg</span>（apt / apk / dnf / yum / zypper / pacman
                  的探测、安装、卸载、更新、软件源与安装结果检查）与 <span className="rw-mono">root_file</span>（root
                  身份读写系统文件，自动备份可回滚）；变更动作需要开发者授权 <span className="rw-mono">root:system</span>，
                  在「必要时询问」模式下仍会弹审批卡。
                </p>
                <p>独立 TUI：<code>java -jar hdsl-web.jar rescue --data &lt;数据目录&gt;</code>，也可点击左侧「终端」通过 Web Shell 打开。</p>
              </div>
            </details>
            </div>
          )}
        </div>
      </RwModal>

      <ContextArchiveDialog
        sessionId={current?.id ?? null}
        open={archiveOpen}
        onClose={() => setArchiveOpen(false)}
        onCountUpdate={setArchiveCount}
      />

      <RwModal open={workspaceModal} title="添加工作区" onClose={() => setWorkspaceModal(false)}>
        <div className="rw-form">
          <label>
            工作区目录
            <span className="rw-mono" style={{ marginTop: 4 }}>例如 /data 或 /data/HDSL-WEB</span>
            <input
              className="input"
              value={workspaceInput}
              onChange={(e) => setWorkspaceInput(e.target.value)}
              placeholder="/data"
            />
          </label>
          <div className="rw-form-actions">
            <button className="btn btn-text" onClick={() => setWorkspaceModal(false)}>取消</button>
            <button
              className="btn btn-raised"
              disabled={!workspaceInput.trim()}
              onClick={() => {
                void rescueApi.addWorkspace(workspaceInput.trim()).then((res) => {
                  setWorkspaces(res.workspaces);
                  setActiveWorkspace(workspaceInput.trim());
                  setWorkspaceModal(false);
                }).catch((err) => setError(err instanceof Error ? err.message : "添加工作区失败"));
              }}
            >添加</button>
          </div>
        </div>
      </RwModal>

      <RwModal open={renameOpen} title="重命名会话" onClose={() => { if (!renameBusy) { setRenameOpen(false); setRenameTarget(null); } }}>
        <div className="rw-form">
          <input
            className="input"
            value={renameValue}
            placeholder="输入新的会话名称"
            onChange={(e) => setRenameValue(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.nativeEvent.isComposing) {
                e.preventDefault();
                handleRenameTarget();
              } else if (e.key === "Escape") {
                e.preventDefault();
                if (!renameBusy) { setRenameOpen(false); setRenameTarget(null); }
              }
            }}
            autoFocus
          />
          <div className="rw-form-actions">
            <button type="button" className="btn btn-text" disabled={renameBusy} onClick={() => { setRenameOpen(false); setRenameTarget(null); }}>取消</button>
            <button
              type="button"
              className="btn btn-raised"
              disabled={!renameValue.trim() || renameBusy}
              onClick={handleRenameTarget}
            >{renameBusy ? "保存中…" : "保存"}</button>
          </div>
        </div>
      </RwModal>

      <RwModal open={deleteOpen} title="删除会话" onClose={() => { setDeleteOpen(false); setDeleteTarget(null); }}>
        <div className="rw-form">
          <div>确定删除会话「{deleteTarget?.title}」？删除后无法恢复（如只想从列表收起，可选择归档）。</div>
          <div className="rw-form-actions">
            <button className="btn btn-text" onClick={() => { setDeleteOpen(false); setDeleteTarget(null); }}>取消</button>
            <button
              className="btn btn-outline"
              style={{ color: "var(--monet-error)" }}
              onClick={handleDeleteTarget}
            >删除</button>
          </div>
        </div>
      </RwModal>

      <TerminalWindow target={terminalTarget} onClose={() => setTerminalTarget(null)} />
      <ArtifactPreviewModal
        file={artifactPreviewFile}
        sessionId={current?.id}
        onClose={() => setArtifactPreviewFile(null)}
      />
      <ConfirmDialog
        open={turnConfirm !== null}
        title="从这里分叉新会话"
        busy={turnActionBusy}
        confirmLabel="创建分支会话"
        message={`将保留第 1～${turnConfirm?.ordinal ?? 0} 轮问答（含工具过程）复制到一个新会话并切换过去；原会话不受影响。`}
        onConfirm={() => void runConfirmedTurnAction()}
        onCancel={() => { if (!turnActionBusy) setTurnConfirm(null); }}
      />
      <ConfirmDialog
        open={undoConfirm !== null}
        title="撤回消息"
        danger
        busy={undoBusy}
        confirmLabel="撤回并放回输入框"
        message={
          <div>
            <div>
              {undoConfirm?.ordinal != null ? `将撤回第 ${undoConfirm.ordinal} 轮提问` : "将撤销最后一条提问"}
              及之后的会话内容（保存到磁盘，刷新后不会恢复），并把原文与附件放回输入框供你修改后重发。
            </div>
            {current?.running ? (
              <div style={{ marginTop: 6, fontWeight: 600, color: "var(--monet-primary, #3f51b5)" }}>
                当前界面显示回合仍在运行：确认后系统会先自动停止本轮，再执行撤回（无需手动去按停止键）。
              </div>
            ) : null}
            {undoImpactPreview && undoImpactPreview.files.length > 0 ? (
              <div className="rw-undo-impact-box">
                <div className="rw-undo-impact-title">
                  ⚠ 被撤回轮次已修改 {undoImpactPreview.files.length} 个文件（撤回后仍留在磁盘上）：
                </div>
                <ul className="rw-undo-impact-list">
                  {undoImpactPreview.files.slice(0, 12).map((f) => (
                    <li key={f.path}><code>{f.path}</code>（{f.action}{f.times > 1 ? ` ×${f.times}` : ""}）</li>
                  ))}
                  {undoImpactPreview.files.length > 12 && <li>…另有 {undoImpactPreview.files.length - 12} 个文件</li>}
                </ul>
              </div>
            ) : null}
            {undoImpactPreview && undoImpactPreview.files.length === 0 && undoImpactPreview.shellRan ? (
              <div className="rw-undo-impact-note">本轮执行过 Shell 命令，可能留有脚本/命令产生的文件改动，撤回后不会自动清理。</div>
            ) : null}
            <div style={{ marginTop: 8 }}>
              撤回后系统会把这份受影响文件名单一并注入给模型，提醒它工作区存在未回滚残留、修改前先 Read 确认当前内容。
            </div>
            {composerRef.current?.getValue().trim() ? (
              <div style={{ marginTop: 6 }}>提示：当前输入框里已有草稿，撤回后会被撤回的原提示词替换。</div>
            ) : null}
          </div>
        }
        onConfirm={() => {
          if (!undoConfirm || undoBusy) return;
          setUndoBusy(true);
          void executeUndo(undoConfirm).finally(() => setUndoBusy(false));
        }}
        onCancel={() => { if (!undoBusy) setUndoConfirm(null); }}
      />
      <RwModal open={undoPickerOpen} title="选择要撤回到的轮次" onClose={() => setUndoPickerOpen(false)}>
        <div className="rw-undo-picker">
          <div className="rw-undo-picker-hint">点选一条历史提问：撤回这一轮及之后的所有回复，把原文放回输入框修改重发。</div>
          <div className="rw-undo-picker-list">
            {chatItems.filter((it): it is Extract<ChatItem, { role: "user" }> => it.role === "user" && it.turnOrdinal !== undefined)
              .slice()
              .reverse()
              .map((it, idx, list) => (
                <button
                  key={it.key}
                  type="button"
                  className={`rw-undo-choice${idx === 0 ? " is-last" : ""}`}
                  onClick={() => {
                    setUndoPickerOpen(false);
                    setUndoConfirm({ ordinal: it.turnOrdinal, promptPreview: it.text });
                  }}
                >
                  <span className="rw-undo-choice-head">
                    {idx === 0 ? "最近一次提问" : `第 ${it.turnOrdinal} 轮（往上撤 ${list.length - 1 - idx} 轮）`}
                    {it.attachments?.length ? ` · 含 ${it.attachments.length} 个附件` : ""}
                  </span>
                  <span className="rw-undo-choice-text">
                    {redactToMaskString((it.text || "（仅图片/附件）").replace(/\s+/g, " ").trim().slice(0, 80)) || "（空消息）"}
                  </span>
                </button>
              ))}
          </div>
        </div>
      </RwModal>
      <SnackbarHost />
    </div>
  );
}

/// 用户提示词气泡：默认渲染 Markdown（保留段落内单换行），同时提供「原文」切换查看原始空格。
/// 消息列表窗口化的测量包装器：内联样式不参与外部 flex 对齐（外层按普通块级高度累加）。
const UserPromptText = memo(function UserPromptText({ text }: { text: string }) {
  const [raw, setRaw] = useState(false);
  const looksRich = /(\*\*|`|^#\s|^[-*]\s|^>\s|\|.*\||\$[^\n]+\$|^\d+\.\s|```|\[.*\]\()/m.test(text);
  return (
    <div className="rw-user-prompt">
      {looksRich && (
        <div className="rw-user-prompt-switch">
          <button type="button" onClick={() => setRaw((v) => !v)}>{raw ? "Markdown" : "原文"}</button>
        </div>
      )}
      {raw ? (
        <span style={{ whiteSpace: "pre-wrap" }}>{maskPlainText(text, "raw")}</span>
      ) : (
        <div className="chat-markdown md-preserve-breaks md-user-md">
          <MaskedMarkdown text={text} breaks />
        </div>
      )}
    </div>
  );
});

function DiffPre({ text }: { text: string }) {
  // 与时间线里的工具行共用同一个 diff 视图（绿加红删）；这里上面已经有路径行，不再重复标题。
  return <DiffView diff={text} showHeader={false} />;
}

function RwModal({
  open,
  title,
  onClose,
  wide,
  className,
  children,
}: {
  open: boolean;
  title: string;
  onClose: () => void;
  wide?: boolean;
  className?: string;
  children: React.ReactNode;
}) {
  if (!open) return null;
  // Portal 到 document.body：脱离 .studio-main / .studio-topbar 的 backdrop-filter 包含块与 overflow:hidden，
  // 否则 position:fixed 的遮罩只会盖住聊天大卡内部，弹窗也会被卡片裁切或压住。
  return createPortal(
    <div className="rw-root">
      <div className="rw-modal-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
        <div className={`rw-modal${wide ? " wide" : ""}${className ? " " + className : ""}`} role="dialog" aria-modal="true">
          <div className="rw-modal-head">
            <span>{title}</span>
            <button type="button" className="rw-icon-btn" onClick={onClose}><CloseIcon size={16} /></button>
          </div>
          <div className="rw-modal-body">{children}</div>
        </div>
      </div>
    </div>,
    document.body,
  );
}

/// 上下文占用的分子：优先用服务端给的实际用量（最后一次模型步骤的 input tokens
/// 与服务端估算的较大者）；只有在服务端还没给出任何数字时才按当前渲染的消息估算。
function contextUsedOf(session: RescueSession | null, items: ChatItem[]): number | null {
  if (!session) return null;
  if (session.contextTokens != null && session.contextTokens > 0) return session.contextTokens;
  return Math.round(historyChars(items) / 3);
}

/// 上下文占用的分母：服务端解析出的有效窗口（已处理「窗口不得小于已接受输入」），
/// 没有时退回当前模型能力的 maxContext。
function contextWindowOf(session: RescueSession | null, caps: ChatModelCapabilities | undefined): number {
  const win = session?.contextWindow ?? 0;
  if (win > 0) return win;
  return caps?.maxContext ?? 0;
}

function historyChars(items: ChatItem[]): number {
  let total = 0;
  for (const item of items) {
    if (item.role === "user") total += item.text.length;
    else if (item.role === "notice") total += item.text.length;
    else {
      for (const entry of item.entries) {
        if (entry.kind === "tool") {
          total += JSON.stringify(entry.result ?? {}).length + JSON.stringify(entry.args ?? {}).length;
        } else {
          total += entry.text.length;
        }
      }
    }
  }
  return total;
}
