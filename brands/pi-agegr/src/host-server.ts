import http from "node:http";
import type { IncomingMessage, ServerResponse } from "node:http";
import { Readable } from "node:stream";
import { closeAllAgentEventStreams } from "../lib/agent-event-stream";
import { allowFileRoot } from "../lib/allowed-roots";
import { configureHttpDispatcherFromSettings } from "../lib/http-dispatcher";
import { applyCodemodeWorkerDefault } from "../lib/codemode-workers";
import { routes } from "./routes.generated";

type RouteHandler = (req: Request, ctx: { params: Promise<Record<string, string>> }) => Promise<Response> | Response;

const MAX_BODY_BYTES = 64 * 1024 * 1024;
const portFile = process.env.HDSL_PI_AGEGR_PORT_FILE || "";
const homeDir = process.env.HDSL_PI_HOME_DIR || process.env.HOME || "";

configureHttpDispatcherFromSettings();
applyCodemodeWorkerDefault();

if (homeDir) {
  // Allow reading workspace files inside the instance home from the first paint,
  // before the first session in that directory is opened.
  allowFileRoot(homeDir);
}

const server = http.createServer((req, res) => {
  void handle(req, res).catch((error) => {
    process.stderr.write(`[agegr-host] request failed: ${String(error?.stack || error)}\n`);
    if (!res.headersSent) {
      res.writeHead(500, { "content-type": "application/json; charset=utf-8" });
      res.end(JSON.stringify({ error: String(error?.message || error) }));
    } else {
      res.destroy();
    }
  });
});

async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
  const url = new URL(req.url || "/", "http://127.0.0.1");
  if (url.pathname === "/__hdsl/health") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true, routes: routes.length }));
    return;
  }

  const matched = routes
    .map((route) => ({ route, match: route.re.exec(url.pathname) }))
    .find((item) => item.match !== null);
  if (!matched || !matched.match) {
    writeJson(res, 404, { error: "Not found" });
    return;
  }

  const method = (req.method || "GET").toUpperCase();
  const handler = matched.route.mod[method] as RouteHandler | undefined;
  if (typeof handler !== "function") {
    writeJson(res, 405, { error: "Method not allowed" });
    return;
  }

  const rawBody = await readBody(req);
  const headers = new Headers();
  for (const [key, value] of Object.entries(req.headers)) {
    if (typeof value === "string" && key.toLowerCase() !== "content-length" && key.toLowerCase() !== "host") {
      headers.set(key, value);
    }
  }
  const init: RequestInit = { method, headers };
  if (rawBody.length > 0 && method !== "GET" && method !== "HEAD") {
    init.body = new Uint8Array(rawBody);
  }
  // Abort the route's upstream/SSE work when the browser closes the connection.
  const controller = new AbortController();
  res.on("close", () => controller.abort());
  const signalInit: RequestInit = { ...init, signal: controller.signal };

  const params: Record<string, string> = {};
  for (const [key, value] of Object.entries(matched.match.groups || {})) {
    try {
      params[key] = decodeURIComponent(value);
    } catch {
      params[key] = value;
    }
  }

  const addr = server.address();
  const port = addr && typeof addr === "object" ? addr.port : 0;
  const response = await handler(new Request(`http://127.0.0.1:${port}${req.url}`, signalInit), {
    params: Promise.resolve(params),
  });

  const outHeaders: Record<string, string> = {};
  response.headers.forEach((value, key) => {
    const lower = key.toLowerCase();
    // Strip upstream hop-by-hop, cookie and clickjacking headers; Jetty adds its own security headers.
    if (["set-cookie", "content-length", "content-encoding", "transfer-encoding", "connection", "keep-alive", "x-frame-options", "content-security-policy", "strict-transport-security"].includes(lower)) return;
    outHeaders[key] = value;
  });
  // Never let agegr set frame/CSP headers that break embedding; same-origin panel already gated access.
  res.writeHead(response.status, outHeaders);
  if (!response.body || method === "HEAD") {
    res.end();
    return;
  }
  const stream = Readable.fromWeb(response.body as unknown as import("stream/web").ReadableStream);
  stream.on("error", () => res.destroy());
  res.on("close", () => stream.destroy());
  stream.pipe(res);
}

function readBody(req: IncomingMessage): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let total = 0;
    req.on("data", (chunk: Buffer) => {
      total += chunk.length;
      if (total > MAX_BODY_BYTES) {
        reject(new Error("request body too large"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

function writeJson(res: ServerResponse, status: number, body: unknown): void {
  res.writeHead(status, { "content-type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(body));
}

server.requestTimeout = 0;
server.headersTimeout = 60_000;
server.listen(0, "127.0.0.1", () => {
  const address = server.address();
  const port = address && typeof address === "object" ? address.port : 0;
  // Single newline-delimited ready banner on stdout (consumed by Java).
  process.stdout.write(`{"type":"agegr_ready","port":${port}}\n`);
  if (portFile) {
    import("node:fs").then((fs) => fs.writeFileSync(portFile, String(port), "utf8")).catch(() => {});
  }
});

let shuttingDown = false;
function shutdown(): void {
  if (shuttingDown) return;
  shuttingDown = true;
  closeAllAgentEventStreams();
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 3000).unref();
}
process.on("SIGTERM", shutdown);
process.on("SIGINT", shutdown);
