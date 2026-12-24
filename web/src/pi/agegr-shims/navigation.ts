// Minimal next/navigation shim for the panel's agegr mount (always `/pi/<id>`).
import { useSyncExternalStore } from "react";

let snapshotSearch = window.location.search;
const listeners = new Set<() => void>();

function notify() {
  snapshotSearch = window.location.search;
  for (const l of listeners) l();
}
window.addEventListener("popstate", notify);

function subscribe(l: () => void) {
  listeners.add(l);
  return () => { listeners.delete(l); };
}

export function useRouter() {
  return {
    push: (url: string) => navigate(url, "push"),
    replace: (url: string, _opts?: { scroll?: boolean }) => navigate(url, "replace"),
    back: () => window.history.back(),
    forward: () => window.history.forward(),
    refresh: () => notify(),
  };
}

function navigate(url: string, mode: "push" | "replace") {
  const target = new URL(url, window.location.href);
  // Keep navigation scoped to this Pi page (never escape to `/` of agegr).
  const path = target.pathname === "/" || target.pathname.startsWith("/api") ? window.location.pathname : target.pathname;
  const nextUrl = path + target.search + target.hash;
  if (mode === "replace") window.history.replaceState(window.history.state, "", nextUrl);
  else window.history.pushState(window.history.state, "", nextUrl);
  notify();
}

const cache = new Map<string, URLSearchParams>();
export function useSearchParams(): URLSearchParams {
  const search = useSyncExternalStore(subscribe, () => snapshotSearch, () => snapshotSearch);
  let params = cache.get(search);
  if (!params) {
    params = new URLSearchParams(search);
    if (cache.size > 32) cache.clear();
    cache.set(search, params);
  }
  return params;
}
