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
  - **独立种子色**：`/rescue` 工作台与统一实例页带 `.rescue-theme` 作用域，使用固定靛蓝种子
    `RESCUE_SEED = #5C6BC0` 生成自己的亮/暗 `--monet-*` 调色板（仍随浅色/暗色主题切换），不跟随整站
    种子色——整站设成红/橙色时，Rescue 的普通按钮与标签不会被误看成警告或危险操作。
    另在「设置 → 外观」（或左下角「外观」入口）提供外观定制，偏好存 `localStorage`（`rescue.appearance.v1`），支持一键恢复默认：预设卡片网格（默认靛蓝、跟随面板配色、深海蓝、松林绿、琥珀暖棕、石墨暗夜、玫瑰暮光、纸质护眼、OLED 高对比纯黑，其中「纸质护眼」浅色为米纸 `#F4F1EA` 暖墨字、深色为暖炭纸 `#24211C` 暖杏主色）+ 明暗模式（跟随面板/浅色/深色，通过容器内联 `--monet-*` 变量与 `data-rw-theme` 独立作用）+ 对话区壁纸（**只跟随面板当前壁纸** `useWallpaperUrl`，不设独立壁纸库，壁纸铺在对话区底层并覆盖预计算 rgba 主题蒙版，浓度 5%~60% 可调，正文气泡保持清晰）+ 可选聊天气泡磨砂开关（默认关，开启才加 `backdrop-filter: blur(8px)`）。
  - 左侧会话栏：工作区切换、搜索、会话列表（支持**会话置顶**与**会话归档**：行内快捷置顶/归档按钮与 `⋯` 菜单，置顶项排在列表最前并落盘到 `pinned-sessions.json`，接口 `POST /api/rescue/sessions/{id}/pin`（body `{pinned}`）、列表项带 `pinned` 字段；归档/取消归档接口 `POST /api/rescue/sessions/{id}/archive`（body `{archived}`），归档集合独立持久化在 `<data>/rescue/sessions/archived-sessions.json`，均不改写会话 JSONL；列表标题取最新 rename/自动标题事件，运行中的会话优先显示当前连接模型，菜单另含重命名、分叉、导出 Markdown、复制会话 ID、删除）、设置与授权、终端入口。
  - **撤回与输入草稿（对齐 Kimi Code）**：每条真实用户消息气泡下都有「撤回」，点击弹确认框（若界面显示回合仍在运行则提示将先自动停止本轮；列出被撤回轮次已成功落盘的修改文件名单与动作类型、说明只回退对话上下文、输入框已有草稿时提示将被替换），后端 `undo` 接口在会话仍 running 时会复用 `cancelSessionActivity` **自动停止当前回合并等待 running 释放（上限 8 秒）**后再截断（不再硬性拒绝），并在回合锁释放后补发携带 `running` 的 `state` 事件使前端同步「假运行中」状态；随后把 `undoPrompt`、`undoAttachments` 回填输入框、光标移到末尾并聚焦；同时后端扫描被截断区间里**工具结果存在且非错误**的 `Write`/`Edit`/`Patch`/`JsonEdit`/`CopyDir`/`root_file`/`Archive` 调用（被拒/报错/中断未落盘的单独计数不列入文件名单），把受影响文件清单、shell/git/子 Agent 副作用提示与「修改前先 Read 确认当前真实内容、不要凭被撤回记忆假设文件状态」的要求拼成 `<system-reminder>` 追加到保留历史末尾并随 `rewriteWithUsage` 一起落盘（`<system-reminder>` 前缀不计入用户轮次序号、不显示为用户气泡），接口同时返回 `undoFiles` 供撤回成功 toast 提示。末尾「更多」菜单的按轮撤回与「撤回上一条」走同一套逻辑。斜杠 `/undo` 无参弹出历史轮次选择器（输入框为空且非运行中双击 Esc 也可打开），`/undo N` 撤回最近 N 轮，后端 `undo` 接口支持 `{userTurnOrdinal}` 或 `{count}`，撤回后均返回 `"keep"` 防止输入框被清空。新增 `/sessions`（别名 `/resume`，打开侧边栏）、`/title [text]`（别名 `/rename`，查看或修改标题）。输入草稿按会话持久化在 `localStorage`（key `rescue.draft.<sessionId>`，新会话为 `__new__`），切会话先存旧再读新，切后台/`pagehide` 兜底写入；**发送请求服务端确认成功后才清空草稿**，失败则保留并回填原文，刷新/离开页面不再丢草稿；删除会话时清理对应草稿。
  - 中间对话流：正文 / 思考过程 / 工具组交错时间线（连续命令折叠为「运行了 N 条命令」），
    长列表用 CSS 原生 `content-visibility: auto`（`.rw-virtual-item`）跳过屏幕外渲染并记忆真实高度，不做手动 spacer 估算卸载，避免滚轮一滚被钳到顶部。正文 Markdown 支持
    `diff`/`patch` 代码块走红绿 `DiffView`、`mermaid` 代码块懒加载图表（`securityLevel: strict`，
    流式未完成显示提示、语法错误回退源码，可切源码/复制），超长代码块（>120K 字符）跳过重高亮；
    用户提示词气泡默认用 `StreamingMarkdown` 渲染并保留段落内单换行，可一键切「原文」看原始空格。
    每个助手回复末尾只保留一条轻量操作栏（`FullAnswerCopyActions`，主按钮默认复制最终结论、菜单可选全部正文/纯文本/完整记录，及分叉、撤回，`clipboard.ts` 在非安全上下文或剪贴板权限拒绝时有降级复制兜底）；时间线实时 SSE 事件与 HTTP/SSE 快照重放统一走纯函数事件折叠器 `timelineReducer.ts`（`reduceSseEvent` / `stateFromSnapshot` 共享同一组工具配对与相邻文本合并规则，乐观气泡回滚同步写回 fold 状态，消除刷新/重连后正文块数、工具配对或模型标签漂移）；分叉支持 `afterUserTurnOrdinal` 截到指定用户轮次之后（运行中拒绝分叉）。
    Studio 侧 `AssistantTimeline` 的正文末块与思考块同样改用 `StreamingMarkdown`（流式只重解析尾部块）。
    `Bash` 以命令 + 退出码 + 输出块展示。**`Edit` / `Write` 工具行**标题带文件名与增删行数
    （`编辑文件 PermissionGate.java +1 -11`，新建文件显示「已创建」），展开后是统一的 diff
    卡片：hunk 头 + 上下文，**新增行绿底、删除行红底**（暗色主题换亮色前景），右侧「改动」
    抽屉复用同一个 diff 视图。思考块、工具组与刚改完文件的编辑行只在「是当前这一步」时自动
    展开（思考显示转圈「思考中…」），下一步一来或本轮结束即自动折起，手动点开过的以手动为准。
    **思考过程落盘**：每一步回复的思考文本随助手消息写入 `thinking` 字段（会话 JSONL 与
    `messageToJson` 都带，压缩归档与 `exportHistoryText` 也保留有界摘要、Markdown 导出带
    「### 思考过程」，且压缩摘要与模型交接段不再误标成「## 用户」），刷新/重开/切会话后由前端按同一时间线还原成可展开的「💡 思考过程 · N 字」
    块，方便审查；思考只供人和审查看，模型客户端（OpenAI/Anthropic）从不把 `thinking` 回传给
    模型（部分供应商会直接 400）。修复前写下的旧消息没有该字段，加载为 null，不会报错。
    **跟滚不打扰阅读**：运行中默认跟随到最后一行；一旦用户往上翻（滚轮 / 触摸 / 滚动条）就立刻停止
    跟滚，后续的工具输出和流式文字都不会把视口拽回底部；滚回底部才重新跟随。只有当前回合结束
    （模型停止输出）且用户仍不在底部时，才在滚动区底部浮出「↓ 查看完成结果」按钮，点击回到底部
    并重新接管跟滚（发送新消息也会重新跟随）。统一实例页的对话面板（`RescueChatPanel`）同一套行为。
  - **固定在输入框上方的四态审批卡**：`1 同意一次` / `2 本会话同意同类操作`（Bash 按程序名，
    批准过 `ls` 不会顺带批准 `rm`；**解释器/高风险程序不提供第 2 项**：`python3`/`node`/`bash`/`sh`/
    `perl`/`ruby`/`php`/`ssh`/`sudo`/`env`/`xargs` 等只允许单次同意，后端对残留的 SESSION 回答也按单次处理） /
    `3 拒绝` / `4 拒绝并说明理由`（理由回注模型）；支持
    1–4 数字键、Enter 确认、Esc 拒绝。
  - 输入条：拆为独立的 memo 组件 `RescueComposer`，草稿文本只存在输入框组件内部，敲字不再触发
    整条会话树与时间线重渲染（修复手机端连续输入卡顿），父组件通过 ref 同步读取/清空/回填；支持
    `@` 引用工作区文件、`/` 命令菜单、图片上传/粘贴、权限模式选择（支持 `Shift+Tab`
    循环切换）、模型选择器（按「订阅 / 按量」标注来源与模型能力徽标）、运行中「注入 / 停止」；
    顶栏有可点击的 Plan 模式开关。**上下文占用改用与聊天页同一套 `ContextMeter`**（`/rescue`
    输入条右下角 + 统一实例页面板顶栏）：30px 的 SVG 占用环 + `64% (623K/977K)`（百分比在前、
    括号里是绝对用量；数字与环 warn ≥80% 黄、danger ≥95% 红），点开浮窗显示当前占用/本轮输出/剩余、构成估算
    （系统提示+工具声明 / 历史与提问 / 附件·图片张数）、会话累计输入输出、上限来源与口径说明。
    服务端每个模型步骤结束（含工具轮次之间）都会通过 `stepUsage` 上报本步 `input/output tokens`，
    实时推送 `context_usage` 事件更新占用环；每步用量以 `usage` 行追加进会话 JSONL，重开会话时
    累加得到「会话累计输入/输出」，最后一行是当前上下文用量；压缩/改写会话文件时写入一条
    `baseline` 基准行保留累计值并重置当前上下文（重写前为改写会话文件而写入的基线会保留当前上下文）。
    上限来源由 `ResolveContext` 给出（manual/probe/vendor/builtin/catalog/table）。浮窗挂在
    body 上，通过 `popupClassName="rescue-theme"` 继承应急 Agent 独立种子色。
    **占用口径（与 pi / dsh 同类）**：分子 = 上一次服务商 usage 的 `input + output`（该次请求
    实测的提示 + 它生成的回复；Anthropic / DeepSeek 的 `input` 会把 `cache_read_input_tokens`
    与 `cache_creation_input_tokens` 加回来，OpenAI 形状的 `prompt_tokens` 已含缓存不重复加），
    加上该次 assistant 回复之后追加的每条消息（工具结果、新提问等）按 3 字符/token、图片 1K/张
    估算的增量；会话文件里每条 `usage` 行记录 `at`（样本覆盖到第几条消息），重开会话沿用同一
    锚点。没有可用样本（旧会话、压缩/撤销/换模型之后）才退回整段历史估算并显示 `≈`。
    **自动压缩阈值**：`min(window, max(0.8 × window, window − max(16K, min(output上限, window/5))))`，
    给下一次输出预留空间；模型报上下文超限时仍会压缩并重试一次。
  - 用户消息支持撤回并回填输入框（把上一轮提示词重新放回输入条编辑）。
  - 底部与抽屉：待办清单、计划审批、结构化提问卡；**右侧统一面板**（与对话并排、非浮层）
    同一根标签栏承载文件树/预览、本轮改动与 diff、后台任务、子 Agent 列表、**转码队列**与已打开的子 Agent
    转录标签，右上角 × 或顶栏按钮可整体关闭；诊断面板展示工具链诊断、启动日志与检查点回滚。
    **转码标签页**直接调用现有 `/api/transcode/*` 接口（走当前浏览器登录态与开发者守卫，不是模型工具通道），
    展示队列 `runState`、当前 ffmpeg 版本、运行中作业数徽标、逐作业进度与启停/暂停/取消等控制；未开启转码时
    显示须知确认与「开启转码功能」按钮。
  - 设置弹窗：**模型管理**直接复用面板账户管理（添加/验证/拉取模型/设置默认模型；每个模型行
    显示当前上下文并带「能力」按钮，可手动改上下文/输出上限与图片/文件/思考/工具开关）与
    「授权与设置」页签（开发者授权、工作区说明、权限模式与 Harness 约束说明）；关闭弹窗会刷新当前会话，
    让占用环立刻按新值计算。
- **账户**：直接复用面板账户库（打开就能选模型，不用重填 key），并标注计费类型；面板账户为空
  或损坏时降级到 `HDSL_RESCUE_*` / `OPENAI_*` / `ANTHROPIC_*` 环境变量，或内网免密端点。
- **工具按需激活（`LoadTools`）**：主会话默认只向模型内联下发高频核心工具 schema（文件/搜索/`Bash`/`Git`、任务/子 Agent、网络/上下文、`present` 及常用面板只读诊断工具等约 27 个）；重型或领域专用工具（`Archive`、`CopyDir`、`Patch`、`JsonEdit`、`http_request`、`NetInfo`、`jvm_diag`、`net_probe`、`Download`、`pkg`、`root_file`、`panel_instance_action`、`transcode_inspect`/`transcode_manage`、`panel_mc_*`、`panel_disk_cleanup`、`panel_runtime_manage`、`inspect_database` 等）改为在常驻的 `LoadTools` 工具描述里列出「精确名称 + 一句话用途」。模型调用 `LoadTools({names:[...]})` 后，下一轮模型请求的 `tools` 列表即加入对应完整 schema；加载结果持久化在 `<data>/rescue/sessions/<id>.loaded-tools`，跨轮次与面板重启恢复后仍然可用（删除会话时一并清理）。`LoadTools` 自身 description 在会话创建后固定不变以保护 prompt cache；模型若未加载就直接调用延迟工具，返回 `tool_not_loaded` 提示先调 `LoadTools` 而不执行底层操作。宿主自行添加、未列入默认延迟清单的自定义工具始终内联可见；子 Agent 保持原有固定工具子集，不受影响。
- **引擎**：自适应模型输出（OpenAI 兼容与 Anthropic 两种协议、思考流、流式工具预备事件、
  DSML 文本工具调用识别与流式拦截、空/错配 tool_call id 的历史修复）；**虚拟线程运行时自适应**（`org.hdsl.rescue.core.VirtualThreadSupport`）：代码仍以 `--release 17` 编译保证 jar 能在 Java 17 启动，运行时通过反射解析并惰性实测 `Executors.newVirtualThreadPerTaskExecutor` / `Thread.isVirtual`（惰性探针不在 `<clinit>` 里提交任务，避免虚拟线程回调类初始化锁死锁），Java 21+ 时并发只读工具池（`AgentLoop.PARALLEL_POOL`）与面板回合执行器（`RescueService.executor`）走虚拟线程（JDK 21 `Process.waitFor` 为 `ReentrantLock` Condition 纯 Java 等待，不 pin carrier），Java 17 或探针失败、或设 `-Dhdsl.rescue.forcePlatformThreads=true` 时回退到命名 daemon cached 平台线程池；native 阻塞（PTY poll/read 等）专用 `startPlatform` 始终留在平台线程；不设硬轮次上限，普通调用
  改为同一调用重复超过两次拒绝（**轮询类只读查询**如 `TaskOutput`/`TaskList`/`panel_logs`/`panel_status`
  等判重预算放宽到 **20** 次，模型等后台任务时连续查进度不会在第三次被误拒）；**子进程输出与任务日志回读**
  使用宽容 UTF-8 解码（`new String(bytes, UTF_8)`，半截多字节字符替换为 `U+FFFD` 而不抛 `MalformedInputException`），
  因此 `cut`/`head -c` 截在汉字中间不会让整个工具调用变成 `tool_failed`；文件编辑/配置读取路径仍保持严格 UTF-8 解码，
  避免非 UTF-8 字节被静默改写；`tool_failed` 中 `ToolException` 文案逐字保留，非 `ToolException` 的意外异常自动附加
  异常类名前缀（如 `MalformedInputException: …`）以便诊断；后台任务完成唤醒通知保留头 2K + 尾 8K（省略中间行区间与 `TaskOutput` 指引），不再只留前缀丢掉尾部报错；**循环防护**在精确判重之外再加两层语义防护：`Read` 按
  「文件 + 实际返回行区间」判重——记录 `Read` 真正返回的行区间（含文件末尾/字符预算截断），
  文件指纹未变时同一区间重复覆盖读到第 4 次以 `duplicate_read` 拒绝（文件被改过后重新计数，编辑后复查不受影响），`Bash`
  判重前剥掉 `echo`/`printf` 提示文案再比核心命令（只换 echo 措辞的同一查询照样算重复）；
  连续 15 次调用没有新读取区间也没有成功修改（含被拒的重复调用）时，在下一步边界注入一条
  `<system-reminder>` 中性提醒（区分只读审查汇总结论与落地修改两种目标，不再一律催促改代码），每满 15 次提醒一次，成功修改即清零——
  只提醒不截断，长调研任务不会被硬切；**OpenAI 兼容端点容错**：不无条件发 `tool_choice: "auto"`，
  DeepSeek / StepFun 等需要思考回传的模型回传 `reasoning_content`；`stream_options` 被端点以 400 拒绝时
  自动去掉该参数重试一次；流式回复漏发 `tool_calls` 时自动补一次非流式请求取回工具调用（修部分网关
  只走非流式才带工具调用导致 Agent 卡在纯文本回复的问题）。**回复模型归属**：每条 assistant 消息在
  JSONL 与前端快照里记录实际生成它的模型 id（回合中途切模型不改归属），工作台助手气泡标题显示模型徽标；
  不再给发给模型的跨模型历史正文注入归属前缀（避免模型模仿污染正文），加载/提交消息时还会自动清洗掉
  历史会话里已被模型回显污染的旧归属前缀，运行时上下文只简短给出「当前执行模型」；**模型可主动压缩**：`CompactContext` 工具让模型按用户要求或自行
  判断请求压缩，并分两部分交代：`handover` 是模型自己写的交接文字（进行到哪、已定决策与原因、
  别重试的死路、精确路径/命令/取值、已验证 vs 假设、下一步动作），**原样保留**在摘要之后；
  `keep` 是要求摘要额外保留的要点（要求/约束/决定）。两者至少给一个，只写 `handover` 也接受。
  压缩在下一步边界执行，历史变成「摘要 → 模型交接 → 最新请求及其后续消息（尾部中主动触发压缩的
  `CompactContext` 调用及其配对 tool_result 会被剔除，避免模型最后又读到‘将在下一步运行’而重复触发）→
  全历史最末尾的 system-reminder（声明上下文已压缩完成、摘要与交接均非实时状态）」；自动压缩按上文的「自动压缩阈值」触发（为下一次输出预留空间，窗口小时以
  80% 为下限），模型报上下文超限时自动压缩并重试一次；压缩时保留最新用户请求及其后续消息
  （不截断工具轮次），并注入压缩后的
  上下文恢复提醒。**上下文窗口解析**：按连接指向的账户读「模型手动覆盖/识图实测 > 内置知名模型表
  > models.dev 目录」——models.dev 是外部数据（同一 id 多家投票取最小窗口），会把 1M 的
  `deepseek-v4.1-flash-1017` 报成 256K，所以内置表认识时以表为准；每次计算都重新解析（模型管理
  里改了上下文上限立即生效），且窗口永不小于模型已实际接受的输入 token（`lastInputTokens`）——
  提供方接受了 260K 的请求就证明 256K 的窗口是错的，占用环不会显示超 100%，自动压缩也不会按
  错误的小窗口提前触发。**压缩归档**：被压缩丢掉的消息在重写会话文件前按顺序追加到
  `<会话id>.archive.jsonl`（append-only，编号跨多次压缩保持稳定，随会话一起删除），
  模型可用 `RecallContext` 工具按关键字（不区分大小写，匹配正文与工具名/参数）检索或用
  `from`/`count` 翻页读回精确原文，摘要不再丢信息。
- **运行时上下文**：系统提示词保持静态；日期、数据目录、工作区、PID/jar、权限模式、Plan 模式
  与工作区根目录 `AGENTS.md` 作为 `<system-reminder>` user 消息在首轮/变化时追加到最新用户
  消息之后，旧历史前缀不变，保留前缀缓存。`AGENTS.md` 有大小上限并做符号链接/敏感文件防护。
- **SSE 事件流与断线重连**：`GET /api/rescue/sessions/{id}/stream` 每次建立连接先在会话锁内
  原子地注册监听并发送一条 `snapshot` 事件（同 `GET /api/rescue/sessions/{id}` 的会话快照：
  完整 history、待处理审批/提问/计划、`running`，以及当前这一步正在流式输出、尚未写入
  history 的 `liveThinking` / `liveText`），随后才是实时事件；事件先入连接队列由流线程取出
  写 socket，慢客户端不会阻塞回合广播。服务端每 15 秒发一个 `heartbeat` 事件（带会话
  `running`，兼作保活；客户端据此在漏掉最终 `turn_end` 时仍能收敛运行态）；前端（
  `subscribeRescueStream`）以 45 秒收不到任何字节判定连接半开并主动断开，连接异常关闭时
  按 1s/2s/4s/8s 退避自动重连（4xx 不重试），回到前台（`visibilitychange`）或 `online` 时
  若心跳不新鲜也会重连——新连接的 `snapshot` 会把断线期间完成的步骤和正在流式的文本补齐，
  心跳本身也会携带 `running`，避免「后端已结束、页面一直停在正在处理…、刷新后才看到」的
  滞后状态。`ready` 在首个
  snapshot 事件应用之后才 resolve，保证发送消息前监听已挂上且状态已对齐。流式创建后会话
  若不在内存中（面板重启、会话被换出）会先从磁盘加载再订阅；不存在的会话返回 404 而不是
  挂起空流。
- **权限与 Plan 模式**：`Bash` 的只读命令（ls/cat/git status/diff/log/find/grep/sed -n/unzip -l 等）在
  始终询问模式下自动放行；`cd x && grep ... | head` 这类组合命令按段判定，**每一段都只读**才算
  只读，`2>&1` / `>/dev/null` 这类不落盘的重定向不影响判定，写文件、命令替换、后台 `&` 或写操作
  一律按修改处理；Plan 模式持久化到会话，
  只允许读工具、只读 Bash 和写 `.rescue/plan.md`（**按规范化后的绝对路径判定**，等于 `<workspace>/.rescue/plan.md` 且真实路径一致；`.rescue/plan/../../src/Main.java`、`.rescue/plan-notes.md`、symlink 冒充等一律拒绝），`ExitPlanMode` 会自动读取计划文件提交审批；
  显式放行的只读子集还包括 `Archive action=list`、`panel_runtime_manage action=list|resolve`、
  `transcode_inspect` 全部查询、`transcode_manage action=ffmpeg_wait`；`Archive` 解压/打包/压缩、
  `Patch`/`JsonEdit`/`CopyDir`、运行时安装/卸载与转码队列变更在 Plan 模式一律拒绝；
  完全自动模式下 `AskUserQuestion` 被拒绝（要求模型自行决定并说明假设）。
- **结构化提问（`AskUserQuestion`，对齐 kimi-code）**：一次 1-4 题、每题 2-4 个选项
  （`{label, description}`）、可选 `multi_select`；schema 声明完整条目结构与上下限，执行前校验
  题干唯一、选项标签唯一且非空，不合法直接报错让模型改参重试。UI 是输入区上方的**问答向导卡片**：
  「当前进度 n/N」逐题作答，选项带数字键提示（1-4），系统自动补一个自由输入的「其他」（数字键 5），
  单选点击即进下一题、多选勾选后「下一题/提交」，「上一题」可回改；键盘数字直选、Enter 下一题、
  Esc 放弃，输入框聚焦时不抢键。结果回给模型的是 JSON `{"answers": {题干: 答案}}`（多选逗号分隔、
  「其他」为用户原话）；**放弃/回合取消返回空 answers + dismissed note**，模型按上下文自行决策并
  说明假设，不再把沉默当同意。
- **工作区边界**：`DefaultToolContext.resolve` 同时校验字面路径**与**解析后的真实路径（二者都必须落在工作区内）：指向工作区外的符号链接在 `Read`/`Write`/`Edit`/`Glob`/`Grep` 全部拒绝。
- **子 Agent**：`explore`/`plan` 为只读工具集且强制只读模式，`coder` 使用完整本地工具集；
  **子 Agent 模型选择与会话强制策略**：默认子 Agent 使用主会话当前模型（不传 `model` 时行为与此前完全一致）；
  需要「旗舰起草/架构审查 + flash 廉价执行」搭配时，主 Agent 可在 `Agent` 工具里显式传 `model`（可选 `model_connection_id` 跨账户指定），
  并用内置核心工具 `SubagentModels` 查询当前可调用的模型 id、所属连接/账户与计费类型（不传 `model` 且未设策略时跟主会话模型）；
  用户还可在 `/rescue` 工作台与统一实例页对话面板顶栏点「子模型」打开「子 Agent 模型策略」设置会话级模型策略（接口 `POST /api/rescue/sessions/{id}/subagent-model` `{mode, models:[{connectionId, model}], model, connectionId}`，`models` 为空即恢复默认跟随；`mode` = `preferred` 常用多选候选池 / `enforced` 单模型强制锁定），选择器复用聊天页 `ModelPicker`（搜索 + 来源/品牌折叠 + 能力徽标），preferred 下支持点击 ModelPicker 多选加入候选池、标签上设首选/移除后一键保存（首选排第一），顶栏显示 `子模型·N选`；设置以带 `models` 数组的 `subagent_model_policy` 事件写入 JSONL 并在 `SessionStore.rewriteWithUsage` 中保留（会话压缩/撤回后仍生效，分叉会话同样继承；旧单模型事件自动兼容为单元素池）；`preferred` 模式下不传 model 时默认用首选模型、显式传池内或池外其它模型均允许；`enforced` 模式下（最多 1 个模型）所有新建子 Agent 忽略/拒绝其它模型参数、resume 不同模型的旧子 Agent 会被明确拒绝并提示新建，`SubagentModels` 只返回被允许的模型；跨模型/跨账户派生时子 Agent 使用目标模型自身的思考默认档（避免把旗舰 high/xhigh 强加给 flash 抬价或报 400），同模型仍继承会话思考挡位；
  所有子 Agent 不可递归派生 Agent，并继承父会话工作区、计划模式与权限模式。
  `Agent` 新任务支持 `description` / `subagent_type` / `prompt`、可选 `model` 与 `model_connection_id`（跨账户模型）与
  `run_in_background`；每次结果都返回稳定的 `agent_id`。继续已有子 Agent 用
  `Agent(resume=agent_id, prompt=...)`，恢复时禁止同时传 `subagent_type` 或 `model`，会复用原模型、连接、
  思考挡位与完整消息历史；同一个 `agent_id` 每轮分配新的 `task_id`，且不能并发恢复同一实例。
  后台调用立即返回，父回合可以先结束；只有后台子 Agent 完成/失败才以 `task.completed` / `task.failed`
  通知自动唤醒父 Agent，前台完成、人工停止与已结束任务不会产生伪唤醒。父回合普通取消不会误杀已分离的
  后台子 Agent；停止服务才会停止全部任务。失败或停止时已流式输出的正文会作为部分结果保留。
  面板重启后，仍在运行的子 Agent 记录与统一任务视图恢复为 `lost`（`stop_reason=panel_restart`），
  模型或人都可按 `agent_id` 继续。工作台详情面板可单独停止当前子 Agent（不影响父回合与兄弟任务），
  非运行状态可输入下一步指令继续，并查看前后台、轮数、每轮 task_id、停止原因、多轮提示词与结果；
  右栏「任务」统一列出 shell 与 Agent 任务，所有运行中任务均可单独停止。
  **可观察过程**：子 Agent 与主 Agent 走同一套 `LoopEvents`，逐段广播 `subagent_start`（含
  `callId` 对应主会话的 `Agent` 工具调用、`prompt`、`model`/`reasoningLevel`、`startedAt`）、
  `subagent_thinking` / `subagent_delta`（思考与正文增量）、`subagent_tool_request` /
  `subagent_tool_result`（工具名、参数、结果、错误标记）与 `subagent_end`（状态、最终结果）。
  子 Agent 的转录以 `{kind:"thinking"|"text"|"tool", …}` 的 `entries` 存在会话的 `subagents`
  记录里，随会话快照（`GET /sessions/{id}` 与 SSE `snapshot`）下发，并以 `subagent` 行写进会话
  JSONL（开始与结束各写一次，加载时按 id 取最后一行；压缩重写会话文件后会补写回去），重开会话/
  刷新仍能看到完整过程。前端 `/rescue`：主时间线里 `Agent` 工具渲染成「Agent 运行中 N / 总共 M」
  卡片组（任务名、「类型 · 模型 · 思考挡位」、运行/完成/失败徽标，右侧小箭头展开参数，参数
  独占卡片第二行全宽）；点卡片在**右侧统一面板**打开该子 Agent 的实时转录——与文件/改动/任务
  共用同一个侧栏和同一根标签栏：每个打开的子 Agent 是一个标签（带运行状态点与关闭 ×，关闭只
  移出标签、记录保留在「子 Agent」列表里可再次打开），标签栏右上角 × 关闭整个侧栏。面板复用
  `AssistantTimeline` 展示任务提示词、逐步思考（折叠/展开）、正文、工具调用与结果、最终汇报；
  「子 Agent」页签也有卡片与「查看过程/步数」。
  **并发**：同一模型步骤里的连续只读工具（只读 Bash、Read/Grep/Glob、FetchURL、WebSearch、
  面板查询与 Agent 等，且权限门直接放行、无需审批）走线程池并行执行（每批最多 8 个），
  写操作/需审批/会话状态类工具（TodoList、AskUserQuestion、ExitPlanMode、CompactContext、
  TaskStop）保持串行；结果始终按调用顺序写回 history，每个工作线程拿到独立的调用上下文
  （`activeCallId` 互不覆盖），重复调用计数与「本会话同意」集合线程安全。并行子 Agent 共享父会话
  的审批 broker 与**提问 broker**（子 Agent 的 AskUserQuestion 卡片通过父会话回答与取消，
  快照的 `pendingQuestion` 一并覆盖），但子 Agent 启动不会重置父会话的待审批
  （`rearmApprovals=false`）；审批 broker 支持多张待审批并存（按到达顺序排队），快照同时带
  `pendingApprovals` 队列与旧的单张 `pendingApproval`。回合被取消/中断时，等待中的
  AskUserQuestion 会丢弃自己的 broker 条目并以错误结束该调用（不会把僵尸问题留在队列里），
  回合异常收尾也会释放全部待审批与待回答问题。
- **独立 TUI**：`java -jar hdsl-web.jar rescue`（standalone 直连核心，**面板 Web 层挂了也能用**；
  读 `launcher-settings.json` 共享面板账户）。也可以在实例卡片行或 `/rescue` 顶部点击「终端」，
  通过面板的 **Web Shell PTY**（`/api/rescue/terminal` → `/ws/terminal/{ticket}`）在浏览器里直接
  打开同一个 TUI；沿用其它终端同一套门禁：Web Shell 已启用、HTTPS、开发者密码提权、紧急停机冻结。
  停止/关闭应急 Agent 或关闭开发者开关时会一并结束该终端。

## 工具集

**通用（自包含，绝望环境也能用）**：`Read` / `Write` / `Edit` / `Glob` / `Grep`（纯 Java，不依赖 rg/grep）/ `Bash`（POSIX 上 bash→sh→busybox，Windows 上 pwsh→powershell→cmd 自动探测；最小环境但透传 CA 证书与工具链缓存变量；前台/后台任务、超时/取消立即杀进程树；结果返回结构化命令/退出码/输出/cwd/shell。**后台超时**：前台默认 120s/上限 600s；后台任务默认不设超时（长构建/测试套件可跑数小时），显式传 `timeoutSeconds` 上限 86400，完成时自动注入通知。**脚本模式**：`script` 参数与 `command` 互斥，整段脚本落系统临时目录 `/tmp/hdsl-script-*.sh`（不落工作区）后由探测到的 shell 以 `<shell> <file>` 原样执行——引号/$/括号/heredoc 不再过 `shell -c` 转义层，从根上消灭引号地狱；前台执行完 finally 删临时文件，后台模式任务命令自带 `; rm -f` 尾随自清理（无论成功失败都删）；busybox-only 环境走 `busybox sh <file>` 同样可用。**仅 POSIX 主机可用**：Windows 的 cmd 无法运行 .sh 文件、pwsh `-Command` 会把路径重新解析，故明确拒绝并提示改用 `command`（BashPreview 预检 script 时在 Windows 同样返回不可用说明，与执行侧对齐）。权限判定/审计与 command 模式同一套（`ShellPolicy.bashCommand` 统一校验两字段互斥并取实际执行文本；script 模式按脚本哈希独立计算 scopeKey、不提供「本会话同意」，子 Agent 同样继承父会话持久 allow/ask/deny 规则））/ `BashPreview`（命令预检，只读：对 `command` 或 `script` 文本跑 `ShellDanger` 危险分析与权限门 `preview()`——硬阻断原因（密钥路径/运行中 jar/破坏性片段/信号面板进程）、需要的开发者 scope、当前模式下要不要弹审批，全部不执行命令、零副作用；不确定的命令先预检再发，拒绝成本从一回合降到一次只读调用）；
**凭据标记与裸机 root 权限对齐**：文件工具与搜索工具共用的 `PermissionGate.secretMarker` 改为按**路径段与文件名**匹配（不再整串子串包含）：源码目录里恰好叫 `auth` 的 Java 包路径（如 `.../web/auth/Foo.java`）不再误伤，真实凭据库目录（浅层目录或磁盘上含凭据标记文件）与保护文件名继续硬阻断。文件工具的权限位模拟 `AgentAccess` 现在只在**容器内 root** 才按目标 `HDSL_AGENT_UID` 模拟；**裸机（非容器）root** 直接按真实 root 权限放行（与 Bash 子进程同样以 root 运行的身份一致，修裸机 root 下 Bash 能写而文件工具报「uid 1000 无权写」的问题），非 root 进程一律按真实 `euid` 与附加组判位。
**文件写入边界**：`Read` 成功读取会记录文件指纹（mtime + 大小 + SHA-256）；对已存在文件的 `Write`（覆盖/追加）和 `Edit` 必须先在本会话 `Read` 过，且执行时指纹仍一致，否则以 `stale_file` 拒绝并提示重新 `Read`（新建文件无需预先读取）；`Write`/`Edit` 成功后刷新指纹，因此连续编辑无需重复读取；外部修改、检查点回滚、Bash 改文件等造成的磁盘变化都会被拦截；`Edit` 还拒绝 `old_string == new_string`。`old_string` 匹配不到时会附上近似提示（最可能是把 `Read` 的行号前缀一起粘进去了；否则给出首个匹配行的行号与附近原文）。
内置纯 Java 补充工具（不依赖 python/jq/tar/lsof 等外部命令；在 uid 降权生效时，`Patch`/`JsonEdit`/`Archive`/`CopyDir` 与 `Read`/`Write`/`Edit`/`Glob`/`Grep` 一样交给 `AgentToolRunner` helper JVM 以 agent uid 执行——`Archive`/`CopyDir` 超时上限 **600 秒**，其余文件工具 120 秒；无法降权时在面板进程内执行。优先顺序见各工具 description 的 PREFERENCE ORDER）：
- `jvm_diag`（延迟加载，只读）：在面板 JVM 进程内通过 `ManagementFactory` 做自诊断（不需要 `jcmd`/`jstack`，不受 root 面板与 uid 1000 Bash 隔离限制）。`action=threads`（死锁检测、线程状态统计；传 `filter`/`threadId` 拉对应完整栈，`all=true` 拉非 RUNNABLE 优先的有界栈）、`action=memory`（堆/非堆/各池、`BufferPoolMXBean` 直接内存、GC 次数与耗时、uptime）、`action=fds`（读 `/proc/self/fd` 统计文件/socket/pipe 数与被删未关文件数）、`action=props`（JVM flags 与脱敏后的系统属性，含 key/token/password 的值自动掩码）。刻意不做 `heapdump`（防撑爆磁盘及密钥落盘）。
- `net_probe`（延迟加载，只读）：纯 JDK 分层网络诊断，报告 `HTTP_PROXY`/`HTTPS_PROXY` 与 Java `http.proxyHost` 等系统属性的分歧（排查「curl 通而面板不通」）。`action=dns`（解析 IP、地址族、耗时）、`action=tcp`（区分连接超时 vs 拒绝连接 vs 网络不可达）、`action=tls`（纯 Java `SSLSocket` 握手、协议/套件与服务端证书 subject/issuer/剩余天数/SAN，不读本地私钥）、`action=http`（手动控跳转≤5 的 HTTP 探测，对 401/403/404/429 给出含义归类，可直接判断模型端点是 key 问题还是路径问题）。
- `Download`（延迟加载，`mutates=true` 走权限审批与审计）：受控下载工具，写 `<target>.part` + `.part.meta.json`，完整下载并核对字节数与哈希后才原子替换正式目标（非覆盖模式用 `Files.createLink` 硬链接防并发覆盖），绝不给目标留下 0 字节或半截坏文件。中断（超时、断流、`TaskStop`）保留 `.part` 供下次同原始 URL 自动 HTTP `Range` 断点续传（服务端忽略 Range 返回 200 时自动从头重下，完成后重算**全文件**哈希）。哈希默认 SHA-256（支持 `sha256` 期望值校验），支持 `md5` 参数作兜底降级（单独用 MD5 校验时结果标注 `hashWarning` 提醒防篡改应用 SHA-256；哈希不匹配立即删除 `.part`）。重定向手动控制（`maxRedirects` 默认 5、上限 10，超限返回结构化 `too_many_redirects` JSON）。支持 `run_in_background=true` 走 `BackgroundTasks.startManagedWorker` 托管后台执行：`TaskOutput` 看每 5 秒更新的进度/速度，`TaskStop` 触发 `stopHook` 立即断开连接并在 3 秒内转为 `stopped`（超时转 `timeout`），完成自动唤醒主会话。目标强制限制在工作区内、拒绝 `auth`/`certs`/`.ssh`/密钥文件及运行中的面板 jar。
- `SshSession`（出站 SSH 持久会话与 SFTP，**只做客户端连接、绝不开 SSH 服务端**，`mutates=true` 走权限与审计）：管理页面上常驻的「SSH 主机卡片」连接。动作：`list`（列出卡片与状态/cwd/当前命令，建议先 list 复用已连接卡片）、`exec`（在**同一个已登录 shell** 里执行命令，`cd`、环境变量与登录态跨调用保留；超时返回 `still_running` 而不断线，用 `read` 拉增量输出、`send` 送交互输入、`interrupt` 发 Ctrl-C，后两者都不关闭 SSH 连接）、`connect`（仅在用户于聊天里直接给出 IP/用户名/密码或私钥路径+口令时用；密码与口令短语只存内存、永不回显或写入历史，非密历史表只存主机/端口/用户等白名单字段）、`disconnect`（模型调用**永远需要人工一次性审批**，即便 `auto`/`yolo` 也不例外；模型不能自行关闭卡片，人工可随时点卡片停止键立即断开并禁止自动重连）、`sftp_ls`（`remotePath` 列目录）、`upload`（`localPath`/`remotePath`，默认 `overwrite=false` 不覆盖远端已有文件，冲突返回 `remote_file_exists`）、`download`（远端拉到本地）。SFTP 走 JSch 通道（卡片需为 `java`/`auto` 默认的 JSch 后端，system OpenSSH 后端的卡片不支持 SFTP）。**归属与并发**：用户手动连接的卡片所有会话共享可见；模型 `connect` 的卡片只归属发起它的会话；同一连接被另一会话占用时返回 `ssh_busy`，不强行并发写入。**敏感文件外发/落盘硬阻断**（引擎层 `outboundSecretCheck`，直接调 API 也拦）：本地侧禁止把 `.ssh`/`.gnupg`/`.aws`、私钥（`id_*`、非 `.pub` 的 `.pem`/`.ppk`/`.key`）、`.env*`（模板豁免）、`.netrc`/`.npmrc`/`.pgpass`、`/etc/passwd|shadow|gshadow|sudoers`、`/data/auth`、`.credentials`/`credentials`/`.git-credentials`、`server.yaml` 等凭据或系统文件作为上传源，也禁止下载覆盖到这些本地路径，并会解析符号链接真实路径后复查（拒绝码 `upload_blocked_sensitive` / `download_blocked_sensitive`）。连接入口：设置一级页签与左侧会话栏底部的「SSH 连接」管理页（合并展示在线/离线历史行），接口 `POST /api/rescue/ssh/connect`（仅浏览器人工会话，外部 agent Bearer 拒绝）、`GET /api/rescue/ssh/cards`、卡片停止 `/stop` 与 `/sftp/ls|upload|download`。
- `JsonEdit`（`path`/`action=get|set|remove`/`key` 点号路径如 `server.port` 或 `items[0].name`/`value`/`valueRaw`）：改单个 JSON 字段不用写 python/jq 一行命令；同样要求先 Read 并自动备份、原子写。
- `Archive`（`action=list|extract|create|compress|decompress`，参数 `archive`/`dest`/`source`/`sources`/`format`/`entries`/`stripTop`/`overwrite`/`offset`/`limit`）：统一走纯 Java 归档引擎 `ArchiveEngine`（Apache Commons Compress + tukaani xz），支持 **zip/jar、7z、tar 及 `.tar.gz`/`.tgz`/`.tar.xz`/`.tar.bz2` 变体、ar、deb（读 control 元数据 + data.tar）、rpm（解析头并解压 payload tar）**，以及单流 `.gz`/`.xz`/`.bz2` 的 `compress`/`decompress`。`list` 按只读动作判定（`ask` 模式免审批、Plan 模式可用、uid 隔离失效时也可读），支持 `entries` 前缀过滤与 `offset`/`limit` 分页；`extract` 支持 `stripTop` 剥离前 N 层目录与 `overwrite`（覆盖已存在文件前须 `AgentAccess.canWrite` 且通过 FileGuard 新鲜度检查，预检与实际解压共用同一个 `mapEntryName` 映射）。所有容器格式统一执行防 Zip Slip/绝对盘符路径、父目录软链接越界与大小预算校验：单条目 **1 GiB**、单次总解压量默认 **8 GiB**（`Options.maxTotalBytes` 可调）、**100,000** 个文件，流式边写边计数并核对声明大小（超出声明 +64 KiB 即判可疑炸弹），超限立即中止。软/硬链接默认 `SKIP_LINKS` 不落盘、计入 `skippedSymlinks` 报告（ZIP 通过 `ZipFile` 读中央目录 unix mode 识别软链接并保留可执行位；tar/deb 链接同样跳过）；自举与 ffmpeg 安装用 `ALLOW_SAFE_LINKS`（仅允许目标解析后仍在根目录内的相对软链，越界软链直接报错）。所有解压目标仍受 `ctx.resolve` 工作区与软链接真实路径约束。
- `NetInfo`（`ports` 逗号分隔端口，`processFilter` 关键字，`maxProcesses`）：通过直接 socket bind/connect 判断端口 free/in_use，用 JDK `ProcessHandle` 列进程；Linux 下纯 Java 读 `/proc/net/tcp` 反查监听 PID，绝不 fork `lsof`/`ss`/`netstat`/`ps`。
- `Patch`（`path` + `patch` unified diff）：按 `@@` hunk 上下文校验，±30 行内定位，任一 hunk 不匹配则全部不落盘（原子性），备份后原子写并回显 DiffUtil 预览。
- `CopyDir`（`source`/`dest`/`overwrite`）：递归复制目录，拒绝把目标放进源目录内、不跟随符号链接、返回正常布尔成功（无 robocopy 退出码陷阱）。
- `present`（无头环境产物交付，纯 Java 实现 `RescueDeliverables`，不依赖 Node）：无桌面资源管理器环境下，模型产出 HTML/图片/报表/文档/zip 后主动声明交付（`files: [{path, description}]` 1~8 个，或单文件 `{path, description}`），系统提示词已引导模型定稿后调用。工具只做安全校验（`toRealPath` 必须留在当前会话工作区内、常规文件、`PermissionGate.secretMarker` 敏感文件硬阻断、`AgentAccess.canRead` 可读），**不把文件字节读进模型上下文**；结果返回 JSON `{presented:true, files:[{path,name,size,mime,downloadUrl,...}]}`，同时把 `{type:"presented", path, description, at}` 事件追加进会话 JSONL 并广播 SSE `presented` 事件，重开会话/重启面板后从 JSONL 重放恢复交付清单（`sessionBootstrap` 与 `GET /api/rescue/deliverables` 均带 `deliverables`）。
- **交付下载与沙箱预览**：`GET /api/rescue/artifact-file?sessionId=&path=[&download=1]` 走面板 Cookie 鉴权，复用工作区/realPath/敏感文件/可读权限校验，流式输出并支持单段 `Range`（206）、RFC 5987 中文文件名与 `X-Content-Type-Options: nosniff`；**HTML/SVG 一律强制 `Content-Disposition: attachment` 且带 `Content-Security-Policy: sandbox; default-src 'none'`**，永不以 `text/html` 同源内联方式执行。前端交付卡片与时间线 `present` 卡片提供「下载」（`<a download>`）与「预览」（`GET /api/rescue/artifact-preview` 返回受控文本字节）：HTML 预览在浏览器侧经 **DOMPurify 3.5 洗白 + 断网 CSP 注入**，用 **`<iframe sandbox>` + `srcDoc`**（不传 `allow-same-origin`；内容直接在沙箱内解析，避免不透明源沙箱加载父窗口 `blob:` URL 时被浏览器跨源校验拦截，且 `srcDoc` 变化自动重载）。预览接口单文件上限 **4 MiB**（超出提示下载本地查看）。默认**静态档**（`sandbox=""` 零脚本、禁一切外链/表单），用户手动切换**交互档**（`sandbox="allow-scripts"` 但无同源 Cookie 权限、CSP `connect-src 'none'` 断网，且 CSP `<meta>` 由 bootstrap 注入 `document.open()/document.write` 重建后的**新文档 `<head>` 首位**，不会在重写文档时丢失；同目录相对 `.js`/`.css` 由外层按白名单读入打包成沙箱内创建的 Blob URL 替换引用）渲染动画交互。右侧「文件」页签每个文件也带直接下载链接。
- 环境画像：每次会话运行时上下文含一行 `运行环境画像`（`EnvProfile.summary`），只查 PATH 可执行文件存在性和 `ProcessHandle` 中的杀软进程名（360/火绒/Defender），零外部进程调用；若检测到杀软会在该行附带「不要写 .bat/.ps1 落地脚本、遇到静默拦截停止重试请用户加白名单」的指令。
此外 `Write` 覆盖与 `Edit` 已改为同目录临时文件 + `ATOMIC_MOVE` 原子替换，遇到 Windows 杀毒扫描短暂占用 `AccessDeniedException` 时按 150/350/600ms 短重试。

流程与协作工具：`TodoList` / `AskUserQuestion` / `ExitPlanMode` / `Agent` / `TaskList` / `TaskOutput` / `TaskStop` / `WaitFor` / `CompactContext`（模型主动压缩上下文：`handover` 原样保留、`keep` 约束摘要，两者至少给一个；只在具备 compactor 的宿主即主面板会话向模型声明，独立 TUI 等无压缩器的宿主由 `visibleToolsForHost` 直接从工具列表隐藏，不再声明后才报不可用）/ `RecallContext`（检索压缩归档，读回被压缩丢掉的消息原文；只读，仅在宿主提供压缩归档时声明，主会话与子 Agent 均可用）。`TodoList` 的条目兼容模型实际会发的形状：`{title, status}`（`status` 接受 `completed`/`doing`/`完成` 等写法并归一为 `pending|in_progress|done`）、纯字符串条目、以及 `text`/`content` 当 title 别名；结果回显当前清单（`清单 1/4 完成` + 每项一行），**整批条目都没有 title 时拒绝写入并保留旧清单**（以前会静默清空并返回 `[]`，模型于是反复重试同一次空写，看起来像工具坏了）；`schema` 声明了条目结构，模型不再自行发明形状。
**联网（只读、三档模式都直接放行；explore / plan 只读子 Agent 同样可用）**：
- `WebSearch`（`query` 必填，可选 `count` 1–10、`provider`）：**复用面板「聊天设置 → 联网搜索」那一套**——同一批服务商（博查 / DeepSeek / 智谱 / Tavily / Brave / Exa）、同一份按服务商保存的 key、DeepSeek 可回落面板 DeepSeek 账户、同一个 1 小时结果缓存与同一份结果格式（`query` / `provider` / `retrievedAt` / `items[{id,index,title,url,site,publishedDate,text}]`，并标注为不可信外部资料）。**模型可主动指定来源**：`provider` 参数接受服务商 id 或模型常写的别名（`智谱`/`智谱搜索`→zhipu、`博查`→bocha、`deepseek搜索`→deepseek、`Brave Search`→brave），工具描述与 schema 会带上当前已配置的服务商与默认项，方便模型在默认服务商结果差时换一家用同一查询重试一次（空结果的提示也会列出可换的服务商）。每次调用都重读聊天设置，改设置/换 key 无需重启；未配置 key 或所选服务商缺 key 时报可操作的错误（指出「聊天设置 → 联网搜索」和已配置的服务商），不重试；空结果会提示换更具体的关键词。面板没有聊天存储（裸部署 / 测试）时不注册该工具。
- `FetchURL`（`url` 必填，纯 Java、无 key、独立 TUI 也能用）：只接受完整 http(s) URL；最多跟 10 跳重定向（逐跳校验协议）；**总超时 30 秒**（连超时 + 重定向 + 正文读取，超时看门狗会关掉卡住的流）；正文上限 5 MB；HTML 页面提取正文（保留标题，去掉 script/style/noscript/nav/footer/aside/form 等与标签，解码实体，优先 `<main>`/`<article>`/`<body>`，保留列表项与段落换行），纯文本 / Markdown / JSON / XML 原样透传；结果开头注明是「提取正文」还是「完整响应原文」、HTTP 状态、最终 URL（有重定向时写明 from）、Content-Type，并提醒引用与「不可信外部资料」；超过 12000 字符截断并注明总长度；对只靠 JavaScript 渲染的空页面、非文本内容类型、4xx/5xx、无效 URL 给出可操作的报错。
  `FetchURL` 不带目标站点登录态：需要登录的页面只会返回登录页/落地页或错误，遇到时按「登录墙」处理（用带凭据的 CLI/接口），不要当答案。
- `http_request`（纯 Java、类 curl，无 curl 二进制也能用）：`method`（GET/HEAD/OPTIONS/POST/PUT/PATCH/DELETE）、`url`（仅 http/https）、`headers`（对象）、`body`、`timeoutSeconds`（默认 30，最大 300）、`followRedirects`（默认 false）、`insecureTls`（默认 false；仅 `-k` 等价语义）。返回 JSON：`status` / `url` / `finalUrl` / `elapsedMs` / `truncated` / `headers` / `body`（经 `UntrustedContent` 净化，超 20000 字符截断）/ `meta{panelTokenAttached,untrusted}`。GET/HEAD/OPTIONS 只读放行（Plan 模式也允许），其余方法按修改动作走审批门（`ask` 弹卡，`auto_edit`/`yolo` 自动）并写审计。**面板 token 只对面板本机回环 API 基址自动附带**：当会话持有面板 API token（见下方「授权卡片」）时，只有请求的 scheme/host/port 与运行时上下文给出的 `panelApiBase` 完全一致且路径在其前缀下，才加 `Authorization: Bearer <token>`；其他任何主机（包括同机不同端口、外部域名）永不附带。token 原文不进入模型上下文、不出现在工具结果里。**重定向安全**：开启 `followRedirects` 后由工具逐跳手动跟随（上限 10 跳，拒绝非 http(s) 跳转与 HTTPS→HTTP 降级，301/302/303 非 307/308 改写为 GET）：每一跳重新判断目标是否仍精确匹配 `panelApiBase` 才附带面板 token；跨源跳转剥离原有的 `Authorization` 与 `Cookie`，自动回环自签证书的 trust-all 也只用于当前跳仍命中面板基址的请求，绝不随 302 带给外部主机。
- **网页内容净化（`UntrustedContent`）**：`WebSearch` 的标题/摘要/站点名与 `FetchURL` 的正文在进入上下文前统一清理——整段去掉 ANSI 转义（CSI/OSC，`ESC[31m` 这种不会留下 `[31m`）、NUL 等 C0/C1 控制字符（ESC/ANSI 会让终端与页面花屏）、DEL、零宽字符、bidi 嵌入/覆盖/隔离字符（`U+202A–202E`、`U+2066–2069`）、孤立代理项（换成 `U+FFFD`），`\r\n`/`\r` 归一为 `\n`，NBSP 转空格，`U+2028/2029` 转换行；并把伪工具调用标记去势（`<|DSML|…>` → `< |DSML|…>`，`<search>`/`</search>` → `< search>`/`< /search>`），保证引用网页原文时不会被误认成工具调用；普通文本（`<tag>`、`a < b`、`x > y`）不动。模型流（`OpenAiClient`/`AnthropicClient`）的文本与思考增量也过同一套清理（每个 delta 清洗，代理对/CRLF 被拆在相邻 delta 时先扣住半个字符再发，不会把 emoji 拆坏或把 `\r\n` 变成两个换行）。
- **`<search>` 伪工具调用恢复（对齐聊天 0.6.102 的教训）**：模型可能把搜索写成 `<search><query>…</query></search>`（也接受 `search_web`/`websearch` 标签与 DSML 里 `search_web`/`web_search`/`websearch` 的别名，映射到声明的 `WebSearch`）。**只有真正解析出非空 `<query>` 时才当成调用**并从正文剥掉匹配块；仅仅在正文里提到 `<search>`（没有可解析的 `<query>`）时原文一字不动，绝不再出现 0.6.102「从 `<search` 起把后面整段回答截掉」的问题。流式期间只扣住仍可能是调用的开头（`<`…`<search…>` 前缀、`<search …>` 后紧跟空白或 `<query` 的块、以及 DSML 起始标记），开标签后不是 `<query` 时立刻放行，未闭合块最多扣 2000 字符后放行，流末凡是没被识别成调用的扣留文本一律按正文补发，任何情况下不丢字。
**版本管理（优先系统 git，回退面板内置 JGit）**：`Git` 工具每次调用先探测 PATH（与 `Bash` 同一 PATH）与常见安装位置有没有可运行的 `git`（`git --version` 能跑通，结果缓存 30 秒）：有就用系统 `git`（经与 `Bash` 相同的降权子进程边界，`--no-pager`、`safe.directory=<仓库>`、`core.quotepath=false`，`GIT_TERMINAL_PROMPT=0`、SSH `BatchMode=yes`，60 秒超时并杀进程树），**没有才回退到面板内置的纯 Java JGit**（`jgit-core`，进程内、不启动子进程，极端环境/裁剪容器/BusyBox 仍可提交、推送与克隆）。`backend=auto|system|jgit` 可强制后端（`system` 找不到就报错，不悄悄降级），系统提示词已告知模型可在任意 Git 调用参数里加 `backend=jgit`/`backend=system` 验证或强制后端（缺省 `auto` 仍优先系统 git）；每条结果末尾带 `[backend: system git 2.47.3 (/usr/bin/git)]` 或 `[backend: JGit …]`，`action=which` 单独报告两个后端与本次会用哪个。`action=status|diff|log|show|ls-files|rev-parse|tag|remote|ls-remote|reflog|rev-list|merge-base|branch|init|clone|add|commit|checkout|reset|push|fetch|pull|merge|rebase|cherry-pick|stash|rm|mv|which`：`status`/`diff`/`log`/`show`/`ls-files`/`rev-parse`/`tag`/`remote`/`ls-remote`/`reflog`/`rev-list`/`merge-base`/`which` 与不带 `name`/`delete`/`set_upstream` 的 `branch`、`stash op=list` 只读（即使 `ask` 模式也直接放行，并可进入并行只读批）；`status` 在当前分支有上游跟踪时多一行 `upstream: <remote>/<branch> (ahead N, behind M)`（读本地跟踪 ref，不联网）；`ls-remote` 列出远端 refs（`remote` 默认 origin，不 fetch；JGit 仅含 core 无 SSH 传输，SSH 远端需走系统 git）；`reflog` 看本地 ref 历史（`ref` 默认 HEAD，`limit` 默认 20 上限 100）；`rev-list` 支持 `range=A..B`/单 ref 列提交（`limit` 默认 20 上限 100）、`range=A...B` 配 `left_right=true` 给左右计数（等价 `git rev-list --left-right --count`）、`contains=<commit>` 配 `ref`（默认 HEAD）回答 tip 是否包含该提交；`merge-base` 给 `ref`（默认 HEAD）与 `other`（必填）的公共祖先提交；`diff` 支持 `staged=true` 与 `stat=true`（只给各文件 `+N -M` 增删行数与汇总行，不返回整段 diff，由统一 diff 文本计算，两个后端输出一致）；`log` 支持 `limit`/`path` 与 `oneline=true`（每条一行：短哈希 日期 作者 主题，省略正文）；`show` 默认展示 HEAD 的提交详情（`commit <完整 sha>`、作者、日期、完整 message 与相对父提交的 diff，`path` 可限定 diff 范围），`ref=REV:path` 则返回该修订下文件的原文（blob）或目录条目；`ls-files` 列出索引跟踪文件（可按路径过滤）；`rev-parse` 把 ref 解析成完整 sha（附注标签会被 peel）；`tag`/`remote` 只列表不创建（`remote` 带 URL，push URL 与 fetch 不同时标 `(push)`）；**克隆**：`clone`（`url` 必填=仓库地址或本地路径，`path` 可选目标目录（缺省按 URL 末段去 `.git` 推导，必须在工作区内且为空/不存在），`branch` 可选分支/标签（标签会 detached），`depth=N` 浅克隆（系统 git 对本地路径自动转 `file://` 使 depth 生效）；克隆后 `.git` 与**工作树文件**都交还给 agent uid（上限 5000 文件），后续 Edit/Write 不受 root 属主阻挡；**分支集成**：`fetch`（`remote` 默认 origin，`--prune` 清理已删远端分支）、`pull`（`remote` 默认 origin，`branch` 可选，`rebase=true` 改用 rebase）、`merge`（`ref` 必填=分支/标签/提交，`message` 可选，`no_commit=true`/`squash=true`，`abort=true` 中止进行中的合并）、`rebase`（`ref`=要变基到的上游；进行中用 `op=continue|skip|abort`）、`cherry-pick`（`ref`=要拣选的提交）、`stash`（`op=push|list|apply|pop|drop` 默认 push，`message`、`include_untracked=true`、`index=N` 或 `stash@{N}` 默认 0）、`rm`（`path`/`paths`，`cached=true` 只取消跟踪不删文件）、`mv`（`from`/`to` 重命名跟踪文件并暂存）；这些动作冲突时返回错误并列出冲突文件与下一步（解决后 add+commit，或 rebase op=continue），`status` 会显示 `state: merge/rebase/cherry-pick in progress`；创建提交的动作（merge/rebase/cherry-pick/stash）与 commit 一样接受 `author_name`/`author_email`（缺省读仓库配置，缺失给可操作报错）；`add`/`commit`（`message` 或 `message_file` 必填：`message_file` 读取 UTF-8 文件作为提交信息、等价 `git commit -F`，与 `message` 互斥，两后端都按 whitespace 清理；`message_file` 单文件不超过 **1 MiB**、须当前 agent 身份可读，并纳入 `gitPaths` 与普通路径一样过敏感文件硬阻断（禁止把 `.env`/`auth` 凭据内容写进提交说明）；`add_all=true` 等价 `git add -A`，`author_name`/`author_email` 缺省读仓库配置，两者都没有时给出可操作的报错）/`branch`（`name` 建分支，`start_point` 指定起点，`force=true` 移动已有分支；`delete=true` 删分支、未合并需 `force=true`；`set_upstream=<remote>/<branch>` 设置跟踪；列表支持 `all=true` 含远端分支与 `contains=<commit>` 过滤）/`init` 属于修改类，`ask` 模式里修改类动作逐个审批；`auto_edit`（必要时询问）与 `yolo` 下 `checkout`/`reset`/`push` 直接执行（kimi code 的 Ask When Needed 只对内置危险命令列表询问，git 不在其中；`.git` 控制路径访问仍会询问）；计划模式只允许只读 Git 动作；仓库必须位于工作区内（`path` 只是工作区内的仓库或路径），任何 Git 动作显式点名敏感路径（`diff`/`log` 会读内容、`add` 会提交、`commit message_file` 会读文件）都与 `Read`/`Bash` 一样硬阻断；**所有传给 git 的位置参数（`ref`/`range`/`remote`/`name`/`branch`/`other`/`contains`/`path`/`from`/`to` 等）统一拒绝以 `-` 开头**（两后端一致），防 `--output=<file>` 覆写任意文件或 `--upload-pack=<cmd>` 本地起 shell 命令等 git 选项注入——尤其保护 `ls-remote`/`rev-list`/`reflog` 这类免审批、Plan 可用的只读动作；`push` 只支持本地路径/`file://` 或免密 https 远端（永不弹凭据，认证远端直接报错说明）；JGit 以进程内 root 写入的 `.git` 文件会自动交还给 agent uid，避免下一次子进程 `git` 写不进去。

**面板诊断（只读，默认放行）**：`panel_status`、`panel_self_check`、`panel_config_show`、`panel_audit_log`、`panel_logs`、`panel_diagnose_instance`、`panel_instances_list`、`panel_accounts_list`、`panel_models_list`、`panel_transcode_status`、`panel_node_status`、`panel_mc_status`。`panel_instances_list` 默认每项只给 id/路径与 instance.json 的少量字段（`filter` 按 id/名称过滤，`verbose=true` 才带原始 meta）；`panel_logs source=panel` 取最新的面板进程 `.log`（审计用的 `audit-*.jsonl` 由 `panel_audit_log` 读）。

`panel_diagnose_instance` 按「启动失败到底为什么」来查，不再只看目录与 root 属主：`instance.json` 是否存在/为空/**能否解析**（截断的配置会让实例管理器当成不存在，看起来像实例被删了）、它记录的端口**是否已被占用**（`EADDRINUSE` 是起不来最常见的原因，日志里往往只写 exited）、实际 `node --version` 与发布声明范围（dsh 用 `DshNodeRuntime.nodeRangeFor`，品牌用 `BrandNodeProfile`/`BrandNodeRequirement`，`engines.node` 或 `install.json` 的构建 Node）**是否满足**（原生模块 ABI 不匹配只会在日志里报 ERR_DLOPEN_FAILED）、以及**每个**日志文件的 error 行（按修改时间倒序，最多展示 3 个、并报出还有几个也含错误），不再是找到第一个含 error 的文件就 break。

**实例管理（B：进程内管理，需开发者密码全权限授权）**：`panel_instance_action` 支持 brand / dsh / zcode 三类实例的
`status`（只读、免 scope、任何模式放行）、`start` / `launch`、`stop`、`restart`、`repair`（目录属主移交）——在面板进程内直接调用
`BrandRuntime` / `InstanceRuntime` / `ZcodeRuntime` 等运行时对象，不经 HTTP、不需要任何 cookie/token（所以也绕过了 HTTP 自杀闸；
启停实例以本工具为准）。`start`/`stop`/`restart`/`repair` 需要 `instances:manage` scope（开发者密码全权限授权，30 分钟），并走权限门
（`ask` 弹审批卡、`auto_edit`/`yolo` 自动）与审计；`start` 对 brand/zcode 会等待就绪并返回状态，对 dsh 返回 `state=starting`。
另有 `panel_transcode_action`（`transcode` scope）、`panel_mc_action`（`mc:admin` scope），以及更细粒度的 `transcode_inspect` / `transcode_manage` 与托管运行时工具 `panel_runtime_manage`：

- `transcode_inspect`（只读、免 scope、任何模式与 Plan 模式放行）：进程内直接读 `TranscodeModule.shared()`（与网页同一个队列/runtime 实例，不经 HTTP/cookie）。`action`：`overview`、`presets`、`schema`、`files`（列媒体根目录）、`probe`（ffprobe 探测指定文件）、`preview`（预估输出参数/命令预览）、`queue`（查队列状态与作业）、`ffmpeg_runtimes`（已装/当前 ffmpeg 运行时）、`help`。
- `transcode_manage`（进程内管理；所有动作仍需 `action` 显式给出）：`enable`、`submit`（单文件或 `inputs[]` 批量提交，可带 `presetId`/`overrides`/`outputDir`，必要时自动启用功能）、`queue`（`queueAction=start|start_all|pause|resume|retry|cancel|remove|clear_finished|start_queue|pause_queue|sync_preset` 等）、`preset_save`、`tools`（`merge`/`mux`/`extract`）需要 `transcode` scope；FFmpeg 运行时动作 `ffmpeg_install`（auto/package/source/full-source/artifact/custom 模式）、`ffmpeg_select`、`ffmpeg_rollback`、`ffmpeg_cancel_install` 需要 `root:system` scope。`ffmpeg_wait`（按 `jobId` 等待安装任务结果）只读，不要求审批或受 fail-closed 拒写限制，但仍需 `transcode` scope。独立 TUI 未挂载 `TranscodeModule` 时两个工具都明确报「当前运行环境未挂载转码模块」，不会误连别的队列。
- `panel_runtime_manage`（托管运行时查询/安装/安全清理，核心策略在 `RuntimePolicy`）：`action=list`（默认；列系统 `node/npm/pnpm/java/python3` 路径与 PATH、托管 Node 各版本及占用标签、默认/lastGood 标记，以及已知 Java/Python 托管候选）与 `action=resolve`（按 `selector` 与 `needsPnpm` 解析可用运行时）只读、免 scope、免审批；`install`（`version=x.y.z` 或 `channel=22|24|26|lts|current`、`source=mirror|official`）、`uninstall`（仅精确 `x.y.z`）、`cleanup`（`keepPerMajor` 默认 2、最小 1）要求 `root:system` scope。权限模式规则：在 `yolo`（完全自动）下变更直接执行（schema 与返回文本要求模型事先用一句话向用户声明，`declaration` 参数透传给卡片与结果），其余所有模式一律返回 `ASK` 弹审批卡，且**不走 git 工作区 Write/Edit 免审批豁免**。审批卡用 `approvalPreview` 完整展示模型声明与实时计算出的占用使用者（不受单行 JSON 截断影响）。安全边界：卸载**没有 `force`**，仍被消费者解析引用、是默认选中或 `lastGood` 回滚版本时即使 `yolo` 也拒绝；只删 `runtimes/` 的规范化直接子目录（解析真实路径后再核对父目录与目录名等于版本号，防符号链接逃逸），随后清理 `NodeChannels` 记录并写审计。`cleanup` 只调 `NodeEnvironment.gc(keep)`（环境查询不可用时拒绝批量清理）；`uninstall`/`cleanup` 不支持「本会话同意」。`install` 提交面板 `TaskService` 的 `node-install` 后台任务并每 800ms 轮询、最长等 5 分钟（会话取消会同步 `tasks.cancel`；超时返回 `taskId` 提示稍后用 `list` 查询，不动系统运行时）。Plan 模式只允许 `list`/`resolve`。

**授权卡片（`/rescue` 设置与授权、左下角状态入口或管理页的开发者授权入口）**：
- **① 全权限授权（开发者密码，30 分钟）**：验证通过后授予 rescue 会话 `instances:manage` / `mc:admin` / `transcode` /
  `root:system` scope（B 及 pkg/root_file），同时为当前面板会话完成开发者提权（与设置页提权同一 `DeveloperElevation` 窗口），
  并**自动附带一张全功能面板 API token**（C：`AgentScopes.KNOWN` 全部 13 类 scope，`MintedBy.SESSION`，内部转入会话内存，不回传前端、
  不进入模型上下文）。`GET /api/rescue/sessions/{id}` 与运行时上下文只显示 scope 与剩余时间。
- **② 部分授权（只面板 API C，细粒度 scope）**：沿用面板原有规则——`/api/developer/agent-auth` 的语义不改：
  开发者守卫必须为 `instance`/`all`（否则 `agent_password_not_applicable`），且必须存在人类开发者提权窗口（`latestHumanExpiry() != null`，
  否则 `agent_password_not_elevated`）；rescue 弹窗里验证 **agent 密码**（`DeveloperAuth.openAgent`）通过后，上限取该密码在面板
  「设置 → 开发者模式 → agent 访问」里配置的 `scopes()`，用户可勾选其子集，面板内部 `mintAgentToken(..., MintedBy.PASSWORD)`
  签票并存入会话内存，token 不需要手工输入。也可在弹窗里**粘贴已有 token 或整段提示词**（解析 `Bearer <token>`，用
  `agentGrant(token)` 校验有效性/提权窗口，然后存入会话）。撤销时吊销本次内部签发的 grant 并清空会话授权。
  `http_request` 使用该 token 时仍受服务端 `AuthFilter` + `AgentScopes` 逐路由校验（没给的 scope 调就是 403）；
  来自面板 JVM 自身的请求经 `PeerIdentity` 属于「身份不明」，同一张票对 stop/delete/terminal 等致命操作仍返回 409
  `self_operation_refused`（实例启停请走 B 的 `panel_instance_action`）。
- 授权状态在左下角显示为 `运行中 · 未授权 / 实例管理已授权 / 部分授权 / 全权限`，点击打开同一张授权大卡片。

**系统环境修复（仅面板以 root 运行时注册；变更动作需 `root:system` 开发者授权；`HDSL_RESCUE_ROOT_TOOL=0/false/off/no` 可整体关闭）**：
- `pkg`（系统包管理器抽象，`PackageManager` / `PackageTool`）：从 `/etc/os-release` 与 PATH（只信任 root 属主且组/其他不可写的目录，避免被 agent 可写目录里的假 `apt-get` 劫持）探测发行版与包管理器，支持 **apt**（Debian/Ubuntu）、**apk**（Alpine）、**dnf** / **yum**（Fedora/RHEL 系）、**zypper**（openSUSE/SLES）、**pacman**（Arch）、**FreeBSD pkg**、**OpenBSD pkg_add/pkg_info**（受限动作）与 **macOS Homebrew**（brew 拒绝 root 直跑，须面板以普通桌面用户身份运行时才可用；`sources_set_mirror` 只支持 Linux/BSD 的 URL 源，不支持 brew）。动作：`detect`（发行版/管理器/版本/源文件/可用镜像）、`search`（`query`）、`info` / `status` / `verify`（`packages` 必填，`verify` 另外可用 `binaries` 解析 PATH 顺序并运行 `--version`，报告被遮蔽的副本，如面板托管的 `/opt/node/bin/node` 与 apt 装的 `/usr/bin/node`）、`update`（刷新索引）、`install` / `remove`（`packages`，apt 索引为空时自动先 `update`；安装后自动执行 verify 并提示容器可写层限制）、`sources_list`、`sources_set_mirror`（`mirror` 主机名，如 `mirrors.tuna.tsinghua.edu.cn`；只改写源文件里的 URL 主机，保留协议/路径/选项，支持 deb822 `.sources`、`.list`、apk `repositories`、dnf/zypper `.repo` 的 `baseurl=`、pacman `mirrorlist` 的 `Server =`；改写前备份到 `<workspace>/.rescue/root-backups/`，随后执行 `update` 验证，失败自动还原）。包名/查询/二进制名一律校验（拒绝 `-` 开头、空白、shell 元字符、路径分隔符），命令全部固定 argv 不走 shell，子进程只带 PATH/HOME/代理/TLS 等最小环境并加 `LC_ALL=C`、`DEBIAN_FRONTEND=noninteractive` 等非交互变量；变更操作进程内串行加锁（避免 dpkg 锁冲突）；超时默认读 60 秒、写 300 秒（最大 900），超时杀进程树，输出保留头尾并截断。只读动作（`detect`/`search`/`info`/`status`/`verify`/`sources_list`）不需要 scope，任何模式放行。
- `root_file`（root 身份的 cat / 写，`RootFileTool`）：`read`（`path` 必填，可选 `offset`/`limit`，UTF-8 文本行号输出，目录返回条目列表；拒绝二进制与 >8 MB 文件）、`write`（`path`、`content`，`mode=overwrite|append`，`createDirs`；覆盖前自动备份到 `<workspace>/.rescue/root-backups/` 并返回 diff，临时文件 + 原子 rename 替换并保留原 mode/owner，新文件 0644）、`stat`、`list_backups`、`restore`（`backup`，按侧车元数据还原原路径、权限与属主，还原前先把当前文件也备份）。路径必须是绝对路径，并经过与普通文件工具同一份硬阻断：`auth/`、`certs/`、`server.yaml`、`.env`、SSH 私钥、`users.json`/`developer.json`/`agent.json`/`launcher-settings`、`/etc/shadow`、`/etc/gshadow`、`/etc/passwd`、`/etc/sudoers`、`/etc/security/opasswd` 及符号链接目标；`/proc`、`/sys`、`/dev` 一并拒绝；写入面板自身运行中的 jar 拒绝。只读动作（`read`/`stat`/`list_backups`）不需要 scope。
- 独立 TUI 只有以 root 启动且未关闭开关时才注册这两个工具，并自动携带 `root:system`；Web Shell 打开的 TUI 以 agent uid 运行，不注册。`explore`/`plan` 只读子 Agent 不包含这两个工具，`coder` 在 root 时可用。

**磁盘应急清理（`panel_disk_cleanup`，白名单）**：磁盘写满时唯一安全的删除入口。目标固定为 `old_logs`（`<data>/logs` 下的轮转日志 `.log.xz`/`.gz`/`.1`/`.old`/`.log.N`，当前日志永不动）、`instance_logs`（各实例 `logs/` 下的轮转日志，当前 `latest.log` 永不动）、`gradle_cache`（`<data>/.gradle-home`，下次构建重建）、`pnpm_store` / `npm_cache`（下载缓存，按需重下）、`tmp` / `workspace_tmp`。**不能点名任何其他路径**：实例数据、配置、数据库、jar 都不在候选里，未知 target 直接拒绝并列出可用项。默认 `dry_run=true`：逐条列出文件名、天数、大小与每个目标的合计，不删任何东西；模型看完再带 `dry_run=false` 与同样的 `targets` 执行。`older_than_days`（默认 7）保留新文件。权限门把 dry-run 视为只读（`ask` 模式也直接放行），真删除视为修改（`ask` 弹卡、`auto_edit` 也弹卡，因为删文件不像编辑那样能 git 回退）。

## 权限与底线

- **三档模式（对齐 kimi code 的权限语义）**：`ask`（始终询问，对应 kimi 的 Always Ask：只读工具与能静态判定只读的
  Shell 命令自动放行；工作区是 git 工作树时，工作区内的 `Write`/`Edit` 也自动放行——kimi 的
  `git-cwd-write-approve`，git 能回退；其余写/执行逐个审批）/ `auto_edit`（必要时询问，对应 kimi 的 Ask When
  Needed：普通工具调用与常规命令直接执行，只有内置护栏仍会询问——`shutdown`/`reboot`/`mkfs`/`wipefs`/
  `systemctl poweroff|reboot|halt|kexec`/`init 0|6`，以及 `rm -rf` 运算符不全在
  `/tmp`、`/temp` 下时，经 `sudo`/`doas`/`env`/`command`/`exec`/`nohup`/`builtin`/`nice`/嵌套 shell `-c`/`eval`/
  `busybox`/`$(…)`/反引号解包后仍会被识别；分析不了的命令（`$CMD`、未闭合引号）在本模式放行；任何文件工具访问
  `.git` 控制路径仍会询问）/ `yolo`（完全自动，对应 kimi 的 Never Ask：所有工具审批自动处理且不再向 `AskUserQuestion`
  提问，生命线硬阻断仍生效）。
- **Windows / 裸部署跨平台护栏**：命令解析同时走 POSIX bash 与 Windows/PowerShell 两套词法通道（保留 Windows 反斜杠路径、
  识别 `Get-Content`/`Remove-Item`/`Stop-Process`/`taskkill` 等 cmdlet 与常用别名，并递归拆解 `powershell/pwsh -Command`
  与 `-EncodedCommand`、`cmd /c` 载荷），凭据文件名匹配支持通配符展开比对。硬阻断除凭据与运行中 jar 外，还覆盖杀面板进程
  （`kill`/`taskkill`/`Stop-Process`）、关机重启（含 `Stop-Computer`/`Restart-Computer`）、磁盘格式化（`Clear-Disk`/`Format-Volume`），
  以及与具体目录层级无关的**受保护目录树祖先检查**（跟踪命令行内 `cd` 并归一化 `.`/`..` 相对路径，凡递归删除目标等于或是
  工作区 data 根目录——内含 Checkpoint 回滚备份与审计日志——或运行 jar 所在目录/安装根目录的本身或祖先，均在所有模式硬阻断，
  兼容 Linux 裸部署 jar 与 data 同根、位于 `/home`、`/volume1` 等任意深度目录的场景）。
- **Windows 子进程编码与后台一致性**：PowerShell 前台与后台命令统一走 `-EncodedCommand` 包装（预置 UTF-8 输出编码与静默进度条，
  避免 CLIXML 进度噪音与中文乱码），后台 `BackgroundTasks` 复用与前台完全相同的 shell 探测与子进程环境构造（含 Windows
  `SystemRoot`/`TEMP`/`COMSPEC` 等）。
- **审批四态**：`1 同意一次` / `2 本会话同类同意`（跨回合保持） / `3 拒绝` / `4 拒绝并说明理由`（理由回注模型）。
  「本会话同意」对 `Bash` 按命令里**所有**被调用的程序记（`cd x && grep f | head` 记为
  `grep+head`，`cd` 不参与），所以批准一次 `cd ... && grep` 不会顺带批准别的 `cd ... && ...`。
  **解释器及高风险程序不参与「本会话同意」**（`bash`/`sh`/`python3`/`node`/`perl`/`ruby`/`php`/
  `ssh`/`sudo`/`env`/`xargs` 等）：审批卡不显示第 2 项、2 键不响应、后端也把 SESSION 回答降级为单次，
  下一次仍会询问。
- **跨会话持久权限规则（allow / ask / deny，`PermissionRules`）**：除单会话的「本会话同类同意」外，用户可在界面（权限规则面板）配置跨会话、跨重启生效的规则，存 `<data>/rescue/permission-rules.json`（临时文件 + 原子 move 落盘）。规则写法对齐 Kimi Code 的 `Tool` 或 `Tool(arg:*)` glob（`*` 匹配任意字符含空格与 `/`、`?` 匹配单字符，其余字符一律按字面转义；不支持嵌套括号）。**判定优先级**：生命线硬阻断 / 开发者 scope 闸门 → **匹配的 DENY** → **匹配的 ASK** → **匹配的 ALLOW** → 会话模式默认（deny 永远压过 allow，硬阻断与 scope 门在所有规则之上）。**`allow` 规则安全限制**：工具名禁止含 `*` 通配（必须点名具体工具）；`Bash` 禁止裸 `Bash(*)` 或空前缀 allow，且前缀须过 `ShellPolicy.sessionApprovalAllowed` 校验，解释器（`python3`/`bash -c` 等）/网络/提权类高风险前缀一律拒绝持久放行。审批卡新增的「始终允许」仅对可安全持久化的工具开放：Bash 只在非高风险且长度 ≤220 时存**精确命令全文**（`Bash(完整命令)`），Git 按动作存 `Git(action)`，`panel_*` 与 `Read`/`Glob`/`Grep` 按工具名存；不满足持久化条件的调用自动退化为仅「本会话同意」。子 Agent 继承父会话同一套持久规则；Bash `script` 模式按脚本哈希算 scopeKey、不提供持久/会话同意。管理接口（仅浏览器会话）：`GET /api/rescue/permission-rules`、`POST /api/rescue/permission-rules`（`{decision, pattern, reason?}`）、`DELETE /api/rescue/permission-rules`（body `{decision, pattern}`）。
- **开发者授权**：实例管理需输入开发者密码完成全权限授权（30 分钟有效），一次解锁授予
  `instances:manage`、`mc:admin`、`transcode` 与 `root:system`（用于 `pkg` / `root_file` 变更、`panel_runtime_manage` 变更与 `transcode_manage` 的 FFmpeg 运行时动作），
  并自动附带全功能面板 API token（仅对面板回环基址由 `http_request` 附带）。**权限闸每次判定都实时读取会话的
  scope**（不是回合开始时的快照）：撤销授权或 30 分钟到期后，正在跑的回合下一步调用就会被拒绝；
  `撤销本会话全部授权` 还会同时取消运行中的回合与待审批请求。
- **生命线铁律（任何模式/授权不可绕过）**：
  - 面板自身进程不可杀（PID / `$PPID` 父进程 / `pkill java` / `hdsl-web.jar` 硬阻断）；
  - 正在运行的面板 jar 不可删除/覆盖（文件工具与 shell 写操作都拦截）；**读它**（`stat`、
    `unzip -l/-t/-v/-p`、`sha256sum` 等只读检查，即便带 `2>&1` / `2>/dev/null`）是允许的诊断；
  - `auth/`、`certs/`、`server.yaml`、`.env`（`.env.example`/`.env.sample`/`.env.template` 豁免）、
    SSH 私钥、`.pem` 非公钥文件（含 `.pem.bak` 等备份后缀）、`server.yaml` 等保护文件名的 `.bak`/`.old`/`.orig`/`~` 备份后缀、`launcher-settings*.json`、**实例凭据**（`.credentials`、
    `credentials*.yaml/yml`）、`users.json`/`developer.json`/`agent.json`、`/etc` 下的
    `shadow`/`gshadow`/`passwd`/`sudoers`/`opasswd` 等敏感文件硬阻断；顶层或含凭据标记文件
    （`users.json`/`developer.json`/`agent.json`/`.env`）的真实 `auth`/`certs`/`.ssh` 凭据目录内，
    **读与写**都拒绝（普通源码包里恰好叫 `auth` 且无凭据标记的目录不因此误伤）。文件工具检查
    `path`（含 `Patch`/`JsonEdit`），`Archive`/`CopyDir` 先查 `path`/`archive`/`dest`/`source`/`sources`，
    再对源树做**写输出前的逐文件预检**（任一子文件命中 `secretMarker` 或 `AgentAccess.canRead` 不可读即整体拒绝，
    不留半包/半目录）；`Git` 额外检查 `ref` 中 `REV:path` 冒号后的仓库路径（`git show ref=HEAD:auth/users.json` 同样硬阻断）；
    shell 侧核对重定向目标、真实文件操作数，并展开字面值变量赋值与 `$PPID`、对含未加引号 `$`/反引号展开片段中的
    路径 token 做兜底扫描（拦 `cat $(echo …/.credentials.yaml)` 与 `f=…; cat "$f"`，不误伤 `grep 'auth/' src/`），
    同时按 `toRealPath` 拦截指向凭据目录或敏感文件的软链接
    （`read_logs` / `search` / `git diff` 旁路同样受各自硬阻断保护）；
  - 递归 `rm` 只在整个树级目标上硬阻断（`/`、`/*`、`~`、`/data`、`/data/*`、`/app` 等顶层目录）；
    `/data/kimi-code` 这类子目录按普通修改走审批；
  - 破坏性程序按**解析后的实际主程序**判定而非文本子串：`mkfs`/`mkfs.*`、`shutdown`/`poweroff`/
    `reboot`/`halt`、fork 炸弹字面量、`dd` 原始块设备读写（硬阻断 `if=/dev/sd*`/`if=/dev/nvme*`/`if=/dev/vd*` 等读设备，
    以及所有非无害字符设备的 `of=/dev/...` 写设备（`/dev/null`/`/dev/zero`/伪终端等豁免）与带未解析展开参数的 `dd`）、
    `usermod`/`useradd`/`userdel`/
    `groupadd`/`groupdel`/`chpasswd`/`passwd` 仅在真正作为被调用程序（含 `sudo`/`env`/`command`/`nohup`/
    `busybox` 包装、`sh -c`/`bash -c`/`eval`/`$()` 子命令解包）时硬阻断——`grep shutdown f`、
    `grep mkfs README.md`、搜索 `passwd` 字样都不再误伤；`grep` 族解析会排除搜索词（兼容 `-e`/
    `--regexp`/`--regexp=`/`-epat` 短选项簇），只对真实路径目标查凭据，`grep --regexp=x auth/users.json`
    不会漏检；`grep` 等只读命令之外的写操作标志与重定向都会纳入「是否写文件」判定；
  - 开发者守卫 `proxy` 及以上档位会同时锁住 `/rescue` 页面与**整个 `/api/rescue/*`**（含读与 SSE）；附件上传接口在面板全局 1 MiB JSON 体上限过滤器（`ApiGuardFilter`）中走显式白名单（按附件自身限制放行），不再因附件稍大就被网关层以 413 `payload too large` 拒掉；
    外部 agent Bearer 票据被 `AgentScopes.forbidden` 整体拒绝访问 `/api/rescue/*`（拿满 scope 也不行）。
  - **工作区与符号链接**：文件工具的 `ctx.resolve` 对尚不存在的目标也会解析最近已存在祖先的
    `toRealPath()` 并跟踪悬挂软链接，父目录软链接指向工作区外时连新建文件也会拒绝；面板预览接口
    `/api/rescue/file` 与目录列表同样核对真实路径与敏感标记。
  - **检查点回滚授权**：`POST /api/rescue/checkpoints/restore` 要求**浏览器会话自身的开发者提权窗口**
    或指定 `sessionId` 对应会话当前持有 `instances:manage` scope；只读的部分授权 scope、别的会话的提权
    或省略 `sessionId` 都不能解锁。恢复前再次备份当前文件，且拒绝把备份写到 `.env`/`auth` 等敏感路径，
    也拒绝软链接 checkpoint、软链接 `.orig` 与指向工作区外的软链接父目录；`root_file` 的
    `RootBackups` 备份与 `.meta` 侧车同样拒绝符号链接。
- **模型流重试**：传输层中断 / 429 / 5xx 在尚未输出任何内容时自动重试 3 次，退避按秒级指数增长
  （1s、2s、4s，封顶 30s）；端点用 `Retry-After`（秒数或 HTTP 日期）声明等待时间时优先按它等
  （封顶 120 秒，超过就结束本回合而不是静默挂十分钟）。客户端把非 2xx 抛成 `ModelHttpException`
  （带状态码与 `Retry-After`），界面提示会写明「X 秒后第 N 次重试」；4xx 请求错误（401/400/413…）
  与已经流式输出过的失败不重试。
- **彻底停止**：点击「停止」或在无弹窗/审批卡时按一次 Esc 立即取消当前回合：同时取消模型 HTTP 流、
  中断工具任务并杀前台命令进程树，停止该会话后台 Bash 与子 Agent，取消审批、提问和计划请求，清空排队消息。
  取消前已流出的半截正文与思考会写入历史，未执行的工具调用补齐取消结果；取消后不会自动消费排队消息或自动唤醒。
  界面在回合收尾期间显示「停止中…」，收到回合结束事件后恢复输入与发送；6 秒未收到结束事件会主动查询一次会话状态。
- **降权与属主**：容器里面板以 root 跑、agent 与品牌实例共用镜像的 uid（`setpriv` 降权）；
  **Bash / 后台任务 / Web Shell 终端 / 自检探针**都以该 uid 运行，**文件工具（`Read`/`Write`/`Edit`/
  `Glob`/`Grep`/`Patch`/`JsonEdit`/`Archive`/`CopyDir`）在可降权的宿主机上同样以该 uid 真实执行**：
  面板把一次文件工具调用交给 `org.hdsl.rescue.tool.AgentToolRunner` helper 子进程（前置 `setpriv`，
  JVM 启动时已是 agent uid，支持的工具白名单与上述 9 个工具一致，其它工具名在 helper 内直接拒绝），
  读写由内核按 agent 权限位放行/拒绝、新建文件从一开始就归 agent uid；调用方把会话的
  `fileStates` 指纹传给 helper 并在返回后合并回来，`Read` 后 `Edit`/`Write` 的 stale 检查与进程内一致。
  面板诊断/管理工具（`panel_*`）仍在面板进程内、以面板身份运行。没有 `setpriv`（裸部署 / BusyBox-only）
  时文件工具在面板进程内用 `AgentAccess` 按目标 agent uid 权限位判定（仅当 JVM 本身为 root 时模拟
  配置的 `HDSL_AGENT_UID`；非 root JVM 如非 1000 uid 的裸机面板或 helper 直接按真实 euid 与当前组
  集合判位，不会把自己的 0600/0700 文件误判成 uid 1000 不可访问），`Grep`/`Glob` 也跳过 agent 读不了的
  文件/目录），`Write`/`Edit` 落盘后把文件（及这次写入产生的、agent 写不进的 root 属主目录）交给
  agent uid。只有 BusyBox、没有 util-linux `setpriv` 也没有自举 `setpriv` 时：不再硬拼一个裸 `setpriv`
  （BusyBox 的 applet 不认 `--reuid`，每条命令都会 `unrecognized option` 失败），改为不降权直接运行并打
  一条 WARNING 说明 uid 隔离未生效。**此时权限闸 fail-closed**：容器里面板是 root 却无法降权时，
  修改类工具与 `pkg`/`root_file`/`panel_runtime_manage` 变更一律拒绝（只读工具仍可用，纯 Java 只读文件工具
  在进程内按 `AgentAccess` 权限位读取，不依赖外部 shell），不再只靠字符串匹配假装隔离还在；
  若面板本身是非 root 裸进程（不存在 root 子进程逃逸问题），无 `setpriv` 时文件工具按面板自身 uid 正常读写。`Privileges.asAgent` 幂等：多层都调用也只会套一次 `setpriv`（重复降权在
  非 root 身份下会 `setgroups failed`，例如应急 TUI 的 Web Shell 终端）。`panel_self_check` 与运行时
  上下文会显示面板进程身份、Agent 工作身份（uid/gid/附加组）、子进程/文件工具降权是否生效，以及
  Root 工具（`pkg` / `root_file`）是否注册与检测到的系统包管理器。
- **root 工具（`pkg` / `root_file`）的权限**：只在面板进程 uid 为 0 且 `HDSL_RESCUE_ROOT_TOOL` 未关闭时注册
  （裸部署看不到）；变更动作（`pkg update/install/remove/sources_set_mirror`、`root_file write/restore`）
  在 `ask` 与 `auto_edit` 模式下都弹审批卡（系统包与 `/etc` 改错不能像工作区那样用 git 回退），`yolo` 下
  自动放行但硬阻断仍生效（敏感文件、`/proc`、`/sys`、`/dev`、面板 jar 在所有模式下拒绝）；审批卡预览显示
  `pkg install nodejs` / `root_file write /etc/xxx` 这类摘要，`panel_audit_log` / `audit.jsonl` 记录每次
  调用的动作与结果。

## 会话与持久化

**紧急停机（E-Stop）与应急 Agent**：触发 E-Stop 时，`EmergencyStop` 装配期注册的 `onEngage` 钩子会执行
`RescueService.stopService()`：立即取消所有运行中的回合、模型流、前台/后台命令、子 Agent 与待审批/提问，
并把实例标记为停止（`enabled` 总开关不变）。冷却解除后需人工重新点「启动」才会恢复运行；停机期间守卫冻结
`/rescue` 页面与 `/api/rescue/*` 的变更请求。同一组钩子还会停掉全部 Pi 原生进程、品牌实例、ZCode 与 MC
实例，不只停 dsh。

会话存 `<data>/rescue/sessions/<id>.jsonl`（一行一个 JSON 事件），append-only，崩溃撕裂行
自动截断修复；压缩/撤销后的整文件重写先写临时文件、fsync、再原子 rename（崩溃不会留下半截会话）；
压缩时若归档写入失败则**中止压缩**（不丢弃任何消息）。回合结束时先落盘本轮消息再释放 `running` 标志，
避免下一条消息与落盘并发写入。文件编辑前自动备份到 `<workspace>/.rescue/checkpoints/`。

按需加载的工具清单持久化在 `<data>/rescue/sessions/<id>.loaded-tools`（跨轮与重启恢复，删会话一并清理）；会话级子 Agent 模型策略以 `subagent_model_policy` 事件写进 JSONL（压缩/撤回重写保留，分叉继承）。压缩归档除模型可用 `RecallContext` 检索外，用户在界面也有「查看归档上下文」只读入口（`GET /api/rescue/sessions/{id}/context-archive`，只读查看被压缩归档的原文，不改写当前上下文）。

- **思考挡位（`reasoningLevel`）**：与聊天页同一套模型能力声明（`modelCapabilities[id].reasoningMode`：
  `effort` 挡位 / `budget` 预算 / `toggle` 开关 / `forced` / `none`），输入区模型旁的 `ThinkingPicker`
  选项完全由声明决定；会话级设置，`POST /api/rescue/sessions/{id}/reasoning` 修改并持久化为一条
  `{"type":"reasoning","level":…}` 事件（`SessionStore.lastReasoningLevel` 回放），新会话可在创建请求里带
  `reasoningLevel`；切换模型保留挡位（新模型不支持时按声明忽略），压缩摘要请求用 `withoutReasoning()`
  不带思考预算；请求参数与聊天协议同规则，**方言优先用该模型实测探测保存的 `dialect`，未探测时只按模型名判定、端点 URL 不参与**（一个端点
  卖多家模型是常态：百炼同一 `aliyuncs` 域名上就有 qwen/deepseek/glm/kimi/minimax，按域名猜方言
  会静默发错字段、思考被关掉）：模型名含 `deepseek` → `reasoning_effort`（none/low/high/max
  映射，含非官方端点）、含 `qwen*/qwq*/qvq*` → 百炼 `enable_thinking` + `thinking_budget`
  （**单方言**：不再同时补 `reasoning_effort`——百炼端点明确拒绝两者并存，HTTP 400
  `'reasoning_effort' and 'thinking_budget' cannot be set simultaneously`；关闭时只发
  `enable_thinking=false`）、含 `glm` → 智谱 `thinking.type` 控开关，**GLM-5.2 及以上另发
  `reasoning_effort` 控强度**（docs.bigmodel.cn：仅 GLM-5.2+ 支持，thinking 开启时生效，默认
  max；GLM-5.3/5.4 只认 low/high/max；GLM-4.5/4.6/5 仅开关）、含 `kimi`/`moonshot` →
  **Kimi K3 系列始终开启思考、只认顶层 `reasoning_effort`（low/high/max，默认 max），不发
  `thinking`**；K2.6/K2.7 是 `thinking.type` 开关（默认 enabled，传 disabled 可关，
  platform.kimi.com 文档）；认不出的模型名（minimax/mimo 等）走通用 `reasoning_effort`（事实标准，
  兼容端点要么认识要么安全忽略），Anthropic `thinking.budget_tokens` 并抬高 `max_tokens`。
  历史教训：此前按域名判定时，`aliyuncs` 域名上的 deepseek 被错发 `enable_thinking`（该通道
  不认识、思考静默关闭，实测 11% vs 官方端点 100%）；改成模型名优先后仍留了“域名兜底”，
  而兜底同样会把 kimi/minimax 等认不出的模型错发通义字段——域名本就说明不了模型方言，
  最终彻底移除域名判定。Anthropic 协议路径同样对 Qwen 系模型下发 `thinking` 块
  （中转会翻译成扩展字段）；其它模型不受影响。OpenAI 客户端按（模型, 端点, 挡位）去重后
  在面板日志记录一次实际发出的思考字段，便于排查中转丢字段。**档位映射**：按规范阶梯
  `none < minimal < low < medium < high < xhigh < max` 找离请求档最近、且模型声明里真是存在的
  词（并列取较高档；声明外的词回退到声明列表的中位而不是最后一个，声明不保证有序）。
  **`on` 档位**（toggle 类模型菜单里的「开」，如 kimi/mimo）不是任何端点的合法 wire 值：
  qwen → 只发 `enable_thinking=true` 不设预算；deepseek → 官方默认档 `high`；认不出方言的
  模型 → 不发字段（用模型自己的默认）；原样透传成 `reasoning_effort:"on"` 必然 400。
  **思考托底（`forceThinking`，与聊天页共用同一开关，聊天设置 → 模型页可切）**：开启后
  会话/聊天没选档位时默认以 `medium` 下发（默认值改为强制思考）；档位被端点拒绝（HTTP 400）
  时降级到 `medium` 重试一次，不静默丢掉「要求思考」。
- **附件（对齐聊天页）**：`POST /api/rescue/attachments`（multipart `file`）把上传存到
  `<data>/rescue/attachments`（内容寻址 `<sha256>.<ext>` + 抽取文本 `<sha256>.txt` + `index.json`），
  类型校验、大小上限（图片 20 MB / 其它 50 MB，最多 8 个）、MIME 嗅探、拒绝可执行/SVG/HTML/宏文档、
  图片校验与 EXIF 剥离、PDF/Office/文本抽取全部复用聊天页的 `ChatAttachments`。`GET
  /api/rescue/attachments/{id}`（inline / `?download=1`，支持单区间 Range，PDF 查看器与视频差量拖动依赖
  206）与 `GET /api/rescue/attachments/{id}/text?offset&limit`（文本/文档分页）供预览栏使用。
  输入区支持选文件、拖拽、粘贴文件，粘贴超过 1800 字的长文本转成 `.txt` 附件，大图在浏览器压到最长边
  2048；附件芯片与消息里的附件都可点击在右侧栏「预览」打开（图片/音频/视频/PDF/文本分页/CSV 表格，
  与聊天页共用 `AttachmentPreview`）。**会话 JSONL 只存附件元数据**（id/name/mime/kind/size），
  不存 data URL 与抽取文本：重开/发送前由 `RescueService` 从附件库回填图片 data URL 与文本，所以会话
  文件不会因 base64 或大文档膨胀；旧会话（只有 `images`）仍按原样回放。模型请求里文档/文本附件按
  `[附件: 名称]\n<抽取文本>` 拼进用户消息（与聊天页无原生文件能力时的形态一致），图片仍以 image
  块发送，音视频保存可预览但不发给模型；上下文占用把抽取文本计入，压缩摘要也带上附件文本。

## 极限环境表现

| 缺失 | 表现 |
|---|---|
| 无 Node / npm / Python / git / rg | 不受影响，核心与工具全纯 Java |
| 无 bash / 只有 busybox | `run_command` 自动降级到 sh / busybox |
| 无外网 | 只需能连一个 OpenAI 兼容模型端点（含内网 Ollama/vLLM）；`WebSearch` 缺 key 时报可操作错误、`FetchURL` 报网络错误，其余工具照常 |
| 面板 Web 层挂了 | `java -jar hdsl-web.jar rescue` standalone 直连核心；文件/命令/git/`FetchURL` 纯 Java 照常可用，`WebSearch` 依赖面板聊天搜索设置（面板起来后才能配置使用） |
| 其他实例全部卡死 | `panel_status` / `panel_logs` / `panel_diagnose_instance` 定位（端口占用 / instance.json 损坏 / Node 版本不匹配 / 每个日志的错误行），`panel_instance_action` 修复 |
| 磁盘写满 | `panel_disk_cleanup` 先 dry-run 列出轮转日志与可重建缓存，确认后按白名单删除；实例数据与配置永不在候选里 |

> 外部本机 CLI / 子代理的无头调用通道（`/api/rescue-ext/*`、独立内存 token 与权限边界）见 [rescue-ext.md](rescue-ext.md)。
