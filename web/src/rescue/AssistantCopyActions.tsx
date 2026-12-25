// 应急 Agent 回答气泡底部的复制操作：快捷复制正文 + 弹出菜单选择复制范围与格式。

import { useRef, useState } from "react";
import { ContentCopyIcon } from "../components/icons";
import { PopupItem, PopupMenu, PopupSep } from "../components/PopupMenu";
import { copyText, markdownToPlainText } from "../studio/copyText";
import type { TimelineEntry } from "../studio/AssistantTimeline";
import { bubbleTextEntries, fullAnswerText } from "./rescueCopy";

export function AssistantCopyActions({
  entries, labelOf, live,
}: {
  entries: TimelineEntry[];
  labelOf: (name: string) => string;
  live?: boolean;
}) {
  const anchorRef = useRef<HTMLButtonElement | null>(null);
  const [open, setOpen] = useState(false);
  const [copied, setCopied] = useState<string | null>(null);

  const runCopy = (kind: string, makeText: () => string) => {
    setOpen(false);
    void copyText(makeText()).then(() => {
      setCopied(kind);
      window.setTimeout(() => setCopied((cur) => (cur === kind ? null : cur)), 1200);
    }).catch(() => {
      // 剪贴板不可用时静默失败（非安全上下文浏览器限制）。
    });
  };

  const bubbleMarkdown = () => bubbleTextEntries(entries);
  const bubblePlain = () => markdownToPlainText(bubbleTextEntries(entries));

  return (
    <div className="chat-msg-actions rw-assistant-actions">
      <button
        type="button"
        className="chat-msg-action"
        title="复制这条气泡的正文（不含思考与工具调用，保留 Markdown）"
        onClick={() => runCopy("bubble", bubbleMarkdown)}
      >
        <ContentCopyIcon size={13} /> {copied === "bubble" ? "已复制" : "复制正文"}
      </button>
      <button
        ref={anchorRef}
        type="button"
        className="chat-msg-action"
        title="选择复制格式与范围（纯文本 / Markdown / 含工具调用）"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
      >
        更多复制▾
      </button>
      <PopupMenu open={open} anchor={anchorRef.current} onClose={() => setOpen(false)}>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => runCopy("bubble-plain", bubblePlain)}
        >
          复制原文本（仅气泡正文）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => runCopy("bubble-md", bubbleMarkdown)}
        >
          复制 Markdown（仅气泡正文）
        </PopupItem>
        <PopupSep />
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => runCopy("full-md", () => fullAnswerText(entries, labelOf, false))}
        >
          复制整个回答 + 工具调用（Markdown）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => runCopy("full-plain", () => fullAnswerText(entries, labelOf, true))}
        >
          复制整个回答 + 工具调用（纯文本）
        </PopupItem>
      </PopupMenu>
      {live && <span className="rw-copy-hint">生成中也可复制已完成部分</span>}
    </div>
  );
}
