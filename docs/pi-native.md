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
| GET | `/api/pi-native/{id}/providers` | Pi 供应商、`auth.json` 凭据与 `models.json` 自定义项 |
| POST | `/api/pi-native/{id}/auth` | `{provider, key}` 写入 `auth.json` |
| DELETE | `/api/pi-native/{id}/auth/{provider}` | 移除 `auth.json` 里的凭据 |
| POST | `/api/pi-native/{id}/custom-provider` | 追加一个 `models.json` 自定义供应商/模型 |
| POST | `/api/pi-native/{id}/workspace` | `{path}` 设置默认工作区（相对实例工作区） |
| POST | `/api/pi-native/{id}/default-model` | `{provider, model}` 写入 Pi 的 `settings.json` |

命令白名单在 `PiNativeManager.COMMANDS`。`switch_session` 的 `sessionPath` 必须
落在实例自己的 sessions 目录里。

## Pi 自己的模型、密钥与工作区

原生页面不另造一套供应商体系：

- **API Key**：写入 `~/.pi/agent/auth.json` 的 `{provider: {type:"api_key", key}}`，
  由 Pi 自己的 provider 解析；`auth.json` 以 0600 交给 agent。页面会列出已配置的
  provider（`auth.json`、环境变量、`models.json` 三种来源）并打码显示。
- **自定义供应商**：写入 `~/.pi/agent/models.json` 的 `providers`，字段与 Pi 的
  `models.json` 契约一致（`baseUrl` / `api` / `apiKey` 或 `$ENV` / `models[]`）；
  面板账户注入的 `hdsl` 是保留 id。字面密钥写入 0600 文件并交给 agent。
- **OAuth**：仍用 Pi 自己的交互式登录（`pi auth login <provider>`）；网页端只负责
  写 API Key，不伪造 OAuth 流程。
- **默认工作区**：默认是实例的 `workspace/`；在设置里填一个相对子目录即可，后端会
  创建它、限制在实例工作区内，并重启 agent 让新会话使用该 cwd。会话列表会按 cwd
  分别归档，切换工作区后旧会话仍在列表里。

## Pi 命令

输入框输入 `/` 会同时列出 Pi 的内置命令和 `get_commands` 返回的扩展/技能/模板命令；
`Ctrl/Cmd+K` 的命令面板也有同一组。网页端映射：

| 命令 | 网页行为 |
|---|---|
| `/new` `/resume` `/tree` | 新建会话 / 打开左栏会话列表 |
| `/undo` | 回到上一条用户消息之前（同文件、新分支），继续输入即形成分叉 |
| `/delete` | 删除当前会话（先停 agent，再删 JSONL） |
| `/name <name>` | `set_session_name` |
| `/compact [说明]` | RPC `compact` |
| `/clone` `/fork` | RPC `clone` / 从最近一条用户消息 `fork` |
| `/copy` | `get_last_assistant_text` 并复制 |
| `/export` | `export_html` |
| `/session` | 会话统计与上下文占用 |
| `/model [provider/model]` | 打开模型选择器；带参数时直接切换 |
| `/thinking [level]` | 打开思考档位选择器；带参数时直接设置 |
| `/settings` `/hotkeys` | 设置 / 快捷键 |
| `/login` `/logout` | 供应商密钥与凭据管理 |
| `/bash <cmd>` | RPC `bash`，输出以终端卡片进入时间线 |
| `/reload` `/quit` | 重启 / 停止 Pi 进程 |
| `/help` | 打开命令面板 |
| 其他 `/xxx` | 按普通 prompt 交给 Pi（扩展命令、技能、模板） |

`/fork` 目前取最近一条用户消息作为分支点；更细的树形选择留给后续。
`/undo` 由面板随实例安装的小扩展 `~/.pi/agent/extensions/hdsl-panel.ts` 提供：
RPC 没有树导航命令，扩展用 `ctx.navigateTree` 把叶子移到上一条用户消息之前；
TUI 也加载同一个扩展，所以两边行为一致。撤回要求当前空闲；没有 redo。

会话列表每行有删除按钮（悬停出现），删除当前活动会话时会先停 agent；这与 TUI
在 `/resume` 里 Ctrl+D 删除会话是同一件事。

## 前端

- 独立 Vite entry：`web/pi.html` + `web/src/pi/`。生产由 `StaticServlet` 把
  `/pi`、`/pi/*` 回落到 `pi.html`，并像面板 SPA 一样注入 `<base href>` 与
  `__HDSL_BASE__`；子路径挂载可用。
- 打开方式：实例卡片「打开」在 PI WEB 上优先使用后端给的 `nativeUrl`
  （`/pi/<id>`），不需要 pi-web 网关在运行。
- 左会话、中时间线、底状态栏；顶栏放模型/思考/设置/命令面板。右侧“运行信息”
  （状态、队列、模型窗口、累计 Token、工作区）默认收起，只有点顶栏的运行信息按钮
  才展开；第一次打开时按两栏聊天页呈现，不给诊断信息留常驻位置。
- 手机（≤860px）：会话栏默认收起，选中会话后自动收起；设置是占满视口的
  sheet（顶部横向标签、内容独立滚动），不再是居中的桌面卡片。
- 首次进入：没有会话时是三步引导（工作区、模型、发第一条消息）；没有模型时
  顶部横幅给「去账户页」「重新注入」。
- 顶部模型/思考按钮打开原生选择器（搜索、↑↓、Enter、Esc），不跳设置页。
- 输入框的 `/` 菜单支持 ↑↓ 选择、Enter 执行、Tab 补全、Esc 关闭；命令名之外的
  参数用对应选择器或自由文本完成。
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
  图片附件已支持。Pi 包安装仍可在终端里 `pi install`，或直接编辑 `settings.json`。
- OAuth 登录需要在终端里做；网页端只管理 API Key 与自定义供应商。
- 扩展的 TUI 专属 UI（`ctx.ui.custom` 等）在 RPC 下不可用；支持的是
  `select/confirm/input/editor/notify/setStatus`。
- 旧版 pi-web 的插件配置不迁移；Pi 包在设置里管理（后续）。
