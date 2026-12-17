/*
 * 应急 Agent 实例网页（/rescue/chat，新标签页打开，独立整页）：
 *
 * 专心干 Agent 的活——对话时间线、流式回复、工具卡片折叠、底部四态审批卡。
 * 面板级的监控、日志、检查点回滚、开发者授权都放在 /rescue 管理页；这里只保留
 * 轻量的会话级设置（当前会话的权限模式切换、停止回合、新建会话）。
 */
import { useCallback, useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { SettingsIcon } from "../components/icons";
import {
  rescueApi,
  subscribeRescueStream,
  type RescueBootstrap,
  type RescueEvent,
  type RescueSession,
  type RescueSessionItem,
  type RescueStatus,
} from "./rescueApi";
import "./rescue.css";

type ToolStatus = "running" | "done" | "error" | "rejected";

type TimelineItem =
  | { key: string; kind: "user"; text: string }
  | { key: string; kind: "assistant"; text: string }
  | { key: string; kind: "tool"; id: string; name: string; status: ToolStatus; detail?: string }
  | { key: string; kind: "error"; text: string };

let keySeq = 0;
const nextKey = () => `k${++keySeq}`;

export function RescueChatPage() {
  const nav = useNavigate();
  const [bootstrap, setBootstrap] = useState<RescueBootstrap | null>(null);
  const [status, setStatus] = useState<RescueStatus | null>(null);
  const [sessions, setSessions] = useState<RescueSessionItem[]>([]);
  const [current, setCurrent] = useState<RescueSession | null>(null);
  const [timeline, setTimeline] = useState<TimelineItem[]>([]);
  const [input, setInput] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [showNew, setShowNew] = useState(false);
  const [approval, setApproval] = useState<RescueEvent | null>(null);
  const [rejectReason, setRejectReason] = useState("");
  const stopRef = useRef<(() => void) | null>(null);
  const bottomRef = useRef<HTMLDivElement>(null);

  // 初始加载：状态 + 账户 + 会话列表。
  useEffect(() => {
    rescueApi
      .bootstrap()
      .then((b) => {
        setBootstrap(b);
        setStatus(b.status);
        setSessions(b.sessions);
      })
      .catch((e) => setError(e instanceof Error ? e.message : "加载失败"));
  }, []);

  const scrollBottom = useCallback(() => {
    requestAnimationFrame(() => bottomRef.current?.scrollIntoView({ behavior: "smooth", block: "end" }));
  }, []);

  const handleEvent = useCallback(
    (event: RescueEvent) => {
      switch (event.type) {
        case "assistant_delta":
          setTimeline((prev) => appendAssistantDelta(prev, event.text ?? ""));
          scrollBottom();
          break;
        case "tool_call":
          setTimeline((prev) => [
            ...prev,
            { key: nextKey(), kind: "tool", id: event.id ?? "", name: event.name ?? "", status: "running" },
          ]);
          scrollBottom();
          break;
        case "tool_result":
          setTimeline((prev) =>
            prev.map((item) =>
              item.kind === "tool" && item.id === event.id
                ? { ...item, status: event.isError ? "error" : "done", detail: event.result }
                : item,
            ),
          );
          scrollBottom();
          break;
        case "tool_rejected":
          setTimeline((prev) =>
            prev.map((item) =>
              item.kind === "tool" && item.id === event.id
                ? { ...item, status: "rejected", detail: event.reason }
                : item,
            ),
          );
          break;
        case "approval_request":
          setApproval(event);
          setRejectReason("");
          scrollBottom();
          break;
        case "turn_finished":
        case "turn_end":
          setApproval(null);
          setCurrent((c) => (c ? { ...c, running: false } : c));
          break;
        case "error":
          setTimeline((prev) => [...prev, { key: nextKey(), kind: "error", text: event.message ?? "发生错误" }]);
          break;
        default:
          break;
      }
    },
    [scrollBottom],
  );

  // 订阅当前会话 SSE（仅在实例运行中）。
  useEffect(() => {
    if (!current || !status?.running) return;
    const id = current.id;
    stopRef.current?.();
    stopRef.current = subscribeRescueStream(id, handleEvent);
    return () => {
      stopRef.current?.();
      stopRef.current = null;
    };
  }, [current?.id, status?.running, handleEvent]);

  const openSession = useCallback(
    async (id: string) => {
      setError(null);
      try {
        const session = await rescueApi.openSession(id);
        setCurrent(session);
        setTimeline(historyToTimeline(session));
        setApproval(null);
        setTimeout(scrollBottom, 50);
      } catch (e) {
        setError(e instanceof Error ? e.message : "打开会话失败");
      }
    },
    [scrollBottom],
  );

  const createSession = async (title: string, connectionId: string, model: string | null, mode: string) => {
    if (!status?.running) return;
    try {
      const session = await rescueApi.createSession(title, connectionId, model, mode);
      setShowNew(false);
      setSessions((prev) => [
        { id: session.id, title: session.title, model: session.model, createdAt: Date.now(), running: false },
        ...prev,
      ]);
      setCurrent(session);
      setTimeline([]);
      setApproval(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "创建会话失败");
    }
  };

  const send = () => {
    const text = input.trim();
    if (!text || !current || current.running || !status?.running) return;
    setTimeline((prev) => [...prev, { key: nextKey(), kind: "user", text }]);
    setInput("");
    setCurrent((c) => (c ? { ...c, running: true } : c));
    scrollBottom();
    rescueApi
      .sendMessage(current.id, text)
      .catch((e) => {
        setTimeline((prev) => [...prev, { key: nextKey(), kind: "error", text: e instanceof Error ? e.message : "发送失败" }]);
        setCurrent((c) => (c ? { ...c, running: false } : c));
      });
  };

  const approve = useCallback(
    (choice: string) => {
      if (!current || !approval?.approvalId) return;
      const reason = choice === "reject_with_reason" ? rejectReason : undefined;
      rescueApi
        .approve(current.id, approval.approvalId, choice, reason)
        .then(() => setApproval(null))
        .catch((e) => setError(e instanceof Error ? e.message : "提交审批失败"));
    },
    [approval?.approvalId, current, rejectReason],
  );

  // 键盘审批：1 同意一次 / 2 本会话 / 3 拒绝 / 4 拒绝并说明。
  useEffect(() => {
    if (!approval) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "1") approve("once");
      else if (e.key === "2") approve("session");
      else if (e.key === "3") approve("reject");
      else if (e.key === "4") document.getElementById("rescue-reject-reason")?.focus();
      else if (e.key === "Escape") approve("reject");
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [approval, approve]);

  const switchMode = (mode: string) => {
    if (!current) return;
    rescueApi
      .setMode(current.id, mode)
      .then((updated) => setCurrent((c) => (c ? { ...c, permissionMode: updated.permissionMode ?? mode } : c)))
      .catch((e) => setError(e instanceof Error ? e.message : "切换模式失败"));
  };

  const deleteSession = async (id: string) => {
    try {
      await rescueApi.deleteSession(id);
      setSessions((prev) => prev.filter((s) => s.id !== id));
      if (current?.id === id) {
        setCurrent(null);
        setTimeline([]);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "删除失败");
    }
  };

  return (
    <div className="rescue-manage-root">
      <header className="titlebar">
        <span className="titlebar-title">应急 Agent</span>
        <span className="tag plain" style={{ marginLeft: 8, background: "#fef3c7", color: "#92400e", fontSize: 11 }}>
          面板最后手段 · 权限过大
        </span>
        <span className={`tag ${status?.running ? "running" : "plain"}`} style={{ marginLeft: 6 }}>
          {status?.running ? "运行中" : "已停止"}
        </span>
        <span className="spacer" />
        {current && (
          <select
            className="input"
            style={{ width: "auto", height: 32, fontSize: 12 }}
            value={current.permissionMode}
            onChange={(e) => switchMode(e.target.value)}
            title="当前会话权限模式"
          >
            <option value="ask">Ask（逐项审批）</option>
            <option value="auto_edit">Auto Edit（编辑自动）</option>
            <option value="yolo">YOLO（常规自动）</option>
          </select>
        )}
        {current?.running && (
          <button
            className="btn btn-outline ripple-host"
            onClick={() => void rescueApi.cancel(current.id)}
          >
            停止回合
          </button>
        )}
        <button
          className="btn btn-outline ripple-host"
          title="返回实例管理页（状态 / 日志 / 检查点 / 设置）"
          onClick={() => nav("/rescue")}
        >
          <SettingsIcon size={15} /> 管理
        </button>
      </header>

      <div className="rescue-page" style={{ flex: 1, minHeight: 0 }}>
        {status && !status.running ? (
          <main className="rescue-main">
            <div className="rescue-not-running">
              <div className="rescue-placeholder-icon">⚕</div>
              <div className="rescue-placeholder-title">应急 Agent 未启动</div>
              <p className="rescue-not-running-warn">
                面板最后手段，不可以经常日常使用。权限过大，请确认你明白自己在做什么。
              </p>
              <p className="rescue-placeholder-sub">
                实例当前处于停止状态，无法发起对话。请到实例管理页启动应急 Agent，启动后回到本页即可使用。
              </p>
              <button className="btn btn-raised ripple-host" onClick={() => nav("/rescue")}>
                前往管理页启动
              </button>
            </div>
          </main>
        ) : (
          <>
            <aside className="rescue-side">
              <div className="rescue-side-head">
                <span className="rescue-side-title">会话</span>
                <button className="rescue-new-btn" onClick={() => setShowNew((v) => !v)}>
                  + 新会话
                </button>
              </div>
              {showNew && bootstrap && (
                <NewSessionForm
                  bootstrap={bootstrap}
                  onCancel={() => setShowNew(false)}
                  onCreate={createSession}
                />
              )}
              <div className="rescue-session-list">
                {sessions.length === 0 && <div className="rescue-empty-side">还没有会话，点「新会话」开始</div>}
                {sessions.map((s) => (
                  <div
                    key={s.id}
                    className={`rescue-session-item${current?.id === s.id ? " active" : ""}`}
                    onClick={() => void openSession(s.id)}
                  >
                    <div className="rescue-session-title">
                      {s.title}
                      {current?.id === s.id && current.running && <span className="rescue-running-dot" />}
                    </div>
                    <div className="rescue-session-model">{s.model}</div>
                    <button
                      className="rescue-session-del"
                      title="删除会话"
                      onClick={(e) => {
                        e.stopPropagation();
                        void deleteSession(s.id);
                      }}
                    >
                      ×
                    </button>
                  </div>
                ))}
              </div>
            </aside>

            <main className="rescue-main">
              {!current ? (
                <div className="rescue-placeholder">
                  <div className="rescue-placeholder-icon">⚕</div>
                  <div className="rescue-placeholder-title">应急修复 Agent</div>
                  <div className="rescue-placeholder-sub">
                    查日志、看面板状态、修实例、改配置。
                    <br />
                    选择一个会话，或新建一个开始。
                  </div>
                </div>
              ) : (
                <>
                  <div className="rescue-timeline">
                    {timeline.length === 0 && (
                      <div className="rescue-empty-timeline">
                        输入你的第一个指令，例如「看下 Pi 实例为什么起不来」或「列出 panel_status」。
                      </div>
                    )}
                    {timeline.map((item) => (
                      <TimelineRow key={item.key} item={item} />
                    ))}
                    <div ref={bottomRef} />
                  </div>

                  {approval && (
                    <ApprovalCard
                      approval={approval}
                      rejectReason={rejectReason}
                      onReasonChange={setRejectReason}
                      onApprove={approve}
                    />
                  )}

                  <div className="rescue-input-row">
                    <textarea
                      className="rescue-input"
                      placeholder={current.running ? "正在执行…" : "输入指令，Enter 发送，Shift+Enter 换行"}
                      value={input}
                      disabled={current.running}
                      onChange={(e) => setInput(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === "Enter" && !e.shiftKey) {
                          e.preventDefault();
                          send();
                        }
                      }}
                      rows={2}
                    />
                    <button className="rescue-send" disabled={!input.trim() || current.running} onClick={send}>
                      发送
                    </button>
                  </div>
                </>
              )}
              {error && <div className="rescue-error">{error}</div>}
            </main>
          </>
        )}
      </div>
    </div>
  );
}

// ---------------------------------------------------------- 子组件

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

  useEffect(() => {
    setModel(selected?.defaultModel ?? "");
  }, [connectionId]); // eslint-disable-line react-hooks/exhaustive-deps

  if (connections.length === 0) {
    return (
      <div className="rescue-new-form">
        <div className="rescue-form-warn">
          没有可用的模型账户。请先在面板「账户」里添加一个账户，或设置
          HDSL_RESCUE_API_KEY / HDSL_RESCUE_BASE_URL / HDSL_RESCUE_MODEL 环境变量。
        </div>
      </div>
    );
  }

  return (
    <div className="rescue-new-form">
      <input
        className="rescue-form-input"
        placeholder="会话标题（如：修 Pi 启动）"
        value={title}
        onChange={(e) => setTitle(e.target.value)}
      />
      <select className="rescue-form-input" value={connectionId} onChange={(e) => setConnectionId(e.target.value)}>
        {connections.map((c) => (
          <option key={c.id} value={c.id}>
            {c.displayName}（{c.protocol} · {c.maskedKey}）
          </option>
        ))}
      </select>
      <input
        className="rescue-form-input"
        placeholder={`模型（默认 ${selected?.defaultModel ?? "跟随账户"}）`}
        value={model}
        onChange={(e) => setModel(e.target.value)}
      />
      <select className="rescue-form-input" value={mode} onChange={(e) => setMode(e.target.value)}>
        <option value="ask">Ask（写与执行都需批准）</option>
        <option value="auto_edit">Auto Edit（文件编辑自动，命令需批准）</option>
        <option value="yolo">YOLO（常规自动，危险仍拦截）</option>
      </select>
      <div className="rescue-form-actions">
        <button className="rescue-form-cancel" onClick={onCancel}>
          取消
        </button>
        <button
          className="rescue-form-create"
          onClick={() => onCreate(title.trim() || "rescue", connectionId, model.trim() || null, mode)}
        >
          创建
        </button>
      </div>
    </div>
  );
}

function ApprovalCard({
  approval,
  rejectReason,
  onReasonChange,
  onApprove,
}: {
  approval: RescueEvent;
  rejectReason: string;
  onReasonChange: (v: string) => void;
  onApprove: (choice: string) => void;
}) {
  const riskClass = `risk-${approval.risk ?? "exec"}`;
  return (
    <div className={`rescue-approval ${riskClass}`}>
      <div className="rescue-approval-head">
        <span className="rescue-approval-badge">{riskLabel(approval.risk)}</span>
        <span className="rescue-approval-tool">{approval.tool}</span>
        {approval.scope && <span className="rescue-approval-scope">需要 {approval.scope}</span>}
      </div>
      <pre className="rescue-approval-preview">{approval.preview}</pre>
      {approval.arguments && approval.arguments !== approval.preview && (
        <pre className="rescue-approval-args">{approval.arguments}</pre>
      )}
      <div className="rescue-approval-actions">
        <button className="ap-once" onClick={() => onApprove("once")}>
          1 同意一次
        </button>
        <button className="ap-session" onClick={() => onApprove("session")}>
          2 本会话同意
        </button>
        <button className="ap-reject" onClick={() => onApprove("reject")}>
          3 拒绝
        </button>
        <input
          id="rescue-reject-reason"
          className="ap-reason"
          placeholder="4 拒绝并说明理由…"
          value={rejectReason}
          onChange={(e) => onReasonChange(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && rejectReason.trim()) onApprove("reject_with_reason");
          }}
        />
        <button className="ap-reject-reason" disabled={!rejectReason.trim()} onClick={() => onApprove("reject_with_reason")}>
          4 拒绝并说明
        </button>
      </div>
    </div>
  );
}

function TimelineRow({ item }: { item: TimelineItem }) {
  switch (item.kind) {
    case "user":
      return (
        <div className="rescue-row rescue-row-user">
          <div className="rescue-bubble-user">{item.text}</div>
        </div>
      );
    case "assistant":
      return (
        <div className="rescue-row rescue-row-assistant">
          <div className="rescue-bubble-assistant">{renderMarkdownLite(item.text)}</div>
        </div>
      );
    case "tool":
      return <ToolRow item={item} />;
    case "error":
      return <div className="rescue-row rescue-row-error">⚠ {item.text}</div>;
  }
}

function ToolRow({ item }: { item: Extract<TimelineItem, { kind: "tool" }> }) {
  const [open, setOpen] = useState(false);
  const icon = item.status === "done" ? "✓" : item.status === "running" ? "⠋" : item.status === "rejected" ? "⊘" : "✗";
  return (
    <div className={`rescue-row rescue-row-tool tool-${item.status}`}>
      <button className="rescue-tool-head" onClick={() => setOpen((v) => !v)}>
        <span className={`rescue-tool-icon status-${item.status}`}>{icon}</span>
        <span className="rescue-tool-name">{item.name}</span>
        <span className="rescue-tool-status">{statusLabel(item.status)}</span>
        <span className="rescue-tool-caret">{open ? "▾" : "▸"}</span>
      </button>
      {open && item.detail && <pre className="rescue-tool-detail">{item.detail}</pre>}
    </div>
  );
}

// ---------------------------------------------------------- 辅助

function historyToTimeline(session: RescueSession): TimelineItem[] {
  const items: TimelineItem[] = [];
  for (const m of session.history) {
    if (m.role === "user" && m.content) {
      items.push({ key: nextKey(), kind: "user", text: m.content });
    } else if (m.role === "assistant") {
      if (m.content) items.push({ key: nextKey(), kind: "assistant", text: m.content });
      for (const call of m.toolCalls ?? []) {
        items.push({ key: nextKey(), kind: "tool", id: call.id, name: call.name, status: "done" });
      }
    } else if (m.role === "tool") {
      items.push({
        key: nextKey(),
        kind: "tool",
        id: m.toolCallId ?? "",
        name: m.name ?? "tool",
        status: m.isError ? "error" : "done",
        detail: m.content,
      });
    }
  }
  return items;
}

function appendAssistantDelta(prev: TimelineItem[], delta: string): TimelineItem[] {
  const last = prev[prev.length - 1];
  if (last && last.kind === "assistant") {
    return [...prev.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...prev, { key: nextKey(), kind: "assistant", text: delta }];
}

function riskLabel(risk?: string): string {
  switch (risk) {
    case "edit":
      return "编辑文件";
    case "danger":
      return "危险操作";
    case "exec":
      return "执行命令";
    default:
      return "操作";
  }
}

function statusLabel(status: ToolStatus): string {
  switch (status) {
    case "done":
      return "完成";
    case "running":
      return "运行中";
    case "error":
      return "失败";
    case "rejected":
      return "已拒绝";
  }
}

/// 极简 Markdown：只处理代码块、行内代码、加粗与换行，避免引入重型渲染。
function renderMarkdownLite(text: string) {
  const parts: JSX.Element[] = [];
  const segments = text.split(/(```[\s\S]*?```|`[^`]+`)/g);
  segments.forEach((seg, i) => {
    if (seg.startsWith("```")) {
      const code = seg.replace(/^```[a-zA-Z]*\n?/, "").replace(/```$/, "");
      parts.push(
        <pre key={i} className="rescue-md-code">
          {code}
        </pre>,
      );
    } else if (seg.startsWith("`") && seg.endsWith("`") && seg.length > 2) {
      parts.push(
        <code key={i} className="rescue-md-inline">
          {seg.slice(1, -1)}
        </code>,
      );
    } else {
      parts.push(
        <span key={i} style={{ whiteSpace: "pre-wrap" }}>
          {seg}
        </span>,
      );
    }
  });
  return <div className="rescue-md">{parts}</div>;
}
