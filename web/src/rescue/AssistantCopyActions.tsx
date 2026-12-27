// 应急 Agent 回复末尾的轻量操作条（不再在每个正文段落下面挂复制按钮）：
//   - 主按钮一键复制最终结论（没有结论时退回全部正文）；
//   - 菜单提供 Markdown / 纯文本 / 全部正文 / 含工具完整记录与手动复制预览，以及分叉、撤回。
// 剪贴板降级统一走 useBubbleCopy()：Clipboard API → execCommand → 手动复制弹窗，带 toast 反馈。

import { useEffect, useRef, useState } from "react";
import { ContentCopyIcon } from "../components/icons";
import { Dialog } from "../components/Dialog";
import { PopupItem, PopupMenu, PopupSep } from "../components/PopupMenu";
import { toast } from "../store";
import { markdownToPlainText } from "../studio/copyText";
import type { TimelineEntry } from "../studio/AssistantTimeline";
import { bubbleTextEntries, finalAnswerText, fullAnswerText, primaryAnswerText } from "./rescueCopy";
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
      toast("info", "这条回答还没有可复制的正文内容");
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
    if (!text || !text.trim()) {
      toast("info", "这条回答还没有可预览的内容");
      return;
    }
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

/** 整条回复末尾的轻量操作条：复制结论/正文/完整记录、从这条后分叉、撤回本轮提示词。 */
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
  const primaryMd = primaryAnswerText(entries);
  const allMd = bubbleTextEntries(entries);
  const lastText = finalAnswerText(entries);

  return (
    <>
      <div className="chat-msg-actions rw-full-actions">
        <button
          type="button"
          className="chat-msg-action"
          disabled={!primaryMd}
          title={lastText
            ? "复制最终结论（Markdown 原文，不含中间过程说明与工具调用）"
            : "复制正文内容（Markdown 原文）"}
          onClick={() => copy(primaryMd, "primary", lastText ? "最终结论" : "正文")}
        >
          <ContentCopyIcon size={13} /> {copiedKey === "primary" ? "已复制" : "复制"}
        </button>
        <button
          ref={anchorRef}
          type="button"
          className="chat-msg-action"
          disabled={!hasAny}
          title="更多复制格式与操作"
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
            copy(primaryMd, "final", "最终结论 Markdown");
          }}
        >
          复制最终结论（Markdown）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(allMd, "all-md", "全部正文 Markdown");
          }}
        >
          复制全部正文（含过程说明，Markdown）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(markdownToPlainText(primaryMd), "primary-plain", "纯文本结论");
          }}
        >
          复制最终结论（纯文本，去排版符号）
        </PopupItem>
        <PopupItem
          icon={<ContentCopyIcon size={14} />}
          onClick={() => {
            setOpen(false);
            copy(fullAnswerText(entries, labelOf, false), "full", "完整记录");
          }}
        >
          复制完整记录（含思考与工具调用）
        </PopupItem>
        <PopupItem
          onClick={() => {
            setOpen(false);
            copy(fullAnswerText(entries, labelOf, true), "full-plain", "完整纯文本记录");
          }}
        >
          复制完整记录（纯文本）
        </PopupItem>
        <PopupItem
          onClick={() => {
            setOpen(false);
            preview(fullAnswerText(entries, labelOf, false), "完整记录预览");
          }}
        >
          预览文本 / 手动复制…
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
