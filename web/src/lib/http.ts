// The panel's fetch wrapper. Every data plane lives behind the session gate,
// so a 401 anywhere means "back to login"; a 403 whose body says
// `developer_elevation_required` means "ask for the developer password".
// Both are broadcast as events so the shell can react globally.

import { httpUrl } from "./base";

type Listener = () => void;

const unauthorizedListeners = new Set<Listener>();
const elevationListeners = new Set<Listener>();

export function onUnauthorized(listener: Listener): () => void {
  unauthorizedListeners.add(listener);
  return () => unauthorizedListeners.delete(listener);
}

export function onElevationRequired(listener: Listener): () => void {
  elevationListeners.add(listener);
  return () => elevationListeners.delete(listener);
}

export class ApiError extends Error {
  readonly status: number;
  readonly code?: string;

  constructor(status: number, message: string, code?: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
  }
}

async function parseError(response: Response): Promise<ApiError> {
  let message = `HTTP ${response.status}`;
  let code: string | undefined;
  try {
    const body = await response.json();
    if (body && typeof body === "object") {
      if (typeof body.error === "string" && body.error) message = body.error;
      if (typeof body.code === "string") code = body.code;
    }
  } catch {
    try {
      const text = await response.text();
      if (text) message = text.slice(0, 300);
    } catch {
      /* keep the status-line message */
    }
  }
  if (response.status === 401) {
    unauthorizedListeners.forEach((listener) => listener());
  }
  if (response.status === 403 && message.includes("developer_elevation_required")) {
    elevationListeners.forEach((listener) => listener());
  }
  return new ApiError(response.status, message, code);
}

export interface RequestOptions {
  method?: string;
  body?: unknown;
  /// Extra headers, e.g. the chat envelope's `X-HDSL-Chat`.
  headers?: Record<string, string>;
  signal?: AbortSignal;
  /// Answer 204/empty bodies without trying to parse JSON.
  raw?: boolean;
}

export async function apiFetch<T = unknown>(path: string, options: RequestOptions = {}): Promise<T> {
  const init: RequestInit = {
    method: options.method ?? "GET",
    headers: options.headers,
    signal: options.signal,
    credentials: "same-origin",
  };
  if (options.body !== undefined) {
    if (options.body instanceof FormData) {
      init.body = options.body;
    } else {
      init.headers = { "Content-Type": "application/json", ...(init.headers as object) };
      init.body = JSON.stringify(options.body);
    }
  }
  const response = await fetch(httpUrl(path), init);
  if (!response.ok) {
    throw await parseError(response);
  }
  if (options.raw || response.status === 204) {
    return undefined as T;
  }
  const text = await response.text();
  if (!text) return undefined as T;
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new ApiError(response.status, "response is not valid JSON");
  }
}

export const api = {
  get: <T = unknown>(path: string, signal?: AbortSignal) =>
    apiFetch<T>(path, { signal }),
  post: <T = unknown>(path: string, body?: unknown, headers?: Record<string, string>) =>
    apiFetch<T>(path, { method: "POST", body, headers }),
  put: <T = unknown>(path: string, body?: unknown) =>
    apiFetch<T>(path, { method: "PUT", body }),
  patch: <T = unknown>(path: string, body?: unknown) =>
    apiFetch<T>(path, { method: "PATCH", body }),
  del: <T = unknown>(path: string) =>
    apiFetch<T>(path, { method: "DELETE" }),
  form: <T = unknown>(path: string, form: FormData, method = "POST") =>
    apiFetch<T>(path, { method, body: form }),
};

/// Encodes one path segment of an API URL (`|` in account names, spaces…).
export function seg(value: string | number): string {
  return encodeURIComponent(String(value));
}
