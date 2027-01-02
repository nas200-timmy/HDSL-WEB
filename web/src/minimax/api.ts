import { withBase } from "../base";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import type { LinkPanelAccountResult, PanelAccountOption } from "./types";

export class MinimaxApiError extends Error {
  status: number;
  code?: string;

  constructor(status: number, message: string, code?: string) {
    super(message);
    this.name = "MinimaxApiError";
    this.status = status;
    this.code = code;
  }
}

export function buildQuery(query?: Record<string, string | number | boolean | undefined>): string {
  if (!query) return "";
  const params = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === "") continue;
    params.set(k, String(v));
  }
  const s = params.toString();
  return s ? `?${s}` : "";
}

async function parseErrorResponse(res: Response): Promise<MinimaxApiError> {
  let text = "";
  try {
    text = await res.text();
  } catch {
    text = "";
  }
  let message = text || res.statusText || `HTTP ${res.status}`;
  let code: string | undefined;
  try {
    const data = JSON.parse(text);
    if (data && typeof data === "object") {
      const errVal = (data as Record<string, unknown>).error;
      const msgVal = (data as Record<string, unknown>).message;
      if (typeof errVal === "string") message = errVal;
      else if (errVal && typeof errVal === "object" && typeof (errVal as Record<string, unknown>).message === "string") {
        message = String((errVal as Record<string, unknown>).message);
      }
      if (typeof msgVal === "string" && errVal === undefined) message = msgVal;
      const codeVal = (data as Record<string, unknown>).code;
      const keyVal = (data as Record<string, unknown>).key;
      if (typeof codeVal === "string") {
        code = codeVal;
      } else if (typeof keyVal === "string") {
        // 上游 application error 的错误体是 {code: <status number>, key: "local_session_compacting", message: "..."}。
        code = keyVal;
      }
    }
  } catch {
    // 非 JSON 错误体直接用原文。
  }
  if (res.status === 413 || message.toLowerCase() === "payload too large") {
    message = "附件或请求内容超过接口大小上限（413）。图片/文件会尝试先落盘暂存，若仍出现请减少单次附件数量或压缩后再试。";
  }
  if (res.status === 403 && message.includes("developer_elevation_required")) {
    message = `developer_elevation_required: ${message}`;
  }
  if (code && message !== code && !message.startsWith(code)) {
    // 保留中文可读信息，不重复拼 code。
  }
  return new MinimaxApiError(res.status, message, code);
}

export interface MinimaxApi {
  status: () => Promise<Record<string, unknown>>;
  start: (region?: string) => Promise<Record<string, unknown>>;
  stop: () => Promise<Record<string, unknown>>;
  restart: (region?: string) => Promise<Record<string, unknown>>;
  logs: (tail?: number) => Promise<{ lines?: string[] }>;
  control: (method: string, params?: Record<string, unknown>, timeoutMs?: number) => Promise<unknown>;
  get: <T = unknown>(path: string, query?: Record<string, string | number | boolean | undefined>) => Promise<T>;
  post: <T = unknown>(path: string, body?: unknown) => Promise<T>;
  put: <T = unknown>(path: string, body?: unknown) => Promise<T>;
  patch: <T = unknown>(path: string, body?: unknown) => Promise<T>;
  del: <T = unknown>(path: string) => Promise<T>;
  panelAccounts: () => Promise<PanelAccountOption[]>;
  linkPanelAccount: (accountKey?: string, modelId?: string) => Promise<LinkPanelAccountResult>;
  stageAttachment: (input: { fileName: string; mimeType: string; dataBase64: string }) => Promise<{ filePath: string; fileName: string; mimeType: string; size: number }>;
  streamSse: (
    method: "GET" | "POST",
    path: string,
    body: unknown,
    query: Record<string, string | number | boolean | undefined> | undefined,
    signal: AbortSignal,
    onData: (rawData: string) => void,
  ) => Promise<void>;
}

export function createMinimaxApi(instanceId: string): MinimaxApi {
  const encId = encodeURIComponent(instanceId);
  const root = withBase(`/api/minimax/${encId}`);

  async function rawFetch(url: string, init: RequestInit): Promise<Response> {
    return fetch(url, { credentials: "same-origin", ...init });
  }

  async function requestOnce<T>(method: string, path: string, body?: unknown, timeoutMs = 60_000): Promise<T> {
    const controller = new AbortController();
    const timer = window.setTimeout(() => controller.abort(), timeoutMs);
    try {
      const headers: Record<string, string> = {};
      if (body !== undefined) headers["Content-Type"] = "application/json";
      const res = await rawFetch(path, {
        method,
        headers,
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal: controller.signal,
      });
      if (!res.ok) throw await parseErrorResponse(res);
      const text = await res.text();
      return (text ? JSON.parse(text) : {}) as T;
    } catch (e) {
      if (controller.signal.aborted) {
        throw new MinimaxApiError(0, `请求超时（${Math.round(timeoutMs / 1000)} 秒无响应），请重试或检查后端运行状态`, "request_timeout");
      }
      throw e;
    } finally {
      window.clearTimeout(timer);
    }
  }

  async function request<T>(method: string, path: string, body?: unknown, timeoutMs = 60_000): Promise<T> {
    try {
      return await requestOnce<T>(method, path, body, timeoutMs);
    } catch (e) {
      if (isElevationRequired(e) && (await requestDeveloperPassword())) {
        return await requestOnce<T>(method, path, body, timeoutMs);
      }
      throw e;
    }
  }

  function httpUrl(upstreamPath: string, query?: Record<string, string | number | boolean | undefined>): string {
    return `${root}/http${upstreamPath}${buildQuery(query)}`;
  }

  async function upstreamOnce<T>(
    method: string,
    upstreamPath: string,
    body?: unknown,
    query?: Record<string, string | number | boolean | undefined>,
  ): Promise<T> {
    const headers: Record<string, string> = {};
    if (body !== undefined) headers["Content-Type"] = "application/json";
    const res = await rawFetch(httpUrl(upstreamPath, query), {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    if (!res.ok) throw await parseErrorResponse(res);
    const text = await res.text();
    return (text ? JSON.parse(text) : {}) as T;
  }

  async function upstream<T>(
    method: string,
    upstreamPath: string,
    body?: unknown,
    query?: Record<string, string | number | boolean | undefined>,
  ): Promise<T> {
    try {
      return await upstreamOnce<T>(method, upstreamPath, body, query);
    } catch (e) {
      if (isElevationRequired(e) && (await requestDeveloperPassword())) {
        return await upstreamOnce<T>(method, upstreamPath, body, query);
      }
      throw e;
    }
  }

  async function streamSse(
    method: "GET" | "POST",
    path: string,
    body: unknown,
    query: Record<string, string | number | boolean | undefined> | undefined,
    signal: AbortSignal,
    onData: (rawData: string) => void,
  ): Promise<void> {
    const attempt = async (): Promise<Response> => {
      const headers: Record<string, string> = { Accept: "text/event-stream" };
      if (body !== undefined) headers["Content-Type"] = "application/json";
      const res = await rawFetch(httpUrl(path, query), {
        method,
        headers,
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal,
      });
      if (!res.ok) throw await parseErrorResponse(res);
      return res;
    };
    let res: Response;
    try {
      res = await attempt();
    } catch (e) {
      if (!signal.aborted && isElevationRequired(e) && (await requestDeveloperPassword())) {
        res = await attempt();
      } else {
        throw e;
      }
    }
    const reader = res.body?.getReader();
    if (!reader) return;
    const decoder = new TextDecoder("utf-8");
    let buffer = "";
    try {
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const blocks = buffer.split(/\r?\n\r?\n/);
        buffer = blocks.pop() ?? "";
        for (const block of blocks) {
          const lines = block.split(/\r?\n/);
          const dataLines: string[] = [];
          for (const line of lines) {
            if (line.startsWith("data:")) {
              let v = line.slice(5);
              if (v.startsWith(" ")) v = v.slice(1);
              dataLines.push(v);
            }
          }
          if (dataLines.length > 0) onData(dataLines.join("\n"));
        }
      }
      buffer += decoder.decode();
      if (buffer.trim()) {
        const tailLines = buffer.split(/\r?\n/);
        const dataLines = tailLines
          .filter((l) => l.startsWith("data:"))
          .map((l) => l.slice(5).replace(/^ /, ""));
        if (dataLines.length > 0) onData(dataLines.join("\n"));
      }
    } finally {
      try {
        await reader.cancel();
      } catch {
        // 已结束时 cancel 可能抛错，忽略。
      }
      try {
        reader.releaseLock();
      } catch {
        // 忽略重复释放。
      }
    }
  }

  return {
    status: () => request("GET", `${root}/status`, undefined, 15_000),
    start: (region) => request("POST", `${root}/start`, region ? { region } : {}, 90_000),
    stop: () => request("POST", `${root}/stop`, {}, 30_000),
    restart: (region) => request("POST", `${root}/restart`, region ? { region } : {}, 90_000),
    logs: (tail = 200) => request("GET", `${root}/logs?tail=${encodeURIComponent(String(tail))}`),
    control: (method, params, timeoutMs) =>
      request("POST", `${root}/control`, { method, params: params ?? {} }, timeoutMs ?? 50_000),
    get: (path, query) => upstream("GET", path, undefined, query),
    post: (path, body) => upstream("POST", path, body ?? {}, undefined),
    put: (path, body) => upstream("PUT", path, body ?? {}),
    patch: (path, body) => upstream("PATCH", path, body ?? {}),
    del: (path) => upstream("DELETE", path),
    panelAccounts: async () => {
      const r = await request<{ accounts?: PanelAccountOption[] }>("GET", `${root}/panel-accounts`);
      return Array.isArray(r.accounts) ? r.accounts : [];
    },
    linkPanelAccount: (accountKey, modelId) =>
      request("POST", `${root}/link-panel-account`, {
        ...(accountKey ? { accountKey } : {}),
        ...(modelId ? { modelId } : {}),
      }),
    stageAttachment: (input) => request("POST", `${root}/stage-attachment`, input),
    streamSse,
  };
}
