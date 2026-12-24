# 面板原生的 Pi 界面

Pi（`@earendil-works/pi-coding-agent`）在面板里是一个普通品牌实例：创建、版本、
启动/停止、终端、日志、账户注入都走现有品牌管理。「打开」进入 `/pi/<instanceId>`
这个面板原生页面，不启动旧 pi-web 的 gateway/sessiond，也不经 `/i/<id>/` 挂载（agegr Host 子进程只在
`127.0.0.1` 随机回环端口监听，浏览器只走面板同源 `/api/pi-native/<id>/agegr/*` 反代）。

`/pi/<id>` 有两套可切换的前端（品牌级开关，新默认 **agegr**；逃生通道为手搓 Pi 网页前端）：

| 前端 | 设置值 | 技术栈 | 定位 |
|---|---|---|---|
| **新版（agegr Pi Web 内核）** | `agegr` | 收编的 `agegr/pi-web` 0.25.0（MIT，`brands/pi-agegr/` + `web/src/pi/agegr/`） | 默认主界面：子代理/MCP/技能/模型配置/文件预览等；去 Next.js、去自带密码页，由面板 Cookie 门禁接管 |
| **逃生通道（手搓 Pi 网页前端）** | `legacy` | `web/src/pi/legacy/` + `pi --mode rpc` | 逃生通道：上游 agegr 前端出问题时一键切回手搓页面 |

agegr 模式链路：浏览器访问 `/api/pi-native/<id>/agegr/api/...`（含 SSE、文件流与上传），由 `PiNativeApiServlet` 直接交给 `PiNativeManager.proxyAgegr` 流式反向代理到 Node 子进程（`pi-agegr-host.mjs`，仅监听 `127.0.0.1` 随机端口；`PiAgegrProcess` 与 `PiHostRuntime.materializeAgegr` 管理解包、SDK 链接与 30 分钟空闲回收）。登录页、`PI_WEB_PASSWORD`、`node-pty` 网页终端已禁用。旧版本若持久化了 `piFrontend=desktop`，读取时会自动归一为 `agegr`。

agegr Host 物化在 `<实例 home>/.hdsl-pi/agegr-host/`，启动用 `node_modules` 就在 host 旁边；进程 `cwd` 固定为实例 home，只作为面板默认工作目录/目录浏览的基准。因此 SDK/依赖的定位以 host 模块自身位置（`import.meta.url` 或已导入 SDK 的 `getPackageDir()`）为准，不能像上游 Next.js 那样依赖 `process.cwd()`，否则默认目录为实例 home 时 MCP 会被整体关闭、内置 `llama.cpp` provider 也会加载失败。

两套前端读写同一个 `PI_CODING_AGENT_DIR`（`<实例 home>/.pi/agent`），会话 JSONL、
`models.json`、`auth.json`、`settings.json` 完全共享，切换无需迁移数据。

## 架构（新版 agegr）

```text
浏览器（/pi/<id>）
   │  GET /api/pi-native/<id>/info         → { frontend: "agegr", instance, wsUrl }
   │  fetch / EventSource / 上传下载       → /api/pi-native/<id>/agegr/api/...（含 SSE、文件流）
   ▼
Java 后端
   ├─ PiNativeApiServlet（/agegr 子路径分发）→ PiNativeManager.proxyAgegr（流式反代，剥离上游 CSP/XFO/Set-Cookie）
   ├─ PiNativeManager.ensureAgegr（懒启动；账户注入；30 分钟空闲回收；E-Stop 拒绝）
   └─ PiHostRuntime.materializeAgegr（从 jar /pi-web/agegr-host/ 解包到共享缓存与实例 .hdsl-pi/agegr-host/）
          │  HTTP（仅 127.0.0.1 随机回环端口）
          ▼
Node 子进程：pi-agegr-host.mjs（brands/pi-agegr/，agegr/pi-web 0.25.0 去 Next.js 版，MIT）
   ├─ 轻量 next/server shim 跑上游 71 个 API route handler（无自带登录页、无 PI_WEB_PASSWORD、无 node-pty 网页终端）
   └─ 链接到钉住的 @earendil-works/* SDK（见下）
```

- **依赖宿主 SDK 严格配套**：agegr Host 的 `manifest.json` 钉住 `piVersion`（当前为 **1.11.0**）。
  `materializeAgegr` 比较实例 release 里实际安装的 SDK 版本与这个钉住值：完全一致时直接链接实例的
  `@earendil-works/*`；**不一致（包括更高或更低）**时统一改用共享缓存 `<data>/brands/pi-web/host-sdk/<版本>/`
  里的钉住 SDK（用 pnpm 安装 `@earendil-works/pi-coding-agent`、`pi-ai`、`pi-mcp` 三个包并链接）。
  因此：若实例装的是别的 SDK 版本且本地还没有这份缓存，首次启动 Host 需要能联网跑 pnpm（下载到
  `<data>/brands/pi-web/host-sdk/` 后离线可复用）；面板 Pi 版本选择器直接列官方
  `@earendil-works/pi-coding-agent` 版本（不受旧 `pi-web-cn` peer 范围或 `PI_WEB_PAIRS` 限制），
  想让实例直接复用自身 SDK 可把实例 SDK 升到与 Host 钉住值一致的版本。已装 release 卡片如实显示
  `installedSdk`，实例行支持「升级 SDK」「重装 / 修复」。
- **版本与旧包说明**：`piFrontend` 只保留 `agegr`（默认）与 `legacy` 两档；旧配置里的 `desktop`
  读取时自动归一为 `agegr`，`pi-desktop` 前端不再在页面入口挂载。安装时附带的
  `@chainingintention/pi-web-cn` 只服务「旧版独立 pi-web 网页」（双进程 wrapper，挂在品牌网页入口），
  与原生 `/pi/<id>` 里的 `legacy`（手搓 RPC 页面）不是同一套东西；`PiHostRuntime` 的
  `host-sdk/1.10.0` 旧兜底目录只与已弃用的 pi-desktop Host 相关。
- **与 legacy 共享数据**：两套前端读写同一个 `PI_CODING_AGENT_DIR`（`<实例 home>/.pi/agent`），
  `models.json`、`auth.json`、`settings.json` 与会话 JSONL 完全共享，切换无需迁移。
- **账户与工具链**：沿用 `PiAccountConfig` 注入 `hdsl` provider（密钥仅在子进程环境
  `HDSL_ACCOUNT_KEY`），子进程环境叠加 `BootstrapEnvironment.apply(env, true)`，
  面板自举的 Git / Python / CA / 工具链对 Host 直接可见。
- **工作目录与浏览（无头化）**：默认工作目录（含「使用默认目录」）为实例自己的隔离
  `home`（`<data>/brands/pi-web/instances/<id>/home`，由 `HDSL_PI_HOME_DIR` 指定），
  不再创建 `pi-cwd-<日期>` 目录。「浏览文件夹…」打开网页版目录浏览器
  （`WebDirectoryPicker` + `system.browseDirectories` / `system.createDirectory`），
  支持进入子目录、返回上级、新建文件夹，且严格限制在该实例 `home` 内（已有的
  `workspace/` 仅保留会话兼容，`.hdsl-pi/` 内部目录不显示、越界路径一律 `FORBIDDEN`）。
- **经典版链路（legacy）**：`web/src/pi/legacy/` 手搓页面 ⇄ HTTP/SSE ⇄ `PiNativeManager` ⇄ `pi --mode rpc`，
  `GET /bootstrap`、`GET /events`（SSE）、`POST /command` 仅在 `legacy` 模式下启动/驱动 RPC 子进程，
  子进程 stdio 通信、不监听网页 HTTP 端口；`/pi/<id>/info` 返回 `frontend: "legacy"` 时入口挂载它。

## 切换前端
## 切换前端

「设置 → 品牌实例」页签里 pi-web 品牌策略的「聊天前端」下拉（`BrandManagementPanel`）选择
「新版（agegr Pi Web 内核，推荐）」（`agegr`）或「经典逃生通道（手搓 Pi 网页前端）」（`legacy`），
保存后重新打开 `/pi/<id>`（已打开的页面刷新一次）即可，新旧共用会话与配置无需迁移。
连接失败时错误信息直接来自后端；agegr Host 的标准输出与错误日志写在实例目录的
`<data>/brands/pi-web/instances/<id>/logs/agegr-host.log`（`GET /api/pi-native/<id>/host-log`
目前读取的是旧 pi-desktop Host 的 `pi-host.log`，排查 agegr 启动问题请直接看 `agegr-host.log`）。

## 安全门禁

`PiNativeApiServlet` 与 `PiNativeWebSocket` 只面向浏览器会话，且与实例网页执行面等价：

- **登录与 Agent 票据**：REST 与 WS 都要求面板会话 Cookie（`auth.disabled=true` 的本机开发配置除外）。
  `/api/pi-native/*` 在 `AgentScopes.forbidden` 里整体对外部 agent Bearer 票据关闭——包括 `GET`
  `bootstrap`/`events`（经典分支的它们会顺手拉起 Pi 进程），任何 scope 的票据都拿不到 200；
  `/ws/*` 本身也从不接受 agent 票据。
- **开发者守卫**：`developer_guard.scope` 为 `proxy` / `instance` / `all` 时，`/pi` 与 `/pi/<id>`
  页面、`/api/pi-native/*` **全部方法**（含 `command` / `restart` / `auth` / `workspace` / `sessions`
  删除与 `bootstrap`）以及 `/ws/pi-native/*` 握手一律要求开发者提权。因为这条面直接驱动能跑
  shell 的编码 Agent，不能只锁 `instanceMutation` 里的面板实例 CRUD。`scope=off` 时不加第二因子，
  只靠面板会话本身。远端裸 HTTP 且已设开发者密码时守卫仍按 `ALL` 提升（WebSocket 升级按
  `developer_guard.scope.coversProxy()` 检查，与 `/i/*` WS 中继一致）。
- **紧急停机**：E-Stop 生效期间页面与写操作被守卫拦截，WS 握手在升级前直接回 `503`；
  `PiNativeManager.attachHost` / `sendHost` 也会实时检查 E-Stop（即使 Host 早已启动，也不能
  在停机期间继续附着或发帧）。触发 E-Stop 时会调用 `PiNativeManager.stopAll()` 停掉所有已运行的
  Pi Host、agegr Host 与 RPC 进程；该方法不关闭内部空闲回收器，因此一小时冷却结束解除后 Pi 仍能正常再启动。

## 构建与 Docker

- `brands/pi-web` 的 `npm run build` 会依次执行 `tsup` 与 `scripts/write-manifest.mjs`，
  生成 `out/host/manifest.json`（记录 `revision`、钉住的 `piVersion` 与文件清单）。
- `brands/pi-agegr` 的 `npm run build` 会执行 `scripts/generate-routes.mjs` 与 `scripts/build-host.mjs`，
  生成 `out/host/pi-agegr-host.mjs` 与 `manifest.json`（记录 `revision`、`piVersion`、上游版本与文件清单）。
- **本地打 jar 的前提**：根 `processResources` 依赖 `stagePiWebRuntime → buildPiWebHost + checkPiWebHost`
  与 `stagePiAgegrRuntime → buildPiAgegrHost + checkPiAgegrHost`。干净克隆必须先执行
  `(cd brands/pi-web && npm ci)` 与 `(cd brands/pi-agegr && npm ci --ignore-scripts)`，Gradle 才会运行
  两个 host 构建任务；对应 `node_modules` 缺失时任务会跳过，`checkPiWebHost`/`checkPiAgegrHost` 会让
  构建直接失败。已预置各自 `out/host/manifest.json` 且 build 阶段无 npm（Docker）时可直接复用。CI 的
  `build.yml`、`package.yml` 与本地 `package.sh`、`package.cmd` 都已显式安装这几处依赖。
- 根 `Dockerfile` 含独立的 `piweb` 阶段（构建 `brands/pi-web` 与 `brands/pi-agegr` 两个 host），
  `build` 阶段把两者的 `out/host` 与许可证拷入；直接 `docker compose build` 即可完整构建，无需手工预编译。

## 代码位置

- `brands/pi-agegr/`：收编的 agegr/pi-web 0.25.0 Host 源码（去 Next.js）、`LICENSE.agegr` 与 `UPSTREAM.md`。
- `brands/pi-web/`：旧 pi-desktop Host 源码、许可证与声明（仍打进 jar 供兼容内部接口，不再是默认界面）。
- `web/src/pi/main.tsx`：读取 `/info` 后动态 `import()` 分流到 `agegr/`（`mountAgegr`）或 `legacy/`（`mountLegacy`）。
- `web/src/pi/agegr/mount.tsx` 与 `web/src/pi/agegr-shims/`：把上游前端的 `fetch`/`EventSource`/资源路径
  指向 `/api/pi-native/<id>/agegr` 代理基址，并提供 Next.js 浏览器 shim。
- `src/main/java/org/jackhuang/hmcl/web/pi/`：`PiNativeManager`、`PiHostRuntime`、
  `PiHostProcess`、`PiNativeWebSocket`、`PiNativeApiServlet` 及经典版 `PiRpcProcess` 等。

## 验证

1. `(cd brands/pi-agegr && npm ci --ignore-scripts && npm run typecheck && npm run build)`；旧 Host `(cd brands/pi-web && npm ci && npm run typecheck && npm run build)`
2. `cd web && npm ci && npm run typecheck && npm run build && npm run compat && npm test`
3. `./gradlew test --tests 'org.jackhuang.hmcl.web.pi.*' --tests 'org.jackhuang.hmcl.web.brand.BrandPolicyTest'`（含 `PiAgegrProxyE2ETest`：Jetty → Node agegr 子进程端到端反代测试）
4. 打开 `/pi/<id>`：新建会话、流式回复、切换模型、文件树/预览、MCP 设置；
   切到「经典版」确认历史会话可见且可继续对话，再切回「新版」。
