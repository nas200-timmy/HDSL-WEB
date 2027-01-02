# 系统上下文（战略）

这张图只回答“系统边界在哪里”：谁是使用者、面板控制什么、实例在哪里跑、外部依赖有哪些、什么东西必须持久化。Servlet、TaskService、PTY 这些实现细节放在 [full.md](full.md)。

```mermaid
flowchart LR
  subgraph users["使用者"]
    op["运维 / 管理员<br/>浏览器"]
    agent["AI Agent / 自动化<br/>Bearer 票据"]
    tui["hdsl-tui / 脚本<br/>终端客户端"]
    players["Minecraft 玩家<br/>游戏客户端"]
  end

  subgraph panel["HDSL-web 控制面（单 JVM 容器）"]
    edge["Jetty 边缘<br/>HTTP :3080（TLS 可选）"]
    api["REST API<br/>/api/*"]
    proxy["实例反代<br/>/i/{id}/*"]
    ws["事件 / 终端 WebSocket<br/>/ws/*"]
    control["控制面核心<br/>认证 · 实例 · 品牌 · MC<br/>转码/媒体 · 聊天 · Pi 原生 · MiniMax 工作台 · 插件治理 · 任务"]
    rescue["应急 Agent（:rescue 子项目）<br/>AgentLoop · 权限门 · 检查点 · 子 Agent"]
    boot["自举与运行时<br/>闭包 · CA · CPython<br/>构建工具链 · uv"]
  end

  subgraph instances["被管理的实例与工作负载"]
    dsh["dsh web<br/>loopback"]
    brands["Kimi · OpenCode · Claude Web · Octop<br/>Hermes · Codex TUI / codex-web 工作台 · Pi TUI / 旧 pi-web 网页<br/>ComfyUI · Studio · Infinite Canvas · MoeKoe · ZCode<br/>loopback（Pi 原生不经 /i/）"]
    pihost["Pi agegr Host（127.0.0.1 随机端口）<br/>或经典 pi --mode rpc（stdio）<br/>Node 子进程（面板反代）"]
    rescuework["救援工具执行<br/>Bash / 文件 helper（agent uid）<br/>root 工具（root:system scope）"]
    minimaxapp["MiniMax app-server（--stdio）<br/>Node 子进程（agent uid）<br/>无监听端口，经 /api/minimax 帧隧道"]
    zcode["ZCode 构建 / 运行<br/>loopback"]
    mc["Minecraft 服务端<br/>Java + RCON<br/>游戏端口对玩家开放"]
    ffmpeg["ffmpeg / ffprobe<br/>转码队列拉起"]
  end

  subgraph external["外部依赖"]
    npm["npm / pnpm registry"]
    gh["GitHub 品牌目录"]
    upstream["Mojang · Paper · Purpur<br/>Fabric · Forge · NeoForge"]
    mirror["BMCLAPI · MSL"]
    modrinth["Modrinth"]
    jdk["JDK 下载源"]
    ffcat["ffmpeg 目录镜像<br/>BtbN · gyan.dev · Jellyfin · LZU"]
    deb["Debian snapshot<br/>运行时闭包 .deb"]
    pbs["python-build-standalone<br/>CPython"]
    zig["Zig · w64devkit 镜像"]
    uv["uv 发布包"]
    gpu["GPU 驱动<br/>VAAPI / QSV / NVENC"]
  end

  data[("/data 卷<br/>配置 · 实例 · 版本 · 日志 · 证书 · 聊天 · toolchains")]
  media[("/home/hdsl/video 媒体根<br/>HDSL_MEDIA_ROOT / transcode.media_root")]

  op -->|"HTTP(S) / 会话 Cookie"| edge
  agent -->|"HTTP(S) / Agent 票据"| api
  tui -->|"API + WebSocket"| edge
  players -->|"游戏协议 :25565（默认）"| mc
  edge --> api
  edge --> proxy
  edge --> ws
  api --> control
  api --> rescue
  ws --> control
  ws --> pihost
  ws --> rescue
  proxy --> dsh
  proxy --> brands
  proxy --> zcode
  ws -->|"MC 控制台 / PTY"| mc
  control --> dsh
  control --> brands
  control --> pihost
  control --> minimaxapp
  control --> zcode
  rescue --> rescuework
  control --> mc
  control -->|"队列派发"| ffmpeg
  control --> boot
  control -->|"运行时目录 / 安装"| ffcat
  control -->|"只读 GPU 指标"| gpu
  control --> data
  control --> npm
  control --> gh
  control --> upstream
  control --> mirror
  control --> modrinth
  control --> jdk
  boot -->|"闭包 / CA"| deb
  boot -->|"CPython"| pbs
  boot -->|"构建工具链"| zig
  boot -->|"uv"| uv
  boot --> data
  ffmpeg -->|"读片源 / 写产物"| media
  ffmpeg -->|"硬件编码"| gpu
```

## 边界

- **控制面**是面板本身：认证、实例生命周期、版本/插件/下载源、任务、审计、终端票据、转码队列。它运行在一个 JVM 里，对外只暴露 `:3080`——默认是明文 **HTTP**；`https.enabled` 打开后才是 HTTPS（证书由 `CertificateManager` 管理，自签也行）。
- **数据面**分三类通道，不要混为一谈：
  - dsh / 网页品牌 / ZCode 只监听 loopback，浏览器经 `/i/{id}/` 反代或 `/ws/terminal/{ticket}` 终端访问它们；
    **例外**：Pi 默认打开面板原生 `/pi/<id>`（默认 `agegr` Host 监听 127.0.0.1 随机回环端口，浏览器只走
    `/api/pi-native/<id>/agegr/*` 同源反代，不经 `/i/` 也不启动旧 pi-web gateway；切到 `legacy` 经典版则走
    `pi --mode rpc` + `/api/pi-native/<id>/command` 与 SSE `/events`；仅手选旧版 pi-web 网页才走 `/i/<id>/`）；Studio 的界面也是面板内 `/studio/<id>` 页（内部 API 经面板转发带启动令牌）；
  - **MiniMax 工作台（`/minimax/<id>`）是面板 SPA 路由而不是 `/i/` 反代**：面板按实例以 agent 身份拉起 `mcode app-server --stdio` 子进程（无监听端口），浏览器经 `/api/minimax/<id>/*` 走 `desktopService/transport` 帧隧道；它与实例 PTY TUI 共用 `<home>/.minimax` 而互斥（启动前由 `MiniMaxAuthPersistence` 迁移 OAuth 键并交接 `auth/` 属主，目录迁移/重启不丢登录），空闲 30 分钟或紧急停机时回收；
  - **Codex（混合品牌）**：TUI 在 PTY 里跑原生 `codex` 二进制（`CODEX_HOME` 钉在实例内）；Web 工作台由面板 jar 内嵌的 `codex-webui-lite` Host（`/codex-web/host/` 物化）监听 127.0.0.1 回环端口并经 `/i/<id>/` 反代（零路径改写），由它拉起 `codex app-server --stdio`；
  - **Rescue 外部调用通道 `/api/rescue-ext/*`** 与面板会话隔离：本机直连（禁转发头）+ 独立内存 `rescue-ext-` Bearer 票，外部任务落为可见 Rescue 会话走审批与预算互斥；
  - **应急 Agent（`:rescue`）是面板 JVM 内的子系统**，不是外部品牌实例：会话、归档集合
    （`sessions/archived-sessions.json`）与策略落 `<data>/rescue/`，Bash 与文件 helper（9 个文件工具）
    以 agent uid 运行（容器缺 util-linux `setpriv` 时 fail-closed 拒写），root 工具与托管运行时安装/卸载另需
    `root:system` scope 与审批门，转码双工具进程内驱动 `TranscodeModule.shared()`；Web Shell TUI 仍走 `/ws/terminal/{ticket}`；
  - Minecraft 服务端的**游戏端口（默认 25565）与 RCON（默认 25575）对玩家开放**：`server.properties` 不写 `server-ip`，即绑所有网卡，玩家的游戏客户端直连，流量不经过面板。面板对 MC 的控制（控制台、启停、文件、备份）走 `/ws/terminal` 与 `/api/mc/*`。
- **转码不是实例，是面板自己拉起的本地进程**：队列在服务端 JVM 里，`ffmpeg` / `ffprobe` 由它派发，浏览器只是观察窗——关网页、断网都不影响已入队的任务。ffmpeg 走**受控运行时目录**（`FfmpegCatalog` 的 7.1 / 8.1 两条版本线，来源 BtbN / gyan.dev / Jellyfin，Linux 另有全编码源码构建），装在 `<data>/transcode/tools/ffmpeg/`，系统 `PATH` 只作为可选项。媒体根独立于 `/data`：`HDSL_MEDIA_ROOT` / `transcode.media_root` 指定（容器镜像指向 `/home/hdsl/video`，也就是宿主的影音库挂载点），裸部署回退 `<data>/video`。功能默认关闭，关闭时除启用/拒绝流程外 `/api/transcode/*` 一律 404。
- **自举不是包管理器**：极简镜像里缺的运行库、CA、Python、编译器与 uv 由面板自己下载钉扎产物、校验摘要后装进 `<data>/toolchains/`（root 拥有、agent 不可写），不改系统目录、不动发行版包。它服务于 dsh、品牌与转码源码构建，`GET /api/bootstrap` 列出缺口，`POST /api/bootstrap/install` 起任务安装。
- **聊天是面板自己的功能，不是实例**：会话/助手/附件在 `<data>/chat/`（纯 Java H2 + 文件，v0.7.30 起弃用 SQLite），token 流走既有 `/ws`；命令走 REST。它复用账户记录里的 key/base/model，但不改主界面账户页；模型只有只读的 `search_web` / `scrape_web`，不能触发面板操作。设置/备份/probe 要求开发者提权。
- **硬件编码取决于宿主**：VAAPI / QSV 要求容器里能打开 `/dev/dri`，NVENC 要求 `nvidia-smi` 可用；看不到就只剩软件编码。队列遇到硬件失败会按策略暂停等决定或自动降级，并在任务上说明降级原因，不会静默换路径。
- **实例之间隔离**靠进程、端口、HOME 和工作区；不是靠浏览器多开标签页。
- **`/data` 是面板唯一需要持久化的目录**（`server.yaml`、`auth/`、`certs/`、`logs/`、`hdsl/`、`brands/`、`minecraft/`、`transcode/`、`toolchains/`、`chat/`、`rescue/`、`backup/`、`instance-id` 等）。媒体根不在 `/data` 下，是操作员的影音库。MC 存档默认在 `$HOME/mc`（`HOME` 环境变量优先），可用 `HDSL_MC_DIR` 或 `mc.dir` 指定，**环境变量优先于配置**；旧位置 `/data/minecraft/instances` 只读兼容。
- **外部源只影响下载路径**：品牌版本目录走 GitHub，npm 品牌走 registry，MC 核心/Java 走 Mojang/Paper/Purpur/Fabric/Forge/BMCLAPI/MSL，ffmpeg 走内置目录的镜像（BtbN / gyan.dev / Jellyfin / LZU），自举走 snapshot.debian.org、python-build-standalone、Zig/w64devkit 镜像与 uv 发布包。面板的“下载源”设置只管面板自己的下载，管不到 Fabric 启动器在首次启动时自己下的库。

## 不在这张图里

- 具体 Servlet 路由、Filter 顺序、TaskService 的任务状态机。
- 每个品牌自己的进程参数、wrapper、健康探测细节。
- 转码队列的失败决策状态机、降级链与进度解析——见 [flows/transcode.md](flows/transcode.md)。
- 聊天的 REST → turn → SSE → `/ws` 链路与附件/备份——见 [flows/chat.md](flows/chat.md)。
- 抓包级别的 HTTP/WebSocket 帧。

这些在 [full.md](full.md)、[backend.md](backend.md) 和 `flows/` 里。
