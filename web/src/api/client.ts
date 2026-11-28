// Base path machinery: the jar's StaticServlet injects
// `window.__HDSL_BASE__` ("" when mounted at root, "/panel" behind a
// path-stripping reverse proxy) plus a <base href>. All runtime URLs go
// through here so one build serves both mounts.
declare global {
  interface Window {
    __HDSL_BASE__?: string;
  }
}

export const BASE: string = window.__HDSL_BASE__ ?? "";

export function apiUrl(path: string): string {
  return BASE + "/api" + path;
}

export function wsUrl(path: string): string {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  return proto + "//" + location.host + BASE + path;
}

export class ApiError extends Error {
  readonly status: number;
  readonly code: string | null;

  constructor(status: number, message: string) {
    super(message);
    this.status = status;
    // Error bodies are {"error":"<code>: <说明>"}; clients branch on the code
    // before the colon. A body without a colon keeps code = null.
    const m = /^([a-z_]+):\s*(.*)$/s.exec(message);
    this.code = m ? m[1] : null;
  }
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const init: RequestInit = {
    method,
    headers: body === undefined ? undefined : { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
    credentials: "same-origin",
  };
  const response = await fetch(apiUrl(path), init);
  const text = await response.text();
  let json: unknown = null;
  if (text.length > 0) {
    try {
      json = JSON.parse(text);
    } catch {
      // Non-JSON answers (a proxy's error page, for instance) surface as
      // their status text rather than a parse failure.
    }
  }
  if (!response.ok) {
    const err = json as { error?: unknown } | null;
    const message =
      err && typeof err.error === "string" ? err.error : `${response.status} ${response.statusText}`;
    throw new ApiError(response.status, message);
  }
  return json as T;
}

export const api = {
  get: <T>(path: string) => request<T>("GET", path),
  post: <T>(path: string, body?: unknown) => request<T>("POST", path, body ?? {}),
  patch: <T>(path: string, body?: unknown) => request<T>("PATCH", path, body ?? {}),
  delete: <T>(path: string) => request<T>("DELETE", path),
};
