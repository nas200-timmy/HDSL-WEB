import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useParams } from "react-router-dom";
import { QRCodeSVG } from "@rc-component/qrcode";
import { CloseIcon } from "../components/icons";
import { IconBtn, MmConfirm, MmModal, shortWorkspace } from "./MinimaxUi";
import {
  IconArrowLeft,
  IconList,
  IconPanelLeft,
  IconPanelRight,
  IconSettings,
  IconSun,
  IconTerminal,
  MmLogoIcon,
} from "./MinimaxIcons";
import { updateMinimaxAppearance } from "./appearance";
import { TerminalWindow, type TerminalTargetInfo } from "../components/TerminalWindow";
import { withBase } from "../base";
import { toast } from "../store";
import { api as panelApi } from "../api";
import type { MinimaxApi } from "./api";
import { createMinimaxApi, MinimaxApiError } from "./api";
import { extractLoginDescriptor } from "./loginFlow";
import { classifyCompactionError, formatContextWindowLabel, formatTokenCount, snapshotFromMessages } from "./contextUsage";
import {
  classifyAdmissionFailure,
  describeTurnError,
  enqueueBody,
  extractErrorKey,
  friendlyAdmissionError,
  pausedQueueBody,
  parseQueueSnapshot,
  readSessionRunning,
  type QueueSnapshotView,
} from "./submissionModel";
import {
  bool,
  isAccountLoggedIn,
  normalizeAccount,
  normalizeConversationMessages,
  normalizeModel,
  normalizePermission,
  normalizeProvider,
  normalizeQuestionnaire,
  normalizeSession,
  rec,
  str,
} from "./normalize";
import {
  applyCompleteMessage,
  applyStreamChunk,
  interpretSseData,
  mergeServerMessages,
} from "./timeline";
import type {
  AccountState,
  MessageItem,
  PanelAccountOption,
  ModelInfo,
  ModelProviderRef,
  PermissionItem,
  QuestionItem,
  SessionItem,
  MinimaxServerStatus,
} from "./types";
import { useMinimaxTheme } from "./theme";
import { MinimaxSidebar } from "./MinimaxSidebar";
import { MinimaxTimeline } from "./MinimaxTimeline";
import { MinimaxComposer, type ComposerSendPayload } from "./MinimaxComposer";
import { attachmentsToUpstreamPayload, isImageMime } from "./attachmentModel";
import { activePanelSelection, buildPanelPickerGroups, linkedProviderIdMap } from "./panelModelGroups";
import {
  buildProviderModelsUpdateBody,
  modelThinkingPatchForMode,
  selectionThinkingBody,
  thinkingPatchAlreadyApplied,
} from "./thinkingSelect.ts";
import type { ChatAccountProfile } from "../types";
import { PermissionDock, QuestionnaireDock } from "./MinimaxApprovals";
import { MinimaxRightDrawer, MinimaxSettingsModal, type RightTab, type SettingsTab } from "./MinimaxPanels";
import type { LastCompactionSummary } from "./ContextMeter";
import "./minimax.css";
import "./upstreamWebui.css";
import "./webuiAlign.css";

type Phase = "loading" | "starting" | "ready" | "stopped" | "error";

const PERMISSION_LABELS: Record<string, string> = {
  default: "逐次确认",
  auto: "智能授权",
  bypassPermissions: "完全自动",
};

function asMinimaxStatus(raw: unknown): MinimaxServerStatus {
  const o = rec(raw);
  return {
    running: bool(o.running),
    ready: bool(o.ready),
    version: str(o.version),
    workspace: str(o.workspace),
    region: str(o.region, "cn"),
    pid: Number(o.pid || 0),
    startedAt: Number(o.startedAt || 0),
    activeStreams: Number(o.activeStreams || 0),
  };
}

function readSessionPicks(instanceId: string): Record<string, { providerId: string; modelId: string; displayName: string }> {
  try {
    const raw = localStorage.getItem(`mm.sessionPicks.${instanceId}`);
    return raw ? JSON.parse(raw) : {};
  } catch {
    return {};
  }
}

function writeSessionPicks(instanceId: string, value: Record<string, { providerId: string; modelId: string; displayName: string }>): void {
  try {
    localStorage.setItem(`mm.sessionPicks.${instanceId}`, JSON.stringify(value));
  } catch {
    // 忽略隐私模式存储失败。
  }
}

function readDrafts(instanceId: string): Record<string, string> {
  try {
    const raw = localStorage.getItem(`mm.drafts.${instanceId}`);
    const parsed = raw ? JSON.parse(raw) : {};
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? (parsed as Record<string, string>) : {};
  } catch {
    return {};
  }
}

function writeDrafts(instanceId: string, drafts: Record<string, string>): void {
  try {
    const keys = Object.keys(drafts).slice(-60);
    const trimmed: Record<string, string> = {};
    for (const k of keys) trimmed[k] = drafts[k];
    localStorage.setItem(`mm.drafts.${instanceId}`, JSON.stringify(trimmed));
  } catch {
    // 隐私模式下忽略持久化失败。
  }
}

/** accountKey -> provider_id：接入面板账号时后端返回的映射，跨会话记住以便选择器归类。 */
function readPanelLinks(instanceId: string): Record<string, string> {
  try {
    const raw = localStorage.getItem(`mm.panelLinks.${instanceId}`);
    const parsed = raw ? JSON.parse(raw) : {};
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return {};
    const out: Record<string, string> = {};
    for (const [k, v] of Object.entries(parsed as Record<string, unknown>)) {
      if (typeof v === "string" && v) out[k] = v;
    }
    return out;
  } catch {
    return {};
  }
}

function writePanelLinks(instanceId: string, value: Record<string, string>): void {
  try {
    localStorage.setItem(`mm.panelLinks.${instanceId}`, JSON.stringify(value));
  } catch {
    // 隐私模式下忽略持久化失败：选择器会退回按名称 + 接口地址匹配。
  }
}

function readSidebarCollapsed(): boolean {
  try {
    return localStorage.getItem("mm.sidebarCollapsed") === "1";
  } catch {
    return false;
  }
}

function extractPinnedIds(raw: unknown): string[] {
  const o = rec(raw);
  const rawItems = Array.isArray(raw) ? raw : Array.isArray(o.items) ? (o.items as unknown[]) : [];
  const out: string[] = [];
  for (const item of rawItems) {
    const it = rec(item);
    const id = str(it.id ?? rec(it.session).session_id);
    const typeNum = Number(it.item_type ?? it.itemType ?? 1);
    if (id && (typeNum === 1 || it.session || it.item_type === undefined)) out.push(id);
  }
  return out;
}

/// 工作台默认由实例页在新标签页打开：优先直接关闭本标签回到原面板页；
/// 浏览器拦截关闭（如直接输入 URL / 书签打开）时再回退到当前标签跳回实例列表。
function backToPanelOrClose(): void {
  window.close();
  window.setTimeout(() => {
    window.location.href = withBase("/instances?view=tui&brand=minimax");
  }, 150);
}

function listFrom(raw: unknown, keys: string[]): Record<string, unknown>[] {
  if (Array.isArray(raw)) return raw.map(rec);
  const o = rec(raw);
  for (const k of keys) {
    if (Array.isArray(o[k])) return (o[k] as unknown[]).map(rec);
  }
  return [];
}

function makeClientRequestId(): string {
  return `mm-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

/** 单个会话的历史分页状态：服务端只返回最新一页，更早的靠 nextCursor 往前翻。 */
interface HistoryState {
  hasMore: boolean;
  cursor?: string;
  loading: boolean;
  /** 用户主动翻过更早的历史：合并快照时必须保住窗口之前的缓存。 */
  loadedOlder: boolean;
}

export function MinimaxWorkbench() {
  const { instanceId = "" } = useParams<{ instanceId: string }>();
  const api: MinimaxApi = useMemo(() => createMinimaxApi(instanceId), [instanceId]);
  const theme = useMinimaxTheme();

  const [instanceName, setInstanceName] = useState("MiniMax Code");
  const [phase, setPhase] = useState<Phase>("loading");
  const [serverStatus, setServerStatus] = useState<MinimaxServerStatus | null>(null);
  const [startError, setStartError] = useState("");
  const [account, setAccount] = useState<AccountState | null>(null);
  const [models, setModels] = useState<ModelInfo[]>([]);
  const [panelAccounts, setPanelAccounts] = useState<PanelAccountOption[]>([]);
  const [chatAccounts, setChatAccounts] = useState<ChatAccountProfile[]>([]);
  const [providers, setProviders] = useState<ModelProviderRef[]>([]);
  const [panelLinks, setPanelLinks] = useState<Record<string, string>>(() => readPanelLinks(instanceId));
  const [panelLinkBusy, setPanelLinkBusy] = useState(false);
  useEffect(() => { setPanelLinks(readPanelLinks(instanceId)); }, [instanceId]);
  const [sessions, setSessions] = useState<SessionItem[]>([]);
  const [loadingSessions, setLoadingSessions] = useState(false);
  const [activeSessionId, setActiveSessionId] = useState<string | null>(null);
  const [draftWorkspace, setDraftWorkspace] = useState("");
  const [runningIds, setRunningIds] = useState<Record<string, boolean>>({});
  const runningIdsRef = useRef<Record<string, boolean>>({});
  const [cache, setCache] = useState<Record<string, MessageItem[]>>({});
  const cacheRef = useRef<Record<string, MessageItem[]>>({});
  const [historyBySession, setHistoryBySession] = useState<Record<string, HistoryState>>({});
  const historyRef = useRef<Record<string, HistoryState>>({});
  const [permissions, setPermissions] = useState<PermissionItem[]>([]);
  const [questions, setQuestions] = useState<QuestionItem[]>([]);
  const [permissionMode, setPermissionMode] = useState("auto");
  const [permissionOptions, setPermissionOptions] = useState([
    { value: "auto", label: "智能授权" },
    { value: "default", label: "逐次确认" },
    { value: "bypassPermissions", label: "完全自动" },
  ]);
  const [drafts, setDrafts] = useState<Record<string, string>>(() => readDrafts(instanceId));
  const [sidebarCollapsed, setSidebarCollapsed] = useState<boolean>(readSidebarCollapsed);
  const [sending, setSending] = useState(false);
  const [compressing, setCompressing] = useState(false);
  const compressingRef = useRef(false);
  const sendingRef = useRef(false);
  const [queueBySession, setQueueBySession] = useState<Record<string, QueueSnapshotView>>({});
  const queueBySessionRef = useRef<Record<string, QueueSnapshotView>>({});
  const [sendErrorBySession, setSendErrorBySession] = useState<Record<string, string>>({});
  const [recoveringBySession, setRecoveringBySession] = useState<Record<string, boolean>>({});
  const [pausedPrompt, setPausedPrompt] = useState<{ sessionId: string; body: Record<string, unknown>; payload: ComposerSendPayload } | null>(null);
  const [pausedChoiceBusy, setPausedChoiceBusy] = useState(false);
  const [composerClearToken, setComposerClearToken] = useState(0);
  const [lastCompactionBySession, setLastCompactionBySession] = useState<Record<string, LastCompactionSummary>>({});
  const [mobileSidebarOpen, setMobileSidebarOpen] = useState(false);
  const [rightOpen, setRightOpen] = useState(false);
  const [rightTab, setRightTab] = useState<RightTab>("files");
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsTab, setSettingsTab] = useState<SettingsTab>("appearance");
  const [loginModalOpen, setLoginModalOpen] = useState(false);
  const [terminalTarget, setTerminalTarget] = useState<TerminalTargetInfo | null>(null);
  const [confirmTerminal, setConfirmTerminal] = useState(false);
  const [rewindTarget, setRewindTarget] = useState<MessageItem | null>(null);
  const [noticeBannerClosed, setNoticeBannerClosed] = useState(false);
  const [loginRegion, setLoginRegion] = useState("cn");
  const [loginStarting, setLoginStarting] = useState(false);
  const [loginPrompt, setLoginPrompt] = useState<{
    url: string;
    userCode: string;
    loginId: string;
    expiresAtMs: number;
  } | null>(null);
  const [loginError, setLoginError] = useState("");

  const phaseRef = useRef(phase);
  phaseRef.current = phase;
  const activeIdRef = useRef<string | null>(null);
  activeIdRef.current = activeSessionId;
  const promptControllersRef = useRef<Map<string, AbortController>>(new Map());
  const mountedRef = useRef(true);
  const autoStartedRef = useRef(false);
  const bootstrappedPidRef = useRef(0);
  const accountInflightRef = useRef<Promise<AccountState | null> | null>(null);
  const loginAttemptRef = useRef(0);
  const loginStartingRef = useRef(false);
  const eventAbortRef = useRef<AbortController | null>(null);
  const sessionsTimerRef = useRef<number | null>(null);

  const markRunning = useCallback((sid: string, value: boolean) => {
    runningIdsRef.current = { ...runningIdsRef.current, [sid]: value };
    setRunningIds(runningIdsRef.current);
  }, []);

  const updateCache = useCallback((sid: string, fn: (items: MessageItem[]) => MessageItem[]) => {
    const prev = cacheRef.current[sid] ?? [];
    const next = fn(prev);
    cacheRef.current = { ...cacheRef.current, [sid]: next };
    setCache(cacheRef.current);
  }, []);

  const normalizeStatusAndCache = useCallback((raw: unknown) => {
    const s = asMinimaxStatus(raw);
    setServerStatus(s);
    setDraftWorkspace((prev) => prev || s.workspace);
    return s;
  }, []);

  const loadModels = useCallback(async (): Promise<ModelInfo[]> => {
    try {
      const r = await api.get("/minimax-desktop/api/v1/models/list");
      const list = listFrom(r, ["models"]).map(normalizeModel).filter((m) => m.modelId);
      if (mountedRef.current) setModels(list);
      return list;
    } catch {
      // 运行时未就绪或模型服务暂不可用时保留旧列表。
      return [];
    }
  }, [api]);

  // 供应商列表决定模型来源：官方账号 / 面板账号 / TUI 自建。拿不到时选择器退回模型自带字段。
  const loadProviders = useCallback(async (): Promise<void> => {
    try {
      const r = await api.get("/minimax-desktop/api/v1/model-providers/list");
      const list = listFrom(r, ["providers"]).map(normalizeProvider).filter((p) => p.providerId);
      if (mountedRef.current) setProviders(list);
    } catch {
      // 保留旧列表。
    }
  }, [api]);

  const loadPanelAccounts = useCallback(async () => {
    try {
      const list = await api.panelAccounts();
      if (mountedRef.current) setPanelAccounts(list);
    } catch {
      // 面板账户列表不可用时保留旧列表。
    }
    try {
      const r = await panelApi.chat.accounts();
      if (mountedRef.current) setChatAccounts(Array.isArray(r.accounts) ? r.accounts : []);
    } catch {
      // 能力徽章数据拿不到时退回 panelAccounts 自带的模型 id 列表。
    }
  }, [api]);

  const loadAccount = useCallback((): Promise<AccountState | null> => {
    // 并发去重：登录弹窗 1.5s 轮询、全局轮询、登录流程同时触发时共用同一个在途请求，
    // 避免在进程重启/握手锁期间堆积几十个等待中的 control("account/read")。
    if (accountInflightRef.current) return accountInflightRef.current;
    const p = (async () => {
      try {
        const r = await api.control("account/read", undefined, 30_000);
        const a = normalizeAccount(r);
        if (mountedRef.current) setAccount(a);
        return a;
      } catch {
        return null;
      } finally {
        accountInflightRef.current = null;
      }
    })();
    accountInflightRef.current = p;
    return p;
  }, [api]);

  const [pinnedIds, setPinnedIds] = useState<string[]>([]);

  const loadPinnedIds = useCallback(async () => {
    try {
      const r = await api.get("/minimax-desktop/api/v1/preferences/pinned-items-order");
      if (mountedRef.current) setPinnedIds(extractPinnedIds(r));
    } catch {
      // 置顶偏好读取失败时保留现有置顶状态。
    }
  }, [api]);

  const loadSessions = useCallback(async () => {
    if (!mountedRef.current) return;
    setLoadingSessions(true);
    try {
      void loadPinnedIds();
      const r = await api.get("/minimax-desktop/api/v1/agent/mavis/session", { limit: 100, include_archived: true });
      const list = listFrom(r, ["sessions", "items"]).map(normalizeSession).filter((s) => s.sessionId);
      if (mountedRef.current) {
        setSessions(list);
        const nextRunning: Record<string, boolean> = {};
        for (const s of list) {
          const localActive = promptControllersRef.current.has(s.sessionId) && runningIdsRef.current[s.sessionId] === true;
          nextRunning[s.sessionId] = Boolean(s.running) || localActive;
        }
        for (const [id, v] of Object.entries(runningIdsRef.current)) {
          if (!(id in nextRunning)) nextRunning[id] = v;
        }
        runningIdsRef.current = nextRunning;
        setRunningIds(nextRunning);
      }
    } catch {
      // 后端尚未就绪时静默等待启动完成。
    } finally {
      if (mountedRef.current) setLoadingSessions(false);
    }
  }, [api, loadPinnedIds]);

  const setHistory = useCallback((sid: string, next: HistoryState) => {
    const prev = historyRef.current[sid];
    if (
      prev
      && prev.hasMore === next.hasMore
      && prev.cursor === next.cursor
      && prev.loading === next.loading
      && prev.loadedOlder === next.loadedOlder
    ) {
      return;
    }
    historyRef.current = { ...historyRef.current, [sid]: next };
    setHistoryBySession(historyRef.current);
  }, []);

  const loadMessages = useCallback(async (sid: string, forceAuthoritative = false) => {
    try {
      const r = await api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sid)}/message`, { limit: 200 });
      const serverItems = normalizeConversationMessages(listFrom(r, ["messages"]));
      if (!mountedRef.current) return;
      const o = rec(r);
      const prev = historyRef.current[sid];
      const keepHead = Boolean(prev?.loadedOlder);
      updateCache(sid, (live) => mergeServerMessages(serverItems, live, forceAuthoritative ? false : Boolean(runningIdsRef.current[sid]), { keepHead }));
      setHistory(sid, {
        hasMore: bool(o.hasMore ?? o.has_more),
        cursor: str(o.nextCursor ?? o.next_cursor) || undefined,
        loading: false,
        loadedOlder: keepHead,
      });
    } catch {
      // 会话刚被删除或运行时重启中时忽略本次刷新失败。
    }
  }, [api, setHistory, updateCache]);

  const loadOlderMessages = useCallback(async (sid: string) => {
    const h = historyRef.current[sid];
    if (!h || !h.hasMore || !h.cursor || h.loading) return;
    setHistory(sid, { ...h, loading: true });
    try {
      const r = await api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sid)}/message`, { limit: 200, before: h.cursor });
      const older = normalizeConversationMessages(listFrom(r, ["messages"]));
      const o = rec(r);
      if (!mountedRef.current) return;
      updateCache(sid, (items) => {
        const seen = new Set(items.map((m) => m.id));
        const head = older.filter((m) => !seen.has(m.id));
        return head.length > 0 ? head.concat(items) : items;
      });
      setHistory(sid, {
        hasMore: bool(o.hasMore ?? o.has_more),
        cursor: str(o.nextCursor ?? o.next_cursor) || undefined,
        loading: false,
        loadedOlder: true,
      });
    } catch {
      setHistory(sid, { ...historyRef.current[sid], loading: false });
    }
  }, [api, setHistory, updateCache]);

  /** 发送/排队/插话后立刻把用户消息放进时间线：服务端要等当前回合消费到才落库。 */
  const appendPendingUserMessage = useCallback((sid: string, p: ComposerSendPayload): string => {
    const now = Date.now();
    const msg: MessageItem = {
      id: `local-user-${now}-${Math.random().toString(36).slice(2, 8)}`,
      role: "user",
      text: p.text.trim() ? p.text : "请查看我上传的附件。",
      thinking: "",
      timestamp: now,
      toolCalls: [],
      deliverables: [],
      canFork: false,
      canRewind: false,
      pending: true,
      pendingAt: now,
      attachments: p.attachments.length > 0
        ? p.attachments.map((a) => ({
            fileName: a.fileName,
            mimeType: a.mimeType,
            filePath: a.stagedPath,
            sizeBytes: a.size,
            dataUrl: a.dataUrl,
            isImage: isImageMime(a.mimeType, a.fileName),
          }))
        : undefined,
    };
    updateCache(sid, (items) => items.concat([msg]));
    return msg.id;
  }, [updateCache]);

  const loadPermissions = useCallback(async () => {
    try {
      // V2 权限服务原生接口：列出 approvalService 的真实待审批队列（无 camel/snake 漂移）。
      const r = await api.get("/mavis/api/permission/requests");
      const list = listFrom(r, ["requests"]).map(normalizePermission).filter((p) => p.requestId);
      if (mountedRef.current) setPermissions(list);
    } catch {
      // 忽略瞬时错误，由下一次事件或轮询纠正。
    }
  }, [api]);

  const handleQuestionnaireEvent = useCallback((type: string, p: Record<string, unknown>) => {
    const reqId = str(p.requestId ?? p.request_id);
    if (type === "questionnaire.ask") {
      const req = rec(p.request);
      if (reqId) {
        const item = normalizeQuestionnaire({
          ...req,
          id: reqId,
          schema_version: req.schema_version ?? req.schemaVersion ?? 2,
          requester: {
            ...rec(req.requester),
            agent_name: str(p.agentName) || str(rec(req.requester).agentName) || str(rec(req.requester).agent_name) || "mavis",
            session_id: str(p.sessionId) || str(rec(req.requester).sessionId) || str(rec(req.requester).session_id),
          },
        });
        setQuestions((prev) => [...prev.filter((q) => q.id !== item.id), item]);
      }
      return;
    }
    if (type === "questionnaire.dismiss" || type === "questionnaire.superseded") {
      if (reqId) setQuestions((prev) => prev.filter((q) => q.id !== reqId));
      return;
    }
    if (type === "questionnaire.state") {
      const st = str(p.status).toLowerCase();
      const statusNum = typeof p.status === "number" ? p.status : -1;
      if ((statusNum >= 1) || (st && !["pending", "open"].includes(st))) {
        if (reqId) setQuestions((prev) => prev.filter((q) => q.id !== reqId));
      }
    }
  }, []);

  const loadPermissionOptions = useCallback(async () => {
    try {
      const [m, opts] = await Promise.all([
        api.get("/minimax-desktop/api/v1/permission/mode"),
        api.get("/mavis/api/config/permission-mode-options").catch(() => ({})),
      ]);
      const mode = str(rec(m).mode, "auto");
      const rawOpts = listFrom(opts, ["options"]);
      const mapped = rawOpts.map((o) => {
        const value = str(o.value, "auto");
        return { value, label: PERMISSION_LABELS[value] ?? str(o.label_i18n ?? o.label, value) };
      }).filter((o) => o.value);
      if (mountedRef.current) {
        setPermissionMode(mode);
        if (mapped.length > 0) setPermissionOptions(mapped);
      }
    } catch {
      // 使用默认权限选项。
    }
  }, [api]);

  const bootstrapAfterStart = useCallback(() => {
    void loadAccount();
    void loadModels();
    void loadProviders();
    void loadPanelAccounts();
    void loadSessions();
    void loadPermissionOptions();
    void loadPermissions();
  }, [loadAccount, loadModels, loadProviders, loadPanelAccounts, loadSessions, loadPermissionOptions, loadPermissions]);

  const startRuntime = useCallback(async (region?: string) => {
    setStartError("");
    setPhase("starting");
    try {
      const s = normalizeStatusAndCache(await api.start(region));
      if (!s.running) throw new Error("后端进程未能保持运行，请查看日志");
      const pidChanged = bootstrappedPidRef.current !== s.pid;
      bootstrappedPidRef.current = s.pid;
      setPhase("ready");
      if (pidChanged) bootstrapAfterStart();
    } catch (e) {
      const msg = (e as Error).message || String(e);
      setStartError(msg);
      setPhase("error");
      throw e;
    }
  }, [api, bootstrapAfterStart, normalizeStatusAndCache]);

  // 初次挂载：探测后端进程，未运行则自动拉起。StrictMode 下通过 ref 与后端幂等锁防双开。
  useEffect(() => {
    mountedRef.current = true;
    autoStartedRef.current = false;
    void (async () => {
      try {
        const s = normalizeStatusAndCache(await api.status());
        if (s.running) {
          bootstrappedPidRef.current = s.pid;
          setPhase("ready");
          bootstrapAfterStart();
        } else if (!autoStartedRef.current) {
          autoStartedRef.current = true;
          try {
            await startRuntime(s.region);
          } catch {
            // startError 已写入界面。
          }
        }
      } catch (e) {
        setStartError((e as Error).message);
        setPhase("error");
      }
    })();
    return () => {
      mountedRef.current = false;
      phaseRef.current = "stopped";
      eventAbortRef.current?.abort();
      promptControllersRef.current.forEach((c) => c.abort());
      promptControllersRef.current.clear();
      if (sessionsTimerRef.current) window.clearTimeout(sessionsTimerRef.current);
    };
    // 仅随实例切换初始化一次。
  }, [instanceId]);

  // 独立于 phase 的生命周期对账轮询（3s）：即使页面曾进入 stopped 关闭 SSE/业务轮询，
  // 也能感知后端被「重新启动」、登录/接口请求自动拉起或外部重启，按真实 pid 恢复 ready 与初始化；
  // 只读 status，绝不主动拉起进程，因此手动停止后不会被它自动拉活。
  useEffect(() => {
    let disposed = false;
    const tick = async () => {
      try {
        const s = normalizeStatusAndCache(await api.status());
        if (disposed || !mountedRef.current) return;
        if (s.running) {
          const pidChanged = bootstrappedPidRef.current !== s.pid;
          if (pidChanged) bootstrappedPidRef.current = s.pid;
          if (phaseRef.current !== "ready") {
            setStartError("");
            setPhase("ready");
          }
          if (pidChanged) bootstrapAfterStart();
        } else if (phaseRef.current === "ready") {
          bootstrappedPidRef.current = 0;
          setPhase("stopped");
        }
      } catch {
        // 状态接口暂不可达时维持当前 phase。
      }
    };
    const timer = window.setInterval(() => { void tick(); }, 3000);
    void tick();
    return () => {
      disposed = true;
      window.clearInterval(timer);
    };
  }, [api, bootstrapAfterStart, normalizeStatusAndCache]);

  // 获取实例显示名称（面板品牌实例列表）。
  useEffect(() => {
    void fetch(withBase("/api/brands/minimax/instances"), { credentials: "same-origin" })
      .then((r) => (r.ok ? r.json() : null))
      .then((data) => {
        const list = Array.isArray(data) ? data : listFrom(data, ["instances"]);
        const found = list.map(rec).find((i) => str(i.id) === instanceId);
        if (found && mountedRef.current) setInstanceName(str(found.name, "MiniMax Code"));
      })
      .catch(() => {});
  }, [instanceId]);

  const setSendError = useCallback((sid: string, message: string) => {
    setSendErrorBySession((prev) => {
      if (!message) {
        if (!(sid in prev)) return prev;
        const next = { ...prev };
        delete next[sid];
        return next;
      }
      if (prev[sid] === message) return prev;
      return { ...prev, [sid]: message };
    });
  }, []);

  const setRecovering = useCallback((sid: string, value: boolean) => {
    setRecoveringBySession((prev) => (Boolean(prev[sid]) === value ? prev : { ...prev, [sid]: value }));
  }, []);

  const refreshQueue = useCallback(async (sid: string): Promise<QueueSnapshotView | null> => {
    if (!sid) return null;
    try {
      const r = await api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sid)}/queue`);
      const snap = parseQueueSnapshot(r);
      queueBySessionRef.current = { ...queueBySessionRef.current, [sid]: snap };
      if (mountedRef.current) setQueueBySession(queueBySessionRef.current);
      return snap;
    } catch {
      return null;
    }
  }, [api]);

  const reconcileDisconnectedTurn = useCallback((sid: string) => {
    const delays = [1500, 4000, 10000];
    delays.forEach((ms, idx) => {
      window.setTimeout(() => {
        void (async () => {
          try {
            const r = await api.get("/minimax-desktop/api/v1/agent/mavis/session", { limit: 100, include_archived: true });
            const running = readSessionRunning(r, sid);
            if (running === false || (idx === delays.length - 1 && running !== true)) {
              markRunning(sid, false);
              setRecovering(sid, false);
              void loadMessages(sid, true);
              void refreshQueue(sid);
            } else {
              void loadMessages(sid);
            }
          } catch {
            if (idx === delays.length - 1) {
              markRunning(sid, false);
              setRecovering(sid, false);
              void loadMessages(sid, true);
            }
          }
        })();
      }, ms);
    });
  }, [api, loadMessages, markRunning, refreshQueue, setRecovering]);

  // 切换会话时加载该会话的消息与队列快照；草稿保留在 drafts 内。
  useEffect(() => {
    if (activeSessionId) {
      void loadMessages(activeSessionId);
      void refreshQueue(activeSessionId);
    }
  }, [activeSessionId, loadMessages, refreshQueue]);

  // 全局事件流（带重连与退避）+ 6 秒兜底轮询。
  useEffect(() => {
    if (phase !== "ready") return;
    const controller = new AbortController();
    eventAbortRef.current = controller;
    const scope = `hdsl-mm-${Math.random().toString(36).slice(2, 10)}`;

    const handleEvent = (type: string, p: Record<string, unknown>) => {
      const sid = str(p.session_id ?? p.sessionId);
      switch (type) {
        case "session.start":
          if (sid) {
            markRunning(sid, true);
            setSendError(sid, "");
            setRecovering(sid, false);
            void refreshQueue(sid);
          }
          break;
        case "session.finish":
        case "session.abort":
        case "session.error": {
          if (sid) {
            markRunning(sid, false);
            setRecovering(sid, false);
            window.setTimeout(() => {
              void loadMessages(sid, true);
              void refreshQueue(sid);
              if (type === "session.error") void loadPermissions();
            }, 250);
          }
          if (type === "session.error") {
            const errMsg = str(p.error, "模型调用出错");
            if (errMsg) {
              if (sid) setSendError(sid, errMsg);
              toast("error", errMsg.slice(0, 240));
            }
          }
          scheduleSessionsReload();
          break;
        }
        case "permission.ask":
        case "permission.resolved":
          void loadPermissions();
          break;
        case "questionnaire.ask":
        case "questionnaire.state":
        case "questionnaire.dismiss":
        case "questionnaire.superseded":
          handleQuestionnaireEvent(type, p);
          break;
        case "session.created":
        case "session.deleted":
        case "session.title_updated":
        case "session.pinned_updated":
        case "session.visibility_updated":
        case "session.workspace_updated":
        case "session.interaction_mode.changed":
        case "sidebar.changed":
          scheduleSessionsReload();
          break;
        case "session.model_updated":
          scheduleSessionsReload();
          void loadModels();
          break;
        default:
          if (sid && type.toLowerCase().includes("queue")) void refreshQueue(sid);
          break;
      }
    };

    const scheduleSessionsReload = () => {
      if (sessionsTimerRef.current) window.clearTimeout(sessionsTimerRef.current);
      sessionsTimerRef.current = window.setTimeout(() => { void loadSessions(); }, 400);
    };

    const handleRaw = (raw: string) => {
      let frame: Record<string, unknown>;
      try {
        frame = rec(JSON.parse(raw));
      } catch {
        return;
      }
      if (frame.kind === "heartbeat") return;
      const pj = frame.payload_json ?? frame.payloadJson;
      let payload: Record<string, unknown> = {};
      if (typeof pj === "string") {
        try {
          payload = rec(JSON.parse(pj));
        } catch {
          return;
        }
      } else if (pj && typeof pj === "object") {
        payload = rec(pj);
      } else {
        payload = rec(frame.payload);
      }
      const type = str(frame.type);
      if (type) handleEvent(type, payload);
    };

    void (async () => {
      let backoff = 1200;
      while (!controller.signal.aborted) {
        try {
          await api.streamSse(
            "GET",
            "/minimax-desktop/api/v1/events",
            undefined,
            { _mavis_stream_scope: scope },
            controller.signal,
            handleRaw,
          );
          backoff = 1200;
        } catch (e) {
          if (controller.signal.aborted) break;
          if ((e as Error).name === "AbortError") break;
        }
        if (controller.signal.aborted) break;
        await new Promise((r) => window.setTimeout(r, backoff));
        backoff = Math.min(10000, backoff * 1.6);
      }
    })();

    const pollTimer = window.setInterval(() => {
      if (controller.signal.aborted) return;
      void (async () => {
        try {
          const s = normalizeStatusAndCache(await api.status());
          if (!s.running) {
            setPhase("stopped");
            return;
          }
        } catch {
          return;
        }
        void loadAccount();
        void loadPermissions();
        const active = activeIdRef.current;
        if (active && runningIdsRef.current[active]) {
          void loadMessages(active);
        }
        if (active && (runningIdsRef.current[active] || (queueBySessionRef.current[active]?.items.length ?? 0) > 0)) {
          void refreshQueue(active);
        }
      })();
    }, 2500);

    return () => {
      controller.abort();
      if (eventAbortRef.current === controller) eventAbortRef.current = null;
      window.clearInterval(pollTimer);
    };
  }, [phase, api, loadAccount, loadModels, loadPermissions, loadSessions, loadMessages, markRunning, normalizeStatusAndCache, handleQuestionnaireEvent, refreshQueue, setSendError, setRecovering]);


  const [sessionPicks, setSessionPicks] = useState<Record<string, { providerId: string; modelId: string; displayName: string }>>(
    () => readSessionPicks(instanceId),
  );
  useEffect(() => { setSessionPicks(readSessionPicks(instanceId)); }, [instanceId]);

  const activeSession = useMemo(
    () => sessions.find((s) => s.sessionId === activeSessionId) ?? null,
    [sessions, activeSessionId],
  );

  // 模型按钮显示优先级：本会话刚选模型 > 会话自身 effective_model > 全局默认 selected。
  const currentModel = useMemo(() => {
    if (activeSessionId && sessionPicks[activeSessionId]) {
      const p = sessionPicks[activeSessionId];
      const found = models.find((m) => m.providerId === p.providerId && m.modelId === p.modelId);
      if (found) return found;
      return {
        providerId: p.providerId,
        modelId: p.modelId,
        displayName: p.displayName || p.modelId,
        providerName: "",
        providerKind: "",
        providerSource: "",
        configurationSource: "",
        selected: false,
        variant: "",
        supportedVariants: [],
        effortOptions: [],
        thinkingMode: "",
        thinkingDefaultValue: "",
        defaultEffort: "",
        contextLimit: 0,
        maxOutputTokens: 0,
        contextWindowOptions: [],
        contextWindowOptionHints: {},
        contextWindowOptionBadges: {},
        contextWindowOptionTooltips: {},
        defaultContextLimit: 0,
        advisorRecommended: false,
        imageInput: false,
        enabled: true,
      };
    }
    if (activeSession?.effectiveModel) {
      const eff = activeSession.effectiveModel;
      const found = models.find((m) => m.modelId === eff || `${m.providerId}/${m.modelId}` === eff || eff.endsWith("/" + m.modelId));
      if (found) return found;
    }
    return models.find((m) => m.selected) ?? models.find((m) => m.enabled) ?? models[0] ?? null;
  }, [models, activeSessionId, sessionPicks, activeSession]);

  const messages = activeSessionId ? cache[activeSessionId] ?? [] : [];
  const isRunning = activeSessionId ? Boolean(runningIds[activeSessionId]) : false;

  // 区服切换、重启、停止、打开终端都会动整个后端进程：任何会话还在跑时一律禁止，
  // 否则会把正在输出的回合打断（终端 TUI 就是这样把网页后端停掉的）。
  const anyRunning = useMemo(() => Object.values(runningIds).some(Boolean), [runningIds]);

  const blockIfRunning = useCallback((action: string): boolean => {
    const busy = Object.values(runningIdsRef.current).some(Boolean) || promptControllersRef.current.size > 0;
    if (!busy) return false;
    toast("info", `有会话正在执行任务，请等当前回合结束（或先点停止）后再${action}`);
    return true;
  }, []);

  const panelModelGroups = useMemo(
    () => buildPanelPickerGroups(panelAccounts, chatAccounts),
    [panelAccounts, chatAccounts],
  );
  const linkedPanelMap = useMemo(
    () => linkedProviderIdMap(panelAccounts, providers, panelLinks),
    [panelAccounts, providers, panelLinks],
  );
  const activePanelSel = useMemo(
    () => activePanelSelection(panelModelGroups, currentModel?.providerId, currentModel?.modelId, linkedPanelMap),
    [panelModelGroups, currentModel, linkedPanelMap],
  );

  const contextSnapshot = useMemo(() => {
    const snap = snapshotFromMessages(messages, currentModel?.contextLimit);
    if (snap) return snap;
    // 兼容未挂 context_usage 的旧消息：退而用最后一次输入 token 估算（弹层里标明「输入估算」）。
    for (let i = messages.length - 1; i >= 0; i--) {
      const m = messages[i];
      if (m.usage?.inputTokens && (m.usage.contextWindow || currentModel?.contextLimit)) {
        return {
          usedTokens: m.usage.inputTokens,
          contextWindowTokens: m.usage.contextWindow || currentModel?.contextLimit || 0,
          source: "FALLBACK_INPUT",
          components: [],
        };
      }
    }
    return null;
  }, [messages, currentModel]);

  const modelSelectionBody = useCallback((): Record<string, unknown> | undefined => {
    if (!currentModel) return undefined;
    // 带上本地记住的思考档位（发送/排队都走这里），variant 非空时也照常带上。
    return {
      provider_id: currentModel.providerId,
      model_id: currentModel.modelId,
      ...selectionThinkingBody(currentModel),
    };
  }, [currentModel]);

  const attachmentsToUpstream = (p: ComposerSendPayload): Record<string, unknown>[] | undefined =>
    attachmentsToUpstreamPayload(p.attachments);

  const removeBubble = useCallback((sid: string, id?: string) => {
    if (id) updateCache(sid, (items) => items.filter((m) => m.id !== id));
  }, [updateCache]);

  const saveDraftKey = useCallback((key: string, text: string) => {
    setDrafts((prev) => {
      const next = { ...prev };
      if (text) next[key] = text;
      else delete next[key];
      writeDrafts(instanceId, next);
      return next;
    });
  }, [instanceId]);

  const enqueueIntoQueue = useCallback(async (sid: string, input: { content: string; attachments?: Record<string, unknown>[] }) => {
    await api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(sid)}/queue`, enqueueBody({
      content: input.content || "请查看我上传的附件。",
      model: modelSelectionBody(),
      attachments: input.attachments,
      clientRequestId: makeClientRequestId(),
    }));
    await refreshQueue(sid);
  }, [api, modelSelectionBody, refreshQueue]);

  type TurnSubmitOutcome = { kind: "accepted" } | { kind: "queued" } | { kind: "paused" } | { kind: "failed"; message: string };

  // 发起一次 SendMessage 流：第一帧到达（服务端 open marker / 已受理）即视为回合建立并返回 accepted；
  // 建流前失败（409 队列暂停 / 忙 / 压缩中、网络或 HTTP 错误）绝不静默重试，分类交回上层处理。
  const requestTurn = useCallback((sid: string, body: Record<string, unknown>, pendingId?: string): Promise<TurnSubmitOutcome> => {
    const openStream = (): Promise<{ kind: "accepted" }> => new Promise((resolve, reject) => {
      const controller = new AbortController();
      promptControllersRef.current.set(sid, controller);
      let admitted = false;
      let sawDone = false;
      let terminalReceived = false;
      let queueFallback = false;
      let turnError = "";

      const afterAdmittedEnd = () => {
        if (controller.signal.aborted) {
          void loadMessages(sid, true);
        } else if (turnError) {
          setSendError(sid, turnError);
          toast("error", turnError.slice(0, 200));
          void loadMessages(sid, true);
        } else if (!sawDone && !terminalReceived) {
          // Java 桥在底层流异常中断时也只会正常结束 HTTP 200：没有 [DONE] 或终态帧不能当完成。
          setRecovering(sid, true);
          void loadMessages(sid);
          reconcileDisconnectedTurn(sid);
        } else {
          void loadMessages(sid, true);
        }
        if (queueFallback) void refreshQueue(sid);
      };

      void (async () => {
        try {
          await api.streamSse(
            "POST",
            `/minimax-desktop/api/v1/session/${encodeURIComponent(sid)}/message`,
            body,
            { _mavis_stream_scope: `turn-${Date.now()}-${Math.random().toString(36).slice(2, 7)}` },
            controller.signal,
            (raw) => {
              if (!admitted) {
                admitted = true;
                markRunning(sid, true);
                resolve({ kind: "accepted" });
              }
              const action = interpretSseData(raw);
              if (action.kind === "chunk") {
                updateCache(sid, (items) => applyStreamChunk(items, action.chunk));
              } else if (action.kind === "complete") {
                updateCache(sid, (items) => applyCompleteMessage(items, action.message));
              } else if (action.kind === "status") {
                if (action.errorMessage !== undefined || action.errorCode !== undefined) {
                  const friendly = describeTurnError({
                    message: action.errorMessage,
                    errorDetail: action.errorDetail,
                    errorCode: action.errorCode,
                    errorSource: action.errorSource,
                  });
                  if (friendly) turnError = friendly;
                }
                if (!action.running) {
                  terminalReceived = true;
                  markRunning(sid, false);
                } else {
                  markRunning(sid, true);
                }
              } else if (action.kind === "queue-fallback") {
                queueFallback = true;
                removeBubble(sid, pendingId);
                toast("info", "当前回合无法直接接收，消息已转入执行队列");
                void refreshQueue(sid);
              } else if (action.kind === "done") {
                sawDone = true;
                markRunning(sid, false);
              }
            },
          );
          if (!admitted) {
            reject(new MinimaxApiError(0, "后端未返回任何执行流数据，消息未被接收", "empty_stream"));
            return;
          }
          afterAdmittedEnd();
        } catch (e) {
          if (!admitted) {
            reject(e);
            return;
          }
          if (!controller.signal.aborted) afterAdmittedEnd();
        } finally {
          if (promptControllersRef.current.get(sid) === controller) {
            promptControllersRef.current.delete(sid);
          }
          if (admitted && (sawDone || terminalReceived || controller.signal.aborted)) {
            markRunning(sid, false);
          }
          void loadSessions();
          void loadModels();
          void loadPermissions();
        }
      })();
    });

    return openStream().catch(async (e: unknown): Promise<TurnSubmitOutcome> => {
      if ((e as Error)?.name === "AbortError") return { kind: "failed", message: "" };
      const status = e instanceof MinimaxApiError ? e.status : undefined;
      const code = (e instanceof MinimaxApiError && e.code) ? e.code : extractErrorKey(e);
      const msg = (e as Error)?.message || String(e);
      const action = classifyAdmissionFailure(status, code, msg);
      if (action === "queue") {
        try {
          const attachments = Array.isArray(body.attachments) ? (body.attachments as Record<string, unknown>[]) : undefined;
          await enqueueIntoQueue(sid, { content: str(body.content), attachments });
          removeBubble(sid, pendingId);
          return { kind: "queued" };
        } catch (qe) {
          return { kind: "failed", message: `直接发送被拒且排队失败：${(qe as Error).message || msg}` };
        }
      }
      if (action === "paused-prompt") return { kind: "paused" };
      return { kind: "failed", message: friendlyAdmissionError(status, code, msg) };
    });
  }, [api, enqueueIntoQueue, loadMessages, loadModels, loadPermissions, loadSessions, markRunning, reconcileDisconnectedTurn, refreshQueue, removeBubble, setRecovering, setSendError, updateCache]);

  const ensureServerReady = useCallback(async () => {
    if (phaseRef.current === "ready") return true;
    await startRuntime();
    return true;
  }, [startRuntime]);

  const handleSend = async (p: ComposerSendPayload): Promise<boolean> => {
    if (sendingRef.current) return false;
    sendingRef.current = true;
    setSending(true);
    try {
      await ensureServerReady();
      let sid = activeSessionId;
      let createdSession = false;
      if (!sid) {
        const ws = (draftWorkspace || serverStatus?.workspace || "").trim();
        if (!ws) {
          toast("error", "请先填写工作目录");
          return false;
        }
        const created = rec(await api.post("/minimax-desktop/api/v1/agent/mavis/session", {
          workspace_dir: ws,
          title: (p.text.trim() || "新任务").slice(0, 40),
          permission_mode: permissionMode,
        }));
        sid = str(created.session_id ?? created.sessionId ?? rec(created.session).session_id);
        if (!sid) throw new Error("创建会话未返回 session_id");
        createdSession = true;
        setActiveSessionId(sid);
        void loadSessions();
        // 草稿态（还没有 session_id）时 models/select 在后端只改默认模型、会丢 thinking.effort；
        // 建好会话后带 session_id 补写一次，把选好的思考档位写进新会话。
        const picked = modelSelectionBody();
        if (picked && picked.thinking !== undefined) {
          try {
            await api.post("/minimax-desktop/api/v1/models/select", {
              provider_id: picked.provider_id,
              model_id: picked.model_id,
              session_id: sid,
              replace_selection: true,
              ...(picked.variant !== undefined ? { variant: picked.variant } : {}),
              thinking: picked.thinking,
            });
          } catch {
            // 失败不阻断发送：发送体 body.model 里也带了同样的思考参数。
          }
        }
      }
      const content = p.text.trim() ? p.text : "请查看我上传的附件。";
      const body: Record<string, unknown> = {
        content,
        permission_mode: permissionMode,
      };
      const model = modelSelectionBody();
      if (model) body.model = model;
      const attachments = attachmentsToUpstream(p);
      if (attachments) body.attachments = attachments;

      setSendError(sid, "");

      // 对齐上游 admission：已知当前会话有活动回合时直接走队列，不再拿 /message 撞 409。
      if (runningIdsRef.current[sid] || promptControllersRef.current.has(sid)) {
        try {
          await enqueueIntoQueue(sid, { content, attachments });
          toast("info", "当前回合执行中，已加入执行队列");
          return true;
        } catch (qe) {
          const msg = "加入队列失败：" + ((qe as Error).message || "未知错误");
          setSendError(sid, msg);
          toast("error", msg.slice(0, 180));
          if (createdSession) saveDraftKey(sid, p.text);
          return false;
        }
      }

      const pendingId = appendPendingUserMessage(sid, { ...p, text: content });
      const outcome = await requestTurn(sid, body, pendingId);
      if (outcome.kind === "accepted") return true;
      if (outcome.kind === "queued") {
        toast("info", "当前回合尚未结束，已加入执行队列");
        return true;
      }
      removeBubble(sid, pendingId);
      if (outcome.kind === "paused") {
        setPausedPrompt({ sessionId: sid, body, payload: { ...p, text: content } });
        if (createdSession) saveDraftKey(sid, p.text);
        return false;
      }
      if (outcome.message) {
        setSendError(sid, outcome.message);
        toast("error", outcome.message.slice(0, 180));
      }
      if (createdSession) saveDraftKey(sid, p.text);
      return false;
    } catch (e) {
      toast("error", (e as Error).message || "发送失败");
      return false;
    } finally {
      sendingRef.current = false;
      setSending(false);
    }
  };

  const resolvePausedPrompt = async (choice: "keep" | "clear") => {
    const pp = pausedPrompt;
    if (!pp || pausedChoiceBusy) return;
    setPausedChoiceBusy(true);
    sendingRef.current = true;
    setSending(true);
    setPausedPrompt(null);
    setSendError(pp.sessionId, "");
    const body = { ...pp.body, ...pausedQueueBody(choice) };
    const pendingId = appendPendingUserMessage(pp.sessionId, pp.payload);
    try {
      const outcome = await requestTurn(pp.sessionId, body, pendingId);
      if (outcome.kind === "accepted" || outcome.kind === "queued") {
        saveDraftKey(pp.sessionId, "");
        setComposerClearToken((t) => t + 1);
        if (outcome.kind === "queued") toast("info", "已加入执行队列");
        return;
      }
      removeBubble(pp.sessionId, pendingId);
      if (outcome.kind === "paused") {
        setPausedPrompt(pp);
      } else if (outcome.message) {
        setSendError(pp.sessionId, outcome.message);
        toast("error", outcome.message.slice(0, 180));
      }
    } finally {
      setPausedChoiceBusy(false);
      sendingRef.current = false;
      setSending(false);
    }
  };

  const handleQueue = async (p: ComposerSendPayload): Promise<boolean> => {
    if (!activeSessionId) return false;
    try {
      await enqueueIntoQueue(activeSessionId, {
        content: p.text.trim() ? p.text : "请查看我上传的附件。",
        attachments: attachmentsToUpstream(p),
      });
      toast("info", "已加入执行队列");
      return true;
    } catch (e) {
      const msg = "排队失败：" + ((e as Error).message || "未知错误");
      setSendError(activeSessionId, msg);
      toast("error", msg);
      return false;
    }
  };

  const handleSteer = async (p: ComposerSendPayload): Promise<boolean> => {
    if (!activeSessionId) return false;
    const content = p.text.trim() ? p.text : "请查看我上传的附件。";
    try {
      const q = await api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(activeSessionId)}/queue`, enqueueBody({
        content,
        model: modelSelectionBody(),
        attachments: attachmentsToUpstream(p),
        clientRequestId: makeClientRequestId(),
      }));
      const itemId = str(rec(q).item_id ?? rec(q).itemId);
      if (itemId) {
        try {
          await api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(activeSessionId)}/steer`, { queue_item_id: itemId });
          toast("info", "已插话给当前任务");
        } catch {
          toast("info", "已加入队列（插话未立即生效，将在回合间隙执行）");
        }
      } else {
        toast("info", "已加入执行队列");
      }
      await refreshQueue(activeSessionId);
      return true;
    } catch (e) {
      const msg = "发送失败：" + ((e as Error).message || "未知错误");
      setSendError(activeSessionId, msg);
      toast("error", msg);
      return false;
    }
  };

  const handleStop = () => {
    if (!activeSessionId) return;
    const sid = activeSessionId;
    void (async () => {
      try {
        await api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(sid)}/abort`, {});
        // 本地同时断开该会话的 SendMessage 消费流（服务端回合状态仍由 abort 接口终止）。
        promptControllersRef.current.get(sid)?.abort();
        markRunning(sid, false);
        window.setTimeout(() => {
          void loadMessages(sid, true);
          void refreshQueue(sid);
        }, 300);
        toast("info", "已发送停止指令（队列如有剩余项会暂停，可在发送下条消息时继续）");
      } catch (e) {
        toast("error", (e as Error).message);
      }
    })();
  };

  // 真正压缩上下文走 /request-compaction（对应官方 /compact）。
  // 切勿调用 /session/:id/compress：该路由在上游实现为 setArchived（归档会话并移除置顶），并非压缩！
  const handleCompress = () => {
    const sid = activeSessionId;
    if (!sid) {
      toast("info", "请先进入一个已有会话再压缩上下文");
      return;
    }
    if (compressingRef.current) {
      toast("info", "正在压缩上下文中，请稍候，不要重复提交");
      return;
    }
    if (runningIdsRef.current[sid]) {
      toast("info", "会话正在执行任务，请等当前回合结束或先点停止后再压缩");
      return;
    }
    const agentName = encodeURIComponent(activeSession?.agentName || "mavis");
    compressingRef.current = true;
    setCompressing(true);
    toast("info", "已开始压缩上下文，请稍候…");

    void (async () => {
      try {
        const r = rec(await api.post(
          `/minimax-desktop/api/v1/agent/${agentName}/session/${encodeURIComponent(sid)}/request-compaction`,
          { reason: "ui_request" },
        ));
        const rawBefore = r.tokens_before ?? r.tokensBefore;
        const rawAfter = r.tokens_after ?? r.tokensAfter;
        const tokensBefore = typeof rawBefore === "number" && Number.isFinite(rawBefore) ? rawBefore : undefined;
        const tokensAfter = typeof rawAfter === "number" && Number.isFinite(rawAfter) ? rawAfter : undefined;
        const rawMb = r.messages_before ?? r.messagesBefore;
        const rawMa = r.messages_after ?? r.messagesAfter;
        setLastCompactionBySession((prev) => ({
          ...prev,
          [sid]: {
            tokensBefore,
            tokensAfter,
            messagesBefore: typeof rawMb === "number" ? rawMb : undefined,
            messagesAfter: typeof rawMa === "number" ? rawMa : undefined,
            atMs: Date.now(),
          },
        }));
        // 先用压缩返回的 tokens_after 即时更新本地占用显示，再用服务端落库快照覆盖。
        if (tokensAfter !== undefined) {
          updateCache(sid, (items) => {
            const next = items.slice();
            for (let i = next.length - 1; i >= 0; i--) {
              if (next[i].role !== "user") {
                next[i] = { ...next[i], contextUsed: tokensAfter };
                break;
              }
            }
            return next;
          });
        }
        if (tokensBefore !== undefined && tokensAfter !== undefined) {
          toast("success", `上下文压缩完成：${formatTokenCount(tokensBefore)} → ${formatTokenCount(tokensAfter)} tokens`);
        } else {
          toast("success", "上下文压缩完成");
        }
        await loadMessages(sid, true);
        void loadSessions();
      } catch (e) {
        const err = e as Error;
        const info = classifyCompactionError(
          e instanceof MinimaxApiError ? e.status : undefined,
          e instanceof MinimaxApiError ? e.code : undefined,
          err?.message || String(e),
        );
        if (info.kind === "error") toast("error", info.message);
        else toast("info", info.message);
        if (info.kind === "compacting" || info.kind === "timeout") {
          void loadMessages(sid, true);
        }
      } finally {
        compressingRef.current = false;
        setCompressing(false);
      }
    })();
  };

  const handleRefreshContext = useCallback(async () => {
    if (!activeSessionId) return;
    await loadMessages(activeSessionId, true);
  }, [activeSessionId, loadMessages]);

  const handleSelectModel = async (m: ModelInfo, extra?: Record<string, unknown>) => {
    try {
      await ensureServerReady();
      const body: Record<string, unknown> = {
        provider_id: m.providerId,
        model_id: m.modelId,
        replace_selection: true,
      };
      if (activeSessionId) body.session_id = activeSessionId;
      if (extra) Object.assign(body, extra);
      else if (m.variant) body.variant = m.variant;
      await api.post("/minimax-desktop/api/v1/models/select", body);
      if (activeSessionId) {
        const sid = activeSessionId;
        setSessionPicks((prev) => {
          const next = { ...prev, [sid]: { providerId: m.providerId, modelId: m.modelId, displayName: m.displayName || m.modelId } };
          writeSessionPicks(instanceId, next);
          return next;
        });
      }
      await loadModels();
    } catch (e) {
      toast("error", "切换模型失败：" + (e as Error).message);
      throw e;
    }
  };

  /** 官方上下文窗口档位：写入模型级配置后重新拉模型列表。 */
  const handleSelectContextLimit = async (m: ModelInfo, limit: number) => {
    if (m.providerId !== "minimax") {
      toast("info", "当前供应商不支持切换上下文窗口档位");
      return;
    }
    try {
      await ensureServerReady();
      await api.post(
        `/minimax-desktop/api/v1/model-providers/minimax/models/${encodeURIComponent(m.modelId)}/context/update`,
        { context_limit: limit, expected_context_limit: m.contextLimit },
      );
      await loadModels();
      toast("success", `上下文窗口已切换为 ${formatContextWindowLabel(limit)}`);
    } catch (e) {
      toast("error", "切换上下文窗口失败：" + (e as Error).message);
    }
  };

  const handlePermissionMode = async (mode: string) => {
    const prev = permissionMode;
    setPermissionMode(mode);
    try {
      await api.put("/minimax-desktop/api/v1/permission/mode", { mode });
    } catch (e) {
      setPermissionMode(prev);
      toast("error", "权限模式切换失败：" + (e as Error).message);
    }
  };

  // ---------------- 会话侧栏操作 ----------------

  const handleRename = async (s: SessionItem, title: string) => {
    try {
      await api.patch(`/minimax-desktop/api/v1/session/${encodeURIComponent(s.sessionId)}`, { title });
      void loadSessions();
    } catch (e) {
      toast("error", "重命名失败：" + (e as Error).message);
      throw e;
    }
  };

  const handleDelete = async (s: SessionItem) => {
    try {
      await api.del(`/minimax-desktop/api/v1/session/${encodeURIComponent(s.sessionId)}`);
      promptControllersRef.current.get(s.sessionId)?.abort();
      if (activeSessionId === s.sessionId) setActiveSessionId(null);
      setSessions((prev) => prev.filter((x) => x.sessionId !== s.sessionId));
      toast("info", "会话已删除");
    } catch (e) {
      toast("error", "删除会话失败：" + (e as Error).message);
      throw e;
    }
  };

  const handleArchive = async (s: SessionItem, archived: boolean) => {
    try {
      await api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(s.sessionId)}/archive`, { archived });
      void loadSessions();
      if (archived && activeSessionId === s.sessionId) setActiveSessionId(null);
    } catch (e) {
      toast("error", (e as Error).message);
    }
  };

  const handlePin = async (s: SessionItem) => {
    const nextPinned = !s.pinned;
    const prevIds = pinnedIds;
    setPinnedIds(nextPinned ? [...prevIds.filter((id) => id !== s.sessionId), s.sessionId] : prevIds.filter((id) => id !== s.sessionId));
    try {
      const r = await api.post("/minimax-desktop/api/v1/pin/session", { session_id: s.sessionId, pinned: nextPinned });
      const items = rec(r).items;
      if (Array.isArray(items)) setPinnedIds(extractPinnedIds(r));
      else void loadPinnedIds();
    } catch (e) {
      setPinnedIds(prevIds);
      toast("error", (e as Error).message);
    }
  };

  const handleForkSession = async (s: SessionItem) => {
    try {
      const r = rec(await api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(s.sessionId)}/fork`, {}));
      const newId = str(r.session_id ?? r.sessionId ?? rec(r.session).session_id);
      await loadSessions();
      if (newId) setActiveSessionId(newId);
      toast("success", "已创建分叉会话");
    } catch (e) {
      toast("error", "分叉失败：" + (e as Error).message);
    }
  };

  const handleForkMessage = (m: MessageItem) => {
    if (!activeSessionId) return;
    void api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(activeSessionId)}/fork`, { assistant_message_id: m.id })
      .then(async (raw) => {
        const r = rec(raw);
        const newId = str(r.session_id ?? r.sessionId ?? rec(r.session).session_id);
        await loadSessions();
        if (newId) setActiveSessionId(newId);
        toast("success", "已从该回复分叉新会话");
      })
      .catch((e: Error) => toast("error", "分叉失败：" + e.message));
  };

  const handleRewindConfirm = () => {
    if (!activeSessionId || !rewindTarget) return;
    void api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(activeSessionId)}/rewind`, {
      user_message_id: rewindTarget.id,
      rewind_turn_diff: false,
    }).then(() => {
      toast("info", "对话已回退到该消息前（工作区文件未改动）");
      setRewindTarget(null);
      markRunning(activeSessionId, false);
      void loadMessages(activeSessionId, true);
    }).catch((e: Error) => toast("error", "回退失败：" + e.message));
  };

  // ---------------- 审批与问卷 ----------------

  const handlePermissionReply = async (p: PermissionItem, reply: 0 | 1 | 2): Promise<boolean> => {
    try {
      const decision = reply === 0 ? "allowOnce" : reply === 1 ? "allowAlways" : "deny";
      const r = rec(await api.post("/mavis/api/permission/batch-reply", {
        decision,
        requestIds: [p.requestId],
      }));
      const processed = Array.isArray(r.processed) ? r.processed.map(String) : [];
      if (!processed.includes(p.requestId)) {
        toast("info", "该审批请求已处理或已失效");
        void loadPermissions();
        return false;
      }
      setPermissions((prev) => prev.filter((x) => x.requestId !== p.requestId));
      return true;
    } catch (e) {
      toast("error", "权限回复失败：" + (e as Error).message);
      return false;
    }
  };

  const handleQuestionReply = async (q: QuestionItem, answers: Array<Record<string, unknown>>): Promise<boolean> => {
    try {
      const agentName = encodeURIComponent(q.agentName || "mavis");
      const r = await api.post(
        `/minimax-desktop/api/v1/agent/${agentName}/questionnaire/${encodeURIComponent(q.id)}/reply`,
        { schema_version: q.schemaVersion, answers, submitted_at: Date.now() },
      );
      if (rec(r).ok === false) return false;
      setQuestions((prev) => prev.filter((x) => x.id !== q.id));
      return true;
    } catch (e) {
      toast("error", "提交回答失败：" + (e as Error).message);
      return false;
    }
  };

  const handleQuestionDismiss = async (q: QuestionItem) => {
    try {
      const agentName = encodeURIComponent(q.agentName || "mavis");
      await api.post(`/minimax-desktop/api/v1/agent/${agentName}/questionnaire/${encodeURIComponent(q.id)}/dismiss`, {});
      setQuestions((prev) => prev.filter((x) => x.id !== q.id));
    } catch (e) {
      toast("error", "关闭问卷失败：" + (e as Error).message);
    }
  };

  // ---------------- 登录与账号 ----------------

  const loggedIn = isAccountLoggedIn(account);

  const openLoginModal = () => {
    setLoginRegion(serverStatus?.region || "cn");
    setLoginPrompt(account?.pendingLogin
      ? {
          url: account.pendingLogin.verificationUriComplete || account.pendingLogin.verificationUri,
          userCode: account.pendingLogin.userCode,
          loginId: account.pendingLogin.loginId,
          expiresAtMs: account.pendingLogin.expiresAtMs,
        }
      : null);
    setLoginError("");
    setLoginModalOpen(true);
  };

  const closeLoginModal = useCallback(() => {
    loginAttemptRef.current += 1;
    loginStartingRef.current = false;
    setLoginStarting(false);
    setLoginModalOpen(false);
  }, []);

  const startLoginFlow = async () => {
    // 选中的区服与当前不同会重启后端；运行中登录也会让正在输出的回合换令牌。
    if (blockIfRunning("登录或切换区服")) return;
    if (loginStartingRef.current) return;
    loginStartingRef.current = true;
    const attempt = ++loginAttemptRef.current;
    setLoginStarting(true);
    setLoginError("");
    try {
      // 关键：先通过 startRuntime 把运行时真正拉起并同步 phase/bootstrap，
      // 不再直接 api.restart 或裸 control（后者会在后台拉起进程却让 phase 一直停在 stopped）。
      if ((serverStatus?.region || "cn") !== loginRegion || phaseRef.current !== "ready") {
        await startRuntime(loginRegion);
      }
      if (attempt !== loginAttemptRef.current) return;

      const raw = await api.control("account/login/start", { region: loginRegion }, 35_000);
      if (attempt !== loginAttemptRef.current) return;
      const d = extractLoginDescriptor(raw);
      const r = rec(raw);
      if (d && d.state === "authorizing" && d.url) {
        setLoginPrompt({ url: d.url, userCode: d.userCode, loginId: d.loginId, expiresAtMs: d.expiresAtMs });
        window.open(d.url, "_blank", "noopener,noreferrer");
      } else {
        await loadAccount();
        if (attempt !== loginAttemptRef.current) return;
        if (isAccountLoggedIn(normalizeAccount(r))) closeLoginModal();
        else setLoginError("登录服务未返回授权链接，请查看运行时日志。");
      }
      if (attempt === loginAttemptRef.current) await loadAccount();
    } catch (e) {
      if (attempt !== loginAttemptRef.current) return;
      setLoginError((e as Error).message || "启动登录失败");
    } finally {
      if (attempt === loginAttemptRef.current) {
        loginStartingRef.current = false;
        setLoginStarting(false);
      }
    }
  };

  // 登录弹窗打开时高频轮询账号状态：登录成功自动关闭；失败或授权码过期给出明确提示。
  useEffect(() => {
    if (!loginModalOpen) return;
    const t = window.setInterval(() => {
      if (loginPrompt && loginPrompt.expiresAtMs > 0 && loginPrompt.expiresAtMs < Date.now()) {
        setLoginPrompt(null);
        setLoginError("授权码已过期，请重新点击「登录」。");
        return;
      }
      void loadAccount().then((a) => {
        if (!a) return;
        if (isAccountLoggedIn(a)) {
          closeLoginModal();
          setLoginPrompt(null);
          setLoginError("");
          void loadModels();
          void loadProviders();
          void loadSessions();
          toast("success", "MiniMax 账号登录成功，登录态已保存在实例目录中");
          return;
        }
        if (loginPrompt && a.state !== "authorizing" && a.failure) {
          setLoginPrompt(null);
          setLoginError(a.failure.message || "授权未完成，请重试。");
        }
      });
    }, 1500);
    return () => window.clearInterval(t);
  }, [loginModalOpen, loginPrompt, closeLoginModal, loadAccount, loadModels, loadProviders, loadSessions]);

  // 直接使用面板账户体系：点选模型时后端幂等 upsert 供应商（linkPanelAccount 支持传 modelId），
  // 返回 providerId + modelId 后立即 models/select 切到该模型，不需要用户先手动接入再去模型目录找。
  const handleUsePanelModel = async (accountKey: string, modelId: string): Promise<boolean> => {
    if (panelLinkBusy) return false;
    setPanelLinkBusy(true);
    try {
      await ensureServerReady();
      const res = await api.linkPanelAccount(accountKey, modelId);
      if (res.failed > 0 || !res.providerId) {
        toast("error", res.errors.length > 0 ? res.errors.join("；") : "接入面板账号失败");
        return false;
      }
      const providerId = res.providerId;
      const chosenModelId = res.modelId || modelId;
      setPanelLinks((prev) => {
        const next = { ...prev, [accountKey]: providerId };
        writePanelLinks(instanceId, next);
        return next;
      });
      await api.post("/minimax-desktop/api/v1/models/select", {
        provider_id: providerId,
        model_id: chosenModelId,
        replace_selection: true,
        ...(activeSessionId ? { session_id: activeSessionId } : {}),
      });
      if (activeSessionId) {
        const sid = activeSessionId;
        const label = models.find((m) => m.providerId === providerId && m.modelId === chosenModelId)?.displayName || chosenModelId;
        setSessionPicks((prev) => {
          const next = { ...prev, [sid]: { providerId, modelId: chosenModelId, displayName: label } };
          writeSessionPicks(instanceId, next);
          return next;
        });
      }
      // 兜底补齐思考档位：运行时里已同步的模型若还没有内置表的 effort_options，按内置表补写进自定义供应商，
      // 随后 loadModels 刷新，思考滑杆就能显示 low/medium/high 档位。失败不阻断本次切换。
      let syncedThinking = false;
      try {
        const profile = chatAccounts.find((p) => p.name === accountKey);
        const reasoningMode = profile?.modelList?.find((item) => item.id === chosenModelId)?.capabilities.reasoningMode;
        const patch = modelThinkingPatchForMode(reasoningMode);
        if (Object.keys(patch).length > 0) {
          const freshModels = await loadModels();
          const providerModels = freshModels.filter((m) => m.providerId === providerId && m.modelId);
          const cur = providerModels.find((m) => m.modelId === chosenModelId);
          if (!thinkingPatchAlreadyApplied(cur, patch) && providerModels.length > 0) {
            await api.post(
              `/minimax-desktop/api/v1/model-providers/user/${encodeURIComponent(providerId)}/update`,
              {
                models: buildProviderModelsUpdateBody(providerModels, chosenModelId, patch),
                enabled: true,
                save_and_use: false,
              },
            );
            syncedThinking = Boolean((patch.effort_options as string[] | undefined)?.length);
          }
        }
      } catch {
        // 补写思考配置失败不阻断模型切换：退回运行时已知的默认档位。
      }
      await Promise.all([loadModels(), loadProviders(), loadPanelAccounts()]);
      toast("success", `已切换模型：${chosenModelId}${syncedThinking ? "（已同步思考档位）" : ""}`);
      return true;
    } catch (e) {
      toast("error", "切换面板账号模型失败：" + ((e as Error).message || "未知错误"));
      return false;
    } finally {
      setPanelLinkBusy(false);
    }
  };

  const handleLogout = async () => {
    if (blockIfRunning("退出登录")) return;
    try {
      await api.control("account/logout");
      await loadAccount();
      await loadModels();
      toast("info", "已退出 MiniMax 账号");
    } catch (e) {
      toast("error", (e as Error).message);
    }
  };

  const openSettings = (tab: SettingsTab) => {
    setSettingsTab(tab);
    setSettingsOpen(true);
  };

  const closeTerminalWindow = () => {
    setTerminalTarget(null);
    // PTY 与网页运行时不共存：TUI 打开时后端已停掉 app-server，这里自动恢复网页运行时。
    if (phaseRef.current !== "loading") {
      void api.status().then((raw) => {
        const s = asMinimaxStatus(raw);
        if (s.running) {
          setPhase("ready");
          normalizeStatusAndCache(s);
        } else {
          toast("info", "终端已关闭，正在恢复网页运行时…");
          void startRuntime().catch(() => {});
        }
      }).catch(() => {});
    }
  };

  const draftKey = activeSessionId ?? "__draft__";
  const composerText = drafts[draftKey] ?? "";
  const setComposerText = useCallback((v: string) => {
    setDrafts((prev) => {
      const next = { ...prev };
      if (v) next[draftKey] = v;
      else delete next[draftKey];
      writeDrafts(instanceId, next);
      return next;
    });
  }, [draftKey, instanceId]);

  useEffect(() => {
    setDrafts(readDrafts(instanceId));
  }, [instanceId]);

  const toggleSidebarCollapsed = useCallback(() => {
    setSidebarCollapsed((prev) => {
      const next = !prev;
      try { localStorage.setItem("mm.sidebarCollapsed", next ? "1" : "0"); } catch { /* ignore */ }
      return next;
    });
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "b") {
        if (window.innerWidth <= 860) return;
        e.preventDefault();
        toggleSidebarCollapsed();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [toggleSidebarCollapsed]);

  const sidebarSessions = useMemo(() => {
    const pinnedSet = new Set(pinnedIds);
    return sessions.map((s) => {
      const shouldPin = pinnedSet.has(s.sessionId);
      return s.pinned === shouldPin ? s : { ...s, pinned: shouldPin };
    });
  }, [sessions, pinnedIds]);

  const recentWorkspaces = useMemo(() => {
    const out: string[] = [];
    const ordered = [...sidebarSessions].sort((a, b) => (b.lastActiveAt || b.updatedAt || 0) - (a.lastActiveAt || a.updatedAt || 0));
    for (const s of ordered) {
      const ws = (s.workspaceDir || "").trim();
      if (ws && !out.includes(ws)) out.push(ws);
      if (out.length >= 8) break;
    }
    return out;
  }, [sidebarSessions]);

  const title = activeSession ? (activeSession.title || "未命名任务") : "新任务";
  const workspaceLabel = activeSession?.workspaceDir || draftWorkspace || serverStatus?.workspace || "";

  return (
    <div className={theme.classes} style={theme.rootStyle} data-rw-theme={theme.isDark ? "dark" : "light"}>
      {theme.wallpaperActive && <div className="mm-wallpaper-scrim" style={{ background: "var(--mm-scrim-color)" }} />}
      <div className="mm-layout" data-webui-shell="two-column" data-webui-rail-collapsed={sidebarCollapsed ? "true" : undefined}>
        {mobileSidebarOpen && <div className="mm-side-scrim" onClick={() => setMobileSidebarOpen(false)} />}

        <MinimaxSidebar
          instanceName={instanceName}
          sessions={sidebarSessions}
          activeSessionId={activeSessionId}
          runningIds={runningIds}
          account={account}
          loadingSessions={loadingSessions}
          mobileOpen={mobileSidebarOpen}
          collapsed={sidebarCollapsed}
          isDark={theme.isDark}
          onToggleCollapse={toggleSidebarCollapsed}
          onCloseMobile={() => setMobileSidebarOpen(false)}
          onSelect={(sid) => { setActiveSessionId(sid); setMobileSidebarOpen(false); }}
          onNewTask={(ws) => {
            setActiveSessionId(null);
            if (ws !== undefined) setDraftWorkspace(ws);
            setMobileSidebarOpen(false);
          }}
          onRename={handleRename}
          onDelete={handleDelete}
          onArchive={handleArchive}
          onTogglePin={handlePin}
          onFork={handleForkSession}
          onOpenProviders={() => openSettings("providers")}
          onOpenSettings={() => openSettings("runtime")}
          onOpenAppearance={() => openSettings("appearance")}
          onToggleTheme={() => updateMinimaxAppearance({ mode: theme.isDark ? "light" : "dark" })}
          onLoginClick={openLoginModal}
          onLogout={() => { void handleLogout(); }}
          onRefresh={() => { void loadSessions(); void loadModels(); void loadProviders(); void loadAccount(); }}
          onBackToPanel={backToPanelOrClose}
        />

        <main className={`mm-main-card${!activeSessionId && messages.length === 0 ? " is-home" : ""}`}>
          <header className="mm-topbar webui-session-header">
            <div className="mm-topbar-left webui-session-header-tools">
              <span className="mm-mobile-only">
                <IconBtn title="会话列表" onClick={() => setMobileSidebarOpen(true)}><IconPanelLeft size={18} /></IconBtn>
              </span>
              <span className="mm-desktop-only-inline">
                <IconBtn title={sidebarCollapsed ? "展开侧栏（Ctrl/⌘+B）" : "收起侧栏（Ctrl/⌘+B）"} onClick={toggleSidebarCollapsed}>
                  <IconPanelLeft size={18} />
                </IconBtn>
              </span>
              <IconBtn
                title="返回实例列表"
                onClick={backToPanelOrClose}
              >
                <IconArrowLeft size={18} />
              </IconBtn>
              <div className="mm-crumb">
                <div className="mm-crumb-title">
                  <span className="mm-crumb-title-text webui-session-title">{title}</span>
                  {isRunning && <span className="mm-top-running-hint"><span className="mm-row-spinner sm" />运行中</span>}
                </div>
                {activeSessionId && workspaceLabel && <div className="mm-crumb-sub" title={workspaceLabel}>{shortWorkspace(workspaceLabel)}</div>}
              </div>
            </div>
            <div className="mm-topbar-actions webui-session-header-actions">
              <button
                type="button"
                className="mm-top-btn"
                title={anyRunning ? "有会话正在执行任务，结束后才能打开终端" : "打开终端 TUI（会暂停网页后端进程）"}
                disabled={anyRunning}
                onClick={() => {
                  if (blockIfRunning("打开终端")) return;
                  setConfirmTerminal(true);
                }}
              >
                <IconTerminal size={16} />
                <span className="mm-top-btn-text">终端</span>
              </button>
              <IconBtn title={theme.isDark ? "切换为浅色模式" : "切换为深色模式"} onClick={() => updateMinimaxAppearance({ mode: theme.isDark ? "light" : "dark" })}>
                <IconSun size={17} />
              </IconBtn>
              <IconBtn title="外观与运行时设置" onClick={() => openSettings("appearance")}>
                <IconSettings size={17} />
              </IconBtn>
              <span className="mm-header-panel-divider" aria-hidden="true" />
              <IconBtn
                title="队列与后台任务"
                onClick={() => {
                  if (rightOpen && rightTab === "tasks") setRightOpen(false);
                  else { setRightTab("tasks"); setRightOpen(true); }
                }}
                active={rightOpen && rightTab === "tasks"}
              >
                <IconList size={17} />
              </IconBtn>
              <IconBtn
                title="变更与文件工作区"
                onClick={() => {
                  if (rightOpen && rightTab === "files") setRightOpen(false);
                  else { setRightTab("files"); setRightOpen(true); }
                }}
                active={rightOpen && rightTab === "files"}
              >
                <IconPanelRight size={17} />
              </IconBtn>
            </div>
          </header>

          {(phase === "starting" || phase === "loading") && (
            <div className="mm-state-banner">
              <span className="mm-spinner" />
              <span>{phase === "loading" ? "正在连接 MiniMax 工作台…" : "正在启动 MiniMax 运行时（首次启动可能需要几秒）…"}</span>
            </div>
          )}

          {(phase === "stopped" || phase === "error") && (
            <div className="mm-state-banner error">
              <span className="mm-state-error-text">
                {phase === "error" ? `运行时启动失败：${startError}` : "后端运行时已停止（空闲超时或被手动停止）。"}
              </span>
              <button type="button" className="mm-btn mm-btn-primary mm-small-btn" onClick={() => void startRuntime().catch(() => {})}>
                重新启动
              </button>
            </div>
          )}

          {!loggedIn && !noticeBannerClosed && phase === "ready" && (
            <div className="mm-account-notice">
              <span className="mm-account-notice-text">
                {account?.state === "authorizing"
                  ? "正在等待 MiniMax 官方授权，可在浏览器完成授权后自动进入登录态。"
                  : account?.state === "reauthentication_required"
                    ? `MiniMax 登录需要重新授权${account.failure?.message ? "（" + account.failure.message + "）" : "（令牌已失效或授权范围变更）"}`
                    : account?.state === "temporarily_unavailable"
                      ? "账号状态暂时不可用（稍后自动重试），也可先使用 BYOK / 面板账号模型。"
                      : "尚未登录 MiniMax 账号：可登录使用 Token Plan，也可接入面板已有模型账号或自定义 API。"}
              </span>
              <button type="button" className="mm-link-btn" onClick={openLoginModal}>
                {account?.state === "authorizing" ? "继续授权" : account?.state === "reauthentication_required" ? "重新登录" : "登录账号"}
              </button>
              <button type="button" className="mm-link-btn" onClick={() => openSettings("providers")}>配置模型</button>
              <button type="button" className="mm-inline-x" onClick={() => setNoticeBannerClosed(true)} title="收起提示">
                <CloseIcon size={14} />
              </button>
            </div>
          )}

          <MinimaxTimeline
            resetKey={activeSessionId ?? "__draft__"}
            messages={messages}
            running={isRunning}
            sessionTitle={activeSession?.title ?? ""}
            workspace={activeSession?.workspaceDir ?? draftWorkspace}
            isDraft={!activeSessionId}
            hasMoreHistory={Boolean(activeSessionId && historyBySession[activeSessionId]?.hasMore)}
            loadingOlder={Boolean(activeSessionId && historyBySession[activeSessionId]?.loading)}
            onLoadOlder={() => { if (activeSessionId) void loadOlderMessages(activeSessionId); }}
            onForkMessage={handleForkMessage}
            onRewindMessage={(m) => setRewindTarget(m)}
            onFillComposer={(text) => {
              setComposerText(text);
              window.setTimeout(() => document.querySelector<HTMLTextAreaElement>(".mm-textarea")?.focus(), 50);
            }}
          />

          {activeSessionId && sendErrorBySession[activeSessionId] && (
            <div className="mm-docks-anchor">
              <div className="mm-send-banner is-error" role="alert">
                <span className="mm-send-banner-text">{sendErrorBySession[activeSessionId]}</span>
                <button type="button" className="mm-icon-act" aria-label="关闭提示" title="关闭提示" onClick={() => setSendError(activeSessionId, "")}>
                  <CloseIcon size={14} />
                </button>
              </div>
            </div>
          )}

          {activeSessionId && recoveringBySession[activeSessionId] && (
            <div className="mm-docks-anchor">
              <div className="mm-send-banner is-info">
                <span className="mm-row-spinner sm" />
                <span className="mm-send-banner-text">连接中断，正在从服务端同步会话进度…</span>
              </div>
            </div>
          )}

          {activeSessionId && queueBySession[activeSessionId] && (queueBySession[activeSessionId].paused || queueBySession[activeSessionId].items.length > 0) && (
            <div className="mm-docks-anchor">
              <div className={`mm-queue-bar${queueBySession[activeSessionId].paused ? " is-paused" : ""}`}>
                <span className="mm-queue-bar-title">
                  {queueBySession[activeSessionId].paused
                    ? `队列已暂停 · ${queueBySession[activeSessionId].pendingCount || queueBySession[activeSessionId].items.length} 条待执行`
                    : `队列中 ${queueBySession[activeSessionId].pendingCount || queueBySession[activeSessionId].items.length} 条消息`}
                </span>
                {queueBySession[activeSessionId].items[0]?.content && (
                  <span className="mm-queue-bar-preview" title={queueBySession[activeSessionId].items[0].content}>
                    {queueBySession[activeSessionId].items[0].content}
                  </span>
                )}
                {queueBySession[activeSessionId].paused && (
                  <span className="mm-queue-bar-hint">发送下一条消息时可选择保留或清空队列继续</span>
                )}
                <button type="button" className="mm-link-btn" onClick={() => { setRightTab("tasks"); setRightOpen(true); }}>查看队列</button>
              </div>
            </div>
          )}

          {(permissions.length > 0 || questions.length > 0) && (
            <div className="mm-docks-anchor">
              <PermissionDock permissions={permissions} onReply={handlePermissionReply} />
              <QuestionnaireDock questions={questions} onReply={handleQuestionReply} onDismiss={handleQuestionDismiss} />
            </div>
          )}

          <MinimaxComposer
            running={isRunning}
            sending={sending}
            models={models}
            currentModel={currentModel}
            permissionMode={permissionMode}
            permissionOptions={permissionOptions}
            onPermissionModeChange={(m) => void handlePermissionMode(m)}
            onSelectModel={handleSelectModel}
            onSelectContextLimit={handleSelectContextLimit}
            panelModelGroups={panelModelGroups}
            panelModelGroup={activePanelSel?.groupName ?? null}
            panelModelId={activePanelSel?.modelId ?? null}
            accountLoggedIn={account ? loggedIn : null}
            onOpenLogin={openLoginModal}
            onUsePanelModel={handleUsePanelModel}
            panelLinkBusy={panelLinkBusy}
            onOpenProviders={() => openSettings("providers")}
            contextSnapshot={contextSnapshot}
            compressing={compressing}
            lastCompaction={activeSessionId ? lastCompactionBySession[activeSessionId] ?? null : null}
            onRefreshContext={handleRefreshContext}
            text={composerText}
            onTextChange={setComposerText}
            onSend={handleSend}
            onQueue={handleQueue}
            onSteer={handleSteer}
            clearToken={composerClearToken}
            onStop={handleStop}
            onCompress={handleCompress}
            isDraft={!activeSessionId}
            draftWorkspace={draftWorkspace}
            defaultWorkspace={serverStatus?.workspace || ""}
            onDraftWorkspaceChange={setDraftWorkspace}
            recentWorkspaces={recentWorkspaces}
            onPickSuggestion={(t) => {
              setComposerText(t);
              window.setTimeout(() => document.querySelector<HTMLTextAreaElement>(".mm-textarea")?.focus(), 50);
            }}
            showSuggestions={!activeSessionId && messages.length === 0}
            onStageFile={(fileName, mimeType, dataBase64) => api.stageAttachment({ fileName, mimeType, dataBase64 }).then((r) => ({ filePath: r.filePath }))}
          />
        </main>

        <MinimaxRightDrawer
        open={rightOpen}
        tab={rightTab}
        onTabChange={(t) => { setRightTab(t); setRightOpen(true); }}
        onClose={() => setRightOpen(false)}
        api={api}
        sessionId={activeSessionId}
        onQueueChanged={() => { if (activeSessionId) void refreshQueue(activeSessionId); }}
      />
      </div>

      <MinimaxSettingsModal
        open={settingsOpen}
        initialTab={settingsTab}
        onClose={() => setSettingsOpen(false)}
        api={api}
        status={serverStatus}
        isDark={theme.isDark}
        account={account}
        running={anyRunning}
        panelLinks={panelLinks}
        onOpenLogin={() => { setSettingsOpen(false); setLoginModalOpen(true); }}
        onRegionChange={async (region) => {
          if (blockIfRunning("切换区服")) return;
          try {
            const st = await api.restart(region);
            normalizeStatusAndCache(st);
            setPhase("ready");
            bootstrapAfterStart();
            toast("success", "已切换区服并重启运行时");
          } catch (e) {
            toast("error", (e as Error).message);
          }
        }}
        onRestartServer={async () => {
          if (blockIfRunning("重启运行时")) return;
          try {
            await startRuntime();
            toast("success", "后端运行时已重启");
          } catch {
            // startRuntime 已设置错误提示。
          }
        }}
        onStopServer={async () => {
          if (blockIfRunning("停止运行时")) return;
          try {
            await api.stop();
            setPhase("stopped");
            setServerStatus((prev) => (prev ? { ...prev, running: false, ready: false, pid: 0 } : prev));
            toast("info", "后端运行时已停止");
          } catch (e) {
            toast("error", "停止后端运行时失败：" + (e as Error).message);
          }
        }}
        onModelsChanged={async () => { await loadModels(); await loadProviders(); }}
      />

      <MmModal
        open={Boolean(pausedPrompt)}
        title="会话队列已暂停"
        onClose={() => { if (!pausedChoiceBusy) setPausedPrompt(null); }}
        closeOnBackdrop={false}
        footer={
          <>
            <button type="button" className="mm-btn mm-btn-ghost" disabled={pausedChoiceBusy} onClick={() => setPausedPrompt(null)}>
              取消（保留输入内容）
            </button>
            <button type="button" className="mm-btn mm-btn-secondary" disabled={pausedChoiceBusy} onClick={() => void resolvePausedPrompt("keep")}>
              {pausedChoiceBusy ? "发送中…" : "保留队列并发送"}
            </button>
            <button type="button" className="mm-btn mm-btn-danger" disabled={pausedChoiceBusy} onClick={() => void resolvePausedPrompt("clear")}>
              清空队列并发送
            </button>
          </>
        }
      >
        <div className="mm-confirm-text">
          之前手动停止任务或回合执行失败，上游暂停了这个会话的消息队列。此时直接发送会被服务端拒绝（local_session_queue_paused），请选择继续方式：
          <ul className="mm-paused-help">
            <li><b>保留队列并发送</b>：恢复队列自动出队，新消息一并排队执行。</li>
            <li><b>清空队列并发送</b>：先清掉队列里积压的旧消息，只执行当前这条。</li>
            <li><b>取消</b>：不发送，输入框里的内容原样保留。</li>
          </ul>
        </div>
      </MmModal>

      <MmModal
        open={loginModalOpen}
        title="MiniMax 账号"
        onClose={closeLoginModal}
        footer={
          <>
            {loginPrompt && (
              <button
                type="button"
                className="mm-btn mm-btn-ghost"
                onClick={() => {
                  const lid = loginPrompt.loginId;
                  setLoginPrompt(null);
                  void api.control("account/login/cancel", lid ? { loginId: lid } : {}).then(() => loadAccount()).catch(() => {});
                  setLoginError("");
                }}
              >
                取消授权
              </button>
            )}
            <button type="button" className="mm-btn mm-btn-secondary" onClick={closeLoginModal}>关闭</button>
          </>
        }
      >
        <div className="mm-login-body">
          <div className="mm-login-brand">
            <div className="mm-hero-icon"><MmLogoIcon size={26} /></div>
            <div className="mm-login-brand-title">MiniMax Code</div>
            <div className="mm-login-brand-sub">登录后即可开始使用</div>
          </div>
          <p className="mm-dialog-note" style={{ textAlign: "center" }}>
            使用 MiniMax 官方 OAuth 授权（支持 Token Plan）。登录态保存在实例持久目录中，重启或重建容器不会丢失。
          </p>
          <div className="mm-login-region-row">
            <div className="mm-segmented">
              <button type="button" className={`mm-seg-btn${loginRegion === "cn" ? " active" : ""}`} disabled={anyRunning || loginStarting} onClick={() => setLoginRegion("cn")}>国内版</button>
              <button type="button" className={`mm-seg-btn${loginRegion === "global" ? " active" : ""}`} disabled={anyRunning || loginStarting} onClick={() => setLoginRegion("global")}>国际版</button>
            </div>
          </div>
          {anyRunning && (
            <div className="mm-dialog-note" style={{ textAlign: "center" }}>
              有会话正在执行任务：登录与区服切换已暂时禁用，避免打断正在输出的回合。
            </div>
          )}

          {loginPrompt ? (
            <div className="mm-login-qr-wrap">
              <div className="mm-login-qr">
                <QRCodeSVG value={loginPrompt.url} size={190} level="M" marginSize={2} />
              </div>
              <div className="mm-muted-text" style={{ textAlign: "center" }}>等待授权中…扫码或在新窗口打开官方页面完成登录</div>
              {loginPrompt.userCode && <div className="mm-user-code">授权码：{loginPrompt.userCode}</div>}
              <a className="mm-btn mm-btn-primary mm-login-open-link" href={loginPrompt.url} target="_blank" rel="noopener noreferrer">打开官方授权页</a>
            </div>
          ) : (
            <button type="button" className="mm-btn mm-btn-primary mm-login-start-btn" disabled={loginStarting || anyRunning} onClick={() => void startLoginFlow()}>
              {loginStarting ? "正在请求授权…" : "登录"}
            </button>
          )}
          {loginError && <div className="mm-error-inline" style={{ textAlign: "center" }}>{loginError}</div>}
        </div>
      </MmModal>

      <MmConfirm
        open={confirmTerminal}
        title="切换到终端 TUI"
        message="终端 TUI 与网页工作台共用同一份 MiniMax 数据目录，同时运行可能互相覆盖会话状态。打开终端会停止网页后端进程；关闭终端窗口后工作台会自动恢复运行。确定打开吗？"
        confirmLabel="打开终端"
        onConfirm={() => {
          setConfirmTerminal(false);
          // 弹窗开着的时候可能刚好起了新回合：确认那一刻再拦一次。
          if (blockIfRunning("打开终端")) return;
          promptControllersRef.current.forEach((c) => c.abort());
          promptControllersRef.current.clear();
          eventAbortRef.current?.abort();
          setTerminalTarget({ kind: "brand", brand: "minimax", id: instanceId, name: instanceName });
        }}
        onCancel={() => setConfirmTerminal(false)}
      />

      <TerminalWindow target={terminalTarget} onClose={closeTerminalWindow} />

      <MmConfirm
        open={rewindTarget !== null}
        title="回退对话历史"
        message="将把会话回退到这条消息发送之前，之后的对话消息会被移除。默认不改动工作区文件，也不会强制中断其他正在运行的任务。确定回退吗？"
        confirmLabel="确认回退"
        danger
        onConfirm={handleRewindConfirm}
        onCancel={() => setRewindTarget(null)}
      />
    </div>
  );
}
