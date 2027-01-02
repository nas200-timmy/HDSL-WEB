import { useEffect, useMemo, useRef, useState } from "react";
import { toast } from "../store";
import type { ContextSnapshot, ModelInfo } from "./types";
import type { ModelGroup } from "../pages/chat/ModelPicker";
import { PillDropdown } from "./MinimaxUi";
import { ContextMeter, type LastCompactionSummary } from "./ContextMeter";
import { MinimaxPanelAccounts } from "./MinimaxPanelAccounts.tsx";
import { MinimaxSubscriptionPicker } from "./MinimaxSubscriptionPicker.tsx";
import { MinimaxEffortControl } from "./MinimaxEffortControl.tsx";
import {
  readStoredEffort,
  toPickerEntry,
  writeStoredEffort,
} from "./modelPickerAdapter.ts";
import { effortSelectExtra } from "./thinkingSelect.ts";
import {
  IconArrowUp,
  IconCheck,
  IconChevronDown,
  IconChevronRight,
  IconClose,
  IconCode,
  IconEdit,
  IconFile,
  IconFolder,
  IconGlobe,
  IconLaptop,
  IconPlus,
  IconRefresh,
  IconSliders,
  IconStopSquare,
  IconWrench,
} from "./MinimaxIcons";
import octopusComposer from "./assets/octopus-composer.png";

function shortDirName(dir: string): string {
  const norm = dir.replace(/[\\/]+$/, "");
  const parts = norm.split(/[\\/]/);
  return parts[parts.length - 1] || dir || "选择文件夹";
}

import { arrayBufferToBase64, attachmentTypeLabel, formatFileSize, guessMimeType, isImageMime, type PendingAttachment } from "./attachmentModel";
export type { PendingAttachment } from "./attachmentModel";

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
  onSelectContextLimit?: (m: ModelInfo, limit: number) => Promise<void>;
  /** 面板账户来源：走面板那套 ModelPicker 树（来源→家族→模型）。 */
  panelModelGroups: ModelGroup[];
  panelModelGroup: string | null;
  panelModelId: string | null;
  accountLoggedIn: boolean | null;
  /** 打开官方订阅账号的登录弹窗。 */
  onOpenLogin: () => void;
  /** 点选面板账户的模型：未接入自动同步并切换选中模型。 */
  onUsePanelModel: (accountKey: string, modelId: string) => Promise<boolean>;
  /** 面板账号正在接入 / 切换。 */
  panelLinkBusy: boolean;
  onOpenProviders: () => void;
  contextSnapshot: ContextSnapshot | null;
  compressing: boolean;
  lastCompaction: LastCompactionSummary | null;
  onRefreshContext: () => Promise<void>;
  text: string;
  onTextChange: (v: string) => void;
  onSend: (p: ComposerSendPayload) => Promise<boolean>;
  onQueue: (p: ComposerSendPayload) => Promise<boolean>;
  onSteer: (p: ComposerSendPayload) => Promise<boolean>;
  /** 外部确认已发送（如暂停队列弹窗里重发成功）时递增，用来清掉输入区附件条。 */
  clearToken?: number;
  onStop: () => void;
  onCompress: () => void;
  isDraft: boolean;
  draftWorkspace: string;
  defaultWorkspace: string;
  onDraftWorkspaceChange: (v: string) => void;
  recentWorkspaces?: string[];
  onPickSuggestion: (text: string) => void;
  showSuggestions: boolean;
  onStageFile: (fileName: string, mimeType: string, dataBase64: string) => Promise<{ filePath: string }>;
  placeholder?: string;
}

const HOME_SUGGESTIONS: { label: string; kind: string; text: string }[] = [
  { label: "3D 网页", kind: "globe", text: "请帮我在当前工作目录实现一个精致的 3D 交互网页（如产品展示或创意视觉场景），直接创建可运行的页面文件并说明如何预览。" },
  { label: "代码审查", kind: "code", text: "请审查当前工作区最近的代码改动和核心模块，找出潜在缺陷与风险点，给出可执行的修改建议。" },
  { label: "修 Bug", kind: "wrench", text: "请排查当前工作区明显的报错或异常行为，定位根因并直接修复，运行相关测试验证。" },
  { label: "写测试", kind: "file", text: "请为核心模块补充自动化测试用例，并运行测试确认全部通过。" },
  { label: "写文档", kind: "edit", text: "请阅读当前项目的代码结构与 README，整理一份清晰的模块说明与上手文档写入工作区。" },
  { label: "实用脚本", kind: "sliders", text: "请编写一个实用的本地小工具脚本（如批量整理文件或数据统计），说明用法并做一次安全试运行。" },
];

function ShieldIcon({ size = 13 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M12 3.5 5 6v5.5c0 4.3 2.8 7.3 7 9 4.2-1.7 7-4.7 7-9V6l-7-2.5Z" />
    </svg>
  );
}

export function MinimaxComposer(props: Props) {
  const [attachments, setAttachments] = useState<PendingAttachment[]>([]);
  const [plusOpen, setPlusOpen] = useState(false);
  const [ctxOpen, setCtxOpen] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const [wsMenuOpen, setWsMenuOpen] = useState(false);
  const [wsPathDraft, setWsPathDraft] = useState("");
  const fileRef = useRef<HTMLInputElement>(null);
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const suggestScrollRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = Math.min(180, Math.max(52, el.scrollHeight)) + "px";
  }, [props.text]);

  const prevClearTokenRef = useRef(props.clearToken ?? 0);
  useEffect(() => {
    const t = props.clearToken ?? 0;
    if (t !== prevClearTokenRef.current) {
      prevClearTokenRef.current = t;
      setAttachments([]);
    }
  }, [props.clearToken]);

  useEffect(() => {
    if (!plusOpen) return;
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") setPlusOpen(false); };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [plusOpen]);

  // 思考程度按钮按上游选择器的条目契约读模型的档位；模型目录本身用面板那套树。
  const [effortTick, setEffortTick] = useState(0);
  const selectedEntry = useMemo(
    () => (props.currentModel
      ? toPickerEntry(props.currentModel, { accountLoggedIn: props.accountLoggedIn, effortFor: readStoredEffort })
      : undefined),
    // effortTick：本地刚改完档位时立即反映到滑杆，不必等模型列表重新拉完。
    [props.currentModel, props.accountLoggedIn, effortTick],
  );

  const pickFiles = (files: FileList | File[]) => {
    const list = Array.from(files);
    if (list.length === 0) return;
    const seen = new Set(attachments.map((a) => `${a.fileName}:${a.size}`));
    let total = attachments.length;
    for (const file of list) {
      const mime = guessMimeType(file.name, file.type);
      const img = isImageMime(mime, file.name);
      if (file.size <= 0) {
        toast("error", `文件「${file.name}」为空文件，无法上传`);
        continue;
      }
      if (img && file.size > 8 * 1024 * 1024) {
        toast("error", `图片 ${file.name} 超过 8MB 上限`);
        continue;
      }
      if (!img && file.size > 16 * 1024 * 1024) {
        toast("error", `文件 ${file.name} 超过 16MB 上限`);
        continue;
      }
      const id = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;

      if (img) {
        const reader = new FileReader();
        reader.onerror = () => {
          toast("error", `读取图片 ${file.name} 失败`);
          setAttachments((prev) => prev.filter((a) => a.id !== id));
        };
        reader.onload = () => {
          const dataUrl = typeof reader.result === "string" ? reader.result : "";
          const comma = dataUrl.indexOf(",");
          if (!dataUrl || comma < 0) return;
          const dataBase64 = dataUrl.slice(comma + 1);
          if (total >= 10) {
            toast("info", "单次最多附加 10 个文件");
            return;
          }
          if (seen.has(`${file.name}:${file.size}`)) return;
          seen.add(`${file.name}:${file.size}`);
          total += 1;
          setAttachments((prev) => prev.length >= 10 || prev.some((a) => a.id === id)
            ? prev
            : [...prev, { id, fileName: file.name, mimeType: mime, dataUrl, size: file.size, uploading: true }]);
          // 图片也先落盘暂存：发送时只带 file_path，不把几百 KB~8MB 的 base64 塞进 /message JSON 撞 413。
          props.onStageFile(file.name, mime, dataBase64)
            .then((res) => {
              setAttachments((prev) => prev.map((a) => (a.id === id ? { ...a, uploading: false, stagedPath: res.filePath } : a)));
            })
            .catch((e) => {
              toast("error", `上传图片 ${file.name} 失败：` + (e as Error).message);
              setAttachments((prev) => prev.filter((a) => a.id !== id));
            });
        };
        reader.readAsDataURL(file);
        continue;
      }

      setAttachments((prev) => {
        if (prev.length >= 10 || prev.some((a) => a.fileName === file.name && a.size === file.size)) {
          toast("info", prev.length >= 10 ? "单次最多附加 10 个文件" : `「${file.name}」已在附件列表中`);
          return prev;
        }
        return [...prev, { id, fileName: file.name, mimeType: mime, size: file.size, uploading: true }];
      });
      const reader = new FileReader();
      reader.onerror = () => {
        toast("error", `读取文件 ${file.name} 失败`);
        setAttachments((prev) => prev.filter((a) => a.id !== id));
      };
      reader.onload = () => {
        const buf = reader.result instanceof ArrayBuffer ? reader.result : null;
        if (!buf) return;
        const dataBase64 = arrayBufferToBase64(buf);
        props.onStageFile(file.name, mime, dataBase64)
          .then((res) => {
            setAttachments((prev) => prev.map((a) => (a.id === id ? { ...a, uploading: false, stagedPath: res.filePath } : a)));
          })
          .catch((e) => {
            toast("error", `上传文件 ${file.name} 失败：` + (e as Error).message);
            setAttachments((prev) => prev.filter((a) => a.id !== id));
          });
      };
      reader.readAsArrayBuffer(file);
    }
  };

  const makePayload = (): ComposerSendPayload | null => {
    if (attachments.some((a) => a.uploading)) {
      toast("info", "文件正在上传，请稍候片刻再发送");
      return null;
    }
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
    const ok = await props.onQueue(payload);
    if (ok) clearInput();
  };

  const submitSteer = async () => {
    const payload = makePayload();
    if (!payload) return;
    const ok = await props.onSteer(payload);
    if (ok) clearInput();
  };

  const chooseModel = async (m: ModelInfo, extra?: Record<string, unknown>) => {
    await props.onSelectModel(m, extra);
  };

  const handleEffortOption = async (option: string) => {
    const m = props.currentModel;
    if (!m) return;
    const extra = effortSelectExtra(m, option);
    writeStoredEffort(m.providerId, m.modelId, option);
    setEffortTick((t) => t + 1);
    await chooseModel(m, extra);
  };

  const uploading = attachments.some((a) => a.uploading);
  const hasText = Boolean(props.text.trim()) || attachments.length > 0;
  const wsLabel = props.draftWorkspace || props.defaultWorkspace
    ? shortDirName(props.draftWorkspace || props.defaultWorkspace)
    : "选择文件夹";
  const recentDirs = useMemo(() => {
    const out: string[] = [];
    for (const raw of [props.draftWorkspace || props.defaultWorkspace, ...(props.recentWorkspaces ?? [])]) {
      const v = (raw || "").trim();
      if (v && !out.includes(v)) out.push(v);
    }
    return out.slice(0, 6);
  }, [props.draftWorkspace, props.defaultWorkspace, props.recentWorkspaces]);

  const commitManualWorkspace = () => {
    props.onDraftWorkspaceChange(wsPathDraft.trim());
    setWsMenuOpen(false);
  };

  return (
    <div className={`mm-composer-outer${props.isDraft ? " is-draft" : " is-session"}`}>
      <div className={`mm-composer-band${props.isDraft ? " is-home" : " is-session"}`}>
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
        {!props.isDraft && (
          <img className="webui-composer-mascot mm-composer-mascot" src={octopusComposer} alt="" aria-hidden="true" draggable={false} />
        )}
        {dragOver && <div className="mm-drop-banner">松开鼠标添加文件或图片</div>}
        {attachments.length > 0 && (
          <div className="mm-attach-row">
            {attachments.map((a) => (
              <div className={`mm-file-chip${a.uploading ? " uploading" : ""}`} key={a.id} title={`${a.fileName}（${formatFileSize(a.size)}）`}>
                {a.dataUrl && isImageMime(a.mimeType, a.fileName) ? (
                  <img className="mm-file-chip-thumb" src={a.dataUrl} alt={a.fileName} />
                ) : (
                  <span className="mm-file-chip-icon"><IconFile size={17} /></span>
                )}
                <span className="mm-file-chip-text">
                  <span className="mm-file-chip-name">{a.fileName}</span>
                  <span className="mm-file-chip-sub">
                    {a.uploading ? <><span className="mm-row-spinner sm" /> 上传中…</> : `${attachmentTypeLabel(a.fileName)} · ${formatFileSize(a.size)}`}
                  </span>
                </span>
                <button type="button" className="mm-file-chip-x" onClick={() => setAttachments((prev) => prev.filter((x) => x.id !== a.id))} aria-label="移除附件" title="移除附件">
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
              const plain = e.clipboardData.getData("text/plain");
              if (!plain || !plain.trim()) {
                e.preventDefault();
                pickFiles(files);
              } else {
                const imgs = Array.from(files).filter((f) => isImageMime(f.type, f.name));
                if (imgs.length > 0) pickFiles(imgs);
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
                      <IconFile size={14.5} /> 上传文件或图片
                    </button>
                    <button
                      type="button"
                      className="mm-am-item"
                      onClick={() => { setPlusOpen(false); setCtxOpen(true); }}
                      title="查看上下文占用详情与构成，可在详情卡中压缩"
                    >
                      <IconRefresh size={14} /> 上下文占用与压缩…
                    </button>
                    <div className="mm-plus-hint">支持任意文件（≤16MB）与图片（≤8MB），可拖入或粘贴</div>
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

            <MinimaxPanelAccounts
              groups={props.panelModelGroups}
              activeGroup={props.panelModelGroup}
              activeModel={props.panelModelId}
              busy={props.panelLinkBusy}
              onUseModel={props.onUsePanelModel}
              onManage={props.onOpenProviders}
            />

            <MinimaxSubscriptionPicker
              models={props.models}
              currentModel={props.currentModel}
              accountLoggedIn={props.accountLoggedIn}
              onSelect={(m) => chooseModel(m)}
              {...(props.onSelectContextLimit ? { onSelectContextLimit: props.onSelectContextLimit } : {})}
              onOpenLogin={props.onOpenLogin}
            />

            <MinimaxEffortControl
              model={selectedEntry}
              onDraftChange={(_draft, option) => { void handleEffortOption(option); }}
              {...(props.accountLoggedIn === false && selectedEntry?.available === false
                ? { unavailableMessage: "订阅账号未登录，登录后才能调整思考程度" }
                : {})}
            />

            {props.running && hasText && (
              <div className="mm-run-acts">
                <button type="button" className="mm-run-act-btn" disabled={props.sending || uploading} onClick={() => void submitQueue()} title="加入队列，等当前步骤结束后执行">排队</button>
                <button type="button" className="mm-run-act-btn strong" disabled={props.sending || uploading} onClick={() => void submitSteer()} title="立即插话给正在运行的模型">插话</button>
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
                disabled={props.sending || uploading || !hasText}
                onClick={() => void submitSend()}
                title={uploading ? "文件上传中，稍候即可发送" : props.sending ? "发送中" : "发送（Enter）"}
                aria-label="发送"
              >
                {props.sending ? <span className="mm-send-spin" /> : <IconArrowUp size={16} strokeWidth={2} />}
              </button>
            )}
          </div>
        </div>
      </div>

      {props.isDraft && (
        <div className="mm-home-workspace webui-workspace-bar" data-webui-workspace-toolbar="true">
          <div className="mm-ws-picker-wrap">
            <button
              type="button"
              className="webui-workspace-bar-trigger mm-ws-trigger"
              title={props.draftWorkspace || props.defaultWorkspace || "选择工作目录"}
              aria-expanded={wsMenuOpen}
              onClick={() => { setWsPathDraft(props.draftWorkspace); setWsMenuOpen((v) => !v); }}
            >
              <span className="mm-ws-folder-ic"><IconFolder size={16} /></span>
              <span className="mm-ws-trigger-label">{wsLabel}</span>
              <IconChevronDown size={13} className="mm-ws-caret" />
            </button>
            {wsMenuOpen && (
              <>
                <div className="mm-pop-backdrop" onClick={() => setWsMenuOpen(false)} />
                <div className="mm-ws-menu webui-workspace-picker-menu mm-pop-surface" role="menu" aria-label="选择工作目录">
                  {recentDirs.length > 0 && (
                    <>
                      <div className="webui-workspace-menu-header">最近</div>
                      {recentDirs.map((dir) => {
                        const active = dir === (props.draftWorkspace || props.defaultWorkspace);
                        return (
                          <button
                            type="button"
                            key={dir}
                            role="menuitem"
                            className="webui-workspace-option mm-ws-option"
                            title={dir}
                            onClick={() => { props.onDraftWorkspaceChange(dir); setWsMenuOpen(false); }}
                          >
                            <IconFolder size={16} />
                            <span className="mm-ws-option-name">{shortDirName(dir)}</span>
                            {active && <IconCheck size={15} className="mm-ws-check" />}
                          </button>
                        );
                      })}
                      <div className="webui-workspace-menu-separator" role="separator" />
                    </>
                  )}
                  <div className="mm-ws-manual-row">
                    <input
                      type="text"
                      className="mm-ws-manual-input"
                      value={wsPathDraft}
                      placeholder="输入工作目录绝对路径…"
                      onChange={(e) => setWsPathDraft(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === "Enter") { e.preventDefault(); commitManualWorkspace(); }
                        if (e.key === "Escape") setWsMenuOpen(false);
                      }}
                    />
                    <button type="button" className="mm-ws-manual-ok" onClick={commitManualWorkspace}>确定</button>
                  </div>
                  <div className="webui-workspace-menu-separator" role="separator" />
                  <button
                    type="button"
                    role="menuitem"
                    className="webui-workspace-option mm-ws-option"
                    onClick={() => { props.onDraftWorkspaceChange(""); setWsMenuOpen(false); }}
                  >
                    <IconFolder size={16} />
                    <span className="mm-ws-option-name">{props.defaultWorkspace ? `使用默认目录（${shortDirName(props.defaultWorkspace)}）` : "使用默认目录"}</span>
                  </button>
                </div>
              </>
            )}
          </div>
          <span className="mm-hw-local"><IconLaptop size={12} /> 本地</span>
          <span className="mm-bar-spacer" />
          <span className="mm-hw-runtime">本地运行时</span>
        </div>
      )}
      </div>

      {props.showSuggestions && (
        <div className="mm-suggest-strip">
          <div className="mm-suggest-scroll" ref={suggestScrollRef}>
            {HOME_SUGGESTIONS.map((sug) => (
              <button
                type="button"
                key={sug.label}
                className="mm-suggest-pill"
                onClick={() => props.onPickSuggestion(sug.text)}
              >
                {sug.kind === "globe" && <IconGlobe size={14} />}
                {sug.kind === "code" && <IconCode size={14} />}
                {sug.kind === "wrench" && <IconWrench size={14} />}
                {sug.kind === "file" && <IconFile size={14} />}
                {sug.kind === "edit" && <IconEdit size={14} />}
                {sug.kind === "sliders" && <IconSliders size={14} />}
                <span>{sug.label}</span>
              </button>
            ))}
          </div>
          <button
            type="button"
            className="mm-suggest-next"
            title="查看更多场景"
            aria-label="查看更多场景"
            onClick={() => {
              const el = suggestScrollRef.current;
              if (el) el.scrollBy({ left: 220, behavior: "smooth" });
            }}
          >
            <IconChevronRight size={14} />
          </button>
        </div>
      )}

      <div className="mm-composer-disclaimer"><span>内容由AI生成，重要信息请务必核查</span></div>
    </div>
  );
}
