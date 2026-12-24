# 面板原生的 Pi 界面

Pi（`@earendil-works/pi-coding-agent`）在面板里是一个普通品牌实例：创建、版本、
启动/停止、终端、日志、账户注入都走现有品牌管理。「打开」进入 `/pi/<instanceId>`
这个面板原生页面，不占用额外 loopback 端口，也不启动 pi-web 的 gateway/sessiond。

`/pi/<id>` 有两套可切换的前端（品牌级开关，新默认 **agegr**；逃生通道为手搓 Pi 网页前端）：

| 前端 | 设置值 | 技术栈 | 定位 |
|---|---|---|---|
| **新版（agegr Pi Web 内核）** | `agegr` | 收编的 `agegr/pi-web` 0.25.0（MIT，`brands/pi-agegr/` + `web/src/pi/agegr/`） | 默认主界面：子代理/MCP/技能/模型配置/文件预览等；去 Next.js、去自带密码页，由面板 Cookie 门禁接管 |
| **逃生通道（手搓 Pi 网页前端）** | `legacy` | `web/src/pi/legacy/` + `pi --mode rpc` | 逃生通道：上游 agegr 前端出问题时一键切回手搓页面 |

agegr 模式链路：浏览器访问 `/api/pi-native/<id>/agegr/api/...`（含 SSE、文件流与上传），由 `PiNativeApiServlet` 直接交给 `PiNativeManager.proxyAgegr` 流式反向代理到 Node 子进程（`pi-agegr-host.mjs`，仅监听 `127.0.0.1` 随机端口；`PiAgegrProcess` 与 `PiHostRuntime.materializeAgegr` 管理解包、SDK 链接与 30 分钟空闲回收）。登录页、`PI_WEB_PASSWORD`、`node-pty` 网页终端已禁用。旧版本若持久化了 `piFrontend=desktop`，读取时会自动归一为 `agegr`。

agegr Host 物化在 `<实例 home>/.hdsl-pi/agegr-host/`，启动用 `node_modules` 就在 host 旁边；进程 `cwd` 固定为实例 home，只作为面板默认工作目录/目录浏览的基准。因此 SDK/依赖的定位以 host 模块自身位置（`import.meta.url` 或已导入 SDK 的 `getPackageDir()`）为准，不能像上游 Next.js 那样依赖 `process.cwd()`，否则默认目录为实例 home 时 MCP 会被整体关闭、内置 `llama.cpp` provider 也会加载失败。

两套前端读写同一个 `PI_CODING_AGENT_DIR`（`<实例 home>/.pi/agent`），会话 JSONL、
`models.json`、`auth.json`、`settings.json` 完全共享，切换无需迁移数据。

## 架构（新版 desktop）

```text
浏览器（/pi/<id>）
   │  GET /api/pi-native/<id>/info         → { frontend, instance, wsUrl }
   │  WS  /ws/pi-native/<id>（Cookie 鉴权 + E-Stop + 开发者守卫门禁，WireMessage JSON）
   ▼
Java 后端
   ├─ PiNativeApiServlet / PiNativeWebSocket
   ├─ PiNativeManager（按 piFrontend 选择子进程；账户注入；30 分钟空闲回收）
   ├─ PiHostRuntime（从 jar /pi-web/host/ 解出 Host，链接实例 node_modules）
   └─ PiHostProcess（stdin/stdout 换行 JSON 字节泵；不解析 Pi 业务字段）
          │  stdin / stdout：WireMessage（request / response / subscribe / unsubscribe / event）
          ▼
Node 子进程：pi-host.mjs（brands/pi-web/src/web/host-stdio.ts）
   ├─ createRpcServer() + registerHandlers() + startSessionWatcher()
   ├─ host-services.ts：进程内 parentPort 回环 → 纯 Node ToolchainManager / ManagedProcessReaper / ui-state.json
   └─ @earendil-works/pi-coding-agent（复用实例 release 的 node_modules）
```

- **Java 只做字节泵**：上行帧校验 JSON 对象且 ≤ 16 MiB 后写入子进程 stdin；下行按行
  广播给该实例的所有 WS 观察者，慢观察者队列（4096）满即断开，前端重连后重新拉取状态。
- **零 Electron、零额外端口**：`brands/pi-web/` 只保留纯 Node 的 `agent-host`、
  `contract`、`shared`、`toolchains` 与 `managed-process` 能力/回收器；飞书 SDK、
  自动更新、原生 `WebContentsView` 浏览器在 Web 版打桩并隐藏入口。
- **SDK 复用与 pnpm 兼容**：jar 只内嵌约 2 MB 的 `pi-host.mjs` 与 worker chunk；实例启动时
  `PiHostRuntime` 在 `<home>/.hdsl-pi/host/` 下生成实体 `node_modules/` 目录，逐个软链
  `@earendil-works/*`（同时扫描 `<release>/node_modules/@earendil-works`、
  `.pnpm/node_modules/@earendil-works` 与 `.pnpm/@earendil-works+*`，兼容 pnpm 默认的
  非提升布局；Windows 无符号链接权限时自动用目录 junction，再退化为复制）。
- **旧实例零干预升级 + 版本限制解除**：pi-desktop v0.8.0 钉住 Pi SDK `1.10.0`。
  - 面板 Pi 品牌的版本目录直接来自官方 `@earendil-works/pi-coding-agent`（不再被旧网页壳
    `@chainingintention/pi-web-cn` 的 peer 范围或 `PI_WEB_PAIRS` 白名单卡住），上游发布
    新版 TUI 后即可直接在版本下拉中安装；完整安装会附带最新的 `pi-web-cn` 作为经典网页
    逃生通道（pnpm 安装时放宽 `strict-peer-dependencies`）。
  - 已安装的 release 卡片如实显示磁盘上的 `installedSdk`；旧实例行内会出现「升级 SDK 到
    x.y.z」按钮，已装版本也可随时「重装 / 修复」（重装旧标签 `2.202611.8` 会把其 SDK 升到
    配对表钉住的 `1.10.0`）。
  - 若不重装 release，`PiHostRuntime` 也会在该实例 SDK 低于 `1.10.0` 时自动把钉住版本的
    SDK 安装到共享缓存 `<data>/brands/pi-web/host-sdk/1.10.0/` 并复用（日志在
    `<data>/brands/pi-web/logs/host-sdk-install.log`）。
- **账户与工具链**：沿用 `PiAccountConfig` 注入 `hdsl` provider（密钥仅在子进程环境
  `HDSL_ACCOUNT_KEY`），子进程环境叠加 `BootstrapEnvironment.apply(env, true)`，
  面板自举的 Git / Python / CA / 工具链对 Host 直接可见。
- **工作目录与浏览（无头化）**：默认工作目录（含「使用默认目录」）为实例自己的隔离
  `home`（`<data>/brands/pi-web/instances/<id>/home`，由 `HDSL_PI_HOME_DIR` 指定），
  不再创建 `pi-cwd-<日期>` 目录。「浏览文件夹…」打开网页版目录浏览器
  （`WebDirectoryPicker` + `system.browseDirectories` / `system.createDirectory`），
  支持进入子目录、返回上级、新建文件夹，且严格限制在该实例 `home` 内（已有的
  `workspace/` 仅保留会话兼容，`.hdsl-pi/` 内部目录不显示、越界路径一律 `FORBIDDEN`）。
- **经典版链路（legacy）**：保持原有 `React ⇄ HTTP/SSE ⇄ PiNativeManager ⇄ pi --mode rpc`
  不变；`GET /bootstrap`、`/events`、`POST /command` 等仅在 `legacy` 模式下启动 RPC 子进程。

## 切换前端

「设置 → 品牌实例 → pi-web 策略 → 聊天前端」选择「新版（pi-desktop 内核）」或
「经典版（手搓 Pi 页面）」，保存后重新打开 `/pi/<id>` 即可（已打开的页面刷新一次）。
旧 SDK 实例首次打开新版时会自动补齐共享 SDK（见上）；连接失败时错误卡片会直接显示
后端返回的原因，并可点「查看实例日志」内联读取 `logs/pi-host.log` 尾部
（`GET /api/pi-native/<id>/host-log`）。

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
  Pi Host 与 RPC 进程；该方法不关闭内部空闲回收器，因此一小时冷却结束解除后 Pi 仍能正常再启动。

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

- `brands/pi-web/`：收编的上游 Host 源码、许可证、`NOTICE` 与 `UPSTREAM.md`（改动清单）。
- `web/src/pi/main.tsx`：读取 `/info` 后动态 `import()` 分流到 `desktop/` 或 `legacy/`。
- `web/src/pi/desktop/web/bridge.ts`：浏览器版 `PiBridge`，用原生 `MessageChannel` 把
  `/ws/pi-native/<id>` 适配成上游 `api-client.ts` 期望的 `MessagePort`。
- `src/main/java/org/jackhuang/hmcl/web/pi/`：`PiNativeManager`、`PiHostRuntime`、
  `PiHostProcess`、`PiNativeWebSocket`、`PiNativeApiServlet` 及经典版 `PiRpcProcess` 等。

## 验证

1. `cd brands/pi-web && npm ci && npm run typecheck && npm run build && node scripts/smoke-host.mjs`
2. `cd web && npm ci && npm run typecheck && npm run build && npm run compat && npm test`
3. `./gradlew test --tests 'org.jackhuang.hmcl.web.pi.*' --tests 'org.jackhuang.hmcl.web.brand.BrandPolicyTest'`
4. 打开 `/pi/<id>`：新建会话、流式回复、切换模型、文件树/预览、MCP 设置；
   切到「经典版」确认历史会话可见且可继续对话，再切回「新版」。
