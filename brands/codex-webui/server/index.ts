import http from "node:http";
import crypto from "node:crypto";
import { createReadStream } from "node:fs";
import { pipeline } from "node:stream/promises";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { fileURLToPath } from "node:url";
import { codexHome, config, route } from "./config.js";
import { ensureWebInstructions } from "./web-instructions.js";
import { previewTag, UploadTooLargeError, WorkspaceFs } from "./filesystem.js";
import { CodexClient } from "./codex/client.js";
import { AttachmentStore } from "./attachments.js";
import { EventHub } from "./event-hub.js";
import { thumbnails } from "./thumbnails.js";
import { reportThumbnail, streamEvents } from "./event-stream.js";
import { CodexController } from "./controller.js";
import { WebUiSettings } from "./settings.js";
import { acceptedEncodings, fileHeaders, writeRequestError } from "./http-policy.js";
import { uploadSizeLabel } from "./upload-limits.js";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "..");
await ensureWebInstructions();
let workspaceFs = new WorkspaceFs(config.workspace, config.workspaceExplicit);
try {
  await workspaceFs.init();
} catch (error) {
  if (!config.workspaceExplicit) throw error;
  console.warn(`Ignoring invalid CODEX_WEB_DEFAULT_WORKSPACE (${config.workspace}):`, error);
  workspaceFs = new WorkspaceFs(os.homedir());
  await workspaceFs.init();
}
const attachmentStore = new AttachmentStore();
await attachmentStore.init();
const settings = new WebUiSettings();
await settings.init();
const codex = new CodexClient(workspaceFs.path);
const events = new EventHub();
const meta = () => ({
  workspace: workspaceFs.path,
  workspaceBase: workspaceFs.basePath,
  workspaceStart: workspaceFs.browseStart,
  workspaceSelected: workspaceFs.isSelected,
  sessionFilesRoot: attachmentStore.rootPath,
  // 面板补丁：告诉前端的是浏览器侧真实前缀（面板反代剥掉挂载后，路由前缀
  // 与公网前缀不再相同）；未设置时与上游一致（publicBasePath 为 null）。
  basePath: config.publicBasePath ?? config.basePath,
  codexVersion: codex.userAgent,
  uploadLimits: config.uploadLimits,
});
const controller = new CodexController(codex, workspaceFs, attachmentStore, events, meta, settings);
const vite = config.dev
  ? await (
      await import("vite")
    ).createServer({ root, server: { middlewareMode: true }, appType: "spa" })
  : null;
const mime: Record<string, string> = {
  ".html": "text/html",
  ".js": "text/javascript",
  ".css": "text/css",
  ".woff2": "font/woff2",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".gif": "image/gif",
  ".webp": "image/webp",
  ".bmp": "image/bmp",
  ".avif": "image/avif",
  ".ico": "image/x-icon",
  ".json": "application/json",
};
const generatedImagesRoot = path.join(codexHome, "generated_images");
const generatedImage = async (requested: string) => {
  if (!path.isAbsolute(requested)) throw new Error("Expected an absolute image path");
  const [rootPath, targetPath] = await Promise.all([
    fs.realpath(generatedImagesRoot),
    fs.realpath(requested),
  ]);
  const relative = path.relative(rootPath, targetPath);
  if (!relative || relative.startsWith("..") || path.isAbsolute(relative))
    throw new Error("Image is outside the generated images directory");
  const stat = await fs.stat(targetPath);
  if (!stat.isFile()) throw new Error("Not a file");
  return {
    path: targetPath,
    previewTag: previewTag(targetPath, stat),
    size: stat.size,
    name: path.basename(targetPath),
    mime: mime[path.extname(targetPath).toLowerCase()] || "application/octet-stream",
  };
};
// Resolve scope and permissions before comparing validators. Do not store private
// images in a shared cache or keep reading a file after its tab is gone.
async function sendFile(
  req: http.IncomingMessage,
  res: http.ServerResponse,
  file: { path: string; name: string; mime: string; size: number; previewTag: string },
  inline: boolean,
) {
  if (res.destroyed) return;
  if (inline && file.mime.startsWith("image/")) {
    const wantsThumb =
      process.env.CODEX_WEB_THUMBNAILS !== "0" && req.headers["x-web-thumbnail"] === "1";
    const thumbTag = file.previewTag.replace('W/"', 'W/"thumb-v1-');
    if (wantsThumb) res.setHeader("Vary", "X-Web-Thumbnail");
    if (wantsThumb && req.headers["if-none-match"] === thumbTag) {
      res.writeHead(304, {
        "Cache-Control": "private, no-store",
        ETag: thumbTag,
        "X-Thumbnail": "hit",
      });
      return res.end();
    }
    if (wantsThumb && req.headers["if-none-match"] !== file.previewTag) {
      const thumb = await thumbnails.get(
        file,
        (phase) => reportThumbnail(req, phase),
        () => res.destroyed,
      );
      if (res.destroyed) return;
      if (thumb) {
        res.writeHead(200, {
          ...fileHeaders(
            { name: "thumbnail.webp", size: thumb.data.length, mime: "image/webp" },
            true,
          ),
          ETag: thumbTag,
          "X-Thumbnail": thumb.status,
        });
        return res.end(thumb.data);
      }
    }
    res.setHeader("ETag", file.previewTag);
    if (req.headers["if-none-match"] === file.previewTag) {
      res.writeHead(304, { "Cache-Control": "private, no-store" });
      res.end();
      return;
    }
  }
  res.writeHead(200, fileHeaders(file, inline));
  if (!file.size) {
    res.end();
    return;
  }
  try {
    await pipeline(createReadStream(file.path, { end: file.size - 1 }), res);
  } catch {
    res.destroy();
  }
}
const expectedAuthorization = config.auth
  ? `Basic ${Buffer.from(`${config.auth.username}:${config.auth.password}`, "utf8").toString("base64")}`
  : null;
const authorized = (req: http.IncomingMessage) => {
  if (!expectedAuthorization) return true;
  const received = Buffer.from(req.headers.authorization || "", "utf8");
  const expected = Buffer.from(expectedAuthorization, "utf8");
  return received.length === expected.length && crypto.timingSafeEqual(received, expected);
};
const requireAuthorization = (res: http.ServerResponse) => {
  res.writeHead(401, {
    "Content-Type": "text/plain; charset=utf-8",
    "Cache-Control": "no-store",
    "WWW-Authenticate": 'Basic realm="Codex Web", charset="UTF-8"',
  });
  res.end("Authentication required");
};
const sendJson = (res: http.ServerResponse, status: number, body: any) => {
  const data = Buffer.from(JSON.stringify(body));
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": data.length,
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
  });
  res.end(data);
};
const readJson = async (req: http.IncomingMessage) => {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req.iterator({ destroyOnReturn: false })) {
    const data = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    size += data.length;
    if (size > config.maxActionBodyBytes) return undefined;
    chunks.push(data);
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
};
const rejectLargeAction = (res: http.ServerResponse) => {
  res.setHeader("Connection", "close");
  return sendJson(res, 413, {
    error: `Request body exceeds ${uploadSizeLabel(config.maxActionBodyBytes)}. Upload large files from the Files panel.`,
  });
};

let largeActions = 0;
let actionCount = 0;
let fileUploads = 0;
let previewStreams = 0;
const eventStreams = new Set<http.ServerResponse>();
const server = http.createServer(async (req, res) => {
  res.setHeader("X-Content-Type-Options", "nosniff");
  res.setHeader("Referrer-Policy", "same-origin");
  if (!authorized(req)) return requireAuthorization(res);
  let url: URL;
  try {
    url = new URL(req.url || "/", "http://localhost");
  } catch {
    res.writeHead(400);
    return res.end("Invalid URL");
  }
  const prefix = config.basePath === "/" ? "" : config.basePath;
  if (prefix && url.pathname === prefix) {
    res.writeHead(308, { Location: `${prefix}/${url.search}` });
    return res.end();
  }
  if (prefix && !url.pathname.startsWith(`${prefix}/`)) {
    res.writeHead(404);
    return res.end("Not found");
  }
  const localPath = url.pathname.slice(prefix.length) || "/";
  if (localPath === "/api/bootstrap" && req.method === "GET") {
    try {
      return sendJson(res, 200, await controller.bootstrap());
    } catch (error) {
      return sendJson(res, 503, {
        ready: false,
        stage: "error",
        runtime: controller.runtime(),
        error: error instanceof Error ? error.message : String(error),
        meta: { ...meta(), codexStatus: codex.status },
      });
    }
  }
  if (localPath === "/api/events/stream" && req.method === "GET") {
    eventStreams.add(res);
    res.once("close", () => eventStreams.delete(res));
    return streamEvents(req, res, events, url);
  }
  if (localPath === "/api/events" && req.method === "GET")
    return sendJson(
      res,
      200,
      events.read(
        Number(url.searchParams.get("cursor") || 0),
        url.searchParams.get("instance") || undefined,
      ),
    );
  if (localPath === "/api/runtime" && req.method === "GET")
    return sendJson(res, 200, controller.runtime());
  if (localPath === "/api/actions" && req.method === "POST") {
    const invalid = writeRequestError(req, "application/json");
    if (invalid) return sendJson(res, invalid.status, { error: invalid.error });
    const length = Number(req.headers["content-length"]);
    if (length > config.maxActionBodyBytes) return rejectLargeAction(res);
    const large = !Number.isFinite(length) || length > 512 * 1024;
    if (actionCount >= 16 || (large && largeActions >= 1)) {
      res.setHeader("Retry-After", "2");
      return sendJson(res, 429, { error: "Server is busy handling uploads; retry shortly" });
    }
    actionCount++;
    if (large) largeActions++;
    try {
      const message = await readJson(req);
      if (message === undefined) return rejectLargeAction(res);
      return sendJson(res, 200, { messages: await controller.handle(message) });
    } catch (error) {
      return sendJson(res, 400, { error: error instanceof Error ? error.message : String(error) });
    } finally {
      actionCount--;
      if (large) largeActions--;
    }
  }
  if (localPath === "/api/files/upload" && req.method === "POST") {
    const reject = (status: number, error: string) => {
      if (res.destroyed) return;
      if (!req.complete) res.setHeader("Connection", "close");
      sendJson(res, status, { error });
    };
    const invalid = writeRequestError(req, "application/octet-stream");
    if (invalid) return reject(invalid.status, invalid.error);
    if (Number(req.headers["content-length"]) > config.maxFileUploadBytes)
      return reject(413, new UploadTooLargeError(config.maxFileUploadBytes).message);
    if (fileUploads >= 2) {
      res.setHeader("Retry-After", "2");
      return reject(429, "File service is busy; retry shortly");
    }
    const header = req.headers["x-codex-upload"];
    if (typeof header !== "string") return reject(400, "Missing upload information");
    const fields = new URLSearchParams(header);
    fileUploads++;
    try {
      const files = await controller.filesFor({
        scope: fields.get("scope") || undefined,
        threadId: fields.get("threadId") || undefined,
        workspaceToken: fields.get("workspaceToken") || undefined,
      });
      const file = await files.uploadStream(
        fields.get("directory") || "",
        fields.get("name") || "",
        req.iterator({ destroyOnReturn: false }),
      );
      if (!res.destroyed) sendJson(res, 200, { file });
    } catch (error) {
      reject(
        error instanceof UploadTooLargeError ? 413 : 400,
        error instanceof Error ? error.message : String(error),
      );
    } finally {
      fileUploads--;
    }
    return;
  }
  const attachmentMatch = localPath.match(/^\/attachments\/([^/]+)\/([^/]+)\/([^/]+)$/);
  if (attachmentMatch) {
    let parts: string[];
    try {
      parts = attachmentMatch.slice(1).map((part) => decodeURIComponent(part));
    } catch {
      res.writeHead(404);
      return res.end("Not found");
    }
    let download;
    try {
      download = await attachmentStore.resolveDownload(parts[0], parts[1], parts[2]);
    } catch {
      download = null;
    }
    if (!download) {
      res.writeHead(404, {
        "Content-Type": "text/plain; charset=utf-8",
        "Cache-Control": "no-store",
      });
      return res.end("Not found");
    }
    await sendFile(req, res, download, url.searchParams.get("inline") === "1");
    return;
  }
  if (localPath === "/api/files/preview" && req.method === "GET") {
    let streaming = false;
    try {
      const scope = await controller.filesFor({
        scope: url.searchParams.get("scope") || undefined,
        threadId: url.searchParams.get("threadId") || undefined,
        workspaceToken: url.searchParams.get("workspaceToken") || undefined,
      });
      const { file, policy } = await scope.preview(url.searchParams.get("path") || "");
      if (res.destroyed) return;
      if (!policy.previewable) return sendJson(res, 200, policy);
      res.setHeader("ETag", file.previewTag);
      if (req.headers["if-none-match"] === file.previewTag) {
        res.writeHead(304, { "Cache-Control": "private, no-store" });
        return res.end();
      }
      const threshold = url.searchParams.get("autoBytes");
      if (threshold !== null && (Number(threshold) === 0 || file.size > Number(threshold))) {
        return sendJson(res, 200, { ...policy, previewable: false, ask: true });
      }
      if (previewStreams >= config.maxPreviews) {
        res.setHeader("Retry-After", "2");
        return sendJson(res, 429, { error: "All preview slots are busy. Retry shortly." });
      }
      previewStreams++;
      streaming = true;
      res.writeHead(200, {
        ...fileHeaders(file, false),
        "Cache-Control": "private, no-store, no-transform",
        "X-Preview-Kind": policy.kind,
        "X-Preview-Bytes": file.size,
      });
      if (!file.size) return res.end();
      // Fixed end also limits a file which grows while being read. Pipeline observes backpressure and disconnects.
      await pipeline(
        createReadStream(file.path, { highWaterMark: 64 * 1024, end: file.size - 1 }),
        res,
        { signal: AbortSignal.timeout(90000) },
      );
    } catch {
      if (!res.destroyed && !res.headersSent)
        return sendJson(res, 404, { error: "This file is no longer available." });
      res.destroy();
    } finally {
      if (streaming) previewStreams--;
    }
    return;
  }
  if (
    (localPath === "/api/files/raw" || localPath === "/api/files/download") &&
    req.method === "GET"
  ) {
    const relative = url.searchParams.get("path") || "";
    try {
      const download = await controller.downloadFor({
        path: relative,
        scope: url.searchParams.get("scope") || undefined,
        threadId: url.searchParams.get("threadId") || undefined,
        workspaceToken: url.searchParams.get("workspaceToken") || undefined,
      });
      await sendFile(req, res, download, localPath.endsWith("/raw"));
    } catch (error) {
      const code = (error as NodeJS.ErrnoException).code;
      const local = url.searchParams.get("scope") === "local";
      const denied = code === "EACCES" || code === "EPERM";
      res.writeHead(denied ? 403 : 404, {
        "Content-Type": "text/plain; charset=utf-8",
        "Cache-Control": "no-store",
      });
      res.end(
        local
          ? denied
            ? "The service account cannot read this file."
            : code === "ENOENT" || code === "ENOTDIR"
              ? "File not found on the machine running Codex Web UI."
              : error instanceof Error
                ? error.message
                : "Local file unavailable."
          : "Not found",
      );
    }
    return;
  }
  if (localPath === "/api/generated-images/raw" && req.method === "GET") {
    try {
      const image = await generatedImage(url.searchParams.get("path") || "");
      await sendFile(req, res, image, true);
    } catch {
      res.writeHead(404, {
        "Content-Type": "text/plain; charset=utf-8",
        "Cache-Control": "no-store",
      });
      res.end("Not found");
    }
    return;
  }
  if (vite) {
    req.url = `${localPath}${url.search}`;
    return vite.middlewares(req, res, () => {
      res.writeHead(404);
      res.end();
    });
  }
  try {
    const relative = localPath === "/" ? "index.html" : localPath.replace(/^\//, "");
    const target = path.resolve(root, "dist", relative);
    if (!target.startsWith(path.resolve(root, "dist") + path.sep))
      throw new Error("Invalid asset path");
    let asset = target;
    let encoding = "";
    for (const candidate of acceptedEncodings(req.headers["accept-encoding"])) {
      const compressed = `${target}.${candidate === "gzip" ? "gz" : "br"}`;
      try {
        if ((await fs.stat(compressed)).isFile()) {
          asset = compressed;
          encoding = candidate;
          break;
        }
      } catch {
        /* Older builds may not have compressed assets. */
      }
    }
    const stat = await fs.stat(asset);
    if (!stat.isFile()) throw new Error("Not a file");
    res.setHeader("Vary", "Accept-Encoding");
    if (encoding) res.setHeader("Content-Encoding", encoding);
    res.writeHead(200, {
      "Content-Type": mime[path.extname(target)] || "application/octet-stream",
      "Cache-Control":
        relative === "index.html" ? "no-cache" : "public, max-age=31536000, immutable",
      "Content-Length": stat.size,
    });
    const stream = createReadStream(asset);
    res.on("close", () => stream.destroy());
    stream.on("error", () => res.destroy()).pipe(res);
  } catch {
    res.writeHead(404, {
      "Content-Type": "text/plain; charset=utf-8",
      "Cache-Control": "no-store",
    });
    res.end("Not found");
  }
});
server.listen(config.port, config.host, async () => {
  console.log(`Codex Web: http://${config.host}:${config.port}${route()}`);
  console.log(`Workspace: ${workspaceFs.path}`);
  console.log(`HTTP Basic Auth: ${config.auth ? "enabled" : "disabled"}`);
  try {
    await controller.start();
  } catch (error) {
    console.error("Codex app-server failed:", error);
  }
});
server.requestTimeout = 120_000;
server.headersTimeout = 15_000;
let shuttingDown = false;
const shutdown = async () => {
  if (shuttingDown) return;
  shuttingDown = true;
  for (const stream of eventStreams) stream.end();
  server.close();
  await controller.handle({ type: "runtime.stop" });
  await vite?.close();
};
process.on("SIGTERM", () => {
  void shutdown();
});
process.on("SIGINT", () => {
  void shutdown();
});
