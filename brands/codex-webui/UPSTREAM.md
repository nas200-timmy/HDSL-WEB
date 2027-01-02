# 上游与本地补丁清单

本目录是 [`hipldz/codex-webui-lite`](https://github.com/hipldz/codex-webui-lite) 的收编副本
（MIT,包内名 `codex-web-harness`):Codex 的轻量自托管 Web UI——Vite 7 + React 19 SPA
（`src/`)+ 自写 `node:http` 后端（`server/`,只依赖 node builtins,`sharp` 为懒加载
optional,`vite` 仅 `--dev` 动态 import)，后端按 `CODEX_HOME` 拉起
`codex app-server --stdio`(JSON-RPC)。

- 上游 commit:`832de09684d96cbf12bdc28f8099e711f7f10b3d`
- 协议:MIT（见 `LICENSE`，构建产物里也带一份)
- 收编时未拷入:`node_modules/`、`dist/`、`dist-server/`、`.git/`、`docs/`、`deploy/`

## 本地补丁（rebase 上游时逐条重打）

1. **Win7 浏览器 es2020 底线** — `vite.config.ts` 的 `build.target: "es2020"`
   （保持 `base: "./"`)。验收：`npx es-check es2020 'out/host/dist/assets/*.js' --module` 全过。
2. **CSS `:has()` 移除**(Chrome 109 不支持）:
   - `src/workspace.css`:`.tool-row:has(.tool-state.running) .tool-icon` →
     `.tool-row.running .tool-icon`;`.tool-row:not(:has(.tool-chevron)) .tool-state` →
     `.tool-row.no-chevron .tool-state`;配套 `src/components/ToolCard.tsx` 给容器加
     `running` / `no-chevron` 类。
   - `src/styles.css`:`.conversation-image:has(.image-placeholder)` →
     `.conversation-image.placeholder`;配套 `src/components/ChatImage.tsx` 在占位态加
     `placeholder` 类。
   - 验收：构建产物 `out/host/dist/` 内 grep 不到 `:has(`。
   - 已核查 `color-mix(`(editor.css / workspace.css / styles.css / office/viewer.css):
     Chrome 109 / FF 115 均支持，**不改**。
3. **公网前缀与路由前缀分离** — `server/config.ts` 新增
   `CODEX_WEB_PUBLIC_BASE_PATH`(`config.publicBasePath`，未设置时为 `null`),`server/index.ts`
   的 `meta()` 上报 `config.publicBasePath ?? config.basePath`。
   原因：面板反向代理把 `/i/<id>` 挂载**剥掉**再转发，服务端路由必须跑在 `/`；但前端少数
   绝对路径请求（`/api/files/download|preview|raw`、`/api/generated-images/raw`、
   `/attachments/…`、AgentsDrawer 的 `/api/actions`）按 `meta.basePath` 拼前缀，不上报真实
   挂载就会逃逸到面板根。
4. **`CODEX_BIN`** — `server/codex/client.ts` 的 `startProcess()` 优先读
   `process.env.CODEX_BIN`(codex 原生二进制绝对路径，win32 的 comspec 包装同理）；未设置时
   保持上游按 PATH 解析。面板按实例 release 锁定平台二进制，不依赖 PATH 里的 node 版本。
5. **构建脚本** — `scripts/build-host.mjs`（新增）与 `package.json` 的 `build:host`:
   vite build → `scripts/compress.mjs` 预压缩 → esbuild 后端单文件
   （`--external:sharp --external:vite`，带 createRequire banner)→
   `out/host/{server/codex-web-host.mjs, dist/**, LICENSE, manifest.json}`。
   manifest 的 `files` 是整棵树相对路径、`revision` 是全内容 sha256，供 Java
   `CodexWebRuntime` 物化。目录契约：bundle 在 `server/` 下，因为后端用
   `dirname(import.meta.url)/..` 找 `dist/`。`vite` 构建直接经 `process.execPath` 跑
   `node_modules/vite/bin/vite.js`，不走 `.bin/vite.cmd`，避免 Windows Node 22 无 shell 启动
   `.cmd` 抛 `EINVAL` 导致打包失败。

## 刻意不改的地方

- 不混淆、不 minify 后端 bundle（保持可审计，与上游一致）。
- `permission` 默认值（`ask`）不改源码——由面板在实例 `CODEX_HOME/web-ui/settings.json`
  首次写入 `{"permission":"config"}` 决定（容器无 bwrap，详见面板 `CodexSource`)。
- SSE / 审批 / 文件上传的行为与上游一致；CSRF(`http-policy.ts` 的 Origin==Host 检查）
  与面板公网 Host 透传天然吻合，未动。
