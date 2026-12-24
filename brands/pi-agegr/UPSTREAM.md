# Upstream provenance — agegr/pi-web

- Project: `agegr/pi-web`
- Upstream version: `0.25.0` (Pi SDK `1.11.0`, MIT License)
- Source archive: `https://codeload.github.com/agegr/pi-web/tar.gz/refs/heads/main` (0.25.0 release line)
- License: MIT, Copyright (c) 2026 agegr — see `LICENSE.agegr` here and `web/src/pi/agegr/LICENSE`.
- Parallel coexistence: The escape hatch is the hand-written classic Pi web page (`web/src/pi/legacy/` + `pi --mode rpc`) at `piFrontend = "legacy"`; `piFrontend` only accepts `"agegr"` or `"legacy"` (legacy `"desktop"` policy values heal to `"agegr"`). `agegr` is the default `piFrontend` value for new installations; existing users can switch at any time in **设置 → 品牌实例 → Pi 策略 → 聊天前端**.

## Vendored layout

| Location | Upstream path | Notes |
|---|---|---|
| `brands/pi-agegr/lib/` | `lib/` | Server-side Pi SDK orchestration (`rpc-manager.ts`, `session-reader.ts`, etc.); `*.test.mjs` omitted; `terminal-manager.ts` is dead code except debug stats and never spawns PTYs because terminal routes are disabled. |
| `brands/pi-agegr/app/api/` | `app/api/` | Route handlers invoked directly by `src/host-server.ts` (71 routes enabled). `web-auth` and `terminal` routes are disabled. |
| `brands/pi-agegr/shim/next-server.ts` | — | Minimal `NextResponse` / `NextRequest` shim backed by standard `Response`/`Request` (no Next.js server). |
| `brands/pi-agegr/src/host-server.ts` | — | Plain `node:http` server on `127.0.0.1:0` (ephemeral port); prints `{"type":"agegr_ready","port":N}` once ready. |
| `web/src/pi/agegr/` | `components/`, `hooks/`, `lib/` (client subset) | Compiled directly by panel Vite into a lazy chunk loaded only on `/pi/<id>` when `frontend === "agegr"`. `@/` imports rewritten to relative paths; `// @ts-nocheck` header added because upstream targets React 19 types while panel `web` uses React 18 types. |
| `web/src/pi/agegr-shims/` | — | `next/navigation`, `next/dynamic`, `next/image` shims for Vite build. |
| `web/public/pi-agegr/` | `public/icons`, `public/provider-icons.svg` | Static icons referenced by the frontend. |

## HDSL modifications

1. **De-Next.js**: no Next.js server, no RSC, no `app/layout.tsx`, no `app/login`, no `proxy.ts`, no Service Worker registration (`PwaRegistration` is only in upstream `layout.tsx`, not mounted). Built with esbuild (host) and Vite (frontend).
2. **Authentication / security**: `PI_WEB_PASSWORD` is never set and `web-auth` routes return 404; all browser requests go through `/api/pi-native/<id>/agegr/...` proxied by `PiNativeApiServlet` → `PiNativeManager.proxyAgegr` to the loopback Node child. Panel Cookie session auth, `AgentScopes` external-token ban, `DeveloperGuardFilter`, and E-Stop apply unchanged. Upstream `request-security` Host/Origin checks still run inside the Node child against `Host: 127.0.0.1:<port>`. Upstream CSP / X-Frame-Options / Set-Cookie headers are stripped in the proxy so the app runs inside the panel origin.
3. **Terminal disabled**: `node-pty` is not installed at runtime (`esbuild external`, `@types` shim only) and `/api/terminal/*` routes are omitted. Users can use the panel's own terminal page for shell access.
4. **Working directory and data**: `PI_CODING_AGENT_DIR` is `<instance home>/.pi/agent` and `HOME` is set to `<instance home>`, sharing sessions, `models.json`, `auth.json` and `settings.json` with the other Pi frontends. `allowFileRoot(home)` pre-authorizes reading files inside the instance home.
5. **Web Push**: upstream VAPID web-push routes remain present in the host but push delivery to a service worker is inert because no service worker is registered on `/pi/<id>`.
