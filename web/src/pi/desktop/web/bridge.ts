import { createRpcClient, type PiRpc } from "../../contract/rpc";
import type {
  DesktopUiState,
  DesktopUiStatePatch,
  DesktopUpdateState,
  HostStatus,
  PiBridge,
} from "../../contract/desktop";
import type { PublicToolchainState } from "../../shared/toolchains/types";
import type { ManagedProcessCapability } from "../../contract/processes";

export interface WebBridgeOptions {
  instanceId: string;
  wsUrl: string;
  hostLogUrl?: string;
  appVersion: string;
  onUnauthorized?: () => void;
}

type Listener<T> = (payload: T) => void;

function detectPlatform(): NodeJS.Platform {
  const ua = typeof navigator !== "undefined" ? navigator.userAgent : "";
  const platform = typeof navigator !== "undefined" ? navigator.platform : "";
  if (/Win/i.test(platform) || /Windows/i.test(ua)) return "win32";
  if (/Mac/i.test(platform) || /Mac OS X/i.test(ua)) return "darwin";
  return "linux";
}

function fileNameOf(value: string | undefined, fallback: string): string {
  if (!value) return fallback;
  const parts = value.split(/[\\/]/);
  return parts[parts.length - 1] || fallback;
}

function downloadBlob(blob: Blob, name: string): void {
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = name;
  anchor.rel = "noopener";
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  setTimeout(() => URL.revokeObjectURL(url), 30_000);
}

function disabledUpdateState(version: string): DesktopUpdateState {
  return {
    phase: "disabled",
    currentVersion: version,
    automaticChecksEnabled: false,
    installBlockedByActiveSessions: false,
    canRetry: false,
  };
}

const MAX_FRAME_BYTES = 16 * 1024 * 1024;

/**
 * Browser implementation of pi-desktop's `PiBridge`.
 *
 * `requestHostPort()` hands the renderer a real `MessagePort` (transferred via
 * `window.postMessage`, exactly like the Electron preload) and pumps JSON
 * frames between that port and `/api/pi-native/<id>/ws`. Upstream's
 * `api-client.ts` therefore needs no changes at all.
 */
export function createWebPiBridge(options: WebBridgeOptions): PiBridge {
  const platform = detectPlatform();
  const statusListeners = new Set<Listener<{ status: HostStatus; detail?: string }>>();
  const restartListeners = new Set<Listener<{ reason: string }>>();
  const crashListeners = new Set<Listener<{ detail?: string }>>();
  let status: HostStatus = "ready";
  let controlRpc: PiRpc | null = null;
  let controlSocket: WebSocket | null = null;
  let closeActiveRenderer: (() => void) | null = null;

  const emitStatus = (next: HostStatus, detail?: string): void => {
    status = next;
    for (const cb of statusListeners) cb({ status: next, detail });
  };

  const reportConnectError = (detail: string): void => {
    window.dispatchEvent(new CustomEvent("pi-host-connect-error", { detail }));
    for (const cb of crashListeners) cb({ detail });
  };

  const callControl = async <T>(method: string, params?: unknown): Promise<T> => {
    if (!controlRpc) {
      const socket = new WebSocket(options.wsUrl);
      controlSocket = socket;
      const channel = new MessageChannel();
      const queued: string[] = [];
      socket.onopen = () => {
        for (const frame of queued.splice(0)) socket.send(frame);
      };
      socket.onmessage = (event) => {
        try {
          channel.port2.postMessage(JSON.parse(String(event.data)));
        } catch {
          // Ignore malformed frames; the RPC timeout handles lost responses.
        }
      };
      socket.onclose = (event) => {
        channel.port2.close();
        if (controlSocket === socket) {
          controlSocket = null;
          controlRpc = null;
        }
        if (event.reason) reportConnectError(event.reason);
      };
      channel.port2.onmessage = (event) => {
        const text = JSON.stringify(event.data);
        if (text.length > MAX_FRAME_BYTES) return;
        if (socket.readyState === WebSocket.OPEN) socket.send(text);
        else if (socket.readyState === WebSocket.CONNECTING) queued.push(text);
      };
      controlRpc = createRpcClient(channel.port1);
    }
    try {
      return (await (controlRpc as unknown as { call(m: string, p?: unknown): Promise<unknown> }).call(
        method,
        params,
      )) as T;
    } catch (error) {
      try {
        controlRpc?.close();
      } catch {
        // Already closed.
      }
      controlRpc = null;
      controlSocket?.close();
      controlSocket = null;
      throw error;
    }
  };

  const openRendererPort = (): void => {
    closeActiveRenderer?.();
    let socket: WebSocket;
    try {
      socket = new WebSocket(options.wsUrl);
    } catch (error) {
      const detail = error instanceof Error ? error.message : String(error);
      reportConnectError(detail);
      throw error;
    }
    const channel = new MessageChannel();
    const queued: string[] = [];
    let closed = false;
    let opened = false;

    const teardown = (notify: boolean, detail?: string): void => {
      if (closed) return;
      closed = true;
      if (closeActiveRenderer === closeCurrent) closeActiveRenderer = null;
      try {
        channel.port1.close();
      } catch {
        // Already closed.
      }
      if (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING) {
        socket.close();
      }
      if (notify) {
        emitStatus("starting", detail);
        for (const cb of restartListeners) cb({ reason: detail || "websocket closed" });
      }
    };

    const closeCurrent = (): void => teardown(false);
    closeActiveRenderer = closeCurrent;

    channel.port1.onmessage = (event: MessageEvent) => {
      if (closed) return;
      const text = JSON.stringify(event.data);
      if (text.length > MAX_FRAME_BYTES) return;
      if (socket.readyState === WebSocket.OPEN) {
        socket.send(text);
      } else if (socket.readyState === WebSocket.CONNECTING) {
        queued.push(text);
      }
    };

    socket.onopen = () => {
      if (closed) return;
      opened = true;
      emitStatus("ready");
      for (const frame of queued.splice(0)) socket.send(frame);
    };
    socket.onmessage = (event) => {
      if (closed) return;
      try {
        channel.port1.postMessage(JSON.parse(String(event.data)));
      } catch {
        // Skip malformed host frames.
      }
    };
    socket.onerror = () => {
      options.onUnauthorized?.();
      if (!opened) reportConnectError("WebSocket 握手失败（可能是登录已过期或实例未启动）");
    };
    socket.onclose = (event) => {
      teardown(true);
      if (!opened) {
        reportConnectError(event.reason || `WebSocket 连接失败（关闭代码 ${event.code}）`);
      }
    };

    window.postMessage({ channel: "pi-desktop-host-port" }, window.location.origin, [channel.port2]);
  };

  const noopUnsubscribe = (): (() => void) => () => undefined;
  const browserUnsupported = (): Promise<never> =>
    Promise.reject(new Error("The built-in desktop browser is not available in the web panel"));

  const bridge: PiBridge = {
    platform,
    // The upstream contract narrows `isDesktop` to `true` for Electron; the web
    // build intentionally reports `false` so desktop-only UI hides itself.
    isDesktop: false as unknown as true,
    getVersion: async () => options.appVersion,
    getUpdateState: async () => disabledUpdateState(options.appVersion),
    checkForUpdates: async () => disabledUpdateState(options.appVersion),
    downloadUpdate: async () => disabledUpdateState(options.appVersion),
    installUpdate: async () => undefined,
    setAutomaticUpdateChecks: async () => disabledUpdateState(options.appVersion),
    getHostStatus: async () => status,
    getToolchainState: (cwd?: string) => callControl<PublicToolchainState>("host.toolchains.state", { cwd }),
    rescanToolchains: async () => callControl<PublicToolchainState>("host.toolchains.rescan"),
    performToolchainAction: async (request) => {
      if (request.action === "rescan") return callControl<PublicToolchainState>("host.toolchains.rescan");
      throw new Error("Toolchain downloads are managed by the HDSL panel bootstrapper");
    },
    requestHostPort: () => {
      try {
        openRendererPort();
      } catch (error) {
        for (const cb of crashListeners) {
          cb({ detail: error instanceof Error ? error.message : String(error) });
        }
      }
    },
    openExternal: async (url: string) => {
      if (/^(https?:|mailto:)/i.test(url)) window.open(url, "_blank", "noopener,noreferrer");
    },
    showItemInFolder: async (fsPath: string) => {
      window.dispatchEvent(new CustomEvent("pi-desktop:open-file", { detail: { filePath: fsPath } }));
    },
    showFileContextMenu: async () => ({ shown: false, code: "UNAVAILABLE" }),
    inspectLocalFiles: (request) =>
      callControl<Array<{ path: string; exists: boolean; isFile: boolean; insideCwd: boolean }>>(
        "host.files.inspect",
        request,
      ),
    getPathForFile: () => null,
    selectDirectory: async () => null,
    setChannelCredential: async () => undefined,
    saveFile: async (opts) => {
      downloadBlob(new Blob([opts.content], { type: "text/plain;charset=utf-8" }), fileNameOf(opts.defaultPath, "export.txt"));
      return opts.defaultPath ?? null;
    },
    saveBinaryFile: async (opts) => {
      const binary = Uint8Array.from(atob(opts.base64), (char) => char.charCodeAt(0));
      downloadBlob(new Blob([binary]), fileNameOf(opts.defaultPath, "download.bin"));
      return opts.defaultPath ?? null;
    },
    createHtmlPreview: async (content: string) =>
      URL.createObjectURL(new Blob([content], { type: "text/html;charset=utf-8" })),
    releaseHtmlPreview: async (previewUrl: string) => {
      if (previewUrl.startsWith("blob:")) URL.revokeObjectURL(previewUrl);
    },
    notifyAgentEnd: (payload) => {
      if (typeof Notification !== "undefined" && Notification.permission === "granted" && document.hidden) {
        new Notification(payload.title || "Pi", { body: `Session ${payload.sessionId} finished` });
      }
    },
    setBadgeCount: () => undefined,
    clearBadge: () => undefined,
    getUiState: () => callControl<DesktopUiState>("host.uiState.get"),
    getManagedProcessCapability: () => callControl<ManagedProcessCapability>("host.processes.capability"),
    setUiState: async (patch: DesktopUiStatePatch) => {
      await callControl("host.uiState.set", patch);
    },
    getThemeSource: async () => {
      const saved = localStorage.getItem("pi-theme");
      return saved === "light" || saved === "dark" ? saved : "system";
    },
    setThemeSource: async (source) => {
      if (source === "system") localStorage.removeItem("pi-theme");
      else localStorage.setItem("pi-theme", source);
    },
    openLogs: async () => {
      if (options.hostLogUrl) window.open(options.hostLogUrl, "_blank", "noopener");
    },
    exportDiagnostics: async () => null,

    browserGetState: browserUnsupported,
    browserGetSettings: async () => ({ settings: { panel: { openOnAgentUse: false } } }) as never,
    browserRequestConfirmation: async () => null,
    browserUpdateSettings: browserUnsupported,
    browserListTabs: async () => [],
    browserCreateUserTab: browserUnsupported,
    browserActivateTab: async () => undefined,
    browserNavigateUser: async () => undefined,
    browserGoBack: async () => undefined,
    browserGoForward: async () => undefined,
    browserReload: async () => undefined,
    browserStop: async () => undefined,
    browserCloseTab: async () => undefined,
    browserCloseAllTabs: async () => undefined,
    browserSetBounds: async () => undefined,
    browserSetSurfaceVisible: async () => undefined,
    browserSetPersistentSessionPermission: async () => undefined,
    browserRevokeTemporarySessionPermission: async () => undefined,
    browserRespondAgentAuthorization: async () => undefined,
    browserListProfiles: async () => [],
    browserCreateProfile: browserUnsupported,
    browserRenameProfile: browserUnsupported,
    browserDeleteProfile: async () => undefined,
    browserClearProfileData: async () => undefined,
    browserSetProxyCredentials: browserUnsupported,
    browserGetHeaderRules: async () => [],
    browserSetHeaderRules: async () => undefined,
    browserStoreHeaderSecret: browserUnsupported,
    browserRemoveHeaderSecret: async () => undefined,
    browserListPageSnippets: async () => [],
    browserSetPageSnippetEnabled: async () => undefined,
    browserDeletePageSnippet: async () => undefined,
    browserClearPageSnippets: async () => undefined,
    browserRespondPermission: async () => undefined,
    browserChooseUploadFiles: async () => [],
    browserReset: browserUnsupported,

    onHostStatus: (cb) => {
      statusListeners.add(cb);
      return () => statusListeners.delete(cb);
    },
    onHostRestarted: (cb) => {
      restartListeners.add(cb);
      return () => restartListeners.delete(cb);
    },
    onHostCrashed: (cb) => {
      crashListeners.add(cb);
      return () => crashListeners.delete(cb);
    },
    onUpdateState: noopUnsubscribe,
    onToolchainState: noopUnsubscribe,
    onDeepLinkSession: noopUnsubscribe,
    onBrowserEvent: noopUnsubscribe,
    onMenu: noopUnsubscribe,
  };

  return bridge;
}
