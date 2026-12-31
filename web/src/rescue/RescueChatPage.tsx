/*
 * 应急 Agent 的对话面板：嵌在统一实例页 /rescue 的「对话」分区里。
 *
 * 外壳（标题栏、返回、侧栏导航）交给面板 Decorator 与 RescueManagePage，
 * 这里只负责会话列表、流式时间线、工具卡片与输入框上方固定的四态审批卡。
 */
import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { AddIcon, CloseIcon, LightbulbIcon, MenuIcon, SettingsIcon, WarningIcon } from "../components/icons";
import { Dialog } from "../components/Dialog";
import { withBase } from "../base";
import { requestDeveloperPassword } from "../elevation";
import { Markdown } from "../pages/chat/Markdown";
import { ContextMeter } from "../pages/chat/ContextMeter";
import {
  rescueApi,
  subscribeRescueStream,
  type RescueBootstrap,
  type RescueConnection,
  type RescueEvent,
  type RescueSession,
  type RescueSessionItem,
  type RescueStatus,
  type RescueStreamHandle,
} from "./rescueApi";
import "./rescue.css";

const SubagentModelPolicyDialog = lazy(() => import("./SubagentModelPolicyDialog").then((m) => ({ default: m.SubagentModelPolicyDialog })));

type ToolStatus = "running" | "done" | "error" | "rejected";

type TimelineItem =
  | { key: string; kind: "user"; text: string; origin?: string }
  | { key: string; kind: "thinking"; text: string }
  | { key: string; kind: "assistant"; text: string }
  | { key: string; kind: "tool"; id: string; name: string; status: ToolStatus; detail?: string }
  | { key: string; kind: "error"; text: string };

let keySeq = 0;
const nextKey = () => `k${++keySeq}`;

/// 与服务端 ExternalTaskScheduler 的信封格式配套：只对带 origin 的消息拆出信封，
/// 普通用户消息即使手写同样文本也不会被当成服务端注入。
function splitExternalEnvelope(text: string): { envelope: string; prompt: string } {
  const sep = text.indexOf("\n---\n");
  if (sep < 0) return { envelope: text, prompt: "" };
  return { envelope: text.slice(0, sep), prompt: text.slice(sep + 5) };
}

export function RescueChatPanel({
  status,
  onOpenSettings,
}: {
  status: RescueStatus;
  onOpenSettings: () => void;
}) {
  const [bootstrap, setBootstrap] = useState<RescueBootstrap | null>(null);
  const [sessions, setSessions] = useState<RescueSessionItem[]>([]);
  const [current, setCurrent] = useState<RescueSession | null>(null);
  const [timeline, setTimeline] = useState<TimelineItem[]>([]);
  const [input, setInput] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [showNew, setShowNew] = useState(false);
  const [subModelOpen, setSubModelOpen] = useState(false);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [sending, setSending] = useState(false);
  const [approval, setApproval] = useState<RescueEvent | null>(null);
  const [rejectReason, setRejectReason] = useState("");
  const streamRef = useRef<(RescueStreamHandle & { sessionId: string }) | null>(null);
  const bottomRef = useRef<HTMLDivElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  /// 是否跟随最新内容：用户往上翻立刻放开，滚回底部或点「查看完成结果」才重新接管。
  const followRef = useRef(true);
  const expectedTopRef = useRef(-1);
  const wasRunningRef = useRef(false);
  const [doneNotice, setDoneNotice] = useState(false);
  const openedInitialRef = useRef(false);
  const currentIdRef = useRef<string | null>(null);
  currentIdRef.current = current?.id ?? null;
  const statusRunningRef = useRef(status.running);
  statusRunningRef.current = status.running;

  const scrollBottom = useCallback(() => {
    requestAnimationFrame(() => {
      const el = scrollRef.current;
      if (!el || !followRef.current) return;
      el.scrollTop = el.scrollHeight;
      expectedTopRef.current = el.scrollTop;
    });
  }, []);

  const jumpToBottom = useCallback(() => {
    followRef.current = true;
    setDoneNotice(false);
    requestAnimationFrame(() => {
      const el = scrollRef.current;
      if (!el) return;
      el.scrollTop = el.scrollHeight;
      expectedTopRef.current = el.scrollTop;
    });
  }, []);

  const handleEvent = useCallback(
    (event: RescueEvent) => {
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
        setCurrent((c) => (c ? mergeContextFields(c, event as unknown as Partial<RescueSession>) : c));
      }
      switch (event.type) {
        case "snapshot": {
          // 每次建立 SSE 连接时服务端先发一份完整会话快照；断线重连后用它
          // 对齐会话元数据、上下文用量，并以快照为准校正 running。
          const snap = event as unknown as RescueSession;
          if (snap.id && currentIdRef.current && snap.id !== currentIdRef.current) break;
          setCurrent((c) => {
            if (!c) return c;
            const merged = mergeContextFields(c, snap);
            // The snapshot is authoritative for liveness; a missed turn_end
            // must not leave this surface spinning forever.
            return typeof snap.running === "boolean" ? { ...merged, running: snap.running } : merged;
          });
          break;
        }
        case "heartbeat":
        case "state":
          if (typeof event.running === "boolean") {
            setCurrent((c) => (c ? { ...c, running: event.running! } : c));
          }
          break;
        case "user": {
          // 本地发送已经乐观加入时间线；外部无头调用没有乐观项，按 origin 补入。
          const origin = (event as { origin?: string }).origin;
          if (origin === "external_headless") {
            const text = event.text ?? "";
            setTimeline((prev) => (
              prev.some((it) => it.kind === "user" && it.text === text)
                ? prev
                : [...prev, { key: nextKey(), kind: "user", text, origin }]
            ));
            scrollBottom();
          }
          break;
        }
        case "assistant_delta":
          setTimeline((prev) => appendAssistantDelta(prev, event.text ?? ""));
          scrollBottom();
          break;
        case "thinking_delta":
          setTimeline((prev) => appendThinkingDelta(prev, event.text ?? ""));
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
        case "turn_finished":
        case "turn_end":
          setApproval(null);
          setCurrent((c) => (c ? { ...c, running: false } : c));
          break;
        case "error":
          setTimeline((prev) => [...prev, { key: nextKey(), kind: "error", text: event.message ?? "发生错误" }]);
          scrollBottom();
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

  /// 确保该会话的 SSE 监听已经建立并完成服务端注册后才返回。
  const ensureStream = useCallback(
    (sessionId: string): Promise<void> => {
      const existing = streamRef.current;
      if (existing && existing.sessionId === sessionId) {
        return existing.ready;
      }
      stopStream();
      const handle = subscribeRescueStream(sessionId, handleEvent, () => {
        // 服务端断开/实例重启后清掉引用，下一次发送会重新建立订阅。
        if (streamRef.current && streamRef.current.ready === handle.ready) {
          streamRef.current = null;
        }
      });
      streamRef.current = { ...handle, sessionId };
      return handle.ready;
    },
    [handleEvent, stopStream],
  );

  useEffect(() => () => stopStream(), [stopStream]);

  const openSession = useCallback(
    async (id: string) => {
      setError(null);
      setDrawerOpen(false);
      try {
        const session = await rescueApi.openSession(id);
        setCurrent(session);
        setTimeline(historyToTimeline(session));
        setApproval(session.pendingApproval ?? null);
        if (statusRunningRef.current) {
          await ensureStream(id);
        }
        followRef.current = true;
        setDoneNotice(false);
        setTimeout(scrollBottom, 50);
      } catch (e) {
        setError(e instanceof Error ? e.message : "打开会话失败");
      }
    },
    [ensureStream, scrollBottom],
  );

  // 初始加载：总会话列表；若运行中且已有会话，自动打开最近一个。
  useEffect(() => {
    let alive = true;
    rescueApi
      .bootstrap()
      .then((b) => {
        if (!alive) return;
        setBootstrap(b);
        setSessions(b.sessions);
        if (!openedInitialRef.current && b.sessions.length > 0) {
          openedInitialRef.current = true;
          void openSession(b.sessions[0].id);
        }
      })
      .catch((e) => setError(e instanceof Error ? e.message : "加载失败"));
    return () => {
      alive = false;
    };
  }, [openSession]);

  // 实例停止时断开流、关闭审批卡；重新启动后重新拉取一次状态。
  useEffect(() => {
    if (!status.running) {
      stopStream();
      setApproval(null);
      setCurrent((c) => (c ? { ...c, running: false } : c));
    } else {
      rescueApi
        .bootstrap()
        .then((b) => {
          setBootstrap(b);
          setSessions(b.sessions);
        })
        .catch(() => {});
    }
  }, [status.running, stopStream]);

  const createSession = async (title: string, connectionId: string, model: string | null, mode: string) => {
    if (!status.running) return;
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
      await ensureStream(session.id);
    } catch (e) {
      setError(e instanceof Error ? e.message : "创建会话失败");
    }
  };

  const send = async () => {
    const text = input.trim();
    if (!text || sending || current?.running || !status.running || !bootstrap) return;
    setSending(true);
    setError(null);
    try {
      let target: RescueSession;
      if (current) {
        target = current;
        // 先确认 SSE 已注册，避免第一段回复/审批在订阅前丢失。
        await ensureStream(target.id);
      } else {
        const connectionId = bootstrap.defaultConnectionId ?? bootstrap.connections[0]?.id;
        if (!connectionId) throw new Error("没有可用模型账户，请先在面板「账户」中添加");
        const created = await rescueApi.createSession(text.slice(0, 20), connectionId, null, "ask");
        setSessions((prev) => [
          { id: created.id, title: created.title, model: created.model, createdAt: Date.now(), running: true },
          ...prev,
        ]);
        setCurrent(created);
        setTimeline([]);
        setApproval(null);
        target = created;
        await ensureStream(created.id);
      }
      setTimeline((prev) => [...prev, { key: nextKey(), kind: "user", text }]);
      setInput("");
      setCurrent((c) => (c ? { ...c, running: true } : c));
      followRef.current = true;
      setDoneNotice(false);
      scrollBottom();
      const result = await rescueApi.sendMessage(target.id, text);
      if (!result.started) {
        setCurrent((c) => (c ? { ...c, running: false } : c));
        setTimeline((prev) => [
          ...prev,
          { key: nextKey(), kind: "error", text: "当前会话仍有上一回合在执行，请等它结束或先停止" },
        ]);
      }
    } catch (e) {
      setTimeline((prev) => [
        ...prev,
        { key: nextKey(), kind: "error", text: e instanceof Error ? e.message : "发送失败" },
      ]);
      setCurrent((c) => (c ? { ...c, running: false } : c));
    } finally {
      setSending(false);
    }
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
  // 焦点在输入框里时不拦截数字键（否则无法填写拒绝理由）。
  useEffect(() => {
    if (!approval) return;
    const onKey = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      if (
        target &&
        (target.tagName === "INPUT" ||
          target.tagName === "TEXTAREA" ||
          target.tagName === "SELECT" ||
          target.isContentEditable)
      ) {
        return;
      }
      if (e.key === "1") approve("once");
      else if (e.key === "2") {
        // 解释器/高风险程序不提供「本会话同意」。
        if (approval.context?.sessionApprovable !== false) approve("session");
      }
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
        stopStream();
        setCurrent(null);
        setTimeline([]);
        setApproval(null);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "删除失败");
    }
  };

  const sessionListContent = (
    <>
      <div className="rescue-side-head">
        <span className="rescue-side-title">会话</span>
        <button
          className="btn btn-outline rescue-new-btn"
          disabled={!status.running}
          onClick={() => setShowNew(true)}
        >
          <AddIcon size={14} />
          新会话
        </button>
      </div>
      <div className="rescue-session-list">
        {sessions.length === 0 && <div className="rescue-empty-side">还没有会话，直接在下方输入即可自动创建</div>}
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
              <CloseIcon size={13} />
            </button>
          </div>
        ))}
      </div>
    </>
  );

  const running = !!(current?.running || sending);

  // 跟滚：内容变化或回合状态变化时，只有用户没往上翻才贴底。
  useLayoutEffect(() => {
    if (!followRef.current) return;
    const el = scrollRef.current;
    if (!el) return;
    el.scrollTop = el.scrollHeight;
    expectedTopRef.current = el.scrollTop;
  }, [timeline, running]);

  // 回合结束（模型停止输出）：仍在底部就贴底；用户在上面看结果时不打扰，只浮出按钮。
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

  return (
    <div className="rescue-chat">
      <aside className="rescue-side">{sessionListContent}</aside>

      {drawerOpen && (
        <div className="rescue-drawer-overlay" onClick={() => setDrawerOpen(false)}>
          <aside className="rescue-drawer" onClick={(e) => e.stopPropagation()}>
            <button className="rescue-drawer-close" onClick={() => setDrawerOpen(false)}>
              <CloseIcon size={16} />
            </button>
            {sessionListContent}
          </aside>
        </div>
      )}

      <section className="rescue-main">
        <div className="rescue-chat-head">
          <button
            className="icon-btn on-variant rescue-drawer-btn"
            title="会话列表"
            onClick={() => setDrawerOpen(true)}
          >
            <MenuIcon size={18} />
          </button>
          <div className="rescue-chat-title">
            <div className="rescue-chat-name">{current?.title ?? "应急修复 Agent"}</div>
            <div className="rescue-chat-sub">
              {current ? current.model : "查日志、看面板状态、修实例、改配置"}
              {current?.running ? " · 正在执行" : ""}
            </div>
          </div>
          <span className="spacer" />
          {current && (
            <ContextMeter
              used={current.contextTokens ?? null}
              max={current.contextWindow ?? 0}
              maxSource={current.contextSource || null}
              estimated={current.contextEstimated ?? current.contextTokens == null}
              context={current.contextBreakdown ?? null}
              lastOutput={current.lastOutputTokens ?? null}
              sessionInput={current.sessionInputTokens ?? 0}
              sessionOutput={current.sessionOutputTokens ?? 0}
              popupClassName="rescue-theme"
              hint="当前占用是模型这一轮实际看到的 tokens（含缓存前缀；上一次服务商用量 + 之后新增内容的估算）；构成按字符估算（约 3 字符/token，图片按 1K/张），接近窗口上限前自动压缩。"
            />
          )}
          {current && status.running && (
            <button
              className="btn btn-text ripple-host"
              style={{ fontSize: 12, whiteSpace: "nowrap" }}
              title={current.subagentModel
                ? (current.subagentModelMode === "enforced" ? "子 Agent 强制限定：" : "子 Agent 常用模型：") + current.subagentModel
                : "子 Agent 模型策略（跟随 / 常用 / 强制）"}
              onClick={() => setSubModelOpen(true)}
            >
              子模型{current.subagentModel ? `·${current.subagentModel}` : ""}
            </button>
          )}
          {current && status.running && (
            <select
              className="input rescue-mode-select"
              value={current.permissionMode}
              onChange={(e) => switchMode(e.target.value)}
              title="当前会话权限模式"
            >
              <option value="ask">始终询问</option>
              <option value="auto_edit">必要时询问</option>
              <option value="yolo">完全自动</option>
            </select>
          )}
          {current?.running && (
            <button
              className="btn btn-outline ripple-host rescue-stop-btn"
              onClick={() => void rescueApi.cancel(current.id)}
            >
              停止
            </button>
          )}
          <button
            className="icon-btn on-variant ripple-host"
            title="实例设置"
            onClick={onOpenSettings}
          >
            <SettingsIcon size={18} />
          </button>
        </div>

        <div className="rescue-timeline-wrap">
        <div
          className="rescue-timeline"
          ref={scrollRef}
          onWheel={(e) => {
            if (e.deltaY < 0) followRef.current = false;
          }}
          onTouchMove={() => {
            followRef.current = false;
          }}
          onScroll={(e) => {
            const el = e.currentTarget;
            if (Math.abs(el.scrollTop - expectedTopRef.current) <= 2) return;
            const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 4;
            followRef.current = atBottom;
            if (atBottom) setDoneNotice(false);
          }}
        >
          {!status.running ? (
            <div className="rescue-placeholder">
              <div className="rescue-placeholder-title">应急 Agent 未启动</div>
              <p className="rescue-placeholder-sub">
                面板最后手段，不可以经常日常使用。权限过大，请确认你明白自己在做什么。
                <br />
                请先在上方状态卡片点击「启动」，启动后回到这里即可对话与维修。
              </p>
            </div>
          ) : !current ? (
            <div className="rescue-placeholder">
              <div className="rescue-placeholder-title">应急修复 Agent</div>
              <div className="rescue-placeholder-sub">
                查日志、看面板状态、修实例、改配置。直接在下方输入指令即可自动开始，或从左侧选择已有会话。
              </div>
              {sessions.length > 0 && (
                <div className="rescue-quick-sessions">
                  {sessions.slice(0, 5).map((s) => (
                    <button
                      key={s.id}
                      className="btn btn-outline ripple-host"
                      onClick={() => void openSession(s.id)}
                    >
                      {s.title}
                    </button>
                  ))}
                </div>
              )}
            </div>
          ) : (
            <>
              {timeline.length === 0 && (
                <div className="rescue-empty-timeline">
                  输入你的第一个指令，例如「看下 Pi 实例为什么起不来」或「列出 panel_status」。
                </div>
              )}
              {timeline.map((item) => (
                <TimelineRow key={item.key} item={item} />
              ))}
            </>
          )}
          <div ref={bottomRef} />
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
            placeholder={
              !status.running
                ? "请先启动应急 Agent"
                : current?.running
                  ? "正在执行…"
                  : "输入指令，Enter 发送，Shift+Enter 换行"
            }
            value={input}
            disabled={!status.running || current?.running || sending}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) {
                e.preventDefault();
                void send();
              }
            }}
            rows={2}
          />
          <button
            className="rescue-send btn btn-raised ripple-host"
            disabled={!status.running || !input.trim() || current?.running || sending}
            onClick={() => void send()}
          >
            {sending ? "…" : "发送"}
          </button>
        </div>
        {error && (
          <div className="rescue-error form-error">
            <span>
              {error.includes("developer_elevation_required")
                ? "需要开发者密码提权后才能操作应急 Agent"
                : error}
            </span>
            {error.includes("developer_elevation_required") && (
              <button
                className="btn btn-raised"
                onClick={() => void requestDeveloperPassword().then((ok) => ok && window.location.reload())}
              >
                提权
              </button>
            )}
          </div>
        )}
      </section>

      {subModelOpen && (
        <Suspense fallback={null}>
          <SubagentModelPolicyDialog
            open={subModelOpen}
            session={current}
            connections={bootstrap?.connections ?? []}
            onClose={() => setSubModelOpen(false)}
            onUpdated={(updated) => setCurrent(updated)}
            onError={(msg) => setError(msg)}
          />
        </Suspense>
      )}
      <Dialog open={showNew} title="新建会话" onClose={() => setShowNew(false)}>
        {bootstrap ? (
          <NewSessionForm
            bootstrap={bootstrap}
            onCancel={() => setShowNew(false)}
            onCreate={(t, c, m, md) => void createSession(t, c, m, md)}
          />
        ) : (
          <div style={{ fontSize: 13 }}>正在读取可用模型账户…</div>
        )}
      </Dialog>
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
  const selected: RescueConnection | undefined = connections.find((c) => c.id === connectionId);
  const [model, setModel] = useState(selected?.defaultModel ?? "");

  useEffect(() => {
    const next = connections.find((c) => c.id === connectionId);
    setModel(next?.defaultModel ?? "");
  }, [connectionId]); // eslint-disable-line react-hooks/exhaustive-deps

  if (connections.length === 0) {
    return (
      <div className="rescue-form-warn">
        没有可用的模型账户。请先在面板
        <a href={withBase("/accounts")} style={{ textDecoration: "underline", margin: "0 3px" }}>
          账户
        </a>
        里添加一个账户，或设置 HDSL_RESCUE_API_KEY / HDSL_RESCUE_BASE_URL / HDSL_RESCUE_MODEL 环境变量。
      </div>
    );
  }

  return (
    <div className="rescue-new-form">
      <label className="rescue-field">
        <span>会话标题</span>
        <input
          className="input"
          placeholder="如：修 Pi 启动"
          value={title}
          onChange={(e) => setTitle(e.target.value)}
        />
      </label>
      <label className="rescue-field">
        <span>模型账户</span>
        <select className="input" value={connectionId} onChange={(e) => setConnectionId(e.target.value)}>
          {connections.map((c) => (
            <option key={c.id} value={c.id}>
              {c.displayName}（{c.protocol} · {c.maskedKey}）
            </option>
          ))}
        </select>
      </label>
      <label className="rescue-field">
        <span>模型</span>
        <input
          className="input"
          list="rescue-model-list"
          placeholder={`默认 ${selected?.defaultModel ?? "跟随账户"}`}
          value={model}
          onChange={(e) => setModel(e.target.value)}
        />
        <datalist id="rescue-model-list">
          {(selected?.models ?? []).map((m) => (
            <option key={m} value={m} />
          ))}
        </datalist>
      </label>
      <label className="rescue-field">
        <span>权限模式</span>
        <select className="input" value={mode} onChange={(e) => setMode(e.target.value)}>
          <option value="ask">始终询问</option>
          <option value="auto_edit">必要时询问</option>
          <option value="yolo">完全自动</option>
        </select>
      </label>
      <div className="rescue-form-actions">
        <button className="btn btn-text ripple-host" onClick={onCancel}>
          取消
        </button>
        <button
          className="btn btn-raised ripple-host"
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
        {approval.context?.sessionApprovable !== false && (
          <button className="ap-session" onClick={() => onApprove("session")}>
            2 本会话同意
          </button>
        )}
        <button className="ap-reject" onClick={() => onApprove("reject")}>
          3 拒绝
        </button>
        <input
          id="rescue-reject-reason"
          className="ap-reason"
          placeholder="拒绝理由…"
          value={rejectReason}
          onChange={(e) => onReasonChange(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && rejectReason.trim()) onApprove("reject_with_reason");
          }}
        />
        <button
          className="ap-reject-reason"
          disabled={!rejectReason.trim()}
          onClick={() => onApprove("reject_with_reason")}
        >
          4 拒绝并说明
        </button>
      </div>
    </div>
  );
}

function TimelineRow({ item }: { item: TimelineItem }) {
  switch (item.kind) {
    case "user":
      if (item.origin === "external_headless") {
        const { envelope, prompt } = splitExternalEnvelope(item.text);
        return (
          <div className="rescue-row rescue-row-user">
            <div className="rescue-external-message">
              <div className="rescue-server-envelope" role="note" aria-label="服务端注入的不可信来源信封">
                <div className="rescue-server-envelope-title">服务端注入 · 外部无头调用 · 不可信来源信封</div>
                <pre className="rescue-server-envelope-body">{envelope}</pre>
              </div>
              {prompt && <div className="rescue-bubble-user">{prompt}</div>}
            </div>
          </div>
        );
      }
      return (
        <div className="rescue-row rescue-row-user">
          <div className="rescue-bubble-user">{item.text}</div>
        </div>
      );
    case "assistant":
      return (
        <div className="rescue-row rescue-row-assistant">
          <div className="rescue-bubble-assistant">
            <Markdown content={item.text} />
          </div>
        </div>
      );
    case "thinking":
      return <ThinkingRow item={item} />;
    case "tool":
      return <ToolRow item={item} />;
    case "error":
      return <div className="rescue-row rescue-row-error"><WarningIcon size={14} /> {item.text}</div>;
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

/// 思考过程：默认折起成一行「思考过程 · N 字」，点开看全文（历史与实时都走这里）。
function ThinkingRow({ item }: { item: Extract<TimelineItem, { kind: "thinking" }> }) {
  const [open, setOpen] = useState(false);
  return (
    <div className={`rescue-row rescue-row-thinking${open ? " is-open" : ""}`}>
      <button className="rescue-think-head" onClick={() => setOpen((v) => !v)}>
        <span className="rescue-tool-caret">{open ? "▾" : "▸"}</span>
        <span className="studio-think-bulb" aria-hidden="true"><LightbulbIcon size={13} /></span>
        <span>思考过程</span>
        <span className="rescue-think-chars">{item.text.length} 字</span>
      </button>
      {open && <div className="rescue-think-body">{item.text}</div>}
    </div>
  );
}

// ---------------------------------------------------------- 辅助

/// 把上下文用量相关字段从事件/快照合并进当前会话，未带到的字段保留旧值。
function mergeContextFields(session: RescueSession, patch: Partial<RescueSession>): RescueSession {
  return {
    ...session,
    contextWindow: patch.contextWindow ?? session.contextWindow,
    contextTokens: patch.contextTokens ?? session.contextTokens,
    contextPercent: patch.contextPercent ?? session.contextPercent,
    contextSource: patch.contextSource ?? session.contextSource,
    contextBreakdown: patch.contextBreakdown ?? session.contextBreakdown,
    contextEstimated: patch.contextEstimated ?? session.contextEstimated,
    lastOutputTokens: patch.lastOutputTokens ?? session.lastOutputTokens,
    sessionInputTokens: patch.sessionInputTokens ?? session.sessionInputTokens,
    sessionOutputTokens: patch.sessionOutputTokens ?? session.sessionOutputTokens,
  };
}

function historyToTimeline(session: RescueSession): TimelineItem[] {
  const items: TimelineItem[] = [];
  const toolIndex = new Map<string, number>();
  for (const m of session.history) {
    if (m.runtimeContext || m.injectedContext
        || (m.content ?? "").startsWith("<system-reminder>\n")) {
      continue;
    }
    if (m.role === "user" && m.content) {
      items.push({ key: nextKey(), kind: "user", text: m.content, origin: m.origin });
    } else if (m.role === "assistant") {
      if (m.thinking) items.push({ key: nextKey(), kind: "thinking", text: m.thinking });
      if (m.content) items.push({ key: nextKey(), kind: "assistant", text: m.content });
      for (const call of m.toolCalls ?? []) {
        if (toolIndex.has(call.id)) continue;
        toolIndex.set(call.id, items.length);
        items.push({ key: nextKey(), kind: "tool", id: call.id, name: call.name, status: "done", detail: call.arguments });
      }
    } else if (m.role === "tool") {
      const id = m.toolCallId ?? "";
      const at = toolIndex.get(id);
      const next: TimelineItem = {
        key: at !== undefined ? items[at].key : nextKey(),
        kind: "tool",
        id,
        name: m.name ?? "tool",
        status: m.isError ? "error" : "done",
        detail: m.content,
      };
      if (at !== undefined) items[at] = next;
      else {
        toolIndex.set(id, items.length);
        items.push(next);
      }
    }
  }
  return items;
}

function upsertTool(prev: TimelineItem[], event: RescueEvent, status: ToolStatus): TimelineItem[] {
  const id = event.id ?? "";
  const detail = event.result ?? event.reason ?? event.arguments;
  const exists = prev.some((item) => item.kind === "tool" && item.id === id && id !== "");
  if (exists) {
    return prev.map((item) =>
      item.kind === "tool" && item.id === id
        ? {
            ...item,
            name: event.name || item.name,
            status,
            detail: detail ?? item.detail,
          }
        : item,
    );
  }
  return [
    ...prev,
    { key: nextKey(), kind: "tool", id, name: event.name ?? "tool", status, detail },
  ];
}

function appendAssistantDelta(prev: TimelineItem[], delta: string): TimelineItem[] {
  const last = prev[prev.length - 1];
  if (last && last.kind === "assistant") {
    return [...prev.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...prev, { key: nextKey(), kind: "assistant", text: delta }];
}

function appendThinkingDelta(prev: TimelineItem[], delta: string): TimelineItem[] {
  const last = prev[prev.length - 1];
  if (last && last.kind === "thinking") {
    return [...prev.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...prev, { key: nextKey(), kind: "thinking", text: delta }];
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
