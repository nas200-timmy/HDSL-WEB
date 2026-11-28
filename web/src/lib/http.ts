// The panel's one fetch wrapper. A 401 anywhere means "back to login"; a 403
// with `developer_elevation_required` means "ask for the developer password".
// Both are broadcast so the shell can react globally.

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

  /// The server's `{"error":"code: message"}` convention.
  get errorCode(): string {
    const match = /^([a-z0-9_]+):\s/.exec(this.message);
    return this.code ?? match?.[1] ?? "";
  }
}

export function errorMessage(error: unknown): string {
  if (error instanceof ApiError) return error.message;
  if (error instanceof Error) return error.message;
  return String(error);
}

async function parseError(response: Response, decodeBody?: (body: unknown) => unknown): Promise<ApiError> {
  let message = `HTTP ${response.status}`;
  let code: string | undefined;
  try {
    let body = await response.json();
    if (decodeBody) {
      try {
        body = decodeBody(body);
      } catch {
        /* keep the undecoded body */
      }
    }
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
  if (response.status === 401) unauthorizedListeners.forEach((listener) => listener());
  if (response.status === 403 && message.includes("developer_elevation_required")) {
    elevationListeners.forEach((listener) => listener());
  }
  return new ApiError(response.status, message, code);
}

export interface RequestOptions {
  method?: string;
  body?: unknown;
  headers?: Record<string, string>;
  signal?: AbortSignal;
  /// Answer 204 / empty bodies without parsing JSON.
  raw?: boolean;
  /// Maps a JSON body before error fields are read (the chat envelope).
  decodeBody?: (body: unknown) => unknown;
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
      init.headers = { "Content-Type": "application/json", ...(options.headers ?? {}) };
      init.body = JSON.stringify(options.body);
    }
  }
  const response = await fetch(httpUrl(path), init);
  if (!response.ok) throw await parseError(response, options.decodeBody);
  if (options.raw || response.status === 204) return undefined as T;
  const text = await response.text();
  if (!text) return undefined as T;
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new ApiError(response.status, "response is not valid JSON");
  }
}

export const api = {
  get: <T = unknown>(path: string, signal?: AbortSignal) => apiFetch<T>(path, { signal }),
  post: <T = unknown>(path: string, body?: unknown, headers?: Record<string, string>) =>
    apiFetch<T>(path, { method: "POST", body, headers }),
  put: <T = unknown>(path: string, body?: unknown) => apiFetch<T>(path, { method: "PUT", body }),
  patch: <T = unknown>(path: string, body?: unknown) => apiFetch<T>(path, { method: "PATCH", body }),
  del: <T = unknown>(path: string) => apiFetch<T>(path, { method: "DELETE" }),
  form: <T = unknown>(path: string, form: FormData, method = "POST") =>
    apiFetch<T>(path, { method, body: form }),
};

/// Encodes one path segment (`|`, spaces, slashes inside names…).
export function seg(value: string | number): string {
  return encodeURIComponent(String(value));
}
