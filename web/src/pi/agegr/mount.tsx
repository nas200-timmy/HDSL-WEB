// @ts-nocheck -- vendored agegr/pi-web React 19 sources compiled by Vite under panel React 18.
import { Suspense } from "react";
import { createRoot } from "react-dom/client";
import "./agegr-globals.css";
import { AppShell } from "./components/AppShell";
import { I18nProvider } from "./hooks/useI18n";

let redirecting = false;

function redirectToPanelLogin(): void {
  if (redirecting) return;
  redirecting = true;
  const baseTag = document.querySelector("base");
  const base = baseTag ? baseTag.getAttribute("href") || "/" : "/";
  const prefix = base === "/" ? "" : base.replace(/\/$/, "");
  const next = encodeURIComponent(window.location.pathname + window.location.search);
  window.location.href = `${prefix}/login?next=${next}`;
}

/** Installs same-origin API routing + panel session guard for the agegr bundle. */
export function installAgegrBridge(instanceId: string): void {
  const apiPrefix = `${import.meta.env.BASE_URL || "/"}api/pi-native/${encodeURIComponent(instanceId)}/agegr/api/`.replace(/\/{2,}/g, "/");
  (window as unknown as { __PI_AGEGR_API_PREFIX__: string }).__PI_AGEGR_API_PREFIX__ = apiPrefix;

  const nativeFetch = window.fetch.bind(window);
  window.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    let target: RequestInfo | URL = input;
    if (typeof input === "string" && input.startsWith("/api/") && !input.startsWith("/api/pi-native/")) {
      target = apiPrefix + input.slice(5);
    } else if (input instanceof URL && input.origin === window.location.origin && input.pathname.startsWith("/api/")) {
      target = apiPrefix + input.pathname.slice(5) + input.search + input.hash;
    }
    const response = await nativeFetch(target, { credentials: "same-origin", ...init });
    if (response.status === 401) {
      // Check panel session to distinguish an agent refusal from panel sign-out.
      void nativeFetch(`${import.meta.env.BASE_URL || "/"}api/auth/status`, { credentials: "same-origin", cache: "no-store" })
        .then((r) => { if (r.status === 401) redirectToPanelLogin(); })
        .catch(() => {});
    }
    return response;
  };

  const NativeEventSource = window.EventSource;
  window.EventSource = class extends NativeEventSource {
    constructor(url: string | URL, eventSourceInitDict?: EventSourceInit) {
      let target = url;
      if (typeof url === "string" && url.startsWith("/api/") && !url.startsWith("/api/pi-native/")) {
        target = apiPrefix + url.slice(5);
      }
      super(target, eventSourceInitDict);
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
          if (typeof v === "string" && v.startsWith("/api/") && !v.startsWith("/api/pi-native/")) {
            v = apiPrefix + v.slice(5);
          }
          origSet.call(this, v);
        },
      });
    }
  }

  const nativeOpen = window.open.bind(window);
  window.open = ((url?: string | URL, target?: string, features?: string) => {
    if (typeof url === "string" && url.startsWith("/api/") && !url.startsWith("/api/pi-native/")) {
      return nativeOpen(apiPrefix + url.slice(5), target, features);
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
