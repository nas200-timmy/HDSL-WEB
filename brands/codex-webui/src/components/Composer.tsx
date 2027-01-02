import { useEffect, useLayoutEffect, useRef, useState } from "react";
import {
  ArrowUp,
  FolderTree,
  GitPullRequest,
  FlaskConical,
  ClipboardList,
  Code2,
  CircleHelp,
  ChevronDown,
  Eye,
  FileText,
  FolderOpen,
  LoaderCircle,
  Paperclip,
  Settings2,
  ShieldAlert,
  ShieldCheck,
  Square,
  X,
} from "lucide-react";
import type { CollaborationMode, ModelOption } from "../types";
import type { CompactionStatus, ThreadUsage } from "./SettingsDrawer";
import { ModelPicker } from "./ModelPicker";
import { EffortPicker } from "./EffortPicker";
import { ComposerPicker } from "./ComposerPicker";
import { MOBILE_LAYOUT_QUERY } from "../hooks/useMobileViewport";
import { DraftSubmissions } from "../draft-submissions";
import { uploadSizeLabel, type UploadLimit } from "../../server/upload-limits";

export type ComposerAttachment = {
  id: string;
  name: string;
  mime: string;
  kind: "image" | "audio" | "text" | "file";
  data: string;
  size: number;
};
type ComposerDraft = { text: string; attachments: ComposerAttachment[]; submissionId?: string };
const hasDraft = (draft: ComposerDraft) => Boolean(draft.text || draft.attachments.length);

function resizeComposerInput(element: HTMLTextAreaElement | null) {
  if (!element) return;
  const scrollTop = element.scrollTop;
  element.style.height = "auto";
  element.style.overflowY = "hidden";
  if (!element.value) {
    element.style.removeProperty("height");
    element.scrollTop = 0;
    return;
  }
  const maximum = Number.parseFloat(getComputedStyle(element).maxHeight) || 160;
  element.style.height = `${Math.min(element.scrollHeight, maximum)}px`;
  const overflowing = element.scrollHeight > element.clientHeight;
  element.style.overflowY = overflowing ? "auto" : "hidden";
  element.scrollTop = overflowing ? scrollTop : 0;
}

export type PermissionPreset = "ask" | "full" | "read-only" | "config";
const textTypes = new Set([
  "text/plain",
  "text/markdown",
  "application/json",
  "application/xml",
  "application/javascript",
  "application/typescript",
]);
const asDataUrl = (file: File) =>
  new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
const isTextFile = (file: File) =>
  file.type.startsWith("text/") ||
  textTypes.has(file.type) ||
  /\.(txt|md|mdx|json|jsonc|ya?ml|xml|csv|tsv|tsx?|jsx?|mjs|cjs|py|rs|go|java|c|cc|cpp|h|hpp|css|scss|sass|less|html?|sh|bash|zsh|fish|toml|ini|conf|cfg|log|sql|graphql|gql|vue|svelte|kt|kts|swift|rb|php|scala|lua|r|ps1|bat|cmd|diff|patch)$/i.test(
    file.name,
  );
const fileKind = (file: File): ComposerAttachment["kind"] =>
  file.type.startsWith("image/")
    ? "image"
    : file.type.startsWith("audio/")
      ? "audio"
      : isTextFile(file)
        ? "text"
        : "file";
const kindLabel = (kind: ComposerAttachment["kind"]) =>
  kind === "image" ? "Image" : kind === "audio" ? "Audio" : kind === "text" ? "文本文件" : "文件";

const compactNumber = (value: number) =>
  new Intl.NumberFormat(undefined, { notation: "compact", maximumFractionDigits: 1 }).format(value);
const permissionLabels: Record<PermissionPreset, string> = {
  ask: "需要时询问",
  full: "完全访问",
  "read-only": "Read-only",
  config: "使用 config.toml 配置",
};

function PermissionPicker({
  permission,
  disabled,
  onPermission,
}: {
  permission: PermissionPreset;
  disabled: boolean;
  onPermission: (permission: PermissionPreset) => void;
}) {
  const values = Object.keys(permissionLabels) as PermissionPreset[];
  const activeLabel = permissionLabels[permission];
  const icons = { ask: ShieldCheck, full: ShieldAlert, "read-only": Eye, config: Settings2 };
  return (
    <ComposerPicker
      kind="permission"
      label="所有会话的权限"
      icon={icons[permission]}
      value={permission}
      disabled={disabled}
      title={`${activeLabel} · 对所有会话生效，从下一轮开始`}
      note="所有会话 · 下一轮及排队任务生效"
      options={values.map((value) => ({
        value,
        label: permissionLabels[value],
        description:
          value === "config"
            ? "跟随各工作区的 Codex 配置"
            : value === "full"
              ? "无沙箱限制且不弹审批"
              : value === "ask"
                ? "工作区访问（需审批）"
                : "只查看文件，不做修改",
      }))}
      onChange={(value) => onPermission(value as PermissionPreset)}
    />
  );
}

const suggestions = [
  [
    FolderTree,
    "了解项目结构",
    "带我了解一下这个项目的目录结构、主要入口和运行方式。",
  ],
  [
    GitPullRequest,
    "审查变更",
    "审查当前改动中的 bug 和缺失测试，并附文件位置。",
  ],
  [
    FlaskConical,
    "查找测试盲区",
    "找出当前测试遗漏的重要行为，并补充针对性的测试用例。",
  ],
] as const;

export function Composer({
  empty,
  running,
  sending = false,
  queued = false,
  restoreDraft,
  submissionReceipts,
  uploadLimit,
  draftKey,
  disabled,
  send,
  stop,
  models,
  model,
  effort,
  permission,
  permissionError,
  workspace,
  onChooseWorkspace,
  threadUsage,
  compaction,
  onModel,
  onEffort,
  onPermission,
  mode,
  onMode,
  pendingQuestions = 0,
  pendingApprovals = 0,
  blockingQuestion = false,
  onAnswerQuestion,
  onReviewApproval,
}: {
  running: boolean;
  sending?: boolean;
  queued?: boolean;
  restoreDraft?: {
    id: string;
    threadId: string;
    text: string;
    attachments: ComposerAttachment[];
    submissionId?: string;
    preserveCurrent?: boolean;
  } | null;
  submissionReceipts: ReadonlyMap<string, boolean>;
  uploadLimit: UploadLimit;
  empty: boolean;
  draftKey: string;
  disabled: boolean;
  send: (text: string, attachments: ComposerAttachment[], submissionId: string) => Promise<boolean>;
  stop: () => void;
  models: ModelOption[];
  model: string;
  effort: string;
  permission: PermissionPreset;
  permissionError?: string;
  workspace: string;
  onChooseWorkspace: () => void;
  threadUsage: ThreadUsage | null;
  compaction: CompactionStatus;
  onModel: (model: string) => void;
  onEffort: (effort: string) => void;
  onPermission: (permission: PermissionPreset) => void;
  mode: CollaborationMode;
  onMode: (mode: CollaborationMode) => void;
  pendingQuestions?: number;
  pendingApprovals?: number;
  blockingQuestion?: boolean;
  onAnswerQuestion: () => void;
  onReviewApproval: () => void;
}) {
  const unavailable = disabled || sending;
  const [text, setText] = useState("");
  const [attachments, setAttachments] = useState<ComposerAttachment[]>([]);
  const drafts = useRef(new Map<string, ComposerDraft>());
  const submissions = useRef(new DraftSubmissions());
  const alternateDrafts = useRef(new Map<string, ComposerDraft[]>());
  const [alternateCount, setAlternateCount] = useState(0);
  const currentDraftKey = useRef(draftKey);
  const currentDraft = useRef({ text, attachments });
  const attachmentTarget = useRef<{ key: string } | null>(null);
  const restoredDraftId = useRef("");
  currentDraft.current = { text, attachments };
  const [attachmentError, setAttachmentError] = useState("");
  const [preview, setPreview] = useState<ComposerAttachment | null>(null);
  const submitting = useRef(false);
  const adding = useRef(false);
  const composing = useRef(false);
  const [addingFiles, setAddingFiles] = useState(false);
  const [draggingFiles, setDraggingFiles] = useState(false);
  const fileDragDepth = useRef(0);
  const attachmentsDisabled = unavailable || running || addingFiles;
  const area = useRef<HTMLTextAreaElement>(null);
  const input = useRef<HTMLInputElement>(null);
  const wrapper = useRef<HTMLDivElement>(null);
  useEffect(() => {
    fileDragDepth.current = 0;
    setDraggingFiles(false);
  }, [draftKey, attachmentsDisabled]);
  useLayoutEffect(() => {
    if (currentDraftKey.current === draftKey) return;
    const previousKey = currentDraftKey.current;
    drafts.current.set(previousKey, currentDraft.current);
    const firstWorkspace =
      previousKey === "workspace:unselected" &&
      draftKey.startsWith("workspace:") &&
      draftKey !== previousKey;
    const createdThread =
      previousKey.startsWith("workspace:") && draftKey.startsWith("thread:") && submitting.current;
    const existing = drafts.current.get(draftKey);
    const transferring =
      (firstWorkspace || createdThread) &&
      (hasDraft(currentDraft.current) || attachmentTarget.current?.key === previousKey);
    if (transferring && existing && hasDraft(existing)) {
      const alternates = alternateDrafts.current.get(draftKey) || [];
      alternates.push(existing);
      alternateDrafts.current.set(draftKey, alternates);
    }
    const next = transferring ? currentDraft.current : existing || { text: "", attachments: [] };
    if (firstWorkspace || createdThread) {
      submissions.current.transfer(previousKey, draftKey);
      drafts.current.delete(previousKey);
      if (attachmentTarget.current?.key === previousKey) attachmentTarget.current.key = draftKey;
    }
    currentDraftKey.current = draftKey;
    currentDraft.current = next;
    setText(next.text);
    setAttachments(next.attachments);
    setAlternateCount(alternateDrafts.current.get(draftKey)?.length || 0);
    setAttachmentError("");
    setPreview(null);
  }, [draftKey]);
  const settleSubmission = (id: string, accepted: boolean) => {
    const key = submissions.current.settle(id, accepted);
    if (!key) return;
    drafts.current.delete(key);
    if (currentDraftKey.current === key) {
      currentDraft.current = { text: "", attachments: [] };
      setText("");
      setAttachments([]);
      setAttachmentError("");
    }
  };
  useEffect(() => {
    for (const [id, accepted] of submissionReceipts) settleSubmission(id, accepted);
  }, [submissionReceipts]);
  useEffect(() => {
    const element = wrapper.current;
    const parent = element?.closest<HTMLElement>(".chat-main");
    if (!element || !parent) return;
    const measure = () =>
      parent.style.setProperty("--composer-height", `${element.getBoundingClientRect().height}px`);
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => {
      observer.disconnect();
      parent.style.removeProperty("--composer-height");
    };
  }, []);
  useLayoutEffect(() => {
    resizeComposerInput(area.current);
  }, [text]);
  useEffect(() => {
    const element = area.current;
    if (!element) return;
    const resize = () => resizeComposerInput(element);
    let width = -1;
    const observer = new ResizeObserver(([entry]) => {
      if (!entry || entry.contentRect.width === width) return;
      width = entry.contentRect.width;
      resize();
    });
    observer.observe(element);
    window.addEventListener("resize", resize);
    return () => {
      observer.disconnect();
      window.removeEventListener("resize", resize);
    };
  }, []);
  useEffect(() => {
    if (!preview) return;
    const close = (event: KeyboardEvent) => event.key === "Escape" && setPreview(null);
    addEventListener("keydown", close);
    return () => removeEventListener("keydown", close);
  }, [preview]);
  useEffect(() => {
    if (
      restoreDraft &&
      restoreDraft.id !== restoredDraftId.current &&
      !addingFiles &&
      draftKey === `thread:${restoreDraft.threadId}`
    ) {
      restoredDraftId.current = restoreDraft.id;
      if (restoreDraft.submissionId && submissionReceipts.get(restoreDraft.submissionId)) return;
      const current = currentDraft.current;
      const same =
        current.text === restoreDraft.text &&
        current.attachments.length === restoreDraft.attachments.length &&
        current.attachments.every((item, index) => item.id === restoreDraft.attachments[index].id);
      if (!same && hasDraft(current)) {
        const key = currentDraftKey.current;
        const alternates = alternateDrafts.current.get(key) || [];
        if (restoreDraft.preserveCurrent) {
          alternates.push({
            text: restoreDraft.text,
            attachments: restoreDraft.attachments,
            submissionId: restoreDraft.submissionId,
          });
          alternateDrafts.current.set(key, alternates);
          setAlternateCount(alternates.length);
          return;
        }
        alternates.push(current);
        alternateDrafts.current.set(key, alternates);
        setAlternateCount(alternates.length);
      }
      currentDraft.current = { text: restoreDraft.text, attachments: restoreDraft.attachments };
      submissions.current.edit(currentDraftKey.current);
      if (restoreDraft.submissionId)
        submissions.current.restore(currentDraftKey.current, restoreDraft.submissionId);
      setText(restoreDraft.text);
      setAttachments(restoreDraft.attachments);
      area.current?.focus();
    }
  }, [restoreDraft, addingFiles, draftKey, submissionReceipts]);
  const switchDraft = () => {
    const key = currentDraftKey.current;
    const alternates = alternateDrafts.current.get(key);
    if (!alternates?.length || adding.current || submitting.current) return;
    const next = alternates.shift()!;
    if (hasDraft(currentDraft.current)) alternates.push(currentDraft.current);
    if (!alternates.length) alternateDrafts.current.delete(key);
    setAlternateCount(alternates.length);
    currentDraft.current = next;
    submissions.current.edit(key);
    if (next.submissionId) submissions.current.restore(key, next.submissionId);
    setText(next.text);
    setAttachments(next.attachments);
    setAttachmentError("");
    setPreview(null);
    area.current?.focus();
  };
  const submit = async () => {
    if (
      (!text.trim() && !attachments.length) ||
      running ||
      sending ||
      disabled ||
      submitting.current ||
      adding.current ||
      composing.current
    )
      return;
    submitting.current = true;
    const submissionId = submissions.current.begin(currentDraftKey.current);
    try {
      if (await send(text.trim(), attachments, submissionId)) settleSubmission(submissionId, true);
    } catch (error) {
      setAttachmentError(
        error instanceof Error ? error.message : "发送失败，草稿已保留",
      );
    } finally {
      submitting.current = false;
    }
  };
  const addFiles = async (files: FileList | File[] | null) => {
    if (!files || adding.current) return;
    adding.current = true;
    const target = { key: currentDraftKey.current };
    attachmentTarget.current = target;
    setAddingFiles(true);
    setAttachmentError("");
    try {
      const { maxFiles, maxFileBytes, maxTotalBytes } = uploadLimit;
      const remaining = Math.max(0, maxFiles - attachments.length);
      if (files.length > remaining) setAttachmentError(`最多选择${maxFiles} attachments`);
      const next: ComposerAttachment[] = [];
      let totalSize = attachments.reduce((sum, attachment) => sum + attachment.size, 0);
      for (const file of Array.from(files).slice(0, remaining)) {
        if (file.size > maxFileBytes) {
          setAttachmentError(
             `${file.name} 超过单文件上限 ${uploadSizeLabel(maxFileBytes)}，大文件请从文件面板上传。`,
          );
          continue;
        }
        if (totalSize + file.size > maxTotalBytes) {
          setAttachmentError(
            `本次附件总大小超过 ${uploadSizeLabel(maxTotalBytes)}，请分批上传或从文件面板添加。`,
          );
          continue;
        }
        const kind = fileKind(file);
        totalSize += file.size;
        next.push({
          id: crypto.randomUUID(),
          name: file.name,
          mime:
            file.type ||
            (kind === "image"
              ? "image/png"
              : kind === "audio"
                ? "audio/*"
                : kind === "text"
                  ? "text/plain"
                  : "application/octet-stream"),
          kind,
          data: await asDataUrl(file),
          size: file.size,
        });
      }
      submissions.current.edit(target.key);
      if (currentDraftKey.current === target.key) {
        setAttachments((old) => [...old, ...next].slice(0, maxFiles));
      } else {
        const saved = drafts.current.get(target.key) || { text: "", attachments: [] };
        drafts.current.set(target.key, {
          ...saved,
          attachments: [...saved.attachments, ...next].slice(0, maxFiles),
        });
      }
      if (input.current) input.current.value = "";
    } catch (error) {
      setAttachmentError(error instanceof Error ? error.message : "无法读取附件");
    } finally {
      attachmentTarget.current = null;
      adding.current = false;
      setAddingFiles(false);
    }
  };
  const paste = (event: React.ClipboardEvent<HTMLTextAreaElement>) => {
    const files = Array.from(event.clipboardData.items)
      .filter((item) => item.kind === "file")
      .map((item) => item.getAsFile())
      .filter((file): file is File => Boolean(file));
    if (!files.length) return;
    event.preventDefault();
    if (!attachmentsDisabled) void addFiles(files);
  };
  const workspacePath = workspace.replaceAll("\\", "/");
  const workspaceParts = workspacePath.split("/").filter(Boolean);
  const workspaceLabel =
    workspaceParts.length > 2 ? `…/${workspaceParts.slice(-2).join("/")}` : workspacePath;
  const selectedModel = models.find((item) => item.model === model || item.id === model);
  const contextPercent = threadUsage?.modelContextWindow
    ? Math.max(
        0,
        Math.min(100, (threadUsage.last.inputTokens / threadUsage.modelContextWindow) * 100),
      )
    : null;
  return (
    <>
      <div className="composer-wrap" ref={wrapper}>
        {pendingApprovals > 0 && (
          <button
            type="button"
            className="question-banner approval-banner"
            onClick={onReviewApproval}
          >
            <ShieldCheck />
            <span>
              {pendingApprovals === 1
                ? "需要批准后继续"
                : `${pendingApprovals} 项审批待处理`}
            </span>
            <b>审查</b>
          </button>
        )}
        {pendingQuestions > 0 && (
          <button type="button" className="question-banner" onClick={onAnswerQuestion}>
            <CircleHelp />
            <span>
              {blockingQuestion
                ? "需要你的回答才能继续"
                : `${pendingQuestions} 条来自 Codex 的提问`}
            </span>
            <b>回答 ↑</b>
          </button>
        )}
        <div className="composer-workspace">
          <button
            type="button"
            className={`workspace-trigger${workspace ? "" : " unselected"}`}
            disabled={addingFiles || sending}
            aria-label={workspace ? `Change working folder: ${workspace}` : "选择工作目录"}
            title={workspace || "选择工作目录"}
            onClick={onChooseWorkspace}
          >
            <FolderOpen aria-hidden="true" />
            <span className="workspace-trigger-label">文件夹</span>
            <span className="workspace-trigger-path">{workspaceLabel || "选择文件夹"}</span>
            <ChevronDown aria-hidden="true" />
          </button>
        </div>
        <div
          className={`composer${draggingFiles && !attachmentsDisabled ? " is-dragging-files" : ""}`}
          onDragEnter={(event) => {
            if (!event.dataTransfer.types.includes("Files")) return;
            event.preventDefault();
            if (attachmentsDisabled) return;
            fileDragDepth.current += 1;
            setDraggingFiles(true);
          }}
          onDragOver={(event) => {
            if (!event.dataTransfer.types.includes("Files")) return;
            event.preventDefault();
            event.dataTransfer.dropEffect = attachmentsDisabled ? "none" : "copy";
          }}
          onDragLeave={() => {
            fileDragDepth.current = Math.max(0, fileDragDepth.current - 1);
            if (!fileDragDepth.current) setDraggingFiles(false);
          }}
          onDrop={(event) => {
            if (!event.dataTransfer.types.includes("Files")) return;
            event.preventDefault();
            fileDragDepth.current = 0;
            setDraggingFiles(false);
            if (!attachmentsDisabled) void addFiles(Array.from(event.dataTransfer.files));
          }}
        >
          {draggingFiles && !attachmentsDisabled && (
            <div className="composer-drop-hint" role="status">
              <Paperclip aria-hidden="true" />
              拖放文件到此添加附件</div>
          )}
          {alternateCount > 0 && (
            <button
              type="button"
              className="composer-draft-switch"
              disabled={unavailable || running || addingFiles}
              onClick={switchDraft}
            >
              切换到已存草稿（{alternateCount}）
            </button>
          )}
          {attachments.length > 0 && (
            <div className="attachment-list">
              {attachments.map((attachment) => (
                <div className="attachment-chip" key={attachment.id}>
                  {attachment.kind === "image" ? (
                    <button
                      type="button"
                      className="attachment-preview-button"
                      aria-label={`View ${attachment.name}`}
                      onClick={() => setPreview(attachment)}
                    >
                      <img src={attachment.data} alt="" />
                    </button>
                  ) : (
                    <span>
                      <FileText />
                    </span>
                  )}
                  <div>
                    <b>{attachment.name}</b>
                    <small>
                      {kindLabel(attachment.kind)} ·{" "}
                      {Math.max(1, Math.round(attachment.size / 1024))} KB
                    </small>
                  </div>
                  <button
                    type="button"
                    className="attachment-remove"
                    aria-label={`Remove ${attachment.name}`}
                    onClick={() => {
                      submissions.current.edit(currentDraftKey.current);
                      setAttachments((old) => old.filter((item) => item.id !== attachment.id));
                    }}
                  >
                    <X />
                  </button>
                </div>
              ))}
            </div>
          )}
          {attachments.length > 0 && (
            <p className="attachment-location-hint">
              附件发送后会保存在「会话文件」中。</p>
          )}
          {attachmentError && <div className="attachment-error">{attachmentError}</div>}
          {permissionError && (
            <div className="attachment-error" role="alert">
              {permissionError}
            </div>
          )}
          <textarea
            ref={area}
            value={text}
            disabled={unavailable || running}
            rows={1}
            placeholder={
              disabled
                ? "正在连接 Codex 以开始…"
                : queued
                  ? "排队等待中…"
                  : blockingQuestion
                    ? "回答上方问题以继续…"
                    : running
                      ? "Codex 正在工作…"
                      : mode === "plan"
                        ? "描述你想规划的内容…"
                        : "让 Codex 帮你编写代码"
            }
            onPaste={paste}
            onChange={(event) => {
              submissions.current.edit(currentDraftKey.current);
              setText(event.target.value);
            }}
            onCompositionStart={() => {
              composing.current = true;
            }}
            onCompositionEnd={() => {
              composing.current = false;
            }}
            onKeyDown={(event) => {
              if (composing.current || event.nativeEvent.isComposing || event.keyCode === 229)
                return;
              if (
                event.key === "Enter" &&
                !event.shiftKey &&
                !matchMedia(MOBILE_LAYOUT_QUERY).matches
              ) {
                event.preventDefault();
                submit();
              }
            }}
          />
          <div className="composer-toolbar">
            <div className="composer-tools">
              <input
                ref={input}
                className="attachment-input"
                type="file"
                multiple
                disabled={attachmentsDisabled}
                onChange={(event) => addFiles(event.target.files)}
              />
              <button
                className="attach-button"
                type="button"
                disabled={attachmentsDisabled}
                aria-label="添加附件"
                title="为此对话添加附件"
                onClick={() => input.current?.click()}
              >
                <Paperclip />
              </button>
              <ModelPicker
                models={models}
                model={model}
                effort={effort}
                onModel={onModel}
                onEffort={onEffort}
                disabled={unavailable || running}
              />
              <EffortPicker
                model={selectedModel}
                effort={effort}
                disabled={unavailable || running}
                onEffort={onEffort}
              />
              <button
                type="button"
                className={`mode-toggle ${mode}`}
                disabled={unavailable || running}
                aria-label={
                  mode === "plan" ? "当前为计划模式：切换为代码模式" : "当前为代码模式：切换为计划模式"
                }
                aria-pressed={mode === "plan"}
                title={
                  mode === "plan"
                    ? "先探索项目并规划，再动手修改"
                    : "直接动手完成任务"
                }
                onClick={() => onMode(mode === "plan" ? "default" : "plan")}
              >
                {mode === "plan" ? <ClipboardList /> : <Code2 />}
                <span>{mode === "plan" ? "Plan" : "Code"}</span>
              </button>
              <PermissionPicker
                permission={permission}
                disabled={unavailable}
                onPermission={onPermission}
              />
            </div>
            <div className="composer-actions">
              {(contextPercent != null || compaction) && (
                <div
                  className={`context-indicator ${compaction?.status || ""}`}
                  tabIndex={0}
                  aria-label="上下文窗口占用"
                >
                  <span
                    style={{ "--context-used": `${contextPercent || 0}%` } as React.CSSProperties}
                  >
                    <i />
                  </span>
                  <div className="context-tooltip">
                    <b>
                      {compaction?.status === "running" ? "正在压缩上下文…" : "上下文窗口"}
                    </b>
                    {contextPercent != null && threadUsage?.modelContextWindow ? (
                      <>
                        <strong>
                          已用 {contextPercent.toFixed(0)}%（剩余 {(100 - contextPercent).toFixed(0)}%）
                        </strong>
                        <em>
                          {compactNumber(threadUsage.last.inputTokens)} / {compactNumber(threadUsage.modelContextWindow)} Token
                        </em>
                      </>
                    ) : (
                      <em>用量将在下一轮回复后显示</em>
                    )}
                    {compaction?.status === "completed" && (
                      <small>
                        上下文已压缩{compaction.at ? ` · ${new Date(compaction.at).toLocaleTimeString()}` : ""}
                      </small>
                    )}
                  </div>
                </div>
              )}
              <button
                className={`send ${running ? "stop" : ""}`}
                aria-label={running ? "停止" : sending ? "Sending" : "发送"}
                disabled={
                  !running &&
                  (sending || disabled || addingFiles || (!text.trim() && !attachments.length))
                }
                onClick={running ? stop : submit}
              >
                {running ? <Square /> : sending ? <LoaderCircle /> : <ArrowUp />}
              </button>
            </div>
          </div>
        </div>
        {empty && !unavailable && !running && !text && !attachments.length && (
          <div className="starter-prompts">
            {suggestions.map(([Icon, label, prompt]) => (
              <button
                key={label}
                type="button"
                onClick={() => {
                  submissions.current.edit(currentDraftKey.current);
                  setText(prompt);
                  area.current?.focus();
                }}
              >
                <Icon />
                {label}
              </button>
            ))}
          </div>
        )}
        <div className="composer-hint">
          Codex 也可能出错，提交前请审查变更。</div>
      </div>
      {preview && (
        <div
          className="image-lightbox"
          role="dialog"
          aria-label={preview.name}
          onMouseDown={(event) => event.target === event.currentTarget && setPreview(null)}
        >
          <button type="button" aria-label="关闭图片预览" onClick={() => setPreview(null)}>
            <X />
          </button>
          <img src={preview.data} alt={preview.name} />
        </div>
      )}
    </>
  );
}
