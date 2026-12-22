import { Fragment, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../api";
import { ConfirmDialog } from "../components/Dialog";
import {
  AddIcon, ArchiveIcon, ContentCopyIcon, DeleteIcon, DeployedCodeIcon, DownloadIcon,
  EditIcon, FormatListBulletedIcon, LockIcon, MenuIcon, MoreVertIcon, SettingsIcon,
} from "../components/icons";
import { PopupItem, PopupMenu, PopupSep } from "../components/PopupMenu";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import { useMobileLayout } from "../hooks";
import { toast } from "../store";
import type {
  ChatAccountProfile, ChatAssistant, ChatAttachment, ChatContextUsage, ChatNode, ChatSearchHit,
  ChatSearchStatus, ChatSession, ChatSessionSummary, ChatTurnOutcome, WsEvent,
} from "../types";
import { errMsg } from "../utils";
import { ws } from "../ws";
import { AssistantDialog, AssistantManagerDialog } from "./chat/AssistantDialog";
import { AttachmentPreview } from "./chat/AttachmentPreview";
import { readAttachmentPreview } from "./chat/attachmentPreviewSetting";
import { ChatSidebar, ForkSessionDialog, RenameSessionDialog } from "./chat/ChatSidebar";
import { Composer } from "./chat/Composer";
import { Markdown } from "./chat/Markdown";
import { MessageItem, useStreamText } from "./chat/MessageItem";
import { Timeline, stepsFromLive, type TimelineStep } from "./chat/Timeline";
import { AvatarView } from "./chat/AvatarView";
import { ContextMeter } from "./chat/ContextMeter";
import type { ModelGroup } from "./chat/ModelPicker";

/// 与 ChatContextBudget 同一口径（约 3 字符 / token，图片按 1K 张）：
/// 估算「最后一次服务商 usage 之后新增的内容」用了多少 token。
function trailingTokens(text: string, reasoning?: string): number {
  const chars = (text?.length ?? 0) + (reasoning?.length ?? 0);
  return Math.ceil(chars / 3);
}

/// 估算 usage 样本之后追加的消息：用户新提问、后续轮次的正文与工具调用/结果。
/// 这些消息还没有被任何一次服务商 usage 覆盖，只能按字符量估算。
function trailingNodesTokens(nodes: ChatNode[]): number {
  let chars = 0;
  let images = 0;
  for (const node of nodes) {
    const message = node.variants.find((item) => item.id === node.activeVariantId)
      ?? node.variants[node.variants.length - 1];
    if (!message) continue;
    chars += message.content?.length ?? 0;
    for (const part of message.parts ?? []) {
      if (part.type === "tool_calls") {
        for (const call of part.calls ?? []) {
          chars += (call.name?.length ?? 0) + (call.arguments?.length ?? 0);
        }
      } else if (part.type === "tool") {
        chars += part.content?.length ?? 0;
      }
    }
    for (const attachment of message.attachments ?? []) {
      if (attachment.kind === "image") images++;
    }
  }
  return Math.ceil(chars / 3) + images * 1000;
}

function dayLabel(at: number): string {
  const date = new Date(at);
  const now = new Date();
  const start = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  if (at >= start) return "今天";
  if (at >= start - 86400000) return "昨天";
  return date.toLocaleDateString();
}

const FALLBACK_ASSISTANT = { name: "助手", avatar: "💬" } as const;

function requestId(): string {
  return typeof crypto !== "undefined" && "randomUUID" in crypto
    ? crypto.randomUUID()
    : `req-${Date.now()}-${Math.random().toString(36).slice(2)}`;
}

/** 面板账户列表里的 DeepSeek 账户：预设角色只认这一种。 */
function isDeepSeekAccount(account: ChatAccountProfile): boolean {
  return account.vendor === "deepseek" || (account.endpoint ?? "").includes("deepseek.com");
}

function isPresetAssistant(assistant: ChatAssistant | null | undefined): boolean {
  return assistant?.preset === "deepseek-official";
}

type LiveBlock =
  | { kind: "thinking"; text: string }
  | { kind: "tool"; tool?: string; query: string; provider: string; status: string; hits: number;
      thinkingMs?: number; sources?: ChatSearchHit[] };

/** 流式气泡：会话还没刷新到新节点时先画在列表末尾。 */
function LiveBubble({ assistant, text, reasoning, tool, sources, blocks }: { assistant: ChatAssistant | null; text: string; reasoning: string; tool?: { tool?: string; query: string; provider: string; status: string; hits: number }; sources?: ChatSearchHit[]; blocks?: LiveBlock[] }) {
  // Same 12 fps Markdown throttle as MessageItem: the live bubble is the one
  // that would otherwise re-parse a long answer on every delta.
  const shownText = useStreamText(text, true);
  const steps: TimelineStep[] = blocks?.length
    ? stepsFromLive(blocks)
    : [
        ...(reasoning
          ? [{ kind: "thinking" as const, id: "t0", round: 0, text: reasoning }]
          : []),
        ...(tool
          ? [{
              kind: "tool" as const, id: "s0", round: 0,
              name: tool.tool ?? "search_web", query: tool.query, hits: tool.hits,
            }]
          : []),
      ];
  return (
    <div className="chat-msg assistant">
      <div className="chat-msg-avatar"><AvatarView value={assistant?.avatar} /></div>
      <div className="chat-msg-body">
        <div className="chat-msg-name">{assistant?.name ?? "助手"}</div>
        {steps.length > 0 && <Timeline steps={steps} live />}
        {text ? (
          <div className="chat-bubble">
            <Markdown content={shownText} streaming sources={sources} />
            <span className="chat-cursor" />
          </div>
        ) : (
          <div className="chat-bubble chat-thinking">
            <span className="chat-dot" /><span className="chat-dot" /><span className="chat-dot" />
          </div>
        )}
      </div>
    </div>
  );
}

/** 同一次服务端工具从 running 到 done 只保留一个块；并行工具按 query 区分。 */
function mergeLiveTool(blocks: LiveBlock[] | undefined, event: { tool?: string; query: string; provider?: string; status: string; hits?: number; thinkingMs?: number; sources?: { hits?: ChatSearchHit[] } }): LiveBlock[] {
  const next = [...(blocks ?? [])];
  const tool = event.tool ?? "search";
  // 事件里的 sources 是 {query, provider, hits[]}；摊平存进块，流式时就能点开看来源，
  // 不用等整轮结束（此前这里把 sources 丢掉了，所以中途点不开）。
  const eventSources = event.sources?.hits ?? [];
  // 「准备调用」：模型刚写出工具名，参数还没到。先占一个位，等 running 到了再升格，
  // 否则从模型开始写到参数写完那几十秒里，界面上只有「正在思考」。
  if (event.status === "preparing") {
    next.push({
      kind: "tool", tool, query: "", provider: event.provider ?? "",
      status: "preparing", hits: 0, thinkingMs: event.thinkingMs,
    });
    return next;
  }
  if (event.status === "running") {
    // 有同类的「准备调用」占位就升格它，别留两条。
    for (let i = next.length - 1; i >= 0; i--) {
      const block = next[i];
      if (block.kind === "tool" && block.status === "preparing"
          && (block.tool ?? "search") === tool) {
        next[i] = {
          ...block, query: event.query, provider: event.provider ?? "",
          status: "running", thinkingMs: block.thinkingMs ?? event.thinkingMs,
        };
        return next;
      }
    }
    next.push({
      kind: "tool", tool, query: event.query, provider: event.provider ?? "",
      status: event.status, hits: 0, thinkingMs: event.thinkingMs,
    });
    return next;
  }
  for (let i = next.length - 1; i >= 0; i--) {
    const block = next[i];
    if (block.kind === "tool" && (block.status === "running" || block.status === "preparing")
        && (block.query === event.query || block.status === "preparing")
        && (block.tool ?? "search") === tool) {
      next[i] = {
        ...block, query: block.query || event.query, status: event.status,
        hits: event.hits ?? 0, thinkingMs: block.thinkingMs ?? event.thinkingMs,
        sources: eventSources.length > 0 ? eventSources : block.sources,
      };
      return next;
    }
  }
  next.push({
    kind: "tool", tool, query: event.query, provider: event.provider ?? "",
    status: event.status, hits: event.hits ?? 0, thinkingMs: event.thinkingMs,
    sources: eventSources,
  });
  return next;
}

/** 面板聊天页（docs/chat.md §2/§12）。 */
export function ChatPage() {
  const mobile = useMobileLayout();
  const navigate = useNavigate();
  const [assistants, setAssistants] = useState<ChatAssistant[]>([]);
  const [assistantId, setAssistantId] = useState("default");
  const [sessions, setSessions] = useState<ChatSessionSummary[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [session, setSession] = useState<ChatSession | null>(null);
  const [draft, setDraft] = useState("");
  const [draftBeforeEdit, setDraftBeforeEdit] = useState("");
  const [pending, setPending] = useState<ChatAttachment[]>([]);
  const [uploading, setUploading] = useState(false);
  const [chatAccounts, setChatAccounts] = useState<ChatAccountProfile[]>([]);
  const [sessionAccount, setSessionAccount] = useState<string | null>(null);
  const [model, setModel] = useState<string | null>(null);
  const [reasoningLevel, setReasoningLevel] = useState("");
  const [profile, setProfile] = useState<{ name: string; avatar: string | null }>({ name: "", avatar: null });
  const [liveUsage, setLiveUsage] = useState<{ sessionId: string; input: number; output: number; context?: ChatContextUsage } | null>(null);
  const [contextFull, setContextFull] = useState(false);
  const [searchEnabled, setSearchEnabled] = useState(false);
  const [searchStatus, setSearchStatus] = useState<ChatSearchStatus | null>(null);
  const [searchProvider, setSearchProvider] = useState<string | null>(() => {
    try {
      return localStorage.getItem("chat.searchProvider");
    } catch {
      return null;
    }
  });
  const [live, setLive] = useState<{ turnId: string; messageId?: string; text: string; reasoning: string; status: string; blocks?: LiveBlock[]; tool?: { tool?: string; query: string; provider: string; status: string; hits: number }; sources?: ChatSearchHit[] } | null>(null);
  const [busy, setBusy] = useState(false);
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [renameTarget, setRenameTarget] = useState<ChatSessionSummary | null>(null);
  const [forkTarget, setForkTarget] = useState<ChatSessionSummary | null>(null);
  const importInputRef = useRef<HTMLInputElement | null>(null);
  const [deleteSessionTarget, setDeleteSessionTarget] = useState<ChatSessionSummary | null>(null);
  const [deleteNodeTarget, setDeleteNodeTarget] = useState<string | null>(null);
  const [editTarget, setEditTarget] = useState<{ nodeId: string; text: string } | null>(null);
  const [assistantDialog, setAssistantDialog] = useState<{ assistant: ChatAssistant | null } | null>(null);
  const [managerOpen, setManagerOpen] = useState(false);
  const [confirmRegenerate, setConfirmRegenerate] = useState<{ nodeId: string; mode: "in_place" | "truncate_after" } | null>(null);
  const [loadingChat, setLoadingChat] = useState(true);
  const [needsElevation, setNeedsElevation] = useState(false);
  const [elevating, setElevating] = useState(false);
  const [focusSignal, setFocusSignal] = useState(0);
  const [sessionMenu, setSessionMenu] = useState<HTMLElement | null>(null);
  const [preview, setPreview] = useState<ChatAttachment | null>(null);
  const [previewEnabled] = useState(readAttachmentPreview);

  const sessionIdRef = useRef<string | null>(null);
  const assistantIdRef = useRef("default");
  const liveRef = useRef<typeof live>(null);
  const finishedTurns = useRef<Set<string>>(new Set());
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const followRef = useRef(true);
  // 跟滚自己写进去的位置。scroll 事件里的位置和它一致，就说明这次滚动不是
  // 用户干的——旧实现把这种事件也当成「用户上翻」，follow 被清掉后又置回，
  // 表现出来就是输出时上下拉扯。
  const expectedTopRef = useRef(0);
  const lastHeightRef = useRef(0);

  useEffect(() => {
    setPreview(null);
  }, [sessionId]);

  const draftRef = useRef(draft);
  draftRef.current = draft;

  const openAttachment = (attachment: ChatAttachment) => {
    if (previewEnabled) {
      setPreview(attachment);
    } else {
      window.open(api.chat.attachmentUrl(attachment.id), "_blank", "noopener,noreferrer");
    }
  };

  sessionIdRef.current = sessionId;
  assistantIdRef.current = assistantId;
  liveRef.current = live;

  const assistant = assistants.find((item) => item.id === assistantId) ?? assistants[0] ?? null;
  const currentAssistant = assistant;
  const preset = isPresetAssistant(currentAssistant);
  const deepseekAccount = chatAccounts.find(isDeepSeekAccount) ?? null;
  const presetReady = !preset || deepseekAccount !== null;
  const searchProviderEntry = searchStatus?.providers?.find((item) => item.id === searchProvider);
  const searchConfigured = preset
    ? deepseekAccount !== null
    : (searchProviderEntry?.configured ?? (searchStatus?.configured ?? false));
  const searchProviderName = searchProviderEntry?.name
    ?? searchStatus?.providers?.find((item) => item.id === searchStatus.provider)?.name;

  const applySearchStatus = (status: ChatSearchStatus) => {
    setSearchStatus(status);
    setSearchProvider((current) => {
      const entry = status.providers?.find((item) => item.id === current);
      if (entry?.configured) return current;
      const fallback = status.providers?.find((item) => item.id === status.provider && item.configured)
        ?? status.providers?.find((item) => item.configured);
      return fallback?.id ?? status.provider;
    });
  };

  const pickSearch = (id: string | null) => {
    if (id === null) {
      setSearchEnabled(false);
      return;
    }
    setSearchProvider(id);
    setSearchEnabled(true);
    try {
      localStorage.setItem("chat.searchProvider", id);
    } catch {
      // 隐私模式禁用 localStorage 时只保留本次选择。
    }
  };
  const canSend = !busy && !!currentAssistant && presetReady;
  const defaultAccountFor = (item: ChatAssistant | null | undefined) =>
    isPresetAssistant(item)
      ? (chatAccounts.find(isDeepSeekAccount)?.name ?? null)
      : (item?.account ?? chatAccounts[0]?.name ?? null);
  const defaultModelFor = (item: ChatAssistant | null | undefined, accountName: string | null) =>
    item?.model ?? (isPresetAssistant(item)
      ? "deepseek-flash"
      : (chatAccounts.find((candidate) => candidate.name === accountName)?.model ?? null));

  const loadChatAccounts = async () => {
    try {
      const result = await api.chat.accounts();
      setChatAccounts(result.accounts);
      setSessionAccount((previous) => previous ?? result.accounts[0]?.name ?? null);
      return result.accounts;
    } catch (error) {
      if (isElevationRequired(error)) setNeedsElevation(true);
      else toast("error", `读取模型服务失败：${errMsg(error)}`);
      return [] as ChatAccountProfile[];
    }
  };

  const applySession = (next: ChatSession) => {
    setSession(next);
    setSessionId(next.id);
    if (next.assistantId) setAssistantId(next.assistantId);
    setSessionAccount((previous) => next.account ?? currentAssistant?.account ?? previous ?? null);
    setModel(next.model ?? currentAssistant?.model ?? null);
    setReasoningLevel(next.reasoningLevel ?? "");
    // Opening a session must land at the newest message: the input is at the
    // bottom, and a transcript that starts at the top hides it. Reset the
    // "user scrolled up" flag, then scroll after layout (twice, because fonts
    // and images can grow the transcript after the first frame).
    followRef.current = true;
    const scrollToEnd = () => {
      const el = scrollRef.current;
      if (el) {
        el.scrollTop = el.scrollHeight;
        expectedTopRef.current = el.scrollTop;
      }
    };
    requestAnimationFrame(() => {
      scrollToEnd();
      requestAnimationFrame(scrollToEnd);
    });
    window.setTimeout(scrollToEnd, 120);
  };

  const refreshSession = async (id: string) => {
    try {
      const next = await api.chat.session(id);
      if (sessionIdRef.current === id) setSession(next);
      return next;
    } catch (error) {
      if (isElevationRequired(error)) setNeedsElevation(true);
      return null;
    }
  };

  const loadSessions = async (id: string) => {
    try {
      const result = await api.chat.sessions(id);
      setSessions(result.sessions);
      setNeedsElevation(false);
      return result.sessions;
    } catch (error) {
      setSessions([]);
      if (isElevationRequired(error)) setNeedsElevation(true);
      return [];
    }
  };

  const loadAssistants = async (select?: string) => {
    try {
      const result = await api.chat.assistants();
      setAssistants(result.assistants);
      if (select) setAssistantId(select);
      else if (!result.assistants.some((item) => item.id === assistantIdRef.current)) {
        setAssistantId(result.assistants[0]?.id ?? "default");
      }
      return result.assistants;
    } catch (error) {
      if (isElevationRequired(error)) setNeedsElevation(true);
      else toast("error", `读取助手失败：${errMsg(error)}`);
      return [];
    }
  };

  useEffect(() => {
    void (async () => {
      const list = await loadAssistants();
      const accounts = await loadChatAccounts();
      const first = list.find((item) => item.id === "default") ?? list[0] ?? null;
      if (first) {
        setAssistantId(first.id);
        const account = isPresetAssistant(first)
          ? (accounts.find(isDeepSeekAccount)?.name ?? null)
          : (first.account ?? accounts[0]?.name ?? null);
        setSessionAccount(account);
        setModel(first.model ?? (isPresetAssistant(first)
          ? "deepseek-flash"
          : accounts.find((item) => item.name === account)?.model ?? null));
      }
      const params = new URLSearchParams(window.location.search);
      const requested = params.get("session");
      if (requested) {
        try {
          applySession(await api.chat.session(requested));
        } catch {
          // The session may have been deleted; fall through to the list.
        }
      }
      setLoadingChat(false);
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    void api.chat.searchStatus()
      .then(applySearchStatus)
      .catch(() => { /* 没配置就当关闭 */ });
  }, []);

  useEffect(() => {
    void api.chat.profile()
      .then((next) => setProfile({ name: next.name, avatar: next.avatar }))
      .catch(() => { /* 资料读不到就用登录名 */ });
  }, []);

  useEffect(() => {
    if (!assistantId) return;
    void (async () => {
      const list = await loadSessions(assistantId);
      if (sessionId && !list.some((item) => item.id === sessionId)) {
        setSessionId(null);
        setSession(null);
      }
      if (!sessionId && !session) {
        const current = assistants.find((item) => item.id === assistantId);
        const account = defaultAccountFor(current);
        setSessionAccount(account);
        setModel(defaultModelFor(current, account));
      }
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [assistantId]);

  useEffect(() => {
    if (!sessionId) {
      setSession(null);
      return;
    }
    let cancelled = false;
    void (async () => {
      try {
        const next = await api.chat.session(sessionId);
        if (!cancelled) applySession(next);
      } catch (error) {
        if (!cancelled) {
          toast("error", `读取会话失败：${errMsg(error)}`);
          setSessionId(null);
          setSession(null);
        }
      }
    })();
    return () => {
      cancelled = true;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId]);

  useEffect(() => {
    ws.addTopics(["chat"]);
    return () => ws.removeTopics(["chat"]);
  }, []);

  useEffect(() => {
    if (!sessionId) return;
    ws.addTopics([`chat:${sessionId}`]);
    return () => ws.removeTopics([`chat:${sessionId}`]);
  }, [sessionId]);

  useEffect(() => {
    return ws.on((event: WsEvent) => {
      const current = sessionIdRef.current;
      if (event.type === "chat-assistants-changed") {
        void loadAssistants();
        return;
      }
      if (event.type === "accounts-changed") {
        void loadChatAccounts();
        return;
      }
      if (event.type === "chat-settings-changed") {
        void api.chat.searchStatus()
          .then(applySearchStatus)
          .catch(() => { /* keep the previous state */ });
        void loadAssistants();
        return;
      }
      if (event.type === "chat-sessions-changed") {
        void loadSessions(assistantIdRef.current);
        if (event.sessionId && event.sessionId === current && !liveRef.current) {
          void refreshSession(event.sessionId);
        }
        return;
      }
      if (!("sessionId" in event) || event.sessionId !== current) return;

      if (event.type === "chat-turn-started") {
        finishedTurns.current.delete(event.turnId);
        setContextFull(false);
        setLive((previous) => previous && previous.turnId === event.turnId
          ? { ...previous, messageId: event.messageId }
          : { turnId: event.turnId, messageId: event.messageId, text: "", reasoning: "", status: "streaming", blocks: [] });
        return;
      }
      if (event.type === "chat-usage") {
        setLiveUsage({
          sessionId: event.sessionId, input: event.input, output: event.output,
          context: event.context,
        });
        return;
      }
      if (event.type === "chat-block") {
        if (event.phase === "start" && event.blockType === "thinking") {
          setLive((previous) => {
            if (previous && previous.turnId !== event.turnId) return previous;
            const base = previous ?? { turnId: event.turnId, messageId: undefined, text: "", reasoning: "", status: "streaming", blocks: [] };
            return { ...base, blocks: [...(base.blocks ?? []), { kind: "thinking", text: "" }] };
          });
        }
        return;
      }
      if (event.type === "chat-tool") {
        setLive((previous) => {
          if (previous && previous.turnId !== event.turnId) return previous;
          const base = previous ?? { turnId: event.turnId, messageId: undefined, text: "", reasoning: "", status: "streaming", blocks: [] };
          return {
            ...base,
            tool: { tool: event.tool, query: event.query, provider: event.provider ?? "", status: event.status, hits: event.hits ?? 0 },
            blocks: mergeLiveTool(base.blocks, event),
          };
        });
        return;
      }
      if (event.type === "chat-sources") {
        setLive((previous) => {
          if (previous && previous.turnId !== event.turnId) return previous;
          const base = previous ?? { turnId: event.turnId, messageId: undefined, text: "", reasoning: "", status: "streaming" };
          return { ...base, sources: event.sources };
        });
        return;
      }
      if (event.type === "chat-title") {
        void refreshSession(event.sessionId);
        void loadSessions(assistantIdRef.current);
        return;
      }
      if (event.type === "chat-reasoning") {
        if (finishedTurns.current.has(event.turnId)) return;
        setLive((previous) => {
          if (previous && previous.turnId !== event.turnId) return previous;
          const base = previous ?? { turnId: event.turnId, messageId: undefined, text: "", reasoning: "", status: "streaming", blocks: [] };
          const blocks = [...(base.blocks ?? [])];
          let index = blocks.length - 1;
          while (index >= 0 && blocks[index].kind !== "thinking") index--;
          if (index >= 0) {
            const thinking = blocks[index] as Extract<LiveBlock, { kind: "thinking" }>;
            blocks[index] = { ...thinking, text: thinking.text + event.text };
          } else {
            blocks.push({ kind: "thinking", text: event.text });
          }
          return { ...base, reasoning: base.reasoning + event.text, blocks };
        });
        return;
      }
      if (event.type === "chat-delta") {
        if (finishedTurns.current.has(event.turnId)) return;
        setLive((previous) => {
          if (previous && previous.turnId !== event.turnId) return previous;
          const base = previous ?? { turnId: event.turnId, messageId: undefined, text: "", reasoning: "", status: "streaming", blocks: [] };
          return { ...base, text: base.text + event.text };
        });
        return;
      }
      if (event.type === "chat-error") {
        if (event.code === "context_exceeded") {
          setContextFull(true);
          toast("error", "上下文已满：新建会话或从这里分支后可以继续。");
        } else {
          toast("error", `${event.code}: ${event.message}`);
        }
        return;
      }
      if (event.type === "chat-turn-finished") {
        if (event.finishReason === "length") {
          toast("error", "输出达到模型上限，回答可能被截断；重试或换用输出上限更高的模型。");
        }
        finishedTurns.current.add(event.turnId);
        if (finishedTurns.current.size > 40) {
          finishedTurns.current = new Set(Array.from(finishedTurns.current).slice(-20));
        }
        // 先取回落盘后的完整快照，再收掉现场流。顺序反过来会先用旧快照重画
        // （正文短一截、思考还没落定），刷新回来又长回去——完成瞬间那一下拉扯。
        void (async () => {
          try {
            await refreshSession(event.sessionId);
          } finally {
            setLive((previous) => (previous && previous.turnId === event.turnId ? null : previous));
            void loadSessions(assistantIdRef.current);
          }
        })();
        return;
      }
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 内容收缩（思考折叠、快照替换）时当帧贴底：修正在 paint 之前完成，
  // 用户看不到「先被顶上去、再滑回尾巴」。
  useLayoutEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const height = el.scrollHeight;
    const shrank = height < lastHeightRef.current;
    lastHeightRef.current = height;
    if (!followRef.current) return;
    // 流式增长交给下面的缓动；空闲时任何重排都直接贴底。
    if (!shrank && live) return;
    el.scrollTop = el.scrollHeight;
    expectedTopRef.current = el.scrollTop;
  }, [session, live]);

  // 流式跟滚：只有用户没上翻时，才用 rAF 缓动追尾巴。
  // 不用 scroll-behavior: smooth —— 每次 delta 都会重新起一个动画，动画自己的
  // scroll 事件又会被当成用户滚动，跟滚于是时断时续，表现为上下拉扯。
  useEffect(() => {
    if (!live) return;
    let frame = 0;
    const tick = () => {
      const el = scrollRef.current;
      if (el && followRef.current) {
        const distance = el.scrollHeight - el.clientHeight - el.scrollTop;
        if (distance > 0.5) {
          // 越近步长越小，最后一段平滑收尾；最小 1px，避免长尾停在半路。
          el.scrollTop += Math.max(1, distance * 0.35);
          expectedTopRef.current = el.scrollTop;
        }
      }
      frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
    // 只在「有没有在流」时起停；delta 不需要重启循环。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [live?.turnId]);

  // 断线或漏帧的兜底：流式中每 3 秒拉一次快照；服务端说已结束就收掉本地的流。
  useEffect(() => {
    if (!live || !sessionId) return;
    const timer = window.setInterval(() => {
      void (async () => {
        try {
          const next = await api.chat.session(sessionId);
          if (sessionIdRef.current !== sessionId) return;
          // While the turn runs, the live state is ahead of this snapshot.
          // Replacing the whole transcript every three seconds made every
          // completed message re-render (and its Markdown re-parse); only take
          // the snapshot once the server says the turn is over.
          if (!next.streaming) {
            setSession(next);
            if (liveRef.current) setLive(null);
          }
        } catch {
          // The next tick will try again.
        }
      })();
    }, 3000);
    return () => window.clearInterval(timer);
  }, [live?.turnId, sessionId]);

  const ensureSession = async (): Promise<ChatSession> => {
    if (session) return session;
    const created = await api.chat.createSession({
      assistantId,
      model: model ?? undefined,
      account: sessionAccount ?? currentAssistant?.account ?? undefined,
      reasoningLevel: reasoningLevel || undefined,
    });
    // Subscribe before the first send: the kickoff/started frames can race the
    // React effect that normally installs the topic.
    ws.addTopics(["chat", `chat:${created.id}`]);
    applySession(created);
    setSessions((previous) => [{
      id: created.id, assistantId: created.assistantId, title: created.title,
      model: created.model, account: created.account, createdAt: created.createdAt,
      updatedAt: created.updatedAt, messageCount: created.nodes.length, lastMessage: null,
    }, ...previous]);
    return created;
  };

  const adoptOutcome = async (targetId: string, outcome: ChatTurnOutcome) => {
    const next = await api.chat.session(targetId);
    if (sessionIdRef.current === targetId || sessionIdRef.current === null) setSession(next);
    if (next.model) setModel((previous) => previous ?? next.model);
    if (next.account) setSessionAccount(next.account);
    if (chatAccounts.length === 0) void loadChatAccounts();
    const messageId = outcome.assistantMessage?.id;
    const message = next.nodes.flatMap((node) => node.variants).find((item) => item.id === messageId);
    if (message && message.status !== "streaming") {
      setLive(null);
      return;
    }
    setLive((previous) => previous && previous.turnId === outcome.turnId
      ? { ...previous, messageId }
      : { turnId: outcome.turnId, messageId, text: "", reasoning: "", status: "streaming" });
  };

  const reportError = (error: unknown, prefix: string) => {
    if (isElevationRequired(error)) {
      setNeedsElevation(true);
      return;
    }
    toast("error", `${prefix}：${errMsg(error)}`);
  };

  const elevate = async () => {
    setElevating(true);
    try {
      if (await requestDeveloperPassword()) {
        setNeedsElevation(false);
        await loadChatAccounts();
        await loadAssistants();
        await loadSessions(assistantIdRef.current);
      }
    } finally {
      setElevating(false);
    }
  };

  const historyImageCount = useMemo(() => {
    let count = 0;
    for (const node of session?.nodes ?? []) {
      const message = node.variants.find((item) => item.id === node.activeVariantId)
        ?? node.variants[node.variants.length - 1];
      if (!message) continue;
      count += message.attachments.filter((item) => item.kind === "image").length;
    }
    return count;
  }, [session]);

  const modelGroups = useMemo<ModelGroup[]>(() => {
    const sourceAccounts = preset ? chatAccounts.filter(isDeepSeekAccount) : chatAccounts;
    const presetCaps = {
      vision: true, files: false, reasoning: true, tools: true,
      maxContext: 1_000_000, maxOutput: 64_000, source: "vendor",
      reasoningMode: {
        kind: "toggle" as const, canDisable: true, efforts: [],
        minBudget: 0, maxBudget: 0, source: "vendor",
      },
    };
    const groups: ModelGroup[] = sourceAccounts
      .map((account) => ({
        name: account.name,
        label: account.label || account.name,
        vendor: account.vendor,
        models: account.modelList?.length
          ? account.modelList.map((item) => preset
              ? { ...item, capabilities: { ...item.capabilities, ...presetCaps } }
              : item)
          : (account.models ?? []).map((id) => ({
              id,
              capabilities: preset ? presetCaps : {
                vision: false, files: false, reasoning: false, tools: false,
                maxContext: 32768, maxOutput: 4096, source: "unknown",
              },
            })),
      }))
      .filter((group) => group.models.length > 0);
    if (preset && groups.length === 0 && sourceAccounts.length > 0) {
      groups.push({
        name: sourceAccounts[0].name,
        label: sourceAccounts[0].label || sourceAccounts[0].name,
        vendor: sourceAccounts[0].vendor,
        models: [{ id: "deepseek-flash", capabilities: presetCaps }],
      });
    }
    if (model && !groups.some((group) => group.models.some((item) => item.id === model))) {
      groups.push({
        name: sessionAccount ?? "",
        label: "当前服务",
        vendor: preset ? "deepseek" : "",
        models: [{
          id: model,
          capabilities: preset ? presetCaps : {
            vision: false, files: false, reasoning: false, tools: false,
            maxContext: 32768, maxOutput: 4096, source: "unknown",
          },
        }],
      });
    }
    return groups;
  }, [chatAccounts, model, sessionAccount, preset]);

  const currentCaps = useMemo(() => {
    for (const group of modelGroups) {
      for (const item of group.models) {
        if (item.id === model) return item.capabilities;
      }
    }
    return null;
  }, [modelGroups, model]);

  const contextUsage = useMemo(() => {
    const nodes = session?.nodes ?? [];
    let sessionInput = 0;
    let sessionOutput = 0;
    let last: { after: number; input: number; output: number; context?: ChatContextUsage } | null = null;
    for (let i = 0; i < nodes.length; i++) {
      const node = nodes[i];
      if (node.role !== "assistant") continue;
      const message = node.variants.find((item) => item.id === node.activeVariantId)
        ?? node.variants[node.variants.length - 1];
      if (!message?.usage) continue;
      const input = message.usage.input ?? 0;
      const output = message.usage.output ?? 0;
      sessionInput += input;
      sessionOutput += output;
      // 失败的消息也可能带着这一轮尝试过的上下文估算；它比上一轮成功用量更接近
      // 用户刚看到的“满了”现场。
      if (input > 0 || output > 0 || message.usage.context) {
        last = { after: i + 1, input, output, context: message.usage.context };
      }
    }
    // A live usage event measures the prompt through every persisted node; the
    // assistant text still streaming after it is trailing content.
    const liveEvent = liveUsage && session?.id === liveUsage.sessionId && live ? liveUsage : null;
    const sample = liveEvent && (liveEvent.input ?? 0) > 0
      ? { after: nodes.length, input: liveEvent.input, output: liveEvent.output ?? 0, context: liveEvent.context }
      : last;
    const context = sample?.context ?? null;
    const contextTotal = context ? context.system + context.history + context.attachments : null;
    let used: number | null = null;
    if (sample && sample.input > 0) {
      // Exact for what the provider measured (prompt + reply), plus a
      // character estimate of everything added since — the same model pi's
      // estimateContextTokens and dsh's projectedTokens use. While a reply
      // streams, its partial text is trailing content not yet in `nodes`.
      const trailing = trailingNodesTokens(nodes.slice(sample.after))
        + (live ? trailingTokens(live.text, live.reasoning) : 0);
      used = sample.input + sample.output + trailing;
    } else if (contextTotal != null && contextTotal > 0) {
      used = contextTotal;
    }
    return {
      used,
      estimated: !(sample && sample.input > 0) && contextTotal != null,
      context,
      lastOutput: liveEvent?.output ?? last?.output ?? null,
      sessionInput,
      sessionOutput,
    };
  }, [session, liveUsage, live]);

  const pickModel = async (accountName: string, modelId: string) => {
    setSessionAccount(accountName);
    setModel(modelId);
    setContextFull(false);
    if (!session) return;
    try {
      const next = await api.chat.updateSession(session.id, { account: accountName, model: modelId });
      setSession(next);
    } catch (error) {
      reportError(error, "切换模型失败");
    }
  };

  const pickReasoning = async (level: string) => {
    // 还没有会话时（欢迎页）先记在本地：第一次发送会用 ensureSession 把它带进新会话，
    // 不然点菜单看起来像没反应。
    setReasoningLevel(level);
    if (!session) return;
    try {
      setSession(await api.chat.updateSession(session.id, { reasoningLevel: level }));
    } catch (error) {
      setReasoningLevel(session.reasoningLevel ?? "");
      reportError(error, "切换思考挡位失败");
    }
  };

  const suggestions = currentAssistant?.quickPhrases?.length
    ? currentAssistant.quickPhrases.slice(0, 4).map((phrase) => ({
        icon: <FormatListBulletedIcon size={18} />,
        title: phrase,
        subtitle: "常用短语",
        prompt: phrase,
      }))
    : [
        { icon: <DeployedCodeIcon size={18} />, title: "解释一段代码", subtitle: "贴代码，我来讲清楚", prompt: "请解释下面这段代码：\n" },
        { icon: <EditIcon size={18} />, title: "改写一段文字", subtitle: "更清楚、更简短", prompt: "请把下面这段文字改得更清楚：\n" },
        { icon: <FormatListBulletedIcon size={18} />, title: "列一个计划", subtitle: "把目标拆成步骤", prompt: "帮我为下面这件事列一个可执行的计划：\n" },
        { icon: <ArchiveIcon size={18} />, title: "总结一份文档", subtitle: "PDF / Office 也行", prompt: "请总结这份文档的要点：\n" },
      ];

  const pickSuggestion = (prompt: string) => {
    setDraft(prompt);
    setFocusSignal((value) => value + 1);
  };

  const send = async () => {
    // 编辑模式下的 Enter/发送按钮是「保存修改」，不是新消息
    if (editTarget) {
      await saveEdit();
      return;
    }
    const text = draft.trim();
    if (!text && pending.length === 0) return;
    setBusy(true);
    // 刚发出的消息在末尾：跟滚重新接手。
    followRef.current = true;
    try {
      const target = await ensureSession();
      const outcome = await api.chat.send(target.id, {
        text,
        attachments: pending.map((item) => item.id),
        model: model ?? undefined,
        account: sessionAccount ?? undefined,
        requestId: requestId(),
        search: searchEnabled,
        searchProvider: searchEnabled && !preset ? (searchProvider ?? undefined) : undefined,
      });
      setDraft("");
      setPending([]);
      await adoptOutcome(target.id, outcome);
      void loadSessions(assistantId);
    } catch (error) {
      reportError(error, "发送失败");
    } finally {
      setBusy(false);
    }
  };

  const stop = async () => {
    if (!live) return;
    try {
      await api.chat.cancel(live.turnId);
    } catch (error) {
      toast("error", `停止失败：${errMsg(error)}`);
    }
  };

  const upload = async (file: File) => {
    setUploading(true);
    try {
      const target = await ensureSession();
      const attachment = await api.chat.uploadAttachment(target.id, file);
      setPending((previous) => [...previous, attachment]);
    } catch (error) {
      reportError(error, "上传失败");
    } finally {
      setUploading(false);
    }
  };

  const regenerate = async (nodeId: string, mode: "in_place" | "truncate_after") => {
    setConfirmRegenerate(null);
    if (!session) return;
    setBusy(true);
    try {
      const outcome = await api.chat.regenerate(session.id, {
        nodeId,
        mode,
        requestId: requestId(),
        search: searchEnabled,
        searchProvider: searchEnabled && !preset ? (searchProvider ?? undefined) : undefined,
      });
      await adoptOutcome(session.id, outcome);
      void loadSessions(assistantId);
    } catch (error) {
      reportError(error, "重新生成失败");
    } finally {
      setBusy(false);
    }
  };

  const startEdit = (nodeId: string, text: string) => {
    // A memoized MessageItem can hold an older closure; read the draft from the
    // ref so cancelling an edit restores what is actually in the box now.
    setDraftBeforeEdit(draftRef.current);
    setEditTarget({ nodeId, text });
    setDraft(text);
    setFocusSignal((value) => value + 1);
  };

  const cancelEdit = () => {
    setEditTarget(null);
    setDraft(draftBeforeEdit);
  };

  const saveEdit = async () => {
    if (!editTarget || !session) return;
    const text = draft.trim();
    if (!text) return;
    setBusy(true);
    try {
      const outcome = await api.chat.edit(session.id, {
        nodeId: editTarget.nodeId, text, requestId: requestId(),
      });
      setEditTarget(null);
      setDraft("");
      setDraftBeforeEdit("");
      await adoptOutcome(session.id, outcome);
    } catch (error) {
      reportError(error, "编辑失败");
    } finally {
      setBusy(false);
    }
  };

  const toggleSearch = () => {
    if (!searchConfigured) {
      toast("info", preset
        ? "这个角色使用 DeepSeek 官方搜索：先在账户页添加一个 DeepSeek 账户"
        : "还没配置搜索 key：去「聊天设置 → 联网搜索」填一个");
      return;
    }
    setSearchEnabled((value) => !value);
  };

  /// 长文本粘贴：包成 .txt 走附件上传，输入框只留一个附件条。
  const uploadText = async (text: string) => {
    const name = `粘贴文本-${text.length}字.txt`;
    await upload(new File([text], name, { type: "text/plain" }));
  };

  const removeNode = async () => {
    if (!deleteNodeTarget || !session) return;
    setBusy(true);
    try {
      setSession(await api.chat.deleteNode(session.id, deleteNodeTarget));
      setDeleteNodeTarget(null);
      void loadSessions(assistantId);
    } catch (error) {
      toast("error", `删除失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const switchVariant = async (nodeId: string, messageId: string) => {
    if (!session) return;
    try {
      setSession(await api.chat.switchVariant(session.id, nodeId, messageId));
    } catch (error) {
      toast("error", `切换版本失败：${errMsg(error)}`);
    }
  };

  const newSession = async () => {
    if (!currentAssistant) return;
    setBusy(true);
    try {
      const created = await api.chat.createSession({
        assistantId: currentAssistant.id,
        model: model ?? currentAssistant.model ?? undefined,
        account: currentAssistant.account ?? undefined,
      });
      setDraft("");
      setPending([]);
      setLive(null);
      setContextFull(false);
      applySession(created);
      await loadSessions(currentAssistant.id);
      setSidebarOpen(false);
    } catch (error) {
      toast("error", `新建会话失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const renameSession = async (title: string) => {
    if (!renameTarget) return;
    setBusy(true);
    try {
      const updated = await api.chat.updateSession(renameTarget.id, { title });
      setRenameTarget(null);
      if (session?.id === updated.id) setSession(updated);
      void loadSessions(assistantId);
    } catch (error) {
      toast("error", `重命名失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const forkSession = async (targetAssistantId: string, title: string) => {
    if (!forkTarget) return;
    setBusy(true);
    try {
      const created = await api.chat.forkSession(forkTarget.id, {
        assistantId: targetAssistantId,
        title,
      });
      ws.addTopics(["chat", `chat:${created.id}`]);
      setSessions((previous) => [{
        id: created.id, assistantId: created.assistantId, title: created.title,
        model: created.model, account: created.account, createdAt: created.createdAt,
        updatedAt: created.updatedAt, messageCount: created.nodes.length,
        lastMessage: null,
      }, ...previous]);
      applySession(created);
      setForkTarget(null);
      const name = assistants.find((item) => item.id === targetAssistantId)?.name ?? targetAssistantId;
      toast("success", `已分叉到「${name}」`);
    } catch (error) {
      toast("error", `分叉失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const handleImportFile = async (file: File) => {
    setBusy(true);
    try {
      const result = await api.chat.importSessions(file, assistantId);
      await loadSessions(assistantId);
      const first = result.imported[0];
      if (first) {
        const importedSession = await api.chat.session(first.id);
        ws.addTopics(["chat", `chat:${first.id}`]);
        applySession(importedSession);
      }
      const skipped = result.skipped.length > 0 ? `，跳过 ${result.skipped.length} 个` : "";
      toast("success", `导入了 ${result.imported.length} 个会话${skipped}`);
    } catch (error) {
      toast("error", `导入失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
      if (importInputRef.current) importInputRef.current.value = "";
    }
  };

  const exportCurrentSession = async () => {
    const summary = sessions.find((item) => item.id === sessionId);
    if (!summary) return;
    try {
      const blob = await api.chat.exportSession(summary.id);
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = url;
      link.download = `${summary.title || "会话"}.json`;
      link.click();
      URL.revokeObjectURL(url);
      toast("success", "已导出会话");
    } catch (error) {
      toast("error", `导出失败：${errMsg(error)}`);
    }
  };

  const deleteSession = async () => {
    if (!deleteSessionTarget) return;
    setBusy(true);
    try {
      await api.chat.deleteSession(deleteSessionTarget.id);
      setDeleteSessionTarget(null);
      const remaining = sessions.filter((item) => item.id !== deleteSessionTarget.id);
      setSessions(remaining);
      if (sessionId === deleteSessionTarget.id) {
        setSessionId(null);
        setSession(null);
        setLive(null);
        setDraft("");
        setPending([]);
      }
    } catch (error) {
      toast("error", `删除失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const switchAssistant = (id: string) => {
    if (id === assistantId) return;
    const next = assistants.find((item) => item.id === id);
    setAssistantId(id);
    setSessionId(null);
    setSession(null);
    setLive(null);
    setDraft("");
    setPending([]);
    const account = defaultAccountFor(next);
    setSessionAccount(account);
    setModel(defaultModelFor(next, account));
    setSidebarOpen(false);
  };

  const liveNodeId = live?.messageId
    ? session?.nodes.find((node) => node.variants.some((variant) => variant.id === live.messageId))?.id ?? null
    : null;
  const liveAttached = liveNodeId !== null;
  const openManager = () => setManagerOpen(true);

  return (
    <div className="chat-page">
      {mobile && sidebarOpen && <div className="chat-scrim" onClick={() => setSidebarOpen(false)} />}
      <div className={`chat-sidebar-wrap${mobile && sidebarOpen ? " open" : ""}`}>
        <ChatSidebar
          assistants={assistants}
          assistantId={assistantId}
          onAssistant={switchAssistant}
          onManageAssistants={openManager}
          onSettings={() => navigate("/chat/settings")}
          sessions={sessions}
          sessionId={sessionId}
          onSelect={(id) => {
            setSessionId(id);
            setLive(null);
            setDraft("");
            setPending([]);
            setSidebarOpen(false);
          }}
          onNew={() => void newSession()}
          onImport={() => importInputRef.current?.click()}
          onRename={setRenameTarget}
          onDelete={setDeleteSessionTarget}
          onClose={() => setSidebarOpen(false)}
        />
      </div>

      <div className="chat-main">
        <div className="chat-header">
          {mobile && (
            <button className="icon-btn" onClick={() => setSidebarOpen(true)} title="会话列表">
              <MenuIcon size={20} />
            </button>
          )}
          {currentAssistant && (
            <span className="chat-header-avatar"><AvatarView value={currentAssistant.avatar} /></span>
          )}
          <div className="chat-header-title">
            <div className="chat-header-name">{session?.title || currentAssistant?.name || "聊天"}</div>
            <div className="chat-header-sub">
              <span>{currentAssistant?.name ?? "默认助手"}</span>
              {model && <span className="chat-header-model">{model}</span>}
              {live ? " · 正在生成" : ""}
            </div>
          </div>
          <ContextMeter
            used={contextUsage.used}
            max={currentCaps?.maxContext ?? contextUsage.context?.max ?? 0}
            maxSource={currentCaps?.source ?? contextUsage.context?.source}
            estimated={contextUsage.estimated}
            context={contextUsage.context}
            lastOutput={contextUsage.lastOutput}
            sessionInput={contextUsage.sessionInput}
            sessionOutput={contextUsage.sessionOutput}
            disabled={!session}
          />
          <span className="spacer" />
          <button className="chat-header-new ripple-host" onClick={() => void newSession()} title="新建会话">
            <AddIcon size={16} />
            新会话
          </button>
          <span className="chat-header-actions">
            <button
              className="tool-btn chat-header-action ripple-host"
              aria-label="聊天设置"
              onClick={() => navigate("/chat/settings")}
              title="聊天设置"
            >
              <SettingsIcon size={20} />
            </button>
            {session && (
              <button
                className="tool-btn chat-header-action ripple-host"
                aria-label="会话操作"
                onClick={(event) => setSessionMenu(event.currentTarget)}
                title="会话操作"
              >
                <MoreVertIcon size={20} />
              </button>
            )}
          </span>
        </div>

        <PopupMenu open={sessionMenu !== null} anchor={sessionMenu} onClose={() => setSessionMenu(null)}>
          <PopupItem
            icon={<EditIcon size={16} />}
            onClick={() => {
              const summary = sessions.find((item) => item.id === sessionId);
              if (summary) setRenameTarget(summary);
              setSessionMenu(null);
            }}
          >
            重命名会话
          </PopupItem>
          <PopupItem
            icon={<ContentCopyIcon size={16} />}
            onClick={() => {
              const summary = sessions.find((item) => item.id === sessionId);
              if (summary) setForkTarget(summary);
              setSessionMenu(null);
            }}
          >
            分叉会话…
          </PopupItem>
          <PopupItem
            icon={<DownloadIcon size={16} />}
            onClick={() => {
              void exportCurrentSession();
              setSessionMenu(null);
            }}
          >
            导出会话
          </PopupItem>
          <PopupSep />
          <PopupItem
            icon={<DeleteIcon size={16} />}
            danger
            onClick={() => {
              const summary = sessions.find((item) => item.id === sessionId);
              if (summary) setDeleteSessionTarget(summary);
              setSessionMenu(null);
            }}
          >
            删除会话
          </PopupItem>
        </PopupMenu>

        {needsElevation ? (
          <div className="chat-elevation">
            <div className="chat-elevation-card">
              <span className="chat-elevation-icon"><LockIcon size={26} /></span>
              <h2>聊天接口需要开发者提权</h2>
              <p>
                当前开发者守卫是「全部 API」档：未提权时助手、会话与消息都会被拒绝。
                输入开发者密码后重试，本页不会保存密码。
              </p>
              <button className="btn btn-raised ripple-host" disabled={elevating} onClick={() => void elevate()}>
                {elevating ? "提权中…" : "输入开发者密码"}
              </button>
            </div>
          </div>
        ) : loadingChat ? (
          <div className="chat-loading">
            <span className="spinner" />
            <span>正在加载聊天…</span>
          </div>
        ) : !session ? (
          <div className="chat-welcome scroll">
            <div className="chat-welcome-card">
              <div className="chat-welcome-hero">
                <div className="chat-welcome-avatar-ring">
                  <span className="chat-welcome-avatar"><AvatarView value={currentAssistant?.avatar} /></span>
                </div>
                <div className="chat-welcome-copy">
                  <h1>{currentAssistant?.name ?? "默认助手"}</h1>
                  <p>{currentAssistant?.description || "发一条消息，开始这段对话。"}</p>
                  <div className="chat-welcome-chips">
                    <span className="chat-chip">{assistant?.id === "default" ? "默认助手" : "助手"}</span>
                    <span className="chat-chip">{model || "未选模型"}</span>
                    {currentAssistant?.openingMessage && <span className="chat-chip">有开场白</span>}
                  </div>
                </div>
              </div>
              {currentAssistant?.openingMessage && (
                <div className="chat-welcome-opening">
                  <Markdown content={currentAssistant.openingMessage} />
                </div>
              )}
              {preset && !presetReady && (
                <div className="chat-composer-note">
                  这个角色固定使用 DeepSeek 官方协议：先在账户页添加一个 DeepSeek 账户，再回来发消息。
                  <button className="btn btn-text" onClick={() => navigate("/accounts")}>去添加账户</button>
                </div>
              )}
              <div className="chat-welcome-label">可以这样开始</div>
              <div className="chat-suggestions">
                {suggestions.map((suggestion) => (
                  <button
                    key={suggestion.title}
                    className="chat-suggestion ripple-host"
                    onClick={() => pickSuggestion(suggestion.prompt)}
                  >
                    <span className="chat-suggestion-icon">{suggestion.icon}</span>
                    <span className="chat-suggestion-title">{suggestion.title}</span>
                    <span className="chat-suggestion-sub">{suggestion.subtitle}</span>
                  </button>
                ))}
              </div>
              <div className="chat-welcome-hint">Enter 发送 · Shift+Enter 换行 · 支持图片、PDF、Office 与长文本附件</div>
            </div>
          </div>
        ) : (
          <div className="chat-stage">
            <div
              className="chat-messages scroll"
            ref={scrollRef}
            onWheel={(event) => {
              // 一有上翻意图就立刻放开，不留余量——原来看的是 80px 内算「还在末尾」，
              // 手感是先被拽回去一段才挣脱。
              if (event.deltaY < 0) followRef.current = false;
            }}
            onTouchMove={() => {
              // 手指一动就交出跟滚，避免缓动和惯性滚动抢位置；
              // 拖回末尾时 onScroll 会重新接手。
              followRef.current = false;
            }}
            onScroll={(event) => {
              const el = event.currentTarget;
              // 位置正是跟滚写进去的 → 这次滚动不是用户干的，保持现状。
              // 旧实现在这里无条件改写 follow，平滑跟滚会被自己的事件打断。
              if (Math.abs(el.scrollTop - expectedTopRef.current) <= 2) return;
              // 只要不是刚好贴底就立刻解锁；到底了才重新接手。
              followRef.current = el.scrollHeight - el.scrollTop - el.clientHeight <= 2;
            }}
          >
            {(() => {
              let previousDay = "";
              return session.nodes.map((node) => {
                const label = dayLabel(node.createdAt);
                const showDay = label !== previousDay;
                previousDay = label;
                const isLive = live !== null && node.id === liveNodeId;
                return (
                  <Fragment key={node.id}>
                    {showDay && <div className="chat-day"><span>{label}</span></div>}
                    <MessageItem
                      node={node}
                      assistant={currentAssistant ?? FALLBACK_ASSISTANT}
                      streaming={isLive}
                      liveContent={isLive ? live?.text : undefined}
                      liveReasoning={isLive ? live?.reasoning : undefined}
                      liveTool={isLive ? live?.tool : undefined}
                      liveBlocks={isLive ? live?.blocks : undefined}
                      onRegenerate={(nodeId, mode) => setConfirmRegenerate({ nodeId, mode })}
                      onEdit={(nodeId, text) => startEdit(nodeId, text)}
                      onDelete={(nodeId) => setDeleteNodeTarget(nodeId)}
                      onSwitchVariant={(nodeId, messageId) => void switchVariant(nodeId, messageId)}
                      user={profile}
                      editingNodeId={editTarget?.nodeId ?? null}
                      onOpenAttachment={openAttachment}
                    />
                  </Fragment>
                );
              });
            })()}
            {live && !liveAttached && (
              <LiveBubble assistant={currentAssistant} text={live.text} reasoning={live.reasoning} tool={live.tool} sources={live.sources} blocks={live.blocks} />
            )}
            </div>
            {preview && (
              <AttachmentPreview key={preview.id} attachment={preview} onClose={() => setPreview(null)} />
            )}
          </div>
        )}

        {!needsElevation && !loadingChat && (
          <div className={`chat-composer-wrap${session ? " chat-composer-wrap--conversation" : ""}`}>
            {preset && !presetReady && (
              <div className="chat-composer-note">
                这个角色固定使用 DeepSeek 官方协议：先在账户页添加一个 DeepSeek 账户。
                <button className="btn btn-text" onClick={() => navigate("/accounts")}>去添加账户</button>
              </div>
            )}
            {contextFull && (
              <div className="chat-composer-note chat-context-full">
                <span>上下文已满，这轮没有发送。新建会话，或从消息菜单里「从这里重新生成」后继续。</span>
                <span className="chat-context-full-actions">
                  <button className="btn btn-text" onClick={() => void newSession()}>新建会话</button>
                  <button className="btn btn-text" onClick={() => setContextFull(false)}>知道了</button>
                </span>
              </div>
            )}
            <Composer
              draft={draft}
              onDraft={setDraft}
              onSend={() => void send()}
              onStop={() => void stop()}
              streaming={live !== null}
              disabled={!canSend}
              groups={modelGroups}
              account={sessionAccount}
              model={model}
              onPick={(accountName, modelId) => void pickModel(accountName, modelId)}
              onManage={() => navigate("/chat/settings")}
              onAdd={() => navigate("/chat/settings?add=1")}
              pending={pending}
              onUpload={(file) => void upload(file)}
              onRemove={(id) => setPending((previous) => previous.filter((item) => item.id !== id))}
              uploading={uploading}
              quickPhrases={currentAssistant?.quickPhrases ?? []}
              focusSignal={focusSignal}
              historyImages={historyImageCount}
              reasoningLevel={reasoningLevel}
              onReasoningLevel={(level) => void pickReasoning(level)}
              onUploadText={(text) => void uploadText(text)}
              editing={editTarget !== null}
              onCancelEdit={cancelEdit}
              searchEnabled={searchEnabled}
              searchConfigured={searchConfigured}
              onToggleSearch={toggleSearch}
              searchOfficial={preset}
              searchProvider={searchProvider ?? undefined}
              searchProviderName={searchProviderName}
              searchProviders={searchStatus?.providers ?? []}
              onPickSearch={pickSearch}
            />
          </div>
        )}
      </div>

      <input
        ref={importInputRef}
        type="file"
        accept=".zip,.json,application/zip,application/json"
        style={{ display: "none" }}
        onChange={(event) => {
          const file = event.target.files?.[0];
          if (file) void handleImportFile(file);
        }}
      />

      <ForkSessionDialog
        session={forkTarget}
        assistants={assistants}
        busy={busy}
        onCancel={() => setForkTarget(null)}
        onConfirm={(targetAssistantId, title) => void forkSession(targetAssistantId, title)}
      />

      <RenameSessionDialog
        session={renameTarget}
        busy={busy}
        onCancel={() => setRenameTarget(null)}
        onConfirm={(title) => void renameSession(title)}
      />

      <ConfirmDialog
        open={deleteSessionTarget !== null}
        title="删除会话"
        message={`删除「${deleteSessionTarget?.title ?? ""}」及其全部消息与附件？这个操作不能撤销。`}
        confirmLabel="删除"
        danger
        busy={busy}
        onConfirm={() => void deleteSession()}
        onCancel={() => setDeleteSessionTarget(null)}
      />

      <ConfirmDialog
        open={deleteNodeTarget !== null}
        title="删除消息"
        message="删除这条消息以及它之后的所有消息？这个操作不能撤销。"
        confirmLabel="删除"
        danger
        busy={busy}
        onConfirm={() => void removeNode()}
        onCancel={() => setDeleteNodeTarget(null)}
      />

      <ConfirmDialog
        open={confirmRegenerate !== null}
        title={confirmRegenerate?.mode === "in_place" ? "重新生成当前回复" : "从这里重新生成"}
        message={confirmRegenerate?.mode === "in_place"
          ? "只给当前回复加一个新版本，后续消息仍然基于旧回复；可以随时用 ‹ › 切回。"
          : "这条消息之后的内容会被删除，然后在当前位置重新生成。"}
        confirmLabel="继续"
        busy={busy}
        onConfirm={() => confirmRegenerate && void regenerate(confirmRegenerate.nodeId, confirmRegenerate.mode)}
        onCancel={() => setConfirmRegenerate(null)}
      />

      <AssistantManagerDialog
        open={managerOpen}
        assistants={assistants}
        onClose={() => setManagerOpen(false)}
        onCreate={() => {
          setManagerOpen(false);
          setAssistantDialog({ assistant: null });
        }}
        onEdit={(item) => {
          setManagerOpen(false);
          setAssistantDialog({ assistant: item });
        }}
        onChanged={() => void loadAssistants()}
        onDeleted={(id) => {
          void loadAssistants();
          if (id === assistantId) switchAssistant("default");
        }}
      />

      <AssistantDialog
        open={assistantDialog !== null}
        assistant={assistantDialog?.assistant ?? null}
        onClose={() => setAssistantDialog(null)}
        onSaved={(saved, isNew) => {
          setAssistantDialog(null);
          void loadAssistants(isNew ? saved.id : undefined);
          if (isNew) switchAssistant(saved.id);
        }}
        onDeleted={(id) => {
          setAssistantDialog(null);
          void loadAssistants();
          if (id === assistantId) switchAssistant("default");
        }}
      />

    </div>
  );
}