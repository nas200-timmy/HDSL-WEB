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
import { fullAnswerText } from "./rescueCopy";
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

/** 整条回复末尾的总入口：复制整个回答（含工具调用与思考过程）用于跨模型复盘。 */
export function FullAnswerCopyActions({
  entries, labelOf,
}: {
  entries: TimelineEntry[];
  labelOf: (name: string) => string;
}) {
  const anchorRef = useRef<HTMLButtonElement | null>(null);
  const [open, setOpen] = useState(false);
  const { copy, preview, copiedKey, manualDialog } = useBubbleCopy();
  const hasAny = entries.length > 0;

  return (
    <>
      <div className="chat-msg-actions rw-full-actions">
        <button
          type="button"
          className="chat-msg-action"
          disabled={!hasAny}
          title="复制这一整条回答（含正文、工具调用结果与思考过程），方便发给其他模型复盘"
          onClick={() => copy(fullAnswerText(entries, labelOf, false), "full", "整条回答")}
        >
          <ContentCopyIcon size={13} /> {copiedKey === "full" ? "已复制整条" : "复制整条回复（含工具调用）"}
        </button>
        <button
          ref={anchorRef}
          type="button"
          className="chat-msg-action"
          disabled={!hasAny}
          title="更多整条回复选项（纯文本格式或预览字数）"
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
            copy(fullAnswerText(entries, labelOf, true), "full-plain", "纯文本整条回答");
          }}
        >
          复制整个回答 + 工具调用（纯文本）
        </PopupItem>
        <PopupSep />
        <PopupItem
          onClick={() => {
            setOpen(false);
            preview(fullAnswerText(entries, labelOf, false), "整条回复预览（含工具调用）");
          }}
        >
          预览整条内容 / 手动全选复制
        </PopupItem>
      </PopupMenu>
      {manualDialog}
    </>
  );
}
