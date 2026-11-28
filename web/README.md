# web/ — HDSL-web 面板 SPA（重写版）

这个前端是**从零重写**的（实验仓库 `HDSL-web-copy` 的替换前端），不基于被删除的
旧 Vite + React 面板源码。所有契约都直接对着后端 servlet 接线：
`org.jackhuang.hmcl.web.*`（路由、JSON 形状、WS 协议、两套加密信封）。

## 技术栈

- Vite 6 + React 18 + TypeScript（strict），`react-router-dom` v6
- `@xterm/xterm` + `@xterm/addon-fit` — 原地终端（PTY over WebSocket）
- `@noble/curves` / `@noble/ciphers` / `@noble/hashes` — 两套加密信封（见下）
- `react-markdown` + `remark-gfm` + `remark-math` + `rehype-katex` — 聊天 markdown
- `katex` — 同时是 Gradle `syncKatexAssets` 的资源来源（node_modules/katex/dist）

## 构建与接线

| 命令 | 作用 |
|---|---|
| `npm run dev` | Vite dev server（`/api`、`/ws`、`/i`、`/plain` 代理到 `HDSL_DEV_TARGET`，默认 127.0.0.1:3080） |
| `npm run build` | `prebuild`(sync-assets) → `tsc --noEmit` → `vite build` → `dist-ssr/render-markdown.cjs` |
| `npm run typecheck` | 只跑 TS |
| `npm run compat` | 兼容底线闸门：产物 JS 按 es2020 重解析、CSS 特性黑名单、内联闸门脚本必须 ES5（docs/compatibility.md） |

Gradle 侧（`build.gradle.kts`，未改动）：

- `buildWeb` 跑 `npm run build`；`syncWebDist` 把 `dist/` 同步进
  `src/main/resources/web`（gitignored 构建产物）；
- `syncKatexAssets` 从 `node_modules/katex/dist` 取 `katex.min.css` + fonts；
- `syncWebLegacySsr` 把 `dist-ssr/` 同步给 `MarkdownSsr`（legacy `/plain` 表面的
  服务端 markdown 渲染器，stdin `{"content","sources"}` → stdout HTML 片段）。

Dockerfile 的 web 阶段无需改动：`prebuild` 钩子（`scripts/sync-assets.mjs`）从
`../src/main/resources/assets/img` 同步壁纸与图标到 `public/assets-img`，
dist 断言（`assets-img/wallpapers/2021-08-26.jpg`）因此成立。

## 运行时路径与子路径挂载

`StaticServlet` 在 index.html 注入 `<base href>` 与 `window.__HDSL_BASE__`。
前端所有运行时路径（API、WS、路由 basename、`/i/<id>/` 链接、壁纸）都经
`src/lib/base.ts` 解析，**不允许硬编码根绝对路径**；构建产物里的 `="/assets…"`
引用由 StaticServlet 在子路径挂载时重写。

## API 层（src/api/）

按 servlet 一一对应的薄封装，全部走 `src/lib/http.ts`（统一 401 → 回登录页、
403 `developer_elevation_required` → 弹开发者提权框）：

| 模块 | 后端 |
|---|---|
| `auth.ts` | ApiServlet（/api/auth/*、/api/health、/api/crypto/*） |
| `instances.ts` | InstancesApiServlet（CRUD、install/launch/stop、logs/open/reveal、terminal、plugins/tui-plugins、sessions/skills、export） |
| `brands.ts` | BrandApiServlet（capabilities、versions/install、实例 CRUD、launch/stop/open/logs/terminal） |
| `zcode.ts` | ZcodeApiServlet |
| `tasks.ts` | TasksApiServlet（list/get/cancel/approve） |
| `accounts.ts` | AccountsApiServlet（key 只写不读，走密码信封） |
| `chat.ts` | ChatApiServlet（会话/消息/重生成/取消/分叉/导入导出/设置；支持 `X-HDSL-Chat` 加密信封） |
| `catalog.ts` | Versions/Vendors/Models/Plugins/Dsh/Packs/Exports/Wallpapers/Doctor |
| `node.ts` `bootstrap.ts` | NodeApiServlet、BootstrapApiServlet |
| `settings.ts` | Registry/TLS/Certificates/ACME/品牌策略/日志保留/plain 开关/network trust |
| `developer.ts` | DeveloperApiServlet（elevate/extend/revoke、密码、web-shell、agent grants） |
| `transcode.ts` `mc.ts` | TranscodeApiServlet、McApiServlet（含 /api/mc/preview） |

## 两套加密（src/lib/crypto.ts）

对照 `org.jackhuang.hmcl.web.crypto`，都是 X25519 + HKDF-SHA256 +
ChaCha20-Poly1305（AAD = info 字符串，base64url 无填充）：

- **密码信封 v1**：`GET /api/crypto/password-key` → HKDF salt=keyId、
  info=`hdsl-web-password-v1`。login/setup/改密/开发者密码/账户 apiKey 全部走信封。
- **聊天信道**：`POST /api/crypto/chat-key` → HKDF salt=channelId、
  info=`hdsl-web-chat-v1`，64 字节拆 c2s/s2c。REST 带 `X-HDSL-Chat` 头收发
  `{v,n,ct}` 信封；WS 上 `chat`/`chat:<id>` topic 的帧是 `{"type":"enc",…}`。

## WS 网关（src/lib/ws.ts）

`/ws`：JSON 文本帧。`subscribe/unsubscribe`（不带 topics = 全量）、
`chat-hello`（绑定聊天信道，`chat_key_required` 时自动重握手）、
`acp-start/prompt/cancel/stop`。收到的总线事件：`instance-state`、`log`、
`task`、`instance-created/updated/deleted`、`accounts-changed`、`chat-*`、`acp-*`。
断线指数退避重连（500ms → 15s）。

终端另走 `/ws/terminal/<ticket>`（一次性票据，`POST …/terminal` 获取）：
客户端二进制帧 = 输入，文本帧 `{"type":"resize","cols","rows"}`；服务端二进制帧
= 输出，文本帧 `ready` / `exit`。关窗 = detach，重连发新票据并回放。

## 页面（src/pages/）

登录/首启初始化、总览（系统指标 + GPU）、dsh 实例（列表 + 详情：概览/日志/终端/
会话/技能/插件/ACP 控制台）、品牌实例（含 ZCode 伪品牌页）、聊天（加密流式）、
任务（批准/取消）、账户、下载、Node.js、运行环境（bootstrap 账本）、体检、
转码（feature/队列/运行时）、整合包、导出、设置（通用/TLS/证书库/ACME/开发者/
品牌源/壁纸/账户）。

## 已知边界（有意为之）

- 转码批量工作台、Minecraft、种子地图只有 API 层与最小页面/入口，没有完整 UI；
- ACME 与品牌策略页是当前生效值的只读视图 + 关键动作（编辑走 REST）；
- 附件上传、联网搜索选择器、会话分叉 UI、聊天设置页未做（API 已接）；
- 旧前端的 HMCL 视觉复刻/Material You 主题不在重写范围内，本版是自有深色设计。
