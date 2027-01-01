import { useEffect, useRef, useState } from "react";
import type { MessageItem, ToolCallItem } from "./types";
import { Markdown } from "../pages/chat/Markdown";
import { tryCopyClipboardText } from "../utils";
import { formatSidebarTime } from "./sidebarModel";
import { prettyJson, toolDisplayName, toolStatusLabel, toolSummary } from "./MinimaxUi";
import {
  IconArrowUp,
  IconCheck,
  IconChevronRight,
  IconCopy,
  IconDownload,
  IconEdit,
  IconFile,
  IconFork,
  IconGlobe,
  IconSearch,
  IconSparkle,
  IconTerminal,
  IconUndo,
  IconWrench,
  MmLogoIcon,
} from "./MinimaxIcons";

interface Props {
  resetKey: string;
  messages: MessageItem[];
  running: boolean;
  sessionTitle: string;
  workspace: string;
  isDraft: boolean;
  onPickSuggestion: (text: string) => void;
  onForkMessage: (m: MessageItem) => void;
  onRewindMessage: (m: MessageItem) => void;
}

const SUGGESTIONS = [
  { title: "梳理项目结构", icon: "folder", text: "请阅读当前工作区的代码结构，说明主要模块职责和入口文件。" },
  { title: "排查并修复问题", icon: "wrench", text: "请检查当前工作区是否有明显的报错或潜在缺陷，定位原因并给出修复方案。" },
  { title: "补充单元测试", icon: "file", text: "请为核心逻辑补充单元测试，并运行相关测试验证通过。" },
  { title: "审查近期改动", icon: "sparkle", text: "请审查当前工作区最近的代码改动，指出风险点并给出可执行的改进建议。" },
];

function ToolTypeIcon({ name }: { name: string }) {
  const k = name.toLowerCase();
  if (/(bash|shell|terminal|exec|command)/.test(k)) return <IconTerminal size={14} />;
  if (/(write|edit|patch|notebook)/.test(k)) return <IconEdit size={14} />;
  if (/(read|file|glob|list)/.test(k)) return <IconFile size={14} />;
  if (/(grep|search|find)/.test(k)) return <IconSearch size={14} />;
  if (/(web|fetch|http|url|browser)/.test(k)) return <IconGlobe size={14} />;
  return <IconWrench size={14} />;
}

function ToolRow({ tool }: { tool: ToolCallItem }) {
  const [open, setOpen] = useState(false);
  const summary = toolSummary(tool.args);
  const running = tool.status === 1 || tool.status === 4 || tool.status === 5;
  const failed = tool.status === 3;
  return (
    <div className={`mm-tool-card${running ? " running" : ""}${failed ? " failed" : ""}${open ? " open" : ""}`}>
      <button type="button" className="mm-tool-head" onClick={() => setOpen((v) => !v)} aria-expanded={open}>
        <span className={`mm-tool-type-icon${failed ? " err" : ""}`}><ToolTypeIcon name={tool.name} /></span>
        <span className="mm-tool-line-text">
          <span className="mm-tool-name">{toolDisplayName(tool.name)}</span>
          {summary && <span className="mm-tool-summary">{summary}</span>}
        </span>
        {running && <span className="mm-row-spinner sm" />}
        {failed && <span className="mm-tool-fail-tag">{toolStatusLabel(tool.status)}</span>}
        {!running && !failed && tool.durationMs ? (
          <span className="mm-tool-dur">{tool.durationMs >= 1000 ? `${(tool.durationMs / 1000).toFixed(1)}s` : `${tool.durationMs}ms`}</span>
        ) : null}
        <span className={`mm-act-caret${open ? " open" : ""}`}><IconChevronRight size={12} /></span>
      </button>
      {open && (
        <div className="mm-tool-body">
          {tool.args && (
            <div className="mm-tool-section">
              <div className="mm-tool-section-label">参数</div>
              <pre>{prettyJson(tool.args, 16000)}</pre>
            </div>
          )}
          {tool.result && (
            <div className="mm-tool-section">
              <div className="mm-tool-section-label">结果</div>
              <pre>{prettyJson(tool.result, 20000)}</pre>
            </div>
          )}
          {!tool.args && !tool.result && <div className="mm-empty-small">{toolStatusLabel(tool.status)}…</div>}
        </div>
      )}
    </div>
  );
}

function AssistantBubble({
  msg,
  streaming,
  onFork,
}: {
  msg: MessageItem;
  streaming: boolean;
  onFork: () => void;
}) {
  const [thinkOpen, setThinkOpen] = useState(false);
  const [copied, setCopied] = useState(false);

  if (msg.kind && (msg.kind.startsWith("compaction") || msg.kind.startsWith("review"))) {
    const label = msg.kind === "compaction_start" ? "正在压缩上下文…"
      : msg.kind === "compaction" ? "上下文已压缩"
        : msg.kind === "compaction_failed" ? "上下文压缩未完成"
          : "代码审查";
    return <div className="mm-divider-note"><span>{label}</span></div>;
  }

  const doCopy = async () => {
    const ok = await tryCopyClipboardText(msg.text);
    if (ok) {
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1600);
    }
  };

  const thinkingLabel = streaming && !msg.text
    ? `思考中${msg.thinking ? ` · ${msg.thinking.length} 字` : "…"}`
    : msg.thinkingMs
      ? `思考过程 · ${(msg.thinkingMs / 1000).toFixed(1)}s`
      : "思考过程";

  return (
    <div className="mm-msg mm-msg-assistant">
      <div className="mm-assistant-col">
        {msg.thinking && (
          <div className="mm-think-block">
            <button type="button" className="mm-think-toggle" onClick={() => setThinkOpen((v) => !v)} aria-expanded={thinkOpen}>
              <span className="mm-think-icon"><IconSparkle size={14} /></span>
              <span className="mm-think-label">{thinkingLabel}</span>
              <span className={`mm-act-caret${thinkOpen ? " open" : ""}`}><IconChevronRight size={12} /></span>
            </button>
            {thinkOpen && <div className="mm-think-body">{msg.thinking}</div>}
          </div>
        )}
        {msg.text && (
          <div className="mm-assistant-text">
            <Markdown content={msg.text} streaming={streaming} breaks />
          </div>
        )}
        {msg.toolCalls.length > 0 && (
          <div className="mm-tools-wrap">
            {msg.toolCalls.map((t, i) => (
              <ToolRow key={t.id || `${i}-${t.name}`} tool={t} />
            ))}
          </div>
        )}
        {msg.deliverables.length > 0 && (
          <div className="mm-deliver-row">
            {msg.deliverables.map((name, i) => (
              <span key={i} className="mm-deliver-chip" title={name}>
                <IconDownload size={13} /> {name}
              </span>
            ))}
          </div>
        )}
        {streaming && !msg.text && msg.toolCalls.length === 0 && !msg.thinking && (
          <div className="mm-live-hint"><span className="mm-row-spinner" /> 正在思考与生成…</div>
        )}
        {!streaming && msg.text && (
          <div className="mm-msg-foot">
            <button type="button" className="mm-icon-act" title={copied ? "已复制" : "复制回复"} onClick={() => void doCopy()}>
              {copied ? <IconCheck size={14} /> : <IconCopy size={14} />}
            </button>
            {msg.canFork && (
              <button type="button" className="mm-icon-act" title="从此处分叉会话" onClick={onFork}>
                <IconFork size={14} />
              </button>
            )}
            {msg.usage?.inputTokens !== undefined && (
              <span className="mm-usage-text" title={`输入 ${msg.usage.inputTokens} · 输出 ${msg.usage.outputTokens ?? 0} tokens`}>
                {formatTokens(msg.usage.inputTokens)} 入 · {formatTokens(msg.usage.outputTokens ?? 0)} 出
              </span>
            )}
          </div>
        )}
      </div>
    </div>
  );
}

function formatTokens(n: number): string {
  if (n >= 1000) return (n / 1000).toFixed(1) + "K";
  return String(n);
}

export function MinimaxTimeline(props: Props) {
  const scrollRef = useRef<HTMLDivElement>(null);
  const stickRef = useRef(true);
  const [showJump, setShowJump] = useState(false);

  const lastMsg = props.messages[props.messages.length - 1];
  const contentSignal = props.messages.length
    ? `${props.messages.length}:${lastMsg?.id}:${lastMsg?.text.length ?? 0}:${lastMsg?.thinking.length ?? 0}:${lastMsg?.toolCalls.length ?? 0}:${props.running}`
    : `empty:${props.running}`;

  useEffect(() => {
    stickRef.current = true;
    setShowJump(false);
    const el = scrollRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [props.resetKey]);

  useEffect(() => {
    const el = scrollRef.current;
    if (el && stickRef.current) {
      el.scrollTop = el.scrollHeight;
    }
  }, [contentSignal]);

  const onScroll = () => {
    const el = scrollRef.current;
    if (!el) return;
    const dist = el.scrollHeight - el.scrollTop - el.clientHeight;
    stickRef.current = dist < 140;
    setShowJump(dist > 220);
  };

  const jumpToBottom = () => {
    stickRef.current = true;
    setShowJump(false);
    const el = scrollRef.current;
    if (el) el.scrollTo({ top: el.scrollHeight, behavior: "smooth" });
  };

  let lastAssistantIdx = -1;
  props.messages.forEach((m, i) => {
    if (m.role !== "user") lastAssistantIdx = i;
  });

  return (
    <div className="mm-timeline-wrap">
      <div className={`mm-timeline${props.isDraft && props.messages.length === 0 ? " is-home" : ""}`} ref={scrollRef} onScroll={onScroll}>
        {props.messages.length === 0 && props.isDraft && (
          <div className="mm-hero">
            <div className="mm-hero-mark"><MmLogoIcon size={28} /></div>
            <h1 className="mm-hero-title">有什么可以帮你的吗？</h1>
            <div className="mm-hero-sub">一款与你共同成长的智能体</div>
            <div className="mm-suggest-pills">
              {SUGGESTIONS.map((s) => (
                <button key={s.title} type="button" className="mm-suggest-pill" onClick={() => props.onPickSuggestion(s.text)}>
                  {s.icon === "folder" && <IconTerminal size={13} />}
                  {s.icon === "wrench" && <IconWrench size={13} />}
                  {s.icon === "file" && <IconFile size={13} />}
                  {s.icon === "sparkle" && <IconSparkle size={13} />}
                  <span>{s.title}</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {props.messages.length === 0 && !props.isDraft && (
          <div className="mm-hero is-subtle">
            <div className="mm-hero-title small">{props.sessionTitle || "当前任务"}</div>
            <div className="mm-hero-sub">暂无消息记录，在下方输入第一条指令。</div>
          </div>
        )}

        <div className="mm-msg-list">
          {props.messages.map((m, idx) => {
            if (m.role === "user") {
              return <UserBubble key={m.id || idx} msg={m} onRewind={() => props.onRewindMessage(m)} />;
            }
            return (
              <AssistantBubble
                key={m.id || idx}
                msg={m}
                streaming={props.running && idx === lastAssistantIdx}
                onFork={() => props.onForkMessage(m)}
              />
            );
          })}
          {props.running && (props.messages.length === 0 || props.messages[props.messages.length - 1].role === "user") && (
            <div className="mm-msg mm-msg-assistant">
              <div className="mm-assistant-col">
                <div className="mm-live-hint"><span className="mm-row-spinner" /> 正在处理…</div>
              </div>
            </div>
          )}
        </div>
      </div>

      {showJump && (
        <button type="button" className="mm-jump-bottom" onClick={jumpToBottom} title="回到底部" aria-label="回到底部">
          <span style={{ display: "inline-flex", transform: "rotate(180deg)" }}><IconArrowUp size={15} /></span>
        </button>
      )}
    </div>
  );
}

function UserBubble({ msg, onRewind }: { msg: MessageItem; onRewind: () => void }) {
  const [copied, setCopied] = useState(false);
  return (
    <div className="mm-msg mm-msg-user">
      <div className="mm-user-bubble">{msg.text}</div>
      <div className="mm-msg-foot user-foot">
        <span className="mm-msg-time">{formatSidebarTime(msg.timestamp || 0)}</span>
        {msg.canRewind && (
          <button type="button" className="mm-icon-act" title="回退到这条消息发送前" onClick={onRewind}>
            <IconUndo size={14} />
          </button>
        )}
        <button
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
        </button>
      </div>
    </div>
  );
}
