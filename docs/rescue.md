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
  行内「终端」用 Web Shell 打开应急 TUI，「打开」在新标签页进入 `/rescue` 对话页，
  日志与检查点在「更多」里进入 `/rescue?tab=logs`。
- **统一实例页 `/rescue`**（套面板 Shell/Decorator，顶栏统一返回品牌实例，风格与面板其它实例页一致）：
  左侧分区导航切换 **对话 / 概览 / 日志与检查点 / 设置**，不再拆成两个独立页面。
  - **对话**：会话列表、流式时间线、工具卡片、**固定在输入框上方的四态审批卡**、底部输入框常驻
    （未选会话时发送自动创建会话）；自动选中最近会话，窄屏会话列表收为抽屉。
  - **概览**：`panel_status` 工具链矩阵、实例数、磁盘/内存与实例摘要。
  - **日志与检查点**：`launch.log` + 文件编辑备份一键回滚（需先在设置里开发者授权）。
  - **设置**：开发者授权解锁实例管理、权限模式说明、工作区说明、账户复用与独立 TUI 命令。
- **账户**：直接复用面板账户库（打开就能选模型，不用重填 key）；面板账户为空或损坏时降级到
  `HDSL_RESCUE_*` / `OPENAI_*` / `ANTHROPIC_*` 环境变量，或内网免密端点。
- **独立 TUI**：`java -jar hdsl-web.jar rescue`（standalone 直连核心，**面板 Web 层挂了也能用**；
  读 `launcher-settings.json` 共享面板账户）。也可以在实例卡片行或 `/rescue` 顶部点击「终端」，
  通过面板的 **Web Shell PTY**（`/api/rescue/terminal` → `/ws/terminal/{ticket}`）在浏览器里直接
  打开同一个 TUI；沿用其它终端同一套门禁：Web Shell 已启用、HTTPS、开发者密码提权、紧急停机冻结。
  停止/关闭应急 Agent 或关闭开发者开关时会一并结束该终端。

## 工具集

**通用（自包含，绝望环境也能用）**：`Read` / `Write` / `Edit` / `Glob` / `Grep`（纯 Java，不依赖 rg/grep）/ `Bash`（bash→sh→busybox 降级，前台/后台任务、超时杀进程树）；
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
