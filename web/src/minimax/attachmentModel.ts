export interface PendingAttachment {
  id: string;
  fileName: string;
  mimeType: string;
  size: number;
  /** 图片本地预览与 data_url 发送用 */
  dataUrl?: string;
  /** 非图片文件已暂存到运行时可见磁盘路径 */
  stagedPath?: string;
  uploading?: boolean;
}

const EXT_MIME: Record<string, string> = {
  txt: "text/plain", md: "text/markdown", markdown: "text/markdown", csv: "text/csv",
  json: "application/json", pdf: "application/pdf", html: "text/html", htm: "text/html",
  zip: "application/zip", gz: "application/gzip", tar: "application/x-tar",
  doc: "application/msword", docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  xls: "application/vnd.ms-excel", xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  ppt: "application/vnd.ms-powerpoint", pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", gif: "image/gif", webp: "image/webp", bmp: "image/bmp", svg: "image/svg+xml",
  mp3: "audio/mpeg", mp4: "video/mp4", wav: "audio/wav",
};

export function extensionOf(name: string): string {
  const base = name.replace(/\\/g, "/").split("/").pop() || name;
  const i = base.lastIndexOf(".");
  return i > 0 ? base.slice(i + 1).toLowerCase() : "";
}

export function guessMimeType(name: string, browserType?: string): string {
  if (browserType && browserType.trim()) return browserType.trim();
  return EXT_MIME[extensionOf(name)] || "application/octet-stream";
}

export function isImageMime(mime: string, name = ""): boolean {
  if (mime.toLowerCase().startsWith("image/")) return true;
  const ext = extensionOf(name);
  return ext === "png" || ext === "jpg" || ext === "jpeg" || ext === "gif" || ext === "webp" || ext === "bmp";
}

export function formatFileSize(bytes?: number): string {
  if (!bytes || bytes <= 0) return "0 B";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(bytes < 10240 ? 1 : 0)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

export function attachmentTypeLabel(name: string): string {
  const ext = extensionOf(name);
  return ext ? ext.slice(0, 6).toUpperCase() : "FILE";
}

export function arrayBufferToBase64(buf: ArrayBuffer): string {
  const bytes = new Uint8Array(buf);
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode.apply(null, Array.from(bytes.subarray(i, i + chunk)));
  }
  return btoa(binary);
}

export function attachmentsToUpstreamPayload(list: PendingAttachment[]): Record<string, unknown>[] | undefined {
  if (!list || list.length === 0) return undefined;
  const ready = list.filter((a) => !a.uploading && (a.stagedPath || a.dataUrl));
  if (ready.length === 0) return undefined;
  return ready.map((a) => {
    const image = isImageMime(a.mimeType, a.fileName);
    if (a.stagedPath) {
      return {
        meta: { file_name: a.fileName, mime_type: a.mimeType, size_bytes: a.size, attachment_type: image ? "image" : "file" },
        local: { file_path: a.stagedPath },
      };
    }
    return {
      meta: { file_name: a.fileName, mime_type: a.mimeType, size_bytes: a.size, attachment_type: image ? "image" : "file" },
      local: { data_url: a.dataUrl },
    };
  });
}
