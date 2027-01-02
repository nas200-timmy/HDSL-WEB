// @ts-nocheck -- vendored agegr/pi-web React 19 sources compiled by Vite under panel React 18.
import { Suspense } from "react";
import { createRoot } from "react-dom/client";
import "./agegr-globals.css";
import { AppShell } from "./components/AppShell";
import { I18nProvider } from "./hooks/useI18n";
import { basePath, withBase } from "../../base";

let redirecting = false;

function redirectToPanelLogin(): void {
  if (redirecting) return;
  redirecting = true;
  // 与 RequireAuth 的 state.from 一致：next 用去掉挂载点 basename 后的路由内路径，
  // 登录页交给带 basename 的 <Navigate> 拼回一次前缀，避免 /panel/panel/...。
  const base = basePath().replace(/\/+$/, "");
  let routerPath = window.location.pathname;
  if (base && (routerPath === base || routerPath.startsWith(base + "/"))) {
    routerPath = routerPath.slice(base.length) || "/";
  }
  const next = encodeURIComponent(routerPath + window.location.search);
  window.location.href = `${withBase("/login")}?next=${next}`;
}

/** Installs same-origin API routing + panel session guard for the agegr bundle. */
export function installAgegrBridge(instanceId: string): void {
  // Keep upstream SSE consumers on main-thread EventSource (rewritten below) rather than
  // a cross-instance SharedWorker whose root /api/streams fetches cannot be bridged.
  try {
    Object.defineProperty(window, "SharedWorker", { configurable: true, writable: true, value: undefined });
  } catch {
    // Ignore environments that disallow redefining SharedWorker.
  }
  const apiPrefix = withBase(`/api/pi-native/${encodeURIComponent(instanceId)}/agegr/api/`);
  (window as unknown as { __PI_AGEGR_API_PREFIX__: string }).__PI_AGEGR_API_PREFIX__ = apiPrefix;

  const rewriteUrl = (raw: string): string => {
    if (typeof raw !== "string" || !raw.startsWith("/")) return raw;
    if (raw.startsWith("/api/pi-native/")) return raw;
    if (raw.startsWith("/api/")) return apiPrefix + raw.slice(5);
    if (raw.startsWith("/pi-agegr/")) return withBase(raw);
    if (raw.startsWith("/icons/") || raw === "/provider-icons.svg" || raw.startsWith("/provider-icons.svg?")) {
      return withBase("/pi-agegr" + raw);
    }
    return raw;
  };
  const isBridgeableAttr = (qualifiedName: string): boolean => {
    const local = qualifiedName.toLowerCase().replace(/^.*:/, "");
    return local === "src" || local === "href" || local === "poster";
  };

  const nativeFetch = window.fetch.bind(window);
  window.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    let target: RequestInfo | URL = input;
    if (typeof input === "string") {
      target = rewriteUrl(input);
    } else if (input instanceof URL && input.origin === window.location.origin) {
      const nextPath = rewriteUrl(input.pathname);
      if (nextPath !== input.pathname) target = nextPath + input.search + input.hash;
    }
    const response = await nativeFetch(target, { credentials: "same-origin", ...init });
    if (response.status === 401) {
      // Check panel session to distinguish an agent refusal from panel sign-out.
      void nativeFetch(withBase("/api/auth/status"), { credentials: "same-origin", cache: "no-store" })
        .then((r) => { if (r.status === 401) redirectToPanelLogin(); })
        .catch(() => {});
    }
    return response;
  };

  const NativeEventSource = window.EventSource;
  window.EventSource = class extends NativeEventSource {
    constructor(url: string | URL, eventSourceInitDict?: EventSourceInit) {
      super(typeof url === "string" ? rewriteUrl(url) : url, eventSourceInitDict);
    }
  };

  for (const Ctor of [window.HTMLImageElement, window.HTMLIFrameElement, window.HTMLSourceElement, window.HTMLMediaElement]) {
    const desc = Object.getOwnPropertyDescriptor(Ctor.prototype, "src");
    if (desc && desc.set && desc.get) {
      const origSet = desc.set;
      Object.defineProperty(Ctor.prototype, "src", {
        configurable: true,
        get: desc.get,
        set(v: string) {
          origSet.call(this, typeof v === "string" ? rewriteUrl(v) : v);
        },
      });
    }
  }

  for (const Ctor of [window.HTMLAnchorElement, window.HTMLLinkElement]) {
    const desc = Object.getOwnPropertyDescriptor(Ctor.prototype, "href");
    if (desc && desc.set && desc.get) {
      const origSet = desc.set;
      Object.defineProperty(Ctor.prototype, "href", {
        configurable: true,
        get: desc.get,
        set(v: string) {
          origSet.call(this, typeof v === "string" ? rewriteUrl(v) : v);
        },
      });
    }
  }

  // React 18 sets src/href via setAttribute (mustUseProperty=false), bypassing property setters.
  const nativeSetAttribute = Element.prototype.setAttribute;
  Element.prototype.setAttribute = function (qualifiedName: string, value: string): void {
    if (isBridgeableAttr(qualifiedName) && typeof value === "string") {
      value = rewriteUrl(value);
    }
    nativeSetAttribute.call(this, qualifiedName, value);
  };
  const nativeSetAttributeNS = Element.prototype.setAttributeNS;
  Element.prototype.setAttributeNS = function (namespace: string | null, qualifiedName: string, value: string): void {
    if (isBridgeableAttr(qualifiedName) && typeof value === "string") {
      value = rewriteUrl(value);
    }
    nativeSetAttributeNS.call(this, namespace, qualifiedName, value);
  };

  const nativeOpen = window.open.bind(window);
  window.open = ((url?: string | URL, target?: string, features?: string) => {
    if (typeof url === "string") {
      return nativeOpen(rewriteUrl(url), target, features);
    }
    return nativeOpen(url, target, features);
  }) as typeof window.open;
}

export function mountAgegr(root: HTMLElement, instanceId: string): void {
  installAgegrBridge(instanceId);
  document.documentElement.classList.add("pi-agegr-host");
  createRoot(root).render(
    <Suspense>
      <I18nProvider waitForLocale>
        <AppShell />
      </I18nProvider>
    </Suspense>,
  );
}
