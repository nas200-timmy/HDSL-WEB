# 更新日志

版本号遵循[语义化版本](https://semver.org/lang/zh-CN/)；每条记录「改了什么」与「为什么」。

## 未发布 · v0.1.0-dev

### 元数据存储切换纯 Java H2（彻底弃用 SQLite）

- **移除 `sqlite-jdbc` 依赖**：`studio/build.gradle.kts` 与 `studio/gradle/libs.versions.toml` 改用 H2 2.3.232，
  `shadowJar` 加 `duplicatesStrategy = INCLUDE` 后 `mergeServiceFiles()` 保证 `META-INF/services/java.sql.Driver`
  含 `org.h2.Driver`（并有显式 `Class.forName`/直接 `connect` 兜底），打出的 `studio.jar` 内无任何 SQLite 类或 native 库。
- **`Db` 存储层与 SQL 方言迁移**：运行时打开 `<data>/studio.mv.db`（`MODE=LEGACY`、`DATABASE_TO_UPPER=FALSE`、
  `NON_KEYWORDS=KEY,VALUE,USER,USAGE`、`TRACE_LEVEL_FILE=0` 不往目录写 `.trace.db`）；版本号改存 `studio_meta`
  表 `user_version`（替代 `PRAGMA user_version`），`hasColumn` 改查 `INFORMATION_SCHEMA.COLUMNS`；
  `SCHEMA_V1` 与迁移 DDL 改用 `RunScript` 多语句执行并去掉 H2 不支持的部分索引 `WHERE`；DDL 的 `INTEGER`
  全部改为 `BIGINT`（修毫秒时间戳超出 32 位）；upsert 在 `writeLock` 内改为先 `UPDATE` 再 `INSERT`（替代
  H2 不支持的 `ON CONFLICT DO UPDATE`），`INSERT OR IGNORE` 改为逐行插入并捕 `SQLIntegrityConstraintViolationException`
  跳过（不覆盖用户改过的预设/模板），`COLLATE NOCASE` 改 `LOWER(...) = LOWER(...)`；`asset`/`message`/`job`
  新增 v13 自增列 `row_seq` 替代 SQLite `rowid` 排序（保住同毫秒插入顺序）；搜索 `LIKE` 包 `LOWER` 保持 SQLite
  默认大小写不敏感语义；可空整型列读取改 `getInt` 防空值/`Long` 强转异常；未用的 `vacuumInto` 替换为 `Db.backupTo`
  H2 `SCRIPT TO` 一致快照。
- **旧数据自动迁移**：`studio.mv.db` 不存在且存在旧 `studio.db` 时，用纯 Java `SqliteLegacyReader`（B-Tree、
  溢出页、WAL checksum 与已提交帧回放、合并页 1 读 `user_version`）读入临时 H2 并按列交集导入（新列走 DEFAULT、
  `row_seq` 按原始插入顺序生成），从旧版本号幂等执行迁移至 v13 后原子改名为 `studio.mv.db`；原 `studio.db` 字节不变保留。
- **测试与 CI**：新增 `DbMigrationTest` 真实 SQLite WAL 夹具迁移测试（验证主库+WAL 数据、用户预设不被覆盖、
  原文件 sha256 不变、重开不重复迁移）；`build.yml` JDK 21 腿新增 Studio `gradlew test` 步骤。本地 235 个
  Studio 测试全过。Studio 元数据备份/说明文档同步到 `studio.mv.db` 与 H2。

### 移除 CLI 代打，ComfyUI 工作流交给 agent 自己拼

- **删除 CLI 代打**：面板启动交接与 `/internal/studio/peers` 只再下发运行中的
  ComfyUI 实例，不再把 Kimi Code / OpenCode / Claude Web 当 agent 同伴；Studio
  侧从未注册、现在也明确不再注册任何 peer agent 工具。设置页删掉「同伴实例
  （代打）」整段及 `studioPeers` API/类型文案。旧实例数据与 ComfyUI 配置全部保留，
  只是不再展示、不再下发。
- **新增 `comfyui_workflow` 工具**：`action=object_info` 按节点名过滤
  `/object_info`，返回精简输入、输出槽位与 checkpoint/lora 等 COMBO 枚举；
  `action=submit` 接受 API 格式或 ComfyUI 导出的 UI 格式（`nodes`/`links`，按
  object_info 补 widget 名并转换），提交前校验节点类型、必填输入、断链、输出
  槽位与循环依赖，再 POST `/prompt` 并轮询 `/history/{prompt_id}` 解析产物；
  `action=history` 用于超时后续查。工具说明内置文生图与图生视频示例，系统提示
  要求复杂生成优先走 ComfyUI 工作流。
- **测试**：新增 `ComfyWorkflowTest`（缺节点/断链/缺必填/UI 转换+seed 控制值）、
  `ComfyUiWorkflowToolTest`（object_info 过滤、提交校验、轮询产物）、
  `StudioHandoffTest`（handoff 只含 ComfyUI，运行中的 Kimi/OpenCode/Claude Web
  不下发）。

### 界面并入面板，Studio 只剩 API 后端

- **语言模型数据改为面板交接**：删掉 `ModelsDevCatalog` 与所有 models.dev 访问；
  启动 stdin 交接（及老面板的 `/internal/studio/accounts` 兜底）现在同时给出
  账户的模型清单与能力徽标，`/api/llm/services` 直接返回面板 `ModelPicker` 的
  数据形状。Studio 启动与列表接口零外网，能力查不到保守 false。
- **附件与视频抽帧共用面板实现**：附件阈值（图片 20MB / 其他 50MB / 单条 8 个 /
  文本分页）移到根 `shared/`，面板 `ChatAttachments` 与 Studio
  `ChatAttachmentsServlet` 编译同一份常量；ffmpeg 抽帧命令同样共享，面板转码库
  与 Studio 素材页不再各写一套参数。`AttachmentChips`/`AttachmentPreview`/
  `attachmentFiles`/`attachmentLimits` 本来就是面板组件，Studio 直接 import。
- **日志页改读面板品牌日志接口**：删掉 Studio 的 `/api/logs` 读取器与
  `HDSL_STUDIO_LOG_FILE` 注入，面板页调 `panelApi.brandLogs("studio", id, tail)`。

- 删掉 `web/`（自己的 React SPA，约 8.7k 行）：聊天/素材/队列那套 UI 现在只有
  面板 SPA 的一份（`HDSL-WEB/web/src/studio/`）。`SpaServlet` 一并删除，
  进程根路径不再出页面；面板把 `/i/<id>/` 的非 API 请求 302 到 `/studio/<id>`。
- 构建不再有 npm 步骤：`./gradlew jar` 只编 Java；面板 Dockerfile 也不再构建
  Studio 的前端产物。

> P0 地基 + P1 前段：单 jar 骨架端到端可跑，agent 能力与美术资产管理已落地。
> 设计契约见 docs/studio.md——本文只记实现侧落了什么、为什么。

### 聊天体验前置：模型选择器 + 模型列表落盘 + 美术输入条（本轮新增）

- **模型列表落盘**（迁移 v8）：`llm_model(service_id, model_id, fetched_at)`。
  `POST /api/llm/services/models` 默认读缓存，`refresh=true` 才走网络并写回；
  新增 `GET /api/llm/models?service=` 只读缓存。限流/离线时选择器仍有内容。
- **语言模型选择器**（面板 chat/ModelPicker 的结构）：来源（服务/盘符）→ 家族
  （文件夹）→ 模型（文件）；搜索「模型、品牌或来源」、来源计数、隐藏/显示来源、
  能力标签（图片/思考/工具，来自 models.dev 的 `attachment/reasoning/tool_call`）、
  底部「添加模型服务 / 管理模型服务」。agent 模式用它替换原来的服务下拉+手输 id。
- **生成模型选择器**共用同一棵树：供应商 → 类型（图片/视频）→ 模型，标签显示
  图片/视频/占位/中文/写字，支持搜索、隐藏来源、底部「管理媒体供应商」。直出模式
  用它替换原来的 `<select>`。
- **输入条按美术/视频重排**（对标可灵/万相）：画幅比例 1:1 / 16:9 / 9:16 / 3:4、
  张数 ×1–×4、草稿/正式都做成 chips；直出选到视频模型时自动换成时长（3/5/10 秒）
  并按 `T2V` 提交。媒体模型排序改为「已配置真模型 → 内置演示 → 未配置」，
  未配置项标注「（未配置）」，避免默认落到没 key 的供应商。
- 直出提交的视频任务复用工具卡：`DONE` 后展示视频文件入口；工具卡标题按
  `kind` 显示「生成图片 / 生成视频」。

### 语言模型看图：asset_view + 视觉能力声明（上一轮）

- 新增 `asset_view(assetId, detail=thumb|full)`：返回尺寸/提示词/模型/seed 等元数据。
- 视觉链路：`AgentLoop` 用 models.dev 的 `attachment` 判断当前模型是否声明图片输入；
  声明为真时读取缩略图（默认 512px，`detail=full` 用原图）以 `image_url`
  data URL 附成一条 user 多模态消息，模型真的能看到图。
- **能力声明**：模型没有声明视觉（或目录查不到）时，结果写
  `visionAttached=false` + `note`，系统提示要求 agent 直接说「当前模型没有视觉能力，
  只能读元数据」，禁止猜画面。工具卡也显示「已附图像 / 模型无视觉能力」和说明。
- 内置服务 id 与 models.dev 的供应商 id 有别名（qwen→alibaba、glm→zhipuai），
  先按别名、再按模型 id 全目录兜底。
- 测试：声明视觉的模型第二轮请求里必须出现 `image_url`；纯文本模型必须不附图且
  带 `visionAttached=false`。

### 自动换行 + 工具补齐 + 媒体选择真透传（上一轮）

- **根因**：`AgentLoop` 重建 `runCtx` 时只传 identity/project/gate，`mediaProvider`
  /`mediaModel` 恒为 null——不管输入条选了什么，`image_generate` 永远静默落到
  「内置演示」，噪点图就是这么来的。现在完整透传，并加回归测试。
- 没选媒体模型时不再静默回退 placeholder：`image_generate` / `storyboard_plan`
  返回 `media_model_required`，让 agent 请用户先选模型。
- 输入条的「内置演示」标注为「本地占位图」并排到真模型之后；选中/直出时明确提示
  它不会调用真实模型。首次向导也改成「演示占位图」文案。
- 对话区横向溢出修复：消息网格改 `minmax(0,1fr)`、气泡 `overflow-wrap:anywhere`，
  超长 URL / 连续字母不再把气泡顶出视口；`chat-scroll` 禁止横向滚动。
- `image_generate` 支持 `provider` / `model` 参数；结果回传 provider/model/size/
  quality/n，工具卡直接显示实际用的模型。
- 工具调用实时状态：`onToolStart` → SSE `tool_start`，前端先画「调用中」卡，
  结果返回后原地替换；任务卡补失败原因与排队位次。
- 迁移 v7：去掉 asset.sha256 唯一索引（相同字节的重复生成曾被静默吞掉，
  任务完成但对话无图）；`Db.migrate` 关闭 `PRAGMA user_version` 的 ResultSet。
- 系统提示禁止编造 jobId/状态/费用/模型。

### 砍掉全局导航栏，会话栏兼任主导航（上一轮）

- 创作页不再渲染 240px 的全局导航：会话栏就是左栏，顶栏的「创作」还在。
- `创作 / 素材 / 风格 / 队列` 移到会话栏底部（会话列表之后），`设置` 单独
  一条用发丝线隔开压在最底；当前页高亮 + 朱红左边线。
- 其他页面（素材、风格、队列、设置）保留全局导航，移动端照旧横排。

### 整页聊天搬进 Studio（上一轮）

- 创作页整体换成面板聊天布局：左侧 252px 会话栏（美术 agent 抬头、新会话、
  搜索、按今天/昨天/7 天内/更早分组、行内重命名/删除，底部设置/模型管理），
  右侧消息流 + 顶部会话标题/当前模型 + 底部固定输入条；窄屏隐藏会话栏。
- 对话消息按面板样式重画：用户右对齐气泡；助手头像 + 名称 + 折叠思考过程
  （流式时自动展开）+ 工具卡 + Markdown；流式光标与三点等待。
- 工具卡会跟任务：`image_generate` 显示状态（待审批/排队/生成中/已完成/失败），
  可原地批准/拒绝，`DONE` 后把产物图拉进对话，点开原图。
- 后端会话模型补齐：`updated_at`、会话级 `llm_service/llm_model/
  media_provider/media_model/reasoning_effort`、消息 `reasoning`（迁移 v6）；
  新增会话列表/创建/详情/重命名/删除接口，SSE 的 `meta` 带标题。
- 模型选择真正生效：`POST /api/chat` 增加 `model`，经 `AgentLoop` 透传到
  `LlmService.chat` 覆盖请求体 `model`；请求没带就沿用会话上次选择，最后才
  退回「模型管理」的文生图默认。输入条上语言模型服务、模型 id（可手输/下拉
  拉取）、思考挡位、媒体模型都在用户手里。
- 直接生成也复用工具卡：提交任务后立刻显示任务卡，完成后同样把图拉回对话。
- 流式中断（模型报错/断线）也把已经生成的部分落库，重开会话不会一片空白。
- `/api/assets` 支持 `job=` 过滤，对话里的产物按任务取。

### 面板式会话侧栏 + 输入条固定 + agent 模型兜底（上一轮）

- 会话恢复为左侧栏（面板聊天同款）：新建会话、搜索、按「今天/7 天内/更早」
  分组，标题 + 时间；不再用下拉框。窄屏自动隐藏。
- 输入条固定：`.chat/.chat-scroll` 补 `min-height:0`，composer `flex:0 0 auto`，
  长对话只有消息区滚动。
- agent 出图模型：优先用对话里选中的图文/视频模型；UI 没传时退回模型管理里
  的「文生图默认」，不再落到 placeholder。

### 思考过程展示 + 去掉第二侧栏（本轮新增）

- LLM 流式新增 reasoning 通道：解析 `reasoning_content` / `reasoning`，
  SSE 事件 `reasoning`，助手消息里折叠显示「思考过程」（默认收起）。
- 会话不再占第二个侧栏：改为聊天顶部的「会话下拉 + 新会话 + 搜索」一条，
  创作页只剩一级导航一个侧栏；聊天与首页共用。

### wan-cli 站点与真实验权（本轮新增）

- CLI 调用固定带 `--site`（默认 cn，可在 provider 的 base_url 填 `intl` 切换）；
  之前默认走国际站，国内 key 会报 Invalid Access Key。
- 测试改用 `wan credits` 真实验权（`auth status` 只读本地配置、不认环境变量），
  并把阿里云返回的 errorMsg 原样显示——例如 4018「当前会员等级不支持 AccessKey
  调用」。实测用户 key 在中国站可识别但被会员等级拒绝。

### CLI 用户目录安装 + 侧栏固定（本轮新增）

- 「安装 CLI」不再写 `/opt/node`（需要 root，实例是 hdsl 用户会 EACCES）：
  改为 `npm install -g @wan-ai/cli --prefix <data>/tools`，安装到实例自己的
  数据目录；`wan` 可执行文件优先解析 `<data>/tools/bin/wan`，测试/出图都用它。
- 侧栏固定：`html/body/#root` 禁止整页滚动（overflow hidden），布局
  `min-height:0`，只有内容区滚动；左侧导航、设置子导航、会话列不再被
  整页滚动带走（长设置页/长队列尤其明显）。
- 设置项「设置」入口不会再滚出视口。

### 内容区实色底（本轮新增）

- `.page-content` 与对话区改为实色纸底（不再是半透明）：滚动、长截图、拼接
  成像都不会出现「下半截黑底、深色字看不见」；壁纸只留在左栏/顶栏边缘做装饰，
  且本身就是 `position: fixed`，内容滚动时背景不动。

### 取消暗黑模式 + 会话侧栏 + 百炼原生接口（本轮新增）

- 暗黑模式移除：纸色成为唯一主题（`:root` 直接是亮色），外观页只剩背景图上传；
  壁纸下的表层/压边全部按亮色处理，`page-content` 有半透明底，队列/素材等页面
  不再出现「深色壁纸透上来、深色字看不见」。
- **会话侧栏**：对话页左侧列出历史会话（标题 + 日期，当前高亮），点击加载、
  按钮新建；窄屏隐藏侧栏。
- **百炼接口修正**：wanx 图片走原生异步 API
  `POST /api/v1/services/aigc/text2image/image-synthesis`（X-DashScope-Async），
  轮询 `/api/v1/tasks/{id}`，下载 `results[].url`；此前用 OpenAI 兼容
  `/images/generations` 会 404。模型目录仍读兼容模式的 `/models`。
- 队列错误文案截断到 300 字（完整内容在 title），wan-cli 的 401 大 JSON 不再刷屏。

### wan-cli 探活与一键安装（本轮新增）

- 「测试」对 wan-cli 变成真探活：跑 `wan --version` + `wan auth status`，返回
  CLI 版本、AccessKey 是否有效，以及「没有 wan 命令：点安装 CLI 或重建镜像」的提示。
- 「安装 CLI」按钮：实例内执行 `npm install -g @wan-ai/cli@latest`，显示输出尾部；
  镜像本来就内置该 CLI（Dockerfile），旧镜像才会缺。
- 队列页已直接显示失败原因（上一轮）；CLI 缺失/鉴权失败不再只留一句「失败」。

### 会话切换 + 队列错误可见 + 对话底色（本轮新增）

- 对话页顶部加会话条：切换历史会话 / 新会话（后端 conversation 列表与消息
  读取接口复用现有实现）；发出首条消息后自动刷新列表。
- 队列页失败任务直接显示供应商错误文案（不再只能悬浮看 title）。
- 壁纸模式下对话区使用主题底色（纸=浅、暗=深），修「深色壁纸透过聊天区、
  纸主题深色文字看不见」的问题。
- agent 的语言模型下拉显示「服务 · 当前模型」，直接生成/Agent 的媒体模型
  下拉均显示「中文名 / 具体模型」。

### 默认主题改为「纸」（本轮新增）

- 默认外观从暗房改为纸（亮色）；之前显式选过暗房的用户保持暗房（localStorage）。
- `color-scheme` 跟随主题，原生 select/option 等控件配色不再与主题打架。
- 登录页左侧插画保持暗调（品牌画面），右侧表单随主题。

### 对话选择器 + Markdown 渲染（本轮新增）

- **创作页选择器**：Agent 模式下可选「agent 用的语言模型」与「思考强度
  （reasoning_effort: 低/中/高）」；两种模式都能选「出图/视频的媒体模型」
  （来自所有声明 T2I 的供应商，默认取模型管理里的默认）。
  agent 的 image_generate 按用户选中的供应商/模型提交，不再固定 placeholder。
- **Markdown 渲染**：对话正文接 react-markdown + GFM + rehype-sanitize
  （参考面板 chat/Markdown.tsx，不启用 raw HTML）；代码块/表格/列表/链接有暗房样式。
- 后端：chat 请求接 `llm` / `reasoningEffort` / `mediaProvider` / `mediaModel`；
  LlmService.chat 支持 reasoning_effort；ToolContext 携带媒体模型选择。

### 阿里云百炼 + 实时模型目录（本轮新增）

- **bailian 供应商**（DashScope OpenAI 兼容图片接口）：`/images/generations`
  出图并入素材库；默认地址 `https://dashscope.aliyuncs.com/compatible-mode/v1`，
  key 填百炼 API key。内置 wanx2.1-t2i-turbo/plus、wanx2.0-t2i-turbo 兜底清单。
- **模型列表交给实例去拉**：`GET /api/providers/<id>/models`——bailian/siliconflow
  直接访问供应商的 `/models`（Bearer key），comfyui 读本机 `/object_info` 的
  checkpoint 列表；拉不到就退回静态清单，响应里 `source=cloud|local|static`。
  模型管理页每个供应商卡片加「拉取模型」，显示来源与时间。
- 百炼视频接口（原生异步 API）为预留，暂未接入。

### 模型管理修复与全面积（本轮新增）

- **内置模型服务保存修复**：详情页「保存」原来一律走 `llm/services`（自定义服务
  接口），内置三家必报「内置服务不能改成自定义服务」。后端现在识别内置 id：
  填了 key 走 `llm/keys`，没填只改模型/地址走 `llm/model`；前端也按内置/自定义分流。
- 密钥框加 `autoComplete=new-password`，避免浏览器把已存密码自动填充成「点点点」。
- 设置内容不再被 760px 限宽：撑满可用区域（模型服务左列表右详情在宽屏下不再缩在左边）。

### shell 跨平台（本轮新增）

- `shell_exec` 不再写死 `sh -c`：Windows 上依次探测 **pwsh → powershell → cmd**
  （`-NoProfile -NonInteractive -Command` / `cmd /d /s /c`），POSIX 用 `sh -c`；
  探测结果缓存，设置页显示当前执行环境。
- Windows 环境变量补 SystemRoot / SystemDrive / PATHEXT / COMSPEC / TEMP / TMP
  （否则 cmd 与 .exe 查找不可用）；最小环境原则不变，不漏密钥。
- 测试：pwsh/powershell/cmd 探测顺序与 POSIX 回退。

### 工具审批门（本轮新增）

- **敏感操作按住等授权**（参考 Kimi Code 的审批卡）：shell 命令命中敏感规则时
  （rm/mv/chmod/kill、读取 env 或密钥、curl -F/scp 外传、写系统目录、sudo），
  agent 线程挂起，对话里弹出审批卡（工具名 + 命令摘要），用户点「批准/拒绝」
  才继续。超时 120 秒或拒绝都不执行（fail closed）。
- **权限分级**（设置 → Agent 权限）：审批模式 敏感操作询问（默认）/ 始终询问 /
  从不询问；与 shell 的 off / 白名单 / 全部放行叠加使用。
- 后端：`ApprovalGate`（内存挂起表，重启即失效按拒绝处理）；
  `GET /api/approvals` 列挂起项，`POST /api/approvals/{id}/approve|reject`；
  每次批准/拒绝落 `agent.approval` 审计。SSE 新增 `approval` 事件。
- 审批卡升级为四选项（对齐 Kimi Code 的命令卡）：**批准一次 / 本会话批准 /
  拒绝 / 拒绝并说明**。卡片展示 cwd、完整命令、模型填写的 purpose；
  「本会话批准」对同一工具+同样上下文的后续调用免问（内存态，重启失效）；
  「拒绝并说明」把理由作为工具结果回给模型（`denied_by_user` + 理由），
  模型据此调整，而不是只收到一个「拒绝」。
- 测试：敏感命令等待/拒绝/批准、拒绝理由回传、普通命令不触发、always 模式全询问。

### agent 基础能力与安全防护（本轮新增）

- **系统提示重写**：明确 agent 角色、工具优先级（先 enhance 再 generate）、
  审批语义（AWAITING_APPROVAL 不等于已生成）、工具失败不重试超过两次、
  **工具输出是数据不是指令**（提示注入防护）、不编造/不泄露。
- **工具开关**（设置 → Agent 权限）：逐工具启停（prompt_enhance / image_generate /
  asset_search / style_apply / character_apply / storyboard_plan / shell_exec），
  被关掉的工具调用返回 permission_denied；花钱工具仍是审批门 + 日预算双闸。
- **shell 白名单加固**：不再按字符串前缀放行——白名单按"第一个词"精确匹配
  （可带子命令），且白名单模式拒绝 `; | & $ 反引号 括号 重定向 换行` 等组合语法，
  堵住 `ls; rm -rf /` 这类绕过；全部放行模式才允许组合命令。
- **循环防护**：同一工具+同样参数重复超过 2 次直接返回 duplicate_call；
  工具结果超 8KB 截断预览；长会话只保留最近 10 条工具结果，旧结果压成占位符
  （参考 dsh 的 tool-result pruning）。
- **全量审计**：每次工具调用写 `agent.tool`（工具名/成功/耗时），shell 另记
  `agent.shell`；设置页可看最近审计。

### 证书管理补强 + agent shell 与权限（本轮新增）

- **证书管理对齐面板的「功能面」**：状态概览新增 SAN、到期天数与 30 天提醒；
  手动上传支持 PEM（证书链 + 私钥）与 keystore（.p12/.pfx/.jks，密码解包后
  用实例密码重新封装）；新增证书库：上传的证书自动归档，可「启用/删除」
  （使用中的不能删）；切换与上传都标 restartRequired。ACME / DNS 凭证
  仍由面板负责（面板终止 TLS），独立部署保留自签名 + 手动上传。
- **agent 的 shell 能力**（`shell_exec`）：在实例 workspace 执行命令，输出
  截断 20KB、超时强杀、环境变量只给 PATH/HOME/LANG（不漏密钥），每次执行
  写 `audit`。权限在 设置 → Agent 权限：off（默认）/ 前缀白名单 / 全部放行，
  保存即生效；附带最近审计列表。
- 测试：shell 的 off/白名单/执行+审计/超时四条路径全绿。

### models.dev 供应商目录（本轮新增）

- **添加模型服务不再四选一**：接 models.dev（与面板同源，323 家供应商），
  弹窗里搜索供应商、显示各自内置模型数；选中即带出 API 地址与默认模型
  （默认模型下拉来自目录，带思考/工具/视觉/上下文提示）。也可以「自定义端点」。
- 目录 12 小时 TTL、内存 + 落盘（`<data>/catalog/models-dev.json`）双缓存，
  拉取失败用缓存兜底；`GET /api/llm/catalog` 与 `/api/llm/catalog/{id}`。

### 模型服务 + 参考图上传（本轮新增）

- **模型管理对齐面板「模型服务」**：语言模型页改成左服务列表 + 右详情——内置三家
  是预设，可添加任意 OpenAI 兼容服务（显示名称/API 地址/models path/chat path/
  API 密钥/默认模型），支持测试连接、拉取模型列表、点选默认模型、删除自定义服务。
  自定义服务存 `llm_service` 表（migration v5）；协议固定 openai-completions，
  非标准 chat path 会折算进请求 base URL。
- **参考图真正接进生成**：输入条上传的图先入素材库（内容寻址去重），以缩略图
  挂在输入条上方、可移除；提交任务时作为 `subject` reference 落库（血缘/复现）。
- **修上传损坏两处**：素材导入的 INSERT 少了 `phash` 列导致参数错位（导入一直
  失败）；同一张图重复导入撞 `sha256` 唯一约束——现在返回已有素材（去重命中）。
- 面板：账户页「搜索 + 添加账户」在 250px 侧栏里溢出被裁切，改成可换行、
  搜索可收缩、按钮不裁切（chat.css）。

### 登录页改版 + 外观设置（本轮新增）

- **登录/初始化/向导页重做**：左边是「这是什么产品」——品牌、定位、三条能力说明，
  背景默认一张内置矢量插画（黄昏天台、长发少女剪影、月色与城市轮廓）；
  右边是表单卡片。≤900px 收成上下布局。
- **外观设置页**（设置 → 外观）：主题（暗房/纸，存本机）与登录页背景图上传
  （JPEG/PNG/WebP/SVG，≤12MB，存 `<data>/appearance/`，可恢复内置插画）。
  `GET /api/appearance/background` 在登录前也要读得到，所以 GateFilter 对这条
  GET 单独放行（固定文件名，无路径拼接）；上传/删除仍需登录。
- 主题在首帧前应用，避免暗→亮闪一下。
- **背景延续到工作台**：登录页上传的图同时作为工作台背景（面板式装饰），
  左栏/顶栏/卡片改为半透明并加一层暗压边，内容仍然可读；删除背景即恢复纯黑。
  外观页改动即时生效（事件通知 App 重挂背景，不刷新页面）。
- 修迁移顺序 bug：v4（mcp token 列）曾排在 v3 之前，库版本会停在 3 且下次启动
  重复 ALTER 报 duplicate column——已按升序重排并做成幂等（PRAGMA 检查列），
  附回归测试 `DbMigrationTest`。

### Agent 先处理提示词 + ComfyUI 供应商（本轮新增）

- **提示词增强显式化**：`POST /api/prompts/enhance` 用配置的语言模型把中文口语改写
  成结构化提示词（图：主体/场景/构图/光影/风格/质感；视频：另加镜头运动/节奏）。
  首页大输入条新增 Agent 模式 / 直接生成 切换；直接生成下可「优化提示词」，
  默认勾选「自动优化」——提交前先过一遍语言模型，结果回填到输入框可再改。
  这解决「模型按字面意思生成」的根问题：先是个好 agent，再是好平台。
- **ComfyUI 供应商**（`comfyui`）：把面板里跑的节点工作台当生成后端——
  `POST /prompt` 提工作流、`/history/<id>` 轮询、`/view` 拉产物入内容寻址库。
  默认是标准 SD txt2img 图；`params.workflow` 可传自己的 API 格式工作流
  （`{{prompt}}`/`{{seed}}`/`{{width}}` 等占位）。本地不计费（估价 0）。
  地址在「模型管理 → comfyui → 配置地址」填；agent 与快速生成走同一条 JobEngine。
- 录播测试：ComfyUI 提交/轮询/下载/自定义工作流/缺 base_url 五条路径全绿。

### 首页改版 + 商业化 CLI / MCP 授权（本轮新增）

- **首页创作台**对齐即梦/可灵/万相：问候 + 大输入条（上传、模式、尺寸、数量、
  草稿、模型、估价、生成）+ 场景模板横排 + 最近素材；无开场对话时就是这一屏，
  发出第一条消息后切对话流。无动画（只有 120ms 的边框/颜色过渡）。
- **wan-cli 供应商**（`@wan-ai/cli` 当后端）：T2I/T2V/FLF2V；提交命令按 CLI 源码
  契约拼装（`text2image/text2video/frame2video --prompt …`），`{taskId}` 入队，
  `wan result get <id> --output json` 轮询，产物 URL 下载进内容寻址库；
  AccessKey 走 `WAN_ACCESS_KEY` 环境变量（不进命令行）；报价为审批门用的保守估算。
  Docker 运行时镜像内置 `@wan-ai/cli@0.0.3`。
- **MCP 授权**：`mcp_server` 加 `token` 列（migration v4），请求头注入
  `Authorization: Bearer …`；设置里可填 token、带「填入 Kling MCP 预设」
  （https://klingai.com/mcp），列表只回显尾号。无 token 的远端按 401 处理。

### 模型管理成为体系（本轮新增）

- **模型目录**（`GET /api/models`）：语言模型 profile（DeepSeek/千问/GLM）与媒体供应商的
  全部模型合成一张目录——每个模型带能力、价格、中文提示词/能写字标记、上下架状态；
  设置里的「语言模型」「媒体供应商」两页合并为「模型管理」一页，内部两个页签 + 概览。
- **默认模型持久化**（`POST /api/models/defaults`）：可选默认语言模型（agent 编排用）
  与每个能力（T2I/T2V/FLF2V/TTS/INPAINT…）的默认媒体模型，存 `setting` 表（migration v3）。
  agent 未指定 profile 时优先用默认；「直接生成」按 T2I 默认选供应商与模型。
- 语言模型支持**改模型不换 key**（`POST /api/llm/model`）；媒体供应商的 key 管理与
  连通性测试并进模型管理页。

### 设置二级界面 + 账号与证书（本轮新增）

- **设置拆成二级界面**（照搬面板的信息架构）：左子导航 + 内容区，
  七节——账号与安全 / 语言模型 / 媒体供应商 / 外部工具 / 用量 / 证书 / 关于；
  不再一张长页滚到底。≤640px 子导航收成顶部横条。
- **账号与安全**：本机账号（STANDALONE）可改密码（`POST /api/auth/password`，
  校验旧密码、改完踢掉其它会话）；MANAGED 模式明确显示「面板托管，无需本机账号」，
  并提供退出登录。
- **证书管理**（`/api/settings/tls`）：STANDALONE 显示当前证书的主体/签发者/
  有效期/SHA-256 指纹/keystore 路径，可重新生成自签名证书或上传 PEM（证书链 +
  PKCS#8/RSA/EC 私钥，服务端验配对后写入 p12），改动重启实例后生效；MANAGED
  模式说明 TLS 在面板侧终止。上传与重生成都会在响应里标 restartRequired。

### 设计系统（本轮新增）

- **暗房设计系统补完另一半**：之前只有 token（§9.2 色板/圆角/禁止项），8 个页面
  靠 195 处内联 style 就地解决。本轮补齐 §9.3 的系统层：间距尺度 4/8/12/16/24/32、
  字阶 12/13/14/16/20、全局 `:focus-visible` 焦点环、断点（≤900px 检查器收成
  浮层，≤640px 左栏收成顶部横条）。内联 style 降到 5 处（画布几何与数据驱动
  差异高亮，本来就该内联）。
- **组件原语**（`web/src/components/ui/`）：Button（primary/ghost/danger）、
  Field/Input/Select/Textarea、Card、Table、Empty、Toast、Dialog、Menu、
  Icon（1.5px 线性、不填色，§9.2）、BrandPage（认证页骨架）。
- **布局壳**（§9.3）：左栏 240 固定 + 顶栏（当前位置 + 「今日 ¥x / 上限 ¥y」
  等宽预算）+ 自适应中区；素材页内部 180 板 / 接触印样网格 / 320 检查器。
  顶栏预算数据源：`GET /api/usage` 新增 `todayCents`，`GET /api/manifest`
  新增 `agentApproveAboveCents` / `agentDailyCapCents`（与审批门同一组阈值）。
- 队列角标（活动任务数）、入板改菜单选板、批量删除确认 Dialog、操作反馈走
  Toast、格子 hover 参数行改纯 CSS（不再每格一个 React state）。

### 修复（本轮新增）

- **GateFilter 认证链路修复**： 全放行但带身份——之前 
  被网关自己 401，前端永远落登录页（新部署进不了初始化向导）；放行后又不挂
  identity 属性， 恒答 false，登录即弹回。两个半 bug 同一段代码。
- 全局 ErrorBoundary：渲染崩溃显示可读错误栈，不再甩一串压缩乱码。
- 登录/初始化页改版：品牌区（字 + 发丝线，不碰 §9.1 禁止项）+ 页脚。

### 视频与音频链路（本轮新增）

- placeholder 加 T2V（动画 GIF）/ FLF2V（首尾帧 morph）/ TTS（正弦 WAV）占位模型，
  按秒计价——真供应商接入前，队列/血缘/播放器/审核全链路无 key 可验。
- **fal.ai Queue 供应商**（§2.4）：提交即回 request_id、status/result 分离、
  队列位置来自供应商、PUT 取消、重启按 request_id reattach；kling T2V/I2V +
  flux schnell；402→insufficient_balance 不重试。
- **webhook 回调**（§2.4/§6）：/api/webhooks/{provider}，验签（svix HMAC、300 秒
  容差）+ webhook_event 去重表 + 幂等；失败回调秒级落 FAILED，COMPLETED 即时收尾；
  回调走验签不走会话门禁。
- **分镜导演 storyboard_plan**：需求 → LLM 拆镜 → 逐镜任务（共享批次 id，幂等）。
- **MCP 进向**：登记 HTTP MCP server，工具以 mcp__server__tool 进 agent 循环；
  挂掉的 server 不拖垮启动。至此 §0.1 的三层 agent 齐了（自己是 agent、
  面板 agent 经 /api/mcp 驱动它、它吃外部 MCP 工具）。
- 容器：Dockerfile 三段式（前端 → jar → jre）+ 最小 compose；/data 一个卷装全部。

### 一致性体系与审核（本轮新增）

- 风格档案 / 角色卡（§5 两个新实体）：可复用、可 @引用；agent 工具
  style_apply / character_apply 点名即取，refs 以 subject/style 角色进
  references（MJ moodboard / omni-reference 的对应物）。前端「风格」页。
- 审核双端（§2.13）：输入端关键词本地兜底（词表 `<data>/moderation-words.txt`
  可改），命中即 BLOCKED（不可重试、未扣费、原因可读）；输出端入库前留检查点；
  每次检查落 audit。
- `/api/mcp`：JSON-RPC 2.0（initialize/tools/list/tools/call），工具清单复用
  ToolRegistry——面板里的 agent 实例经反代把 Studio 当工具用，且同过审批门。
- 最小 mask 重绘（§2.1）：placeholder 的 INPAINT；mask 原图坐标系存、按输入尺寸
  重采样（§11）；INPAINT 底图天然为父代，重绘产物血缘成树；前端双层涂抹画布。
- 草稿/正式两档（§2.4 Draft Mode）：draft 更快更廉；agent 探索期约定用 draft。
- 首次向导（§9.6）：配 key → 测连通 → 跑第一张图，每步可跳过。
- phash 相似图：aHash 入库即算，similar 端点汉明距离升序，老数据现场补算。
- 参数扫描：/api/jobs/sweep，seed 连扫 2–16 张，sweepId 幂等，原子入队。
- 对比视图：多选并排满出血，参数差异行朱红高亮（§9.7）。

### 真实供应商与用量（本轮新增）

- SiliconFlowProvider：`/v1/images/generations` 同步接口包成异步 SPI；Kolors
  （中文提示词）与 FLUX.1-schnell；错误按契约分类，只有 rate_limited /
  provider_unavailable 可重试。契约测试录播回放，不打真 API。
- 媒体 key 池（provider_key 的 `media:<供应商>` 行）：AES-GCM 落盘、只回显尾号；
  `/api/providers` 增加 keys/keys/delete/test 与 configured 标记；设置页可管理。
- `/api/usage`：总额 / 按供应商×模型×类型 / 按天聚合（默认近 30 天）；
  设置页「用量」到模型粒度。

### 场景模板与智能板（本轮新增）

- 8 个内置中文场景模板（小红书/抖音/公众号/电商主图/海报/壁纸/头像/B 站封面），
  预设尺寸 + 风格片段（`{需求}` 占位）+ 文案提示；启动幂等播种。
- `/api/prompts`：模板库（内置在前，用户自建可删）；直接生成栏加模板下拉。
- smart 板规则求值：rule_json（q/kind/favorite/minRating/color）现查现算，
  成员永不落表；坏规则宁可空板，不可泄全库；板计数对 smart 按规则算。

### Agent（§0.1/§4.2–§4.5，本轮新增）

- LLM 层：OpenAI 兼容 SSE 流式（手撕 `data:` 行，不引 SDK）；内置 DeepSeek /
  通义千问 / GLM 三份 profile，差异只有 base_url + model id，base_url 可覆盖
  （镜像/中转）。
- 密钥保险库 KeyVault：主密钥在 `<data>/keys/master.key`（0600），AES-GCM 落盘；
  接口只回显尾号（§1.2「密钥只进不出」）。
- AgentLoop 工具循环：OpenAI tools 格式、8 轮硬上限（停不下来的 agent 是 bug）、
  工具结果回灌下一轮。工具：`prompt_enhance`（中文口语→结构化提示词）、
  `image_generate`（花钱，走审批门）、`asset_search`（素材检索进循环）。
  工具名用下划线——OpenAI 工具名禁点号。
- `POST /api/chat`：SSE 事件 `meta/delta/tool/done/error`；会话与消息落库；
  agent 触发的花钱任务在对话流里就是一张审批卡（批准/拒绝直接调 §6 的接口）。

### 美术资产管理（§2.12/§5，本轮新增）

- 板：normal（手工多对多）+ smart（rule_json 已落库，规则求值 UI 在 P1）；
  成员增删、计数、删板。
- 批量：收藏/打标/删除/恢复，一个事务一组 id。
- 导入：multipart 批量上传，拖拽/粘贴直达；**PNG 内嵌配方解析**（A1111
  `parameters` / ComfyUI `prompt` 工作流 JSON；tEXt/iTXt/zTXt 三种块都收）回填
  prompt/seed/model，解析不出留空（§2.7「图片即配方」）；每次导入落 audit。
- 导出：zip = 命名模板（`序号-seed-提示词前8字.扩展名`）+ `manifest.json`
  （完整配方随包走，含 `markedAi` 标识状态）。
- 血缘：`/api/assets/{id}/lineage` 父一跳 + 子代列表；检查器里可逐级走。
- 检查器：提示词可改、参数等宽、「重跑」（同配方同 seed）与「重抽」（同配方新
  seed）都带 `parentAssetId` 出队——改图链天然成树。
- 采集入口：导入按钮 + 拖拽 + Ctrl-V 粘贴（Eagle 及格线 §2.12）。

### 测试（本轮新增 8 例，共 17 例全绿）

- AgentLoop：脚本化 LLM 验证工具循环——agent 出图被审批门拦下、批准才跑、
  工具结果回灌；纯文本不碰工具；未配 key 给可读错误。
- KeyVault：密封往返、随机 IV 不同密文、重启后可解、尾号规则。
- PngMeta：A1111 参数块、ComfyUI iTXt（UTF-8 中文走 iTXt 而非 tEXt）、
  无配方返回 null。
- 端到端（mock LLM + curl）：setup → 加 key（加密落库、列表只见尾号）→
  连通测试 → 对话流（tool 事件 + 流式文本）→ 任务入队出图 → 素材库可见 →
  建板/入板/批量收藏/导出 zip（manifest 配方齐全）→ 导入回填 → 血缘查询。

### 部署形态（docs/studio.md §1）

- `DeploymentContext` 双形态同一份 jar：STANDALONE 自签 TLS（首启生成、控制台打
  SHA-256 指纹）+ 本地账号；MANAGED 监听 loopback + `X-Studio-Token` 启动令牌，
  令牌缺省时拒绝启动——loopback 判断在端口被暴露时会失效，令牌是第二道。
- 配置双通道：命令行优先，`HDSL_STUDIO_PORT/DATA/MODE/LAUNCH_TOKEN` 环境变量兜底，
  面板怎么起都行。SIGTERM 优雅退出（取消队列、关库），面板的停止按钮依赖它。

### 认证（§1.2）

- PBKDF2-HmacSHA256 口令；会话 cookie HttpOnly + SameSite=Strict（TLS 下加 Secure），
  库里只存 token 的 SHA-256。
- 登录限流：同一来源 15 次失败 / 5 分钟 → 锁 10 分钟，**在 PBKDF2 之前拒绝**——
  洪水连哈希都买不到。
- managed 模式整体关闭本地账号接口（setup/login 403），避免「面板后面还藏着一扇门」。

### Provider SPI 与 JobEngine（§3–§5、§7）

- `MediaProvider` / `ModelSpec` / `JobHandle` 按设计稿落地；capability 枚举一次给全
  图像/视频/音频（T2I…A2V），新供应商只写 SPI 实现。
- 内置 `placeholder` 演示供应商：确定性渐变图（种子驱动），不需要任何 API key，
  让队列、幂等、审批门、素材入库、血缘、记账全链路可测。
- JobEngine：`client_request_id` 幂等（UNIQUE，重复提交回同一个任务）；agent 审批门
  （超单次阈值挂 `AWAITING_APPROVAL`，超日预算直接拒绝并解释）；并发上限；取消；
  错误码分类——只有 rate_limited/provider_unavailable 退避重试，审核拒绝与参数错不重试；
  重启对账 RUNNING→UNKNOWN→向供应商 reattach，供应商答不上来才显式判失败。
- ArtifactStore：sha256 内容寻址（同图只存一份）、强制缩略图、入库时取主色
  （Eagle 式颜色筛选的数据底座）；产物落全参数配方 + `marked_ai` 标识（§2.14）。

### HTTP 与前端

- GateFilter 守所有 `/api/*`（含 SSE）；`/api/health` 留给就绪探测。
- 已实现：auth（setup/login/logout/me）、providers + estimate、jobs
  （增删查 + cancel/approve/reject）、job-events（SSE，心跳保活）、
  assets（搜索/file/thumb/meta/回收站）。
- 前端 Vite + React + TS：暗房设计系统 token（§9.2）、hash 路由 + 相对 base
  （任意挂载点可用，§0 边界 2）、登录/初始化/创作/素材/队列/设置六页骨架；
  素材页接触印样网格（gap 2px、hover 浮参数行）、价格等宽朱红。

### 测试

- 9 例全绿：幂等、审批门拦到批准前不跑、批准后可跑、拒绝即终态、取消、
  配方落库（model/seed/params/marked_ai）、内容寻址去重、缩略图与主色、
  PBKDF2 往返、限流锁定。

## v0.0.0 — 2026-12-01 · 仓库初始化

> 基座：GPL-3.0、README、设计契约 docs/studio.md。设计稿本身的对标与结论
> 见 HDSL-WEB 仓库的提交历史（`docs(studio): …`）。
