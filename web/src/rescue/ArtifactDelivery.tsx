import { useEffect, useMemo, useRef, useState } from "react";
import { rescueApi, type PresentedArtifact } from "./rescueApi";
import { Markdown } from "../pages/chat/Markdown";
import {
  buildInteractivePreviewHtml,
  buildStaticPreviewHtml,
  extractLocalAssetRefs,
  type HtmlAsset,
} from "./htmlSandbox";

/** 从 present 工具 result JSON 中提取已交付文件列表（兼容对象/字符串形式）。 */
export function presentedFromToolResult(result: unknown): PresentedArtifact[] {
  const obj = (typeof result === "string" ? safeJsonParse(result) : result) as
    | { presented?: unknown; files?: unknown }
    | undefined;
  if (!obj || typeof obj !== "object" || obj.presented !== true || !Array.isArray(obj.files)) return [];
  return obj.files.filter((f): f is PresentedArtifact => !!f && typeof f === "object" && typeof (f as PresentedArtifact).path === "string");
}

function safeJsonParse(s: string): unknown {
  try { return JSON.parse(s); } catch { return undefined; }
}

export function artifactUrls(sessionId: string | undefined, path: string): { downloadUrl: string; rawUrl: string } {
  const base = `/api/rescue/artifact-file?sessionId=${encodeURIComponent(sessionId ?? "")}&path=${encodeURIComponent(path)}`;
  return { downloadUrl: `${base}&download=1`, rawUrl: base };
}

function formatBytes(size?: number): string {
  if (size === undefined || size < 0) return "";
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  return `${(size / (1024 * 1024)).toFixed(1)} MB`;
}

export function downloadHrefOf(file: PresentedArtifact, sessionId?: string): string {
  return file.downloadUrl || artifactUrls(sessionId, file.path).downloadUrl;
}

function normalizeItem(file: PresentedArtifact, sessionId?: string): PresentedArtifact {
  const fallbackName = file.path.split("/").pop() || file.path;
  return {
    ...file,
    name: file.name || fallbackName,
    isHtml: file.isHtml ?? /\.html?$/i.test(file.path),
    downloadUrl: downloadHrefOf(file, sessionId),
  };
}

/** present 工具对应的交付卡片列表：每个文件一张卡片（说明 + 预览 + 下载）。 */
export function PresentedArtifactCards({
  files,
  sessionId,
  onPreview,
}: {
  files: PresentedArtifact[];
  sessionId?: string;
  onPreview: (file: PresentedArtifact) => void;
}) {
  if (files.length === 0) return null;
  return (
    <div className="rw-presented-cards">
      {files.map((raw) => {
        const f = normalizeItem(raw, sessionId);
        const canPreview = f.isHtml || /\.(md|txt|json|css|js|csv|log|xml)$/i.test(f.name ?? f.path);
        return (
          <div key={f.path} className="rw-presented-card">
            <div className="rw-presented-card-main">
              <div className="rw-presented-card-name">{f.name}</div>
              {f.description ? <div className="rw-presented-card-desc">{f.description}</div> : null}
              <div className="rw-presented-card-meta">
                <span className="rw-mono">{f.path}</span>
                {f.size !== undefined ? ` · ${formatBytes(f.size)}` : ""}
              </div>
            </div>
            <div className="rw-presented-card-actions">
              {canPreview ? (
                <button type="button" className="btn btn-outline btn-sm" onClick={() => onPreview(f)}>预览</button>
              ) : null}
              <a className="btn btn-raised btn-sm" href={f.downloadUrl} download={f.name}>下载</a>
            </div>
          </div>
        );
      })}
    </div>
  );
}

/** 预览弹窗：HTML 走沙箱 iframe（默认静态零脚本档，可手动开启交互档）；Markdown/文本直接渲染。 */
export function ArtifactPreviewModal({
  file,
  sessionId,
  onClose,
}: {
  file: PresentedArtifact | null;
  sessionId?: string;
  onClose: () => void;
}) {
  const [mode, setMode] = useState<"static" | "interactive">("static");
  const [assets, setAssets] = useState<HtmlAsset[]>([]);
  const [textContent, setTextContent] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const iframeRef = useRef<HTMLIFrameElement>(null);

  const isHtml = !!file && (file.isHtml || /\.html?$/i.test(file.name ?? file.path));

  useEffect(() => {
    if (!file) return;
    setMode("static");
    setTextContent(null);
    setAssets([]);
    setError(null);
    setLoading(true);
    let alive = true;
    void rescueApi.artifactPreviewText(file.path, sessionId)
      .then((res) => {
        if (!alive) return;
        setTextContent(res.content);
        setLoading(false);
      })
      .catch((e) => {
        if (!alive) return;
        setError(e instanceof Error ? e.message : "读取文件失败");
        setLoading(false);
      });
    return () => { alive = false; };
  }, [file, sessionId]);

  const relDir = useMemo(() => {
    if (!file) return "";
    const idx = file.path.lastIndexOf("/");
    return idx < 0 ? "" : file.path.slice(0, idx + 1);
  }, [file]);

  // 交互档下由外层（受权限控制的一侧）预读同目录的相对 .js/.css，再打包给沙箱内替换引用。
  useEffect(() => {
    if (!file || !isHtml || mode !== "interactive" || textContent === null) return;
    const refs = extractLocalAssetRefs(textContent).slice(0, 16);
    if (refs.length === 0) { setAssets([]); return; }
    let alive = true;
    void Promise.all(refs.map(async (ref) => {
      try {
        const clean = ref.split(/[?#]/, 1)[0];
        const res = await rescueApi.artifactPreviewText(relDir + clean, sessionId);
        const kind = /\.css$/i.test(clean) ? "stylesheet" : "script";
        return { kind, reference: ref, text: res.content } as HtmlAsset;
      } catch {
        return null;
      }
    })).then((list) => {
      if (!alive) return;
      setAssets(list.filter((a): a is HtmlAsset => a !== null));
    });
    return () => { alive = false; };
  }, [file, isHtml, mode, textContent, relDir, sessionId]);

  const blobUrl = useMemo(() => {
    if (!isHtml || textContent === null) return undefined;
    const html = mode === "static"
      ? buildStaticPreviewHtml(textContent)
      : buildInteractivePreviewHtml(textContent, assets);
    const blob = new Blob([html], { type: "text/html;charset=utf-8" });
    return URL.createObjectURL(blob);
  }, [isHtml, textContent, mode, assets]);

  useEffect(() => {
    return () => { if (blobUrl) URL.revokeObjectURL(blobUrl); };
  }, [blobUrl]);

  if (!file) return null;
  const name = file.name || file.path.split("/").pop() || file.path;
  const href = downloadHrefOf(file, sessionId);
  const isMarkdown = /\.md$/i.test(name);

  return (
    <div className="rw-modal-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="rw-modal wide rw-artifact-preview-modal" role="dialog" aria-modal="true">
        <div className="rw-modal-head">
          <span title={file.path}>{name}</span>
          <div style={{ display: "flex", gap: 8, alignItems: "center" }}>
            <a className="btn btn-outline btn-sm" href={href} download={name}>下载</a>
            <button type="button" className="btn btn-text btn-sm" onClick={onClose}>关闭</button>
          </div>
        </div>
        <div className="rw-modal-body rw-artifact-preview-body">
          {isHtml && (
            <div className="rw-artifact-preview-bar">
              <div className="rw-artifact-mode-switch">
                <button
                  type="button"
                  className={`btn btn-sm ${mode === "static" ? "btn-raised" : "btn-text"}`}
                  onClick={() => setMode("static")}
                >静态预览（禁脚本）</button>
                <button
                  type="button"
                  className={`btn btn-sm ${mode === "interactive" ? "btn-raised" : "btn-text"}`}
                  onClick={() => setMode("interactive")}
                >交互预览（沙箱内运行脚本）</button>
              </div>
              <span className="rw-artifact-preview-tip">
                {mode === "static"
                  ? "已剥离脚本与外部链接，仅渲染样式与内嵌图片。"
                  : "脚本在隔离 iframe 内运行：无同源 Cookie 权限、禁网络连接；同目录相对 .js/.css 已打包载入。"}
              </span>
            </div>
          )}
          {loading && <div className="rw-empty-small">正在加载文件内容…</div>}
          {error && <div className="rw-notice-row is-error">{error}</div>}
          {!loading && !error && isHtml && blobUrl && (
            <iframe
              key={blobUrl}
              ref={iframeRef}
              title={name}
              className="rw-artifact-preview-frame"
              src={blobUrl}
              sandbox={mode === "static" ? "" : "allow-scripts"}
            />
          )}
          {!loading && !error && !isHtml && textContent !== null && (
            isMarkdown ? (
              <div className="rw-artifact-markdown"><Markdown content={textContent} /></div>
            ) : (
              <pre className="rw-pre">{textContent}</pre>
            )
          )}
        </div>
      </div>
    </div>
  );
}
