# 第三方品牌实例（Kimi Code / OpenCode / Claude Web）

> 与 ZCode 实验品类并列的另外三类「自带网页端的第三方工具」：面板负责**安装指定版本、
> 启动、停止、日志、以及把它们自己的网页端经 `/i/<id>/` 反代出来**（同端口、同证书、同登录门）。
> 安装来源有两种：npm registry（Kimi Code / OpenCode）与 git 仓库 tag（Claude Web，首个 git 源品牌）。
> 界面在**实例列表页内**（左侧子侧栏「第三方品牌 → 品牌实例」，内容区原地换成品牌层，
> 不跳第二层页面）：实例是主对象，版本是品牌级共享构建。面板不提供插件管理（这些工具没有
> 可用的插件生态），但**每实例的插件通道已在界面与后端预留**（见「实例模型」）；也不注入任何
> 凭据——登录、模型供应商、计费都由工具自己的网页界面完成。
>
> 品牌一共五个（另有 ZCode 与 Octop）。**Octop 不在这三类里**：它走 GitHub Release 的 portable
> 预编译包（或开发者模式里的 Linux 源码编译），并需要给它的 dashboard 打挂载点补丁，安装与策略
> 见 [octop.md](octop.md)；ZCode 见 [zcode-experimental.md](zcode-experimental.md)。

## 面板到底做了什么 / 没做什么

**做了**：安装指定版本进品牌目录（`<数据目录>/brands/<品牌>/releases/<版本>/`）。npm 品牌从
registry 拉包（pnpm store 跨实例去重）；git 源品牌（Claude Web）从 **GitHub 发行 tag 下载源码 zip**
（本网络下 `github.com:443` 的 git 传输会被拦腰切断，源码 zip 1.5 秒下完 11 MB——详见 v0.3.8 的
变更记录）后只装 server/web 两个 workspace **加根项目**（`npm ci -w server -w web
--include-workspace-root`——漏掉根项目就少了网页端运行内核 ccb，所有 OpenAI 类型供应商都会静默
回退到官方 Claude Code）再 `npm run build -w web`。从回环端口拉起各自的网页端（`kimi web` /
`opencode web` / claude-web 的 Node 服务）；把网页端改写后挂在 `/i/<id>/`（根绝对资源加挂载点前缀
+ 注入运行期 shim，与 dsh 同一套三层改写；按路径路由的客户端再补一层路由修正，见下）；
启动/停止/日志/删除。

**没做（刻意）**：
- **插件管理**：各家都没有可用生态，不做。
- **凭据注入**：早期版本一律由使用者在工具自己的网页里配。现在 Kimi / Qwen / Claude Web /
  OpenCode / Pi / Grok Build 可以在实例行绑定面板账户（见「面板账户注入」），由面板写环境变量或配置文件；
  其余品牌仍在工具自己的网页里配。每个实例的状态目录
  （Kimi Code 的 `~/.kimi-code`、OpenCode 的 `~/.config/opencode`、Claude Web 的 `~/.claude-web`、
  Pi 的 `~/.pi`）
  落在实例自己的 `home/` 里、随 `/data` 卷持久化——凭据明文在容器文件系统里，与 ZCode 品类同等待遇。
- **行为担保**：第三方工具；面板仅负责安装、启动与网页反代，其功能、安全与行为归各自官方/社区。
  上游周更，旗标随时可能漂移。
  **OpenCode 与 Claude Web 在界面上标为实验性接入、不保证可用性**：面板能做的（挂载、改写、反代）
  已经到极限。OpenCode 剩下遇到的问题基本都是它自己的——模型目录与模型 id 对不上（实测：客户端挑到
  `deepseek/deepseek-flash`，而它自己的服务器只有 `deepseek-flash`，于是 agent 起不来、会话里
  只有用户消息没有任何回复）、会话与 agent 行为、凭据与计费。这类问题面板修不了，只能换模型、
  换版本或等上游修；诊断过程见 [report-2026-10-08-opencode-web.md](report-2026-10-08-opencode-web.md)。
  Claude Web 是**社区项目**（不是 Anthropic 官方网页版）：内置社区构建的引擎，登录可用官方账号也可
  在「设置 → 供应商」接第三方中转——引擎、供应商、凭据、计费都归上游/服务商。

## 三个品牌的差异（实测记录，2026-10）

| | Kimi Code | OpenCode | Claude Web |
|---|---|---|---|
| 来源 | npm 包 `@moonshot-ai/kimi-code` | 1.x 为 npm 包 `opencode-ai`；2.6+ 为 npm 包 `@opencode/cli` | **GitHub 仓库** [ypyik0669/claude-web](https://github.com/ypyik0669/claude-web)（MIT，社区项目；不发 npm 包） |
| 版本列表 | npm registry（82 个干净 semver） | npm registry 全量过滤 snapshot/ci tag 后只留 `>=2.6.0` 与最新 30 个 `1.x`（选择器分 `2.6+` / `1.x` 两组） | **GitHub REST** `/repos/<slug>/tags`（剥 `v` 前缀；`engine-*`/`nightly` 等非发行 tag 被滤） |
| 安装 | pnpm 拉包 | pnpm 拉包 | **`codeload.github.com/<slug>/zip/refs/tags/<tag>` 下载源码 zip**（带重试）→ 解包（剥掉 `<repo>-<tag>/` 根目录）→ `npm ci -w server -w web`（**不装 desktop**，Electron 二进制不下载）→ `npm run build -w web` |
| 网页端命令 | `kimi web` | 1.x：`opencode web`；2.6+：`opencode serve`（内置 Rune Web） | `tsx server/src/index.ts`（Node 直跑 TS 源码，无内置入口） |
| 端口 | `--port 0` 可用（内核给临时端口，就绪行播报） | **`--port 0` 不生效**（静默回落默认 4096）→ 面板预分配 | 无端口参数 → **`PORT` 环境变量**预分配（源码核实 `PORT ?? 3090`） |
| 就绪行 | `Local: http://127.0.0.1:<port>/` | 1.x：`Web interface: http://127.0.0.1:<port>/`（**带 ANSI 颜色码**，匹配前先剥除）；2.6+：`server listening on http://127.0.0.1:<port>` | `listening on http://127.0.0.1:<port>` |
| 反代鉴权 | `--dangerous-bypass-auth`（官方文档写明用于 "behind your own authenticating proxy"，面板会话门就是这个代理）+ `--allowed-host <面板域名>`（防 DNS rebinding，对应 dsh 的 `--trusted-host`） | 1.x：不设密码（面板会话门就是门）；2.6+：设 `OPENCODE_SERVER_PASSWORD` 为按实例派生值，HTTP 与 WebSocket 反代统一注入 Basic `Authorization` | 无 token 配置时**信任回环**（源码 `authOk`）；WS 升级校验 Origin==Host——与面板反代「Host 透传」契约一致，实测链路通 |
| 浏览器入口 | `/i/<id>/`（客户端认子路径，与 dsh 同款改写） | `/i/<id>/` + **路由修正脚本**（见下） | `/i/<id>/` 标准 shim：前端 `base: './'` 资源全相对、单 WebSocket、无 history 路由——**零补丁** |
| 离线安装 | ❌ postinstall 要从厂商 CDN 拉原生二进制 | ✅ 平台二进制走 registry optionalDependencies | ❌ engine tgz 从 GitHub Releases 拉；npm 依赖可走镜像 registry |

### 为什么 Claude Web 是「零补丁」

上游的 web 构建用的 `base: './'`（资源全部相对路径——上游注释写明是为「手机壳跑在子文件夹」场景），
前端与服务器只通**一条 WebSocket**（`client.ts` 里 `new WebSocket(...location.host + '/ws')`，无散落的
`fetch('/api…')`），且没有任何 history 路由（刷新即首页）。所以 `/i/<id>/` 挂载时：静态资源浏览器按
相对路径自己拼对；WS 地址是绝对 `/ws`，由面板注入品牌页的标准运行期 shim 改写（与 Kimi/OpenCode 同款
机制）；WS 握手的 Origin 校验（`originOk` 要求 Origin==Host 或回环）正好与面板反代一贯以来的 Host 透传
契约吻合（这个契约本身就是 dsh 的 Origin 防护定的）。结论：**不需要上游改动，用户预备的上游 PR 用不上**。

### 为什么下载源码而不用 `git clone`

实测（2026-10-12，本机网络）：`github.com:443` 的 **git 传输会被拦腰切断**——`expected flush after ref
listing`、GnuTLS `-110`、乃至 130 秒连接超时，成功率大约三成；而同一时刻 `api.github.com` 0.6 秒
200，`codeload.github.com` 的源码 zip 1.5 秒下完 11 MB。于是这一品牌**完全不碰 git**：版本列表走
REST API（未认证 60 次/小时；版本目录有磁盘缓存、ETag 与单飞，见「版本目录：缓存、配额与刷新」），
安装走 zip 下载 + 解包，下载失败自动重试 3 次。
附带两个好处：镜像不需要 `git` 二进制；下载是普通 HTTPS，失败信息是明确的 HTTP 状态码/超时，
比 git 协议一堆含糊的中断好诊断。

版本目录的失败语义见「版本目录：缓存、配额与刷新」：缓存优先、失败保留旧列表，
一次网络抽风不会把下拉框变成空。

### 「打开文件夹…」在容器里为什么不能用

Claude Web 的项目选择器里那个 `打开文件夹…` 叫的是**服务器端的原生目录对话框**（它自己的
`terminal/service.ts` `pickDir`：Linux 用 `zenity`、macOS 用 `osascript`、Windows 用 PowerShell）。
容器里没有桌面、也没装 zenity，`execFile` 失败后它**静默返回 null**，前端 `if (p) setCwd(p)` ——
于是点下去什么都不会发生（不是面板或反代的毛病）。

面板的绕法：**实例就绪后，用它自己的协议 `workspaces.add` 把该实例的工作区目录登记成项目**
（`ws://127.0.0.1:<端口>/ws`，回环免鉴权；失败只损失一次点击）。之后打开页面，
「项目」菜单里就能直接选中 `workspace` 目录，完全不需要那个对话框。若还想用别的目录，
可以先用面板的文件能力把它放进实例工作区，或用它的终端 `cd` 过去。

### Claude Web：官方内核与 `ANTHROPIC_BASE_URL`

Claude Web 有两个内核（社区引擎 `claude-web-engine`、官方 `@anthropic-ai/claude-agent-sdk-*`），
**两个都最终连 Anthropic**：官方内核是官方 Claude Code，社区引擎是它的社区构建。而 Anthropic 的
[支持地区政策](https://www.anthropic.com/legal/supported-regions)把未列出的国家/地区（含中国大陆）
列为不受支持，并明确覆盖「人在不支持地区使用」与「主体注册在不支持地区」两种情形；从这类网络出口
访问 `api.anthropic.com` 一律 **403**，Claude Code 自己会打印
`App unavailable in region` 然后退出。

面板为此做两件事：

- **实例级的端点覆盖**：实例菜单 →「Anthropic 端点…」可以填 `ANTHROPIC_BASE_URL`（留空即恢复默认）。
  值随实例存进 `instance.json`，**网页模式与终端都用它**（同一个 workbench、同一份 CLI 配置），
  面板不校验端点是谁，也不代管凭据——走官方网关还是第三方中转、以及服务条款上的风险，都由使用者判断。
  若网关需要密钥，把 `ANTHROPIC_API_KEY` / `ANTHROPIC_AUTH_TOKEN` 放在面板进程的环境里：子进程继承
  面板的环境，无需在面板里再存一份。
- **官方内核的预检**：选官方内核时，面板先对该端点 `GET /v1/models`——不受支持地区回 **403**，
  受支持地区没带 key 回 **401**。只有 403 会被拦下并给出人话（社区引擎或配置端点二选一），
  而不是把一个起不来的 TUI 丢给用户；401、超时、DNS/TLS 失败都放行，由 CLI 自己解释。

要绕过地区限制，正路是用**受支持地区**的出口或官方支持的云厂商（Bedrock / Vertex）通道；
第三方中转不是 Anthropic 的服务，提示词与密钥都会交给对方，而且在不受支持地区使用本身就落在上面
那条政策里，账号风险自负。


## 面板账户注入（kimi / qwen / claude-web / opencode / pi）

实例行下面的「账户」下拉把面板里的一个账户交给品牌实例。**默认不绑定**：必须主动选择再
保存，避免把 key 悄悄写进一个用户没预期的实例。

| 品牌 | 方式 | 变量 |
|---|---|---|
| Kimi Code | 配置文件 + 环境变量 | `~/.kimi-code/config.toml` 的 `[providers.hdsl]` 与整套 `[models."hdsl/<id>"]`；key 走 `api_key_env = "HDSL_ACCOUNT_KEY"`，不落盘 |
| Qwen Code | 环境变量 | openai 协议 `OPENAI_API_KEY/BASE_URL/MODEL`；anthropic 协议 `ANTHROPIC_*` |
| Claude Web | 环境变量 | `ANTHROPIC_AUTH_TOKEN` / `ANTHROPIC_MODEL` / `ANTHROPIC_BASE_URL`（实例端点优先） |
| OpenCode 1.x | 环境变量 | `OPENCODE_CONFIG_CONTENT`：`provider.hdsl.{npm,options}` + 顶层 `model=hdsl/<model>` |
| OpenCode 2.6+ | 环境变量 | `OPENCODE_CONFIG_CONTENT`：`providers.hdsl.{package,settings}` + 顶层 `model=hdsl/<model>` |
| Grok Build | 配置文件 + 环境变量 | `~/.grok/config.toml`（实例的 `$GROK_HOME`）里一个 `[model."hdsl"]`，按端点协议写 `api_backend`、按账户目录补齐 `[model."hdsl-<n>"]`；key 走 `env_key = "XAI_API_KEY"`，不落盘；默认模型用 `GROK_CONFIG` 覆盖层（`{"models":{"default":"hdsl"}}`），避免与用户自己的 `[models]` 表冲突 |
| PI WEB（Pi TUI 与网页） | 配置文件 + 环境变量 | `~/.pi/agent/models.json` 的 `providers.hdsl`（`baseUrl` / `api` / `apiKey=$HDSL_ACCOUNT_KEY` / `models[]`）；`settings.json` 的 `defaultProvider` / `defaultModel`；key 只在环境里 |

- 注入只在启动时生效。运行中改绑定不会自动重启实例，状态显示「重启后生效」。
- Kimi 写配置文件时会先把原文件备份成 `config.toml.hdsl-orig`，用标记块
  (`# >>> hdsl account injection`) 包住追加内容，停止实例时还原；进程崩溃留下的
  块会在下次启动前先还原，不会叠加。密钥只放在子进程环境里（`api_key_env`）。
- 没有目录时 Kimi 回落到 `KIMI_MODEL_*` 单模型环境变量；Qwen 目前仍是单模型
  环境变量，多模型目录只对 OpenCode、Kimi 与 Pi 生效。
- 上下文长度先由内置表 `ModelContexts` 提供（kimi-k3 1M、kimi-k2 / qwen3 256K、
  deepseek / glm-4.6 等按厂商公开值，未知模型 256K）；Kimi 写 `max_context_size`，
  OpenCode 写 `limit.context`，Pi 写 `contextWindow`。输出上限（`ModelContexts.outputOf`）
  分别写 `max_output_size` / `limit.output` / `maxTokens`。接 models.dev 后以目录值为准。
- 思考档位来自 `ModelTraits`：Kimi 写 `capabilities` / `support_efforts` /
  `default_effort`，Pi 写 `reasoning` 与 `thinkingLevelMap`（未声明的档位写 `null`，
  Pi 会隐藏而不是发一个供应商不收的值）。Pi 的国内供应商另带 `compat`：
  `maxTokensField=max_tokens` 修 `max_completion_tokens` 越界，`thinkingFormat` 选
  `qwen` / `deepseek` / `zai`。
- 账户必须**显式**有 model，或者至少拉取过一次模型目录（目录的第一个 id 作为默认）；
  两者都没有时不注入，状态显示「账户未指定模型」。面板不会替用户去 `/models`
  拉列表再自动挑一个——自动补全会把「账户没配好」变成一个看起来成功、实际用了
  别的模型的启动。
- key 不写进实例 home 的配置文件，只存在于启动进程的环境变量里；账户被删时状态
  显示「账户已删除」。
- Octop / Hermes / MiMo / MiniMax 没有稳定的文件或环境变量契约，面板不显示下拉；
  ZCode 继续走自己的 `provider_config.json`（见 [zcode-experimental.md](zcode-experimental.md)）。
- OpenCode 不写实例 home：1.x 的 `provider.<id>.{npm,options}` 与 2.x 的
  `providers.<id>.{package,settings}` 都通过 `OPENCODE_CONFIG_CONTENT` 交给进程，顶层
  `model=hdsl/<model>`（2.6+ 同为这套 v2 schema）。模型 id 仍必须是供应商真实提供的名字。
- Pi 写的是 Pi 自己的 agent 目录：`models.json` 保留使用者已有的 provider，只
  upsert `providers.hdsl`；`settings.json` 只在默认模型还不是本次写入的 `hdsl/*` 时
  补默认值，使用者在 TUI 里选的、仍在目录里的模型不会被下一次连接覆盖。
  两个文件都先备份（`models.json.hdsl-orig` / `settings.json.hdsl-state`），停止时
  `models.json` 整体还原，`settings.json` 只还原仍是我们写的那两个键。Pi 的
  `/model` 每次打开都重读 `models.json`，会话中改文件即可生效。
- PI WEB 的网页端按项目复制一次全局 `models.json`（`~/.pi-web/projects/<hash>/`，
  `COPYFILE_EXCL`）。因此注入对**新注册的项目**生效；已经打开过的项目要等下一批
  做项目副本补丁，TUI 不受这条限制。
- 状态为「账户未指定模型」时，实例行的账户条会给「去填默认模型」入口；账户页的模型名是
  共享账户属性，不是每个会话的临时选择。空模型按设计不注入，避免把一条无法解析的路由
  写进品牌进程。

## Hermes Agent（品牌，实验）

[Hermes Agent](https://github.com/NousResearch/hermes-agent)（Nous Research，MIT）是这批里第一个
**不是"一个网页进程"**的品牌：它跑两个进程——`hermes gateway run`（OpenAI 兼容 API + agent 运行时）
和 `hermes dashboard`（浏览器看的 SPA），而 dashboard 要等 gateway 的 `/health` 才肯挂上去。

| | 事实 |
|---|---|
| 来源 | GitHub tag 的源码 zip（`codeload`），不用 PyPI：上游 `setup.py` 在 Nix 之外拒绝构建 wheel/sdist，editable 安装（`uv sync`）才是它认可的路 |
| Python | 版本自己的 `pm/lock.json` 钉的 **3.14.9**（带 SQLite 3.53.1），不是 `uv python install`（会拿到 3.14.0b2，SQLite 3.50 的 WAL-reset 告警会让 state.db 降级） |
| uv | 同一个 lock 钉的 **0.13.5**；面板里那个 0.7.13 解析不了 v0.22.5 的 `uv.lock`（revision 5） |
| pnpm | 版本自己的 `pm/lock.json` 钉的 pnpm（如 0.23.4 的 **12.15.0**）；面板托管 Node 的 pnpm（11.x）过不了前端的精确版本校验。安装时按需下载到 `toolchain/pnpm-<version>` 并前置到 PATH，不改共享运行时 |
| 依赖 | `uv sync --frozen --no-dev --extra all`（**不用** `--all-extras`：会拉 `[rl]` 的 torch/wandb 与 `[yc-bench]`） |
| 前端 | `node-deps.mjs --workspace ui-tui --workspace web` → `web.mjs --icons` → `tui.mjs`；面板自带的 Node 22.23.1 就够（源码 `engines.node` 写的是 `^22.22.0 || ^24.11.0 || >=26`） |
| 安装标记 | `hermes_cli/web_dist/index.html`（web 构建最后一步原子发布） |
| 体积 | 单版本 **570 MB**（venv 285 / 源码 274），`toolchain/python` 251 MB 共享，`toolchain/uv` 17 MB |
| 端口 | 两个，落 `<instance>/panel/ports.json`（首次分配，之后复用；被占则重分配一次） |
| 就绪 | 轮询 dashboard 的 `/api/status`，要求 `gateway_running=true`；**不**要求 `overall=ok`（它把 storage 与各消息平台也算进去） |
| 停止窗口 | **40 s**（其余品牌 10 s）：gateway 自己要 drain 30 s |
| 平台 | **Linux / macOS**。Windows 上不提供安装：`Brand.installableOn` 是唯一判断，`/api/brands/hermes/versions` 直接回 `supported:false` + 原因（连 GitHub 都不去请求）；`GET /api/brands/capabilities` 让品牌页签在点进去之前就标“不可用”；`POST /api/brands/hermes/instances` 与 `BrandRuntime.launch` 也会用同一句原因拒绝，避免从 Linux 拷来的 `/data` 在 Windows 上死在 `error 193`。想在 Windows 上用 Hermes，请把**面板本身**装进 WSL2——对面板来说那就是 Linux |
| 为什么 Windows 不行 | 两点都不是小改：安装要从源码建一套 Python 环境（venv 是 `.venv/Scripts/` 而不是 `bin/`），运行时靠一个 `sh` 脚本同时看住 gateway 与 dashboard 两个进程（Windows 没有 `/bin/sh`）。官方 `install.ps1` 解决的是"一台机器一份安装"，与面板"多版本共存 + 每实例一份 HOME"不是同一个问题 |

### 一个 wrapper 管两个进程

面板对每个实例仍然只持有一个进程句柄。启动时生成 `<instance>/panel/wrapper.sh`（每次重写）：

1. `hermes gateway run --replace &`，等 `/health`（90 s，用 venv 里的 python 探，不依赖 curl）；
2. `hermes dashboard --skip-build --no-open --host 127.0.0.1 --port <dash>`；
3. 两个子进程各写一个 pid 到 `<home>/panel/`，`trap` 收尾（TERM → 15 s → KILL），任意一个死掉整组跟着退。

`--replace` 不是随手加的：它和下面「终端与网页互斥」是同一件事的两半。

### 反代：它是前缀感知的，所以不能再改写它的页面

dashboard 读 `X-Forwarded-Prefix`，把 `/assets/`、`/fonts/`、`__HERMES_BASE_PATH__` 全部按挂载点生成。
所以面板做的是**相反**的事：把 `Host` 去掉（它只接受回环，别的值直接 400），补一个
`X-Forwarded-Prefix: <base>/i/<id>`，然后**不再**改写页面——`brandClient=false` 关不掉页面改写，
`pump` 为此多了一个 `prefixClient`。再改写一次会变成 `/i/<id>/i/<id>/assets/…`，并注入一段与 SPA
自己的路由打架的 shim。

WebSocket 同理：上游的 WS 路由不过 HTTP 中间件，自己再查一遍 Host 与 **Origin**，所以转发时
`Host` 与 `Origin` 都丢掉，只补 prefix。

### API 端点（T3）

gateway 是个 OpenAI 兼容服务，所以实例卡片下面有一个「API 端点」折叠条：
`GET /api/brands/hermes/instances/<id>/endpoint` 返回 `baseUrl` / `apiPort` / `key` / `running`，
按钮「添加到账户」直接 `POST /api/accounts`（`protocol: "openai-completions"`）。
key 在 `<home>/.env` 里（0600，agent 属主），面板不轮换它——换了会让已保存的账户静默失效。

### 终端与网页互斥（为什么不是「两个都能开」）

Hermes 的终端（`hermes --tui`）不是一个独立的小程序：它自己会**确保一台主机上有一个 gateway**，
没有就起一个（`gateway_bootstrap.py --start`），而且那个 gateway 是 **detached** 的——终端关掉它
还活着（`--idle-exit`，600 s 无客户端才退出）。面板的 Web 模式也坚持「gateway 是我的子进程」。
两套监督者抢同一个 `HERMES_HOME`，于是单独实现任何一半都会留下另一半的坑：

```
# 打开终端：面板按设计先停 Web（InstanceTerminal.open 的 stopWeb）——
# 这一步本身是对的，Web 的 gateway 与 dashboard 一起收掉。
gateway.run: Gateway stopped by an unexpected signal …
gateway.run: Exiting with code 1 (signal-initiated shutdown without restart request)

# 随后 TUI 起自己的 detached gateway；关掉终端它还在。
gateway.start: main.py gateway run --quiet --idle-exit

# 这时再开网页：wrapper 的 gateway 看到“已有主机 gateway”，attach 后立刻退出
✓ The host gateway already serves profile 'default' — nothing to start.
hermes: gateway exited during startup        → state: error
```

**所以两者只能开一个，且两半都由面板来切**：

- 打开终端 → 面板先 `BrandRuntime.stop(id)`（`InstanceTerminal.open` 的 `stopWeb`），Web 模式整个
  下线（dashboard 与 gateway 都走 wrapper 的收尾）；
- 打开/启动网页 → 面板先关掉该实例的终端会话（`instanceTerminal.close`），wrapper 用
  `gateway run --replace` 把主机 gateway 拿回来——包括 TUI 留下的那个 detached 副本。

代价写在明处：**切到网页，终端会话就结束了**。没丢的是会话本身——它们都在
`<home>/state.db` 里，下一次进终端或网页都还在；丢的只是那个 TUI 进程。反过来也一样：进终端时
网页会下线，浏览器的 `/i/<id>/` 会变成 502/连接失败，重新启动网页即可。

为什么不做成「两个都开」：要么让 TUI 只 attach、绝不启动/替换 gateway（上游目前没有这个开关，
`gateway ensure` 在必要时会替换），要么让面板不再持有 gateway 子进程、改成 attach 模型（那就
放弃「实例状态由面板监督」这条线，进程挂了没人知道）。两条都比互斥贵，而且会把失败模式从
「点了就知道」变成「偶尔聊到一半断线」。

### 两段身份下的属主（v0.6.44 起）

**一条通用规则**：实例的 `home/` 与 `workspace/` 由面板（root）创建，创建完必须交给 agent
（`Privileges.prepareAgentDirectory(dir, 模式)` 一句话做两件事：建目录 + 交属主；品牌侧的列表是
`BrandRuntime.handInstanceDirsToAgent`，`create` 与每次 `launch` 各调一次）。这不是 Hermes
的特殊要求，而是这一层的基本假设：面板是 root，agent 是 uid 1000，**root 造的东西 uid 1000 不该
当成自己的**。

Hermes 是第一个真的检查这一点的品牌——它的 gateway 发现会拒绝 root 拥有的 control path：

```
gateway inaccessible: unsafe_control_path
  …/instances/<id>/home is owned by uid 0, expected uid 1000 (gateway user); chown it to the gateway user
```

症状很隐蔽：dashboard 正常、页面能开，但聊天面板一直 `retrying in 30s (attempt N)`，消息堆在
`queued` 里发不出去。别的品牌（kimi / opencode / claude-web）不检查属主，看起来没事——只是因为
`/data` 是 setgid 2775、root 建的子目录继承了 `root:hdsl 2775` 还组可写。**那是挂载的巧合，不是
任何人验证过的性质**，和 v0.6.45 的 pnpm `config.yaml` 是同一个形状。

容器里自己验：

```
docker exec -u 1000 <容器> sh /tmp/verify-privilege-split.sh   # 第 5 项检查品牌实例目录属主
```

### Hermes 自己的属主表

| 路径 | 属主 / 模式 | 为什么 |
|---|---|---|
| `<home>/.env` | agent, **0600** | gateway 要读 API key；面板是 root，写完交给 uid 1000 |
| `<home>/` | agent, 0775 | hermes 要在这里建 `config.yaml`、`state.db`（SQLite 还会建 `-wal`/`-shm`） |
| `<home>/panel/` | agent, 0700 | wrapper 写的 pid 与锁 |
| `<instance>/panel/` | **root, 0755** | 面板的：wrapper.sh 与 ports.json。agent 能穿过、不能改——能改就等于能改反代指向 |
| `toolchain/**` | root, 0755 | `.venv/bin/python` 是指向这里的绝对链接；任何一级 0700 都会让 `hermes` 起不来 |

这条和 v0.6.45 修 pnpm 的 `config.yaml` 是同一个坑：**面板替 agent 写的文件，必须连属主带模式一起
交过去**（`Privileges.handToAgent`，五套公共模式在 `Privileges` 里）。

### OpenCode 版本线：只支持 2.6+ 与 1.x

- **版本选择器只分 `2.6+` 与 `1.x` 两组**：目录在后端缓存和前端展示两处裁剪，只保留全部 `>=2.6.0` 的正式版和最新 **30** 个 `1.x`（`0.x` 因排在最新 30 个之后自然落选）；前端 `opencodeVersions` 与 `web/test/opencodeVersions.test.ts` 钉住同一规则。两组都可以单独折叠/隐藏（只影响下拉展示）。
- **2.6+ 不再源码编译网页**：上游从 `2.6.0` 起把网页界面（Rune Web）直接嵌进 `@opencode/cli` 二进制，由 `opencode serve` 伺服。面板直接反代该网页（HTTP 与 WebSocket 统一注入按实例派生的 Basic 认证，`Origin` 指向 loopback），跳过面向旧 Vite bundle 的脚本补丁和路由 shim；**不需要 Bun、不需要下载 123 MB 源码包编译**。运行参数带 `--print-logs`。
- **2.0–2.5 已退役**：安装入口和启动入口都会明确拒绝（提示安装 `2.6.0` 或更新版本）。**已经装在磁盘上的 `2.0–2.5` 实例在升级面板后也无法启动**，请换到 `2.6+`（或 `1.x`）重装/新建。原来的 `2.4–2.5` 源码构建分支与 `serveSourceUi` / `BASE_TOKEN` 代理小灶已删除；`OpenCodeSource` 只保留版本线判断、`@opencode/cli` 包名映射和派生 Basic 密码。
- **Bun 运行时保留但解绑 OpenCode**：托管 Bun 的安装/卸载卡片仍在设置页，但定位改为通用的「Bun 运行时（托管工具链）」，不再是 OpenCode 源码构建专用。

## 为什么 OpenCode 1.x 需要一段「路由修正脚本」

> 本节只针对 `1.x` 的 `opencode web`（按路径路由的 Vite 单页）；`2.6+` 内置 Rune Web 直接反代到 `serve`，不做 bundle 改写也不注入路由脚本。

OpenCode 的网页客户端**按 URL 路径路由**（bundle 里直接读 `window.location.pathname` 匹配路由表，
且整个发行包没有任何 base-path 开关）。挂在 `/i/<id>/` 下时它匹配不到任何路由，界面只剩左上角的
壳（实测：不经反代、直连实例自己的端口加任意子路径，现象完全相同——是客户端本身，不是代理）。
但它仍然走**和 dsh 一样的单端口挂载**，只是这类页面会多拿到两样**必须成对出现**的东西：

- **面板改写它的 bundle**（`assets/index-*.js`，约 2.7 MB）：把路由读取地址的那一处表达式
  （Solid Router 的 `window.location.pathname.replace(/^\/+/,"/")`，实测 1.18.32 与 1.18.35 一致）
  换成先经过挂载点剥离的版本。于是**客户端读到的路径永远是它期望的原生根路径**
  （`/i/<id>/server/k/session/x` → `/server/k/session/x`），路由照常匹配；
- **`/i/<id>/__hdsl-router.js`**（同源外链，CSP 友好）：**把客户端写回地址时的挂载点加回去**——
  `history.pushState/replaceState` 的目标自动带上 `/i/<id>/`（已经在挂载点里的地址不会重复加）。
  于是地址栏停在 `/i/<id>/…`、刷新与深链都回到应用内的同一处（客户端自己的服务器对未知路径返回
  它的 index 页）、地址也可以直接分享；
- **它自己拼的资产地址也算在内**：bundle 里 `"/assets/…"` 字面量（worker、图标）、Vite preload
  助手的基址（`const <name> = function (dep) { return "/" + dep }`，懒加载 chunk 全走它）与 CSS 里的
  `url(/…)`（字体）同样被改写到挂载点下。少了这一步就是**首页能看、点进任何面板都是空白**——
  实测：Settings / Providers 的 chunk 全部 404、控制台 `Failed to load module script … text/html`。
- 请求本身仍全部走挂载点：`/i/<id>/__hdsl-shim.js` 把应用运行时拼的同源绝对 URL（`/assets`、
  `/api/…`、WebSocket、SSE）加上挂载点前缀。

**兜底**：面板处理页面请求时会先探一次客户端的 bundle（按挂载点 + 资源名缓存，只在第一次加载时多
一次回环读取）。如果那个表达式不在（上游换了打包方式或路由库），页面改引用
`/i/<id>/__hdsl-router.js?mode=root`：这一份 shim 把地址**还给面板根**（初次加载替换成 `/`，后续
write 也停在 `/`），应用照常可用，代价是地址栏回到 `/`、刷新落回面板首页——也就是老行为，而不是
只剩一个壳。探针失败（超时、非 200、bundle 过大）同样按兜底走。
只有一个入口端口：`3080`（或你部署时选的那个）——不需要给路由器开任何额外端口。

**实例给不给 `content-length` 不是前提**：已知长度只用来**提前放弃**（说出来就超过 16 MB 的，不读、
按原样转发）；**没给长度（`Transfer-Encoding: chunked`）照样补**。OpenCode 1.19.5 的资源响应就是
这种形状——实测 `content-type: text/javascript` + `Transfer-Encoding: chunked`、**没有
`content-length`**——旧规则把它整份原样转发，markdown worker 于是去面板根取文件、应用报
`Markdown highlighting worker failed`；探针同样不再要求长度，否则这类客户端的整页路由会直接退回
「地址还给面板根」。真正的上限由读取时的 16 MB 兜着：真的超了就**整份原样发出**——不打补丁，也
**不截断**（半截 JS 一行都跑不起来）。

**Kimi Code 2.7 起也需要这段脚本**（此前版本认子路径、注入反而打架）：2.7 的 web 端改为按
`location.pathname` 路由——读是 `return{pathname:kAe(window.location.pathname)}`（整个 bundle 唯一
一处 `window.location.pathname`），写是 `history.pushState(null,"","/sessions/<id>")`。不注入时，
点一下会话地址栏就变成面板根路径的 `/sessions/<id>`，`/i/<id>/` 整个不显示。面板按品牌打开
router shim，探针除了 OpenCode 的 Solid 表达式，还认这种"全文件唯一一处归一化调用"的形状：
认得出就给这处读法打 `__hdslUnmount` 补丁、走 MOUNT；多处出现或认不出则**退回旧版行为**
（不注入这段脚本，老版本 Kimi 照常按子路径工作），不猜，也不强迫老客户端走 ROOT。

## 实例模型：页面、版本与插件通道

### 品牌图标（来源与商标）

页签行上的标志取自各家**上游仓库自己发布的文件**，原样未改，只用于标识所管理的工具；
完整声明在仓库根 [NOTICE](../NOTICE) 的 TRADEMARKS 一节：

| 品牌 | 文件 | 来源与许可 |
| --- | --- | --- |
| dsh | `assets/img/brand-dsh.svg` | DeepSeek 的鲸鱼标，Simple Icons 分发的 CC0 文件（标志取自 deepseek.com）。dsh 实例的默认图标从此是鲸鱼，不再是 HMCL 的草方块（单色 → CSS mask + `currentColor`，浅深主题自适应） |
| Kimi Code | `assets/img/brand-kimi.svg` | `MoonshotAI/kimi-code` 的 `apps/vscode/resources/kimi-icon.svg`（MIT）。单色线稿，走 CSS mask + `currentColor`，浅深主题都自适应 |
| OpenCode | `assets/img/brand-opencode.svg` | `anomalyco/opencode` 的 `packages/identity/mark.svg`（MIT，仓库原址 `sst/opencode`）。自带底色与描边，直接 `<img>` |
| ZCode | `assets/img/brand-zcode.svg` | Simple Icons 分发的 Z.ai 标志（文件 CC0，标志本身来自 z.ai 官方 logo）。**故意不用 ZCode 仓库里那份**：它的 `NOTICE` 对"图标"有笼统保留条款，许可明确的那份优先 |
| Claude Web | **不上图** | 社区仓库的图标就是 Anthropic 的珊瑚色星芒标，而 Anthropic 商标条款写明"须事先书面许可、不得改动"。故只保留文字标签 + 中性图标 |
| PI WEB | **不上图** | 上游 pi-web 与本地化分支都没有为标志附明确的可再分发许可；按本仓库惯例回退中性图标，只做文字标识 |

商标与著作权是两件事：上表的文件许可（MIT / CC0）解决的是**分发**，
标志本身仍是各权利人的**商标**——声明里写明了"不表示隶属/赞助/认可"，且未改色改形。

### 实例模型

`/instances?view=brands`（实例列表页内**原地切换**出来的一层：左侧选「品牌实例」，右侧内容区
换成品牌层，URL 只换查询串、页面不跳转、不重挂载；品牌之间用内容区顶部的页签行切换）
一页管完一个品牌的全部实例：

- **实例是主对象**：实例卡吃掉剩余高度，行内有 radio（= 启动面板的「当前实例」，与 dsh 实例列表
  同一套选择）、状态徽标、`id · 版本 · 端口/打开地址`，以及启动/停止、打开、版本、信息、重命名、
  插件、日志、删除。该品牌还没有实例时，新建行的名称框**预填品牌名**（Kimi Code / OpenCode /
  Claude Web / ZCode）——多数人一个品牌就一个实例，点一下「创建」即可。
- **版本是品牌级共享构建**：`brands/<品牌>/releases/<版本>/` 装一次，同品牌所有实例都能切过去；
  实例清单里只记它 pin 的版本号。面板不假装每个实例各装一份。
- **切换版本按需安装**：行内版本下拉列的是**全量版本目录**（已装标「已装」、未装标「未装」）。
  选已装版本 → 直接 `PATCH`；实例在跑 → 先确认「停止并切换」；选未装版本 → 确认后走品牌级安装
  （`POST /api/brands/<brand>/install`，行内显示进度与失败原因），装完再 `PATCH`。后端那条
  「未安装的版本 → 400」的校验原样保留，是安全网；编排放在前端，少一个会腐坏的新接口。
- **插件通道（预留）**：`GET /api/brands/<brand>/instances/<id>/plugins` 与
  `GET /api/zcode/instances/<id>/plugins` 返回同一形状 `{supported, plugins[]}`。现在没有任何品牌
  支持插件，能力位（`Brand.supportsPlugins()`）一律 false、列表为空，界面显示「该品牌暂不支持插件」
  并说明通道已预留。前端只按这个响应渲染：将来某个品牌有了真插件，后端把 `supported` 置真、把
  `plugins` 填上，界面不用改一行。

## 版本目录：缓存、配额与刷新

品牌页的版本选择器不是每次打开都问远端。它按下面的顺序回答，任何一层有数据就
立即渲染：

| 层 | 来源 | 失败时 |
| --- | --- | --- |
| L1 | 内存 | — |
| L2 | `cache/brand-catalog.json` | 用缓存渲染，标「磁盘缓存 · 时间」 |
| L3 | 远端 | 保留 L2，并标注原因；**从不清空已有列表** |

GitHub 品牌（Claude Web / Octop / Hermes）**有人访问时按 1 小时 TTL** 刷新，带
`If-None-Match`：304 不消耗 GitHub 配额，只把 `checkedAt` 往前推。Kimi /
OpenCode / PI WEB 走 npm registry，TTL 30 分钟。同一品牌同时只有一个请求在飞
（单飞），页面加载、后台检查和手动刷新共享它。

**无人访问时**（连续 3 小时没有品牌接口请求）后台每 **3 小时**确认一次 GitHub；
只要上游一整天没发版本，这几次都是 304，缓存始终有效。后台循环在**服务就绪
10 分钟后**才启动第一次检查，启动路径本身只读磁盘缓存、不碰网络——面板的启动
横幅和健康检查永远不等 GitHub。有人一访问，后台立刻让路，回到 1 小时 TTL。

手动刷新按品牌冷却 **10 分钟**，冷却期内按钮禁用并显示倒计时；它绕过 TTL，
但不会绕过限流和退避。

**配额与退避**：每次 GitHub 响应都读 `X-RateLimit-Limit/Remaining/Reset`。
剩余 ≤ 10 时停止自动刷新（手动仍可试），额度用尽时页面显示重置时间；403/429
不重试。连续失败 3 次后自动刷新按 1h → 2h → 4h 退避，成功一次即恢复。

**GitHub 令牌**：`<data>/auth/github.json`，0600、面板属主。它只给面板的
`/tags`、`/commits`、`/rate_limit` 调用使用；品牌进程（agent）不需要也读不到。
设置 → 品牌实例里可以填写/删除，保存前用 `/rate_limit` 校验，界面只显示
「是否配置 + 登录名」。令牌把匿名 60 次/小时提高到 5000 次/小时。
**面板不读 `GITHUB_TOKEN` 环境变量**：`ProcessBuilder` 会把面板环境复制给每个
品牌子进程，那等于把令牌交给 agent；需要令牌请用这里的文件。

`GET /api/brands/<brand>/versions` 的 `catalog` 字段携带这些状态
（`source` / `fetchedAt` / `checkedAt` / `ttlMillis` / `limit` / `remaining` /
`resetAt` / `refreshCooldownUntil` / `rateLimitedUntil` / `backoffUntil` /
`failures` / `tokenConfigured` / `tokenLogin`）；`?refresh=1` 是手动刷新。

### 删除已安装版本（2026-12-01 起）

`DELETE /api/brands/<brand>/versions/<version>` 删除 `releases/<version>`，返回释放的
字节数，供界面显示「已释放 N GB」。两种状态会被拒绝（409）：

- 该版本正被某个实例的 `instance.json` 钉住——删掉后实例永远起不来；
- 该版本是 `current` 指针的目标——单独删除会让指针悬空。

第二种在界面上不需要先手动切换：面板先把 `current` 改写到剩下的最新版本再删，
只有「删完一个不剩」时才拒绝。前端在版本列表每行右侧给出可见的 `×`，并附一句
「删除后不可恢复；正在使用的版本不能删」。

## 设置 → 品牌实例（下载源与实例策略）

品牌安装慢，几乎都不是"网速"问题，是**默认从境外源下载**。这一页把这些源显式化：

### 单实例：Studio 的产品默认，Octop/OpenCode 的最后手段

`singleInstance` 现在有两类使用者，语义要分开看：

- **Studio（默认开启）**：正式版把 Studio 当一个工作台——一个部署一个实例，数据（`studio.mv.db`（旧 `studio.db` 自动迁移）、
  素材、媒体 key）都在实例目录里。再建第二个实例会被 API 以 409 `single_instance` 拒绝，
  页面把创建入口置灰并引导打开已有实例。这个开关**可以显式关闭**变成多实例模式（一个部署
  服务多个项目/租户），关闭状态会落盘，不会被默认值重新打开。
- **Octop / OpenCode（最后手段）**：只有这两个工具的 agent 卡死时，面板还需要一扇固定的门
  能进去（`Brand#supportsLastResort`），所以它们额外有 `lockedRoute`（`/i/octop/`、
  `/i/opencode/`）。其余品牌没有 `lockedRoute`；老 `policy.json` 里残留的字段在读取时被丢弃，
  不会让实例一直灰着又没有开关可关。

两类共同的约束：**已有多个实例时不会自动删除、也不会替用户选择**。页面提示选择保留哪个；
选中前每个实例都还能用，选中后其余实例只被禁用（数据保留），随时可以重新选为保留实例。

Studio 的旧版 `policy.json` 里可能有开发期的 `testMode` 字段和 `singleInstance:false`
（当时页面还没有单实例开关）——读取时按正式默认（单实例开启）处理；新页面保存后
`testMode` 字段消失，显式的关闭才会被当成多实例选择。

固定路径不是另一套反代：它只是把挂载名从 `/i/<token>/` 换成 `/i/<brand>/`，OpenCode 的
路由补丁、Cookie 路径、`Location` 改写和 WebSocket 中继都按同一个挂载串处理。保留实例同时
还能从 token 路径打开，两扇门指向同一个进程；关掉开关后固定路径立刻失效（404/502 走正常的
"实例不在"分支），token 路径不受影响。

- **读不需要开发者密码**：品牌、已装版本、当前生效的源、每个实例的状态都能看——页面不会因为
  没提权就假装没有实例。改设置、点「测速」要开发者密码（与打开终端同一个，30 分钟滑动）；
  明文 HTTP 下开发者模式本身不可用，写操作全部标灰并写明原因。
- **四类源**：`PyPI 索引`（uv 本体与 `uv sync` 的依赖）、`CPython 运行时`
  （`UV_PYTHON_INSTALL_MIRROR`，系统已有 3.12 时不会下载）、`源码归档`
  （codeload 形态 `<base>/<repo>/zip/refs/tags/<tag>`，Claude Web 与 Octop 源码编译都走它；
  git 传输在这里经常被切断，而这份 zip 通常 1–2 秒下完），以及**每个走 GitHub Releases 的品牌**
  各一行（现在只有 Octop）。npm 不在这里——它是全局的，仍在「设置 → 下载源」。
- **优先级**：面板设置 > 环境变量（`UV_DEFAULT_INDEX`/`PIP_INDEX_URL`、`UV_PYTHON_INSTALL_MIRROR`、
  `CODELOAD_BASE`（或 `HDSL_CODELOAD_BASE`）、各品牌对应的 `…_RELEASE_BASE`）> 上游默认。所以老部署里
  用环境变量配好的镜像不会因为升级失效。
- **测速是"测"不是"改"**：点「测速」会从面板这台机器把该组每个候选都请求一次，列出毫秒并给最快的
  标「推荐」；只有点「保存」才会写入设置。一次提交里有任何一个地址不合法，**整体不保存**。
- **地址校验**：只收 `http(s)`、去尾斜杠、限长 200，拒绝空白/控制符与 `"'\`\\#$;|&@`——这些值会进
  子进程的环境变量，一个换行就能注入第二条设置。

写代码时的一个坑（也写进了 `docs/build-from-scratch-prompt.md`）：`uv` 的 **JSON API 镜像大多没有**，
所以给 uv 找轮子必须读镜像自己的 simple 页（`<index>/uv/`）再解析 `href`，不能照抄
`https://pypi.org/pypi/uv/<version>/json`。实测数字（本部署）：`files.pythonhosted.org` 约 40 KB/s，
阿里云 PyPI 约 6.6 MB/s，南大 `github-release` 镜像上的 CPython 包约 6.45 MB/s，而 `github.com`
的 Release 资产域直接超时——Octop 的 portable 包（约 260 MB）因此没有可用的国内官方镜像，只能自建。
现在多了一条退路：安装卡片的 **「上传 portable」** 接受这个资产本身
（`Octop-portable-<平台>-<版本>.zip`）。面板从发布的元数据（`assets[].digest`）取该版本的
SHA-256，对不上就删除文件并给出期望/实际哈希；对上则跳过下载、直接用这份文件安装，装完
自动删除上传件。版本取自页面当前选中的版本，上传件不会跨版本复用。

### 安装进度与停止

源码编译按阶段报进度，每段有权重、并给一句 `[3/7] 构建 dashboard · 55%` 的文案：

| # | 阶段 | 权重 | 常耗时 |
|---|---|---|---|
| 1 | 下载源码（codeload） | 5% | 数秒 |
| 2 | 应用 dashboard 补丁 | 2% | 数秒 |
| 3 | `npm ci` 前端依赖 | 35% | 1–5 分钟 |
| 4 | 构建 dashboard | 15% | 1–2 分钟 |
| 5 | 准备 uv | 8% | 首次较慢 |
| 6 | `uv sync`（CPython 3.12 + 依赖） | 30% | 5–55 分钟（冷缓存+慢盘） |
| 7 | 收尾（写 marker） | 5% | 数秒 |

面板显示进度条、已用时间与**预计剩余**（只在知道总量时给，见下）。进度条下面还有一条**阶段内**
细进度，能算的都不靠猜：

- **下载**：按 `Content-Length` 报字节、速度和剩余时间
  （`下载 portable 包：112.4 MB / 260.0 MB · 6.1 MB/s · 剩约 24 秒`），每 0.5 秒一次。
- **`npm ci`**：分母是 `package-lock.json` 里 `packages` 的条目数，分子是现数 `node_modules` 里的
  包目录（`npm ci：已安装 762/1245 个包 · 剩约 1 分 20 秒`）——`npm ci` 本身几乎不打印东西。
- **`uv sync`**：解析 uv 自己的输出，分成四段（阶段标签会跟着变）：
  `下载依赖`（`uv：下载 12 个包 · 68.4 MB · 6.1 MB/s`）→ `解包写入磁盘`
  （**`uv：下载完成（37 个包 · 268.4 MB）· 解包写入 197/345 个包`**）→ `编译本地依赖`
  （`编译 2 个完成，进行中 1（evdev）`）→ `安装完成`。
  为什么会需要磁盘信号：**uv 的进度条是 TTY-only**，管道里它在解包/安装阶段一行都不打；
  这台慢盘上一次安装可以静默几十分钟，看起来和死锁一模一样。所以每 1.5 秒数一次
  `site-packages/*.dist-info`（没有 venv 时退到 uv 缓存的 `archive-v0` 条目），谁都不说话也能看出
  在推进。没有走"PTY 跑 uv"那条路：进度条在慢盘上会疯狂重绘，反而加 I/O；也没有加 `-v`，
  那会把日志淹掉。
- **任何阶段沉默超过 15 秒都会写明** `· 已 N 秒无新输出`，配合速度和已完成数量判断死活。
- **"下载结束"有独立信号**：接口的 `stageKey` 在下载结束时从 `download` 变成 `write` / `build` /
  `install`，页面据此**弹一次提示**并在安装卡片里**常驻横幅**：「✅ 下载阶段已结束 · 正在编译 ·
  慢盘或慢网上可能很久，去喝杯咖啡再回来看也行」。不用去日志里找那行「下载完成」。
- **仿 portage 的逐包日志**：解包/安装阶段每 1.5 秒数一次 `.dist-info`，新出现的包写成
  `>>> 已安装 (199 of 345) cryptography-46.0` 追加进 `install.log`；日志面板打开时每 3 秒刷新尾巴。
  Gentoo 的"话多"来自 portage 那层壳，不是源码——这里补的就是那层壳。
- 其余步骤（构建、收尾）按预计耗时插值，封顶 95%。

阶段计时器只在工具**安静 2 秒**后才用估算值覆盖那行文案；日志面板会边跑边追加最新状态行，不再
是打开时的一张快照。

「停止」走 `POST /api/tasks/<id>/cancel`：子进程由任务服务整棵杀掉，下载/解包这类不是进程的
循环则自己看 `isCancelled()`；已写入的半成品留在安装目录，由**启动时对账**清理（见 `octop.md`
的「半安装与自动修复」）。

## 新增一个品牌要动的地方（这份清单是被漏出来的）

第一次接 Hermes 时，后端全通、品牌页也能看到，但**实例建出来不显示**——因为漏了其中一条，
而那条恰好是唯一把"各品牌实例"合成一个列表的地方。按下面顺序过一遍，每条都有个具体现象验收：

| 改哪 | 漏了会怎样 |
|---|---|
| `Brand.java`：枚举项 + 能力位（`installMarker` / `isReleaseVersion` / `stopWaitSeconds` …） | 版本列表里没有这个品牌，或装完认不出 |
| `BrandInstaller.install` 分支 + `BrandRuntime.plan` | 能选版本、装不上 / 起不来 |
| 反代特判（只有"客户端自己认挂载点或路由"的品牌才需要） | `/i/<id>/` 白屏或双前缀 |
| **`web/src/store.tsx` 的 `refreshExternal()`** | **实例建出来不显示、按钮一直转，看起来像卡死**（Hermes 第一次就是这样：品牌页自己另拉列表，所以截图是好的） |
| `web/src/types.ts` 的 `BrandId`、`web/src/brandGroups.ts`（`BRAND_KEYS` / `MEDIA_ART_BRAND_KEYS` / `TUI_BRAND_KEYS`）、`web/src/brandKind.ts`、`i18n.ts` | 品牌页没有这一栏，或标题是 undefined |
| `web/src/actions.ts` 与 `LaunchPane` 的品牌联合类型、`MainPage` 的断言 | 主界面启动/停止按钮传不过去（tsc 会拦，但只在类型收窄的地方） |

## PI WEB（品牌，实验）

> 面板现在的「打开」默认进**面板原生 Pi 界面**（`/pi/<id>`，见
> [pi-native.md](pi-native.md)），不再启动 pi-web 网关。下面的 pi-web 安装、
> 双进程、反代与已知边界仍然成立，作为「旧版网页」逃生口保留。

### 一个 release 就是 Pi SDK 版本（配对白名单已取消）

自面板原生 Pi 界面落地后，`Brand.PI_WEB` 的源包就是官方 `@earendil-works/pi-coding-agent`，
版本选择器直接列**Pi SDK 版本**（如 `1.10.0`），不再受 `PI_WEB_PAIRS` 或旧 `pi-web-cn` peer
范围（停在 `1.4.0`）限制：

```
releases/<版本>/
├── node_modules/@earendil-works/pi-coding-agent   ← Pi TUI + SDK（原生界面也复用它）
├── node_modules/@chainingintention/pi-web-cn      ← 旧 pi-web 网页（Mode.FULL 附带作逃生口，锁定兼容版本）
└── release.json                                   ← 安装审计结果（含 installedSdk）
```

- `PI_WEB_PAIRS` 现在**只用于识别旧 `pi-web-cn` 版本标签**（如 `2.202611.8`）：选中这种旧标签或
  「重装/修复」旧 release 时，`Brand.pairedSdkVersion` 把它映射到应携带的 SDK 版本，顺带把老
  1.4.0 目录升级上去，而不是永久钉死在旧 SDK。
- 完整安装（`Mode.FULL`）装 SDK + `pi-web-cn`（纯 SDK 版本号配 `Brand.PI_LEGACY_WEB_LATEST`，
  pnpm 带 `--config.strict-peer-dependencies=false`，Windows 另加 `node-linker=hoisted`）；
  纯终端模式（`Mode` 终端档）只装 SDK，不装旧网页包。安装卡如实显示 `installedSdk`；低于
  Host 钉住版本时实例行可「升级 SDK」，且 `PiHostRuntime` 在磁盘上另有共享 SDK 兜底目录。
- `webAvailable=false` 表示该 release 没装旧 pi-web 网页包（只影响「旧版网页」入口，原生
  `/pi/<id>` 与 TUI 照常）；`ptyAvailable` 只与浏览器内终端能力有关。

### 旧 pi-web 网页的两个进程（仅经典网页逃生口）

> 默认「打开」走面板原生 `/pi/<id>`（见上文与 [pi-native.md](pi-native.md)），**不会**启动下面的
> wrapper/sessiond，也不经过 `/i/<id>/` 反代。下面只在显式运行旧 pi-web 网页进程时适用。

`pi-web-sessiond`（会话/工具）与 `pi-web-server`（网页/API）是两个进程。web **故意不**
启动 daemon（`SessionDaemonClient` 只连 socket/URL），所以面板生成一个
`<instance>/pi-web-wrapper.mjs`：先起 daemon，等它的 `/health`，再起 web；任一退出就收掉
另一个。就绪判定同时轮询 daemon 的 `/health` 与 web 的 `/api/pi-web/health`——上游明确
说 web 的就绪不等 daemon，只等 web 会把"会话永远加载不出来"标成 running。

端口在面板侧预分配，走回环 TCP 而不是 unix socket，避免品牌实例目录过深触发 socket
路径长度上限。**数据目录不写进环境变量**：pi-web 的默认值是 `$HOME/.pi-web`，而 HOME
就是实例 home（已交给 agent），所以目录由将要用它的那个 uid 自己创建——面板预先建一个
root 属主的目录，正是容器里 `EACCES` 那一类 uid bug。wrapper 也写在实例 home 下
（`~/.pi-web-wrapper.mjs`，0644），因为 home 已交给 agent，`node` 读得到；实例目录本身
不保证 agent 可穿越。

```
PI_WEB_SESSIOND_HOST=127.0.0.1
PI_WEB_SESSIOND_PORT=<daemon 端口>
PI_WEB_SESSIOND_URL=http://127.0.0.1:<daemon 端口>
PI_WEB_HOST=127.0.0.1
PI_WEB_PORT=<web 端口>
PI_WEB_PI_PACKAGE_DIR=<release>/node_modules/@earendil-works/pi-coding-agent
PI_WEB_SKIP_VERSION_CHECK=1
```

`PI_WEB_SKIP_VERSION_CHECK` 是刻意的：版本由面板管，`pi-web update` 会替换实例 TUI
正在执行的目录。

所有权标记由另建的 `sessiond-owner.json.lock` 目录保护（上游用 `mkdir` 建、`finally`
删，且从不按时间回收）。守护进程恰好被强杀在临界区时，这个空目录会留下，之后每次
启动都在 5 秒后以 `EEXIST` 失败。面板在启动前确认 marker 里没有活着的 owner 后会
清掉它；owner 读不出来时只清超过 10 秒的锁，避免误删正在用的互斥。

### 反代：相对客户端，零改写

pi-web 的客户端用 `base: "./"` 构建，所有请求经 `appUrl.ts` 解析一次到
`document.baseURI`，路由走查询串。因此它属于"相对客户端"类别（`Brand#relativeClient`）：
`/i/<id>/` 只做既有的剥前缀、cookie `Path` 改写、`Location` 改写与 WebSocket 转发，
**不注入 runtime shim、不改写 HTML/脚本**。这一点和 Hermes 的"前缀感知"不同：Hermes 的
服务端自己读 `X-Forwarded-Prefix`，而 pi-web 的服务端始终只认根路径。

### 形态、版本锁与降级

- **终端 + 网页**（默认）：网页由 wrapper 起；TUI 可从实例卡另开，两者共用同一个 HOME
  与 `~/.pi/agent`，读写同一批会话。与 Hermes 不同，**两者可以同时开**。
- **仅终端**：不启动 web、不分配端口、不挂载 `/i/<id>/`；实例卡隐藏"打开网页"。
  创建时可选定，之后在「运行与版本…」对话框里改回来（改回时若当前 release 是仅终端
  安装，会拒绝并说明先装完整配对）。
- **版本锁**：实例固定在自己的 release，品牌换推荐配对时不跟随；版本选择器禁用，
  `PATCH` 换版本返回 `version_locked`。
- **降级**：安装失败时版本卡原位给出决策——「只装 Pi 终端」（只装 SDK，
  `webAvailable=false`）、「换源重试」或取消；实例卡徽标与「运行与版本…」对话框展示
  `webAvailable` / `ptyAvailable` 与原因。降级实例可以被锁定，避免下一次升级又切到
  一个同样没有网页的 release。

### 账户注入（TUI 优先）

实例行绑定面板账户后，`BrandAccounts` 调 `PiAccountConfig` 写 Pi 自己的 agent 目录：

| 文件 | 写入 | 停止时 |
|---|---|---|
| `~/.pi/agent/models.json` | upsert `providers.hdsl`：`baseUrl` / `api` / `apiKey: "$HDSL_ACCOUNT_KEY"` / 整套 `models[]`，每项带 `contextWindow`、`maxTokens`、`reasoning`、`thinkingLevelMap`；国内供应商带 `compat` | 整体还原（先备份成 `models.json.hdsl-orig`） |
| `~/.pi/agent/settings.json` | `defaultProvider=hdsl`、`defaultModel=<账户模型>`，只在默认模型还不在本次写入的 `hdsl/*` 里时写 | 只还原仍是本次写入的两个键（`settings.json.hdsl-state` 记录旧值） |

- key 只在启动/终端进程的环境里（`HDSL_ACCOUNT_KEY`），不落盘。
- Pi 的 `/model` 每次打开都重读 `models.json`，所以在实例里改完账户后，**TUI 可以即时看到
  新模型**；网页端要等 daemon 重启（面板的「重启」按钮即完成）。
- 网页端按项目复制一次全局 `models.json`（`~/.pi-web/projects/<sha256(项目路径)>/`，
  `COPYFILE_EXCL`）。新注册的项目会拿到注入的目录；已经打开过的项目保留旧副本，
  项目副本补丁留到下一批。
- 与 Kimi 相同：崩溃留下的备份/标记会在下一次连接前先还原，不会叠加。

### 已知边界

- **Pi TUI 的语言**：这个分支汉化的是 PI WEB 自己（网页、`pi-web` 命令与服务端提示），
  Pi 本体的 TUI 不在这个包里。
- **node-pty**：`1.1.0` 只带 darwin/win32 预编译；Linux 上走 `node-gyp`（需要
  python3/make/g++）。失败只影响网页内置终端，不影响 Pi TUI 与网页聊天。
- **会话恢复**：`PiTui` 暂不接 resume 参数（Pi CLI 的恢复 flag 未经真机验证），终端
  每次开新会话。
- **浏览器终端（重要）**：`pi-web.terminal` 是上游**必需**插件，普通启动不能禁用
  （`pi-web plugins safe-start set none` 是恢复模式，会同时停掉其它服务端插件）。它给的
  是 daemon 同 uid 的交互式 shell，cwd 为实例 workspace；**面板的五道终端门（E-Stop /
  总开关 / HTTPS / 开发者口令 / 提权）不覆盖它**，它只有 pi-web 自己的访问密码 + 面板
  会话。因此：
  - 不要把 pi-web 的端口直接暴露，实例只能经 `/i/<id>/` 访问；首次打开必须设访问密码；
  - agent uid 能看到所有实例的数据，不应有 sudo / docker 等价权限；
  - 它与 agent 的执行能力是同一个边界：关掉网页终端也不会阻止 agent 运行命令；
  - 需要与面板终端同等门禁时，只能不部署 PI WEB，或把它隔离到独立 uid / 容器。

## 图文实例：ComfyUI 与 HDSL Studio

### Infinite Canvas（第三方，npm）

`Brand.INFINITE_CANVAS`，`Kind.WEB`，媒体 / 艺术栏的画布工作台（basketikun/infinite-canvas，MIT）。
通用 npm 流程安装（`@basketikun/infinite-canvas`），启动为
`infinite-canvas serve --data-dir <home>/data --port <分配>`——`serve` 只收 1-65535 的显式端口，
所以面板预分配；就绪行是 CLI 自己打印的 `打开地址：http://127.0.0.1:<port>`。服务端**写死
绑定 127.0.0.1** 且自身无登录（上游明确警告勿暴露），面板的 loopback + 会话门反代正好兜住。
它的 CLI 界面用 `createBrowserRouter`（按 pathname 路由）且 Vite `base: "/"`，因此和 Kimi 一样
吃「通用改写 + router shim」。它还把推送通道硬编码成 `ws://`（上游没考虑 TLS 部署），shim 在
HTTPS 面板下会把同源 `ws:`/`http:` 一律升级成 `wss:`/`https:`，否则浏览器按混合内容拦掉。
**它的服务端有防 DNS 重绑门禁**（`packages/server/src/server/http.ts`）：Host 不是 loopback 一律
403（首次实机接入时整页只剩 "Forbidden" 就是它），写请求与 WebSocket 升级还要求
`Origin === http://<host>`——所以它是唯一的 `loopbackGuarded` 品牌：反代在 HTTP 与 WS 两路
都丢 Host 让客户端按 loopback URI 推导，并把 Origin 显式换成 `http://127.0.0.1:<port>`。
它的路由是 React Router v7 且被 Vite 代码分割进了懒加载 chunk（入口 188KB 没有一行路由，
路由在 3MB 主 chunk 里）：探针会跟着入口点名的 `assets/*.js` 再探一跳，主 chunk 里
`createBrowserLocation` 的解构读法
`{pathname:s,search:o,hash:l}=a||r.location`（全 chunk 恰好一处）被补丁成解构后
立刻剥挂载——地址栏因此留在 `/i/<id>/…`，刷新不丢。**注意同 chunk 里还有一处
`a?{pathname:r.location.pathname,…}:void 0`，那是 v7.9 的 mask 分支、正常导航从不求值**：
第一版补丁就是误锚在它身上——补丁"成功"了、运行期一次没调用、页面照样 404。锚点必须
盯解构那一行，并通过运行时探针（`__hdslUnmount` 未被调用 = 锚错了）验证。

bundle 里还有**不经过 Vite 资产管线**的根绝对静态引用（`public/` 原样拷贝）：协议图标
`/icons/*.svg`、赞助商卡片 `/sponsors/*.png`——`<img src>` 不会被运行期 shim 改写，
必须按字面量改写进挂载（实测 1.0.0 共 34 处图标引用）。页面底部的素材卡预览图是上游
自带的海外演示数据（jsdelivr/twimg/linux.do），本网络下加载失败属于外部源问题，不是代理。
面板的 WebSocket 中继已关掉 Jetty 默认的 30 秒空闲回收（两端 `setIdleTimeout(ZERO)`）：
canvas 的存储事件长连接经常长时间无消息，不断的话前端会周期性闪"连接断开"。
musl（Alpine）上它依赖的 `fs-native-extensions` 没有现成轮子：面板会在安装时用静态
musl GCC（或系统 `cc`）编译一个最小 N-API 锁实现，写进 `prebuilds/linux-<arch>-musl/`，
满足它唯一的 `tryLock` 用途；需要 Node 的 `node_api.h`（托管 Node 自带，系统 Node 需要
`apk add nodejs-dev`）。
项目、素材、模型渠道密钥全部留在实例数据目录；模型账户与面板
Studio 的账户体系不互通，各管各的。

### MoeKoe Music（第三方，源码构建 + 第一方补丁）

`Brand.MOEKOE`，`Kind.WEB`，媒体 / 艺术栏的音乐台（MoeKoeMusic/MoeKoeMusic，GPL-2.0-only）：
酷狗概念版第三方客户端，面板把它当**媒体根的音乐前端**用。安装走 `installMoeKoe`：tag 源码包
→ 应用面板 jar 里的 `/moekoe/` 补丁层 → 构建。补丁层做三件事：

- **替换 `docker/app.js`**：两个端口改从环境读（`MOEKOE_PORT` / `MOEKOE_API_PORT`，都由面板
  预分配，多实例不打架）；新增 `/library/available|scan|cover`（服务端用 music-metadata 扫
  `MEDIA_ROOT` 的标签与封面，内存缓存按 mtime 失效）与 `/media/*` 静态挂载（express.static
  原生 Range，`<audio>` 拖进度条靠它）；就绪行 `MoeKoe Music ready @ …` 是补丁自己定义的。
  `MEDIA_ROOT` 由启动计划按转码模块同一套规则解析（server.yaml `transcode.media_root` /
  `HDSL_MEDIA_ROOT` / 默认 `<data>/video`）注入——**面板媒体浏览器与 MoeKoe 读写同一目录**。
- **`patch-frontend.mjs` 锚点补丁**：给本地音乐页加「NAS 媒体库」来源（`/library/scan` 的
  曲目直接进它自己的曲目列表），播放队列对带 `url` 的曲目跳过 File 解析直接播服务器地址。
  锚点失配即安装失败，不会装出半成品；上游大改时重钉 tag 再 rebase 补丁。
- **相对 API base**：前端以 `VITE_APP_API_URL=api`（**相对**，上游 docker 构建用的是 `/api`
  绝对路径）构建，加上它本来就是 hash 路由 + `base: ''` 资源，三个条件凑齐 `relativeClient`，
  代理零改写。它的「本地音乐」原版功能用的是浏览器 File System Access API，只能选**访问者
  自己电脑**的目录，够不到服务器媒体根——NAS 来源正是为补这个而生的（入口：音乐库 →
  本地音乐 → 「NAS 媒体库」按钮，仅在服务端媒体根可用时出现）。
- **API 响应的 https 升级**：酷狗接口返回的图床/资源链接是 `http://*.kugou.com`，HTTPS 面板
  下就是地址栏「不安全」标记与潜在的混合内容拦截；补丁代理把 JSON 响应里的 kugou.com 链接
  统一改写成 https（图床 TLS 实测可用），非 JSON 流原样透传。
- **不登录也能听本地音乐**：上游把「音乐库」(`/library`) 的云收藏挂在登录门禁上，但本地音乐
  页（`/LocalMusic`，含 NAS 媒体库按钮）本身没有门禁。补丁在顶栏导航里补一个「本地音乐」
  直达链接（`hdsl-moekoe-2`）——未登录默认看到的是登录页/云内容，本地与 NAS 音乐从此有独立
  入口；云收藏仍走原来的登录门。

清单手术与上游 Dockerfile 同款（删 Electron 依赖）；`docker/package.json` 里 `github:` 协议的
kugoumusicapi 依赖被改写成 codeload tarball URL（本网络 git 传输必断，与 claude-web 同因），
并补 `music-metadata` 供服务端扫描。补丁文件以 GPL-2.0 发布（随被修改的上游文件）。

### ComfyUI（第三方，源码构建）

`Brand.COMFY`，`Kind.WEB`，上游只有源码 tar.gz：面板用受管 CPython 3.12 建 venv
（uv，显式解释器路径），先装阿里云 `pytorch-wheels/cpu/` 的 torch 2.9.1+cpu 与
torchvision 0.24.1+cpu（必须配对），再用过滤过的 requirements 排除四类可选包——
完整安装 5 GB，排除后 ~3 GB。启动为 `python app/main.py --cpu --listen 127.0.0.1
--port <分配>`，反代不做任何改写（它的前端自己推基址）。
细节与实测体积表见 [image-instance.md](image-instance.md)。

### HDSL Studio（第一方，面板自带）

`Brand.STUDIO`，`Kind.WEB`。后端是 `studio/` 源码树打出的 `studio.jar`，随面板 jar
一起分发（`Source.EMBEDDED`）：安装即解出到 `releases/<version>/`，零下载。界面已
并入面板 SPA，入口是 `/studio/<id>`；`/i/<studio-id>/api/*` 仍反代给后端进程。

- **版本化安装与升级**：解出时写 `release.json`（版本 / sha256 / 安装时间），只有与
  当前面板 jar 一致的 release 算「已安装」；`POST .../instances/<id>/upgrade` 显式
  升级，保留 `home/data`，旧 release 留作回滚，运行中升级完自动重启。
- **单实例默认**：第二个实例被 409 `single_instance` 拒绝，可在设置 → 品牌实例关闭。
- **模型与账户来自面板**：启动时经 stdin 交接账户与模型清单，媒体 key 从面板的
  阿里云 Token Plan / 百炼账户播种；不再访问 models.dev，也没有独立的 React SPA。
- **没有终端**：Java 进程 + 面板页，`hasTerminal()` 为 false。
- 契约、接口与边界见 [studio.md](studio.md)。

## 已知限制

- **Claude Web 的引擎与账号**：它内置的引擎是社区构建（claude-code-best 基底），可登官方 Claude
  账号，也可在「设置 → 供应商」里接第三方中转（DeepSeek/Kimi 等 OpenAI 兼容中转都行）。无论哪条路，
  引擎行为、供应商可用性、凭据与计费都归上游/服务商；中转路线另有 Anthropic 服务条款的考量。
- **同一 origin 的 localStorage 共用**：和 dsh 实例一样，多个品牌实例挂在一个 origin 下时浏览器
  storage 按 origin 隔离、不看路径（Kimi Code 的 web UI 实证使用 `kimi-web.*` 键）。同品牌开多个
  实例会互踩界面状态。需要彻底隔离时的方案见部署文档 §8 末尾的讨论。
- **CSP**：OpenCode 的页面带 `script-src 'self'`，**内联脚本会被拒**——所以运行期 shim 不是内联的，
  而是面板在每个挂载点下自己提供的一个同源脚本（`/i/<id>/__hdsl-shim.js`），页面改写只引用它。
  这个坑是 e2e 用无头浏览器实测挖出来的（shim 在 HTML 里、fetch 却是 native、运行期请求全 404）。
- **面板重启后品牌实例显示为已停止**：进程表在内存里（与 ZCode 品类相同语义），重新点启动即可。
- **bundle 补丁锚定上游实现**：OpenCode 路由读取地址的那一处表达式就是补丁锚点（实测 1.18.32 与
  1.18.35 一致）。上游若换掉打包方式或路由库，探针会判为「不可补丁」并自动退回「地址还给面板根」
  的模式（见上），页面不会变成壳——代价只是地址栏回到 `/`、刷新回面板。资产地址那两条改写
  （`"/assets/…"` 字面量与 preload 基址）各自独立：找不到就只跳过它。
- **`/i/<id>/` 未启动时 404**：品牌实例 id 只在面板进程内登记过才解析；磁盘上有、从未启动过的
  实例走品牌区 API 启动。

## 品牌分组与纯 TUI 品牌（Qwen Code / MiMo Code / Grok Build）

左侧实例分组顺序固定为「品牌实例 → 工作台实例 → TUI 品牌实例 → 媒体 / 艺术实例」（与 `web/src/brandGroups.ts` 一致）：
- 「品牌实例」放上游自带网页的品牌：ZCode、Kimi、OpenCode、Claude Web、Octop、Hermes；
- 「工作台实例」放由面板或社区提供网页工作台的品牌：Codex、MiniMax、Pi；
- 「TUI 品牌实例」放纯终端品牌：Qwen、MiMo、Grok；
- 「媒体 / 艺术实例」放 Studio、ComfyUI、Infinite Canvas、MoeKoe Music。

Qwen / MiMo / Grok 这三家是**纯 TUI 品牌**：`Brand.kind() == TUI`，实例只有一个 PTY，没有网页进程、
没有 `/i/<id>/` 挂载（启动/停止/打开网页回 `409 tui_only`），实例卡只提供终端与版本管理动作。
**MiniMax** 的 `kind` 也保持 `TUI`（`launch` 同样回 `409 tui_only`），但分类归在 `Category.WORKBENCH`（工作台实例栏），
它的 TUI 终端形态参数与这三家一致、一并列在下表；网页工作台走独立的 `/minimax/<id>` 面板原生页（见下节），不经 `launch`、
不占 `/i/<id>/` 端口，与 TUI 终端互斥。Pi（`pi-web`）与 Codex（`codex`）是 `Kind.HYBRID` 且归 `Category.WORKBENCH`，
网页工作台与 TUI 双入口按各自能力位提供。

| | Qwen Code | MiMo Code | MiniMax Code |
|---|---|---|---|
| npm 包 | `@qwen-code/qwen-code` | `@mimo-ai/cli` | `@minimax-ai/code` |
| 入口 | `cli-entry.js` | `mimo.js`（或 `vendor/mimo`） | `cli.js` |
| resume | `--resume <id>` | `--session <id>` | `--session <id>` |
| 数据目录 | `QWEN_HOME` | `MIMOCODE_HOME` | `MINIMAX_DATA_DIR` |
| Node 要求 | `>=22` | `>=20.10` | `>=22.19 <23 \|\| >=24.2 <27` |
| 安装注意 | 纯 Node；保留 optional 平台包 | npm 包是 launcher，postinstall/首次运行从 FDS 下载二进制 | 体积大，`better-sqlite3` 需要 build script，POSIX 也走 hoisted |

运行时统一走面板解析出的 Node（TUI 品牌优先托管运行时），并把它的 `bin` 前置到子进程
`PATH`；实例 home 仍由面板创建并交给 agent，`home/` 与 `workspace/` 的隔离与网页品牌相同。
安装仍是 `pnpm add`（带 `--config.dangerously-allow-all-builds=true`），不走 npm。

启动接口对 TUI 品牌回 `409 tui_only`；Go 客户端按 `/api/brands/capabilities` 的 `kind`
隐藏启动/停止，只留终端。网页端同样按这个能力位渲染，不靠品牌 id 硬编码。

### MiniMax 网页工作台（`/minimax/:id`）

MiniMax 虽然 `kind` 仍为 `tui`（品牌区 `launch` 仍回 `409 tui_only`），但从 MiniMax 0.8.9 起官方 MIT npm 包自带
`mcode app-server` 子命令，面板因此给 MiniMax 实例卡提供「工作台」入口：

- **前端**：源码在 `web/src/minimax/`，作为面板主 SPA 的独立整页路由 `/minimax/:instanceId` 构建进
  `web/dist` → jar `/web/`。视觉参考官方桌面端设计 token（`.light`/`.dark` 语义色：浅灰 `#F5F5F5` 侧栏、白底主区、
  中性灰用户气泡、近黑 `#171717` 主按钮、暗色反转白按钮、`#0094FC` 强调蓝），自带 `MmModal`/`MmConfirm`/`PillDropdown`
  等自有控件，不引用面板 `--monet-*` 或 Rescue 外观组件。外观偏好独立存于 `localStorage` 键 `minimax.appearance.v1`
  （明暗模式、强调色、可选壁纸开关、壁纸可见度、表面不透明度、磨砂模糊半径），壁纸默认关闭。思考过程与工具调用默认收起为无框裸摘要行，手动点击才在图标中心引导线下展开。浏览器兼容与面板其它页面同一底线（Chrome 109 / FF 115，进 `/plain` 规则不变）。
- **界面与交互（对齐官方桌面端）**：侧栏为 46px 头部（品牌标记回新任务首页、搜索与收起图标）+ 30px 无框扁平行导航（新建任务/搜索/插件・模型），会话支持「项目」（按 `workspaceDir` 分组折叠、超 8 条折叠为「展开其余 N 项」、组头 `+` 在该目录建新任务）与「最近任务」平铺两种视图切换（存 `mm.sidebarViewMode`）；会话行为 30px 单行标题，平时右侧显示浅灰时间，桌面悬停（触屏常显）换成置顶/更多操作图标。桌面可收起成 52px 图标窄轨（logo 悬停变展开图标、`Ctrl/⌘+B` 切换、状态存 `mm.sidebarCollapsed`）。`Ctrl/⌘+K` 打开 Spotlight 风搜索浮层（键盘上下选择、Enter 打开、Esc 关闭）。底部为 28px 头像 + 双行账号信息，点击弹出账户菜单（登录/退出、供应商、外观、深浅色切换、返回面板实例列表）。时间线用户气泡为官方 `bg_grouped_tertiary` 色（浅 `#F5F5F5` / 暗 `#262626`）`16px` 圆角 `8px 12px` 内边距，复制/回退/时间戳为悬停显现的小图标（触屏常显），连续助手活动步紧凑成组、仅正文消息显示底部操作栏。首页为居中 24px 细字重标题（400）+ 官方标语 + 胶囊建议，工作目录收成输入框上方的轻量路径行。输入框为官方 `20px` 圆角 + 弥散软阴影卡片：左侧圆形 `+` 菜单（图片附件、压缩上下文）与权限 ghost 下拉，右侧模型/思考强度 ghost 下拉（菜单右对齐）、可点击压缩的上下文环、圆形上箭头发送钮与圆形方块停止钮，支持直接拖入图片。草稿按会话隔离持久化在 `localStorage` `mm.drafts.<instanceId>`（新建任务首页为独立键），发送成功才清空、失败或缺工作目录时保留原文。置顶状态以上游 `GET /preferences/pinned-items-order` 的 `items[]` 为准（`/agent/:name/session` 的 session 对象不返回 `pinned` 字段），置顶/取消置顶写 `/pin/session` 并同步乐观更新与回滚。结构容器本身不设 `backdrop-filter`（避免固定定位遮罩被限制在容器盒内），壁纸磨砂放在 `::before` 伪元素上且侧栏不设独立 `z-index`，保证浮层全屏遮罩与点击命中正确。
- **实例卡打开与右抽屉契约**：MiniMax 是 `--stdio` app-server，**没有 loopback HTTP 端口，绝不能通过 `/i/<id>/` 外部反代挂载打开**（`InstanceProxyServlet` 对 MiniMax 只会回 `502 {"error":"instance not running"}`）。实例打开统一走 `brandOpenTargetUrl`（原生页优先 `nativeUrl`=`/minimax/<id>`，minimax 兜底也是 `/minimax/<id>`），`store.tsx` 组装 `s.external` 时必须带上 `url` 与 `nativeUrl`（曾因通用 TUI 循环漏传导致实例卡 `doOpen` 落到 `/i/`）。右侧抽屉 `MinimaxRightDrawer` 在 `open === false` 时直接返回 `null`（同时停止队列轮询），CSS `.mm-right-drawer` 默认 `display:none`、`.open` 才 `display:flex`。
- **后端桥**：`MiniMaxAppServerManager`（`/api/minimax/*` → `MiniMaxWebApiServlet`）按实例用
  `Privileges.agentProcessBuilder` 启动 `node cli.js app-server --stdio --data-dir <home>/.minimax ...`。
  外层是换行 JSON-RPC，业务走 `desktopService/transport` 帧隧道（`streamWindow` 流控逐块回 `stream-credit`）。
  用 `--stdio` 的好处是没有监听端口、父进程退出/关 stdin 时子进程自动以退出码 0 退出，显式停止再经
  `ProcessTree.terminate` 清整棵树。`/api/minimax` 对机器 token 走 `AgentScopes.forbidden` 硬封闭，仅浏览器会话可用，
  并按 Rescue/Pi 同标准接入开发者提权 `PROXY` 档位与紧急停机冻结。
- **互斥与联动**：与 PTY TUI 共用 `<home>/.minimax`，两者不并发运行。启动工作台会关闭该实例 PTY；
  在面板打开 PTY、删除实例、切换实例版本或点击实例停止时都会停掉网页 `app-server`；终端弹窗关闭后工作台会自动恢复拉起。
  进程空闲 30 分钟且无活动流时由回收器自动停止。紧急停机时装配期钩子会调用 `stopAllRunning` 回收全部运行中的
  `app-server`，停机期间工作台的写操作与 HTTP 隧道冻结，唯独 `POST /api/minimax/{id}/stop` 仍放行（只停不启，
  `MiniMaxWebApiServlet` 与前置 `DeveloperGuardFilter` 口径一致）。
- **OAuth 登录持久化**：登录状态按官方 `account/read` 的 `state === "authenticated"` 严格判定（`reauthentication_required`
  等状态给出对应提示与重新授权入口，不算已登录）。上游 `auth.json` 的凭据键含「`--data-dir` 绝对路径」的 SHA-256 哈希，
  容器重建/目录迁移后路径变化会导致旧凭据失配；`MiniMaxAuthPersistence` 在启动前固定 `--data-dir` 为规范化绝对路径
  `<home>/.minimax`（权限 0700），若记录唯一且不含当前键则把原凭据键原子迁移到当前键（不改 token 值，保留 0600 与原 uid/gid），
  并把 `auth/` 树属主交接给运行实例的 agent 用户，使重启/目录迁移以及同路径下的 TUI 与工作台切换都不丢登录。
- **面板账号桥**：`GET /api/minimax/{id}/panel-accounts` 与 `POST .../link-panel-account`（body `{accountKey?, modelId?}`，
  `accountKey` 省略即同步全部）把面板账户存储（与聊天页同源）中的 API 账号同步为 MiniMax 的自定义模型供应商
  （`/minimax-desktop/api/v1/model-providers/user/create|update`，按协议映射 `anthropic-messages`/`openai-completions` 等）。
  明文 API Key 只在后端 Java 侧读取并通过内网帧隧道提交给本实例运行时，两个接口对外响应只含 `maskedKey` 脱敏结果；
  面板账号键到 MiniMax `provider_id` 的映射持久化在实例根目录 `minimax-panel-providers.json`，重复接入走 update 不会重复建供应商。  工作台输入框右侧的「面板账号」入口（`MinimaxPanelAccounts`）**直接复用面板那套模型选择器** `pages/chat/ModelPicker`（聊天/Studio/Rescue 共用的「来源 → 家族 → 模型」树，靠给 `ModelPicker` 新增的可选参数 `popupClassName`、`emptyLabel` 挂载 `.mm-panel-tree-popup` 覆盖类与默认触发文案，聊天等默认调用行为不变）：`MinimaxPanelAccounts` 只做薄封装，数据由 `panelModelGroups.ts` 把 MiniMax 可用面板账户（`panelAccounts`）与面板聊天账户接口 `/api/chat/accounts` 的 `modelList`（带后端算好的能力徽章 `capabilities`）按账户 key 合并成 `ModelGroup[]`（拿不到能力数据时退回 `PanelAccountOption.models`）。弹层 portal 到 `document.body`（不在 `.mm-root` 内），因此 `.mm-panel-tree-popup` 自带 `box-sizing` 与按钮去边框重置，并把底色固定为白色 `#fff` + MiniMax 文本/悬停/`#0094fc` 强调色（不使用 `color-mix`）；触发器在 `.mm-panel-model-picker` 下贴合 Composer 胶囊高度。点选某个来源（`account.name` 即 `DshAccount.key()`）下的模型直接调 `onUseModel`（`handleUsePanelModel`）走自动幂等 `linkPanelAccount(key, modelId)` + `models/select` 切换；底部「添加模型服务」新标签打开 `withBase("/accounts")` 面板账户管理页，「管理模型服务」打开设置里的模型供应商页。
  左下角 `AccountMenu` 弹层必须有显式定位（普通侧栏 `.mm-side-foot` 内 `bottom: calc(100% + 6px); left: 8px; right: 8px`，窄轨 `.mm-rail` 设 `position: relative` 后向右弹出 `left: calc(100% + 6px); width: 236px`）；曾因浅色壳改造只留公共 `.mm-account-menu` 背景规则而丢失定位，导致菜单退化为静态位置并挤压底部头像栏。
  前端模型选择器为官方下拉样式（运行时模型按供应商分组、超量按系列细分、支持搜索与思考强度入口），内嵌「面板账号」区一键接入并选用。
- **任意文件上传（非图片暂存 + 上游资产注册）**：非图片文件在选中/拖入/粘贴时先调面板本地接口 `POST /api/minimax/{id}/stage-attachment`（body `{fileName, mimeType, dataBase64}`），
  `MiniMaxAttachmentStaging` 校验文件名（只取 basename、消毒特殊字符与长度 ≤120）与大小（非图片单个 ≤16MB，图片 ≤8MB，空文件拒绝），写入实例私有目录
  `<home>/.minimax/staged-attachments/attachment-*/file-<safeName>`（0700 目录、0600 文件，属主交接到 agent uid，不使用调用方给定路径，并顺手清理超 24h 的暂存目录）。
  上传中附件卡显示 spinner 且禁止发送（图片与非图片一样先调 `stage-attachment` 落盘暂存，图片仅在本地用 `dataUrl` 预览缩略图）；发送时**图片与非图片统一走 `local.file_path` + 对应 `attachment_type`**（图片 `image`、非图片 `file`，上游 `registerMessageAttachments` 按 `type === "image"` 给磁盘文件注册 `v2/assets`），不再把 base64 `data_url` 内联进 `/message` JSON——否则两张 400KB 图片就会让请求体超过 1MiB 撞 `ApiGuardFilter` 的 413 `payload too large`。同时 `ApiGuardFilter.streamed()` 按路径正则放行 `/api/minimax/{id}/stage-attachment`（子路径挂载也匹配），其大小由 `MiniMaxWebApiServlet` 32MB 读流上限与 `MiniMaxAttachmentStaging` 16MB 解码上限各自兜底；MiniMax 桥接仍对 1MiB JSON 上限内的 `/message` 等接口受保护。`MessageItem.attachments` 归一化用户消息附件并在气泡上方渲染附件卡。
  该接口位于 `/api/minimax/*` 下，自动继承机器票封闭、开发者提权 `PROXY` 与紧急停机冻结（`stage-attachment` 不在 stop 例外内）。
- **会话回合聚合与模型选择器易用性**：`turnModel.ts` 把连续非 user 消息合并为逻辑回合（`共执行 X 分 Y 秒` + `0.5px` 分割线的折叠头，点击一键展开/收起全部活动明细），
  回合内思考与工具段聚合成一行 `思考 X 次, 查看 Y 个文件, 执行 Z 条命令`（默认收起），展开工具显示灰圆角卡的「输入/输出」纯文本（提取命令字符串与 result content/stdout 文本，不再裸摆 JSON 大括号）；
  用户气泡下显示 `HH:mm` 时间戳与回退/复制小图标，助手正文底部为图标+时间戳，交付物渲染文件图标卡片。首页 Hero 使用 `DefaultAvatars.tsx` 自绘原创默认头像（首页小机器人圆角方块、底部蜜桃猫脸圆头像，
  不复制官方吉祥物/头像位图）+ 官方时段标语池（28px/600 字重），Composer 顶部用纯 CSS 渐变画出蓝白光晕，工作目录条与场景胶囊横排移到卡片下方，右下对齐免责声明。
  模型下拉拆为「已接入模型」与「导入面板账号」两个页签（不再把未接入模型混在可用列表里），搜索框打开自动聚焦、定位当前选中项、支持 ↑↓/Enter/Esc 键盘导航、
  大分组默认最多显示 8 个并提供「展开全部」、列表固定高度避免搜索时跳动；触发器合并显示 `模型名 档位 ⌄`，思考强度档位做成下拉内底部胶囊栏。上下文占用指示器只保留圆圈图标（不带 % 数字），点击只打开 `ContextMeter` 详情卡，绝不直接压缩或归档。
- **二级设置页（官方双栏 SettingsModal 骨架）**：工作台设置不再用「顶部 tab + 单个滚动弹窗」，改为全窗口双栏（左侧 248px 侧栏含「返回应用」、设置搜索框与按「偏好 / 管理」分组的图标导航，右侧独立滚动的 720px `Section + Row` 分组圆角卡），Esc 或返回按钮关闭。外观页的强调色按钮是「圆点 + 名称」横排胶囊（`.mm-accent-swatch-btn` 不再写死 28×28），壁纸开关与滑杆统一在分组卡行内。模型供应商页的 MiniMax 账号状态按 `isAccountLoggedIn` 实时显示（`minimax-managed` 已登录标「已登录 · 可用」，未登录给「去登录」按钮跳转官方 OAuth 弹窗；API Key 类型单独标 `API Key`），不再硬编码「未登录时不可用」。右侧抽屉「变更与文件」解析 `ListSessionFilesResp.nodes`（DriveNode 名称 + `file_ext`）与 `GetSessionDiffResp.diffs`（`file`、`additions`、`deletions`、`diff`），不再把原始 `{"nodes":...}` JSON 或「变更 1…N」兜底铺到界面。
- **提示词不丢与失败可见契约（对齐官方 TUI / WebUI 提交语义）**：
  - 输入框文本与排队/插话都遵守「成功才清空、失败保留原文」（`onQueue`/`onSteer` 返回 `Promise<boolean>`，仅 true 时 `clearInput`）；新建会话首轮若建流失败，原文同时回填到该新会话草稿键。建流前失败会撤掉未落库的乐观气泡并在输入框上方显示**持久可关闭的错误横幅**（不只靠一闪而过的 toast）。
  - 提交准入：已知会话有活动回合（`runningIds` 或本地在途流）直接 POST `/queue`，不再拿 `/message` 撞 409；`/message` 建流前收到 `local_session_busy`（非「another MCode process」跨进程占用）、`local_session_has_queued_messages`、`local_session_compacting` 等也自动降级入队，入队请求带 `client_request_id` 幂等去重。排队项不插乐观时间线气泡，统一由输入框上方的队列状态条和右侧「队列与任务」面板（支持 `paused` 横幅、删除单条排队消息、4s 轮询同步）展示。
  - **队列暂停三选（`local_session_queue_paused`）**：手动停止或回合失败（`user-stop` / `turn-final-failure`）会让上游 SQLite 队列暂停，此后 `SendMessage` 返回 409。对齐官方 TUI `run-coordinator.ts`：只在**尚未收到任何流帧（未受理）**时弹三选弹窗（取消保留草稿 / 保留队列并发送 / 清空队列并发送），后两者带 `client_intent: "paused-queue-keep" | "paused-queue-clear"`（同时附 camelCase `clientIntent`）重发同一请求；绝不盲目自动重试。
  - **SSE 终态与提前 EOF**：`session_status` `type:"error"` 的 `message`/`detail` 必须提取并触发持久错误横幅与 toast（`errorSource === "user-stop"` 视为正常停止不报错）；`queue_fallback` 帧识别为转队列而非空完成。Java 桥 `MiniMaxWebApiServlet` 在底层流异常时也只会干净结束 HTTP 200，因此前端收不到 `[DONE]` 或终态帧而 EOF 时不当作完成：保持 running 并显示「连接中断恢复中」，在 1.5s / 4s / 10s 读会话列表 `status.status_type === 1` 对账，确认服务端 idle 后才 `markRunning(false)` 并权威刷新，避免中途快照把流式草稿当脏草稿抹掉。
  - **三类静默失败行必须可见**：上游 `preparation_error` 行 `msg_content` 为空、原因在 `preparation_error.message`，`compaction_failed` 原因在 `error` 字段，`kind === "undelivered"` 用户行表示未送达模型。`normalizeMessage` 分别提取为 `MessageItem.errorText` 与 `undeliveredReason`，时间线渲染为红色原因 notice 与「未送达模型 + 放回输入框重发」提示，不再隐形或只显示一句无原因的「上下文压缩未完成」。
- **权限与问卷**：权限待办读 V2 原生 `/mavis/api/permission/requests`、回复走 `/mavis/api/permission/batch-reply`
  （`decision: allowOnce/allowAlways/deny`）；注意 `default` 模式下 `ls`/`touch` 等静态策略会快速放行或改写 mavis-trash，
  只有真正命中策略 `ask` 的命令（如 `node -e`、工作区外读取）才会弹审批卡，这是上游设计。问卷不依赖 0.8.9 未挂好的
  `/questionnaire/pending` REST 路由，改由全局 SSE 事件流 `/minimax-desktop/api/v1/events` 的 `questionnaire.ask` 驱动，
  提交时 `schema_version` 必须为 2。
- **上下文占用与压缩**：上下文占用数据取自 `context_usage`（流式 `agent_message_chunk` 顶层以及消息顶层或 `raw_json` 内的
  `context_window_tokens` / `used_tokens` / `total_count_source` / `components`，与官方 `getContextSnapshot` 从最近消息倒序取值同口径）。
  输入框右下角圆环**只打开上下文详情浮层**（显示已用/剩余/总量、系统提示/记忆/工具/技能/消息等构成占比与来源徽标，绝不直接触发压缩）。
  手动压缩（详情浮层内「压缩上下文 → 确认压缩」二次确认，或显式输入 `/compact`）调用的是官方 `/compact` 对应的同步接口
  `POST /minimax-desktop/api/v1/agent/{name}/session/{id}/request-compaction`（body `{reason:"ui_request"}`）；前端按会话做防重入锁，
  对 `NOTHING_TO_COMPACT`（无可压缩内容）、`local_session_compacting`（正在压缩）、`local_session_busy`（会话忙）与超时分别给出中文提示，
  后端桥对该路径的响应头超时放宽到 10 分钟。**切勿用 `POST /session/:id/compress` 做压缩**：实测该端点在上游是
  `setArchived`（传 `{}` 会把会话归档并移除置顶，返回 `{"success":true}`），与上下文压缩无关。

### 极限环境的两个边界（2026-11-27）

- **MiniMax 预编译需要 GLIBCXX_3.4.29**：面板的运行时闭包是 Debian 11 / gcc10（上限 3.4.28），
  直接把它注入 `LD_LIBRARY_PATH` 会让宿主更新的 libstdc++ 被旧库覆盖。现在
  `BootstrapEnvironment` 把宿主库目录排在闭包 `lib` 之前：宿主有更新的 libstdc++ / libgcc_s
  就用宿主，缺失的才回落到闭包；宿主也没有时，MiniMax 回退到源码编译。
- **源码回退的 Zig 链接参数**：node-gyp 在 Linux 会传 GNU ld 的
  `-Wl,--exclude-libs,ALL`，Zig 的 lld 不认。Zig 的 `cc/c++/ld` 包装脚本会过滤掉这个只影响
  符号可见性的参数，链接继续；这是让 MiniMax 的源码回退不被卡在第一个目标文件上的补丁。

## Codex（品牌，实验）

Codex（OpenAI，Apache-2.0）是第二个**混合品牌**（`Brand.kind() == HYBRID`，与 PI WEB 同形态）：
同一个 `@openai/codex` npm 安装（平台 optionalDependencies 分发 musl 静态原生二进制），
实例可以是「网页工作台」或「仅终端」，创建时选择，之后随时在实例的「运行与版本」里切换。

- **TUI**：PTY 里直接跑原生 `codex` 二进制（不经过 Node；`CodexTui` 从
  `.pnpm/@openai+codex-<os>-<arch>@…/vendor/<triple>/bin/` 或 hoisted 布局解析，找不到平台
  二进制才退回 `node bin/codex.js`）。`CODEX_HOME` 钉在 `<home>/.codex`——Codex 拒绝 `/tmp`
  下的 home（无法给 helper 二进制建 PATH 别名），所以实例 home 必须在实例卷内，这对面板本就成立。
- **Web 工作台**：上游不收编网页，面板内置的是 `hipldz/codex-webui-lite`（MIT）的本地补丁版
  （源码在 `brands/codex-webui/`，补丁清单在它的 `UPSTREAM.md`）：构建产物是单个 esbuild 后端
  bundle + Vite `dist/`（`build.gradle.kts` 的 `buildCodexWebHost` 打进 jar `/codex-web/host/`），
  启动时由 `CodexWebRuntime` 物化到 `<home>/.hdsl-codex/web-host/`（防软链、原子 `.revision`，
  与 Pi host 同一安全契约），再按实例起一个纯 `node:http` 进程，由它拉起
  `codex app-server --stdio`（JSON-RPC）。后端只用 `node:*` 内置模块，零运行时 npm 依赖。
- **反代：相对客户端，零改写**（`relativeClient`）：SPA 以 `base: "./"` 构建、查询串路由、
  按 `location.pathname` 推导 API 前缀，挂 `/i/<id>/` 下不需要任何页面/脚本补丁。唯一的绝对
  前缀是 bootstrap 里的 `meta.basePath`（文件下载/预览等少数请求用它拼）——代理会把 `/i/<id>`
  剥掉再转发，所以启动时通过 `CODEX_WEB_PUBLIC_BASE_PATH`（面板补丁 3）把浏览器侧真实挂载
  （面板 basePath + `/i/<id>`）告诉它，否则这几条请求会逃逸到面板根。SSE、审批、文件上传都是
  普通流式 HTTP，走 `InstanceProxyServlet` 标准通道；它的 `Origin`/`Host` 检查与面板公网 Host
  透传天然吻合（浏览器 Origin 与 Host 同为面板源）。
- **容器没有 bwrap 这件事**：Codex 的 `workspace-write` 沙箱依赖 bubblewrap，而容器 seccomp
  禁止非特权 user namespace，该档会让每条命令以 bwrap 错误失败。实例首次创建时面板写入
  `<home>/.codex/config.toml`（`sandbox_mode = "danger-full-access"` + `approval_policy =
  "on-request"`）与 `web-ui/settings.json`（`permission: "config"` 跟随 config.toml，而不是
  WebUI 默认的 `ask`）——普通命令不进沙箱直接跑，需要提权的命令仍弹审批卡。**已存在的配置
  永不覆盖**（`CodexSource.ensureHome` 只补缺）。
- **登录（不开 TUI 也行）**：实例菜单「Codex 登录」提供设备码（ChatGPT 账号，新标签打开官方
  授权页）与 API key 两种入口，后端是 `GET/POST/DELETE /api/brands/codex/instances/<id>/login`
  （`CodexLoginManager` 管理 `codex login --device-auth` / `--with-api-key` 子进程，设备码流程
  15 分钟 TTL，API key 只经 stdin 传递、不落地不回显）。凭据写在实例 `CODEX_HOME/auth.json`，
  重启/重建容器不丢，同实例 TUI 与工作台共享；删实例会回收未完成的登录进程。TUI 里当然也有
  Codex 自己的登录菜单，两条路等价。
- **停止与回收**：走 `BrandRuntime` 标准通道（`Process.destroy()` → host 的 SIGTERM 处理先停
  app-server 再退出，实测工具调用的子进程（如前/后台 `sleep`）一并回收，无孤儿）。
- **Rust 源码自举是可选的最后手段**：默认走 npm 预编译二进制；`codex-rs` 工作区需要
  `rustup + 1.99.1`（`rust-toolchain.toml` 钉死），面板构建工具链暂不内置 Rust——这是刻意的，
  原生二进制覆盖 Linux/macOS/Windows 三平台已够。

## 相关代码

- 后端：`src/main/java/org/jackhuang/hmcl/web/brand/`（`Brand` 描述符 + 插件能力位、`BrandCatalog`
  版本目录、`BrandInstaller` 安装器、`BrandInstanceManager`、`BrandRuntime` 进程运行时、
  `BrandApiServlet` 挂在 `/api/brands/*`）；反代目标解析在 `InstanceProxyTargets`（dsh → 品牌 →
  zcode 顺序）。
- 反代泛化：`InstanceProxyServlet` 的页面改写从「dsh 精确形状」扩展为「任意根绝对 SPA」，回归
  夹具是 `src/test/resources/brand-pages/` 下的真实首页 HTML。
- 前端：`web/src/components/BrandsView.tsx`（品牌层：页签行 + 版本卡 + 实例卡，嵌在实例列表页里）、
  `web/src/brandGroups.ts`（品牌分组：品牌实例 / TUI / 媒体·艺术）、`web/src/components/ZcodeSection.tsx`
  （zcode 分支的两卡内容）、`LaunchPane.tsx`（跨品牌实例切换器）。入口在实例列表页子侧栏
  （`InstancesPage.tsx`：两层原地切换）。
