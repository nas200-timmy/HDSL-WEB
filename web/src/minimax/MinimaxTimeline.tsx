import { createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { MessageItem, ToolCallItem } from "./types";
import { Markdown } from "../pages/chat/Markdown";
import { tryCopyClipboardText } from "../utils";
import {
  buildTurnSegments,
  formatClockHHmm,
  formatDurationText,
  toolActionLabel,
  toolInputDetail,
  toolLineSummary,
  toolOutputText,
  toolStatusText,
  type ActivityEntry,
} from "./turnModel";
import octopusHome from "./assets/octopus-home.png";
import { MinimaxHeroPixelWordmark } from "./MinimaxHeroPixelWordmark";
import {
  anchoredScrollTop,
  distanceToBottom,
  maxScrollTop,
  shouldFollowContentUpdate,
  shouldShowJumpButton,
  shouldStickAfterUserScroll,
  USER_SCROLL_INTENT_WINDOW_MS,
} from "./scrollFollow";

type AnchorToggle = (button: HTMLButtonElement | null, toggle: () => void) => void;
const AnchorToggleContext = createContext<AnchorToggle>((_button, toggle) => toggle());
import {
  IconArrowUp,
  IconCheck,
  IconChevronRight,
  IconCode,
  IconCopy,
  IconEdit,
  IconFile,
  IconGlobe,
  IconSearch,
  IconSparkle,
  IconTerminal,
  IconUndo,
  IconWrench,
} from "./MinimaxIcons";

interface Props {
  resetKey: string;
  messages: MessageItem[];
  running: boolean;
  sessionTitle: string;
  workspace: string;
  isDraft: boolean;
  /** 服务端还有更早的历史可翻。 */
  hasMoreHistory?: boolean;
  loadingOlder?: boolean;
  onLoadOlder?: () => void;
  onForkMessage: (m: MessageItem) => void;
  onRewindMessage: (m: MessageItem) => void;
  onFillComposer?: (text: string) => void;
}

function ToolTypeIcon({ name }: { name: string }) {
  const k = name.toLowerCase();
  if (/(bash|shell|terminal|exec|command|run)/.test(k)) return <IconTerminal size={14} />;
  if (/(write|edit|patch|notebook)/.test(k)) return <IconEdit size={14} />;
  if (/(grep|search|glob|find)/.test(k)) return <IconSearch size={14} />;
  if (/(web|fetch|http|url|browser)/.test(k)) return <IconGlobe size={14} />;
  if (/(read|file|list)/.test(k)) return <IconFile size={14} />;
  return <IconWrench size={14} />;
}

function ToolRow({ tool }: { tool: ToolCallItem }) {
  const [open, setOpen] = useState(false);
  const toggleWithAnchor = useContext(AnchorToggleContext);
  const summary = toolLineSummary(tool);
  const running = tool.status === 1 || tool.status === 4 || tool.status === 5;
  const failed = tool.status === 3;
  return (
    <div className={`mm-tool-card${running ? " running" : ""}${failed ? " failed" : ""}${open ? " open" : ""}`}>
      <button type="button" className="mm-tool-head" onClick={(e) => toggleWithAnchor(e.currentTarget, () => setOpen((v) => !v))} aria-expanded={open}>
        <span className={`mm-tool-type-icon${failed ? " err" : ""}`}><ToolTypeIcon name={tool.name} /></span>
        <span className="mm-tool-line-text">
          <span className="mm-tool-name">{toolActionLabel(tool)}</span>
          {summary && <span className="mm-tool-summary">{summary}</span>}
        </span>
        {running && <span className="mm-row-spinner sm" />}
        {!running && tool.durationMs ? (
          <span className="mm-tool-dur">{tool.durationMs >= 1000 ? `${(tool.durationMs / 1000).toFixed(1)}s` : `${tool.durationMs}ms`}</span>
        ) : null}
        <span className={`mm-act-caret${open ? " open" : ""}`}><IconChevronRight size={12} /></span>
      </button>
      {open && (
        <div className="mm-tool-body">
          <div className="mm-tool-status-head">{toolStatusText(tool.status)}</div>
          {(tool.args || tool.args === "") && (
            <div className="mm-tool-io-block">
              <div className="mm-tool-io-label">输入</div>
              <pre className="mm-tool-io-pre">{toolInputDetail(tool.args) || "（空参数）"}</pre>
            </div>
          )}
          <div className="mm-tool-io-block">
            <div className="mm-tool-io-label">输出</div>
            <pre className="mm-tool-io-pre">{tool.result ? toolOutputText(tool.result) : running ? "执行中…" : "（无输出）"}</pre>
          </div>
        </div>
      )}
    </div>
  );
}

function ThinkEntryRow({ text, thinkingMs, labelPrefix }: { text: string; thinkingMs?: number; labelPrefix?: string }) {
  const [open, setOpen] = useState(false);
  const toggleWithAnchor = useContext(AnchorToggleContext);
  const label = labelPrefix
    ? labelPrefix
    : thinkingMs
      ? `思考过程 · ${(thinkingMs / 1000).toFixed(1)}s`
      : "思考过程";
  return (
    <div className="mm-think-block">
      <button type="button" className="mm-think-toggle" onClick={(e) => toggleWithAnchor(e.currentTarget, () => setOpen((v) => !v))} aria-expanded={open}>
        <span className="mm-think-icon"><IconSparkle size={14} /></span>
        <span className="mm-think-label">{label}</span>
        <span className={`mm-act-caret${open ? " open" : ""}`}><IconChevronRight size={12} /></span>
      </button>
      {open && <div className="mm-think-body">{text}</div>}
    </div>
  );
}

function renderActivityEntry(e: ActivityEntry) {
  if (e.kind === "think") return <ThinkEntryRow key={e.key} text={e.text} thinkingMs={e.thinkingMs} />;
  return <ToolRow key={e.key} tool={e.tool} />;
}

function ActivityGroup({
  label,
  entries,
  expandSeq,
  expandOpen,
}: {
  label: string;
  entries: ActivityEntry[];
  expandSeq: number;
  expandOpen: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [lastExpandSeq, setLastExpandSeq] = useState(expandSeq);
  const toggleWithAnchor = useContext(AnchorToggleContext);
  if (expandSeq !== lastExpandSeq) {
    setLastExpandSeq(expandSeq);
    setOpen(expandOpen);
  }

  return (
    <div className={`mm-activity-group${open ? " open" : ""}`}>
      <button type="button" className="mm-activity-summary" onClick={(e) => toggleWithAnchor(e.currentTarget, () => setOpen((v) => !v))} aria-expanded={open}>
        <span className="mm-activity-lead-icon"><IconSparkle size={13} /></span>
        <span className="mm-activity-label">{label}</span>
        <span className={`mm-act-caret${open ? " open" : ""}`}><IconChevronRight size={12} /></span>
      </button>
      {open && <div className="mm-activity-detail">{entries.map(renderActivityEntry)}</div>}
    </div>
  );
}

function DeliverableCards({ items }: { items: string[] }) {
  return (
    <div className="mm-file-cards">
      {items.map((name, i) => {
        const clean = name.split(/[?#]/)[0];
        const base = clean.split(/[\\/]/).pop() || name;
        const dot = base.lastIndexOf(".");
        const ext = dot > 0 ? base.slice(dot + 1).toUpperCase() : "FILE";
        return (
          <div className="mm-file-card" key={`${name}-${i}`} title={name}>
            <div className="mm-file-card-icon"><IconCode size={20} /></div>
            <div className="mm-file-card-text">
              <div className="mm-file-card-name">{base}</div>
              <div className="mm-file-card-ext">{ext}</div>
            </div>
          </div>
        );
      })}
    </div>
  );
}

function AssistantTextBlock({
  msg,
  streaming,
  onFork,
}: {
  msg: MessageItem;
  streaming: boolean;
  onFork: () => void;
}) {
  const [copied, setCopied] = useState(false);
  const doCopy = async () => {
    if (!msg.text) return;
    const ok = await tryCopyClipboardText(msg.text);
    if (ok) {
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1600);
    }
  };
  return (
    <div className="mm-assistant-block">
      {msg.text && (
        <div className="mm-assistant-text">
          <Markdown content={msg.text} streaming={streaming} breaks />
        </div>
      )}
      {msg.deliverables.length > 0 && <DeliverableCards items={msg.deliverables} />}
      {!streaming && (msg.text || msg.deliverables.length > 0) && (
        <div className="mm-msg-foot">
          {msg.text && (
            <button type="button" className="mm-icon-act" title={copied ? "已复制" : "复制回复"} onClick={() => void doCopy()}>
              {copied ? <IconCheck size={14} /> : <IconCopy size={14} />}
            </button>
          )}
          {msg.canFork && (
            <button type="button" className="mm-icon-act" title="从此处分叉会话" onClick={onFork}>
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M6 3v12m0 0a3 3 0 1 0 0 6 3 3 0 0 0 0-6Zm0 0c6 0 12-2 12-9m0 0a3 3 0 1 0 0-6 3 3 0 0 0 0 6Z" />
              </svg>
            </button>
          )}
          {msg.timestamp > 0 && (
            <span
              className="mm-foot-time"
              title={msg.usage?.inputTokens !== undefined ? `输入 ${msg.usage.inputTokens} · 输出 ${msg.usage.outputTokens ?? 0} tokens` : undefined}
            >
              {formatClockHHmm(msg.timestamp)}
            </span>
          )}
        </div>
      )}
    </div>
  );
}

export function MinimaxTimeline(props: Props) {
  const scrollRef = useRef<HTMLDivElement>(null);
  const contentListRef = useRef<HTMLDivElement>(null);
  const stickRef = useRef(true);
  const lastUserIntentAtRef = useRef(0);
  const scrollbarPointerRef = useRef(false);
  const pendingAnchorRef = useRef<{ button: HTMLButtonElement; beforeTop: number } | null>(null);
  const prependRef = useRef<{ scrollHeight: number; scrollTop: number; at: number } | null>(null);
  const [showJump, setShowJump] = useState(false);

  const segments = useMemo(() => buildTurnSegments(props.messages, props.running), [props.messages, props.running]);
  const isHome = props.isDraft && props.messages.length === 0;

  const syncJumpButton = useCallback((el: HTMLDivElement) => {
    const next = shouldShowJumpButton(distanceToBottom(el), stickRef.current);
    setShowJump((prev) => (prev === next ? prev : next));
  }, []);

  // 往前翻历史时内容是插在顶部的：按高度差补偿 scrollTop，用户视线里的那条消息不能跳走。
  const requestOlder = () => {
    const el = scrollRef.current;
    if (el) {
      prependRef.current = { scrollHeight: el.scrollHeight, scrollTop: el.scrollTop, at: Date.now() };
      // 读历史时不能被后续流式刷新拽回底部。
      stickRef.current = false;
    }
    props.onLoadOlder?.();
  };

  // 在 DOM 提交后、浏览器绘制前执行：优先恢复点击展开/收起的按钮锚点，再处理底部跟随。
  useLayoutEffect(() => {
    const pre = prependRef.current;
    if (pre && Date.now() - pre.at < 5000) {
      const el0 = scrollRef.current;
      if (el0) {
        const delta = el0.scrollHeight - pre.scrollHeight;
        if (delta > 0) {
          prependRef.current = null;
          el0.scrollTop = pre.scrollTop + delta;
          syncJumpButton(el0);
          return;
        }
      }
    } else if (pre) {
      prependRef.current = null;
    }
    const pending = pendingAnchorRef.current;
    const el = scrollRef.current;
    if (!el) return;
    if (pending) {
      pendingAnchorRef.current = null;
      const afterTop = pending.button.getBoundingClientRect().top;
      const nextTop = anchoredScrollTop(el.scrollTop, pending.beforeTop, afterTop, maxScrollTop(el));
      if (Math.abs(el.scrollTop - nextTop) > 0.5) el.scrollTop = nextTop;
      syncJumpButton(el);
      return;
    }
    if (shouldFollowContentUpdate(stickRef.current, isHome)) {
      const bottomTop = maxScrollTop(el);
      if (el.scrollTop !== bottomTop) el.scrollTop = bottomTop;
      syncJumpButton(el);
    }
  });

  useEffect(() => {
    const el = scrollRef.current;
    const list = contentListRef.current;
    if (!el || !list || typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(() => {
      if (shouldFollowContentUpdate(stickRef.current, isHome)) {
        el.scrollTop = maxScrollTop(el);
      }
    });
    observer.observe(list);
    return () => observer.disconnect();
  }, [isHome]);

  useEffect(() => {
    const onPointerUp = () => { scrollbarPointerRef.current = false; };
    window.addEventListener("pointerup", onPointerUp);
    return () => window.removeEventListener("pointerup", onPointerUp);
  }, []);

  useEffect(() => {
    stickRef.current = true;
    setShowJump(false);
    prependRef.current = null;
    const el = scrollRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [props.resetKey]);

  const preserveAnchor = useCallback<AnchorToggle>((button, toggle) => {
    if (button && scrollRef.current) {
      pendingAnchorRef.current = { button, beforeTop: button.getBoundingClientRect().top };
      // 手动展开/收起内容时释放自动吸附，后续流式刷新不能把用户从正在读的卡片拽走。
      stickRef.current = false;
    }
    toggle();
  }, []);

  const onScroll = () => {
    const el = scrollRef.current;
    if (!el) return;
    const userInitiated = scrollbarPointerRef.current
      || Date.now() - lastUserIntentAtRef.current < USER_SCROLL_INTENT_WINDOW_MS;
    if (userInitiated) {
      stickRef.current = shouldStickAfterUserScroll(distanceToBottom(el));
    }
    syncJumpButton(el);
  };

  const onWheel = (e: React.WheelEvent<HTMLDivElement>) => {
    lastUserIntentAtRef.current = Date.now();
    if (e.deltaY < 0) {
      stickRef.current = false;
      syncJumpButton(e.currentTarget);
    }
  };

  const onKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (["PageUp", "PageDown", "ArrowUp", "ArrowDown", "Home", "End"].includes(e.key)) {
      lastUserIntentAtRef.current = Date.now();
    }
  };

  const onPointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    const rect = e.currentTarget.getBoundingClientRect();
    if (e.clientX >= rect.right - 16) {
      scrollbarPointerRef.current = true;
      lastUserIntentAtRef.current = Date.now();
    }
  };

  const jumpToBottom = () => {
    stickRef.current = true;
    setShowJump(false);
    const el = scrollRef.current;
    if (el) el.scrollTo({ top: maxScrollTop(el), behavior: "smooth" });
  };

  let lastNonUserTurnIdx = -1;
  segments.forEach((s, i) => { if (s.kind !== "user") lastNonUserTurnIdx = i; });

  return (
    <AnchorToggleContext.Provider value={preserveAnchor}>
      <div className="mm-timeline-wrap">
        <div
          className={`mm-timeline${isHome ? " is-home" : ""}`}
          ref={scrollRef}
          onScroll={onScroll}
          onWheel={onWheel}
          onTouchStart={() => { lastUserIntentAtRef.current = Date.now(); }}
          onTouchMove={() => { lastUserIntentAtRef.current = Date.now(); }}
          onKeyDown={onKeyDown}
          onPointerDown={onPointerDown}
        >
          {isHome && (
            <div className="mm-hero webui-home-hero">
              <MinimaxHeroPixelWordmark />
              <div className="mm-hero-avatar webui-home-avatar">
                <div className="mm-hero-avatar-ring webui-hero-avatar">
                  <img src={octopusHome} alt="" aria-hidden="true" className="mm-hero-avatar-img" />
                </div>
              </div>
              <h1 className="mm-hero-title webui-home-tagline">
                <span className="mm-tagline-part">让灵感自由生长，</span>
                <wbr />
                <span className="mm-tagline-part">让创造触手可及</span>
              </h1>
            </div>
          )}

          {props.messages.length === 0 && !props.isDraft && (
            <div className="mm-hero is-subtle">
              <div className="mm-hero-title small">{props.sessionTitle || "当前任务"}</div>
              <div className="mm-hero-sub">暂无消息记录，在下方输入第一条指令。</div>
            </div>
          )}

          <div className="mm-msg-list" ref={contentListRef}>
            {props.hasMoreHistory && (
              <div className="mm-history-more">
                <button type="button" className="mm-link-btn" disabled={props.loadingOlder} onClick={requestOlder}>
                  {props.loadingOlder ? "正在加载更早的消息…" : "加载更早的消息"}
                </button>
              </div>
            )}
            {segments.map((seg, segIdx) => {
              if (seg.kind === "user") {
                return (
                  <UserBubble
                    key={seg.key}
                    msg={seg.msg}
                    onRewind={() => props.onRewindMessage(seg.msg)}
                    onFill={props.onFillComposer ? () => props.onFillComposer?.(seg.msg.text) : undefined}
                  />
                );
              }
              return (
                <AssistantTurnView
                  key={seg.key}
                  seg={seg}
                  onForkMessage={props.onForkMessage}
                  showLiveHint={seg.running && segIdx === lastNonUserTurnIdx}
                />
              );
            })}
          </div>
        </div>

        {showJump && (
          <button type="button" className="mm-jump-bottom" onClick={jumpToBottom} title="回到底部" aria-label="回到底部">
            <span style={{ display: "inline-flex", transform: "rotate(180deg)" }}><IconArrowUp size={15} /></span>
          </button>
        )}
      </div>
    </AnchorToggleContext.Provider>
  );
}

function AssistantTurnView({
  seg,
  onForkMessage,
  showLiveHint,
}: {
  seg: Extract<ReturnType<typeof buildTurnSegments>[number], { kind: "assistant" }>;
  onForkMessage: (m: MessageItem) => void;
  showLiveHint: boolean;
}) {
  const [expandState, setExpandState] = useState<{ seq: number; open: boolean }>({ seq: 0, open: false });
  const toggleWithAnchor = useContext(AnchorToggleContext);
  const anyActivityOpenHint = expandState.open;

  const toggleAll = () => {
    setExpandState((prev) => ({ seq: prev.seq + 1, open: !prev.open }));
  };

  const lastChunk = seg.chunks[seg.chunks.length - 1];
  const showTrailingLive = showLiveHint && (!lastChunk || lastChunk.kind !== "text" || !lastChunk.streaming);

  return (
    <div className="mm-turn">
      {seg.hasActivity && (
        <div className="mm-turn-head-wrap">
          <button type="button" className="mm-turn-head" onClick={(e) => toggleWithAnchor(e.currentTarget, toggleAll)} aria-expanded={anyActivityOpenHint}>
            <span>{seg.durationMs !== undefined ? `共执行 ${formatDurationText(seg.durationMs)}` : "执行过程"}</span>
            <span className={`mm-act-caret down${anyActivityOpenHint ? " open" : ""}`}><IconChevronRight size={13} /></span>
          </button>
          <div className="mm-turn-divider" />
        </div>
      )}

      <div className="mm-turn-body">
        {seg.chunks.map((ch) => {
          if (ch.kind === "notice") {
            const isErr = ch.tone === "error";
            return (
              <div key={ch.key} className="mm-notice-block">
                <div className={`mm-divider-note${isErr ? " is-error" : ""}`}><span>{ch.label}</span></div>
                {ch.detail && <div className={`mm-notice-detail${isErr ? " is-error" : ""}`}>{ch.detail}</div>}
              </div>
            );
          }
          if (ch.kind === "activity") {
            if (ch.entries.length === 1 && ch.entries[0].kind === "think") {
              return <ThinkEntryRow key={ch.key} text={ch.entries[0].text} thinkingMs={ch.entries[0].thinkingMs} />;
            }
            return (
              <ActivityGroup
                key={ch.key}
                label={ch.label}
                entries={ch.entries}
                expandSeq={expandState.seq}
                expandOpen={expandState.open}
              />
            );
          }
          return <AssistantTextBlock key={ch.key} msg={ch.msg} streaming={ch.streaming} onFork={() => onForkMessage(ch.msg)} />;
        })}
        {showTrailingLive && (
          <div className="mm-live-hint"><span className="mm-row-spinner" /> 正在处理…</div>
        )}
      </div>
    </div>
  );
}

function UserBubble({ msg, onRewind, onFill }: { msg: MessageItem; onRewind: () => void; onFill?: () => void }) {
  const [copied, setCopied] = useState(false);
  return (
    <div className="mm-msg mm-msg-user">
      {msg.attachments && msg.attachments.length > 0 && (
        <div className="mm-user-attachments">
          {msg.attachments.map((a, i) => (
            a.isImage && a.dataUrl ? (
              <img key={i} className="mm-user-att-img" src={a.dataUrl} alt={a.fileName} title={a.fileName} />
            ) : (
              <div key={i} className="mm-user-att-card" title={a.filePath || a.fileName}>
                <span className="mm-user-att-icon"><IconFile size={16} /></span>
                <span className="mm-user-att-text">
                  <span className="mm-user-att-name">{a.fileName}</span>
                  <span className="mm-user-att-sub">{a.mimeType}</span>
                </span>
              </div>
            )
          ))}
        </div>
      )}
      {msg.text && <div className="mm-user-bubble">{msg.text}</div>}
      {msg.undeliveredReason && (
        <div className="mm-undelivered-bar">
          <span>未送达模型（{msg.undeliveredReason}），这段提示词不会触发回复</span>
          {onFill && <button type="button" className="mm-link-btn" onClick={onFill}>放回输入框重发</button>}
        </div>
      )}
      <div className="mm-msg-foot user-foot">
        {msg.timestamp > 0 && <span className="mm-msg-time">{formatClockHHmm(msg.timestamp)}</span>}
        {msg.canRewind && (
          <button type="button" className="mm-icon-act" title="回退到这条消息发送前" onClick={onRewind}>
            <IconUndo size={14} />
          </button>
        )}
        {msg.text && <button
          type="button"
          className="mm-icon-act"
          title={copied ? "已复制" : "复制消息"}
          onClick={() => {
            void tryCopyClipboardText(msg.text).then((ok) => {
              if (ok) {
                setCopied(true);
                window.setTimeout(() => setCopied(false), 1500);
              }
            });
          }}
        >
          {copied ? <IconCheck size={14} /> : <IconCopy size={14} />}
        </button>}
      </div>
    </div>
  );
}
