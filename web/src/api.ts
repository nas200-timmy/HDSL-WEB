// ---------------------------------------------------------------------------
// REST client for the HDSL-web panel. All calls go to `/api/*` on the same
// origin; the session cookie (hdsl_session) is HttpOnly and rides along
// automatically. Error bodies are {"error":"<code>: <message>"} — the code is
// split off for programmatic handling.
// ---------------------------------------------------------------------------

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

function splitCode(text: string): { code: string; message: string } {
  const colon = text.indexOf(":");
  if (colon > 0 && colon < 60 && /^[a-z0-9_]+$/i.test(text.slice(0, colon))) {
    return { code: text.slice(0, colon), message: text.slice(colon + 1).trim() };
  }
  return { code: "", message: text };
}

async function parseError(response: Response): Promise<ApiError> {
  let text = `HTTP ${response.status}`;
  try {
    const body = await response.json();
    if (body && typeof body.error === "string") text = body.error;
  } catch {
    // keep the generic message
  }
  const { code, message } = splitCode(text);
  return new ApiError(response.status, code, message);
}

export interface RequestOptions {
  method?: string;
  body?: unknown;
  /** Send a multipart FormData instead of JSON. */
  form?: FormData;
  signal?: AbortSignal;
}

export async function api<T = unknown>(path: string, options: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = {};
  let body: BodyInit | undefined;
  if (options.form) {
    body = options.form;
  } else if (options.body !== undefined) {
    headers["Content-Type"] = "application/json";
    body = JSON.stringify(options.body);
  }
  const response = await fetch(path, {
    method: options.method ?? (body ? "POST" : "GET"),
    headers,
    body,
    credentials: "same-origin",
    signal: options.signal,
  });
  if (!response.ok) throw await parseError(response);
  if (response.status === 204) return undefined as T;
  const text = await response.text();
  if (!text) return undefined as T;
  try {
    return JSON.parse(text) as T;
  } catch {
    return text as unknown as T;
  }
}

/** Endpoints that answer plain text (logs, install logs). */
export async function apiText(path: string): Promise<string> {
  const response = await fetch(path, { credentials: "same-origin" });
  if (!response.ok) throw await parseError(response);
  return response.text();
}

export function wsUrl(path: string): string {
  const protocol = location.protocol === "https:" ? "wss:" : "ws:";
  return `${protocol}//${location.host}${path}`;
}
