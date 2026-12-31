import { useEffect, useRef, useState } from "react";
import { CheckIcon, CheckCircleIcon, ContentCopyIcon, DownloadIcon, ErrorIcon, LightbulbIcon, BoltIcon, ArrowForwardIcon } from "../components/icons";
import { Markdown } from "../pages/chat/Markdown";
import { tryCopyClipboardText } from "../utils";
import type { MessageItem, ToolCallItem } from "./types";
import {
  prettyJson,
  toolDisplayName,
  toolStatusLabel,
  toolSummary,
} from "./MinimaxUi";

interface Props {
  resetKey: string;
  messages: MessageItem[];
  running: boolean;
  sessionTitle: string;
  workspace: string;
  isDraft: boolean;
  draftWorkspace: string;
  defaultWorkspace: string;
  onDraftWorkspaceChange: (v: string) => void;
  onPickSuggestion: (text: string) => void;
  onForkMessage: (m: MessageItem) => void;
  onRewindMessage: (m: MessageItem) => void;
}

const SUGGESTIONS = [
  { title: "梳理项目结构", desc: "阅读代码库并总结模块职责", text: "请阅读当前工作区的代码结构，说明主要模块职责和入口文件。" },
  { title: "定位并修复问题", desc: "排查报错或异常行为", text: "请检查当前工作区是否有明显的报错或潜在缺陷，定位原因并给出修复方案。" },
  { title: "补充自动化测试", desc: "为核心逻辑编写测试", text: "请为核心逻辑补充单元测试，并运行相关测试验证通过。" },
  { title: "代码审查与优化", desc: "找出可改进的实现细节", text: "请审查当前工作区最近的代码改动，指出风险点并给出可执行的改进建议。" },
];

function ToolCard({ tool }: { tool: ToolCallItem }) {
  const [open, setOpen] = useState(tool.status !== 2);
  const summary = toolSummary(tool.args);
  const running = tool.status === 1 || tool.status === 4 || tool.status === 5;
  return (
    <div className={`mm-tool-card${running ? " running" : ""}${tool.status === 3 ? " failed" : ""}`}>
      <button type="button" className="mm-tool-head" onClick={() => setOpen((v) => !v)}>
        <span className={`mm-tool-status-icon s${tool.status}`}>
          {tool.status === 2 ? <CheckCircleIcon size={16} /> : tool.status === 3 ? <ErrorIcon size={16} /> : <span className={running ? "mm-spinner" : "mm-dot-static"} />}
        </span>
        <span className="mm-tool-name">{toolDisplayName(tool.name)}</span>
        <span className="mm-tool-summary">{summary || tool.name}</span>
        <span className="mm-tool-status-text">
          {toolStatusLabel(tool.status)}
          {tool.durationMs ? ` · ${(tool.durationMs / 1000).toFixed(1)}s` : ""}
        </span>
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
          {!tool.args && !tool.result && <div className="mm-empty-small">参数生成中…</div>}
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
  const [thinkOpen, setThinkOpen] = useState(streaming && !msg.text);
  const [copied, setCopied] = useState(false);
  useEffect(() => {
    if (streaming && !msg.text) setThinkOpen(true);
  }, [streaming, msg.text]);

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

  return (
    <div className="mm-msg mm-msg-assistant">
      <div className="mm-assistant-avatar"><BoltIcon size={15} /></div>
      <div className="mm-assistant-col">
        {msg.thinking && (
          <div className="mm-think-block">
            <button type="button" className="mm-think-toggle" onClick={() => setThinkOpen((v) => !v)}>
              <LightbulbIcon size={15} />
              <span>思考过程 · {msg.thinkingMs ? `${(msg.thinkingMs / 1000).toFixed(1)} 秒 · ` : ""}{msg.thinking.length} 字</span>
              <span className={`mm-caret${thinkOpen ? " open" : ""}`}>›</span>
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
              <ToolCard key={t.id || `${i}-${t.name}`} tool={t} />
            ))}
          </div>
        )}
        {msg.deliverables.length > 0 && (
          <div className="mm-deliver-row">
            {msg.deliverables.map((name, i) => (
              <span key={i} className="mm-deliver-chip" title={name}>
                <DownloadIcon size={13} /> {name}
              </span>
            ))}
          </div>
        )}
        {streaming && !msg.text && msg.toolCalls.length === 0 && (
          <div className="mm-live-hint"><span className="mm-spinner" /> 正在思考与生成…</div>
        )}
        {!streaming && (msg.text || msg.toolCalls.length > 0) && (
          <div className="mm-msg-foot">
            <button type="button" className="mm-foot-btn" onClick={() => void doCopy()}>
              {copied ? <CheckIcon size={14} /> : <ContentCopyIcon size={14} />}
              <span>{copied ? "已复制" : "复制"}</span>
            </button>
            {msg.canFork && <button type="button" className="mm-foot-btn" onClick={onFork}>分叉</button>}
            {msg.usage?.inputTokens !== undefined && (
              <span className="mm-usage-text">
                输入 {formatTokens(msg.usage.inputTokens)} · 输出 {formatTokens(msg.usage.outputTokens ?? 0)}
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
    // contentSignal 聚合了长度变化，避免每个 token 触发额外 effect。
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
      <div className="mm-timeline" ref={scrollRef} onScroll={onScroll}>
        {props.isDraft && (
          <div className="mm-draft-workspace-card">
            <div className="mm-dw-label">工作目录</div>
            <input
              className="input mm-dw-input"
              type="text"
              value={props.draftWorkspace}
              placeholder={props.defaultWorkspace || "输入工作区绝对路径"}
              onChange={(e) => props.onDraftWorkspaceChange(e.target.value)}
            />
            <div className="mm-dw-hint">首次发送消息时会在此目录创建新会话。{props.defaultWorkspace ? `默认 ${props.defaultWorkspace}` : ""}</div>
          </div>
        )}

        {props.messages.length === 0 && (
          <div className="mm-hero">
            <div className="mm-hero-icon"><BoltIcon size={30} /></div>
            <div className="mm-hero-title">MiniMax Code</div>
            <div className="mm-hero-sub">
              {props.isDraft
                ? "描述你想完成的任务，支持多步骤执行、权限确认、中途插话与结构化提问。"
                : `${props.sessionTitle || "当前会话"} 暂无消息记录`}
            </div>
            {props.isDraft && (
              <div className="mm-suggest-grid">
                {SUGGESTIONS.map((s) => (
                  <button key={s.title} type="button" className="mm-suggest-card" onClick={() => props.onPickSuggestion(s.text)}>
                    <div className="mm-suggest-title">{s.title}</div>
                    <div className="mm-suggest-desc">{s.desc}</div>
                  </button>
                ))}
              </div>
            )}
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
              <div className="mm-assistant-avatar"><BoltIcon size={15} /></div>
              <div className="mm-assistant-col">
                <div className="mm-live-hint"><span className="mm-spinner" /> 正在处理…</div>
              </div>
            </div>
          )}
        </div>
      </div>

      {showJump && (
        <button type="button" className="mm-jump-bottom" onClick={jumpToBottom}>
          <ArrowForwardIcon size={14} />
          <span>回到底部</span>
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
        {msg.canRewind && (
          <button type="button" className="mm-foot-btn" title="回到这条消息发送前的位置" onClick={onRewind}>
            回退
          </button>
        )}
        <button
          type="button"
          className="mm-foot-btn"
          onClick={() => {
            void tryCopyClipboardText(msg.text).then((ok) => {
              if (ok) {
                setCopied(true);
                window.setTimeout(() => setCopied(false), 1500);
              }
            });
          }}
        >
          {copied ? <CheckIcon size={13} /> : <ContentCopyIcon size={13} />}
          <span>{copied ? "已复制" : "复制"}</span>
        </button>
      </div>
    </div>
  );
}
