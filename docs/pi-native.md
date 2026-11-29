# 面板原生的 Pi 界面

Pi（`@earendil-works/pi-coding-agent`）在面板里是一个普通品牌实例：创建、版本、
启动/停止、终端、日志、账户注入都走现有品牌管理。区别是「打开」不再进 pi-web，
而是打开 `/pi/<instanceId>` 这个面板原生的页面。

pi-web 退为逃生口（实例菜单/设置里的「旧版网页」），不再承担主界面。

## 为什么不用 pi-web

pi-web 自带 gateway + sessiond 两个进程、独立访问密码、`/i/<id>/` 前缀改写、
浏览器插件 API 和一套所有权锁。面板需要的只是 agent 本身，Pi 官方给自定义界面
的受支持路径是 **RPC 模式**（`pi --mode rpc`，JSONL over stdio），所以这里直接
用它：

```
React（pi.html） ⇄ HTTP/SSE ⇄ Java PiNativeManager ⇄ stdio JSONL ⇄ pi --mode rpc
                                                       ⇄ ~/.pi/agent（models / sessions）
```

没有第二个 Web 服务、没有端口、没有 `/i/` 改写、没有 pi-web 所有权标记。

## 后端

代码在 `src/main/java/org/jackhuang/hmcl/web/pi/`：

| 类 | 职责 |
|---|---|
| `PiNativeManager` | 每个实例一个 `pi --mode rpc` 子进程；启动/停止/重启；命令白名单；SSE 扇出；默认模型写入 |
| `PiRpcProcess` | JSONL 读写、response 关联、事件广播、stderr 落盘 |
| `PiSessionStore` | 读取 `~/.pi/agent/sessions/**/*.jsonl`，给会话列表命名 |
| `PiNativeApiServlet` | `/api/pi-native/*` 路由 |

### 进程与账户

- 懒启动：第一次打开页面或建立 SSE 时启动，空闲 30 分钟回收，显式停止立即收。
- `HOME` 是实例 home，`cwd` 是实例 workspace，和 TUI 完全一致；`~/.pi/agent`
  下的会话、设置、包都共享。
- 绑定了面板账户时，复用 `PiAccountConfig` 写 `models.json` / `settings.json`，
  密钥只放在子进程环境的 `HDSL_ACCOUNT_KEY` 里。
- 未绑定账户时清理上一次注入留下的 marker（`restoreFromHome`），避免残留一个
  没有密钥的 `hdsl` provider。
- 子进程通过 `Privileges.asAgent` 降为 agent uid（容器里）；本机单用户时是 no-op。

### API

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/pi-native/{id}/bootstrap` | 实例、账户、会话、state/messages/models/levels/stats |
| GET | `/api/pi-native/{id}/sessions` | 会话列表 |
| GET | `/api/pi-native/{id}/events` | SSE：原样转发 Pi 事件，附带 `native_status` |
| POST | `/api/pi-native/{id}/command` | 一条白名单内的 RPC 命令 |
| POST | `/api/pi-native/{id}/stop` | 停止 agent |
| POST | `/api/pi-native/{id}/restart` | 停止、重新注入、启动，返回 bootstrap |
| POST | `/api/pi-native/{id}/default-model` | `{provider, model}` 写入 Pi 的 `settings.json` |

命令白名单在 `PiNativeManager.COMMANDS`。`switch_session` 的 `sessionPath` 必须
落在实例自己的 sessions 目录里。

## 前端

- 独立 Vite entry：`web/pi.html` + `web/src/pi/`。生产由 `StaticServlet` 把
  `/pi`、`/pi/*` 回落到 `pi.html`，并像面板 SPA 一样注入 `<base href>` 与
  `__HDSL_BASE__`；子路径挂载可用。
- 打开方式：实例卡片「打开」在 PI WEB 上优先使用后端给的 `nativeUrl`
  （`/pi/<id>`），不需要 pi-web 网关在运行。
- 左会话、中时间线、底状态栏；顶栏放模型/思考/设置/命令面板。右侧“运行信息”
  （状态、队列、模型窗口、累计 Token、工作区）默认收起，只有点顶栏的运行信息按钮
  才展开；第一次打开时按两栏聊天页呈现，不给诊断信息留常驻位置。
- 首次进入：没有会话时是三步引导（工作区、模型、发第一条消息）；没有模型时
  顶部横幅给「去账户页」「重新注入」。
- 设置：齿轮或 `Ctrl/Cmd+,`，含通用、模型与思考、工具与权限、快捷键、高级
  （重启、停止、旧版网页）。`Ctrl/Cmd+K` 是命令面板。
- 消息：流式 Markdown、thinking、工具卡片（参数/输出/状态）、图片；会话切换、
  新建、搜索；默认恢复最近一次会话。
- 附件：输入框支持粘贴、拖拽和文件选择添加图片（单张 ≤ 5 MB），随
  `prompt` / `steer` / `follow_up` 的 `images` 字段发送。
- `extension_ui_request` 映射成面板弹窗：`select` / `confirm` / `input` /
  `editor`，`notify` / `setStatus` 映射成通知和状态栏。

## 验证

1. 构建：`./gradlew shadowJar -PreleaseVersion=0.6.98-dev`（会先 `npm run build`
   并把 `web/dist` 同步进 jar）。
2. 启动后打开实例卡片「打开」，应进入 `/pi/<id>`；首次进入有引导或最近会话。
3. 发一条消息：应看到流式文本、工具卡片（如有）、状态栏的模型/思考/上下文。
4. 打开设置：`Ctrl/Cmd+,`；命令面板：`Ctrl/Cmd+K`。
5. 关掉标签页再打开：应 reattach，历史还在；「高级 → 重新注入并重启 Pi」后
   仍回到原会话。
6. 没有绑定账户/模型时：顶部横幅出现，输入框禁用，按钮能跳到账户页。

## 已知边界

- 一个实例同一时间只有一个活动会话（进程级）；两个标签页切换会话会互相影响，
  和 TUI 的「一个 agent 一个当前会话」一致。
- TUI 与原生页面共用一个 home；同时打开同一个 session 文件写入不是受支持场景。
- 文件/变更侧栏、Pi 包管理 UI 还没有进第一版；工具输出和 diff 已在时间线里展示；
  图片附件已支持。
- 扩展的 TUI 专属 UI（`ctx.ui.custom` 等）在 RPC 下不可用；支持的是
  `select/confirm/input/editor/notify/setStatus`。
- 旧版 pi-web 的插件配置不迁移；Pi 包在设置里管理（后续）。
