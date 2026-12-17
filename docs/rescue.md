# 应急修复（Rescue）

面板内置的**最后手段 Agent**：当 Pi / dsh / Kimi / Studio 等实例全部失效、系统精简到没有
Node/Python/git、网络受限到连不上外网时，只要面板 JVM 还活着，Rescue 就能帮你查日志、看
面板状态、修实例、改配置。

- **形态**：`rescue/` 纯 Java 独立子项目（零 Web/面板依赖），编译期独立、运行期合并进同一个
  `hdsl-web.jar`，**锁死单实例、生命周期随面板**。不能新建/删除/停用。
- **入口（开发者模式控制 + 品牌实例页签）**：默认隐藏。在「设置 → 开发者模式」中打开「应急 Agent」
  开关（需开发者提权，持久化到 `<data>/rescue/policy.json`）后，「实例 → 品牌实例」页签行会出现
  「应急 Agent」固定实例卡片（观感与品牌实例一致，全局单实例，不可新建或删除）。
- **两个页面，职责分离**：
  - **面板内嵌管理页 `/rescue`**：套面板 Decorator（顶栏统一返回品牌实例），把**实例启停、设置**
    （开发者授权解锁实例管理、权限模式说明、工作区与独立 TUI 命令）、**监控**（`panel_status` 工具链
    矩阵、实例数、磁盘/内存）、**启动日志与检查点回滚**（`launch.log` + 文件备份一键恢复）直接平铺在
    同一页上。
  - **实例 Agent 网页 `/rescue/chat`**：启动后点「打开」在**新标签页**打开的独立整页，专心干 Agent
    的活——自动选中最近会话、对话时间线、工具卡片折叠、四态审批卡、**底部输入框常驻**（未选会话时
    发送自动创建会话）；窄屏下会话列表收为左上角抽屉，顶栏紧凑防挤出。
- **账户**：直接复用面板账户库（打开就能选模型，不用重填 key）；面板账户为空或损坏时降级到
  `HDSL_RESCUE_*` / `OPENAI_*` / `ANTHROPIC_*` 环境变量，或内网免密端点。
- **独立 TUI**：`java -jar hdsl-web.jar rescue`（standalone 直连核心，**面板 Web 层挂了也能用**；
  读 `launcher-settings.json` 共享面板账户）。

## 工具集

**通用（自包含，绝望环境也能用）**：`read_file` / `write_file` / `edit_file` / `list_dir` /
`search`（纯 Java，不依赖 rg/grep）/ `run_command`（bash→sh→busybox 降级，超时杀进程树）/
`git`（JGit，无需系统 git）。

**面板诊断（只读，默认放行）**：`panel_status`（版本/jar/工具链矩阵/磁盘内存）、`read_logs`
（面板/实例日志尾部 + 关键字过滤）、`diagnose_instance`（实例体检：状态、属主、最近错误）。

**实例管理（需开发者授权）**：`instance_action`（stop / repair 目录属主）。MC 维护
（`mc:admin`）后续迭代。

## 权限与底线

- **三档模式**：`ask`（默认，写与执行逐个审批）/ `auto_edit`（文件编辑自动，命令审批）/
  `yolo`（常规自动，危险仍拦截）。
- **审批四态**：`1 同意一次` / `2 本会话同类同意` / `3 拒绝` / `4 拒绝并说明理由`（理由回注模型）。
- **开发者授权**：实例管理需输入开发者密码解锁（短期分域票据，15 分钟过期）。
- **生命线铁律（任何模式/授权不可绕过）**：
  - 面板自身进程不可杀（`kill`/`pkill` 面板 PID 硬阻断）；
  - 正在运行的面板 jar 不可删除/覆盖；
  - `auth/`、`certs/`、`server.yaml`、`.env`、SSH 私钥等敏感文件硬阻断；
  - `rm -rf /`、关机等自毁命令硬阻断。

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
| 其他实例全部卡死 | `panel_status` / `read_logs` / `diagnose_instance` 定位，`instance_action` 修复 |
