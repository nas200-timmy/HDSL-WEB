import { useEffect, useMemo, useRef, useState } from "react";
import { toast } from "../store";
import type { ContextSnapshot, ModelInfo, PanelAccountOption } from "./types";
import { PillDropdown } from "./MinimaxUi";
import { ContextMeter, type LastCompactionSummary } from "./ContextMeter";
import { MinimaxModelPicker } from "./MinimaxModelPicker";
import {
  IconArrowUp,
  IconClose,
  IconFolder,
  IconImage,
  IconPlus,
  IconRefresh,
  IconStopSquare,
} from "./MinimaxIcons";

export interface PendingAttachment {
  id: string;
  fileName: string;
  mimeType: string;
  dataUrl: string;
  size: number;
}

export interface ComposerSendPayload {
  text: string;
  attachments: PendingAttachment[];
}

interface Props {
  running: boolean;
  sending: boolean;
  models: ModelInfo[];
  currentModel: ModelInfo | null;
  permissionMode: string;
  permissionOptions: { value: string; label: string }[];
  onPermissionModeChange: (mode: string) => void;
  onSelectModel: (m: ModelInfo, extra?: Record<string, unknown>) => Promise<void>;
  panelAccounts: PanelAccountOption[];
  onSelectPanelModel: (accountKey: string, modelId: string) => Promise<boolean>;
  onSyncAllPanelAccounts: () => Promise<void>;
  onOpenProviders: () => void;
  contextSnapshot: ContextSnapshot | null;
  compressing: boolean;
  lastCompaction: LastCompactionSummary | null;
  onRefreshContext: () => Promise<void>;
  text: string;
  onTextChange: (v: string) => void;
  onSend: (p: ComposerSendPayload) => Promise<boolean>;
  onQueue: (p: ComposerSendPayload) => Promise<void>;
  onSteer: (p: ComposerSendPayload) => Promise<void>;
  onStop: () => void;
  onCompress: () => void;
  isDraft: boolean;
  draftWorkspace: string;
  defaultWorkspace: string;
  onDraftWorkspaceChange: (v: string) => void;
  placeholder?: string;
}

function ShieldIcon({ size = 13 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M12 3.5 5 6v5.5c0 4.3 2.8 7.3 7 9 4.2-1.7 7-4.7 7-9V6l-7-2.5Z" />
    </svg>
  );
}

export function MinimaxComposer(props: Props) {
  const [attachments, setAttachments] = useState<PendingAttachment[]>([]);
  const [modelBusy, setModelBusy] = useState(false);
  const [plusOpen, setPlusOpen] = useState(false);
  const [ctxOpen, setCtxOpen] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const fileRef = useRef<HTMLInputElement>(null);
  const textareaRef = useRef<HTMLTextAreaElement>(null);

  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = Math.min(180, Math.max(52, el.scrollHeight)) + "px";
  }, [props.text]);

  useEffect(() => {
    if (!plusOpen) return;
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") setPlusOpen(false); };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [plusOpen]);

  const selectedEffort = useMemo(() => {
    const key = props.currentModel ? `mm.effort.${props.currentModel.providerId}/${props.currentModel.modelId}` : "";
    if (!key) return "";
    try {
      return localStorage.getItem(key) || props.currentModel?.variant || "";
    } catch {
      return "";
    }
  }, [props.currentModel]);

  const pickFiles = (files: FileList | File[]) => {
    const list = Array.from(files);
    let added = 0;
    for (const file of list) {
      if (!file.type.startsWith("image/")) {
        toast("info", "当前仅支持附加图片文件；普通文件可在消息里用路径引用");
        continue;
      }
      if (file.size > 8 * 1024 * 1024) {
        toast("error", `图片 ${file.name} 超过 8MB 上限`);
        continue;
      }
      if (attachments.length + added >= 6) {
        toast("info", "单次最多附加 6 张图片");
        break;
      }
      added++;
      const reader = new FileReader();
      reader.onload = () => {
        const dataUrl = typeof reader.result === "string" ? reader.result : "";
        if (!dataUrl) return;
        setAttachments((prev) => {
          if (prev.length >= 6 || prev.some((a) => a.fileName === file.name && a.size === file.size)) return prev;
          return [...prev, { id: `${Date.now()}-${Math.random()}`, fileName: file.name, mimeType: file.type, dataUrl, size: file.size }];
        });
      };
      reader.readAsDataURL(file);
    }
  };

  const makePayload = (): ComposerSendPayload | null => {
    const t = props.text.trim();
    if (!t && attachments.length === 0) return null;
    return { text: t, attachments };
  };

  const clearInput = () => {
    props.onTextChange("");
    setAttachments([]);
  };

  const submitSend = async () => {
    if (props.sending) return;
    if (props.text.trim() === "/compact" && attachments.length === 0) {
      if (props.compressing) {
        toast("info", "正在压缩上下文中，请稍候");
        return;
      }
      if (props.isDraft) {
        toast("info", "请先发送一条消息创建会话，再压缩上下文");
        return;
      }
      props.onTextChange("");
      props.onCompress();
      return;
    }
    const payload = makePayload();
    if (!payload) return;
    const ok = await props.onSend(payload);
    if (ok) clearInput();
  };

  const submitQueue = async () => {
    const payload = makePayload();
    if (!payload) return;
    await props.onQueue(payload);
    clearInput();
  };

  const submitSteer = async () => {
    const payload = makePayload();
    if (!payload) return;
    await props.onSteer(payload);
    clearInput();
  };

  const chooseModel = async (m: ModelInfo, extra?: Record<string, unknown>) => {
    setModelBusy(true);
    try {
      await props.onSelectModel(m, extra);
    } finally {
      setModelBusy(false);
    }
  };

  const effortOptions = props.currentModel?.effortOptions ?? [];
  const hasText = Boolean(props.text.trim()) || attachments.length > 0;

  return (
    <div className="mm-composer-outer">
      {props.isDraft && (
        <div className="mm-home-workspace">
          <IconFolder size={13} />
          <span className="mm-hw-label">工作目录</span>
          <input
            type="text"
            value={props.draftWorkspace}
            placeholder={props.defaultWorkspace ? `默认 ${props.defaultWorkspace}` : "输入工作目录绝对路径"}
            title={props.draftWorkspace || props.defaultWorkspace}
            onChange={(e) => props.onDraftWorkspaceChange(e.target.value)}
          />
        </div>
      )}

      <div
        className={`mm-composer${dragOver ? " drag-over" : ""}`}
        onDragOver={(e) => {
          if (Array.from(e.dataTransfer.types || []).includes("Files")) {
            e.preventDefault();
            setDragOver(true);
          }
        }}
        onDragLeave={(e) => {
          if (!e.currentTarget.contains(e.relatedTarget as Node | null)) setDragOver(false);
        }}
        onDrop={(e) => {
          e.preventDefault();
          setDragOver(false);
          if (e.dataTransfer.files && e.dataTransfer.files.length > 0) pickFiles(e.dataTransfer.files);
        }}
      >
        {dragOver && <div className="mm-drop-banner">松开鼠标添加图片附件</div>}
        {attachments.length > 0 && (
          <div className="mm-attach-row">
            {attachments.map((a) => (
              <div className="mm-attach-chip" key={a.id} title={a.fileName}>
                <img src={a.dataUrl} alt={a.fileName} />
                <span className="mm-attach-name">{a.fileName}</span>
                <button type="button" onClick={() => setAttachments((prev) => prev.filter((x) => x.id !== a.id))} aria-label="移除附件">
                  <IconClose size={12} />
                </button>
              </div>
            ))}
          </div>
        )}

        <textarea
          ref={textareaRef}
          className="mm-textarea"
          rows={2}
          value={props.text}
          placeholder={props.placeholder ?? (props.running ? "任务执行中：输入内容可插话或排队…" : "问任何问题")}
          onChange={(e) => props.onTextChange(e.target.value)}
          onPaste={(e) => {
            const files = e.clipboardData?.files;
            if (files && files.length > 0) {
              const imgs = Array.from(files).filter((f) => f.type.startsWith("image/"));
              if (imgs.length > 0) {
                e.preventDefault();
                pickFiles(imgs);
              }
            }
          }}
          onKeyDown={(e) => {
            if (e.key === "Enter" && !e.shiftKey) {
              const native = e.nativeEvent as KeyboardEvent;
              if (native.isComposing || native.keyCode === 229) return;
              e.preventDefault();
              void submitSend();
            }
          }}
        />

        <div className="mm-composer-bar">
          <input
            ref={fileRef}
            type="file"
            accept="image/*"
            multiple
            style={{ display: "none" }}
            onChange={(e) => {
              if (e.target.files) pickFiles(e.target.files);
              e.target.value = "";
            }}
          />

          <div className="mm-cb-left">
            <div className="mm-plus-wrap">
              <button
                type="button"
                className={`mm-plus-btn${plusOpen ? " open" : ""}`}
                title="添加附件或命令"
                aria-label="添加附件或命令"
                onClick={() => setPlusOpen((v) => !v)}
              >
                <IconPlus size={17} />
              </button>
              {plusOpen && (
                <>
                  <div className="mm-pop-backdrop" onClick={() => setPlusOpen(false)} />
                  <div className="mm-plus-menu mm-pop-surface">
                    <button type="button" className="mm-am-item" onClick={() => { setPlusOpen(false); fileRef.current?.click(); }}>
                      <IconImage size={14.5} /> 添加图片附件
                    </button>
                    <button
                      type="button"
                      className="mm-am-item"
                      onClick={() => { setPlusOpen(false); setCtxOpen(true); }}
                      title="查看上下文占用详情与构成，可在详情卡中压缩"
                    >
                      <IconRefresh size={14} /> 上下文占用与压缩…
                    </button>
                    <div className="mm-plus-hint">支持直接粘贴或拖入图片</div>
                  </div>
                </>
              )}
            </div>

            <PillDropdown
              className="mm-perm-dropdown"
              value={props.permissionMode}
              options={props.permissionOptions}
              title="权限模式"
              icon={<ShieldIcon size={13} />}
              onChange={props.onPermissionModeChange}
            />
          </div>

          <div className="mm-bar-spacer" />

          <div className="mm-cb-right">
            <MinimaxModelPicker
              models={props.models}
              panelAccounts={props.panelAccounts}
              currentModel={props.currentModel}
              busy={modelBusy}
              align="right"
              onSelectRuntime={(m) => chooseModel(m, m.variant ? { variant: m.variant } : undefined)}
              onSelectPanelModel={props.onSelectPanelModel}
              onSyncAllPanelAccounts={props.onSyncAllPanelAccounts}
              onOpenProviders={props.onOpenProviders}
            />

            {effortOptions.length > 0 && (
              <PillDropdown
                className="mm-effort-dropdown"
                value={effortOptions.includes(selectedEffort) ? selectedEffort : effortOptions[0]}
                options={effortOptions.map((opt) => ({ value: opt, label: effortLabel(opt) }))}
                title="思考强度"
                align="right"
                onChange={(val) => {
                  if (!props.currentModel) return;
                  try {
                    localStorage.setItem(`mm.effort.${props.currentModel.providerId}/${props.currentModel.modelId}`, val);
                  } catch {
                    // 存储不可用时仅在本次生效。
                  }
                  void chooseModel(props.currentModel, { thinking: { effort: val } });
                }}
              />
            )}

            <ContextMeter
              snapshot={props.contextSnapshot}
              isDraft={props.isDraft}
              running={props.running}
              compressing={props.compressing}
              lastCompaction={props.lastCompaction}
              open={ctxOpen}
              onOpenChange={setCtxOpen}
              onCompress={props.onCompress}
              onRefresh={props.onRefreshContext}
            />

            {props.running && hasText && (
              <div className="mm-run-acts">
                <button type="button" className="mm-run-act-btn" disabled={props.sending} onClick={() => void submitQueue()} title="加入队列，等当前步骤结束后执行">排队</button>
                <button type="button" className="mm-run-act-btn strong" disabled={props.sending} onClick={() => void submitSteer()} title="立即插话给正在运行的模型">插话</button>
              </div>
            )}

            {props.running ? (
              <button type="button" className="mm-send-circle is-stop" onClick={props.onStop} title="停止生成" aria-label="停止生成">
                <IconStopSquare size={12} />
              </button>
            ) : (
              <button
                type="button"
                className="mm-send-circle"
                disabled={props.sending || !hasText}
                onClick={() => void submitSend()}
                title={props.sending ? "发送中" : "发送（Enter）"}
                aria-label="发送"
              >
                {props.sending ? <span className="mm-send-spin" /> : <IconArrowUp size={16} strokeWidth={2} />}
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}

function effortLabel(opt: string): string {
  switch (opt) {
    case "default":
      return "思考·默认";
    case "off":
    case "none-thinking":
      return "思考·关";
    case "low":
      return "思考·低";
    case "medium":
      return "思考·中";
    case "high":
      return "思考·高";
    case "max":
    case "xhigh":
      return "思考·最高";
    default:
      return opt;
  }
}
