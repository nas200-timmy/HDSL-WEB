# 后端包依赖

这是 **import 级近似图**，不是严格的 DAG。`http` 既是 API 聚合层，又提供 `Json`、`HostHeaders`、错误契约等共享类型，所以它和 `auth`、`brand`、`minecraft` 等之间存在回边；`terminal`、`proxy` 也需要知道领域运行时的存在。图的价值是看**大方向**，不是拿来卡每一条 import。

统计口径：只算 `import` 与代码里的全限定引用。javadoc 的 `{@link}` 不算——否则 `brand → zcode`、`terminal → zcode`、`emergency → developer`、`audit → server` 这类只出现在注释里的“依赖”会混进来，图就变成谎言了。

```mermaid
flowchart LR
  subgraph entry["入口 / API"]
    direction TB
    server["server<br/>HdslServer + web.Main"]
    http["http<br/>Servlet · Json · Filter"]
  end

  subgraph domain["领域"]
    direction TB
    auth["auth"]
    developer["developer"]
    dsh["dsh<br/>实例 · 进程 · 端口 · Node 运行时<br/>自举 · CPython · 构建工具链 · uv"]
    instance["instance<br/>InstanceRuntime 薄封装"]
    brand["brand"]
    minecraft["minecraft"]
    zcode["zcode"]
    terminal["terminal<br/>含 pty 子包"]
    proxy["proxy"]
    task["task"]
    transcode["transcode<br/>FeatureState · Queue · CommandBuilder<br/>Presets · Quality<br/>runtime（Catalog · Selector · 源码构建）"]
    chat["chat<br/>ChatStore · TurnManager<br/>Attachments · Endpoints · Backup"]
    plain["plain<br/>无 JavaScript 表面"]
    pi["pi<br/>PiNativeManager · PiHostProcess · PiRpcProcess<br/>原生 Pi 工作台（Host/RPC）· 会话/key/模型"]
    minimax["minimax（web/minimax 包）<br/>MiniMaxAppServerManager · MiniMaxServerProcess<br/>app-server --stdio 隧道"]
    rescue["rescue（web/rescue 包）<br/>RescueService · RescueApiServlet<br/>工具适配 · 会话/权限/检查点 · SSE"]
    rescuecore[":rescue Gradle 子项目<br/>org.hdsl.rescue.core / model / tool / tui<br/>AgentLoop · PermissionGate · 纯 Java 工具"]
    comfy["comfy<br/>ComfyUI 组件清单 · 安装计划"]
    studio["studio<br/>Studio 内部账户 / 模型端点"]
  end

  subgraph shared["共享 / 遗留"]
    setting["setting<br/>LauncherSettings · SettingsManager<br/>DshInstanceRepository"]
  end

  subgraph infra["基础设施"]
    direction TB
    config["config"]
    event["event"]
    audit["audit"]
    logs["logs"]
    system["system"]
    tls["tls"]
    ws["ws"]
    node["node<br/>Node 消费者视图"]
    emergency["emergency"]
    acp["acp"]
  end

  server --> http
  server --> auth
  server --> developer
  server --> instance
  server --> brand
  server --> minecraft
  server --> zcode
  server --> proxy
  server --> task
  server --> terminal
  server --> transcode
  server --> chat
  server --> plain
  server --> pi
  server --> rescue
  server --> minimax
  server --> comfy
  server --> studio
  server --> tls
  server --> ws
  server --> event
  server --> config
  server --> audit
  server --> emergency
  server --> acp
  server --> system

  plain --> chat
  plain --> auth

  http --> auth
  http --> developer
  http --> plain
  http --> pi
  minimax --> brand
  minimax --> config
  minimax --> dsh
  minimax --> emergency
  minimax --> terminal
  minimax -.->|"Json / 错误契约"| http
  rescue --> rescuecore
  rescue --> http
  rescue --> auth
  rescue --> developer
  rescue --> chat
  rescue --> brand
  rescue --> dsh
  rescue --> terminal
  rescue --> emergency
  rescue --> config
  rescue --> setting
  http --> comfy
  http --> studio
  http --> instance
  http --> dsh
  http --> brand
  http --> task
  http --> terminal
  http --> transcode
  http --> chat
  http --> config
  http --> event
  http --> logs
  http --> node
  http --> tls
  http --> audit
  http --> setting
  http --> system
  http --> emergency

  auth --> developer
  auth --> brand
  auth --> terminal
  auth --> zcode
  auth --> audit
  auth --> config
  auth --> dsh
  auth --> system

  developer --> auth
  developer --> config
  developer --> terminal
  developer --> emergency
  developer --> instance
  developer --> dsh
  developer --> audit

  instance --> dsh
  instance --> emergency
  instance --> event
  instance --> task
  instance --> setting

  brand --> auth
  brand --> developer
  brand --> dsh
  brand --> emergency
  brand --> setting
  brand --> task
  brand --> terminal
  brand --> audit
  brand --> config

  minecraft --> auth
  minecraft --> developer
  minecraft --> emergency
  minecraft --> terminal
  minecraft --> task
  minecraft --> config
  minecraft --> audit

  zcode --> auth
  zcode --> developer
  zcode --> dsh
  zcode --> emergency
  zcode --> terminal
  zcode --> config
  zcode --> audit

  terminal --> auth
  terminal --> brand
  terminal --> developer
  terminal --> dsh
  terminal --> instance
  terminal --> minecraft
  terminal --> emergency
  terminal --> config
  terminal --> audit

  proxy --> brand
  proxy --> dsh
  proxy --> zcode
  proxy --> task

  task --> dsh
  task --> event

  transcode --> auth
  transcode --> developer
  transcode --> config
  transcode --> event
  transcode --> audit

  setting --> brand
  setting --> dsh
  dsh --> setting
  dsh --> terminal

  config --> logs
  config --> setting
  system --> config
  tls --> config
  ws --> acp
  ws --> auth
  ws --> event
  node --> brand
  node --> config
  node --> dsh
  node --> setting
  acp --> dsh
  acp --> instance
  acp --> event
  acp --> setting

  auth -.->|"Json / 错误契约"| http
  developer -.->|"Json / 错误契约"| http
  brand -.->|"Json / 错误契约"| http
  minecraft -.->|"Json / 错误契约"| http
  zcode -.->|"Json / 错误契约"| http
  terminal -.->|"Json / 错误契约"| http
  proxy -.->|"Json / 错误契约"| http
  system -.->|"Json / 错误契约"| http
  transcode -.->|"Json / 错误契约"| http
  chat -.->|"Json / 错误契约"| http
  chat --> setting
  chat --> event
```

## 层的意图

| 层 | 包 | 职责 |
|---|---|---|
| 入口 | `server`（+ `web.Main`） | 装配 Jetty、Filter、Servlet、运行时；只做 wiring |
| API | `http` | REST 路由、请求解析、错误 JSON、鉴权后的业务编排；另外导出 `Json`、`HostHeaders` 供各领域复用——图中那些虚线回边就是这一层 |
| 认证 | `auth`、`developer` | 会话、用户、提权、Agent 票据、scope、PeerIdentity |
| 实例 | `dsh`、`instance`、`brand`、`minecraft`、`zcode` | 五类运行时的领域模型与生命周期。`dsh` 是面板最早支持的运行时，也是最大的一类（实例、进程、端口、`NodeRuntimeManager`、自举 `BootstrapRuntimeManager` / `PythonRuntimeManager` / `BuildToolchainManager` / `UvRuntime`、`DshPaths`、`skin` 子包），`instance` 只有 `InstanceRuntime` 一层封装 |
| 终端 | `terminal`（含 `pty`） | TUI 适配、PTY、ticket、终端管理器 |
| 反代 | `proxy` | `/i/*` HTTP/WS 中继、目标端口解析 |
| 任务 | `task` | 长任务、进度、取消、审批 |
| 转码 | `transcode` | 功能门与须知、ffmpeg 运行时目录与源码构建、媒体浏览、预设与命令生成、服务端队列与失败降级、质量评测。子包按职责分：`queue` / `preset` / `command` / `runtime` / `tools` / `quality` / `media`；`runtime` 管目录、选择、能力探测、原子安装、回滚与 GC |
| 聊天 | `chat` | 纯 Java H2 会话/助手/附件（v0.7.30 起弃用 SQLite）、turn 状态机、OpenAI/Anthropic 协议、端点解析与 probe、能力覆盖、备份与保留。只依赖 `config`/`event`/`http.Json`/`setting` 的账户记录，不碰实例运行时 |
| 共享 / 遗留 | `setting` | `LauncherSettings`、`SettingsManager`、`GameDirectory`、`DshInstanceRepository`——HMCL 遗留，被 dsh 与品牌两侧共用 |
| Pi 原生 | `pi` | 原生 Pi 界面（`/pi/<id>`）：`PiNativeManager` 按 `piFrontend` 管 `PiAgegrProcess`（默认 agegr，127.0.0.1 随机 HTTP 端口，由 `/api/pi-native/<id>/agegr/*` 流式反代）与 `PiRpcProcess`（`legacy` 手搓 RPC 版）两类子进程，负责账户注入、key/models/settings 写入、默认工作区与 SDK 链接（旧 `PiHostProcess`/pi-desktop 不再由页面挂载）；不经 `/i/` 反代 |
| MiniMax 工作台 | `web/minimax` | 面板内的 MiniMax Code 网页桥：`MiniMaxAppServerManager` 按实例以 agent 身份拉起并回收 `mcode app-server --stdio` 子进程（与实例 PTY 互斥、空闲 30 分钟、E-Stop 钩子），`MiniMaxServerProcess` 用 `desktopService/transport` 帧隧道承载 HTTP/SSE 与流控，`MiniMaxWebApiServlet` 暴露 `/api/minimax/*`（含 `panel-accounts` / `link-panel-account` 面板账号桥，明文 key 不出后端）；`MiniMaxAuthPersistence` 在启动前迁移 `auth.json` 路径哈希键并交接 `auth/` 属主以持久化 OAuth 登录；机器票硬封闭（`AgentScopes.forbidden`），仅浏览器会话 + 开发者提权 PROXY |
| Codex 运行时 | `web/codex` | `CodexWebRuntime` 物化 jar 内嵌 `/codex-web/host/`（`codex-webui-lite` MIT 收编版）并按实例提供入口，`BrandRuntime` 拉起回环 `node:http` 服务（`/i/<id>/` 挂载）；`CodexLoginManager` 管设备码/API key 登录子进程，`CodexAccountConfig` 写面板账户注入的 `config.toml`（`model_provider`、`wire_api="responses"`）与 `model_catalog_json`（真实上下文窗口与压缩阈值） |
| 应急 Agent | `web/rescue`（含 `web/rescue/ext`）+ Gradle 子项目 `:rescue` | `web/rescue` 是 HTTP/SSE、附件、会话归档（`<data>/rescue/sessions/archived-sessions.json`）、面板账户/实例/托管运行时（`RuntimeManageTool`）/转码双工具（`TranscodeInspectTool`/`TranscodeManageTool`，进程内复用 `TranscodeModule.shared()`）与面板权限的适配层；`web/rescue/ext` 是独立的外部回环调用通道（`ExternalTokenStore` 内存哈希票 + `RescueExtApiServlet` + 调度预算/互斥/熔断，隔离于浏览器 `/api/rescue/*`）；`:rescue`（`org.hdsl.rescue.*`）是独立纯 Java 子项目，打包时合并进同一个 fat jar，含 `AgentLoop`、三档 `PermissionGate`（含 `RuntimePolicy`）、`ShellPolicy`/`ShellDanger`（结构化命令与操作数解析）、纯 Java 文件/Git/`ArchiveEngine` 归档引擎（zip/7z/tar/ar/deb/rpm 与压缩流，自举与 `FfmpegArchive` 亦复用）/包管理/root 工具与 TUI；可降权时 9 个文件工具（含 Patch/JsonEdit/Archive/CopyDir）经 `AgentToolRunner` helper 以 agent uid 运行。它直接依赖面板类路径里的模型协议与聊天搜索设置（通过宿主的连接/适配器），不属于 `http` 包 |
| 基础设施 | `config`、`event`、`audit`、`logs`、`system`、`tls`、`ws`、`node`、`emergency`、`acp` | 配置、事件、审计、日志、指标（含 GPU）、TLS、WebSocket、Node 消费者视图、急停（`EmergencyStop` 的 `onEngage` 钩子由装配层登记各运行时清理）、ACP |

几个容易看错的地方：

- **`node` 不是托管管理器。** `web/node/NodeEnvironment` 只回答“哪个实例 / 品牌实例 / ZCode 构建用哪个 Node”，是 Node 页的只读视图；下载与版本管理在 `dsh/NodeRuntimeManager`。这也是 `node → brand` 那条边存在的原因。
- **自举管理器也在 `dsh` 包里，不在 `web` 下。** `BootstrapRuntimeManager`（闭包与 CA）、`PythonRuntimeManager`、`BuildToolchainManager`（Zig / w64devkit / 完整 GCC sysroot）、`LocaleRuntimeManager`（locales 与 terminfo）、`GitRuntimeManager`（MinGit / git-core）、`GitService`（进程内 JGit 补丁与 `ls-remote`）、`UvRuntime` 服务于 dsh、品牌与转码源码构建；`web/http/BootstrapApiServlet` 只是把缺口与安装任务暴露成 HTTP（`GET /api/bootstrap`、`POST /api/bootstrap/install`、`POST /api/bootstrap/preference`），不持有安装状态。
- **`dsh` 不在 `web` 包下**，但它是 Web 面板的领域层，不是“第三方库”。改实例生命周期、端口池、Node 解析，先看 `org.jackhuang.hmcl.dsh`，不要从 `web/instance` 找。
- **`transcode` 不碰任何实例运行时。** 它只在 `config` / `event` / `audit` 和 `http.Json` 上做自己的事：队列在 JVM 内，`ffmpeg` 是它拉起的普通子进程，媒体文件不在 `/data`。这也是“功能关闭时当它不存在”能成立的原因——关掉之后没有别的包依赖它的状态。
- `desktop`（Windows 打开资源管理器 / 记事本）只被 `brand` 和 `http` 引用，太小，没有单独画成一个包。

## 已知回边

这些回边是有意的，不要为了“消除循环”做大规模重构：

- `http ↔ auth / developer / brand / minecraft / zcode / terminal / proxy / system / transcode`：Servlet 调领域，领域也用 `http.Json`、`HostHeaders`、错误契约。图中虚线就是这一类“共享类型”依赖，不是业务回调。
- `transcode → auth / developer`：只出现在 `TranscodeApiServlet`——启用要开发者提权与 HTTPS，任务路由要会话 / Agent scope；队列与领域对象本身不读身份。
- `setting ↔ dsh`：`DshInstanceRepository` 把 dsh 实例落盘，dsh 又读 `LauncherSettings`；`setting → brand` 同理，品牌实例的落盘索引也在那里。
- `terminal → brand / minecraft / instance / dsh`：TUI 适配器必须知道对应实例的 HOME、workspace、启动参数。
- `proxy → brand / dsh / zcode`：反代要先解析目标端口，不能只依赖一个通用接口。**`proxy` 不认识 `instance`**——dsh 的目标解析走 `DshProcessManager`。
- `brand / minecraft → task / terminal`、`zcode → terminal`：安装是长任务，启动后要能接终端。
- `auth → developer` ↔ `developer → auth`：会话和提权共用同一套身份，提权再拿会话做二次确认。
- `config → logs`：日志目录与保留天数（`LogRetention`）都来自配置，`logs` 不反向依赖 `config`。
- `node → brand`：Node 页按品牌实例列消费者，读 `BrandPolicy` 的默认选择。
- `instance → task / event / emergency`：启动前看急停，长任务和事件由这层转发。
- `acp → dsh / instance`：ACP 桥接要把会话落回具体实例。

新增依赖时先问一句：这是“领域需要基础设施”，还是“基础设施反向知道了领域”？后者通常应该通过 `EventBus`、`TaskService` 回调或一个窄接口解决。
