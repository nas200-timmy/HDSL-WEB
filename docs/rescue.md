# 应急修复（Rescue）

面板内置的**最后手段 Agent**：当 Pi / dsh / Kimi / Studio 等实例全部失效、系统精简到没有
Node/Python/git、网络受限到连不上外网时，只要面板 JVM 还活着，Rescue 就能帮你查日志、看
面板状态、修实例、改配置。

- **形态**：`rescue/` 纯 Java 独立子项目（零 Web/面板依赖），编译期独立、运行期合并进同一个
  `hdsl-web.jar`，**锁死单实例、生命周期随面板**。不能新建/删除/停用。
- **入口（开发者模式控制 + 品牌实例页签）**：默认隐藏。在「设置 → 开发者模式」中打开「应急 Agent」
  开关（需开发者提权，持久化到 `<data>/rescue/policy.json`）后，「实例 → 品牌实例」页签行会出现
  「应急 Agent」固定实例卡片/tab（观感与品牌实例一致，全局单实例，不可新建或删除），
  不再塞进主导航侧栏；行内控制与其它品牌一致（启动/停止、打开、设置、更多）。
  因为锁死单实例，卡片下方直接平铺 **实例设置**（开发者授权、权限模式、工作区、账户、TUI）与
  **状态监控**（实例摘要、`launch.log`、`panel_status`），常用控制不用再进独立管理页；
  行内「终端」用 Web Shell 打开应急 TUI，「打开」在新标签页进入 `/rescue` 工作台，
  日志、工具链诊断与检查点回滚在页面顶栏的诊断按钮里查看。
- **工作台 `/rescue`**（独立整页，复用写作台的会话栏、时间线、工具卡与输入条布局）：
  - 左侧会话栏：工作区切换、搜索、会话列表、设置与授权、终端入口。
  - 中间对话流：正文 / 思考过程 / 工具组交错时间线（连续命令折叠为「运行了 N 条命令」），
    `Bash` 以命令 + 退出码 + 输出块展示，文件写入/编辑展示 diff。思考块与工具组只在
    「是当前这一步」时自动展开（思考显示转圈「思考中…」），下一步一来或本轮结束即自动折起，
    手动点开过的以手动为准。
  - **固定在输入框上方的四态审批卡**：`1 同意一次` / `2 本会话同意同类操作`（Bash 按程序名，
    批准过 `ls` 不会顺带批准 `rm`） / `3 拒绝` / `4 拒绝并说明理由`（理由回注模型）；支持
    1–4 数字键、Enter 确认、Esc 拒绝。
  - 输入条：`@` 引用工作区文件、`/` 命令菜单、图片上传/粘贴、权限模式选择（支持 `Shift+Tab`
    循环切换）、模型选择器（按「订阅 / 按量」标注来源与模型能力徽标）、上下文占用圆环与
    token 用量、运行中「注入 / 停止」；顶栏有可点击的 Plan 模式开关。
  - 用户消息支持撤回并回填输入框（把上一轮提示词重新放回输入条编辑）。
  - 底部与抽屉：待办清单、计划审批、结构化提问卡；右侧抽屉包含文件树/预览、本轮改动与 diff、
    后台任务、子 Agent；诊断面板展示工具链诊断、启动日志与检查点回滚。
  - 设置弹窗：**模型管理**直接复用面板账户管理（添加/验证/拉取模型/设置默认模型）与
    「授权与设置」页签（开发者授权、工作区说明、权限模式与 Harness 约束说明）。
- **账户**：直接复用面板账户库（打开就能选模型，不用重填 key），并标注计费类型；面板账户为空
  或损坏时降级到 `HDSL_RESCUE_*` / `OPENAI_*` / `ANTHROPIC_*` 环境变量，或内网免密端点。
- **引擎**：自适应模型输出（OpenAI 兼容与 Anthropic 两种协议、思考流、流式工具预备事件、
  DSML 文本工具调用识别与流式拦截、空/错配 tool_call id 的历史修复）；不设硬轮次上限，改为
  同一调用重复超过两次拒绝；自动压缩按模型真实上下文窗口的 92% 触发，模型报上下文超限时
  自动压缩并重试一次；压缩时保留最新用户请求及其后续消息（不截断工具轮次），并注入压缩后的
  上下文恢复提醒。
- **运行时上下文**：系统提示词保持静态；日期、数据目录、工作区、PID/jar、权限模式、Plan 模式
  与工作区根目录 `AGENTS.md` 作为 `<system-reminder>` user 消息在首轮/变化时追加到最新用户
  消息之后，旧历史前缀不变，保留前缀缓存。`AGENTS.md` 有大小上限并做符号链接/敏感文件防护。
- **权限与 Plan 模式**：`Bash` 的只读命令（ls/cat/git status/diff/log/find/grep/sed -n 等）在
  始终询问模式下自动放行，带管道/重定向/命令拼接或写操作一律按修改处理；Plan 模式持久化到会话，
  只允许读工具、只读 Bash 和写 `.rescue/plan.md`，`ExitPlanMode` 会自动读取计划文件提交审批；
  完全自动模式下 `AskUserQuestion` 被拒绝（要求模型自行决定并说明假设）。
- **子 Agent**：`explore`/`plan` 为只读工具集且强制只读模式，`coder` 使用完整本地工具集；
  所有子 Agent 不可递归派生 Agent，并继承父会话工作区、计划模式与权限模式。
- **独立 TUI**：`java -jar hdsl-web.jar rescue`（standalone 直连核心，**面板 Web 层挂了也能用**；
  读 `launcher-settings.json` 共享面板账户）。也可以在实例卡片行或 `/rescue` 顶部点击「终端」，
  通过面板的 **Web Shell PTY**（`/api/rescue/terminal` → `/ws/terminal/{ticket}`）在浏览器里直接
  打开同一个 TUI；沿用其它终端同一套门禁：Web Shell 已启用、HTTPS、开发者密码提权、紧急停机冻结。
  停止/关闭应急 Agent 或关闭开发者开关时会一并结束该终端。

## 工具集

**通用（自包含，绝望环境也能用）**：`Read` / `Write` / `Edit` / `Glob` / `Grep`（纯 Java，不依赖 rg/grep）/ `Bash`（POSIX 上 bash→sh→busybox，Windows 上 pwsh→powershell→cmd 自动探测；最小环境但透传 CA 证书与工具链缓存变量；前台/后台任务、超时/取消立即杀进程树；结果返回结构化命令/退出码/输出/cwd/shell）；
**文件写入边界**：`Read` 成功读取会记录文件指纹（mtime + 大小 + SHA-256）；对已存在文件的 `Write`（覆盖/追加）和 `Edit` 必须先在本会话 `Read` 过，且执行时指纹仍一致，否则以 `stale_file` 拒绝并提示重新 `Read`（新建文件无需预先读取）；`Write`/`Edit` 成功后刷新指纹，因此连续编辑无需重复读取；外部修改、检查点回滚、Bash 改文件等造成的磁盘变化都会被拦截；`Edit` 还拒绝 `old_string == new_string`。
流程与协作工具：`TodoList` / `AskUserQuestion` / `ExitPlanMode` / `Agent` / `TaskList` / `TaskOutput` / `TaskStop` / `WaitFor` / `FetchURL`。

**面板诊断（只读，默认放行）**：`panel_status`、`panel_self_check`、`panel_config_show`、`panel_audit_log`、`panel_logs`、`panel_diagnose_instance`、`panel_instances_list`、`panel_accounts_list`、`panel_models_list`、`panel_transcode_status`、`panel_node_status`、`panel_mc_status`。

**实例管理（需开发者授权）**：`panel_instance_action`（stop / repair 目录属主）、`panel_transcode_action`、`panel_mc_action`。

## 权限与底线

- **三档模式**：`ask`（默认，写与执行逐个审批）/ `auto_edit`（文件编辑自动，命令审批）/
  `yolo`（常规自动，危险仍拦截）。
- **审批四态**：`1 同意一次` / `2 本会话同类同意`（跨回合保持） / `3 拒绝` / `4 拒绝并说明理由`（理由回注模型）。
- **开发者授权**：实例管理需输入开发者密码解锁（短期分域票据，15 分钟过期）。
- **生命线铁律（任何模式/授权不可绕过）**：
  - 面板自身进程不可杀（PID / `pkill java` / `hdsl-web.jar` 硬阻断）；
  - 正在运行的面板 jar 不可删除/覆盖（文件工具与 shell 写操作都拦截）；
  - `auth/`、`certs/`、`server.yaml`、`.env`、SSH 私钥、`launcher-settings.json` 等敏感文件硬阻断
    （含符号链接与 `read_logs` / `search` / `git diff` 旁路）；
  - `rm -rf /`、`rm -rf /data`、关机等自毁命令硬阻断；
  - 开发者守卫 `proxy` 及以上档位会同时锁住 `/rescue` 页面与**整个 `/api/rescue/*`**（含读与 SSE）。

## 会话与持久化

会话存 `<data>/rescue/sessions/<id>.jsonl`（一行一个 JSON 事件），append-only，崩溃撕裂行
自动截断修复。文件编辑前自动备份到 `<workspace>/.rescue/checkpoints/`。

## 极限环境表现

| 缺失 | 表现 |
|---|---|
| 无 Node / npm / Python / git / rg | 不受影响，核心与工具全纯 Java |
| 无 bash / 只有 busybox | `run_command` 自动降级到 sh / busybox |
| 无外网 | 只需能连一个 OpenAI 兼容模型端点（含内网 Ollama/vLLM） |
| 面板 Web 层挂了 | `java -jar hdsl-web.jar rescue` standalone 直连核心 |
| 其他实例全部卡死 | `panel_status` / `panel_logs` / `panel_diagnose_instance` 定位，`panel_instance_action` 修复 |
