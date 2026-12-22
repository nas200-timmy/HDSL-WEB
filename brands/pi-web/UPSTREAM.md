# Upstream provenance

- Project: `DLYZZT/pi-desktop`
- Release: `v0.8.0`
- Archive: `https://codeload.github.com/DLYZZT/pi-desktop/zip/refs/tags/v0.8.0`
- License: Apache License 2.0 (see `LICENSE`, `NOTICE`, `THIRD_PARTY_NOTICES.md`)

## Vendored layout

| Panel path | Upstream path | Notes |
|---|---|---|
| `brands/pi-web/src/agent-host/` | `src/agent-host/` | Unmodified (`*.test.mjs` omitted) |
| `brands/pi-web/src/contract/` | `src/contract/` | `desktop.ts`: `isDesktop: true` widened to `boolean` for the web build; mirrored to `web/src/pi/contract/` |
| `brands/pi-web/src/shared/` | `src/shared/` | Unmodified (`*.test.mjs` omitted); mirrored to `web/src/pi/shared/` |
| `brands/pi-web/src/toolchains/` | `src/main/toolchains/` | `../../shared/` → `../shared/`; Electron-only `electron-runtime-fetch.ts` omitted |
| `brands/pi-web/src/host-main/` | `src/main/ui-state-patch.ts`, `src/main/managed-process/{capability,reaper,reaper-journal}.ts` | Unmodified |
| `brands/pi-web/src/web/` | New | stdio RPC host, in-process main services, instance-scoped directory handlers (`host-directories.ts`), Feishu SDK stub |
| `web/src/pi/desktop/` | `src/renderer/` | Web `piBridge` (`web/bridge.ts`), React 18 `inert`/`RefObject` adjustments, lightweight `ProviderIcon.tsx`, inline host log error card (`App.tsx`), path-input directory fallback (`ProjectPicker.tsx`), desktop-only tabs/panels/background-mode/installers hidden when `!isDesktop` |
