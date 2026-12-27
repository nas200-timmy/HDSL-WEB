# HDSL-web

[![build](https://github.com/nas200-timmy/HDSL-WEB/actions/workflows/build.yml/badge.svg)](https://github.com/nas200-timmy/HDSL-WEB/actions/workflows/build.yml)
[![docker](https://github.com/nas200-timmy/HDSL-WEB/actions/workflows/docker.yml/badge.svg)](https://github.com/nas200-timmy/HDSL-WEB/actions/workflows/docker.yml)
[![release](https://img.shields.io/github/v/release/nas200-timmy/HDSL-WEB?label=release)](https://github.com/nas200-timmy/HDSL-WEB/releases)
[![ghcr](https://img.shields.io/badge/ghcr.io-hdsl--web-blue?logo=docker)](https://github.com/nas200-timmy/HDSL-WEB/pkgs/container/hdsl-web)
[![license](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)
[![platform](https://img.shields.io/badge/platform-Docker%20%7C%20Linux%20%7C%20macOS%20%7C%20Windows%20%7C%20FreeBSD-lightgrey)]()

把 [HDSL](https://github.com/MCXCC303/HDSL)（Hello DeepSeek! Launcher，桌面版）搬进浏览器的单容器版本。

打开网页 → 登录 → 建实例 → 点「启动」，在同一个域名、端口与证书下用 agent 自己的界面。除 dsh 外，
Kimi Code、OpenCode、Claude Web、Octop、Hermes、PI WEB、Qwen Code、MiMo Code、MiniMax Code、ZCode、
Grok Build
也能一起装；自家美术生产台 HDSL Studio 内置：后端是品牌实例（面板 jar 自带，解出即用），界面是面板自己的页面 `/studio/<id>`。能开终端的实例都配一个**原地终端**。
转码是同一容器里的另一件一等功能：默认关闭，开启后在面板里批量编码、硬件加速与 GPU 监控，
媒体根同时提供视频/音乐播放与文件夹歌单。
面板还自带**聊天页**：多助手、流式输出、附件、联网搜索与会话导入/导出，账户与 key 直接复用面板里已有的。

界面按桌面版复刻（HMCL 视觉语言、Material You 主题、同款图标与动画）：实例、版本、插件、账户、
整合包、会话、技能、体检与 ACP 控制台都在。

![主界面](docs/screenshots/02-main.webp)

## 目录

- [亮点](#亮点)
- [截图](#截图)
- [功能速览](#功能速览)
- [架构](#架构)
- [构建 jar 产物](#构建-jar-产物)
- [实例终端（Web Shell）](#实例终端web-shell)
- [快速开始](#快速开始) — Release / Docker Compose / 裸 `java -jar`
- [首次登录与初始化引导](#首次登录与初始化引导)
- [数据与挂载点](#数据与挂载点)
- [声明式 HTTPS](#声明式-https)
- [环境变量](#环境变量)
- [反向代理](#反向代理)
- [安全说明](#安全说明)
- [构建与开发](#构建与开发)
- [常见问题](#常见问题)
- [设计说明](docs/design-notes.md)
- [Minecraft 服务端](docs/minecraft.md) — 含 Java 运行时下载源
- [种子预览](docs/seed-preview.md) · [种子地图内核](docs/seedmap.md)
- [转码模块（批量编码、硬件加速、GPU 监控）](docs/transcode.md)
- [面板聊天（多助手、流式、附件、联网搜索）](docs/chat.md)
- [图文实例施工稿（ComfyUI 接入 · 反代方案）](docs/image-instance.md)
- [HDSL Studio 设计稿（面板内创作页 · API 后端 · 素材生产）](docs/studio.md)
- [许可](#许可)

## 亮点

### 多 Agent 品牌与创作实例，一个面板

| Agent | 网页入口 | 终端 |
|---|---|---|
| DeepSeek Harness（`dsh`） | dsh 自己的网页 | `dsh tui [--resume]` |
| Kimi Code | `kimi web` | 官方 TUI |
| OpenCode | 1.x：`opencode web`；2.6+：`opencode serve`（官方包内置网页，无需源码编译界面） | 官方 TUI |
| Claude Web（社区工作台） | 它自己的网页 | Claude Code CLI —— 社区引擎 / 官方二进制，**进之前自己选** |
| Octop（自托管助手） | 它自己的网页 | 无（网页控制台） |
| Hermes Agent（实验） | 它自己的网页 | 官方 TUI `hermes --tui`（与网页模式互斥） |
| PI WEB（Pi） | 面板原生工作台 `/pi/<id>`（默认 agegr Pi Web 内核，可切经典手搓版） | 官方 TUI `pi` |
| Qwen Code（TUI 品牌） | 无（纯终端） | 官方 TUI `qwen` |
| MiMo Code（TUI 品牌） | 无（纯终端） | 官方 TUI（原生二进制 / Node 启动器） |
| MiniMax Code（TUI 品牌） | 无（纯终端） | 官方 TUI `mcode` |
| Grok Build（TUI 品牌） | 无（纯终端） | 官方 TUI `grok` |
| ComfyUI（图文实例） | 它自己的网页 | 无（网页工作台） |
| Infinite Canvas（画布） | 它自己的网页（经面板 loopback 守卫改写代理） | 无（网页工作台） |
| MoeKoe Music（音乐台） | 它自己的网页（挂媒体根 NAS 曲库） | 无（网页工作台） |
| ZCode（实验性品类） | `zcode --web` | 官方 TUI（发行包不带参数就是它） |
| HDSL Studio（自家美术生产台） | 面板内页面 `/studio/<id>` | 无（网页控制台） |

同一个品牌的版本装一次、所有实例共用；点一下就在实例之间切换，不用重装、不用换端口、不用记第二套地址。dsh 这边还完整搬来了桌面版的账户、插件、整合包、会话、技能、体检与 ACP 控制台。Qwen / MiMo / MiniMax / Grok 是**纯终端品牌**：实例就是一个 PTY，没有网页进程、端口与 `/i/<id>/` 挂载，启动/停止/打开网页会被明确拒绝。

### 同一个实例，网页和终端都行

「打开」进它的网页模式；「终端」进同一个实例的原生 TUI——同一份 `home`、同一批会话记录：那边开始的工作，这边接着做，不用重新登录、不用重新配账号。终端不是另开一个 shell，而是把 agent 自己的交互界面嵌进页面：关窗/刷新只算 detach，agent 继续跑，回来时把最近 256 KB 输出回放给你。顺序也顺手了——先过开发者密码（30 分钟滑动），Claude Web 再选一下内核，然后才出现终端窗口。

### 一个容器、一个端口，隔离做到实例级

- **一个 JVM、一个端口**（默认 3080）：面板、REST、WebSocket、每个实例的反代全在同一个端口后面，同一张证书；外面再套 nginx/Caddy 也好配。
- **每个实例一份自己的 `home` 与工作区**：dsh 是独立的 `DSH_HOME`，品牌实例把 `HOME`/`USERPROFILE` 指到实例目录——换实例就是换一套账号、配置和会话，彼此不串。
- **实例自己的端口只在回环上**：dsh 实例在 3081–4081 里分配、终身绑定，品牌实例从 20000–60999 里挑一个；对外只有面板这一道门。agent 的凭据落在数据卷里的实例目录，不散在宿主。
- **终端是一张一次性 ticket**（30 秒、绑定实例与会话）：关掉网页不影响 agent，面板退出才一起收掉。
- **两层钥匙**：面板密码 + 开发者密码第二因子；HTTPS 下是完整开发者模式，裸 HTTP 下只当第二道验证——**已设置开发者密码**时远程明文会被强制提升到 `guard=ALL`（还没设密码时不提升，避免首次部署被锁死），且明文下证书/ACME/DNS 凭据路由有 TLS bootstrap 例外；Web Shell/终端仍只在 HTTPS 下开，也能整体关掉。见 [docs/security.md §2.10](docs/security.md)。
- **备份只有一个目录**：配置、证书、账号、实例、`DSH_HOME`、pnpm store 全在 `/data` 下，拷走那一个卷就搬完了（工作区可以另挂宿主机目录）。

## 截图

| | |
|---|---|
| ![主界面](docs/screenshots/02-main.webp) | ![实例列表](docs/screenshots/03-instances.webp) |
| 主界面与启动面板 | 实例列表（DSH / 品牌两层） |
| ![下载](docs/screenshots/04-download.webp) | ![设置](docs/screenshots/05-settings.webp) |
| 下载（真实 npm 版本列表） | 设置（通用） |
| ![品牌实例](docs/screenshots/06-brands.webp) | ![Node.js](docs/screenshots/07-node.webp) |
| 品牌实例（页签与分组原地切换） | Node.js 运行时（18–26 按大版本） |
| ![Minecraft](docs/screenshots/08-mc.webp) | ![初始化](docs/screenshots/01-setup.webp) |
| Minecraft 服务端（默认关闭） | 首启初始化（建管理员账号） |

> 截图来自一份演示数据集：5 个停止态的 dsh 实例，没有真实账号、供应商、路径或口令。
> 重新生成的做法见 [docs/screenshots/README.md](docs/screenshots/README.md)。

## 功能速览

| 项目 | 说明 |
|---|---|
| 交付 | 一个可执行 fat jar（`java -jar hdsl-web.jar`）、一个 Debian 容器镜像，以及 Windows 绿色版（单个 exe，首次运行解压到旁边，之后直接启动；amd64 / arm64，由 CI 构建） |
| 运行前提 | JDK 17+；Node 与 pnpm（dsh 由 pnpm 安装、由 node 运行）。Node 范围随 dsh 版本走：0.2.x 及更早是 `^22.19.0 || >=24.0.0`，0.3.0 起声明 `^24.22.3 || >=26.13.1`（Node 22 已不在声明内；实测仍能启动，面板按声明提示而不拦）。极简镜像里面板可自举：运行时闭包（libstdc++ / libgcc_s / libatomic / setpriv）、CA bundle、CPython、构建工具链（Linux 便携 Zig / Windows w64devkit）与 uv 都在「设置 → 运行环境」按需安装，缺什么、从哪来、落到哪都有记录。FreeBSD 用 `pkg install node npm` 的系统 Node（没有托管构建），交互式终端已支持，但 **dsh 实例不可用**（上游 native addon 与 flock 两层拒绝），系统指标页大部分为空；OpenBSD 同样只能用系统 Node 且 PTY 走 libc `openpty` 兜底，dsh/ZCode 等同样不可用；macOS / BSD 支持 `euid` 探测与属主交还，裸机非容器运行不降权到固定 uid。设置 → 通用 → 平台兼容性会列出当前平台的已知差异，见 [docs/deployment.md §12](docs/deployment.md) |
| 手机 | 窄屏（≤760px）或矮屏（≤520px）自动切换移动版式：主导航收成抽屉、子侧栏变顶部标签条、启动面板变成贴底操作栏；可点区域 44px；支持「加到主屏幕」。见 [docs/ui-spec.md §14](docs/ui-spec.md) |
| 账户 | 为供应商填一次 API Key；供应商与模型来自 [models.dev](https://models.dev)（200+ 家，选中即带出端点、协议与密钥变量），也可手输。阿里云百炼 / 千问与阿里云 Token Plan 是内置一等供应商：不依赖 models.dev 也带端点、协议和模型清单；其模型列表在账户页打开时补拉、并每 6 小时自动刷新。目录优先从 models.dev 的 GitHub 源码归档解析（比 api.json 快一个数量级），归档不可用再回源 api.json；都不可达时退回内置供应商与手输。见 [docs/ui-spec.md §4](docs/ui-spec.md) |
| HTTPS / 证书管理 | 自签、上传 PEM / PKCS#12 / JKS / JCEKS、热重载；按主域名分组管理多张证书与 SNI；内置 ACME DNS-01 自动签发与续期（Cloudflare、阿里云、腾讯云 DNSPod API 3.0、GoDaddy、DigitalOcean、Vultr），支持 staging、通配符、旧配置迁移与独立 DNS 凭据；凭据对话框给出申请入口与最小权限，保存前可「测试凭证」。DNS/CA 凭据存 `auth/acme.json`（0600），证书注册表存 `certs/registry.json`（0600），都不进 `server.yaml`。见 [docs/deployment.md §2](docs/deployment.md) |
| 聊天 | 面板内的多助手聊天页：流式输出、停止、两种重新生成、跨服务模型选择（资源管理器式的来源→品牌→模型树：阿里云百炼是盘符，Qwen / DeepSeek / Kimi / GLM / 混元 / 豆包 / MiMo / StepFun 等是文件夹；来源可折叠、可隐藏并记住状态）、按轮思考/搜索时间线（普通协议与流式也走）、右侧附件预览栏（图片/音视频/PDF 原生渲染，文本分页，CSV 表格）、图片/PDF/Office 附件与长文本转附件、按助手隔离系统提示词；会话存纯 Java H2（自 v0.7.30 起弃用 SQLite，旧 chat.db 自动迁移），可每日备份。可选联网搜索（博查 / DeepSeek / 智谱 / Tavily / Brave / Exa），输入区可按消息选搜索源，模型只会拿到只读的 `search_web` / `scrape_web`，不能触发面板操作。独立 `/chat/settings` 收成 5 组：个人资料 / 模型 / 联网搜索 / 数据与备份 / 安全与网络。内置可开关的「DeepSeek 官方」预设角色：固定 DeepSeek 官方协议，使用官方联网搜索、读链接、来源引用、按块思考/搜索时间线与自动标题，不读面板搜索 provider；默认助手兼容 DeepSeek 的 DSML 文本工具调用。支持会话分叉、单会话导出与 DeepSeek 导出包导入，Markdown 支持 KaTeX 公式。见 [docs/chat.md](docs/chat.md) |
| 纯文本版 | 无 JavaScript 的 `/plain`：登录、会话列表、历史、发送、附件上传/下载、停止与重新生成、改标题/删会话、切模型与思考档位、提权；增强模式下会话与正文长轮询更新，Markdown 与公式由服务端渲染，发送后不用整页刷新。IE11 直接进这里（不再先落「浏览器太旧」提示页），w3m / lynx 保留纯表单路径，`/plain/old` 是确实跑不了时的说明页。会话页是头像列 + 气泡 + 卡片输入区，进入会话自动落底，向上翻阅时轮询不抢滚动。现代界面在入口检测 fetch / WebSocket / flex，缺任何一项就跳到提醒页，可一键进入纯文本版。见 [docs/plain-surface.md](docs/plain-surface.md) |
| 创建实例 | 创建即安装；未安装的实例点「启动」会先装再启；进度与失败原因都在面板上。见 [docs/launcher-orchestration.md](docs/launcher-orchestration.md) |
| 品牌实例 | 安装、版本共享与实验性边界见 [docs/brands.md](docs/brands.md)；已安装版本可在面板删除（使用中或 `current` 指向的版本受保护）；Pi 的原生界面（默认 agegr/pi-web 0.25.0 内核，可切手搓 RPC 经典版；不启动旧 pi-web 网关）见 [docs/pi-native.md](docs/pi-native.md)；图文实例 ComfyUI（源码构建、可选包裁剪到 ~3 GB）见 [docs/image-instance.md](docs/image-instance.md)；第一方 HDSL Studio（面板页 `/studio/<id>`、版本化安装/升级、默认单实例）见 [docs/studio.md](docs/studio.md)；Grok Build（TUI，`~/.grok/config.toml` 注入模型）见 [docs/brands.md](docs/brands.md)；Octop 见 [docs/octop.md](docs/octop.md)；ZCode 见 [docs/zcode-experimental.md](docs/zcode-experimental.md)（版本目录、按实例的最低版本/凭据格式闸门、3.18.x credential-secret 与密钥轮换）。Qwen / MiMo / MiniMax / Grok 是纯终端品牌（无网页进程、端口与 `/i/` 挂载） |
| 界面插件 | 实例页的「插件」分**已安装 / 发现**两栏。已安装：**停用/启用**（只写 profile 的 `cordis.patch.yml`，文件不删，重启生效；没有加载行的插件开关置灰并写明原因）、**有新版**提示。发现：社区目录 1.5 万条，按下载量排序，分类与搜索，兼容性按实例的 dsh 版本判（目录里没有 `engines`，问的是 registry，只问当前页）；面板自带的第一方插件单独一行，离线可装。面板 jar 自带 `@hdsl/dsh-skin` 与 TUI 插件，皮肤跟随面板明暗模式、种子色与壁纸。见 [docs/plugin-management.md](docs/plugin-management.md) |
| Minecraft | 默认关闭的第三方功能；开关在「设置 → 品牌实例」，需开发者密码并阅读 Mojang EULA 与服务条款。存档在 `/home/hdsl/mc`，容器部署必须挂出来。Java 运行时支持清华 TUNA / 华为云镜像下载，目录与 SHA-256 仍用官方值，下载前测速、校验不一致自动回官方。见 [docs/minecraft.md](docs/minecraft.md) |
| 种子地图 | MC 实例页签或独立页面 `/mc/preview`：填版本 + 种子出群系/结构/史莱姆俯视图；Java 内核（cubiomes 移植，秒级大范围）与真服务端（逐格精确）两种引擎，1.12.2 到最新版；支持历史、缩放拖动、结构搜索/过滤/测距与 agent 文本报告。精度差异见 [docs/seedmap-deviations.md](docs/seedmap-deviations.md)。见 [docs/seed-preview.md](docs/seed-preview.md) / [docs/seedmap.md](docs/seedmap.md) |
| 媒体与转码 | 默认关闭的功能；开关同样在「设置 → 品牌实例」，需开发者密码并阅读须知。媒体根同时是播放器的来源：视频支持直接播放、H.264 remux 与 HEVC/AC3 转码缓存，音乐按文件夹建队列并在主界面保留全局播放条；服务端队列批量编码，硬件失败按 QSV → VAAPI → CPU 每次降一档（或完全自动化），参数面板对齐 3FUI；准备文件是跨页工作区，工具改成批量工作台，队列带实时遥测与持续日志，每个作业记录实际启动的 ffmpeg。媒体根是 `/home/hdsl/video`。ffmpeg 走受控运行时：内置 7.1 / 8.1 目录与镜像、BtbN / gyan.dev / Jellyfin 二进制来源、系统 PATH 与 Linux 全编码源码构建，安装/切换/回滚/GC 都在「设置 → 转码」的账本表格里。见 [docs/transcode.md](docs/transcode.md) |
| 下载源 | 设置页可选预设镜像（npmmirror / 中科大 / 腾讯云 / 华为云 / 官方）或手填 URL；保存即生效。见 [docs/deployment.md](docs/deployment.md) |
| 应急 Agent | 面板内置的托底排障 Agent（`:rescue` 子项目打进 jar），默认关闭，需开发者提权开启并二次确认；自带文件/Bash/双后端 Git/统一纯 Java 归档与 root 修复、托管运行时和转码队列管理工具，以 agent uid 执行写与命令，容器缺 `setpriv` 时 fail-closed；工作台支持会话归档与右侧转码队列面板。另有原生 Pi 工作台 `/pi/<id>`。见 [docs/rescue.md](docs/rescue.md)、[docs/pi-native.md](docs/pi-native.md) |
| 安全 | 威胁模型、误配自查与免责统一在 [docs/security.md](docs/security.md)；裸 HTTP 的密码/聊天信封只防被动嗅探，`/plain` + IE11 是已知明文洞（§6.1） |
| 版本锁与迁移 | 实例可**锁定 dsh 版本**（锁定时安装接口拒绝换版本）；换版本前**预演**会失去哪些插件；换完把不兼容的插件**自动停用**并留一条待办（更新 / 保持停用 / 卸载），可整批回滚。见 [docs/plugin-management.md](docs/plugin-management.md) |
| 从零重建 | [docs/build-from-scratch-prompt.md](docs/build-from-scratch-prompt.md) 是一份完整任务提示词，**只在新仓库用** |
| 前端重建 | [docs/frontend-rebuild-prompt.md](docs/frontend-rebuild-prompt.md) 是另一份任务提示词，**只在"前端被故意删除"的能力测试里用**；仓库里有生产前端时它明确失效 |

## 架构

```
浏览器标签页 A：HDSL 面板            浏览器标签页 B：dsh web
   https://host:3080（同一张证书、同一端口）
        │                                   │
        ▼                                   ▼
┌─ 单个容器（HDSL-web）────────────────────────────────────────┐
│  Jetty 边缘（一个 JVM 进程，监听 0.0.0.0:3080）               │
│   ├─ SPA 静态资源（React 构建产物，已打进 jar）               │
│   ├─ /api/*       REST（认证/实例/版本/插件/账户/整合包/…）   │
│   ├─ /ws          WebSocket（日志流、任务进度、状态事件）      │
│   ├─ /ws/terminal WebSocket（原地终端：实例原生 TUI）          │
│   └─ /i/{id}/*    反向代理 → 127.0.0.1:3081-4081             │
│  Java 领域层（自 HDSL 移植）：实例、版本、插件、账户、整合包   │
│  dsh 实例进程池：node bin.js --profile web --port N …        │
│  伪终端：kimi / opencode / dsh / rescue TUI                  │
│  内嵌子系统：:rescue 应急 Agent · Pi Agent Host · Studio jar  │
│  自举运行时（/data/toolchains）：闭包 · CA · CPython · uv     │
│  容器内置 JDK 21 + Node 22 + pnpm + 构建工具链(go/rust/gcc)   │
└───────────────────────────────────────────────────────────────┘
        │  卷：hdsl-data → /data（唯一需要持久化的目录）
        ▼
```

面板与 dsh 是两个彼此独立的页面：面板负责启动和停止，使用在 dsh 自己的页面里。Kimi Code、
OpenCode、Claude Web 与 ZCode 同理——各有自己的网页进程，用同一个 `/i/<id>/` 挂载点代理，
终端也都走同一个 `TerminalManager`（见 [docs/brands.md](docs/brands.md)、
[docs/zcode-experimental.md](docs/zcode-experimental.md)）。容器只带 JDK / Node 这类基础运行时；
缺的运行库、CA、CPython、编译工具链与 uv 由面板自举到 `/data/toolchains`，不修改系统包。
前面再放一层 nginx/Caddy 也支持，`Host` 必须原样透传。细节见
[docs/deployment.md](docs/deployment.md) 与 [docs/design-notes.md](docs/design-notes.md)。

> 架构图见 [docs/architecture/](docs/architecture/README.md)：`context.md` 是系统上下文，
> `full.md` 是全量模块与数据布局，`flows/` 是 MC 安装、品牌启动、认证三条关键时序。

## 构建 jar 产物

前提：JDK 17+；PATH 上有 npm（Gradle 会把 `web/` 的 SPA 打进 jar）。首次编译前先装一次前端依赖。

**一键脚本**（自检 JDK 17+ / jpackage / jlink / Node 20+ / npm；版本取最近 git tag）：

```bash
./package.sh    # Linux / macOS：jar + 宿主格式的 app-image zip（本机自测用）
package.cmd     # Windows：jar + 单文件绿色版 exe（需要 Go；没有则退回落 zip）
# 产物：build/libs/hdsl-web-<版本>.jar
#       build/jpackage/HDSL-web-<版本>-windows-<arch>.exe（双击解出 HDSL/ 并启动）
```

Linux / macOS：

```bash
(cd web && npm ci)
(cd brands/pi-web && npm ci)   # Pi 旧版 Host 依赖（仍需打进 jar）
(cd brands/pi-agegr && npm ci --ignore-scripts)   # Pi 默认 agegr Host 依赖
./gradlew shadowJar
# → build/libs/hdsl-web-0.1.0-dev.jar
# 正式版本号：./gradlew shadowJar -PreleaseVersion=0.7.30
```

Windows（PowerShell）：

```powershell
Push-Location web; npm ci; Pop-Location
Push-Location brands/pi-web; npm ci; Pop-Location
Push-Location brands/pi-agegr; npm ci --ignore-scripts; Pop-Location
.\gradlew.bat shadowJar
# → build\libs\hdsl-web-0.1.0-dev.jar
```

产物是自包含的 fat jar：SPA、Pi Agent Host、内嵌 Studio 与应急 Agent、第一方插件和默认配置都在里面，`java -jar` 直接跑，不依赖外置静态文件。若宿主没有 npm（例如离线容器构建阶段），需预先把 `brands/pi-web/out/host` 与 `brands/pi-agegr/out/host`（都含 `manifest.json`）备好，否则 `checkPiWebHost` 或 `checkPiAgegrHost` 会拒绝打包。
测试、前端开发服务器与容器构建见[构建与开发](#构建与开发)。

## 实例终端（Web Shell）

实例行上的「终端」按钮就地打开该实例的原生 TUI——Kimi Code、OpenCode、ZCode、Claude Web，以及
dsh 的 `dsh tui [--resume]`。终端跑在面板自己的 WebSocket 上：**不新增端口，也不需要反向代理**。

- **同一个实例，网页和终端互通**：共用一份 `home` 与会话。关窗、刷新只算 detach，agent 继续跑，
  再点「终端」回放最近 256 KB 输出。
- **以实例为单位**：一个实例同时只允许一个终端；打开终端会先停掉它的网页模式，避免抢 agent 状态。
- **不是通用 shell**：PTY 里只有该品牌的 TUI 进程，没有登录 shell、文件上传或端口转发。
- **鼠标 / 选择两种模式**：TUI 接管鼠标时（`?1002h`/`?1003h`）拖动会被程序吃掉。头部开关
  （`Ctrl+Shift+M`）切到选择模式后，鼠标事件不再转发，框选由面板接管（选区期间按住画面、
  退出后补写），右键能复制/搜索，`Ctrl+Shift+C` 直接复制。

前提三条：面板真的在讲 HTTPS（或反代终结 TLS 且开了 `https.trust_forwarded_proto`）、已设开发者密码
（30 分钟滑动提权）、Web Shell 总开关开着（设置 → 开发者模式）。HTTP 下按钮不显示，接口返回
403 `insecure_transport`。

Windows 10 1809 起用系统自带 ConPTY，同样是浏览器里的真终端，服务形态（session 0）也能用；
更早的系统返回 409 并带实际 build 号，不回落桌面窗口。

> 终端入口等价于远程代码执行：只应在回环或可信网络上开放；要暴露公网，必须在网络层再加一道保护
> （反代鉴权 / VPN / 白名单），或者关掉开关。威胁模型、PTY 实现与验收见
> [docs/web-shell.md](docs/web-shell.md)。

浏览器之外还有第一方客户端 `hdsl-tui`（linux / darwin 的 amd64、arm64，与 windows 的 amd64），随每版 Release
发布，适合手机 SSH 与无图形环境：

```bash
curl -fsSL https://raw.githubusercontent.com/nas200-timmy/HDSL-WEB/main/scripts/install-hdsl-tui.sh | sh
```

安装、退出码与 Windows 细节见 [client/README.md](client/README.md)。

## 快速开始

### 方式零：下载 Release 产物

从 [Releases](https://github.com/nas200-timmy/HDSL-WEB/releases) 下载 `hdsl-web-<版本>.jar`
以及 `SHA256SUMS.txt`：

```bash
sha256sum -c SHA256SUMS.txt
HDSL_DATA="$PWD/data" HDSL_PORT=3080 java -jar hdsl-web-<版本>.jar
```

jar 的运行前提见「方式二」（JDK 17+ 与 Node/pnpm）。Docker 部署推荐用方式一。

不想装 JDK 的话，同一 Release 还有 Windows 绿色版：
`HDSL-web-<版本>-windows-amd64.exe` / `-arm64.exe`（由 CI 在 tag 上构建并上传；其它平台
直接用 jar）。**双击这个 exe** 就会在它旁边解出 `HDSL/` 并启动面板，自带 jlink 运行时，
数据落在 `HDSL/data/`——不写注册表、删这个目录即卸载。装在 Program Files 这类不可写
目录时会自动改放 `%LOCALAPPDATA%\HDSL-web`。见 [docs/deployment.md §13](docs/deployment.md)。

### 方式一：Docker / Compose（推荐）

镜像发布在 GitHub Container Registry，`linux/amd64` 与 `linux/arm64` 双架构，`docker pull`
会按机器自动选择：

```bash
docker pull ghcr.io/nas200-timmy/hdsl-web:latest

docker run -d --name hdsl-web --restart unless-stopped \
  -p 3080:3080 \
  -v hdsl-data:/data \
  -v hdsl-mc:/home/hdsl/mc \
  -e HDSL_ADMIN_PASSWORD='换成一个强口令' \
  ghcr.io/nas200-timmy/hdsl-web:latest
```

第二个卷是 MC 服务端的存档与服务端程序（只在开启 MC 功能后用到）。**不挂它，重建容器就等于
删掉世界**——那里面唯一不可再生的东西就是存档。用宿主目录也行：`-v /srv/mc:/home/hdsl/mc`
（入口会把它的属主校正到 uid 1000；宿主目录权限异常时也可手工 `chown -R 1000:1000`）。

版本化标签与 Release 一一对应（如 `ghcr.io/nas200-timmy/hdsl-web:0.6.0`）。从源码构建：

```bash
cd HDSL-web

# 可选：首次启动的管理员口令（不设则首次打开网页时创建管理员账号）
export HDSL_ADMIN_PASSWORD='换成一个强口令'
docker compose up -d --build
```

也可以让向导问完再构建——数据目录、工作区、端口、镜像源一次问清，连 docker 没装都会提示：

```bash
./docker-install.sh          # 交互；--yes + 参数走非交互，--dry-run 只看计划
./docker-install.sh --doctor # 只体检：docker/buildx/端口/磁盘，缺什么给什么命令
./docker-install.sh --base fedora   # 换运行时底座（debian 默认，另有 opensuse）
./docker-install.sh --mc-ports 25565-25575  # 顺带把 MC 游戏端口映射到宿主（默认不开）
./docker-install.sh --heap-max 2g --memory 4g # JVM 堆上限 2g（默认 2g，按内存自适应）、容器总内存上限 4g
```

它不依赖 compose（NAS 上常常没有），同名容器存在时会问「重启 / 重建容器 / 重新构建镜像」。
本地构建的镜像名带着版本与时间戳，例如 `hdsl-web:v0.6.34-build-debian13-20261030-1530`。
构建需要 buildx：Ubuntu 的 `docker.io` 常常不带它，`--doctor` 会照本机包管理器给出准确的那条
命令（`apt-get install docker-buildx` / `dnf install docker-buildx-plugin` / `pacman -S docker-buildx` …），
`--install-docker` 装 docker 时会顺带补上。

打开 `http://<主机>:3080`：设了 `HDSL_ADMIN_PASSWORD` 就用 `admin` + 该口令登录；否则自动进入
初始化引导页，设置用户名和密码后即创建账号并进入面板。默认是纯 HTTP；要 HTTPS 见
[声明式 HTTPS](#声明式-https)。

### 方式二：裸 `java -jar`（不用 Docker）

前提：JDK 17+、Node、pnpm（`corepack enable pnpm`，或 `npm i -g pnpm`）。Node 范围随 dsh 版本走：0.2.x 及更早 `^22.19.0 || >=24.0.0`，0.3.0 起 `^24.22.3 || >=26.13.1`。
Node 版本范围是 dsh 自己的 `engines` 要求；pnpm 既是 dsh 的安装器，也是插件管理的转发目标。
jar 的构建见[构建 jar 产物](#构建-jar-产物)。

> **只有 JDK 和 jar 也能跑起来**，但装 dsh 版本/插件/品牌工具之前必须先有 Node 与 pnpm，
> 否则创建实例只会得到一句安装失败。两条路：
>
> 1. 面板自己装：实例页顶部会挂一条「缺少 Node.js 工具链」的提示，点「一键安装」即可
>    （下载到 `<数据目录>/hdsl/runtimes`，含 pnpm，不动系统）；也可以进「设置 → Node.js」。
> 2. 系统装：`sudo apt install nodejs npm && sudo npm i -g pnpm`（或 nodejs.org 的 LTS 包）。
>
> 面板启动时也会在控制台把这条打印出来（`runtime: node MISSING, pnpm MISSING`），`docker logs`
> 里同样能看到。

```bash
HDSL_DATA="$PWD/data" \
HDSL_PORT=3080 \
HDSL_ADMIN_PASSWORD='换成一个强口令' \
  java -jar build/libs/hdsl-web-0.1.0-dev.jar
```

```powershell
# Windows（PowerShell）
$env:HDSL_DATA = "$PWD\data"
$env:HDSL_PORT = "3080"
$env:HDSL_ADMIN_PASSWORD = "换成一个强口令"
java -jar build\libs\hdsl-web-0.1.0-dev.jar
```

Windows 上有两个目录，别混：

- 启动器用户目录 `%APPDATA%\.hdsl`（可用 `-Dhdsl.home=` 或 `HDSL_USER_HOME` 覆盖）：实例、
  运行时装在这里，不受「从哪双击启动」影响。
- 面板数据目录 `HDSL_DATA`（默认 `./data`，相对当前工作目录）：账号、配置、证书、pnpm store
  在这里。裸部署建议显式设一个绝对路径。

不用环境变量也行：`hdsl-web` 会读 `$HDSL_DATA/server.yaml`（默认 `./data`），没有配置文件就用
内置默认值。`java -jar … -version` 只打印版本号后退出。Windows 裸部署的实测限制见
[docs/windows-bare-deploy.md](docs/windows-bare-deploy.md)。

### 首次登录与初始化引导

- 设了 `HDSL_ADMIN_PASSWORD`：首次启动自动创建 `admin` 账号，直接登录；重启不会重置已存在的口令。
- 没设：服务端不生成任何密码，保持「待初始化」；打开网页进入引导页，填写用户名（1–32 位、不含
  空白）和密码（至少 6 位）后点击「创建并进入」，创建成功即自动登录。
- 引导页只在没有任何用户时可用（`GET /api/auth/status` 的 `setupRequired` 为 true）；之后访问
  会被拒绝（409），正常走登录页。
- 已初始化后可在「设置 → 通用 → 修改密码」更换密码；修改成功后其它浏览器中的会话会被退出
  （当前会话保留）。

## 数据与挂载点

容器里有一个必须挂的挂载点，另有三个可选挂载点：

| 挂载点 | 必须？ | 内容 |
|---|---|---|
| `/data` | 必须持久化 | 面板的全部状态：配置、口令、证书、实例、`DSH_HOME`、pnpm store |
| `/home/hdsl/workspace` | 可选 | dsh 的工作区：会话读写文件的地方，也是 dsh 进程的工作目录。不挂就是容器内目录（重建会丢）；挂了就随你（宿主目录 = dsh 直接编辑真实文件，命名卷 = 留在容器外） |
| `/home/hdsl/mc` | 可选（开了 MC 功能就必须） | Minecraft 服务端的存档、`server.jar`、日志。**不挂就是容器内目录，重建容器等于删世界**；compose 默认挂 `hdsl-mc` 卷，`docker-install.sh` 也会问 |
| `/home/hdsl/video` | 可选（用转码时应当挂） | 媒体根：片源与产物。不挂就是容器内目录，重建容器会丢；compose 用 `HDSL_VIDEO_DIR` 指到宿主影音库，`docker-install.sh` 用 `--video`。硬件编码还要另外直通 `/dev/dri` 或 GPU |

`HDSL_DATA`（容器内固定为 `/data`）是必须持久化的目录。dsh 实例的 `DSH_HOME`、pnpm store 都在
它下面，所以「挂一个卷、备份一个目录」就覆盖全部状态。

| 路径 | 内容 | 需要备份 |
|---|---|---|
| `/data/server.yaml` | 声明式配置（监听、HTTPS、认证），可手写，也可由面板证书上传回写 | 是 |
| `/data/certs/` | TLS 身份：上传的 `uploaded.pem`/`uploaded.key` 或 `uploaded.p12`；首启自签是 `self-signed.pem`/`self-signed-key.pem` | 是 |
| `/data/auth/users.json` | 管理员账号的口令哈希 | 是 |
| `/data/auth/developer.json`、`agent.json`、`acme.json` | 开发者口令、agent 口令、ACME DNS / CA 凭据（0600 root） | 是 |
| `/data/logs/` | 服务端日志 | 否 |
| `/data/tmp/` | 上传暂存（插件 `.tgz`、证书、整合包 `.dspack`） | 否 |
| `/data/exports/` | 导出的整合包产物（`GET /api/exports` 列出的就是它） | 否 |
| `/data/hdsl/` | `hdsl.home`：启动器自己的全部状态（可用 `-Dhdsl.home=` 覆盖） | 是 |
| `/data/hdsl/launcher-settings.json` | 启动器设置（代理、并发、下载源、隔离模式、工作区选择等） | 是 |
| `/data/hdsl/instances/<id>/` | 每个实例：`instance.json`、`dsh/`、`home/` | 是 |
| `/data/hdsl/homes/<版本>/` | 共享隔离模式下多个实例共用的 home | 是 |
| `/data/hdsl/runtimes/<版本>/` | 自下载的 Node 运行时；镜像已内置 Node，通常为空 | 否 |
| `/data/hdsl/catalog/` | 远程目录缓存（快速安装预设、models.dev，12 小时 TTL） | 否 |
| `/data/hdsl/logs/` | 从日志窗口导出的日志文件 | 否 |
| `/data/pnpm-store/` | pnpm 共享仓库（`storeDir`），多实例装同一个包时硬链接复用 | 否（可重建） |
| `/data/corepack/` | corepack 缓存（`COREPACK_HOME`） | 否 |
| `/data/minecraft/` | MC 的版本缓存（`versions/`）与删除/导入前的安全备份（`backups/`）；世界本身在 `/home/hdsl/mc` | 备份是，缓存否 |
| `/data/transcode/` | 转码自己的状态：`feature.json`（功能门）、`queue.json`、`presets/`、每个任务的日志、`tools/ffmpeg/`（受控 ffmpeg 运行时：版本线、`current` 指针、构建记录与回滚）；片源与产物在媒体根 | 预设是，其余可重建 |
| `/data/toolchains/` | 自举与构建工具链（root 拥有、agent 不可写）：运行时闭包、CA bundle、CPython、Zig / w64devkit、uv、ffmpeg 构建工具链 | 否（可重装） |
| `/data/instance-id` | 面板实例 id：会话 cookie 按「实例 + 端口」命名，删掉等于让所有登录失效 | 是 |
| `/data/chat/` | 面板聊天：`chat.mv.db`（纯 Java H2，会话/助手/附件元数据；v0.7.30 起弃用 SQLite，旧 `chat.db` 首次启动自动迁移）与 `files/`（按 sha256 去重的附件与抽取文本） | 是 |
| `/data/backup/` | 聊天备份 `chat-backup-<时间>/`（`chat.sql` 快照、附件、manifest）；目录与保留份数可在聊天设置里改 | 是 |

工作区是 dsh 会话的「项目根」，不是面板放实例的目录。要持久化或让 dsh 直接编辑宿主机目录，
取消 compose 里对应那行的注释：`- /srv/dsh-workspace:/home/hdsl/workspace`（让 uid/gid 1000
可读写）或 `- hdsl-workspace:/home/hdsl/workspace`（命名卷）；也可以用 `HDSL_WORKSPACE` 指到
别的已挂路径。已有实例保留创建时记录的工作区，新建的才用新的。

备份与迁移的做法：停容器 → 整个拷走 `/data`；工作区挂了卷就一起拷。恢复同理。细节见
[docs/deployment.md](docs/deployment.md)。

## 声明式 HTTPS

配置优先级：环境变量 > `server.yaml` > 内置默认值。`server.yaml` 的每个键都可选；写错或写了
非法值会启动失败并指出是哪一行/哪个字段。

```yaml
# <HDSL_DATA>/server.yaml
bind_host: 0.0.0.0        # 默认 0.0.0.0
port: 3080                # 默认 3080；HTTPS 启用时同一端口直接说 TLS
public_base_url: https://dsh.example.com   # 反代后的公网基址；用于自签证书的 SAN 与 --trusted-host

https:
  enabled: true           # 默认 false（纯 HTTP，仅建议回环）
  # 方式 A：PEM 证书链 + 私钥（相对路径按 HDSL_DATA 解析，也可写绝对路径）
  cert_file: certs/fullchain.pem
  key_file:  certs/privkey.pem
  # 方式 B：PKCS#12；同时配置时 PKCS#12 优先
  pkcs12_file: certs/site.p12
  pkcs12_password: "…"
  redirect_same_port: true  # 默认 true：TLS 端口同时接明文请求，一律 308 跳到 HTTPS
  redirect_http: false    # true = 另开一个纯 HTTP 端口，把所有请求 308 到同主机的 HTTPS
  redirect_port: 80       # 上面那个 HTTP 端口，默认 80

auth:
  disabled: false         # true 只有 bind_host 是回环地址时才允许（开发用）
  session_ttl_hours: 168  # 会话有效期，滑动续期，默认 168 小时（一周）

logs:
  audit_days: 180         # 审计日志保留天数，180–1460（默认 180）
  panel_days: 180         # 面板日志保留天数，同上；最新一份永不删除
```

日志落在 `<HDSL_DATA>/logs`：启动时清一次，之后每 24 小时一次。设置页「关于 → 日志」里可以**调大**这两个窗口（需要开发者密码，只能往上调），调小请改上面的配置。界面本身只读**最近 3 天**的日志——更早的仍在磁盘上，查看要用终端或 `curl`；`.xz` 归档同理。

清理之前会先看时钟可不可信：每 30 分钟用单调钟跟墙钟对一次，发现跳变（>5 秒）就**一个文件都不删**，直到重启面板；某份日志的 mtime 在未来同样算时钟往回跳过。已知边界：面板**没在跑**的时候发生的跳变抓不到——那时没有单调钟可对照。阈值刻意选在安全侧：宁可少删一次，也不在可疑的时钟下删日志；因此一次大幅校时（chrony 快速 slew）也可能被判成跳变。

### 两步启用 HTTPS

1. 首启自签：把 `https.enabled` 设为 `true`（或 `HDSL_HTTPS=true`）而不配证书，第一次启动会
   自动生成自签证书放进 `/data/certs/`。可以直接用，浏览器会告警（点继续即可）。
2. 面板上传证书，热切换：登录后进「设置 → TLS 证书」，上传 PEM（证书链 + 私钥）或 `.p12`
   （+ 口令）。选择会写回 `server.yaml`，然后在不重启、不换端口的前提下换掉身份；运行时切换
   失败会回滚为明文并返回 `restartRequired: true`，重启容器即应用。

自签证书的 SAN 会带上 `public_base_url` 的 host、`localhost`/`127.0.0.1`、本机所有网卡地址与
主机名——没有域名、直接用 `https://<IP>:3080` 打开也不会证书域名不匹配。

面板里也能直接生成：设置 →「HTTPS 证书」→「生成并使用自签名证书」，同一端口立刻切到 HTTPS。
它是临时方案——浏览器会提示证书不受信任，不能证明服务器身份，只适合内网或短期使用。

面板也内置 **ACME DNS-01** 自动签发/续期：有公网域名和 DNS provider token 时，在
「设置 → HTTPS 证书 → ACME」配置即可，不需要 certbot，也不需要开放 80 端口。支持
Cloudflare / 阿里云 / DNSPod / GoDaddy / DigitalOcean / Vultr，建议先用 staging 跑通。
DNS/CA 凭据存 `auth/acme.json`（0600），不进 `server.yaml`。详见
[docs/deployment.md §2](docs/deployment.md)。

### 用 IP 直连是正常用法

没有域名、没有反代、也不想暴露到公网的部署，地址就是那串 IP。HTTPS 打开后：

- 同一个 TLS 端口也接明文（`redirect_same_port`，默认开）：明文请求一律回
  `308 Location: https://<同主机>:<同端口><同路径>`；内容永远不会以明文发出。
- 想只认 TLS：把 `redirect_same_port` 设为 `false`。想再开一个固定明文端口做跳转：
  `redirect_http: true` + `redirect_port`。

机制与回滚细节见 [docs/design-notes.md](docs/design-notes.md)。

## 环境变量

| 变量 | 默认 | 作用 |
|---|---|---|
| `HDSL_DATA` | `./data`（镜像内 `/data`） | 数据目录；`server.yaml`、证书、实例、pnpm store 都在它下面 |
| `HDSL_PORT` | `3080` | 主监听端口。HTTPS 启用时是同一个端口；`0` 表示让系统随机选（测试用） |
| `HDSL_BIND_HOST` | `0.0.0.0` | 主监听地址。只想本机访问可设 `127.0.0.1` |
| `HDSL_BASE_PATH` | 空 | 面板被反代在子路径下时的挂载前缀（如 `/panel`）。反代须剥前缀，见[反向代理](#反向代理) |
| `HDSL_HTTPS` | `false` | 只接受 `true`/`false`；等价于 `https.enabled` |
| `HDSL_TRUST_FORWARDED_PROTO` | `false` | 只接受 `true`/`false`；等价于 `https.trust_forwarded_proto`。反代终结 TLS 时打开，`X-Forwarded-Proto: https` 才算 HTTPS（前提：面板只能经反代访问） |
| `HDSL_TRUSTED_PROXIES` | 空 | 等价于 `network.trusted_proxies`：允许替客户端地址作证的反代 IP（逗号分隔）。默认谁也不信；配置后安全判定按 `X-Forwarded-For` 解析真实客户端，只在面板确实只经这些反代暴露时设置 |
| `HDSL_WEB_SHELL_ENABLED` | `true` | 实例终端（Web Shell）总开关；等价于 `server.yaml` 的 `web_shell.enabled`。关掉后终端按钮隐藏、打开接口返回 403。设置页「开发者模式」也能改 |
| `HDSL_ADMIN_PASSWORD` | 空 | 仅首次启动且数据目录里没有用户时，用它创建 `admin` 账号；已存在账号时忽略 |
| `NPM_CONFIG_REGISTRY` | `https://registry.npmjs.org/` | 下载源的回退值；面板设置优先。面板里改完立即生效，改环境变量要重启容器 |
| `JAVA_OPTS` | 空 | 追加到 `java` 命令行的 JVM 参数。没写 `-Xmx`（或 `-XX:MaxRAMPercentage`）时镜像入口脚本按容器内存自动算堆（上限见 `HDSL_JAVA_HEAP_MAX`）并附加 G1 抗 Full GC 参数；写了 `-Xmx` 则完全以你写的为准 |
| `HDSL_JAVA_HEAP_MAX` | `2g` | 容器内 JVM 堆上限封顶值，同时按比例按容器 cgroup 内存收缩（支持 `2g`/`512m` 后缀，无单位数字按 MB 算）。构建期也可用 `--build-arg HDSL_DEFAULT_JAVA_HEAP_MAX=…` 改镜像默认上限 |
| `PNPM_STORE_DIR` | `/data/pnpm-store` | pnpm 共享仓库位置（入口脚本会写进 pnpm 配置）；一般不用改 |
| `HDSL_WORKSPACE` | 空 | dsh 工作区路径。不设时用 `$HOME/workspace`（镜像内 `/home/hdsl/workspace`）；新建实例默认用它 |
| `HDSL_PREVIEW_EXTREME_TIMEOUT_MINUTES` | `60` | 种子预览「极限」档子进程的超时（分钟，1..1440）。极限档 8192² 采样在独立 JVM 里渲染，调大它换时间；见 [docs/seed-preview.md](docs/seed-preview.md) |
| `HDSL_ZCODE_PACKAGE` | 空 | 实验性 ZCode 的发行包目录（需含 `bin/zcode.mjs`）；不设时找 `<数据目录>/zcode/current/`。见 [docs/zcode-experimental.md](docs/zcode-experimental.md) |
| `HDSL_ZCODE_NODE` | 空 | 跑 ZCode 用的 node：命令名（按 `PATH` 查找）或绝对路径；不设时用 PATH 上的 `node` |

上面表格之外的一切（证书路径、`auth.disabled`、`redirect_same_port` 等）都从 `server.yaml`
读。dsh 实例端口从 3081–4081 分配、终身绑定，只监听回环，不对外发布。

环境变量盖过 `server.yaml`：镜像里已经设了 `HDSL_PORT=3080`，想换端口要改 `HDSL_PORT`（改
`server.yaml` 的 `port` 会被忽略）；要用 `server.yaml` 的 `port` 就把 `HDSL_PORT` 显式清空。

ZCode 是实验性品类，不在稳定性承诺内；定位、构建方式与限制见
[docs/zcode-experimental.md](docs/zcode-experimental.md)。pnpm 的配置为什么不能只靠环境变量，
见 [docs/design-notes.md](docs/design-notes.md) 的「下载源与 pnpm 配置」。

## 反向代理

面板本身可以被 nginx / Caddy / 网关架在域名后面。两种挂法都实测过（SPA、登录、API、WebSocket、
品牌实例 `/i/<id>/`、壁纸资产全链路）。

**先决定谁终结 TLS，只选一个**——面板自己开 HTTPS，还是外层代理开 HTTPS。混着配就会出现
「明明上了证书，浏览器还在走 HTTP」或两个证书互相打架。两种拓扑的完整 nginx/Caddy 配置、
子路径 `/hdsl/` 写法、排错对照表和验收命令都在
[docs/deployment.md §1](docs/deployment.md#1-再套一层反向代理nginx--caddy)。

根路径挂载（推荐，零配置）：

```nginx
location / {
    proxy_pass http://127.0.0.1:3080;
    proxy_set_header Host $host;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
}
```

子路径挂载：面板设 `HDSL_BASE_PATH=/panel`，反代剥前缀转发：

```nginx
location /panel/ {
    proxy_pass http://127.0.0.1:3080/;    # 尾部斜杠 = 剥掉 /panel 前缀
    proxy_set_header Host $host;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
}
```

两种挂法都必须透传 WebSocket 升级头，否则实例列表、任务进度和品牌实例状态不会刷新（页面其余
功能不受影响）。剥前缀、`Host` 透传与 `<base href>` 的机制见
[docs/design-notes.md](docs/design-notes.md)。

**TLS 在反代终结时**（面板自己只讲 HTTP，nginx/Caddy 负责证书）：在 `server.yaml` 里打开

```yaml
https:
  trust_forwarded_proto: true
```

并确保反代发送 `proxy_set_header X-Forwarded-Proto $scheme;`（Caddy 默认就发）。打开后
`X-Forwarded-Proto: https` 才被当作 HTTPS：开发者模式、Web Shell 和 `Secure` 会话 Cookie
都靠它判断，否则面板会诚实地认为自己不在 HTTPS 上。这个开关只在面板**只能**经反代访问时打开
——能直接连到面板 HTTP 端口的客户端可以自己写这个头。反过来，已经由反代终结 TLS 时不要再
生成面板自己的自签名证书，接口会拒绝（`tls_terminated_upstream`）。

## 安全说明

> 完整的威胁模型、误配自查清单与免责声明在 **[docs/security.md](docs/security.md)**。
> 这里只留最该知道的部分。

> Windows 没有 POSIX 的 0600 语义：多用户机器上，凭据文件可能被同机其他账户读到。按单用户
> 机器对待，并且不要把数据目录暴露到公网可访问的位置。

- **登录门**：除了 `POST /api/auth/login|setup`、`GET /api/auth/status`、`GET /api/health` 与
  不含数据的 SPA 外壳，其余 `/api/*`、`/ws`、`/i/*` 都要会话。口令用 PBKDF2WithHmacSHA256
  （per-user 盐、21 万次迭代），文件 0600；改口令或改用户名会踢掉该用户的其它会话。
- **登录失败有预算**：同一来源地址 5 分钟内错 15 次，第 16 次起拒绝 10 分钟（带 `Retry-After`），
  期间口令正确也进不来。来源地址默认取 TCP 对端，不信任任何转发头；只有把反代地址写进
  `network.trusted_proxies`（或 `HDSL_TRUSTED_PROXIES`）后，来自这些反代的
  `X-Forwarded-For` 才被采信。没配时面板在反代后面，这份预算是**所有访问者共用**的；
  配了却又允许直连，等于让客户端自报地址绕过预算。
- **开发者模式是第二把锁**：独立口令（`auth/developer.json`，0600）。HTTPS 下是完整模式；
  裸 HTTP 下只当第二道验证（**已设置开发者密码**时远程强制 `guard=ALL`；还没设密码时
  不提升，否则首次部署会被自己的守卫锁死），Web Shell/终端仍要求 HTTPS。**明文且尚未
  启用 TLS 时，证书/ACME/DNS 凭据路由有一条例外**：只要求登录会话，不受开发者第二因子
  保护，用于先配好证书再启用 HTTPS；把面板以明文暴露给不可信网络即接受该风险，启用
  HTTPS 后恢复正常门禁。见 [docs/security.md §2.10](docs/security.md)。提权 30 分钟滑动；
  它守的是终端、E-Stop、守卫档位、装包这些"能执行代码"的动作。
- **裸 HTTP 的应用层加密**：密码字段与 `/api/chat/*` 可走 X25519 + ChaCha20-Poly1305
  信封，只防被动嗅探，不防主动 MITM；`/plain` + IE11 是已知明文洞。不要拿它替代 HTTPS，
  见 [docs/security.md §6.1](docs/security.md)。
- **agent 访问是另一把较小的钥匙**：agent 用自己的密码（`auth/agent.json`）走
  `POST /api/developer/agent-auth` 换票——免会话，但必须有人正在提权，票随提权一起失效。
  scope 十三类（read / mc / mc-console / system / instances / config / plugins / transcode /
  transcode-raw / chat-read / chat-write / chat-search / chat-probe），默认只读，未分类路由一律拒绝；
  `/i/*`、`/ws/*` 与凭据类路由对票永不开放。**自杀闸靠内核身份**：面板从请求连接反查
  `/proc` 推导调用者住在哪个实例，三个家族（dsh / 品牌 / ZCode）的停 / 删 / 开终端 /
  launch 打到自己一律 `409` 并写明原因；推导不出又未绑定的票，致命操作一律拒绝。在实例
  里换票，票会自动绑对自己的 `family/id`，模型不用知道自己是谁。操作员也可以在设置页用
  提权会话直接签一张并一键复制给 agent（`/api/developer/agent-token`）——未绑定也安全，
  因为闸门认的是请求时的调用者身份。见 [docs/panel-agent.md](docs/panel-agent.md)。
- **实例终端效果上等于 RCE**：五道门（E-Stop → 总开关 → HTTPS → 开发者口令 → 提权）之后才启动，
  启动的是适配器解析出的 argv、**不经 shell**（Windows 上 `.cmd`/`.bat`/`.ps1`/`.com` 一律拒绝）。
  面板只应监听回环或可信网络；公网暴露必须在网络层再加保护。见
  [docs/web-shell.md §4](docs/web-shell.md)。
- **容器里的身份划分**（v0.6.44 起）：面板是 root、每个 agent 进程降权到 uid 1000，`auth/`、
  `certs/`、`logs/`、`server.yaml` 归 root 0700/0600——agent 读不到也改不了，也 `kill` 不掉面板。
  **裸部署没有这一层**（面板与 agent 同 uid），要隔离就用容器。
- **不在保护范围内的**：供应商 API key（agent 与 ACP 会话要用它调模型）、实例之间的互相可写、
  Windows 的 0600 语义。理由与缓解见 [docs/security.md §6](docs/security.md)。
- 首启自签证书会让浏览器告警，这是预期行为；正式使用请上传受信任的证书。

实现细节见 [docs/design-notes.md](docs/design-notes.md)。

## 构建与开发

```bash
# 后端：编译 + 全部测试（JUnit 5，含 rescue 子项目与第一方插件测试）+ fat jar
./gradlew build

# 只跑测试
./gradlew test

# 前端单元测试（test/*.test.ts）与类型检查/兼容底线
cd web && npm test && npm run typecheck && npm run compat

# 前端开发服务器（默认 5173，把 /api /ws /i 代理到 127.0.0.1:3080）
cd web && npm install && npm run dev
cd web && npm run build

# 容器
docker build -t hdsl-web .
docker compose up -d

# 端到端冒烟：真实 npm 安装 dsh → 启动 → 反代访问 → 停止后确认 /i/ 404
bash scripts/e2e-real.sh
```

打包单个 jar 见上文[构建 jar 产物](#构建-jar-产物)；第一次构建前都要先装好 `web`、`brands/pi-web` 与 `brands/pi-agegr` 三处 `node_modules`（前两者 `npm ci`，后者 `npm ci --ignore-scripts`）。
Docker 构建不需要本机依赖——`web` 与 `piweb` 两个 Node 阶段分别产出 SPA 和 Pi Host 后拷进无 npm 的 Gradle build 阶段。

`scripts/e2e-real.sh` 会真的访问 npm registry、装一个 dsh 版本并启动，耗时几分钟，需要网络。
`scripts/` 下还有什么、各自验什么、怎么跑，见 [scripts/README.md](scripts/README.md)。
开发时的分工是：先起后端（3080），再 `npm run dev`，浏览器开 5173；后端没起时页面会报连接/
登录失败，属预期。

兼容底线与 CI 闸门见 [docs/compatibility.md](docs/compatibility.md)。

## 常见问题

浏览器提示证书不安全。首启用的是自签证书，属正常。点「继续访问」，或到「设置 → TLS 证书」
上传正式证书（立即生效，无需重启）。

npm / pnpm 下载很慢。首选「设置 → 下载源」：选预设（`npmmirror` / 中科大 / 腾讯云 / 华为云 /
官方）或填自己的镜像 URL，保存即生效、不用重启容器。没有面板可点的时候（裸跑、无人值守部署）再
用环境变量：运行时设 `NPM_CONFIG_REGISTRY`；构建镜像时用 `--build-arg NPM_REGISTRY=…`（只影响
构建期）。面板设置压过环境变量，环境变量只是回退值。细节见
[docs/deployment.md](docs/deployment.md)。

端口被占用。面板端口冲突改 `ports` 映射和 `HDSL_PORT`；dsh 实例用的 3081–4081 只在容器内回环，
不占宿主机端口。

实例启动后立刻消失，或一直停在「启动中」、`/i/<id>/` 返回 502。先查内核的
`fs.inotify.max_user_watches` 配额——dsh 启动要监视 profile 目录，配额不足时 node 会静默退出或
不打印就绪行。面板「设置 → 运行环境」的 File watchers 一行会直接标出是否不足，调大办法见
[docs/deployment.md](docs/deployment.md#8-宿主-inotify-配额多实例)。

pnpm store 想放到别处。改 `PNPM_STORE_DIR`（入口脚本会写进 pnpm 配置）。store 与实例目录要在
同一文件系统上，否则 pnpm 只能复制、不能硬链接；默认两者都在 `/data` 下。

裸跑时数据放在哪。默认 `./data`；用 `HDSL_DATA` 指定。`hdsl.home` 自动取 `<HDSL_DATA>/hdsl`，
也可以用 `-Dhdsl.home=/path` 覆盖（优先级更高）。

用 bind mount 而不是命名卷时权限报错。容器里**面板是 root、agent 是 uid/gid 1000**：入口每次启动
会把 `/data`、`/home/hdsl`（含 `workspace` 与 `mc` 两个挂载点）校正到 1000，再把 `auth/`、`certs/`、
`logs/`、`server.yaml` 收回 root。仍报权限错时先看 `stat -c '%u:%g %a' <宿主目录>`，需要时
`sudo chown -R 1000:1000 ./data`。命名卷没有这个问题。

日志在哪。容器里看 `docker compose logs -f hdsl-web`；服务端日志同时落在 `/data/logs/`，实例
运行日志从面板的「日志」标签看，导出目录是 `/data/hdsl/logs/`。

装某个插件时报 node-gyp / 找不到编译器。镜像已带 `python3` / `make` / `g++`（面板内构建 ZCode
时也要用），`git`、`xz-utils`、`zstd` 也都装了。仍然报缺编译器时先看它要的是不是别的东西
（`cmake`、`pkg-config` 之类），再基于本镜像加一层补装。

改了 `server.yaml` 要重启吗。手改文件需要重启。面板上传证书不需要（热重载/运行时切换）。
设置页「开发者模式」里的 Web Shell 开关和开发者密码是即时生效的。

实例上看不到「终端」按钮。先确认两件事：面板是不是 HTTPS（或反代终结 TLS 且开了
`https.trust_forwarded_proto`），以及「设置 → 开发者模式」里的 Web Shell 总开关有没有被关掉。
HTTP 下按钮是故意隐藏的，直接调接口会返回 403 `insecure_transport`。

关掉网页后 agent 还在跑。这是设计行为：关窗/刷新只是 detach，agent 继续工作；再点「终端」
会接回同一个会话并回放最近输出。要真正结束，请在终端里 `/exit`、点底栏「停止」，或退出面板进程。

反代后面提示「当前环境不安全」。面板自己只讲 HTTP，所以需要打开
`https.trust_forwarded_proto: true`，并让反代发送 `X-Forwarded-Proto`；前提是面板只能经反代
访问。详见[反向代理](#反向代理)。

## 许可

HDSL-web 以 GNU GPL v3（或更新版本）发布，见 [LICENSE](LICENSE)。

本项目是 [HDSL](https://github.com/MCXCC303/HDSL) 的 Web 服务端衍生版，而 HDSL 又是
[Hello Minecraft! Launcher (HMCL)](https://github.com/HMCL-dev/HMCL) 的修改版：
领域层（`dsh/`、`setting/`、`util/`）自 HDSL 拷贝并去除 JavaFX 依赖，保留原包名、版权头与 GPL
授权。修改说明、商标与第三方组件（Jetty、Bouncy Castle、snakeyaml-engine、Gson、SLF4J、
kala-compress、Node.js、pnpm 等）的授权声明见 [NOTICE](NOTICE)。

「DeepSeek」「DeepSeek Harness」「dsh」归其各自权利人所有；HDSL-web 是独立的非官方项目，与
DeepSeek Harness 项目无隶属或背书关系。
