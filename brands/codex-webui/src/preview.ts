import {
  officeFormat,
  OFFICE_BYTES,
  IMAGE_BYTES,
  TEXT_BYTES,
  type OfficeFormat,
} from "../server/preview-limits";
import { cachedImage, storeImage } from "./chat-images";
import type { OfficeModel } from "./office/model";

export type WorkspaceFile = {
  path: string;
  content?: string;
  revision?: string;
  size: number;
  previewable: boolean;
  kind?: "text" | "image" | "binary" | "office";
  mime?: string;
  reason?: string;
  source?: Blob | string;
  office?: OfficeModel;
  retry?: boolean;
  ask?: boolean;
};
export type Progress = {
  stage: "Receiving" | "Reading text" | "Preparing image" | "Preparing Office preview";
  size: number;
  loaded: number;
};

function parseOffice(bytes: Uint8Array<ArrayBuffer>, format: OfficeFormat, signal: AbortSignal) {
  return new Promise<OfficeModel>((resolve, reject) => {
    signal.throwIfAborted();
    const worker = new Worker(new URL("./office/office.worker.ts", import.meta.url), {
      type: "module",
    });
    const cleanup = () => {
      window.clearTimeout(timer);
      signal.removeEventListener("abort", abort);
      worker.terminate();
    };
    const abort = () => {
      cleanup();
      reject(signal.reason);
    };
    const timer = window.setTimeout(() => {
      cleanup();
      reject(new Error("Preview timed out. Download this file to view all content."));
    }, 12000);
    signal.addEventListener("abort", abort, { once: true });
    worker.onmessage = ({ data }) => {
      cleanup();
      if (data.error) reject(new Error(data.error));
      else resolve(data.model);
    };
    worker.onerror = () => {
      cleanup();
      reject(new Error("Could not load the preview engine."));
    };
    worker.postMessage({ bytes, format }, [bytes.buffer]);
  });
}
export async function readBytes(
  response: Response,
  size: number,
  signal: AbortSignal,
  progress: (p: Progress) => void,
) {
  const reader = response.body?.getReader();
  const bytes = new Uint8Array(size);
  let loaded = 0,
    last = 0;
  progress({ stage: "Receiving", size, loaded });
  if (reader) {
    try {
      while (true) {
        signal.throwIfAborted();
        const { done, value } = await reader.read();
        if (done) break;
        if (loaded + value.byteLength > size)
          throw new Error("File changed during transfer. Reopen it to retry.");
        bytes.set(value, loaded);
        loaded += value.byteLength;
        const now = performance.now();
        if (now - last >= 90 || loaded === size) {
          last = now;
          progress({ stage: "Receiving", size, loaded });
        }
      }
    } finally {
      await reader.cancel().catch(() => {});
    }
  }
  if (loaded !== size) throw new Error("Incomplete transfer. Reopen the file to try again.");
  return bytes;
}

// Page-local LRU. The API checks scope and file version on every reopen.
type CachedPreview = { file: WorkspaceFile; tag?: string; original?: Blob | string };
const previews = new Map<string, CachedPreview>();
function remember(key: string, entry: CachedPreview) {
  previews.delete(key);
  previews.set(key, entry);
  let count = 0,
    bytes = 0,
    documents = 0;
  for (const [id, { file }] of [...previews].reverse()) {
    if (count >= 5 || bytes + file.size > 20 * 1024 * 1024 || (file.office && documents >= 3)) {
      previews.delete(id);
      continue;
    }
    count++;
    bytes += file.size;
    if (file.office) documents++;
  }
}

export type Transfer = { downloadOnly?: boolean; blob?: Blob };

export async function loadPreview(
  path: string,
  endpoint: string,
  read: (path: string) => Promise<WorkspaceFile>,
  demo: boolean,
  signal: AbortSignal,
  progress: (p: Progress) => void,
  confirmed: boolean,
  transfer: Transfer,
): Promise<WorkspaceFile> {
  const key = (demo ? "demo:" : "live:") + endpoint;
  const format = officeFormat(path);
  // Ask for metadata only until the reader explicitly chooses Preview.
  const officeDetails = !!format && !confirmed;
  const cached = previews.get(key);
  const reuse = (entry: CachedPreview) => {
    remember(key, entry);
    if (officeDetails) {
      const { path, size, kind, source } = entry.file;
      return { path, size, kind, source, ask: true, previewable: false };
    }
    return entry.file;
  };
  let tag: string | undefined;
  let original: Blob | string | undefined;
  const complete = (file: WorkspaceFile) => {
    signal.throwIfAborted();
    if (demo || tag) remember(key, { file, tag, original });
    return file;
  };
  let meta: WorkspaceFile, response: Response;
  if (demo) {
    meta = await read(path);
    signal.throwIfAborted();
    original = meta.source;
    if (cached && original && cached.original === original) return reuse(cached);
    if (meta.previewable && officeDetails) {
      if (typeof meta.source === "string" && !meta.size) {
        // Bundled demo files are URLs, unlike local uploads which already have a size.
        if (meta.source.startsWith("data:")) {
          const payload = meta.source.slice(meta.source.indexOf(",") + 1);
          meta = { ...meta, size: atob(payload).length };
        } else {
          const header = await fetch(meta.source, { method: "HEAD", signal });
          if (!header.ok) throw new Error("Demo file unavailable.");
          meta = { ...meta, size: Number(header.headers.get("content-length")) };
        }
      }
      return { ...meta, previewable: false, ask: true };
    }
    if (!meta.source || !meta.previewable) return meta;
    if (typeof meta.source === "string") {
      response = await fetch(meta.source, { signal });
      if (!response.ok) throw new Error("Demo file unavailable.");
      // Static hosts can use chunked transfer for the three bundled samples.
      if (!response.headers.has("content-length") || response.headers.has("content-encoding")) {
        const sample = await response.blob();
        response = new Response(sample);
        meta = { ...meta, size: sample.size };
      } else meta = { ...meta, size: Number(response.headers.get("content-length")) };
    } else response = new Response(meta.source);
  } else {
    const url = officeDetails ? endpoint + "&autoBytes=0" : endpoint;
    const image = cachedImage(endpoint);
    const validator = image?.tag ?? cached?.tag;
    response = await fetch(url, {
      signal,
      priority: "high",
      cache: "no-store",
      headers: validator ? { "If-None-Match": validator } : undefined,
    });
    if (response.status === 304 && image) {
      const { blob, tag } = image;
      if (blob.size > IMAGE_BYTES)
        return {
          path,
          kind: "image",
          size: blob.size,
          previewable: false,
          reason: "Image exceeds the preview limit.",
        };
      storeImage(endpoint, blob, tag);
      transfer.blob = blob;
      return {
        path,
        kind: "image",
        size: blob.size,
        mime: blob.type,
        previewable: true,
        source: blob,
      };
    }
    if (response.status === 304 && cached) return reuse(cached);
    tag = response.headers.get("ETag") ?? undefined;
    if (response.ok || response.status === 404) previews.delete(key);
    const kind = response.headers.get("X-Preview-Kind");
    if (!kind || !response.ok) {
      const result = await response.json();
      if (!response.ok || result.error) throw new Error(result.error || "Preview unavailable");
      return { ...result, path };
    }
    if (kind !== "text" && kind !== "image" && kind !== "office")
      throw new Error("Unknown preview format.");
    const length =
      response.headers.get("X-Preview-Bytes") ?? response.headers.get("Content-Length");
    if (length === null) throw new Error("Preview size unavailable.");
    meta = {
      path,
      kind,
      size: Number(length),
      mime: response.headers.get("content-type") || undefined,
      previewable: true,
    };
  }
  const { size, kind } = meta;
  const limit = kind === "office" ? OFFICE_BYTES : kind === "image" ? IMAGE_BYTES : TEXT_BYTES;
  if (!Number.isSafeInteger(size) || size < 0 || size > limit) {
    await response.body?.cancel();
    return { ...meta, previewable: false, reason: "File exceeds the preview limit." };
  }
  try {
    const bytes = await readBytes(response, size, signal, progress);
    signal.throwIfAborted();
    // Save the exact bytes before the worker takes ownership of its ArrayBuffer.
    transfer.blob = new Blob([bytes], { type: meta.mime || "application/octet-stream" });
    if (transfer.downloadOnly) return { ...meta, source: transfer.blob, previewable: false };
    if (kind === "office" && format) {
      meta.source = transfer.blob;
      progress({ stage: "Preparing Office preview", size, loaded: size });
      return complete({ ...meta, office: await parseOffice(bytes, format, signal) });
    }
    if (kind === "image") {
      progress({ stage: "Preparing image", size, loaded: size });
      if (!demo) {
        storeImage(endpoint, transfer.blob, tag);
        return { ...meta, source: transfer.blob };
      }
      return complete({ ...meta, source: transfer.blob });
    }
    if (kind !== "text") throw new Error("Unsupported preview format.");
    progress({ stage: "Reading text", size, loaded: size });
    if (bytes.includes(0))
      return { ...meta, previewable: false, reason: "Binary content cannot be previewed as text" };
    let content: string;
    try {
      content = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(bytes);
    } catch {
      return {
        ...meta,
        previewable: false,
        reason: "This file is not valid UTF-8. Download it to edit in its original encoding.",
      };
    }
    // Match WorkspaceFs revisions byte-for-byte, including a UTF-8 BOM. HTTP LAN origins lack SubtleCrypto.
    const digest = crypto.subtle
      ? new Uint8Array(await crypto.subtle.digest("SHA-256", bytes))
      : (await import("@noble/hashes/sha2.js")).sha256(bytes);
    const revision = Array.from(digest, (n) => n.toString(16).padStart(2, "0")).join("");
    return complete({ ...meta, content, revision, source: transfer.blob });
  } catch (error) {
    signal.throwIfAborted();
    return {
      ...meta,
      previewable: false,
      retry: true,
      reason: error instanceof Error ? error.message : "Unable to preview this file.",
    };
  }
}
