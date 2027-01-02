# 全量模块与数据布局（战术）

这张图是**模块级全量**：把边缘、API、控制面服务、实例运行时、进程/PTY、`/data` 和外部依赖放在一张图上。它不展开到类和方法；单个品牌或单个下载器的细节看 `flows/`。

> 图较大，建议在 GitHub 里点开全屏查看。节点 ID 是给 Mermaid 用的，标签才是给人看的。

```mermaid
flowchart LR
  subgraph client["客户端"]
    direction TB
    spa["React SPA<br/>web/src"]
    pages["页面<br/>实例 · dsh · 品牌 · MC<br/>转码/媒体 · 聊天 · Pi · Studio"]
    wsclient["WebSocket 客户端"]
  end

  subgraph edge["Jetty 边缘 :3080"]
    direction TB
    static["StaticServlet<br/>SPA 静态资源"]
    authf["AuthFilter<br/>会话 / Agent 票据"]
    guard["DeveloperGuardFilter<br/>提权 / E-Stop"]
    mcfilter["McFeatureFilter<br/>/api/mc/* 门（关闭即 404）"]
    tcfilter["TranscodeFeatureFilter<br/>/api/transcode/* 门（关闭即 404）"]
    proxy["InstanceProxyServlet<br/>/i/* + WS 中继"]
    wsgw["WsGateway<br/>/ws/*"]
    termws["TerminalWebSocket<br/>/ws/terminal/*"]
    piws["PiNativeWebSocket<br/>/ws/pi-native/{id}"]
    pigate["WsUpgradeAuthGate + 开发者守卫<br/>E-Stop · 提权检查（不经过 Filter）"]
    apiguard["ApiGuardFilter<br/>JSON 500"]
  end

  subgraph apilayer["API 层"]
    direction TB
    api["System · Auth · Instances · Versions<br/>Tasks · Node · Bootstrap · Plugins · Dsh<br/>Packs · Exports · Doctor · Accounts<br/>Vendors · Models · ZCode · Brands<br/>Developer · Settings · Network<br/>Wallpapers · MC · Transcode/Media · Chat<br/>Pi 原生 · MiniMax 工作台 · Rescue 外部调用 · Comfy · Studio 内部"]
  end

  subgraph services["控制面服务"]
    direction TB
    task["TaskService<br/>安装 / 下载 / 构建任务"]
    tx["TranscodeModule<br/>FeatureState · Queue · Presets<br/>Quality · Installer"]
    ffrt["FfmpegRuntimeManager<br/>Catalog · Selector · Capabilities<br/>Toolchain · FullBuild"]
    boot["BootstrapRuntimeManager<br/>闭包 · CA · CPython · 构建工具链 · uv<br/>Catalog · Trace"]
    chat["ChatModule<br/>Store · TurnManager · Attachments<br/>EndpointResolver · Backup"]
    pi["PiNativeManager / PiHostProcess / PiRpcProcess<br/>原生 Host + 经典 RPC · 会话/模型/key · 账户注入"]
    rescue["RescueService + :rescue AgentLoop<br/>权限门 · 归档/运行时/转码工具 · 子 Agent · 压缩 · 检查点"]
    minimax["MiniMaxAppServerManager<br/>MiniMaxServerProcess · 空闲回收 · E-Stop"]
    pluginmig["DshPluginPatch / DshPluginMigration<br/>cordis.patch.yml 启停 · 版本锁 · 迁移回滚"]
    media["MediaLibrary / MediaPlayback<br/>媒体库 · 播放缓存"]
    comfy["ComfyManifest / ComfyPlan<br/>组件树 · 硬件探测"]
    studiofeed["StudioModelFeed / StudioAccountFeed<br/>内部账户 · 模型清单"]
    acme["AcmeService<br/>DNS-01 · Credentials · Renewal"]
    crypto["PasswordCrypto / ChatCryptoService<br/>X25519 · HKDF · ChaCha20-Poly1305"]
    event["EventBus"]
    audit["AuditLog"]
    authsvc["AuthService / UserStore<br/>LoginThrottle · SessionCookies<br/>PanelIdentity"]
    elev["DeveloperAuth / DeveloperElevation<br/>AgentScopes"]
    peer["PeerIdentity / SocketOwnerLookup<br/>ClientAddresses"]
    termmgr["TerminalManager / TerminalTickets"]
    sysm["SystemMetrics / GpuReader<br/>SystemActivity"]
  end

  subgraph runtime["实例运行时"]
    direction TB
    dshrt["DshInstanceManager / DshProcessManager<br/>dsh 进程池"]
    brandrt["BrandRuntime / BrandInstaller<br/>BrandCatalog / BrandPolicy"]
    mcrt["McInstanceManager / McRuntime<br/>McCores / McForge / McSources"]
    mcjava["McJavaRuntimes<br/>托管 JDK"]
    zcodert["ZcodeRuntime / ZcodeBuilder"]
    nodert["NodeRuntimeManager<br/>托管 Node"]
    txrt["TranscodeRuntime / FfmpegLocator<br/>HardwareProbe<br/>FfmpegInstaller（旧版兼容）"]
  end

  subgraph procs["进程 / 伪终端"]
    direction TB
    dshp["dsh web"]
    brandp["Kimi · OpenCode · Claude Web · Octop<br/>Hermes · 旧 pi-web 网页 · ComfyUI · Studio<br/>Infinite Canvas · MoeKoe · Grok"]
    pihost["Pi Agent Host（Node）/ pi --mode rpc<br/>复用实例 SDK · 无监听端口"]
    minimaxp["mcode app-server --stdio<br/>MiniMax 工作台（agent uid · 无监听端口）"]
    rescuep["救援 Bash / 文件 helper / 子 Agent 子进程<br/>uid 1000（root 工具另走面板 root）"]
    mcp["Minecraft Java + RCON"]
    zcodep["ZCode 构建 / 运行进程"]
    ffmpegp["ffmpeg / ffprobe<br/>编码 · 探测 · 质量评测"]
    ptyp["PTY<br/>JNA · ConPTY · PosixPty"]
  end

  data[("/data 卷")]

  subgraph storage["持久化布局"]
    direction TB
    cfg["server.yaml<br/>设置"]
    authd["auth/<br/>users · developer · agent · acme"]
    certs["certs/<br/>registry.json · <id>/fullchain.pem · privkey.pem"]
    logs["logs/<br/>面板 · 审计"]
    hdsl["hdsl/<br/>launcher-settings · instances · homes<br/>runtimes · catalog · logs"]
    brandsd["brands/<brand>/<br/>releases · instances"]
    mcd["minecraft/<br/>cores · java · versions · backups<br/>sources.json · eula.json"]
    mcr["MC 存档根<br/>$HOME/mc 或 HDSL_MC_DIR / mc.dir"]
    txd["transcode/<br/>feature.json · queue.json<br/>presets/ · logs/<br/>tools/ffmpeg（受控运行时 + current）"]
    tcd["toolchains/<br/>runtime · ca · python · build · uv<br/>（root 拥有，agent 不可写）"]
    chatd["chat/<br/>chat.mv.db · files/"]
    rescued["rescue/<br/>policy.json · sessions/*.jsonl · archived-sessions.json<br/>workspaces.json · launch/audit log"]
    pluginstate["实例侧插件状态<br/>cordis.patch.yml · lock.json · migration.json"]
    backupd["backup/<br/>chat-backup-*/"]
    identity["instance-id<br/>会话 cookie 的实例键"]
    media["媒体根（不在 /data）<br/>HDSL_MEDIA_ROOT / transcode.media_root<br/>容器 /home/hdsl/video"]
    other["packs/ · plugins/ · exports/<br/>wallpapers/ · tmp/"]
  end

  subgraph ext["外部依赖"]
    direction TB
    npm["npm / pnpm registry"]
    gh["GitHub 品牌目录"]
    upstream["Mojang · Paper · Purpur<br/>Fabric · Forge · NeoForge"]
    mirror["BMCLAPI · MSL"]
    modrinth["Modrinth"]
    nodesrc["Node.js 下载源"]
    jdk["JDK 下载源"]
    ffcat["ffmpeg 目录镜像<br/>BtbN · gyan.dev · Jellyfin · LZU"]
    debsnap["Debian snapshot"]
    pbsrc["python-build-standalone"]
    zigsrc["Zig · w64devkit 镜像"]
    uvsrc["uv 发布包"]
    gpu["GPU 驱动<br/>/dev/dri · nvidia-smi"]
  end

  spa --> static
  pages --> proxy
  wsclient --> wsgw
  wsclient --> termws
  proxy --> authf
  wsgw --> authf
  termws --> authf
  authf --> guard
  guard --> api
  guard --> mcfilter
  guard --> tcfilter
  mcfilter --> api
  tcfilter --> api
  api -.-> apiguard

  api --> task
  api --> tx
  api --> boot
  api --> chat
  api --> pi
  api --> rescue
  api --> minimax
  api --> pluginmig
  piws --> pigate
  pigate --> pi
  api --> media
  api --> comfy
  api --> studiofeed
  api --> acme
  api --> crypto
  api --> authsvc
  api --> elev
  api --> brandrt
  api --> mcrt
  api --> mcjava
  api --> dshrt
  api --> zcodert
  api --> sysm
  api --> audit
  api --> termmgr

  task --> brandrt
  task --> mcrt
  task --> dshrt
  task --> zcodert
  task --> nodert

  tx --> txrt
  tx --> ffrt
  tx --> ffmpegp
  txrt --> ffmpegp
  ffrt --> ffmpegp
  tx --> txd
  ffrt --> ffcat
  ffrt --> tcd
  boot --> tcd
  boot --> debsnap
  boot --> pbsrc
  boot --> zigsrc
  boot --> uvsrc
  task --> boot
  chat --> chatd
  chat --> backupd
  chat --> event
  sysm -->|"sysfs / nvidia-smi"| gpu

  event --> wsgw
  termmgr --> ptyp
  dshrt --> dshp
  brandrt --> brandp
  brandrt --> studiofeed
  tx --> media
  mcrt --> mcp
  zcodert --> zcodep
  ffmpegp --> media
  ptyp --> dshp
  ptyp --> brandp
  ptyp --> mcp

  proxy --> dshrt
  proxy --> brandrt
  proxy --> zcodert

  authsvc --> authd
  elev --> authd
  audit --> logs
  dshrt --> hdsl
  brandrt --> brandsd
  pi --> pihost
  minimax --> minimaxp
  pihost --> brandsd
  pi --> brandsd
  rescue --> rescued
  minimax --> brandsd
  rescue --> rescuep
  rescue --> chatd
  pluginmig --> pluginstate
  pluginmig --> hdsl
  zcodert --> hdsl
  nodert --> hdsl
  mcrt --> mcd
  mcrt --> mcr
  api --> cfg
  api --> certs

  brandrt --> gh
  brandrt --> npm
  mcrt --> upstream
  mcrt --> mirror
  mcrt --> modrinth
  nodert --> nodesrc
  mcjava --> jdk
  mcjava --> mcd

  data --> cfg
  data --> authd
  data --> certs
  data --> logs
  data --> hdsl
  data --> brandsd
  data --> mcd
  data --> txd
  data --> tcd
  data --> identity
  data --> chatd
  data --> backupd
  data --> other
```

## API 面

| 前缀 | Servlet | 职责 |
|---|---|---|
| `/api/system/*` | `SystemApiServlet` | CPU / 内存 / 磁盘 / 网络 / GPU 快照 |
| `/api/auth/*`、`/api/health` | `ApiServlet` + `AuthFilter` | 登录、首次设置、健康检查 |
| `/api/instances/*` | `InstancesApiServlet` | dsh 实例的创建、启停、终端、导入导出 |
| `/api/versions` | `VersionsApiServlet` | 游戏版本清单 |
| `/api/tasks/*` | `TasksApiServlet` | 任务列表、取消、进度 |
| `/api/node/*` | `NodeApiServlet` | 托管 Node 运行时与消费者视图 |
| `/api/bootstrap`、`/api/bootstrap/install` | `BootstrapApiServlet` | 自举缺口目录（闭包 / CA / CPython / 构建工具链 / uv）与安装任务；安装在 `TaskService` 里跑 |
| `/api/plugins/*`、`/api/dsh/*` | `PluginsApiServlet`、`DshApiServlet` | 插件市场（缓存 + gzip + `fits` 懒判定）、第一方 TUI 插件；实例级启停、版本锁、换版本预演/迁移/回滚在 `/api/instances/{id}/plugins...`、`preview`、`migration...` |
| `/api/packs/*`、`/api/exports/*` | `PacksApiServlet`、`ExportsApiServlet` | 整合包与实例导出 |
| `/api/doctor`、`/api/accounts/*`、`/api/vendors`、`/api/models/*` | 对应 Servlet | 自检、账户、供应商、模型目录 |
| `/api/zcode/*` | `ZcodeApiServlet` | ZCode 实验性构建与运行 |
| `/api/minimax/*` | `MiniMaxWebApiServlet` | MiniMax 网页工作台桥：实例状态/启停/重启/日志/账号控制、面板账号脱敏列表 `panel-accounts` 与供应商同步 `link-panel-account`（明文 key 仅后端流转），以及把 `/minimax-desktop`、`/mavis`、`/archon` 的 HTTP 与 SSE 经 `desktopService/transport` 帧隧道转给 `mcode app-server --stdio` 子进程；机器票硬封闭（`AgentScopes.forbidden`），仅浏览器会话 + 开发者提权 PROXY，紧急停机冻结（`POST .../stop` 例外） |
| `/api/brands/*` | `BrandApiServlet` | 品牌安装、实例、日志、终端、反代入口（版本锁 `versionLocked`、Pi SDK 升级、内联设置；Codex 另含 `/instances/{id}/login` 设备码/API key 登录子进程管理） |
| `/api/rescue-ext/*` | `RescueExtApiServlet` | Rescue 外部回环调用通道：`submit` / `GET tasks/{id}` / `tasks/{id}/cancel`（仅直连回环、禁转发头 + 独立内存 `rescue-ext-` Bearer 票，`diagnose`/`execute` 档位与预算互斥）；`/admin/*` 与 `GET /tasks` 强制人类会话 + 开发者提权，支持吊销熔断 |
| `/api/pi-native/*` | `PiNativeApiServlet` | 原生 Pi 工作台：info、默认 `agegr` 的流式反代子路径 `/agegr/api/*`（含 SSE/上传下载）、启停/重启、默认模型、key/provider、工作区；`legacy` 经典版用 bootstrap、`command` 与 SSE `/events`，另有兼容 `/ws/pi-native/{id}` |
| `/api/rescue/*` | `RescueApiServlet` | 应急 Agent：policy/start/stop、overview/checkpoints 与恢复、workspaces、会话 CRUD/`archive` 归档/`pin` 置顶/`undo` 撤回/`fork` 分叉/消息/审批/问答/计划/授权、`present` 交付清单与 `/artifact-file` 下载、`/artifact-preview` 预览、附件与 SSE `stream`、Web Shell 终端票据 |
| `/api/developer/*` | `DeveloperApiServlet` | 开发者提权、Agent 票据、E-Stop |
| `/api/settings/*` | `TlsApiServlet`、registry / 日志保留 / 品牌源 | TLS、registry、品牌源、日志保留 |
| `/api/settings/certificates/*` | `CertificatesApiServlet` | 按主域名管理证书：列表/创建/更新/删除、签发、切换 `active`、迁移状态 |
| `/api/settings/acme/*` | `AcmeApiServlet` | 旧版 ACME 配置、DNS 凭据、异步签发入口（新界面走证书注册表） |
| `/api/network/*` | `NetworkApiServlet` | 代理、超时、网络自检 |
| `/api/wallpapers/*` | `WallpaperApiServlet` | 壁纸 |
| `/api/mc/*` | `McApiServlet` | MC 实例、核心、Java、插件、世界、备份、控制台（受 `McFeatureFilter` 保护） |
| `/api/transcode/*` | `TranscodeApiServlet` | 功能门、媒体浏览、预设/参数集、队列与任务、运行时目录（安装/切换/删除/默认）、质量评测（受 `TranscodeFeatureFilter` 保护） |
| `/api/chat/*` | `ChatApiServlet` | 会话/助手、发送/编辑/重生成/停止、附件、模型服务/能力/probe、设置与备份；agent 票按 `chat-read` / `chat-write` / `chat-search` scope 开放，设置/备份/删除仍提权 |
| `/i/{id}/*` | `InstanceProxyServlet` | dsh / 品牌 / ZCode 的 HTTP + WebSocket 反代 |
| `/ws/*`、`/ws/terminal/*` | `WsGateway`、`TerminalWebSocket` | 事件流、终端 PTY |
| `/` | `StaticServlet` | React SPA |

## 端口与进程

| 端口 / 通道 | 归属 | 说明 |
|---|---|---|
| `:3080` | 面板 | HTTP 入口（`https.enabled` 打开后变 HTTPS）；可被 nginx/Caddy 再包一层 |
| `3081–4081` | dsh | `DshPorts` 的实例端口池 |
| `20000–60999` | 品牌实例 | `BrandRuntime` 预分配的 loopback 端口（另有 agegr Host 使用系统分配的随机回环端口） |
| `25565` / `25575` | MC | 对玩家开放的游戏端口 / RCON，每个实例可单独配置 |
| `/i/{id}/` | 反代 | 只代理 dsh、品牌、ZCode；MC 不走这里 |
| `/ws/terminal/{ticket}` | 终端 | 一次性 ticket 换取 PTY 连接 |
| — | MiniMax 工作台 | 不监听端口：面板按实例拉起 `mcode app-server --stdio`（agent uid），经 stdin/stdout JSON-RPC `desktopService/transport` 帧隧道通信；与实例 PTY 互斥，空闲 30 分钟回收，紧急停机执行 `stopAllRunning` |
| `/pi/{id}`（内部 `/api/pi-native/<id>/agegr/*`） | 原生 Pi | 面板页路径；agegr Host 只监听 127.0.0.1 随机回环端口（不经 `/i/`），legacy 走 `/api/pi-native/{id}/command` + SSE `/events` |
| — | 转码 | 不监听端口：队列在面板 JVM 内，由它拉起 `ffmpeg` / `ffprobe` 子进程 |
| — | 自举 / 源码构建 | 不监听端口：安装与编译都是 `TaskService` 里的任务，产物落 `/data/toolchains/` 与 `/data/transcode/tools/` |
| — | 聊天 | 不监听端口：REST + 既有 `/ws`；纯 Java H2 在 `<data>/chat/`（v0.7.30 起弃用 SQLite），备份在 `/data/backup/` |

## 数据布局

```mermaid
flowchart LR
  data[("/data")] --> cfg["server.yaml"]
  data --> auth["auth/"]
  auth --> users["users.json"]
  auth --> dev["developer.json"]
  auth --> agent["agent.json"]
  data --> certs["certs/"]
  certs --> certreg["registry.json<br/>主域名 · active · ACME 设置"]
  certs --> certpem["<id>/<br/>fullchain.pem · privkey.pem"]
  data --> logs["logs/"]
  data --> hdsl["hdsl/"]
  hdsl --> launcher["launcher-settings.json"]
  hdsl --> hinst["instances/<id>/"]
  hdsl --> hhomes["homes/<version>/"]
  hdsl --> runtimes["runtimes/<node>/"]
  hdsl --> catalog["catalog/"]
  data --> brands["brands/<brand>/"]
  brands --> releases["releases/<version>/"]
  brands --> binst["instances/<id>/<br/>home · workspace · logs · minimax-web-region"]
  data --> minecraft["minecraft/"]
  minecraft --> cores["cores/<core>/<version>/"]
  minecraft --> java["java/<feature>/"]
  minecraft --> versions["versions/"]
  minecraft --> backups["backups/"]
  minecraft --> sources["sources.json"]
  minecraft --> eula["eula.json"]
  data --> tx["transcode/"]
  data --> chatd2["chat/<br/>chat.mv.db · files/"]
  data --> rescued2["rescue/<br/>policy.json · sessions/ · workspaces.json"]
  data --> backupd2["backup/<br/>chat-backup-*/"]
  tx --> txfeature["feature.json"]
  tx --> txqueue["queue.json"]
  tx --> txpresets["presets/"]
  tx --> txlogs["logs/<job>.log"]
  tx --> txtools["tools/ffmpeg/版本 id/<br/>bin · runtime.json · current<br/>tools/quality/"]
  data --> tc["toolchains/"]
  tc --> tcr["runtime/ · ca/"]
  tc --> tcp["python/"]
  tc --> tcb["build/<br/>zig · w64devkit · mingw"]
  tc --> tcu["uv/"]
  data --> iid["instance-id"]
  data --> other["packs/ · plugins/ · exports/<br/>wallpapers/ · tmp/"]
  data -.-> legacy["minecraft/instances/<br/>旧 MC 位置，只读兼容"]
  mcroot["MC 存档根<br/>$HOME/mc 或 HDSL_MC_DIR / mc.dir"] --> mcinst["instances/<id>/<br/>world · server.jar · logs"]
  media["媒体根（不在 /data）<br/>HDSL_MEDIA_ROOT / transcode.media_root"] --> mediafiles["片源 · 产物"]
```

## 读图提示

- `api` 是一个聚合节点，具体路由看上面的表；Servlet 之间不互相调用，业务都在 `services` / `runtime`。
- `task` 是长任务的入口：MC 安装、Java 安装、整合包、品牌安装都可能在这里跑；`EventBus` 把进度送到 `/ws`。
- `proxy` 不直接持有实例，它通过 `InstanceProxyTargets` 向 `BrandRuntime` / `ZcodeRuntime` / dsh 进程池要 loopback 端口。
- `ptyp` 是终端复用的那一层：品牌 TUI、dsh TUI、MC 控制台都最终落到 PTY。
- `mcfilter` 是 MC 的第一道门：功能关闭时 `/api/mc/*` 返回 **404**（不是 403），让“这里原本有东西”不可见。第二道门（第三方核心）在 `McApiServlet` 内部按同样口径 404，不出现在这条 Filter 链上。
- `tcfilter` 是转码的同一道口径：关闭时除 `feature` / `terms` / `enable` / `decline` 外一律 404。启用要 HTTPS + 开发者密码 + 须知，状态落在 `<data>/transcode/feature.json`，不写 `server.yaml`。
- `tx` 是自成一体的模块：队列、预设、质量评测、ffmpeg 运行时目录都挂在同一个 `TranscodeModule` 下，**不依赖** `dsh` / `brand` / `minecraft` 的运行时；`ffrt` 负责目录、选择、安装、回滚与源码构建，`txrt` 负责定位与硬件探测，队列派发 `ffmpegp`。
- `boot` 是自举层：钉扎全部在 `/bootstrap/bootstrap.json`（schema 2），`HDSL_BOOTSTRAP_CATALOG` 可整体覆盖（必须钉全，否则回落内置并记日志）；产物装进 `/data/toolchains/` 后由 `Privileges` 清组写位、封父目录，agent 不能改。它只为 dsh / 品牌 / 转码源码构建提供运行时，不接管系统包。
- `ffmpegp` 是面板拉起的外部进程，不是受管实例：读写 `media`，日志写 `<data>/transcode/logs/`，输出先落 `.part` 再原子改名；硬件失败走 `flows/transcode.md` 里的决策与降级链。
- `chat` 是面板自己的功能，不绑定实例：纯 Java H2 在 `<data>/chat/`（v0.7.30 起弃用 SQLite），附件按 sha256 去重；内容统一以 `chat-parts` 快照帧走既有 `/ws` 的 `chat:<sessionId>`，命令走 REST。它只依赖账户记录里的 key/base/model，不改主界面账户页；设置/备份/probe 要求开发者提权。见 `flows/chat.md`。
- MiniMax 工作台（`/minimax/:instanceId`）是面板自己的 SPA 路由，不是 `/i/` 反代：`MiniMaxAppServerManager` 按实例拉起 `mcode app-server --stdio`（agent uid，无监听端口），浏览器只跟 `/api/minimax/*` 说话；后端与实例 PTY 共用 `<home>/.minimax` 而互斥，空闲 30 分钟回收，E-Stop 走 `onEngage`。
- `sysm` 的 GPU 数据来自 `/sys/class/drm` 与 `nvidia-smi`，读不到就返回空列表——图上的 `gpu` 是宿主驱动，不是网络依赖。
- `/ws/terminal/{ticket}` 在 `AuthFilter` 里是一条公开路径，但它自己就是门：握手时校验一次性 ticket **且** 校验签发票据的会话 Cookie 或 Agent 授权（见 `flows/auth.md`）。
- `/data` 是面板的持久化边界（含 `transcode/`、`toolchains/` 与 `instance-id`）；媒体根与 MC 存档根都可能不在 `/data` 下——前者看 `HDSL_MEDIA_ROOT` / `transcode.media_root`，后者看 `mc.dir` / `HDSL_MC_DIR`（后者优先）/ `$HOME/mc`。
