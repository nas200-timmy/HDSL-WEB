// Base-path machinery. StaticServlet injects `window.__HDSL_BASE__` into the
// shell so one build serves both a root mount and a path-stripping reverse
// proxy. Every runtime path (API, WS, /i/<id>/) goes through here.

declare global {
  interface Window {
    __HDSL_BASE__?: string;
  }
}

/// The mount the panel is served under: "" at the root, "/panel" on a subpath.
export function basePath(): string {
  const injected = window.__HDSL_BASE__;
  if (typeof injected === "string") return injected.replace(/\/+$/, "");
  return "";
}

/// An absolute HTTP(S) URL for a panel-relative path ("api/health", "/i/x/").
export function httpUrl(path: string): string {
  const clean = path.replace(/^\/+/, "");
  return new URL(basePath() + "/" + clean, window.location.href).toString();
}

/// A `ws:`/`wss:` URL for a panel-relative WebSocket path.
export function wsUrl(path: string): string {
  const url = new URL(httpUrl(path));
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  return url.toString();
}

/// Router basename (always starts with "/").
export function routerBasename(): string {
  const base = basePath();
  return base === "" ? "/" : base;
}

/// The mount prefix for links the browser opens next to the panel.
export function mountPrefix(): string {
  return basePath();
}
