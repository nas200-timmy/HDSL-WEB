/*
 * 应急 Agent 独立整页工作台（/rescue）。不套面板 Decorator，布局：
 * 左侧会话栏 + 居中对话流 + 底部输入卡 + 可收起右侧面板（文件改动 / 任务 / 子 Agent）。
 */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { withBase } from "../base";
import { Dialog } from "../components/Dialog";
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
import { requestDeveloperPassword } from "../elevation";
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
  | { key: string; kind: "user"; text: string }
  | { key: string; kind: "assistant"; text: string }
  | { key: string; kind: "thinking"; text: string }
  | { key: string; kind: "tool"; id: string; name: string; args?: string; detail?: string; status: ToolStatus }
  | { key: string; kind: "error"; text: string }
  | { key: string; kind: "compaction"; text: string };

type AgentRow = { id: string; description: string; type: string; status: string; result?: string };
type TaskRow = { id: string; command: string; status: string; exitCode: number; startedAt: number; finishedAt: number };

let seq = 0;
const nk = () => `k${++seq}`;

const SLASH = [
  { cmd: "/new", desc: "新建会话" },
  { cmd: "/plan", desc: "切换 Plan 模式" },
  { cmd: "/compact", desc: "压缩上下文" },
  { cmd: "/undo", desc: "撤销上一条提示词" },
  { cmd: "/fork", desc: "分叉当前会话" },
  { cmd: "/export", desc: "导出 Markdown" },
  { cmd: "/help", desc: "查看命令" },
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
  const [rightTab, setRightTab] = useState<"files" | "tasks" | "agents">("files");
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [showNew, setShowNew] = useState(false);
  const [menuOpen, setMenuOpen] = useState(false);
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
  const runningRef = useRef(false);
  runningRef.current = !!status?.running;

  const scrollBottom = useCallback(() => {
    requestAnimationFrame(() => bottomRef.current?.scrollIntoView({ behavior: "smooth", block: "end" }));
  }, []);

  const handleEvent = useCallback(
    (event: RescueEvent) => {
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
          setTimeline((prev) => upsertTool(prev, event, "running"));
          scrollBottom();
          break;
        case "tool_result":
          setTimeline((prev) => upsertTool(prev, event, event.isError ? "error" : "done"));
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

  const loadBootstrap = useCallback(async () => {
    try {
      const b = await rescueApi.bootstrap();
      setBootstrap(b);
      setStatus(b.status);
      setSessions(b.sessions);
      return b;
    } catch (e) {
      setError(e instanceof Error ? e.message : "加载失败");
      return null;
    }
  }, []);

  useEffect(() => {
    void loadBootstrap().then((b) => {
      if (b && b.sessions.length > 0 && !currentRef.current) {
        void openSession(b.sessions[0].id);
      }
    });
    const timer = window.setInterval(() => void refreshStatus(), 10000);
    return () => window.clearInterval(timer);
  }, [loadBootstrap, openSession, refreshStatus]);

  useEffect(() => {
    if (!status?.running) {
      stopStream();
    }
  }, [status?.running, stopStream]);

  const createSession = async (title: string, connectionId: string, model: string | null, mode: string) => {
    try {
      const session = await rescueApi.createSession(title, connectionId, model, mode);
      setShowNew(false);
      setSessions((prev) => [
        { id: session.id, title: session.title, model: session.model, createdAt: Date.now(), running: false },
        ...prev,
      ]);
      applySession(session);
      await ensureStream(session.id);
      setTimeout(() => inputRef.current?.focus(), 50);
    } catch (e) {
      setError(e instanceof Error ? e.message : "创建会话失败");
    }
  };

  const runCommand = useCallback(
    async (raw: string) => {
      const [cmd, ...rest] = raw.trim().split(/\s+/);
      const arg = rest.join(" ");
      const cur = currentRef.current;
      if (cmd === "/new") {
        setShowNew(true);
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

  const send = async () => {
    const text = input.trim();
    if (!text || sending || !status?.running || !bootstrap) return;
    if (text.startsWith("/")) {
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
    if (current?.running) return;
    setSending(true);
    setError(null);
    try {
      let target = current;
      if (!target) {
        const connectionId = bootstrap.defaultConnectionId ?? bootstrap.connections[0]?.id;
        if (!connectionId) throw new Error("没有可用模型账户，请先在面板「账户」中添加");
        const created = await rescueApi.createSession(text.slice(0, 20), connectionId, null, "ask");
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
      setTimeline((prev) => [...prev, { key: nk(), kind: "user", text }]);
      setInput("");
      setCurrent((c) => (c ? { ...c, running: true } : c));
      scrollBottom();
      const res = await rescueApi.sendMessage(target.id, text);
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
      const reason = choice === "reject_with_reason" ? rejectReason : undefined;
      rescueApi
        .approve(cur.id, approval.approvalId, choice, reason)
        .then(() => setApproval(null))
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
      await rescueApi.answerQuestion(cur.id, question.id, payload);
      setQuestion(null);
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
      setPlanRequest(null);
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
    const map = new Map<string, string>();
    for (const item of timeline) {
      if (item.kind === "tool" && (item.name === "Write" || item.name === "Edit")) {
        try {
          const a = JSON.parse(item.args || "{}");
          if (a.path) map.set(String(a.path), item.name === "Write" ? "写入" : "编辑");
        } catch {
          // ignore malformed args
        }
      }
    }
    return Array.from(map.entries());
  }, [timeline]);

  const filteredSessions = sessions.filter((s) =>
    !search.trim() || s.title.toLowerCase().includes(search.trim().toLowerCase()),
  );
  const running = current?.running || sending;
  const slashQuery = input.startsWith("/") && !input.includes(" ") ? input : null;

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
        <button className="rw-new-chat" disabled={!status?.running} onClick={() => setShowNew(true)}>
          <AddIcon size={16} /> 新建会话
        </button>
        <div className="rw-search">
          <input placeholder="搜索会话" value={search} onChange={(e) => setSearch(e.target.value)} />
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
          <button
            className={`rw-chip-btn${planMode ? " active" : ""}`}
            disabled={!current || !status?.running}
            onClick={() => current && void rescueApi.setPlanMode(current.id, !planMode).then((s) => setPlanMode(!!s.planMode))}
            title="切换 Plan 模式"
          >
            Plan
          </button>
          <button className="rw-chip-btn" disabled={!current} onClick={() => void rescueApi.compact(current!.id).then(applySession).catch((e) => setError(String(e)))}>
            压缩
          </button>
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
              <button onClick={() => { const t = window.prompt("重命名会话", current.title); if (t) void rescueApi.renameSession(current.id, t).then(applySession); setMenuOpen(false); }}>
                重命名
              </button>
              <button onClick={() => { void rescueApi.undo(current.id).then(applySession); setMenuOpen(false); }}>撤销上一条</button>
              <button onClick={() => { void rescueApi.forkSession(current.id).then((f) => { setSessions((p) => [{ id: f.id, title: f.title, model: f.model, createdAt: Date.now(), running: false }, ...p]); applySession(f); }); setMenuOpen(false); }}>
                分叉
              </button>
              <button onClick={() => { void runCommand("/export"); setMenuOpen(false); }}>导出 Markdown</button>
              <button className="danger" onClick={() => { if (window.confirm("删除当前会话？")) void rescueApi.deleteSession(current.id).then(() => { setSessions((p) => p.filter((s) => s.id !== current.id)); stopStream(); setCurrent(null); setTimeline([]); }); setMenuOpen(false); }}>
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
          {timeline.map((item) => (
            <TimelineRow key={item.key} item={item} />
          ))}
          {running && (
            <div className="rw-working"><span className="rw-working-dot" /> 正在处理…</div>
          )}
          <div ref={bottomRef} />
        </div>

        <div className="rw-dock">
          {todos.length > 0 && (
            <div className="rw-todo-dock">
              <div className="rw-dock-title">待办清单</div>
              {todos.map((t, i) => (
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
            {slashQuery && (
              <div className="rw-slash-menu">
                {SLASH.filter((s) => s.cmd.startsWith(slashQuery)).map((s) => (
                  <button key={s.cmd} onClick={() => { setInput(s.cmd); inputRef.current?.focus(); }}>
                    <b>{s.cmd}</b><span>{s.desc}</span>
                  </button>
                ))}
              </div>
            )}
            <textarea
              ref={inputRef}
              className="rw-textarea"
              rows={2}
              placeholder={status?.running ? "输入 @ 引用文件，以 / 开头使用命令或技能" : "应急 Agent 未启动"}
              disabled={!status?.running}
              value={input}
              onChange={(e) => setInput(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            <div className="rw-composer-bar">
              <button className="rw-icon-btn" title="附件（开发中）" disabled>＋</button>
              <select
                className="rw-mini-select"
                value={current?.permissionMode ?? "ask"}
                disabled={!current}
                onChange={(e) => current && void rescueApi.setMode(current.id, e.target.value).then(() => setCurrent((c) => c ? { ...c, permissionMode: e.target.value } : c))}
                title="权限模式"
              >
                <option value="ask">逐项确认</option>
                <option value="auto_edit">必要时询问</option>
                <option value="yolo">完全自动</option>
              </select>
              <span className="rw-spacer" />
              <span className="rw-context" title="上下文占用（估算）">
                <span className="rw-context-ring" />
                {Math.min(99, Math.round(historyChars(timeline) / 1200))}%
              </span>
              <span className="rw-model">{current?.model ?? bootstrap?.connections[0]?.defaultModel ?? "未选择模型"}</span>
              {current?.running ? (
                <button className="rw-send stop" onClick={() => void rescueApi.cancel(current.id)}>停止</button>
              ) : (
                <button className="rw-send" disabled={!status?.running || !input.trim() || sending} onClick={() => void send()}>
                  ↑
                </button>
              )}
            </div>
          </div>
          {error && (
            <div className="rw-error">
              <span>{error}</span>
              {error.includes("developer_elevation_required") && (
                <button className="rw-btn" onClick={() => void requestDeveloperPassword().then((ok) => ok && window.location.reload())}>提权</button>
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
            <div className="rw-right-tabs">
              <button className={rightTab === "files" ? "active" : ""} onClick={() => setRightTab("files")}>
                文件改动 {changedFiles.length > 0 && <span className="rw-badge">{changedFiles.length}</span>}
              </button>
              <button className={rightTab === "tasks" ? "active" : ""} onClick={() => setRightTab("tasks")}>
                任务 {tasks.length > 0 && <span className="rw-badge">{tasks.length}</span>}
              </button>
              <button className={rightTab === "agents" ? "active" : ""} onClick={() => setRightTab("agents")}>
                子 Agent {Object.keys(agents).length > 0 && <span className="rw-badge">{Object.keys(agents).length}</span>}
              </button>
            </div>
            <div className="rw-right-body">
              {rightTab === "files" && (
                changedFiles.length === 0 ? <div className="rw-empty-small">本轮还没有文件改动</div> :
                changedFiles.map(([path, kind]) => (
                  <div key={path} className="rw-file-row"><span className="rw-tag">{kind}</span><span className="rw-mono">{path}</span></div>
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

      <Dialog open={showNew} title="新建会话" onClose={() => setShowNew(false)}>
        {bootstrap ? (
          <NewSessionForm
            bootstrap={bootstrap}
            onCancel={() => setShowNew(false)}
            onCreate={(t, c, m, mode) => void createSession(t, c, m, mode)}
          />
        ) : (
          <div>正在读取可用模型账户…</div>
        )}
      </Dialog>

      <Dialog open={diagOpen} title="诊断、日志与检查点" onClose={() => setDiagOpen(false)} wide>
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
      </Dialog>

      <Dialog open={settingsOpen} title="设置与授权" onClose={() => setSettingsOpen(false)}>
        <div className="rw-settings">
          <p>开发者授权（15 分钟有效）解锁实例管理与面板功能工具；密码只提交给面板验证，不进入模型上下文。</p>
          <button className="rw-btn primary" onClick={() => void requestDeveloperPassword().then((ok) => ok && setSettingsOpen(false))}>
            输入开发者密码提权
          </button>
          <hr />
          <p>工作区：<span className="rw-mono">{status?.workspace ?? "—"}</span></p>
          <p>权限模式：逐项确认 / 必要时询问 / 完全自动；敏感文件、面板进程与运行中 jar 在任何模式下都硬阻断。</p>
          <p>独立 TUI：<code>java -jar hdsl-web.jar rescue --data &lt;数据目录&gt;</code>，也可点击左侧「终端」通过 Web Shell 打开。</p>
        </div>
      </Dialog>

      <TerminalWindow target={terminalTarget} onClose={() => setTerminalTarget(null)} />
    </div>
  );
}

function NewSessionForm({
  bootstrap,
  onCancel,
  onCreate,
}: {
  bootstrap: RescueBootstrap;
  onCancel: () => void;
  onCreate: (title: string, connectionId: string, model: string | null, mode: string) => void;
}) {
  const connections = bootstrap.connections;
  const [connectionId, setConnectionId] = useState(bootstrap.defaultConnectionId ?? connections[0]?.id ?? "");
  const [title, setTitle] = useState("");
  const [mode, setMode] = useState("ask");
  const selected = connections.find((c) => c.id === connectionId);
  const [model, setModel] = useState(selected?.defaultModel ?? "");
  useEffect(() => setModel(connections.find((c) => c.id === connectionId)?.defaultModel ?? ""), [connectionId]);
  if (connections.length === 0) {
    return (
      <div className="rw-form-warn">
        没有可用模型账户，请先在面板
        <a href={withBase("/accounts")} style={{ textDecoration: "underline", marginLeft: 4 }}>账户</a>
        添加。
      </div>
    );
  }
  return (
    <div className="rw-form">
      <label>会话标题<input className="rw-input" value={title} onChange={(e) => setTitle(e.target.value)} placeholder="如：修 Pi 启动" /></label>
      <label>模型账户<select className="rw-input" value={connectionId} onChange={(e) => setConnectionId(e.target.value)}>
        {connections.map((c) => <option key={c.id} value={c.id}>{c.displayName}（{c.protocol} · {c.maskedKey}）</option>)}
      </select></label>
      <label>模型<input className="rw-input" list="rw-models" value={model} onChange={(e) => setModel(e.target.value)} placeholder={selected?.defaultModel ?? "跟随账户"} />
        <datalist id="rw-models">{(selected?.models ?? []).map((m) => <option key={m} value={m} />)}</datalist>
      </label>
      <label>权限模式<select className="rw-input" value={mode} onChange={(e) => setMode(e.target.value)}>
        <option value="ask">逐项确认</option>
        <option value="auto_edit">必要时询问</option>
        <option value="yolo">完全自动</option>
      </select></label>
      <div className="rw-form-actions">
        <button className="rw-btn" onClick={onCancel}>取消</button>
        <button className="rw-btn primary" onClick={() => onCreate(title.trim() || "新会话", connectionId, model.trim() || null, mode)}>创建</button>
      </div>
    </div>
  );
}

function TimelineRow({ item }: { item: TimelineItem }) {
  if (item.kind === "user") {
    return (
      <div className="rw-turn-user">
        <div className="rw-user-bubble">{item.text}</div>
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
  if (item.kind === "thinking") return <ThinkingBlock text={item.text} />;
  if (item.kind === "error") return <div className="rw-error-row">⚠ {item.text}</div>;
  if (item.kind === "compaction") {
    return <div className="rw-compaction"><InfoIcon size={14} /> 上下文已压缩：{item.text}</div>;
  }
  return <ToolCard item={item} />;
}

function ThinkingBlock({ text }: { text: string }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="rw-thinking">
      <button onClick={() => setOpen((v) => !v)}>思考过程 · {text.length} 字 {open ? "▾" : "▸"}</button>
      {open && <pre>{text}</pre>}
    </div>
  );
}

function ToolCard({ item }: { item: Extract<TimelineItem, { kind: "tool" }> }) {
  const [open, setOpen] = useState(false);
  const argText = argsSummary(item);
  const statusLabel = item.status === "running" ? "运行中" : item.status === "done" ? "完成" : item.status === "rejected" ? "已拒绝" : "失败";
  const icon = item.status === "done" ? "✓" : item.status === "running" ? "◌" : item.status === "rejected" ? "⊘" : "✗";
  return (
    <div className={`rw-tool ${item.status}`}>
      <button className="rw-tool-head" onClick={() => setOpen((v) => !v)}>
        <span className={`rw-tool-icon ${item.status}`}>{icon}</span>
        <b>{item.name}</b>
        {argText && <span className="rw-tool-args">{argText}</span>}
        <span className="rw-spacer" />
        <span className="rw-tool-status">{statusLabel}</span>
        <span className="rw-tool-caret">{open ? "▾" : "▸"}</span>
      </button>
      {open && (
        <div className="rw-tool-body">
          {item.args && <pre className="rw-tool-pre">{pretty(item.args)}</pre>}
          {item.detail && <pre className="rw-tool-pre">{item.detail}</pre>}
        </div>
      )}
    </div>
  );
}

function appendDelta(prev: TimelineItem[], kind: "assistant" | "thinking", delta: string): TimelineItem[] {
  const last = prev[prev.length - 1];
  if (last && last.kind === kind) {
    return [...prev.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...prev, { key: nk(), kind, text: delta }];
}

function upsertTool(prev: TimelineItem[], event: RescueEvent, status: ToolStatus): TimelineItem[] {
  const id = event.id ?? "";
  const detail = event.result ?? event.reason ?? undefined;
  const exists = prev.some((i) => i.kind === "tool" && i.id === id && id !== "");
  if (exists) {
    return prev.map((i) =>
      i.kind === "tool" && i.id === id
        ? { ...i, name: event.name || i.name, status, detail: detail ?? i.detail, args: event.arguments ?? i.args }
        : i,
    );
  }
  return [...prev, { key: nk(), kind: "tool", id, name: event.name ?? "tool", status, detail, args: event.arguments }];
}

function historyToTimeline(session: RescueSession): TimelineItem[] {
  const items: TimelineItem[] = [];
  const toolAt = new Map<string, number>();
  for (const m of session.history) {
    if (m.role === "user" && m.content) items.push({ key: nk(), kind: "user", text: m.content });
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
