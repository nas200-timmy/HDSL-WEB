// 应急 Agent 气泡复制：
//   - BubbleCopyActions：每个正文气泡下面各自的「复制」按钮（只复制当前这一个气泡）；
//   - FullAnswerCopyActions：整条时间线末尾的「复制整条回复（含工具调用）」入口；
//   - 两者共用 useBubbleCopy()：Clipboard API → execCommand → 手动复制弹窗三级降级，带 toast 反馈。

import { useEffect, useRef, useState } from "react";
import { ContentCopyIcon } from "../components/icons";
import { Dialog } from "../components/Dialog";
import { PopupItem, PopupMenu, PopupSep } from "../components/PopupMenu";
import { toast } from "../store";
import { markdownToPlainText } from "../studio/copyText";
import type { TimelineEntry } from "../studio/AssistantTimeline";
import { bubbleTextEntries, fullAnswerText } from "./rescueCopy";
import { tryCopyClipboardText } from "./clipboard";

function useBubbleCopy() {
  const [manual, setManual] = useState<{ title: string; text: string } | null>(null);
  const timerRef = useRef<number | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);

  useEffect(() => () => {
    if (timerRef.current !== null) window.clearTimeout(timerRef.current);
  }, []);

  const flash = (key: string) => {
    setCopiedKey(key);
    if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    timerRef.current = window.setTimeout(() => setCopiedKey((cur) => (cur === key ? null : cur)), 1500);
  };

  const copy = (text: string, key = "default", label = "正文") => {
    if (!text || !text.trim()) {
      toast("info", "当前气泡还没有可复制的正文");
      return;
    }
    void tryCopyClipboardText(text).then((ok) => {
      if (ok) {
        flash(key);
        toast("success", `已复制${label}（${text.length} 字）`);
      } else {
        setManual({ title: "手动复制文本", text });
        toast("info", "浏览器拒绝了剪贴板访问，请在弹窗里手动全选复制");
      }
    });
  };

  const preview = (text: string, title: string) => {
    setManual({ title, text });
  };

  const manualDialog = (
    <Dialog
      open={manual !== null}
      title={manual?.title ?? "手动复制文本"}
      onClose={() => setManual(null)}
      wide
      footer={
        <>
          <button
            type="button"
            className="btn"
            onClick={() => {
              const el = document.getElementById("rw-manual-copy-area") as HTMLTextAreaElement | null;
              if (el) {
                el.focus();
                el.select();
              }
            }}
          >
            全选文本
          </button>
          <button type="button" className="btn primary" onClick={() => setManual(null)}>
            关闭
          </button>
        </>
      }
    >
      <p className="rw-copy-manual-tip">
        共 {manual?.text.length ?? 0} 字。若需手动复制：点下方「全选文本」（或在文本框里长按全选），再按 Ctrl/Cmd+C 或系统复制。
      </p>
      <textarea
        id="rw-manual-copy-area"
        className="rw-copy-manual-textarea"
        readOnly
        rows={14}
        value={manual?.text ?? ""}
        onFocus={(e) => e.currentTarget.select()}
      />
    </Dialog>
  );

  return { copy, preview, copiedKey, manualDialog };
}

/** 单个正文气泡下方的复制操作：默认一键复制该气泡 Markdown，菜单里可选纯文本。 */
export function BubbleCopyActions({ text }: { text: string }) {
  const anchorRef = useRef<HTMLButtonElement | null>(null);
  const [open, setOpen] = useState(false);
  const { copy, copiedKey, manualDialog } = useBubbleCopy();
  const label = copiedKey === "bubble" ? "已复制" : copiedKey === "plain" ? "已复制纯文本" : "复制";

  return (
    <>
      <div className="chat-msg-actions rw-bubble-actions">
        <button
          type="button"
          className="chat-msg-action"
          title="复制当前这个气泡的内容（Markdown 原文，不含思考与工具调用）"
          onClick={() => copy(text, "bubble", "当前气泡")}
        >
          <ContentCopyIcon size={13} /> {label}
        </button>
        <button
          ref={anchorRef}
          type="button"
          className="chat-msg-action"
          title="更多复制格式"
          aria-expanded={open}
          onClick={() => setOpen((v) => !v)}
        >
          ▾
        </button>
      </div>
      <PopupMenu open={open} anchor={anchorRef.current} onClose={() => setOpen(false)}>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(text, "bubble", "Markdown 原文");
          }}
        >
          复制 Markdown（当前气泡原文）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(markdownToPlainText(text), "plain", "纯文本");
          }}
        >
          复制原文本（当前气泡纯文本，去排版符号）
        </PopupItem>
      </PopupMenu>
      {manualDialog}
    </>
  );
}

/** 整条回复末尾的总操作条：复制各格式、从这条后分叉新会话、撤回本轮提示词改完重跑。 */
export function FullAnswerCopyActions({
  entries, labelOf, canFork, canUndoTurn, busy, onFork, onUndoTurn, onUndoLast,
}: {
  entries: TimelineEntry[];
  labelOf: (name: string) => string;
  /** 是否支持「从这条回答后分叉」（历史定位已知的会话里可用）。 */
  canFork?: boolean;
  /** 是否支持「撤回这一轮提问并放回输入框」（非运行中且定位到真实用户提问时可用）。 */
  canUndoTurn?: boolean;
  busy?: boolean;
  onFork?: () => void;
  onUndoTurn?: () => void;
  /** 菜单底部的「撤回最后一条提问」，当本轮不是最后一轮时兜底。 */
  onUndoLast?: () => void;
}) {
  const anchorRef = useRef<HTMLButtonElement | null>(null);
  const [open, setOpen] = useState(false);
  const { copy, preview, copiedKey, manualDialog } = useBubbleCopy();
  const hasAny = entries.length > 0;
  const bubbleMd = () => bubbleTextEntries(entries);

  return (
    <>
      <div className="chat-msg-actions rw-full-actions">
        <button
          type="button"
          className="chat-msg-action"
          disabled={!hasAny}
          title="复制本条回答里全部正文气泡的 Markdown（不含思考与工具调用）"
          onClick={() => copy(bubbleMd(), "bubble-all", "正文")}
        >
          <ContentCopyIcon size={13} /> {copiedKey === "bubble-all" ? "已复制" : "复制正文"}
        </button>
        <button
          ref={anchorRef}
          type="button"
          className="chat-msg-action"
          disabled={!hasAny}
          title="更多操作：复制格式、从这条后分叉、撤回本轮提示词"
          aria-expanded={open}
          onClick={() => setOpen((v) => !v)}
        >
          {busy ? "处理中…" : "更多 ▾"}
        </button>
      </div>
      <PopupMenu open={open} anchor={anchorRef.current} onClose={() => setOpen(false)}>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(bubbleMd(), "bubble-all", "正文 Markdown");
          }}
        >
          复制正文带 Markdown（所有正文气泡）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(markdownToPlainText(bubbleMd()), "bubble-plain", "正文原文本");
          }}
        >
          复制正文原文本（纯文本，去排版符号）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(fullAnswerText(entries, labelOf, false), "full", "整个回答（含思考与工具）");
          }}
        >
          复制整个回答（带思考和工具调用）
        </PopupItem>
        <PopupItem
          onClick={() => {
            setOpen(false);
            preview(fullAnswerText(entries, labelOf, false), "整条回答预览");
          }}
        >
          预览整条内容 / 手动全选复制
        </PopupItem>
        {(canFork || canUndoTurn || onUndoLast) && <PopupSep />}
        {canFork && (
          <PopupItem
            onClick={() => {
              setOpen(false);
              onFork?.();
            }}
          >
            从这条回答后分叉建立新会话
          </PopupItem>
        )}
        {canUndoTurn && (
          <PopupItem
            onClick={() => {
              setOpen(false);
              onUndoTurn?.();
            }}
          >
            撤回这一轮提问并放回输入框（改提示词重跑）
          </PopupItem>
        )}
        {!canUndoTurn && onUndoLast && (
          <PopupItem
            onClick={() => {
              setOpen(false);
              onUndoLast();
            }}
          >
            撤回最后一条提问并放回输入框
          </PopupItem>
        )}
      </PopupMenu>
      {manualDialog}
    </>
  );
}
