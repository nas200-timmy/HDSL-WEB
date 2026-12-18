/*
 * 应急 Agent 独立整页工作台（/rescue）。不套面板 Decorator，布局：
 * 左侧会话栏 + 居中对话流 + 底部输入卡 + 可收起右侧面板（文件改动 / 任务 / 子 Agent）。
 */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { withBase } from "../base";
import {
  AddIcon,
  ArrowBackIcon,
  CloseIcon,
  ContentCopyIcon,
  InfoIcon,
  MenuIcon,
  MoreVertIcon,
  SettingsIcon,
  TerminalIcon,
} from "../components/icons";
import { TerminalWindow, type TerminalTargetInfo } from "../components/TerminalWindow";
import { api } from "../api";
import { Markdown } from "../pages/chat/Markdown";
import {
  rescueApi,
  subscribeRescueStream,
  type RescueBootstrap,
  type RescueCheckpoint,
  type RescueEvent,
  type RescueOverview,
  type RescueSession,
  type RescueSessionItem,
  type RescueStatus,
  type RescueStreamHandle,
} from "./rescueApi";
import "./workbench.css";

type ToolStatus = "running" | "done" | "error" | "rejected";
type TimelineItem =
  | { key: string; kind: "user"; text: string; images?: string[] }
  | { key: string; kind: "assistant"; text: string }
  | { key: string; kind: "thinking"; text: string }
  | { key: string; kind: "tool"; id: string; name: string; args?: string; detail?: string; status: ToolStatus; startedAt?: number; finishedAt?: number }
  | { key: string; kind: "error"; text: string }
  | { key: string; kind: "compaction"; text: string }
  | { key: string; kind: "notice"; text: string };

type AgentRow = { id: string; description: string; type: string; status: string; result?: string };
type TaskRow = { id: string; command: string; status: string; exitCode: number; startedAt: number; finishedAt: number };

let seq = 0;
const nk = () => `k${++seq}`;

const MODES = [
  { id: "ask", label: "始终询问", desc: "仅自动读取，其余操作逐一向你确认" },
  { id: "auto_edit", label: "必要时询问", desc: "自动完成常规修改和命令；高危操作、提问和计划仍会问你" },
  { id: "yolo", label: "完全自动", desc: "所有操作和判断自动完成；只有计划模式下的计划仍会等你审阅" },
];

const SLASH = [
  { cmd: "/new", desc: "创建新会话", alias: "/clear" },
  { cmd: "/plan", desc: "切换计划模式 开/关" },
  { cmd: "/compact", desc: "压缩会话历史" },
  { cmd: "/undo", desc: "撤销上一条提示词" },
  { cmd: "/fork", desc: "分叉会话" },
  { cmd: "/export", desc: "导出会话为 Markdown" },
  { cmd: "/status", desc: "显示当前会话状态" },
  { cmd: "/help", desc: "查看全部命令" },
];

export function RescueWorkbench() {
  const [status, setStatus] = useState<RescueStatus | null>(null);
  const [bootstrap, setBootstrap] = useState<RescueBootstrap | null>(null);
  const [sessions, setSessions] = useState<RescueSessionItem[]>([]);
  const [current, setCurrent] = useState<RescueSession | null>(null);
  const [timeline, setTimeline] = useState<TimelineItem[]>([]);
  const [input, setInput] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [sending, setSending] = useState(false);
  const [approval, setApproval] = useState<RescueEvent | null>(null);
  const [rejectReason, setRejectReason] = useState("");
  const [question, setQuestion] = useState<RescueEvent | null>(null);
  const [answers, setAnswers] = useState<Record<number, string[]>>({});
  const [planRequest, setPlanRequest] = useState<RescueEvent | null>(null);
  const [planFeedback, setPlanFeedback] = useState("");
  const [todos, setTodos] = useState<{ title: string; status: string }[]>([]);
  const [planMode, setPlanMode] = useState(false);
  const [tasks, setTasks] = useState<TaskRow[]>([]);
  const [agents, setAgents] = useState<Record<string, AgentRow>>({});
  const [rightOpen, setRightOpen] = useState(false);
  const [rightTab, setRightTab] = useState<"files" | "changes" | "tasks" | "agents">("files");
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [menuOpen, setMenuOpen] = useState(false);
  const [attachments, setAttachments] = useState<{ name: string; dataUrl: string }[]>([]);
  const [activeWorkspace, setActiveWorkspace] = useState("");
  const [workspaces, setWorkspaces] = useState<string[]>([]);
  const [workspaceModal, setWorkspaceModal] = useState(false);
  const [workspaceInput, setWorkspaceInput] = useState("");
  const [elevateOpen, setElevateOpen] = useState(false);
  const [elevatePassword, setElevatePassword] = useState("");
  const [elevateError, setElevateError] = useState<string | null>(null);
  const [elevateBusy, setElevateBusy] = useState(false);
  const [renameOpen, setRenameOpen] = useState(false);
  const [renameValue, setRenameValue] = useState("");
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [diffPath, setDiffPath] = useState<string | null>(null);
  const [slashIndex, setSlashIndex] = useState(0);
  const [slashClosed, setSlashClosed] = useState(false);
  const [mentionItems, setMentionItems] = useState<string[]>([]);
  const [mentionIndex, setMentionIndex] = useState(0);
  const [todoOpen, setTodoOpen] = useState(false);
  const [draftMode, setDraftMode] = useState("ask");
  const [modeMenuOpen, setModeMenuOpen] = useState(false);
  const [fileEntries, setFileEntries] = useState<{ name: string; path: string; dir: boolean; size?: number }[]>([]);
  const [filePath, setFilePath] = useState("");
  const [openFile, setOpenFile] = useState<{ path: string; content: string; size: number } | null>(null);
  const [previewMode, setPreviewMode] = useState(true);
  const [fileError, setFileError] = useState<string | null>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [diagOpen, setDiagOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [overview, setOverview] = useState<RescueOverview | null>(null);
  const [checkpoints, setCheckpoints] = useState<RescueCheckpoint[]>([]);
  const [terminalTarget, setTerminalTarget] = useState<TerminalTargetInfo | null>(null);
  const streamRef = useRef<(RescueStreamHandle & { sessionId: string }) | null>(null);
  const bottomRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const currentRef = useRef<RescueSession | null>(null);
  currentRef.current = current;
  const bootstrapRef = useRef<RescueBootstrap | null>(null);
  bootstrapRef.current = bootstrap;
  const runningRef = useRef(false);
  runningRef.current = !!status?.running;

  const scrollBottom = useCallback(() => {
    requestAnimationFrame(() => bottomRef.current?.scrollIntoView({ behavior: "smooth", block: "end" }));
  }, []);

  const handleEvent = useCallback(
    (event: RescueEvent) => {
      if (event.contextWindow != null || event.contextTokens != null || event.contextPercent != null) {
        setCurrent((c) => (c ? {
          ...c,
          contextWindow: event.contextWindow ?? c.contextWindow,
          contextTokens: event.contextTokens ?? c.contextTokens,
          contextPercent: event.contextPercent ?? c.contextPercent,
        } : c));
      }
      switch (event.type) {
        case "thinking_delta":
          setTimeline((prev) => appendDelta(prev, "thinking", event.text ?? ""));
          scrollBottom();
          break;
        case "assistant_delta":
          setTimeline((prev) => appendDelta(prev, "assistant", event.text ?? ""));
          scrollBottom();
          break;
        case "tool_call":
          setTimeline((prev) => upsertTool(prev, event, "running", Date.now()));
          scrollBottom();
          break;
        case "tool_result":
          setTimeline((prev) => upsertTool(prev, event, event.isError ? "error" : "done", Date.now()));
          scrollBottom();
          break;
        case "tool_rejected":
          setTimeline((prev) => upsertTool(prev, event, "rejected"));
          break;
        case "approval_request":
          setApproval(event);
          setRejectReason("");
          scrollBottom();
          break;
        case "approval_resolved":
          setApproval((prev) => (prev && (!event.approvalId || prev.approvalId === event.approvalId) ? null : prev));
          break;
        case "question_request":
          setQuestion(event);
          setAnswers({});
          scrollBottom();
          break;
        case "plan_request":
          setPlanRequest(event);
          setPlanFeedback("");
          scrollBottom();
          break;
        case "state":
          if (event.todos) setTodos(event.todos);
          if (typeof event.planMode === "boolean") setPlanMode(event.planMode);
          if (event.tasks) setTasks(event.tasks);
          break;
        case "title_changed":
        case "title":
          if (event.title) {
            setCurrent((c) => (c ? { ...c, title: event.title! } : c));
            setSessions((prev) => prev.map((s2) => (s2.id === currentRef.current?.id ? { ...s2, title: event.title! } : s2)));
          }
          break;
        case "workspace_changed":
          if (event.workspace) {
            setCurrent((c) => (c ? { ...c, workspace: event.workspace } : c));
            setActiveWorkspace(event.workspace);
          }
          break;
        case "background_task":
          setTimeline((prev) => [...prev, { key: nk(), kind: "notice", text: `后台任务 ${event.id ?? ""} ${event.status ?? "结束"}${event.command ? `：${event.command}` : ""}` }]);
          if (currentRef.current) void rescueApi.openSession(currentRef.current.id).then((sess) => setTasks(sess.tasks ?? [])).catch(() => {});
          break;
        case "model_changed":
          if (event.model) setCurrent((c) => (c ? { ...c, model: event.model! } : c));
          if (event.connectionId) setCurrent((c) => (c ? { ...c, connectionId: event.connectionId } : c));
          break;
        case "mode_changed":
        case "permission_mode":
          if (event.mode) setCurrent((c) => (c ? { ...c, permissionMode: event.mode! } : c));
          break;
        case "subagent_start":
          if (event.id) {
            setAgents((prev) => ({
              ...prev,
              [event.id!]: {
                id: event.id!,
                description: event.description ?? "subagent",
                type: event.subagentType ?? "coder",
                status: "running",
              },
            }));
            setRightTab("agents");
          }
          break;
        case "subagent_end":
          if (event.id) {
            setAgents((prev) => ({
              ...prev,
              [event.id!]: {
                ...(prev[event.id!] ?? { id: event.id!, description: "subagent", type: "coder" }),
                status: event.status ?? "done",
                result: event.result,
              },
            }));
          }
          break;
        case "compaction":
          setTimeline((prev) => [...prev, { key: nk(), kind: "compaction", text: event.summary ?? "上下文已压缩" }]);
          break;
        case "turn_finished":
        case "turn_end":
          setApproval(null);
          setPlanRequest(null);
          setCurrent((c) => (c ? { ...c, running: false } : c));
          break;
        case "error":
          setTimeline((prev) => [...prev, { key: nk(), kind: "error", text: event.message ?? "发生错误" }]);
          setCurrent((c) => (c ? { ...c, running: false } : c));
          break;
        default:
          break;
      }
    },
    [scrollBottom],
  );

  const stopStream = useCallback(() => {
    streamRef.current?.stop();
    streamRef.current = null;
  }, []);

  const ensureStream = useCallback(
    (sessionId: string): Promise<void> => {
      const existing = streamRef.current;
      if (existing && existing.sessionId === sessionId) return existing.ready;
      stopStream();
      const h = subscribeRescueStream(sessionId, handleEvent);
      streamRef.current = { ...h, sessionId };
      return h.ready;
    },
    [handleEvent, stopStream],
  );

  useEffect(() => () => stopStream(), [stopStream]);

  const applySession = useCallback(
    (session: RescueSession) => {
      setCurrent(session);
      setTimeline(historyToTimeline(session));
      setTodos(session.todos ?? []);
      setPlanMode(!!session.planMode);
      setTasks(session.tasks ?? []);
      if (session.workspace) setActiveWorkspace(session.workspace);
      if (session.permissionMode) setDraftMode(session.permissionMode);
      setApproval(session.pendingApproval ?? null);
      setQuestion(session.pendingQuestion ?? null);
      setPlanRequest(session.pendingPlan ?? null);
    },
    [],
  );

  const openSession = useCallback(
    async (id: string) => {
      setError(null);
      setSidebarOpen(false);
      try {
        const session = await rescueApi.openSession(id);
        applySession(session);
        if (runningRef.current) await ensureStream(id);
        setTimeout(scrollBottom, 60);
      } catch (e) {
        setError(e instanceof Error ? e.message : "打开会话失败");
      }
    },
    [applySession, ensureStream, scrollBottom],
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
    const connectionId = b.defaultConnectionId ?? b.connections[0]?.id;
    if (!connectionId) {
      setError("没有可用模型账户，请先在面板「账户」中添加");
      return null;
    }
    try {
      const session = await rescueApi.createSession("新会话", connectionId, null, draftMode, activeWorkspace || b.defaultWorkspace || b.workspace);
      setSessions((prev) => [
        { id: session.id, title: session.title, model: session.model, createdAt: Date.now(), running: false },
        ...prev,
      ]);
      applySession(session);
      if (status?.running) await ensureStream(session.id);
      setTimeout(() => inputRef.current?.focus(), 50);
      return session;
    } catch (e) {
      setError(e instanceof Error ? e.message : "创建会话失败");
      return null;
    }
  }, [activeWorkspace, applySession, draftMode, ensureStream, status?.running]);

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
    if (!status?.running) {
      stopStream();
    }
  }, [status?.running, stopStream]);


  const runCommand = useCallback(
    async (raw: string) => {
      const [cmd, ...rest] = raw.trim().split(/\s+/);
      const arg = rest.join(" ");
      const cur = currentRef.current;
      if (cmd === "/new" || cmd === "/clear") {
        await createNewSession();
        return true;
      }
      if (cmd === "/status") {
        setTimeline((prev) => [
          ...prev,
          {
            key: nk(),
            kind: "assistant",
            text: `- 模型：${cur?.model ?? "—"}\n- 权限模式：${cur?.permissionMode ?? "—"}\n- Plan 模式：${planMode ? "开" : "关"}\n- 工作区：${status?.workspace ?? "—"}\n- 会话：${cur?.title ?? "—"}`,
          },
        ]);
        return true;
      }
      if (cmd === "/help") {
        setTimeline((prev) => [
          ...prev,
          { key: nk(), kind: "assistant", text: SLASH.map((s) => `- \`${s.cmd}\` ${s.desc}`).join("\n") },
        ]);
        return true;
      }
      if (cmd === "/plan") {
        if (!cur) return true;
        if (arg === "on" || arg === "off") {
          const on = arg === "on";
          await rescueApi.setPlanMode(cur.id, on);
          setPlanMode(on);
        } else {
          const next = !planMode;
          await rescueApi.setPlanMode(cur.id, next);
          setPlanMode(next);
        }
        return true;
      }
      if (cmd === "/compact") {
        if (!cur) return true;
        const updated = await rescueApi.compact(cur.id, arg || undefined);
        applySession(updated);
        return true;
      }
      if (cmd === "/undo") {
        if (!cur) return true;
        const updated = await rescueApi.undo(cur.id);
        applySession(updated);
        return true;
      }
      if (cmd === "/fork") {
        if (!cur) return true;
        const fork = await rescueApi.forkSession(cur.id);
        setSessions((prev) => [
          { id: fork.id, title: fork.title, model: fork.model, createdAt: Date.now(), running: false },
          ...prev,
        ]);
        applySession(fork);
        if (runningRef.current) await ensureStream(fork.id);
        return true;
      }
      if (cmd === "/export") {
        if (!cur) return true;
        const { markdown } = await rescueApi.exportMd(cur.id);
        const blob = new Blob([markdown], { type: "text/markdown;charset=utf-8" });
        const a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = `${cur.title || "rescue"}.md`;
        a.click();
        URL.revokeObjectURL(a.href);
        return true;
      }
      if (cmd === "/model") {
        setError("模型切换请在面板账户中配置后新建会话");
        return true;
      }
      return false;
    },
    [applySession, ensureStream, planMode],
  );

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

  const send = async (delivery: "queue" | "steer" = "queue") => {
    const text = input.trim();
    if ((!text && attachments.length === 0) || sending || !status?.running || !bootstrap) return;
    if (text.startsWith("/") && attachments.length === 0 && !current?.running) {
      try {
        if (await runCommand(text)) {
          setInput("");
          return;
        }
      } catch (e) {
        setError(e instanceof Error ? e.message : "命令执行失败");
        return;
      }
    }
    const imageUrlsNow = attachments.map((a) => a.dataUrl);
    if (current?.running) {
      try {
        setTimeline((prev) => [...prev, { key: nk(), kind: "user", text, images: imageUrlsNow.length > 0 ? imageUrlsNow : undefined }]);
        setInput("");
        setAttachments([]);
        await rescueApi.sendMessage(current.id, text, imageUrlsNow, delivery);
        scrollBottom();
      } catch (e) {
        setError(e instanceof Error ? e.message : "排队/注入失败");
      }
      return;
    }
    setSending(true);
    setError(null);
    try {
      let target = current;
      if (!target) {
        const connectionId = bootstrap.defaultConnectionId ?? bootstrap.connections[0]?.id;
        if (!connectionId) throw new Error("没有可用模型账户，请先在面板「账户」中添加");
        const created = await rescueApi.createSession("新会话", connectionId, null, draftMode, activeWorkspace);
        setSessions((prev) => [
          { id: created.id, title: created.title, model: created.model, createdAt: Date.now(), running: true },
          ...prev,
        ]);
        setTimeline([]);
        applySession(created);
        target = created;
        await ensureStream(created.id);
      } else {
        await ensureStream(target.id);
      }
      const imageUrls = attachments.map((a) => a.dataUrl);
      setTimeline((prev) => [...prev, { key: nk(), kind: "user", text, images: imageUrls.length > 0 ? imageUrls : undefined }]);
      setInput("");
      setAttachments([]);
      setSlashClosed(false);
      setCurrent((c) => (c ? { ...c, running: true } : c));
      scrollBottom();
      const res = await rescueApi.sendMessage(target.id, text, imageUrls);
      if (!res.started) {
        setCurrent((c) => (c ? { ...c, running: false } : c));
        setError("当前会话仍有上一回合在执行");
      }
    } catch (e) {
      setTimeline((prev) => [...prev, { key: nk(), kind: "error", text: e instanceof Error ? e.message : "发送失败" }]);
      setCurrent((c) => (c ? { ...c, running: false } : c));
    } finally {
      setSending(false);
    }
  };

  const approve = useCallback(
    (choice: string) => {
      const cur = currentRef.current;
      if (!cur || !approval?.approvalId) return;
      const answeredId = approval.approvalId;
      const reason = choice === "reject_with_reason" ? rejectReason : undefined;
      rescueApi
        .approve(cur.id, answeredId, choice, reason)
        // Only clear if the card still shows the approval we answered; a second
        // approval for the next tool call may already have arrived over SSE.
        .then(() => setApproval((prev) => (prev?.approvalId === answeredId ? null : prev)))
        .catch((e) => setError(e instanceof Error ? e.message : "提交审批失败"));
    },
    [approval?.approvalId, rejectReason],
  );

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement | null;
      const typing = t && (t.tagName === "INPUT" || t.tagName === "TEXTAREA" || t.isContentEditable);
      if (approval && !typing) {
        if (e.key === "1") approve("once");
        else if (e.key === "2") approve("session");
        else if (e.key === "3") approve("reject");
        else if (e.key === "4") document.getElementById("rw-reject-reason")?.focus();
        else if (e.key === "Escape") approve("reject");
      } else if (e.key === "Escape" && currentRef.current?.running) {
        void rescueApi.cancel(currentRef.current.id);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [approval, approve]);

  const submitQuestion = async () => {
    const cur = currentRef.current;
    if (!cur || !question?.id) return;
    const qs = question.questions ?? [];
    const payload = qs.map((q, i) => ({
      question: q.question,
      answer: (answers[i] ?? []).join(", "),
    }));
    try {
      const answeredId = question.id;
      await rescueApi.answerQuestion(cur.id, answeredId, payload);
      setQuestion((prev) => (prev?.id === answeredId ? null : prev));
      setAnswers({});
    } catch (e) {
      setError(e instanceof Error ? e.message : "提交回答失败");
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
    const map = new Map<string, { kind: string; diff: string }>();
    for (const item of timeline) {
      if (item.kind === "tool" && (item.name === "Write" || item.name === "Edit")) {
        try {
          const a = JSON.parse(item.args || "{}");
          if (a.path) {
            const detail = item.detail ?? "";
            const idx = detail.indexOf("--- a/");
            map.set(String(a.path), {
              kind: item.name === "Write" ? "写入" : "编辑",
              diff: idx >= 0 ? detail.slice(idx) : "",
            });
          }
        } catch {
          // ignore malformed args
        }
      }
    }
    return Array.from(map.entries());
  }, [timeline]);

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

  const addImages = (files: FileList | File[]) => {
    const list = Array.from(files).filter((f) => f.type.startsWith("image/"));
    for (const f of list.slice(0, 8 - attachments.length)) {
      const reader = new FileReader();
      reader.onload = () => {
        const dataUrl = String(reader.result ?? "");
        if (dataUrl) setAttachments((prev) => prev.length >= 8 ? prev : [...prev, { name: f.name, dataUrl }]);
      };
      reader.readAsDataURL(f);
    }
  };

  const mentionMatch = input.match(/(?:^|\s)@([^\s@]*)$/);
  const mentionQuery = mentionMatch ? mentionMatch[1] : null;
  useEffect(() => {
    if (mentionQuery === null) { setMentionItems([]); return; }
    let alive = true;
    const t = setTimeout(() => {
      void rescueApi.searchFiles(mentionQuery, currentRef.current?.id)
        .then((res) => { if (alive) { setMentionItems(res.paths.slice(0, 30)); setMentionIndex(0); } })
        .catch(() => { if (alive) setMentionItems([]); });
    }, 120);
    return () => { alive = false; clearTimeout(t); };
  }, [mentionQuery]);

  const insertMention = (path: string) => {
    setInput((prev) => prev.replace(/@([^\s@]*)$/, `@${path} `));
    setMentionItems([]);
    inputRef.current?.focus();
  };

  const doElevate = async () => {
    if (!elevatePassword || elevateBusy) return;
    setElevateBusy(true);
    setElevateError(null);
    try {
      await api.elevateDeveloper(elevatePassword);
      if (currentRef.current) {
        try { await rescueApi.elevate(currentRef.current.id, elevatePassword); } catch { /* session scope optional */ }
      }
      setElevatePassword("");
      setElevateOpen(false);
      setSettingsOpen(false);
      setError(null);
    } catch (e) {
      setElevateError(e instanceof Error ? e.message : "验证失败");
    } finally {
      setElevateBusy(false);
    }
  };

  const filteredSessions = sessions.filter((s) =>
    !search.trim() || s.title.toLowerCase().includes(search.trim().toLowerCase()),
  );
  const running = current?.running || sending;
  const slashQuery = input.startsWith("/") && !input.includes(" ") && !slashClosed ? input : null;
  const slashItems = slashQuery ? SLASH.filter((s) => s.cmd.startsWith(slashQuery) || (s.alias ?? "").startsWith(slashQuery)) : [];
  useEffect(() => { setSlashIndex(0); }, [slashQuery]);

  return (
    <div className="rw-root">
      {sidebarOpen && <div className="rw-scrim" onClick={() => setSidebarOpen(false)} />}
      <aside className={`rw-sidebar${sidebarOpen ? " open" : ""}`}>
        <div className="rw-side-top">
          <span className="rw-logo">⚡</span>
          <span className="rw-brand">应急 Agent</span>
          <span className={`rw-dot ${status?.running ? "on" : ""}`} title={status?.running ? "运行中" : "已停止"} />
          <button className="rw-icon-btn" title="返回面板" onClick={() => (window.location.href = withBase("/instances?view=brands&brand=rescue"))}>
            <ArrowBackIcon size={16} />
          </button>
        </div>
        <button className="rw-new-chat" disabled={!status?.running} onClick={() => void createNewSession()}>
          <AddIcon size={16} /> 新建会话
        </button>
        <div className="rw-search">
          <input placeholder="搜索会话" value={search} onChange={(e) => setSearch(e.target.value)} />
        </div>
        <div className="rw-group-title">项目 / 工作区</div>
        <div className="rw-workspace-row">
          <select
            className="rw-workspace-select"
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
            {Array.from(new Set([...(workspaces.length ? workspaces : []), activeWorkspace].filter(Boolean))).map((w) => (
              <option key={w} value={w}>{w}</option>
            ))}
          </select>
          <button className="rw-icon-btn" title="添加工作区" onClick={() => { setWorkspaceInput(""); setWorkspaceModal(true); }}>＋</button>
        </div>
        <div className="rw-group-title">会话</div>
        <div className="rw-session-list">
          {filteredSessions.length === 0 && <div className="rw-empty-small">暂无会话</div>}
          {filteredSessions.map((s) => (
            <button
              key={s.id}
              className={`rw-session${current?.id === s.id ? " active" : ""}`}
              onClick={() => void openSession(s.id)}
            >
              <span className="rw-session-name">{s.title}</span>
              <span className="rw-session-meta">{s.model}</span>
              {current?.id === s.id && current.running && <span className="rw-dot on small" />}
            </button>
          ))}
        </div>
        <div className="rw-side-foot">
          {status?.running ? (
            <span className="rw-tag on">运行中</span>
          ) : (
            <span className="rw-tag">已停止</span>
          )}
          <button className="rw-foot-btn" onClick={() => setSettingsOpen(true)}>
            <SettingsIcon size={15} /> 设置与授权
          </button>
          <button
            className="rw-foot-btn"
            onClick={() => setTerminalTarget({ kind: "rescue", id: "rescue", name: "应急 Agent" })}
          >
            <TerminalIcon size={15} /> 终端
          </button>
        </div>
      </aside>

      <main className="rw-main">
        <header className="rw-topbar">
          <button className="rw-icon-btn rw-only-mobile" onClick={() => setSidebarOpen(true)}>
            <MenuIcon size={18} />
          </button>
          <div className="rw-breadcrumb">
            <span className="rw-crumb-ws">{status?.workspace ?? "/data"}</span>
            <span className="rw-crumb-sep">/</span>
            <span className="rw-crumb-title">{current?.title ?? "新会话"}</span>
          </div>
          <span className="rw-spacer" />
          {planMode && <span className="rw-tag plan">Plan 模式</span>}
          <button className="rw-icon-btn" title="诊断 / 检查点" onClick={() => void openDiag()}>
            <InfoIcon size={17} />
          </button>
          <button className="rw-icon-btn" title="会话操作" onClick={() => setMenuOpen((v) => !v)}>
            <MoreVertIcon size={17} />
          </button>
          <button className={`rw-icon-btn${rightOpen ? " active" : ""}`} title="右侧面板" onClick={() => setRightOpen((v) => !v)}>
            ▥
          </button>
          {menuOpen && current && (
            <div className="rw-menu" onMouseLeave={() => setMenuOpen(false)}>
              <button onClick={() => { setRenameValue(current.title); setRenameOpen(true); setMenuOpen(false); }}>
                重命名
              </button>
              <button onClick={() => { void rescueApi.undo(current.id).then(applySession); setMenuOpen(false); }}>撤销上一条</button>
              <button onClick={() => { void rescueApi.forkSession(current.id).then((f) => { setSessions((p) => [{ id: f.id, title: f.title, model: f.model, createdAt: Date.now(), running: false }, ...p]); applySession(f); }); setMenuOpen(false); }}>
                分叉
              </button>
              <button onClick={() => { void runCommand("/export"); setMenuOpen(false); }}>导出 Markdown</button>
              <button className="danger" onClick={() => { setDeleteOpen(true); setMenuOpen(false); }}>
                删除
              </button>
            </div>
          )}
        </header>

        <div className="rw-transcript">
          {!status?.running && (
            <div className="rw-empty">
              <div className="rw-empty-title">应急 Agent 当前已停止</div>
              <div className="rw-empty-sub">在面板「实例 → 品牌实例 → 应急 Agent」点击启动后即可使用。</div>
            </div>
          )}
          {status?.running && timeline.length === 0 && (
            <div className="rw-empty">
              <div className="rw-empty-logo">⚡</div>
              <div className="rw-empty-sub">还没有消息 —— 在下方输入开始对话</div>
            </div>
          )}
          {renderTimeline(timeline)}
          {running && (
            <div className="rw-working"><span className="rw-working-dot" /> 正在处理…</div>
          )}
          <div ref={bottomRef} />
        </div>

        <div className="rw-dock">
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
                <span className="rw-todo-count">{todos.filter((t) => t.status === "done").length}/{todos.length}</span>
                <span className="rw-tool-caret">{todoOpen ? "▾" : "▸"}</span>
              </button>
              {todoOpen && todos.map((t, i) => (
                <div key={i} className={`rw-todo-item ${t.status}`}>
                  <span className="rw-todo-mark">{t.status === "done" ? "✓" : t.status === "in_progress" ? "◐" : "○"}</span>
                  {t.title}
                </div>
              ))}
            </div>
          )}
          {question && (
            <div className="rw-dock-card">
              <div className="rw-dock-title">需要你的确认</div>
              {(question.questions ?? []).map((q, qi) => (
                <div key={qi} className="rw-question">
                  <div className="rw-question-title">{q.header ? `${q.header} · ` : ""}{q.question}</div>
                  <div className="rw-question-options">
                    {(q.options ?? []).map((opt) => {
                      const sel = (answers[qi] ?? []).includes(opt.label);
                      return (
                        <button
                          key={opt.label}
                          className={`rw-option${sel ? " selected" : ""}`}
                          onClick={() => setAnswers((prev) => {
                            const cur = prev[qi] ?? [];
                            return { ...prev, [qi]: q.multi_select ? (sel ? cur.filter((x) => x !== opt.label) : [...cur, opt.label]) : [opt.label] };
                          })}
                        >
                          <b>{opt.label}</b>
                          {opt.description && <span>{opt.description}</span>}
                        </button>
                      );
                    })}
                  </div>
                </div>
              ))}
              <div className="rw-dock-actions">
                <button className="rw-btn primary" onClick={() => void submitQuestion()}>提交回答</button>
                <button className="rw-btn" onClick={() => setQuestion(null)}>关闭</button>
              </div>
            </div>
          )}
          {planRequest && (
            <div className="rw-dock-card plan">
              <div className="rw-dock-title">计划审批</div>
              <pre className="rw-plan-preview">{planRequest.plan ?? ""}</pre>
              {(planRequest.options ?? []).length > 0 && (
                <div className="rw-plan-options">
                  {(planRequest.options ?? []).map((o) => <span key={o.label} className="rw-tag">{o.label}：{o.description}</span>)}
                </div>
              )}
              <input
                className="rw-input"
                placeholder="修改意见（可选）"
                value={planFeedback}
                onChange={(e) => setPlanFeedback(e.target.value)}
              />
              <div className="rw-dock-actions">
                <button className="rw-btn primary" onClick={() => void submitPlan(true)}>1 批准执行</button>
                <button className="rw-btn danger" onClick={() => void submitPlan(false)}>3 拒绝</button>
              </div>
            </div>
          )}
          {approval && (
            <div className={`rw-dock-card approval risk-${approval.risk ?? "exec"}`}>
              <div className="rw-approval-head">
                <span className="rw-tag">{riskLabel(approval.risk)}</span>
                <b>{approval.tool}</b>
                {approval.scope && <span className="rw-tag">需要 {approval.scope}</span>}
                <span className="rw-spacer" />
                <span className="rw-hint">1 同意一次 · 2 本会话 · 3 拒绝 · 4 拒绝并说明</span>
              </div>
              <pre className="rw-approval-preview">{approval.preview}</pre>
              {approval.arguments && approval.arguments !== approval.preview && (
                <pre className="rw-approval-preview dim">{approval.arguments}</pre>
              )}
              <div className="rw-approval-actions">
                <button className="rw-btn primary" onClick={() => approve("once")}>1 同意一次</button>
                <button className="rw-btn" onClick={() => approve("session")}>2 本会话同意</button>
                <button className="rw-btn danger" onClick={() => approve("reject")}>3 拒绝</button>
                <input
                  id="rw-reject-reason"
                  className="rw-input"
                  placeholder="拒绝理由…"
                  value={rejectReason}
                  onChange={(e) => setRejectReason(e.target.value)}
                  onKeyDown={(e) => { if (e.key === "Enter" && rejectReason.trim()) approve("reject_with_reason"); }}
                />
                <button className="rw-btn danger" disabled={!rejectReason.trim()} onClick={() => approve("reject_with_reason")}>4 拒绝并说明</button>
              </div>
            </div>
          )}

          <div className="rw-composer">
            {attachments.length > 0 && (
              <div className="rw-attach-rail">
                {attachments.map((a, i) => (
                  <div key={i} className="rw-attach-thumb">
                    <img src={a.dataUrl} alt={a.name} />
                    <span className="rw-attach-index">{i + 1}</span>
                    <button title="移除" onClick={() => setAttachments((prev) => prev.filter((_, j) => j !== i))}>
                      <CloseIcon size={11} />
                    </button>
                  </div>
                ))}
              </div>
            )}
            {mentionItems.length > 0 && !slashQuery && (
              <div className="rw-slash-menu rw-mention-menu">
                <div className="rw-slash-title">引用文件</div>
                {mentionItems.map((path, i) => (
                  <button
                    key={path}
                    className={i === mentionIndex ? "selected" : ""}
                    onMouseEnter={() => setMentionIndex(i)}
                    onClick={() => insertMention(path)}
                  >
                    <b>@</b>
                    <span className="rw-slash-desc rw-mono">{path}</span>
                    <span className="rw-slash-key">{i === mentionIndex ? "↵ 引用" : ""}</span>
                  </button>
                ))}
                <div className="rw-slash-foot">↑↓ 切换 · Enter 引用 · Esc 关闭</div>
              </div>
            )}
            {slashQuery && slashItems.length > 0 && (
              <div className="rw-slash-menu">
                <div className="rw-slash-title">命令</div>
                {slashItems.map((item, i) => (
                  <button
                    key={item.cmd}
                    className={i === slashIndex ? "selected" : ""}
                    onMouseEnter={() => setSlashIndex(i)}
                    onClick={() => {
                      void runCommand(item.cmd).then(() => { setInput(""); setSlashClosed(false); }).catch((e) => setError(String(e)));
                    }}
                  >
                    <b>{item.cmd.replace(/^\//, "")}</b>
                    <span className="rw-slash-alias">{item.alias ?? ""}</span>
                    <span className="rw-slash-desc">{item.desc}</span>
                    <span className="rw-slash-key">{i === slashIndex ? "↵ 执行" : ""}</span>
                  </button>
                ))}
                <div className="rw-slash-foot">↑↓ 切换 · Enter 选择 · Esc 关闭</div>
              </div>
            )}
            <textarea
              ref={inputRef}
              className="rw-textarea"
              rows={attachments.length > 0 ? 2 : 2}
              placeholder={status?.running ? "输入 @ 引用文件，以 / 开头使用命令或技能" : "应急 Agent 未启动"}
              disabled={!status?.running}
              value={input}
              onChange={(e) => { setInput(e.target.value); setSlashClosed(false); }}
              onPaste={(e) => {
                const files = Array.from(e.clipboardData.files).filter((f) => f.type.startsWith("image/"));
                if (files.length > 0) {
                  e.preventDefault();
                  addImages(files);
                }
              }}
              onKeyDown={(e) => {
                if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
                  e.preventDefault();
                  void send("steer");
                  return;
                }
                if (mentionItems.length > 0 && !slashQuery) {
                  if (e.key === "ArrowDown") { e.preventDefault(); setMentionIndex((i) => (i + 1) % mentionItems.length); return; }
                  if (e.key === "ArrowUp") { e.preventDefault(); setMentionIndex((i) => (i - 1 + mentionItems.length) % mentionItems.length); return; }
                  if (e.key === "Escape") { e.preventDefault(); setMentionItems([]); return; }
                  if (e.key === "Enter" || e.key === "Tab") {
                    e.preventDefault();
                    insertMention(mentionItems[mentionIndex] ?? mentionItems[0]);
                    return;
                  }
                }
                if (slashItems.length > 0) {
                  if (e.key === "ArrowDown") { e.preventDefault(); setSlashIndex((i) => (i + 1) % slashItems.length); return; }
                  if (e.key === "ArrowUp") { e.preventDefault(); setSlashIndex((i) => (i - 1 + slashItems.length) % slashItems.length); return; }
                  if (e.key === "Escape") { e.preventDefault(); setSlashClosed(true); return; }
                  if (e.key === "Enter" || e.key === "Tab") {
                    e.preventDefault();
                    const item = slashItems[slashIndex] ?? slashItems[0];
                    void runCommand(item.cmd).then(() => { setInput(""); setSlashClosed(false); }).catch((err) => setError(String(err)));
                    return;
                  }
                }
                if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            <div className="rw-composer-bar">
              <button className="rw-icon-btn" title="添加图片" disabled={!status?.running} onClick={() => fileInputRef.current?.click()}>＋</button>
              <input
                ref={fileInputRef}
                type="file"
                accept="image/*"
                multiple
                style={{ display: "none" }}
                onChange={(e) => { if (e.target.files) addImages(e.target.files); e.target.value = ""; }}
              />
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
                  </div>
                )}
              </div>
              <span className="rw-spacer" />
              <span
                className="rw-context"
                title={contextTitle(current, timeline)}
              >
                <span
                  className="rw-context-ring"
                  style={{ borderTopColor: contextPercentOf(current, timeline) >= 85 ? "var(--rw-danger)" : undefined }}
                />
                {Math.round(contextPercentOf(current, timeline))}%
              </span>
              <select
                className="rw-mini-select rw-model-select"
                value={current?.model ?? bootstrap?.connections[0]?.defaultModel ?? ""}
                disabled={!current || current.running}
                title={current?.running ? "回合进行中，结束后可切换模型" : "切换当前会话模型"}
                onChange={(e) => {
                  const nextModel = e.target.value;
                  if (!current) return;
                  const conn = (bootstrap?.connections ?? []).find((c) => c.models?.includes(nextModel))
                    ?? (bootstrap?.connections ?? []).find((c) => c.id === current.connectionId)
                    ?? bootstrap?.connections?.[0];
                  void rescueApi
                    .setModel(current.id, conn?.id ?? current.connectionId, nextModel)
                    .then((updated) => setCurrent((c) => (c ? { ...c, model: updated.model, connectionId: updated.connectionId } : c)))
                    .catch((err) => setError(err instanceof Error ? err.message : "切换模型失败"));
                }}
              >
                {Array.from(new Set([
                  ...(current?.model ? [current.model] : []),
                  ...(bootstrap?.connections ?? []).flatMap((c) => c.models ?? []),
                  ...(bootstrap?.connections ?? []).map((c) => c.defaultModel).filter(Boolean) as string[],
                ])).map((m) => <option key={m} value={m}>{m}</option>)}
              </select>
              {current?.running && (
                <button className="rw-chip-btn" disabled={!input.trim() && attachments.length === 0} title="注入当前运行中的回合 (Ctrl+S)" onClick={() => void send("steer")}>
                  注入
                </button>
              )}
              {current?.running ? (
                <button className="rw-send stop" onClick={() => void rescueApi.cancel(current.id)}>停止</button>
              ) : (
                <button className="rw-send" disabled={!status?.running || (!input.trim() && attachments.length === 0) || sending} onClick={() => void send()}>
                  ↑
                </button>
              )}
            </div>
          </div>
          {error && (
            <div className="rw-error">
              <span>{error}</span>
              {error.includes("developer_elevation_required") && (
                <button className="rw-btn" onClick={() => { setElevatePassword(""); setElevateError(null); setElevateOpen(true); }}>提权</button>
              )}
              <button className="rw-icon-btn" onClick={() => setError(null)}><CloseIcon size={14} /></button>
            </div>
          )}
        </div>
      </main>

      {rightOpen && (
        <>
          <div className="rw-right-scrim" onClick={() => setRightOpen(false)} />
          <aside className="rw-right">
            <div className="rw-right-head">
              <span className="rw-right-ws">{status?.workspace ?? "workspace"}</span>
              <button className="rw-icon-btn" onClick={() => setRightOpen(false)} title="关闭"><CloseIcon size={15} /></button>
            </div>
            <div className="rw-right-tabs">
              <button className={rightTab === "files" ? "active" : ""} onClick={() => setRightTab("files")}>文件</button>
              <button className={rightTab === "files" && false ? "active" : ""} style={{ display: "none" }}>侧边聊天</button>
              <button className={rightTab === "changes" ? "active" : ""} onClick={() => setRightTab("changes")}>
                改动 {changedFiles.length > 0 && <span className="rw-badge">{changedFiles.length}</span>}
              </button>
              <button className={rightTab === "tasks" ? "active" : ""} onClick={() => setRightTab("tasks")}>
                任务 {tasks.length > 0 && <span className="rw-badge">{tasks.length}</span>}
              </button>
              <button className={rightTab === "agents" ? "active" : ""} onClick={() => setRightTab("agents")}>
                子 Agent {Object.keys(agents).length > 0 && <span className="rw-badge">{Object.keys(agents).length}</span>}
              </button>
            </div>
            <div className="rw-right-body">
              {fileError && <div className="rw-error"><span>{fileError}</span></div>}
              {rightTab === "files" && (
                <>
                  {openFile ? (
                    <div className="rw-preview">
                      <div className="rw-preview-head">
                        <button className="rw-icon-btn" title="返回文件列表" onClick={() => { setOpenFile(null); void loadFiles(); }}>←</button>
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
                          <button className="rw-icon-btn" title="上一级" onClick={() => {
                            const parent = filePath.includes("/") ? filePath.slice(0, filePath.lastIndexOf("/")) : "";
                            void loadFiles(parent || undefined);
                          }}>←</button>
                        )}
                        <span className="rw-mono">/{filePath}</span>
                      </div>
                      <div className="rw-right-section-title">可打开</div>
                      {changedFiles.length > 0 ? changedFiles.map(([path, info]) => (
                        <button key={path} className="rw-file-row clickable" onClick={() => { setDiffPath(path); setOpenFile(null); setRightTab("changes"); }}>
                          <span className="rw-tag">{info.kind}</span><span className="rw-mono">{path}</span>
                        </button>
                      )) : <div className="rw-empty-small">本轮暂无改动文件</div>}
                      <div className="rw-right-section-title">文件</div>
                      {fileEntries.length === 0 && <div className="rw-empty-small">目录为空</div>}
                      {fileEntries.map((e) => (
                        <button
                          key={e.path}
                          className="rw-file-row clickable"
                          onClick={() => (e.dir ? void loadFiles(e.path) : void openPreview(e.path))}
                        >
                          <span className="rw-file-icon">{e.dir ? "▸" : "·"}</span>
                          <span className="rw-mono">{e.name}{e.dir ? "/" : ""}</span>
                          {!e.dir && e.size != null && <span className="rw-file-size">{e.size} B</span>}
                        </button>
                      ))}
                    </>
                  )}
                </>
              )}
              {rightTab === "changes" && (
                changedFiles.length === 0 ? <div className="rw-empty-small">本轮还没有文件改动</div> :
                changedFiles.map(([path, info]) => (
                  <div key={path} className="rw-change-block">
                    <button className="rw-file-row clickable" onClick={() => setDiffPath(diffPath === path ? null : path)}>
                      <span className="rw-tag">{info.kind}</span><span className="rw-mono">{path}</span>
                    </button>
                    {diffPath === path && (
                      info.diff
                        ? <DiffPre text={info.diff} />
                        : <div className="rw-empty-small">该工具没有附带 diff（可能是新建文件或旧会话）</div>
                    )}
                  </div>
                ))
              )}
              {rightTab === "tasks" && (
                tasks.length === 0 ? <div className="rw-empty-small">暂无后台任务</div> :
                tasks.map((t) => (
                  <div key={t.id} className="rw-task-card">
                    <div className="rw-task-head"><b>{t.id}</b><span className={`rw-tag ${t.status === "running" ? "on" : ""}`}>{t.status}</span></div>
                    <div className="rw-mono rw-task-cmd">{t.command}</div>
                  </div>
                ))
              )}
              {rightTab === "agents" && (
                Object.values(agents).length === 0 ? <div className="rw-empty-small">暂无子 Agent</div> :
                Object.values(agents).map((a) => (
                  <div key={a.id} className="rw-task-card">
                    <div className="rw-task-head"><b>{a.description}</b><span className={`rw-tag ${a.status === "running" ? "on" : ""}`}>{a.status}</span></div>
                    <div className="rw-mono">{a.type}</div>
                    {a.result && <pre className="rw-agent-result">{a.result}</pre>}
                  </div>
                ))
              )}
            </div>
          </aside>
        </>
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
                  className="rw-btn"
                  disabled={!status?.running || !cp.originalPath}
                  onClick={() => void rescueApi.restoreCheckpoint(undefined, cp.backupName).then(() => openDiag()).catch((e) => setError(String(e)))}
                >
                  恢复
                </button>
              </div>
            ))}
          </div>
        </div>
      </RwModal>

      <RwModal open={settingsOpen} title="设置与授权" onClose={() => setSettingsOpen(false)}>
        <div className="rw-settings">
          <p>开发者授权（15 分钟有效）解锁实例管理与面板功能工具；密码只提交给面板验证，不进入模型上下文。</p>
          <button className="rw-btn primary" onClick={() => { setElevatePassword(""); setElevateError(null); setElevateOpen(true); }}>
            输入开发者密码提权
          </button>
          <hr />
          <p>工作区：<span className="rw-mono">{status?.workspace ?? "—"}</span></p>
          <p>权限模式：始终询问（仅自动读取）/ 必要时询问（自动完成常规修改和命令，高危操作/提问/计划仍询问）/ 完全自动（全部自动完成，计划模式下计划仍需审阅）；敏感文件、面板进程与运行中 jar 在任何模式下都硬阻断。</p>
          <p>独立 TUI：<code>java -jar hdsl-web.jar rescue --data &lt;数据目录&gt;</code>，也可点击左侧「终端」通过 Web Shell 打开。</p>
        </div>
      </RwModal>

      <RwModal open={workspaceModal} title="添加工作区" onClose={() => setWorkspaceModal(false)}>
        <div className="rw-form">
          <label>工作区目录<span className="rw-mono" style={{ marginTop: 4 }}>例如 /data 或 /data/HDSL-WEB</span>
            <input className="rw-input" value={workspaceInput} onChange={(e) => setWorkspaceInput(e.target.value)} placeholder="/data" />
          </label>
          <div className="rw-form-actions">
            <button className="rw-btn" onClick={() => setWorkspaceModal(false)}>取消</button>
            <button className="rw-btn primary" disabled={!workspaceInput.trim()} onClick={() => {
              void rescueApi.addWorkspace(workspaceInput.trim()).then((res) => {
                setWorkspaces(res.workspaces);
                setActiveWorkspace(workspaceInput.trim());
                setWorkspaceModal(false);
              }).catch((err) => setError(err instanceof Error ? err.message : "添加工作区失败"));
            }}>添加</button>
          </div>
        </div>
      </RwModal>

      <RwModal open={renameOpen} title="重命名会话" onClose={() => setRenameOpen(false)}>
        <div className="rw-form">
          <input className="rw-input" value={renameValue} onChange={(e) => setRenameValue(e.target.value)} autoFocus />
          <div className="rw-form-actions">
            <button className="rw-btn" onClick={() => setRenameOpen(false)}>取消</button>
            <button className="rw-btn primary" disabled={!renameValue.trim()} onClick={() => {
              if (current) void rescueApi.renameSession(current.id, renameValue.trim()).then((sess) => {
                setCurrent((c) => (c ? { ...c, title: sess.title } : c));
                setSessions((prev) => prev.map((it) => (it.id === sess.id ? { ...it, title: sess.title } : it)));
              }).catch((err) => setError(String(err)));
              setRenameOpen(false);
            }}>保存</button>
          </div>
        </div>
      </RwModal>

      <RwModal open={deleteOpen} title="删除会话" onClose={() => setDeleteOpen(false)}>
        <div className="rw-form">
          <div>确定删除会话「{current?.title}」？删除后无法恢复。</div>
          <div className="rw-form-actions">
            <button className="rw-btn" onClick={() => setDeleteOpen(false)}>取消</button>
            <button className="rw-btn danger" onClick={() => {
              if (current) void rescueApi.deleteSession(current.id).then(() => {
                setSessions((prev) => prev.filter((it) => it.id !== current.id));
                stopStream();
                setCurrent(null);
                setTimeline([]);
              });
              setDeleteOpen(false);
            }}>删除</button>
          </div>
        </div>
      </RwModal>

      <RwModal open={elevateOpen} title="开发者授权" onClose={() => setElevateOpen(false)}>
        <div className="rw-form">
          <div className="rw-empty-small" style={{ padding: 0 }}>解锁面板实例管理 scope 与开发者守卫，15 分钟有效；密码仅提交面板验证。</div>
          <input className="rw-input" type="password" autoFocus placeholder="开发者密码" value={elevatePassword}
            onChange={(e) => setElevatePassword(e.target.value)}
            onKeyDown={(e) => { if (e.key === "Enter") void doElevate(); }} />
          {elevateError && <div className="rw-form-warn" style={{ color: "var(--rw-danger)" }}>{elevateError}</div>}
          <div className="rw-form-actions">
            <button className="rw-btn" onClick={() => setElevateOpen(false)}>取消</button>
            <button className="rw-btn primary" disabled={!elevatePassword || elevateBusy} onClick={() => void doElevate()}>
              {elevateBusy ? "验证中…" : "解锁"}
            </button>
          </div>
        </div>
      </RwModal>

      <TerminalWindow target={terminalTarget} onClose={() => setTerminalTarget(null)} />
    </div>
  );
}

function DiffPre({ text }: { text: string }) {
  return (
    <pre className="rw-diff-pre">
      {text.split("\n").map((line, i) => (
        <div key={i} className={`rw-diff-line${line.startsWith("+") && !line.startsWith("+++") ? " add" : line.startsWith("-") && !line.startsWith("---") ? " del" : line.startsWith("@@") ? " hunk" : ""}`}>
          {line || " "}
        </div>
      ))}
    </pre>
  );
}

function RwModal({
  open,
  title,
  onClose,
  wide,
  children,
}: {
  open: boolean;
  title: string;
  onClose: () => void;
  wide?: boolean;
  children: React.ReactNode;
}) {
  if (!open) return null;
  return (
    <div className="rw-modal-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className={`rw-modal${wide ? " wide" : ""}`} role="dialog" aria-modal="true">
        <div className="rw-modal-head">
          <span>{title}</span>
          <button className="rw-icon-btn" onClick={onClose}><CloseIcon size={16} /></button>
        </div>
        <div className="rw-modal-body">{children}</div>
      </div>
    </div>
  );
}

function renderTimeline(items: TimelineItem[]) {
  const out: JSX.Element[] = [];
  let group: TimelineItem[] = [];
  const flush = () => {
    if (group.length === 0) return;
    if (group.length === 1) {
      out.push(<TimelineRow key={group[0].key} item={group[0]} />);
    } else {
      out.push(<ActivityGroup key={`g-${group[0].key}`} items={group} />);
    }
    group = [];
  };
  for (const item of items) {
    if (item.kind === "tool" || item.kind === "thinking") {
      group.push(item);
    } else {
      flush();
      out.push(<TimelineRow key={item.key} item={item} />);
    }
  }
  flush();
  return out;
}

function ActivityGroup({ items }: { items: TimelineItem[] }) {
  const running = items.some((i) => i.kind === "tool" && i.status === "running");
  const [open, setOpen] = useState(running || items.length <= 2);
  useEffect(() => { if (running) setOpen(true); }, [running]);
  const tools = items.filter((i): i is Extract<TimelineItem, { kind: "tool" }> => i.kind === "tool");
  const cmdCount = tools.filter((t) => t.name === "Bash").length;
  const writeCount = tools.filter((t) => t.name === "Write" || t.name === "Edit").length;
  const otherCount = tools.length - cmdCount - writeCount;
  const first = tools.find((t) => t.startedAt)?.startedAt;
  const last = [...tools].reverse().find((t) => t.finishedAt)?.finishedAt;
  const seconds = first && last ? Math.max(0, Math.round((last - first) / 1000)) : 0;
  const parts: string[] = [];
  if (cmdCount > 0) parts.push(`运行了 ${cmdCount} 条命令`);
  if (writeCount > 0) parts.push(`${writeCount === 1 ? "编辑了 1 处" : `编辑了 ${writeCount} 处`}`);
  if (otherCount > 0) parts.push(`调用了 ${otherCount} 次工具`);
  if (seconds > 0) parts.push(`${seconds}s`);
  return (
    <div className={`rw-activity${open ? " open" : ""}`}>
      <button className="rw-activity-head" onClick={() => setOpen((v) => !v)}>
        {parts.length > 0 ? parts.join(" · ") : "活动记录"}
        <span className="rw-tool-caret">{open ? "▾" : "▸"}</span>
      </button>
      {open && (
        <div className="rw-activity-body">
          {items.map((item) => (
            <TimelineRow key={item.key} item={item} compact />
          ))}
        </div>
      )}
    </div>
  );
}

function TimelineRow({ item, compact }: { item: TimelineItem; compact?: boolean }) {
  if (item.kind === "user") {
    return (
      <div className="rw-turn-user">
        <div className="rw-user-bubble">
          {item.images && item.images.length > 0 && (
            <div className="rw-user-images">
              {item.images.map((src, i) => (
                <img key={i} src={src} alt={`图片 ${i + 1}`} onClick={() => window.open(src, "_blank", "noopener")} />
              ))}
            </div>
          )}
          {item.text && <span>{item.text}</span>}
        </div>
        <div className="rw-user-actions">
          <button title="复制" onClick={() => void navigator.clipboard?.writeText(item.text)}><ContentCopyIcon size={13} /></button>
        </div>
      </div>
    );
  }
  if (item.kind === "assistant") {
    return (
      <div className="rw-assistant">
        <Markdown content={item.text} />
      </div>
    );
  }
  if (item.kind === "thinking") return <ThinkingBlock text={item.text} compact={compact} />;
  if (item.kind === "error") return <div className="rw-error-row">⚠ {item.text}</div>;
  if (item.kind === "compaction") {
    return <div className="rw-compaction"><InfoIcon size={14} /> 上下文已压缩：{item.text}</div>;
  }
  if (item.kind === "notice") {
    return <div className="rw-compaction"><InfoIcon size={14} /> {item.text}</div>;
  }
  return <ToolCard item={item} />;
}

function ThinkingBlock({ text, compact }: { text: string; compact?: boolean }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="rw-thinking">
      <button onClick={() => setOpen((v) => !v)}>
        <span className="rw-row-icon">✦</span> 思考过程
        {compact ? "" : ` · ${text.length} 字`} <span className="rw-tool-caret">{open ? "▾" : "▸"}</span>
      </button>
      {open && <pre>{text}</pre>}
    </div>
  );
}

function ToolCard({ item }: { item: Extract<TimelineItem, { kind: "tool" }> }) {
  const [open, setOpen] = useState(item.status === "running");
  const argText = argsSummary(item);
  const statusLabel = item.status === "running" ? "运行中" : item.status === "done" ? "完成" : item.status === "rejected" ? "已拒绝" : "失败";
  const icon = item.status === "done" ? "✓" : item.status === "running" ? "◌" : item.status === "rejected" ? "⊘" : "✗";
  const secs = item.startedAt && item.finishedAt ? Math.max(0, Math.round((item.finishedAt - item.startedAt) / 1000)) : 0;
  const label = item.name === "Bash"
    ? `运行 ${argText || "命令"}`
    : item.name === "Write" ? `写入了 ${argText || "文件"}`
      : item.name === "Edit" ? `编辑了 ${argText || "文件"}`
        : item.name === "Read" ? `读取 ${argText || "文件"}`
          : item.name === "Grep" ? `搜索 ${argText || ""}`
            : item.name === "Glob" ? `查找 ${argText || ""}`
              : item.name === "Agent" ? `子 Agent ${argText || ""}`
                : `${item.name}${argText ? ` ${argText}` : ""}`;
  return (
    <div className={`rw-tool ${item.status}`}>
      <button className="rw-tool-head" onClick={() => setOpen((v) => !v)}>
        <span className={`rw-tool-icon ${item.status}`}>{icon}</span>
        <span className="rw-tool-line">{label}</span>
        <span className="rw-spacer" />
        {secs > 0 && <span className="rw-tool-status">{secs}s</span>}
        {item.status !== "done" && <span className="rw-tool-status">{statusLabel}</span>}
        <span className="rw-tool-caret">{open ? "▾" : "▸"}</span>
      </button>
      {open && (
        <div className="rw-tool-body">
          {item.name === "Bash" && item.args && <pre className="rw-tool-pre">{commandOf(item)}</pre>}
          {item.name !== "Bash" && item.args && <pre className="rw-tool-pre">{pretty(item.args)}</pre>}
          {item.detail && (
            <>
              <div className="rw-tool-output-label">输出 {secs > 0 ? `· ${secs}s` : ""}</div>
              {(() => {
                const idx = item.detail.indexOf("--- a/");
                if (idx < 0) return <pre className="rw-tool-pre">{item.detail}</pre>;
                return (
                  <>
                    {idx > 0 && <pre className="rw-tool-pre">{item.detail.slice(0, idx).trim()}</pre>}
                    <DiffPre text={item.detail.slice(idx)} />
                  </>
                );
              })()}
            </>
          )}
        </div>
      )}
    </div>
  );
}

function commandOf(item: Extract<TimelineItem, { kind: "tool" }>): string {
  try {
    const a = JSON.parse(item.args || "{}");
    return String(a.command ?? item.args);
  } catch {
    return item.args ?? "";
  }
}

function appendDelta(prev: TimelineItem[], kind: "assistant" | "thinking", delta: string): TimelineItem[] {
  const last = prev[prev.length - 1];
  if (last && last.kind === kind) {
    return [...prev.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...prev, { key: nk(), kind, text: delta }];
}

function upsertTool(prev: TimelineItem[], event: RescueEvent, status: ToolStatus, at?: number): TimelineItem[] {
  const id = event.id ?? "";
  const detail = event.result ?? event.reason ?? undefined;
  const exists = prev.some((i) => i.kind === "tool" && i.id === id && id !== "");
  if (exists) {
    return prev.map((i) =>
      i.kind === "tool" && i.id === id
        ? {
            ...i,
            name: event.name || i.name,
            status,
            detail: detail ?? i.detail,
            args: event.arguments ?? i.args,
            startedAt: i.startedAt ?? at,
            finishedAt: status === "running" ? i.finishedAt : at,
          }
        : i,
    );
  }
  return [...prev, { key: nk(), kind: "tool", id, name: event.name ?? "tool", status, detail, args: event.arguments, startedAt: at, finishedAt: status === "running" ? undefined : at }];
}

function historyToTimeline(session: RescueSession): TimelineItem[] {
  const items: TimelineItem[] = [];
  const toolAt = new Map<string, number>();
  for (const m of session.history) {
    if (m.role === "user" && (m.content || (m.images && m.images.length > 0))) items.push({ key: nk(), kind: "user", text: m.content ?? "", images: m.images });
    else if (m.role === "assistant") {
      if (m.content) items.push({ key: nk(), kind: "assistant", text: m.content });
      for (const c of m.toolCalls ?? []) {
        toolAt.set(c.id, items.length);
        items.push({ key: nk(), kind: "tool", id: c.id, name: c.name, args: c.arguments, status: "done" });
      }
    } else if (m.role === "tool") {
      const id = m.toolCallId ?? "";
      const at = toolAt.get(id);
      if (at !== undefined) {
        const prev = items[at];
        if (prev.kind === "tool") items[at] = { ...prev, status: m.isError ? "error" : "done", detail: m.content };
      } else {
        items.push({ key: nk(), kind: "tool", id, name: m.name ?? "tool", status: m.isError ? "error" : "done", detail: m.content });
      }
    }
  }
  return items;
}

function argsSummary(item: Extract<TimelineItem, { kind: "tool" }>): string {
  try {
    const a = JSON.parse(item.args || "{}");
    if (a.path) return String(a.path);
    if (a.command) return String(a.command).slice(0, 80);
    if (a.pattern) return String(a.pattern);
    if (a.description) return String(a.description);
    if (a.action) return String(a.action);
    return "";
  } catch {
    return "";
  }
}

function pretty(text: string): string {
  try {
    return JSON.stringify(JSON.parse(text), null, 2);
  } catch {
    return text;
  }
}

function contextTokensOf(session: RescueSession | null, items: TimelineItem[]): number {
  if (session?.contextTokens != null && session.contextTokens > 0) return session.contextTokens;
  return Math.round(historyChars(items) / 3);
}

function contextPercentOf(session: RescueSession | null, items: TimelineItem[]): number {
  if (session?.contextPercent != null) return Math.min(100, session.contextPercent);
  const used = contextTokensOf(session, items);
  const win = session?.contextWindow ?? 0;
  if (win > 0) return Math.min(100, (used / win) * 100);
  return Math.min(99, Math.round((historyChars(items) / 400000) * 100));
}

function contextTitle(session: RescueSession | null, items: TimelineItem[]): string {
  const used = contextTokensOf(session, items);
  const win = session?.contextWindow ?? 0;
  const fmt = (n: number) => n >= 1_000_000 ? `${(n / 1_000_000).toFixed(n % 1_000_000 === 0 ? 0 : 1)}M`
    : n >= 1000 ? `${Math.round(n / 1000)}K` : String(n);
  return win > 0
    ? `上下文占用：${fmt(used)} / ${fmt(win)} tokens（约 ${contextPercentOf(session, items).toFixed(0)}%，接近 92% 时自动压缩）`
    : `上下文占用估算：${fmt(used)} tokens`;
}

function historyChars(items: TimelineItem[]): number {
  return items.reduce((n, i) => n + (i.kind === "tool" ? (i.detail?.length ?? 0) + (i.args?.length ?? 0) : "text" in i ? i.text.length : 0), 0);
}

function riskLabel(risk?: string): string {
  switch (risk) {
    case "edit": return "编辑文件";
    case "danger": return "危险操作";
    case "exec": return "执行命令";
    default: return "操作";
  }
}
