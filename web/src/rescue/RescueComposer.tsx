/*
 * Rescue 输入区（Composer）—— 与 RescueWorkbench 会话树隔离的独立 memo 组件。
 *
 * 设计原因：输入草稿 `draft` 只保存在本组件内部，敲字只重渲染输入框本身；
 * 父组件（含全部消息时间线、Markdown、右侧面板）不会因为一次按键重跑。
 * 父组件需要读取/回填文本（发送、撤回回填）时通过 ref 的 imperative handle 同步访问。
 */
import {
  forwardRef, memo, useCallback, useEffect, useImperativeHandle, useMemo, useRef, useState,
} from "react";
import { ArrowForwardIcon } from "../components/icons";
import { CHAT_ATTACHMENT_ACCEPT, LONG_TEXT_ATTACH_CHARS } from "../pages/chat/attachmentLimits";
import { rescueApi } from "./rescueApi";
import { clearDraft, loadDraft, saveDraft } from "./draftStore";

export const COMPOSER_SLASH_COMMANDS = [
  { cmd: "/new", desc: "创建新会话", alias: "/clear" },
  { cmd: "/sessions", desc: "打开会话列表切换会话", alias: "/resume" },
  { cmd: "/title", desc: "查看或设置会话标题（/title 新标题）", alias: "/rename" },
  { cmd: "/plan", desc: "切换计划模式 开/关" },
  { cmd: "/compact", desc: "压缩会话历史" },
  { cmd: "/undo", desc: "选择要撤回的轮次，或 /undo N 撤最近 N 条" },
  { cmd: "/fork", desc: "分叉会话" },
  { cmd: "/export", desc: "导出会话为 Markdown" },
  { cmd: "/status", desc: "显示当前会话状态" },
  { cmd: "/help", desc: "查看全部命令" },
];

export interface ComposerHandle {
  getValue: () => string;
  /** 回填文本并持久化为当前会话草稿；光标移到末尾。 */
  setValue: (value: string) => void;
  clear: () => void;
  focus: () => void;
}

export interface ComposerProps {
  disabled: boolean;
  running: boolean;
  sending: boolean;
  stopping: boolean;
  sessionId?: string | null;
  hasAttachments: boolean;
  /** 附件 chips 等附加节点插在输入框上方。 */
  topSlot?: React.ReactNode;
  /** 底部工具栏左侧（附件、模式、思考档位、上下文环等），父组件传入。 */
  leftTools?: React.ReactNode;
  /** 底部工具栏右侧非发送部分（模型选择等）。 */
  modelTools?: React.ReactNode;
  onSubmit: (text: string, delivery: "queue" | "steer") => void;
  /** 执行斜杠命令；返回 "keep" 表示命令已把文本回填到输入框，父组件不要再清空。 */
  onRunCommand: (command: string) => string | void | Promise<string | void>;
  /** 空闲且输入框为空时双击 Esc / Ctrl+- 请求打开撤回（Kimi Code 习惯）。 */
  onRequestUndo?: (all: boolean) => void;
  onFilesSelected: (files: FileList) => void;
  onUploadLongText: (text: string) => void;
  onStop: () => void;
  placeholder: string;
}

function isImeComposing(e: { nativeEvent: KeyboardEvent }): boolean {
  const ne = e.nativeEvent as KeyboardEvent & { isComposing?: boolean; keyCode?: number };
  return ne.isComposing === true || ne.keyCode === 229;
}

export const RescueComposer = memo(forwardRef<ComposerHandle, ComposerProps>(function RescueComposer(props, ref) {
  const {
    disabled, running, sending, stopping, sessionId, hasAttachments,
    topSlot, leftTools, modelTools,
    onSubmit, onRunCommand, onRequestUndo, onFilesSelected, onUploadLongText, onStop, placeholder,
  } = props;

  const [draft, setDraft] = useState(() => loadDraft(sessionId));
  const draftRef = useRef(draft);
  const draftScopeRef = useRef(sessionId ?? null);
  const [slashIndex, setSlashIndex] = useState(0);
  const [slashClosed, setSlashClosed] = useState(false);
  const [mentionItems, setMentionItems] = useState<string[]>([]);
  const [mentionIndex, setMentionIndex] = useState(0);
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const composingRef = useRef(false);
  const lastEscAtRef = useRef(0);

  const updateDraft = useCallback((value: string) => {
    draftRef.current = value;
    setDraft(value);
    saveDraft(draftScopeRef.current, value);
  }, []);

  // 切换会话：先把当前草稿落到旧会话 key，再恢复新会话自己的草稿。
  useEffect(() => {
    const nextScope = sessionId ?? null;
    if (nextScope === draftScopeRef.current) return;
    saveDraft(draftScopeRef.current, draftRef.current);
    draftScopeRef.current = nextScope;
    const restored = loadDraft(nextScope);
    draftRef.current = restored;
    setDraft(restored);
    setSlashClosed(false);
    setMentionItems([]);
  }, [sessionId]);

  // 切后台标签 / 页面隐藏前兜底写一次最新草稿。
  useEffect(() => {
    const flush = () => saveDraft(draftScopeRef.current, draftRef.current);
    const onVis = () => { if (document.visibilityState === "hidden") flush(); };
    window.addEventListener("pagehide", flush);
    document.addEventListener("visibilitychange", onVis);
    return () => {
      window.removeEventListener("pagehide", flush);
      document.removeEventListener("visibilitychange", onVis);
    };
  }, []);

  useImperativeHandle(ref, () => ({
    getValue: () => textareaRef.current ? textareaRef.current.value : draftRef.current,
    setValue: (value: string) => {
      updateDraft(value);
      setSlashClosed(false);
      window.setTimeout(() => {
        const el = textareaRef.current;
        if (!el) return;
        el.focus();
        const pos = value.length;
        try { el.setSelectionRange(pos, pos); } catch { /* ignore */ }
      }, 0);
    },
    clear: () => {
      updateDraft("");
      clearDraft(draftScopeRef.current);
      setSlashClosed(false);
      setMentionItems([]);
    },
    focus: () => textareaRef.current?.focus(),
  }), [updateDraft]);

  const mentionMatch = useMemo(() => draft.match(/(?:^|\s)@([^\s@]*)$/), [draft]);
  const mentionQuery = mentionMatch ? mentionMatch[1] : null;

  useEffect(() => {
    if (mentionQuery === null || disabled) {
      setMentionItems([]);
      return;
    }
    let alive = true;
    const t = window.setTimeout(() => {
      void rescueApi.searchFiles(mentionQuery, sessionId ?? undefined)
        .then((res) => {
          if (alive) {
            setMentionItems(res.paths.slice(0, 30));
            setMentionIndex(0);
          }
        })
        .catch(() => { if (alive) setMentionItems([]); });
    }, 120);
    return () => { alive = false; window.clearTimeout(t); };
  }, [mentionQuery, sessionId, disabled]);

  const slashQuery = draft.startsWith("/") && !draft.includes(" ") && !slashClosed ? draft : null;
  const slashItems = useMemo(
    () => (slashQuery
      ? COMPOSER_SLASH_COMMANDS.filter((s) => s.cmd.startsWith(slashQuery) || (s.alias ?? "").startsWith(slashQuery))
      : []),
    [slashQuery],
  );

  useEffect(() => { setSlashIndex(0); }, [slashQuery]);

  const insertMention = useCallback((path: string) => {
    updateDraft(draftRef.current.replace(/@([^\s@]*)$/, `@${path} `));
    setMentionItems([]);
    textareaRef.current?.focus();
  }, [updateDraft]);

  const executeSlash = useCallback((cmd: string) => {
    setSlashClosed(false);
    setMentionItems([]);
    void Promise.resolve(onRunCommand(cmd)).then((res) => {
      // res === "keep" 表示命令已经把原文回填到输入框（如 /undo），保留它。
      if (res !== "keep") updateDraft("");
    }).catch(() => {});
  }, [onRunCommand, updateDraft]);

  const submit = useCallback((delivery: "queue" | "steer" = "queue") => {
    const text = (textareaRef.current ? textareaRef.current.value : draft).trim();
    if ((!text && !hasAttachments) || sending || disabled) return;
    onSubmit(text, delivery);
  }, [disabled, draft, hasAttachments, onSubmit, sending]);

  const canSend = !disabled && !sending && (draft.trim().length > 0 || hasAttachments);

  return (
    <div className="rescue-composer">
      {mentionItems.length > 0 && !slashQuery && (
        <div className="rw-slash-menu">
          <div className="rw-slash-title">引用文件</div>
          {mentionItems.map((path, i) => (
            <button
              type="button"
              key={path}
              className={i === mentionIndex ? "selected" : ""}
              onMouseEnter={() => setMentionIndex(i)}
              onClick={() => insertMention(path)}
            >
              <b>@</b>
              <span className="rw-slash-desc rw-mono">{path}</span>
              <span className="rw-slash-key">{i === mentionIndex ? "↵ 引用" : ""}</span>
            </button>
          ))}
          <div className="rw-slash-foot">↑↓ 切换 · Enter 引用 · Esc 关闭</div>
        </div>
      )}
      {slashQuery && slashItems.length > 0 && (
        <div className="rw-slash-menu">
          <div className="rw-slash-title">命令</div>
          {slashItems.map((item, i) => (
            <button
              type="button"
              key={item.cmd}
              className={i === slashIndex ? "selected" : ""}
              onMouseEnter={() => setSlashIndex(i)}
              onClick={() => executeSlash(item.cmd)}
            >
              <b>{item.cmd.replace(/^\//, "")}</b>
              <span className="rw-slash-alias">{item.alias ?? ""}</span>
              <span className="rw-slash-desc">{item.desc}</span>
              <span className="rw-slash-key">{i === slashIndex ? "↵ 执行" : ""}</span>
            </button>
          ))}
          <div className="rw-slash-foot">↑↓ 切换 · Enter 选择 · Esc 关闭</div>
        </div>
      )}
      {topSlot}
      <div className="rescue-composer-box">
        <textarea
          ref={textareaRef}
          className="studio-composer-input rescue-composer-input"
          rows={2}
          placeholder={placeholder}
          disabled={disabled}
          value={draft}
          onChange={(e) => {
            updateDraft(e.target.value);
            setSlashClosed(false);
          }}
          onCompositionStart={() => { composingRef.current = true; }}
          onCompositionEnd={() => { composingRef.current = false; }}
          onPaste={(e) => {
            const files = Array.from(e.clipboardData.files);
            if (files.length > 0) {
              e.preventDefault();
              onFilesSelected(e.clipboardData.files);
              return;
            }
            const pasted = e.clipboardData.getData("text/plain");
            if (pasted.length > LONG_TEXT_ATTACH_CHARS) {
              e.preventDefault();
              onUploadLongText(pasted);
            }
          }}
          onKeyDown={(e) => {
            // IME 组合期间（拼音候选未上屏）：一律不劫持方向键/Tab/Esc/Enter，交给输入法选词。
            if (composingRef.current || isImeComposing(e)) return;
            if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
              e.preventDefault();
              submit("steer");
              return;
            }
            if (mentionItems.length > 0 && !slashQuery) {
              if (e.key === "ArrowDown") { e.preventDefault(); setMentionIndex((i) => (i + 1) % mentionItems.length); return; }
              if (e.key === "ArrowUp") { e.preventDefault(); setMentionIndex((i) => (i - 1 + mentionItems.length) % mentionItems.length); return; }
              if (e.key === "Escape") { e.preventDefault(); setMentionItems([]); return; }
              if (e.key === "Enter" || e.key === "Tab") {
                e.preventDefault();
                insertMention(mentionItems[mentionIndex] ?? mentionItems[0]);
                return;
              }
            }
            if (slashItems.length > 0) {
              if (e.key === "ArrowDown") { e.preventDefault(); setSlashIndex((i) => (i + 1) % slashItems.length); return; }
              if (e.key === "ArrowUp") { e.preventDefault(); setSlashIndex((i) => (i - 1 + slashItems.length) % slashItems.length); return; }
              if (e.key === "Escape") { e.preventDefault(); setSlashClosed(true); return; }
              if (e.key === "Enter" || e.key === "Tab") {
                e.preventDefault();
                executeSlash((slashItems[slashIndex] ?? slashItems[0]).cmd);
                return;
              }
            }
            if (e.key === "Escape") {
              // 菜单打开时的 Esc 已在上方分支消费；这里处理空闲/无菜单时的双击 Esc 撤回。
              if (!draft.trim() && !running && onRequestUndo) {
                const now = Date.now();
                if (now - lastEscAtRef.current <= 500) {
                  lastEscAtRef.current = 0;
                  e.preventDefault();
                  onRequestUndo(true);
                } else {
                  lastEscAtRef.current = now;
                }
              }
              return;
            }
            if ((e.ctrlKey || e.metaKey) && (e.key === "-" || e.key === "_")) {
              if (!running && onRequestUndo) {
                e.preventDefault();
                onRequestUndo(false);
                return;
              }
            }
            if (e.key === "Enter" && !e.shiftKey) {
              e.preventDefault();
              submit("queue");
            }
          }}
        />
        <div className="studio-composer-row">
          <div className="rescue-bar-primary">
            <input
              id="rescue-composer-file-input"
              
              type="file"
              accept={CHAT_ATTACHMENT_ACCEPT}
              multiple
              hidden
              onChange={(e) => {
                if (e.target.files) onFilesSelected(e.target.files);
                e.target.value = "";
              }}
            />
            {leftTools}
          </div>
          <div className="rescue-bar-secondary">
            {modelTools}
            {running && (
              <button
                type="button"
                className="btn btn-text rescue-inject-btn"
                disabled={stopping || (!draft.trim() && !hasAttachments)}
                title="注入当前运行中的回合 (Ctrl+S)"
                onClick={() => submit("steer")}
              >
                注入
              </button>
            )}
            {running ? (
              <button
                type="button"
                className="btn btn-outline studio-stop rescue-stop-btn"
                disabled={stopping}
                aria-label={stopping ? "正在停止" : "停止当前回合"}
                title="停止当前回合 (Esc)"
                onClick={onStop}
              >
                <span className="studio-stop-mark" aria-hidden="true" />
                {stopping ? "停止中…" : "停止"}
              </button>
            ) : (
              <button
                type="button"
                className="btn btn-raised studio-send rescue-send-btn"
                disabled={!canSend}
                aria-label="发送"
                title="发送 (Enter)"
                onClick={() => submit("queue")}
              >
                <ArrowForwardIcon size={16} />
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}));
