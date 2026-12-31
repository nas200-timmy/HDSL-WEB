import { useEffect, useMemo, useRef, useState } from "react";
import { AttachFileIcon, BoltIcon, CheckIcon, CloseIcon, KeyboardArrowDownIcon, SearchIcon } from "../components/icons";
import { toast } from "../store";
import type { ModelInfo } from "./types";
import { ContextRing } from "./MinimaxUi";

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
  contextUsed?: number;
  contextWindow?: number;
  text: string;
  onTextChange: (v: string) => void;
  onSend: (p: ComposerSendPayload) => Promise<void>;
  onQueue: (p: ComposerSendPayload) => Promise<void>;
  onSteer: (p: ComposerSendPayload) => Promise<void>;
  onStop: () => void;
  onCompress: () => void;
  placeholder?: string;
}

export function MinimaxComposer(props: Props) {
  const [attachments, setAttachments] = useState<PendingAttachment[]>([]);
  const [modelMenuOpen, setModelMenuOpen] = useState(false);
  const [modelSearch, setModelSearch] = useState("");
  const [modelBusy, setModelBusy] = useState(false);
  const fileRef = useRef<HTMLInputElement>(null);
  const textareaRef = useRef<HTMLTextAreaElement>(null);

  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = Math.min(200, Math.max(52, el.scrollHeight)) + "px";
  }, [props.text]);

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

  const clearAndGetPayload = (): ComposerSendPayload | null => {
    const t = props.text.trim();
    if (!t && attachments.length === 0) return null;
    const payload = { text: t, attachments };
    props.onTextChange("");
    setAttachments([]);
    return payload;
  };

  const submitSend = async () => {
    if (props.sending) return;
    if (props.text.trim() === "/compact" && attachments.length === 0) {
      props.onTextChange("");
      props.onCompress();
      return;
    }
    const payload = clearAndGetPayload();
    if (!payload) return;
    await props.onSend(payload);
  };

  const submitQueue = async () => {
    const payload = clearAndGetPayload();
    if (payload) await props.onQueue(payload);
  };

  const submitSteer = async () => {
    const payload = clearAndGetPayload();
    if (payload) await props.onSteer(payload);
  };

  const chooseModel = async (m: ModelInfo, extra?: Record<string, unknown>) => {
    setModelBusy(true);
    try {
      await props.onSelectModel(m, extra);
      setModelMenuOpen(false);
    } finally {
      setModelBusy(false);
    }
  };

  const filteredModels = useMemo(() => {
    const q = modelSearch.trim().toLowerCase();
    return props.models.filter((m) => {
      if (!m.enabled) return false;
      if (!q) return true;
      return m.displayName.toLowerCase().includes(q)
        || m.modelId.toLowerCase().includes(q)
        || m.providerName.toLowerCase().includes(q);
    });
  }, [props.models, modelSearch]);

  const effortOptions = props.currentModel?.effortOptions ?? [];

  return (
    <div className="mm-composer-outer">
      <div className="mm-composer">
        {attachments.length > 0 && (
          <div className="mm-attach-row">
            {attachments.map((a) => (
              <div className="mm-attach-chip" key={a.id} title={a.fileName}>
                <img src={a.dataUrl} alt={a.fileName} />
                <span className="mm-attach-name">{a.fileName}</span>
                <button type="button" onClick={() => setAttachments((prev) => prev.filter((x) => x.id !== a.id))} aria-label="移除附件">
                  <CloseIcon size={12} />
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
          placeholder={props.placeholder ?? (props.running ? "任务执行中：输入内容可插话或加入队列…" : "输入消息…（Enter 发送，Shift+Enter 换行）")}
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
          <button type="button" className="mm-bar-btn" title="添加图片附件" onClick={() => fileRef.current?.click()}>
            <AttachFileIcon size={18} />
          </button>

          <label className="mm-select-wrap" title="权限模式">
            <span className="mm-select-dot">◇</span>
            <select
              className="mm-select"
              value={props.permissionMode}
              onChange={(e) => props.onPermissionModeChange(e.target.value)}
            >
              {props.permissionOptions.map((o) => (
                <option key={o.value} value={o.value}>{o.label}</option>
              ))}
              {!props.permissionOptions.some((o) => o.value === props.permissionMode) && (
                <option value={props.permissionMode}>{props.permissionMode}</option>
              )}
            </select>
          </label>

          <div className="mm-model-picker">
            <button type="button" className="mm-model-btn" onClick={() => setModelMenuOpen((v) => !v)} title="切换模型">
              <BoltIcon size={14} />
              <span className="mm-model-btn-text">{props.currentModel ? props.currentModel.displayName : "选择模型"}</span>
              <KeyboardArrowDownIcon size={14} />
            </button>
            {modelMenuOpen && (
              <>
                <div className="mm-pop-backdrop" onClick={() => setModelMenuOpen(false)} />
                <div className="mm-model-menu">
                  <div className="mm-model-search">
                    <SearchIcon size={14} />
                    <input
                      autoFocus
                      type="text"
                      value={modelSearch}
                      placeholder="搜索模型或供应商"
                      onChange={(e) => setModelSearch(e.target.value)}
                    />
                  </div>
                  <div className="mm-model-list">
                    {filteredModels.length === 0 && <div className="mm-empty-small">无匹配模型（可在「模型供应商」中添加）</div>}
                    {filteredModels.map((m) => {
                      const isSel = props.currentModel?.providerId === m.providerId
                        && props.currentModel?.modelId === m.modelId;
                      return (
                        <button
                          type="button"
                          key={`${m.providerId}/${m.modelId}`}
                          className={`mm-model-item${isSel ? " selected" : ""}`}
                          disabled={modelBusy}
                          onClick={() => void chooseModel(m, m.variant ? { variant: m.variant } : undefined)}
                        >
                          <div className="mm-model-item-text">
                            <div className="mm-model-item-name">{m.displayName || m.modelId}</div>
                            <div className="mm-model-item-sub">{m.providerName} · {m.modelId}</div>
                          </div>
                          <div className="mm-model-tags">
                            {(m.effortOptions.length > 0 || m.thinkingMode) && <span className="mm-mini-tag">思考</span>}
                            {m.imageInput && <span className="mm-mini-tag">图</span>}
                            {isSel && <CheckIcon size={15} />}
                          </div>
                        </button>
                      );
                    })}
                  </div>
                </div>
              </>
            )}
          </div>

          {effortOptions.length > 0 && (
            <label className="mm-select-wrap mm-effort-wrap" title="思考强度">
              <select
                className="mm-select"
                value={effortOptions.includes(selectedEffort) ? selectedEffort : effortOptions[0]}
                onChange={(e) => {
                  if (!props.currentModel) return;
                  try {
                    localStorage.setItem(`mm.effort.${props.currentModel.providerId}/${props.currentModel.modelId}`, e.target.value);
                  } catch {
                    // 存储不可用时仅在本次生效。
                  }
                  void chooseModel(props.currentModel, { thinking: { effort: e.target.value } });
                }}
              >
                {effortOptions.map((opt) => (
                  <option key={opt} value={opt}>{effortLabel(opt)}</option>
                ))}
              </select>
            </label>
          )}

          <div className="mm-bar-spacer" />

          <ContextRing used={props.contextUsed} total={props.contextWindow} size={28} />
          <button type="button" className="mm-bar-btn mm-compact-btn" title="压缩当前会话上下文（或输入 /compact）" onClick={props.onCompress}>
            压缩
          </button>

          {props.running ? (
            <>
              <button type="button" className="btn btn-outline mm-bar-action" disabled={props.sending || (!props.text.trim() && attachments.length === 0)} onClick={() => void submitQueue()} title="加入队列，等当前步骤结束后执行">
                排队
              </button>
              <button type="button" className="btn btn-raised mm-bar-action" disabled={props.sending || (!props.text.trim() && attachments.length === 0)} onClick={() => void submitSteer()} title="立即插话给正在运行的模型">
                插话
              </button>
              <button type="button" className="mm-stop-btn" onClick={props.onStop} title="立即中止当前回合">
                <span className="mm-stop-square" />
                <span>停止</span>
              </button>
            </>
          ) : (
            <button type="button" className="mm-send-btn" disabled={props.sending || (!props.text.trim() && attachments.length === 0)} onClick={() => void submitSend()} title="发送">
              <span>{props.sending ? "发送中…" : "发送"}</span>
            </button>
          )}
        </div>
      </div>
    </div>
  );
}

function effortLabel(opt: string): string {
  switch (opt) {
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
