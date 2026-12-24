# 品牌实例启动、反代与终端

这张图覆盖 `BrandApiServlet` 的显式启动（launch）路径，以及启动成功后的 `/i/{id}/` 反代和
`/ws/terminal/{ticket}` 终端。旧 pi-web 网页的双进程、Hermes 的 gateway、Octop 的慢启动都在
`BrandRuntime` 里分支处理。**注意默认的 Pi 原生界面（`/pi/<id>`）与 Studio 页（`/studio/<id>`）
打开时不走这张图**：默认 `agegr` 界面首次访问 `/api/pi-native/<id>/agegr/*` 时由 `PiNativeManager.ensureAgegr`
  懒启动 loopback HTTP Host 并由面板同源反代（不经 `/i/` 反代）；`legacy` 界面走 `pi --mode rpc`
  加 `/api/pi-native/<id>/command` + SSE（详见 [../../pi-native.md](../../pi-native.md)）。

```mermaid
sequenceDiagram
  autonumber
  participant B as 浏览器
  participant A as AuthFilter + AgentScopes
  participant V as BrandApiServlet
  participant R as BrandRuntime
  participant W as wrapper / 进程
  participant P as 健康探测
  participant X as InstanceProxyServlet
  participant T as TerminalManager
  participant E as EventBus / WS

  B->>A: POST /api/brands/{brand}/instances/{id}/launch
  A->>A: 会话 / Agent 票据 + scope + 自杀闸
  A->>V: 放行
  V->>V: 检查 terminal-only / 安装包 / web 模式
  V->>R: launch(brand, manager, instance, host, packageDir)
  R->>R: handInstanceDirsToAgent / 解析 Node / 生成 plan
  R->>W: ProcessBuilder.start()
  loop 就绪探测，最长 60–180 秒
    alt 旧 pi-web 网页（显式 launch，非原生 /pi）
      R->>P: GET /health（sessiond）+ /api/pi-web/health（web）
    else Kimi / OpenCode / Claude Web
      R->>P: 读 stdout 的本地端口行
    else Octop
      R->>P: GET /api/health
    else Hermes
      R->>P: GET /api/status
    else Studio
      R->>P: GET /api/health（回环 + 启动令牌）
    else ComfyUI
      R->>P: 读 stdout 的 GUI 地址行
    else Infinite Canvas / MoeKoe
      R->>P: 读 stdout 的就绪行
    end
    P-->>R: 200 / 端口 / 超时
  end

  alt 就绪
    R->>R: PORTS.put + instance.lastPort
    R-->>V: RUNNING
    V-->>B: 200 {state: RUNNING, port}
  else 进程退出或超时
    R->>W: ProcessTree.terminate（整棵进程树）
    R->>R: reclaimPiWebState（旧 pi-web sessiond 残留清理）
    R-->>V: ERROR + 日志尾部
    V-->>B: 错误状态
  end

  B->>X: GET /i/{id}/
  X->>X: InstanceProxyTargets.resolve(id)
  alt dsh / 品牌 / ZCode 正在运行
    X->>W: HTTP / WebSocket 反代到 loopback
    W-->>X: 响应
    X-->>B: 页面 / WS 帧
  else 实例不存在或未运行
    X-->>B: 404 / 502
  end

  B->>T: POST /api/brands/{brand}/instances/{id}/terminal
  T-->>B: 一次性 ticket
  B->>T: WS /ws/terminal/{ticket}
  T->>W: PTY attach
  W-->>T: 终端字节流
  T-->>B: 终端字节流
```

## 关键点

- **Studio / ComfyUI / Infinite Canvas / MoeKoe 的就绪**：Studio 是 `java -jar studio.jar`，走
  `GET /api/health`（回环 + 启动令牌），界面已是面板页 `/studio/<id>`；ComfyUI 打印
  `To see the GUI go to …`、Infinite Canvas 打印 `打开地址：…`、MoeKoe 打印补丁自定义的就绪行，
  面板都按 stdout 确定端口，不猜。Grok 是纯 TUI 品牌，没有这一步（走 PTY）。
- **Pi 原生界面的启动与守卫（不走本图）**：`/pi/<id>` 按品牌级开关选择默认 agegr（`PiAgegrProcess` 跑
  jar 内嵌的 `pi-agegr-host.mjs`，监听 127.0.0.1 随机端口，经 `/api/pi-native/<id>/agegr/*` 反代）或经典
  legacy（`pi --mode rpc`，走 `/api/pi-native/<id>/command` + SSE `/events`）；首次请求时懒启动，30 分钟空闲回收。页面、`/api/pi-native/*` 与 `/ws/pi-native/*` 在开发者守卫 `proxy` 及以上
  都要开发者提权；WS 握手不经过 servlet Filter，由 `WsUpgradeAuthGate` 检查 Cookie、E-Stop 与守卫。
- **旧 pi-web 网页才是双进程（仅旧网页分支）**：wrapper 先起 `sessiond`，等 `/health` 再起 web；面板的健康探测必须走 **HTTP/1.1**，否则 Fastify 会对 JDK 默认的 `Upgrade: h2c` 回 400，实例会被误判为没起来。
- **失败清理**：就绪失败不会只杀 wrapper，而是 `ProcessTree.terminate` 收掉整棵树；旧 pi-web 还会在下次启动前清理 `sessiond-owner.json` 指向的旧 daemon，避免 `SessiondStateOwnershipConflictError`。
- **Pi 原生进程不交给 BrandRuntime**：原生 Pi 的 Host/RPC 子进程由 `PiNativeManager` 自己管理（关闭只 detach 查看者；显式 stop / restart / E-Stop 由 `PiNativeManager.stop`/`stopAll` 收掉），所以紧急停机也必须覆盖这一层——见 `security.md §2.5`。
- **反代目标**：`/i/{id}/` 只服务 dsh、品牌和 ZCode；Minecraft 没有 `/i/` 页面，控制台走 `/ws/terminal/{ticket}`。
- **终端**：浏览器先拿一次性 ticket，再升级 WebSocket；PTY 在面板进程内，浏览器只是查看器。
- **自杀闸**：Agent 票据如果目标是调用者自己所在的实例，`PeerIdentity` 会拒绝并返回 `409 self_operation_refused`，避免把发请求的进程杀掉。
- **启动前先解析运行时**：Node 走品牌 lock 里的 pnpm（pnpm 12 是原生分发，入口不再是 `pnpm.cjs`），发布包 `engines.node` 不满足时回退到兼容的托管 Node；Python 走 `PythonResolver`（操作员值 → 能力探测通过的系统解释器 → 托管）；闭包与构建工具链只在宿主缺库或缺 `setpriv` 时注入 PATH。应用自带解释器时不注入 Python，ZCode 在工具链应用后再组合 PATH。
- **账户注入：环境变量为主，Kimi / Pi 写配置文件**：kimi / qwen / claude-web / opencode / pi 的实例可以绑定一个面板账户（`instance.json` 的 `accountId`），启动或打开终端时由 `BrandAccounts` 交付（Kimi 的 `KIMI_MODEL_*` / `config.toml`、Qwen 的 `OPENAI_*` / `ANTHROPIC_*`、Claude Web 的 `ANTHROPIC_*`、OpenCode 的 `OPENCODE_CONFIG_CONTENT`、Pi 的 `~/.pi/agent/models.json` + `settings.json`）。配置文件带 `.hdsl-orig` 备份、停止时还原；key 只在子进程环境里，不写日志。运行中改绑定不重启，状态显示「重启后生效」。
- **裸环境的错误要说人话**：品牌归档里的中文文件名在缺 locale 的镜像上会抛 `unmappable characters`，面板把它翻译成点名 `sun.jnu.encoding`、`LANG=C.UTF-8` 与安装 locales 的提示；版本目录与 Node 版本列表在冷启动时退避重试，而不是停在「无法获取版本列表」直到手动刷新。
- **Hermes 互斥**：终端和网页共用同一个 gateway 时，`BrandApiServlet` 会先关闭终端 / 释放 detached gateway，再启动网页模式。
