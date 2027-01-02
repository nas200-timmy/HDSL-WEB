import {
  ArrowLeft,
  Check,
  ChevronDown,
  ChevronRight,
  Download,
  Eye,
  FileCode2,
  FileText,
  Presentation,
  Sheet,
  FilePlus2,
  Folder,
  FolderOpen,
  LoaderCircle,
  Maximize2,
  MessageSquare,
  Minimize2,
  PanelRight,
  Pencil,
  Save,
  Search,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import {
  memo,
  lazy,
  Suspense,
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useRef,
  useState,
  type Ref,
} from "react";
import { useDialogFocus } from "../hooks/useDialogFocus";
import { diskText, editorText, lineEnding, previewBlocks } from "../file-text";
import { WorkspaceEditor } from "./WorkspaceEditor";

export type FileGuard = { protect: () => boolean };
import type { FileEntry, FileScope } from "../types";
import { uploadSizeLabel, type UploadLimit } from "../../server/upload-limits";

import { BackgroundTasks } from "./BackgroundTasks";
import { startTask, type TaskHandle } from "../background";
import { loadPreview, type Progress, type Transfer, type WorkspaceFile } from "../preview";
const OfficePreview = lazy(() =>
  import("./OfficePreview").catch(() => ({
    default: () => (
      <div className="preview-unavailable" role="alert">
        Office 查看器加载失败，请下载原文件或刷新重试。</div>
    ),
  })),
);
const fileSize = (value: number) =>
  value >= 1024 * 1024
    ? `${(value / 1024 / 1024).toFixed(1)} MiB`
    : value >= 1024
      ? `${(value / 1024).toFixed(1)} KiB`
      : `${value} bytes`;

type UploadProgress = {
  name: string;
  size: number;
  index: number;
  total: number;
  loaded: number | null;
};

const TextPreview = memo(function TextPreview({ text, size }: { text: string; size: number }) {
  const blocks = previewBlocks(text, size);
  if (!blocks) return <pre className="large-text-preview">{text}</pre>;
  return (
    <pre className="file-lines">
      {blocks.map((block) => (
        <span
          key={block.first}
          data-numbers={block.numbers}
          style={{
            minHeight: `${block.lines}lh`,
            containIntrinsicBlockSize: `auto ${block.lines}lh`,
          }}
        >
          {block.text}
        </span>
      ))}
    </pre>
  );
});

const Tree = memo(function Tree({
  path,
  load,
  openFile,
  selectDirectory,
  selectedPath,
  busy,
  refresh,
}: {
  path: string;
  load: (path: string) => Promise<FileEntry[]>;
  openFile: (path: string) => void;
  selectDirectory: (path: string) => void;
  selectedPath: string;
  busy: boolean;
  refresh: number;
}) {
  const [entries, setEntries] = useState<FileEntry[]>([]);
  const [open, setOpen] = useState(path === "");
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    if (path && selectedPath.startsWith(`${path}/`)) setOpen(true);
  }, [path, selectedPath]);
  useEffect(() => {
    let live = true;
    if (open) {
      setLoading(true);
      setError("");
      load(path)
        .then((value) => {
          if (live) setEntries(value);
        })
        .catch((reason) => {
          if (live) setError(reason instanceof Error ? reason.message : String(reason));
        })
        .finally(() => {
          if (live) setLoading(false);
        });
    }
    return () => {
      live = false;
    };
  }, [open, path, load, refresh]);
  const toggle = () => {
    selectDirectory(path);
    setOpen((value) => !value);
  };
  if (path && !open)
    return (
      <button className="tree-row folder" disabled={busy} onClick={toggle}>
        <ChevronRight />
        <Folder /> <span>{path.split("/").pop()}</span>
      </button>
    );
  return (
    <div className={path ? "tree-branch" : ""}>
      {path && (
        <button className="tree-row folder" disabled={busy} onClick={toggle}>
          <ChevronDown />
          <FolderOpen /> <span>{path.split("/").pop()}</span>
        </button>
      )}
      {loading ? (
        <p className="file-tree-status" role="status">
          正在加载文件…</p>
      ) : error ? (
        <p className="file-tree-status error" role="alert">
          {error}
        </p>
      ) : (
        <>
          {entries.map((entry) =>
            entry.type === "directory" ? (
              <Tree
                key={entry.path}
                path={entry.path}
                load={load}
                openFile={openFile}
                selectDirectory={selectDirectory}
                selectedPath={selectedPath}
                busy={busy}
                refresh={refresh}
              />
            ) : (
              <button
                className={`tree-row file${entry.path === selectedPath ? " selected" : ""}`}
                key={entry.path}
                disabled={busy}
                aria-current={entry.path === selectedPath ? "true" : undefined}
                title={entry.path}
                onClick={() => openFile(entry.path)}
              >
                <span className="tree-indent" />
                <FileCode2 /> <span>{entry.name}</span>
              </button>
            ),
          )}
          {!entries.length && (
            <p className="file-tree-status">
              {path ? "空文件夹" : "还没有文件，上传文件即可开始。"}
            </p>
          )}
        </>
      )}
    </div>
  );
});

function saveOriginal(path: string, blob: Blob) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = path.split("/").pop() || "download";
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 30000);
}

function PendingFile({
  path,
  progress,
  cancel,
  downloading,
  download,
}: {
  path: string;
  progress: Progress | null;
  cancel: () => void;
  downloading: boolean;
  download: () => void;
}) {
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const timer = window.setTimeout(() => setVisible(true), 450);
    return () => window.clearTimeout(timer);
  }, []);
  if (!visible) return null;
  const receiving = progress?.stage === "Receiving" && progress.size > 0;
  return (
    <div className="pending-file">
      <div className="pending-row">
        <LoaderCircle className="pending-spinner" aria-hidden="true" />
        <span role="status" title={path}>
          {downloading ? "Downloading " : ""}
          {path.split("/").pop()}
        </span>
        {progress && !downloading && (
          <button type="button" title="下载文件" aria-label="下载文件" onClick={download}>
            <Download />
          </button>
        )}
        <button
          type="button"
          aria-label={downloading ? "取消下载" : "取消预览"}
          title="取消"
          onClick={cancel}
        >
          <X />
        </button>
      </div>
      {receiving && (
        <div className="inline-transfer">
          <progress aria-label="文件传输" max={progress.size} value={progress.loaded} />
          <div className="preview-bytes">
            <span>
              {fileSize(progress.loaded)} / {fileSize(progress.size)}
            </span>
            <b>{Math.floor((100 * progress.loaded) / progress.size)}%</b>
          </div>
        </div>
      )}
    </div>
  );
}

function PreviewChoice({
  file,
  download,
  preview,
  loading,
  downloading,
  progress,
  cancel,
  switchToDownload,
}: {
  file: WorkspaceFile;
  download: string;
  preview: () => void;
  loading: boolean;
  downloading: boolean;
  progress: Progress | null;
  cancel: () => void;
  switchToDownload: () => void;
}) {
  const name = file.path.split("/").pop();
  const ext = name?.split(".").pop()?.toLowerCase();
  const [Icon, type] =
    ext === "xlsx"
      ? ([Sheet, "Excel 工作簿"] as const)
      : ext === "pptx"
        ? ([Presentation, "PowerPoint 演示文稿"] as const)
        : ext === "docx"
          ? ([FileText, "Word 文档"] as const)
          : ([FileCode2, file.kind === "image" ? "Image" : "文本文件"] as const);
  const receiving = progress?.stage === "Receiving" && progress.size > 0;
  const percent = receiving ? Math.floor((progress.loaded * 100) / progress.size) : null;
  const label = downloading ? "Downloading" : receiving ? "正在加载预览" : "正在准备预览";
  return (
    <div className="preview-choice">
      <Icon className="preview-choice-icon" aria-hidden="true" />
      <h3>{name}</h3>
      <small>
        {type} · {fileSize(file.size)}
      </small>
      <div className="file-options">
        {downloading ? (
          <button className="file-primary" type="button" disabled>
            <Download />
            Downloading…
          </button>
        ) : (
          <a
            className="file-primary"
            href={download}
            download={name}
            onClick={(event) => {
              if (!loading) return;
              if (progress && !file.source) {
                event.preventDefault();
                switchToDownload();
              } else cancel();
            }}
          >
            <Download />
            下载</a>
        )}
        {loading && (
          <div className="inline-transfer">
            <progress
              aria-label={label}
              max={progress?.size || 1}
              value={receiving ? progress.loaded : undefined}
            />
            <div className="preview-bytes">
              <span role="status">{label}…</span>
              {percent !== null && <b>{percent}%</b>}
            </div>
          </div>
        )}
        <button className="file-secondary" type="button" onClick={loading ? cancel : preview}>
          {loading ? (
            <>
              <X />
              取消</>
          ) : (
            <>
              <Eye />
              预览</>
          )}
        </button>
      </div>
    </div>
  );
}

export function FileDrawer({
  ref,
  demo,
  suspended,
  detached,
  scope,
  onScopeChange,
  chooseWorkspace,
  sessionRoot,
  close,
  load,
  search,
  read,
  write,
  upload,
  uploadLimit,
  create,
  remove,
  basePath = "/",
  workspace = "",
  workspaceToken = "",
  threadId,
  initialPath = "",
  onSaved,
}: {
  ref: Ref<FileGuard>;
  demo: boolean;
  suspended: boolean;
  detached: boolean;
  scope: FileScope;
  onScopeChange: (scope: FileScope) => void;
  chooseWorkspace: () => void;
  sessionRoot: string;
  close: () => void;
  load: (path: string) => Promise<FileEntry[]>;
  read: (path: string) => Promise<WorkspaceFile>;
  write: (path: string, content: string, revision?: string) => Promise<WorkspaceFile>;
  upload: (
    directory: string,
    file: File,
    onProgress: (loaded: number) => void,
    signal: AbortSignal,
  ) => Promise<void>;
  uploadLimit: UploadLimit;
  create: (directory: string, name: string) => Promise<WorkspaceFile>;
  remove: (path: string) => Promise<{ path: string }>;
  basePath?: string;
  workspace?: string;
  workspaceToken?: string;
  threadId?: string;
  search: (query: string) => Promise<{ entries: FileEntry[]; truncated: boolean }>;
  initialPath?: string;
  onSaved?: (path: string, before: string, after: string) => void;
}) {
  const [file, setFile] = useState<WorkspaceFile | null>(null);
  const [previewFullscreen, setPreviewFullscreen] = useState(false);
  const [fileError, setFileError] = useState("");
  const [query, setQuery] = useState("");
  const [directory, setDirectory] = useState("");
  const [refresh, setRefresh] = useState(0);
  const [selectedPath, setSelectedPath] = useState("");
  const [loadingPath, setLoadingPath] = useState("");
  const openingRef = useRef<AbortController | null>(null);
  const [progress, setProgress] = useState<Progress | null>(null);
  const currentTask = useRef<TaskHandle | null>(null);
  const transferRef = useRef<Transfer>({});
  const [downloading, setDownloading] = useState(false);
  const cancelPreview = useCallback(() => {
    openingRef.current?.abort();
    openingRef.current = null;
    transferRef.current = {};
    setLoadingPath("");
    setSelectedPath(file?.ask ? file.path : "");
    setProgress(null);
    setDownloading(false);
  }, [file]);
  useEffect(
    () => () => {
      openingRef.current?.abort();
      openingRef.current = null;
      initialOpenedRef.current = "";
    },
    [],
  );
  const initialOpenedRef = useRef("");
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState("");
  const [saving, setSaving] = useState(false);
  const [saved, setSaved] = useState(false);
  const [uploadProgress, setUploadProgress] = useState<UploadProgress | null>(null);
  const uploading = uploadProgress !== null;
  const [notice, setNotice] = useState<{ text: string; error: boolean } | null>(null);
  const [interactionNotice, setInteractionNotice] = useState("");
  const uploadInput = useRef<HTMLInputElement>(null);
  const [creating, setCreating] = useState(false);
  const [newName, setNewName] = useState("");
  const [creatingFile, setCreatingFile] = useState(false);
  const [searchResult, setSearchResult] = useState<{
    entries: FileEntry[];
    truncated: boolean;
  } | null>(null);
  const [searchError, setSearchError] = useState("");
  const [searching, setSearching] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [deleting, setDeleting] = useState(false);
  useEffect(() => {
    if (!notice || notice.error) return;
    const timer = window.setTimeout(() => setNotice(null), 2200);
    return () => window.clearTimeout(timer);
  }, [notice]);
  useEffect(() => {
    if (!file) setPreviewFullscreen(false);
  }, [file]);
  const dialog = useRef<HTMLElement>(null);
  const editVersion = useRef(0);
  const baseline = useMemo(() => editorText(file?.content ?? ""), [file]);
  const ending = useMemo(() => lineEnding(file?.content ?? ""), [file]);
  const [blobUrl, setBlobUrl] = useState("");
  useEffect(() => {
    if (!(file?.source instanceof Blob)) return;
    const url = URL.createObjectURL(file.source);
    setBlobUrl(url);
    return () => {
      URL.revokeObjectURL(url);
      setBlobUrl("");
    };
  }, [file?.source]);
  const downloadDraft = () =>
    saveOriginal(
      file?.path || "draft.txt",
      new Blob([diskText(draft, ending)], { type: "text/plain;charset=utf-8" }),
    );
  const dirty = editing && draft !== baseline;
  const dirtyRef = useRef(dirty);
  dirtyRef.current = dirty;
  const busyRef = useRef(false);
  busyRef.current = saving || uploading || creatingFile || deleting;
  useImperativeHandle(
    ref,
    () => ({
      protect: () => dirtyRef.current || busyRef.current,
    }),
    [],
  );
  const mayDiscard = useCallback(
    () => !busyRef.current && (!dirtyRef.current || window.confirm("放弃未保存的修改吗？")),
    [],
  );
  const requestClose = useCallback(() => {
    if (!mayDiscard()) return false;
    close();
    return true;
  }, [mayDiscard, close]);
  useDialogFocus(
    dialog,
    () => {
      if (loadingPath) cancelPreview();
      else if (previewFullscreen) setPreviewFullscreen(false);
      else if (confirmDelete) setConfirmDelete(false);
      else if (creating) setCreating(false);
      else requestClose();
    },
    suspended,
  );
  useEffect(() => {
    const handler = (event: Event) => {
      if (!requestClose()) {
        event.preventDefault();
        setInteractionNotice(
          busyRef.current
            ? "请先完成文件操作，再打开待处理的请求。"
            : "该请求仍在对话中等待处理。",
        );
      }
    };
    const beforeWorkspaceChange = (event: Event) => {
      if (!mayDiscard()) {
        event.preventDefault();
        setInteractionNotice(
          busyRef.current
            ? "请完成当前文件操作后再切换对话。"
            : "The current conversation is still open.",
        );
      } else if (openingRef.current) cancelPreview();
    };
    window.addEventListener("codex:open-interaction", handler);
    window.addEventListener("codex:before-workspace-change", beforeWorkspaceChange);
    return () => {
      window.removeEventListener("codex:open-interaction", handler);
      window.removeEventListener("codex:before-workspace-change", beforeWorkspaceChange);
    };
  }, [requestClose, mayDiscard, cancelPreview]);
  const fileScope = `&${new URLSearchParams({ scope, ...(threadId ? { threadId } : { workspaceToken }) })}`;
  const downloadUrl = (path: string) =>
    (basePath === "/" ? "" : basePath) +
    "/api/files/download?path=" +
    encodeURIComponent(path) +
    fileScope;
  const downloadHref =
    file?.source instanceof Blob
      ? blobUrl
      : (file?.source ??
        (demo
          ? "data:text/plain;charset=utf-8," + encodeURIComponent(file?.content || "")
          : downloadUrl(file?.path || "")));
  const switchToDownload = () => {
    currentTask.current?.update({ kind: "download", stage: "Downloading" });
    const transfer = transferRef.current;
    if (transfer.blob) {
      currentTask.current?.finish("done", "已交给浏览器");
      saveOriginal(loadingPath, transfer.blob);
      cancelPreview();
    } else {
      transfer.downloadOnly = true;
      setDownloading(true);
    }
  };
  const session = scope === "thread";
  const scopeLabel = session ? "会话文件" : "项目文件";
  const rootPath = session ? sessionRoot : workspace;
  const destination = `${scopeLabel}${directory ? ` / ${directory}` : ""}`;
  const navigationLocked = saving || uploading || creatingFile || deleting || downloading;
  const busy = navigationLocked || Boolean(loadingPath);
  const changeScope = (next: FileScope) => {
    if (next === scope || (next === "thread" ? !threadId : !workspace) || !mayDiscard()) return;
    onScopeChange(next);
    window.requestAnimationFrame(() =>
      document
        .getElementById(next === "thread" ? "session-files-tab" : "project-files-tab")
        ?.focus(),
    );
  };
  useEffect(() => {
    const handler = (event: BeforeUnloadEvent) => {
      if (dirtyRef.current || saving) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    window.addEventListener("beforeunload", handler);
    return () => window.removeEventListener("beforeunload", handler);
  }, [saving]);
  useEffect(() => {
    let live = true;
    if (!query.trim()) {
      setSearchResult(null);
      setSearching(false);
      return;
    }
    setSearching(true);
    setSearchError("");
    const timer = window.setTimeout(() => {
      void search(query)
        .then((result) => {
          if (live) setSearchResult(result);
        })
        .catch((error) => {
          if (live) setSearchError(String(error));
        })
        .finally(() => {
          if (live) setSearching(false);
        });
    }, 300);
    return () => {
      live = false;
      window.clearTimeout(timer);
    };
  }, [query, search, refresh]);
  const openFile = useCallback(
    async (path: string, confirmed = false) => {
      if (!mayDiscard()) return;
      openingRef.current?.abort();
      const controller = new AbortController();
      openingRef.current = controller;
      const task = startTask({
        name: path.split("/").pop() || path,
        kind: "preview",
        stage: "正在打开文件",
        cancel: () => {
          if (openingRef.current === controller) cancelPreview();
        },
      });
      currentTask.current = task;
      controller.signal.addEventListener(
        "abort",
        () =>
          task.finish(controller.signal.reason?.name === "TimeoutError" ? "failed" : "cancelled"),
        { once: true },
      );
      const transfer: Transfer = {};
      transferRef.current = transfer;
      setDownloading(false);
      setFile((current) => (confirmed && current?.ask && current.path === path ? current : null));
      setProgress(null);
      setSelectedPath(path);
      setLoadingPath(path);
      setEditing(false);
      setFileError("");
      setConfirmDelete(false);
      setDraft("");
      const timer = window.setTimeout(
        () =>
          controller.abort(new DOMException("预览超时，请重试。", "TimeoutError")),
        95000,
      );
      try {
        const url =
          (basePath === "/" ? "" : basePath) +
          "/api/files/preview?path=" +
          encodeURIComponent(path) +
          fileScope;
        const next = await loadPreview(
          path,
          url,
          read,
          demo,
          controller.signal,
          (p) => {
            task.update({
              stage: transfer.downloadOnly ? "Downloading" : p.stage,
              loaded: p.loaded,
              total: p.size,
            });
            if (openingRef.current === controller) setProgress(p);
          },
          confirmed,
          transfer,
        );
        if (openingRef.current !== controller) return;
        controller.signal.throwIfAborted();
        task.finish(
          next.retry ? "failed" : "done",
          transfer.downloadOnly
            ? "已交给浏览器"
            : next.ask
              ? "文件详情"
              : next.previewable
                ? "预览已就绪"
                : "无法预览",
        );
        if (transfer.downloadOnly && transfer.blob) {
          saveOriginal(path, transfer.blob);
          setFile((current) => (current?.ask ? { ...next, ask: true } : null));
          setSelectedPath((current) => (confirmed ? current : ""));
          return;
        }
        setFile(next);
        setDirectory(path.includes("/") ? path.slice(0, path.lastIndexOf("/")) : "");
        setDraft(editorText(next.content || ""));
        setSaved(false);
      } catch (error) {
        task.finish("failed");
        if (openingRef.current !== controller) return;
        setFileError(error instanceof Error ? error.message : String(error));
      } finally {
        window.clearTimeout(timer);
        if (openingRef.current === controller) {
          currentTask.current = null;
          openingRef.current = null;
          transferRef.current = {};
          setLoadingPath("");
          setDownloading(false);
          setProgress(null);
        }
      }
    },
    [read, mayDiscard, demo, fileScope, basePath, cancelPreview],
  );
  useEffect(() => {
    if (!initialPath) {
      initialOpenedRef.current = "";
      return;
    }
    if (initialPath !== initialOpenedRef.current) {
      initialOpenedRef.current = initialPath;
      void openFile(initialPath);
    }
  }, [initialPath, openFile]);
  const save = async (stayOpen = false) => {
    if (!file?.previewable || busyRef.current || !dirty) return;
    busyRef.current = true;
    setSaving(true);
    setFileError("");
    try {
      const before = file.content || "";
      const version = editVersion.current;
      const next = await write(file.path, diskText(draft, ending), file.revision);
      setFile(next);
      // The acknowledgement belongs to the submitted snapshot, never to later keystrokes.
      if (editVersion.current === version) {
        if (!stayOpen) setEditing(false);
        setSaved(true);
      } else {
        setSaved(false);
        setNotice({
          text: "已保存较早版本，最新修改仍未保存。",
          error: false,
        });
      }
      onSaved?.(file.path, before, next.content || "");
      window.setTimeout(() => setSaved(false), 1400);
    } catch (error) {
      setFileError(error instanceof Error ? error.message : String(error));
    } finally {
      setSaving(false);
    }
  };
  const uploadFiles = async (selected: FileList | null) => {
    if (!selected?.length) return;
    const { maxFiles, maxFileBytes, maxTotalBytes } = uploadLimit;
    const files = Array.from(selected);
    if (uploadInput.current) uploadInput.current.value = "";
    if (files.length > maxFiles) {
      setNotice({ text: `最多选择${maxFiles} files per upload`, error: true });
      return;
    }
    if (files.reduce((sum, next) => sum + next.size, 0) > maxTotalBytes) {
      setNotice({ text: `单次上传超出${uploadSizeLabel(maxTotalBytes)}`, error: true });
      return;
    }
    setNotice(null);
    let completed = 0;
    const errors: string[] = [];
    for (const [index, next] of files.entries()) {
      if (next.size > maxFileBytes) {
        errors.push(`${next.name}: exceeds ${uploadSizeLabel(maxFileBytes)}`);
        continue;
      }
      const progress = { name: next.name, size: next.size, index: index + 1, total: files.length };
      setUploadProgress({ ...progress, loaded: null });
      const controller = new AbortController();
      const task = startTask({
        name: next.name,
        kind: "upload",
        stage: "Uploading",
        total: next.size,
        cancel: demo ? undefined : () => controller.abort(),
      });
      try {
        await upload(
          directory,
          next,
          (loaded) => {
            task.update({
              loaded,
              ...(loaded === next.size ? { cancel: undefined, stage: "等待服务器连接" } : {}),
            });
            setUploadProgress({ ...progress, loaded });
          },
          controller.signal,
        );
        task.finish("done", "Uploaded");
        completed++;
      } catch (error) {
        task.finish(controller.signal.aborted ? "cancelled" : "failed");
        if (controller.signal.aborted) {
          errors.push(next.name + ": 已取消上传");
          break;
        }
        errors.push(`${next.name}: ${error instanceof Error ? error.message : String(error)}`);
      }
    }
    setUploadProgress(null);
    if (completed) setRefresh((value) => value + 1);
    setNotice({
      text: errors.length
        ? `已上传 ${completed} 个 · ${errors.join("；")}`
        : `已上传 ${completed} 个文件到 ${destination}`,
      error: errors.length > 0,
    });
  };
  const createNewFile = async () => {
    const name = newName.trim();
    if (!name || !mayDiscard()) return;
    setCreatingFile(true);
    setNotice(null);
    setFileError("");
    try {
      const next = await create(directory, name);
      setRefresh((value) => value + 1);
      setCreating(false);
      setNewName("");
      setFile(next);
      setSelectedPath(next.path);
      setDraft(editorText(next.content || ""));
      setEditing(false);
      setConfirmDelete(false);
      setNotice({ text: `${next.path} created`, error: false });
    } catch (error) {
      setNotice({ text: error instanceof Error ? error.message : String(error), error: true });
    } finally {
      setCreatingFile(false);
    }
  };
  const deleteCurrentFile = async () => {
    if (!file) return;
    const removedPath = file.path;
    setDeleting(true);
    setFileError("");
    try {
      await remove(removedPath);
      setFile(null);
      setSelectedPath("");
      setEditing(false);
      setConfirmDelete(false);
      setRefresh((value) => value + 1);
      setNotice({ text: `${removedPath} deleted`, error: false });
    } catch (error) {
      setFileError(error instanceof Error ? error.message : String(error));
    } finally {
      setDeleting(false);
    }
  };
  const uploaded = uploadProgress?.loaded ?? 0;
  const waitingForServer = uploadProgress !== null && uploadProgress.loaded === uploadProgress.size;
  const uploadPercent = waitingForServer
    ? 100
    : Math.floor((100 * uploaded) / (uploadProgress?.size || 1));
  return (
    <div
      className="drawer-layer"
      onMouseDown={(event) => event.target === event.currentTarget && requestClose()}
    >
      <section
        ref={dialog}
        role="dialog"
        aria-modal="true"
        aria-label="文件"
        onKeyDownCapture={(event) => {
          if (!editing || event.nativeEvent.isComposing || event.altKey || event.shiftKey) return;
          if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "s") {
            event.preventDefault();
            if (!event.repeat) void save(true);
          }
        }}
        tabIndex={-1}
        className={`file-drawer scope-${scope} ${file || fileError || loadingPath ? "previewing" : ""}${previewFullscreen ? " preview-fullscreen" : ""}`}
      >
        <header>
          <button
            className="mobile-back icon-button"
            aria-label="返回"
            onClick={() => {
              if (!mayDiscard()) return;
              if (loadingPath) {
                cancelPreview();
                return;
              }
              if (file || fileError) {
                setEditing(false);
                setFile(null);
                setFileError("");
                setSelectedPath("");
              } else close();
            }}
          >
            <ArrowLeft />
          </button>
          <div>
            <span>{scopeLabel}</span>
            <b>{file?.ask ? "打开文件" : file ? file.path.split("/").pop() : "文件"}</b>
          </div>
          <nav
            className="file-scope-switch"
            role="tablist"
            aria-label="文件位置"
            onKeyDown={(event) => {
              if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
              event.preventDefault();
              changeScope(
                event.key === "Home"
                  ? "workspace"
                  : event.key === "End"
                    ? "thread"
                    : session
                      ? "workspace"
                      : "thread",
              );
            }}
          >
            <button
              id="project-files-tab"
              role="tab"
              tabIndex={session ? -1 : 0}
              aria-selected={!session}
              aria-controls="file-browser-panel"
              disabled={navigationLocked || !workspace}
              title={
                workspace
                  ? "源代码与项目资源"
                  : "项目目录暂不可用"
              }
              onClick={() => changeScope("workspace")}
            >
              <FolderOpen />
              <span>项目文件</span>
            </button>
            <button
              id="session-files-tab"
              role="tab"
              tabIndex={session ? 0 : -1}
              aria-selected={session}
              aria-controls="file-browser-panel"
              disabled={navigationLocked || !threadId}
              title={
                threadId
                  ? "此对话的附件与生成的文件"
                  : "发送一条消息开始会话"
              }
              onClick={() => changeScope("thread")}
            >
              <MessageSquare />
              <span>会话文件</span>
            </button>
          </nav>
          <div className="file-header-end">
            <BackgroundTasks compact />
            <button
              className="icon-button"
              data-dialog-focus
              aria-label="关闭文件面板"
              onClick={requestClose}
            >
              <X />
            </button>
          </div>
        </header>
        {detached && (
          <div className="file-interaction-notice" role="status">
            <span>
              此对话已在别处关闭，你打开的文件仍保留在原位置。</span>
            {editing && (
              <button type="button" onClick={downloadDraft}>
                下载草稿</button>
            )}
          </div>
        )}
        {interactionNotice && (
          <div className="file-interaction-notice" role="status">
            <span>{interactionNotice}</span>
            <button
              type="button"
              aria-label="关闭提示"
              onClick={() => setInteractionNotice("")}
            >
              <X />
            </button>
          </div>
        )}
        <div
          id="file-browser-panel"
          role="tabpanel"
          aria-labelledby={session ? "session-files-tab" : "project-files-tab"}
          className="files-body"
        >
          <div className="tree-pane">
            <div className="file-scope-summary">
              <span className="file-scope-icon">
                {session ? <MessageSquare /> : <FolderOpen />}
              </span>
              <div>
                <b>
                  {session
                    ? "此对话"
                    : workspace.replaceAll("\\", "/").split("/").pop() || "Project"}
                </b>
                <p>
                  {session ? "附件与生成文件" : "源代码与项目资源"}
                </p>
              </div>
            </div>
            <details className="file-storage-location">
              <summary>存储位置</summary>
              <code>{rootPath}</code>
            </details>
            <button
              className="file-choose-workspace"
              type="button"
              disabled={busy}
              onClick={chooseWorkspace}
            >
              浏览其他文件夹</button>
            <div className="file-controls">
              <label className="search">
                <Search />
                <input
                  value={query}
                  onChange={(event) => setQuery(event.target.value)}
                  placeholder={session ? "搜索会话文件" : "搜索项目文件"}
                />
              </label>
            </div>
            <div className="file-location-bar">
              <button
                className="workspace-name"
                disabled={busy}
                title={`返回${scopeLabel}`}
                onClick={() => setDirectory("")}
              >
                <FolderOpen />
                <span>{directory || (session ? "会话根目录" : "项目根目录")}</span>
              </button>
              <div className="file-tree-actions">
                <button
                  disabled={busy}
                  aria-label="新建文件"
                  onClick={() => setCreating((value) => !value)}
                >
                  <FilePlus2 />
                  <span>新建</span>
                </button>
                <input
                  ref={uploadInput}
                  className="attachment-input"
                  type="file"
                  multiple
                  disabled={busy}
                  onChange={(event) => void uploadFiles(event.target.files)}
                />
                <button
                  className="upload-button"
                  disabled={busy}
                  title={`上传到${destination}`}
                  aria-label={`上传文件到${destination}`}
                  onClick={() => uploadInput.current?.click()}
                >
                  <Upload />
                  <span>{uploading ? "Uploading…" : "上传"}</span>
                </button>
              </div>
            </div>
            <div className="file-upload-target">
              <Upload />
              <span>
                上传到<b>{destination}</b>
              </span>
            </div>
            {uploadProgress && (
              <div className="file-upload-progress">
                <div className="file-upload-progress-row">
                  <b title={uploadProgress.name}>{uploadProgress.name}</b>
                  {uploadProgress.total > 1 && (
                    <span>
                      文件{uploadProgress.index} of {uploadProgress.total}
                    </span>
                  )}
                </div>
                <progress
                  value={uploadPercent}
                  max={100}
                  aria-label={`上传进度：${uploadProgress.name}`}
                />
                <div className="file-upload-progress-row">
                  <span>
                    {fileSize(uploaded)} / {fileSize(uploadProgress.size)}
                  </span>
                  <span>{uploadPercent}%</span>
                </div>
                {waitingForServer && <span role="status">等待服务器保存…</span>}
              </div>
            )}
            {creating && (
              <form
                className="new-file-form"
                onSubmit={(event) => {
                  event.preventDefault();
                  void createNewFile();
                }}
              >
                <FilePlus2 />
                <input
                  autoFocus
                  value={newName}
                  onChange={(event) => setNewName(event.target.value)}
                  placeholder="filename.ext"
                />
                <button
                  type="button"
                  aria-label="取消新建文件"
                  onClick={() => {
                    setCreating(false);
                    setNewName("");
                  }}
                >
                  <X />
                </button>
                <button
                  className="primary"
                  type="submit"
                  disabled={creatingFile || !newName.trim()}
                >
                  {creatingFile ? "Creating…" : "Create"}
                </button>
              </form>
            )}
            {notice && (
              <div
                className={`upload-notice ${notice.error ? "error" : ""}`}
                role={notice.error ? "alert" : "status"}
              >
                {notice.text}
              </div>
            )}
            {query.trim() ? (
              <div className="file-search-results">
                {searching ? (
                  <p>Searching…</p>
                ) : searchError ? (
                  <p role="alert">{searchError}</p>
                ) : (
                  <>
                    {searchResult?.entries.map((entry) => (
                      <button
                        className="tree-row file"
                        key={entry.path}
                        title={entry.path}
                        disabled={navigationLocked}
                        onClick={() => void openFile(entry.path)}
                      >
                        <FileCode2 />
                        <span>{entry.path}</span>
                      </button>
                    ))}
                    {!searchResult?.entries.length && <p>没有匹配的文件</p>}
                    {searchResult?.truncated && (
                      <p>
                        搜索数量已达上限，请使用更具体的文件名或浏览文件夹。</p>
                    )}
                  </>
                )}
              </div>
            ) : (
              <Tree
                path=""
                load={load}
                openFile={openFile}
                selectDirectory={setDirectory}
                selectedPath={selectedPath}
                busy={navigationLocked}
                refresh={refresh}
              />
            )}
          </div>
          <div className="preview-pane" aria-busy={Boolean(loadingPath)}>
            {file ? (
              <>
                <div className={file.ask ? "preview-head choice-head" : "preview-head"}>
                  {file.ask ? (
                    <span title={file.path}>
                      <FolderOpen />
                      <b>{directory || (session ? "会话根目录" : "项目根目录")}</b>
                    </span>
                  ) : (
                    <span title={file.path}>
                      <FileCode2 />
                      <b>{file.path}</b>
                      <small className="file-bytes" title={file.size + " bytes"}>
                        {fileSize(file.size)}
                      </small>
                    </span>
                  )}
                  <div className="preview-actions">
                    {!file.ask && (
                      <button
                        type="button"
                        aria-label={
                          previewFullscreen ? "退出全屏预览" : "全屏预览"
                        }
                        aria-pressed={previewFullscreen}
                        title={
                          previewFullscreen
                            ? "退出全屏预览（Esc）"
                            : "全屏预览"
                        }
                        onClick={() => setPreviewFullscreen((value) => !value)}
                      >
                        {previewFullscreen ? <Minimize2 /> : <Maximize2 />}
                        <span>{previewFullscreen ? "退出全屏" : "全屏"}</span>
                      </button>
                    )}
                    {file.previewable && (
                      <a
                        className="download-file"
                        href={downloadHref}
                        download={file.path.split("/").pop()}
                        aria-label="下载文件"
                        title="下载文件"
                      >
                        <Download />
                        <span>下载</span>
                      </a>
                    )}
                    {file.previewable && file.kind === "text" && ending === null && (
                      <span title="下载后编辑，避免转换混合换行符">
                        混合换行符 · 只读</span>
                    )}
                    {file.previewable &&
                      file.kind === "text" &&
                      ending !== null &&
                      (editing ? (
                        <>
                          <button
                            disabled={saving}
                            onClick={() => {
                              if (!mayDiscard()) return;
                              setEditing(false);
                              setDraft(baseline);
                            }}
                          >
                            取消</button>
                          <button
                            className="primary"
                            disabled={busy || !dirty}
                            onClick={() => void save()}
                            title="保存（Ctrl / ⌘ S）"
                          >
                            <Save />
                            {saving ? "Saving…" : "保存"}
                          </button>
                        </>
                      ) : (
                        <button disabled={busy || confirmDelete} onClick={() => setEditing(true)}>
                          {saved ? <Check /> : <Pencil />}
                          {saved ? "Saved" : "编辑"}
                        </button>
                      ))}
                    <button
                      className="danger"
                      disabled={busy || editing}
                      aria-label="删除文件"
                      title="删除文件"
                      onClick={() => setConfirmDelete(true)}
                    >
                      <Trash2 />
                      <span>删除</span>
                    </button>
                  </div>
                </div>
                {confirmDelete && (
                  <div className="delete-confirm">
                    <span>
                      删除<b>{file.path.split("/").pop()}</b>，此操作不可撤销。
                    </span>
                    <div>
                      <button onClick={() => setConfirmDelete(false)}>取消</button>
                      <button
                        className="danger"
                        disabled={deleting}
                        onClick={() => void deleteCurrentFile()}
                      >
                        {deleting ? "Deleting…" : "删除"}
                      </button>
                    </div>
                  </div>
                )}
                {fileError && (
                  <div className="file-preview-error" role="alert">
                    <span>{fileError}</span>
                    {dirty && !detached && (
                      <button type="button" onClick={downloadDraft}>
                        <Download /> 下载草稿</button>
                    )}
                  </div>
                )}
                {file.ask ? (
                  <PreviewChoice
                    file={file}
                    loading={Boolean(loadingPath)}
                    progress={progress}
                    downloading={downloading}
                    cancel={cancelPreview}
                    switchToDownload={switchToDownload}
                    download={downloadHref}
                    preview={() => void openFile(file.path, true)}
                  />
                ) : file.office ? (
                  <Suspense
                    fallback={
                      <div className="preview-empty" role="status">
                        正在准备查看器…</div>
                    }
                  >
                    <OfficePreview model={file.office} />
                  </Suspense>
                ) : file.previewable && file.kind === "image" ? (
                  <div className="workspace-image-preview">
                    <a
                      href={
                        blobUrl && /^image\/(?:jpeg|png|webp|gif|avif|bmp)$/.test(file.mime ?? "")
                          ? blobUrl
                          : `${basePath === "/" ? "" : basePath}/api/files/raw?path=${encodeURIComponent(file.path)}${fileScope}`
                      }
                      target="_blank"
                      rel="noreferrer"
                    >
                      {blobUrl && (
                        <img src={blobUrl} decoding="async" alt={file.path.split("/").pop()} />
                      )}
                    </a>
                    <small>
                      {file.mime} · {fileSize(file.size)}
                    </small>
                  </div>
                ) : file.previewable ? (
                  editing ? (
                    <WorkspaceEditor
                      key={file.path}
                      path={file.path}
                      bytes={file.size}
                      draft={draft}
                      ending={ending}
                      dirty={dirty}
                      saving={saving}
                      saved={saved}
                      onChange={(value) => {
                        editVersion.current++;
                        setSaved(false);
                        setDraft(value);
                      }}
                    />
                  ) : (
                    <TextPreview text={baseline} size={file.size} />
                  )
                ) : (
                  <div className="preview-unavailable">
                    <FileCode2 />
                    <b>无法预览</b>
                    <p>{file.reason}</p>
                    {file.retry && (
                      <button
                        className="preview-retry"
                        onClick={() => void openFile(file.path, true)}
                      >
                        重试预览</button>
                    )}
                    <a
                      className="preview-download"
                      href={downloadHref}
                      download={file.path.split("/").pop()}
                      aria-label="下载文件"
                      title="下载文件"
                    >
                      <Download />
                      <span>下载文件</span>
                    </a>
                    <small>
                      {file.size.toLocaleString("en-US")} 字节 · {scopeLabel}
                    </small>
                  </div>
                )}
              </>
            ) : loadingPath ? (
              <PendingFile
                key={loadingPath}
                path={loadingPath}
                progress={progress}
                downloading={downloading}
                download={switchToDownload}
                cancel={cancelPreview}
              />
            ) : fileError ? (
              <div className="preview-unavailable error">
                <FileCode2 />
                <b>无法打开文件</b>
                <p>{fileError}</p>
                {selectedPath && !demo && (
                  <a
                    className="preview-download"
                    href={downloadUrl(selectedPath)}
                    download={selectedPath.split("/").pop()}
                  >
                    <Download />
                    下载文件</a>
                )}
                {selectedPath && (
                  <button
                    className="preview-retry"
                    onClick={() => void openFile(selectedPath, true)}
                  >
                    重试预览</button>
                )}
              </div>
            ) : (
              <div className="preview-empty">
                <PanelRight />
                <b>{scopeLabel}</b>
                <p>
                  {session
                    ? "打开附件或本对话生成的文件。"
                    : "选择要预览或编辑的项目文件。"}
                </p>
              </div>
            )}
          </div>
        </div>
      </section>
    </div>
  );
}
