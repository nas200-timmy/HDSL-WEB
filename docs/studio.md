# HDSL Studio 设计稿

> 自托管、中文优先的 AI 美术生产台：**Agent 驱动**——通用大模型编排图像/视频/音频生成，
> 产物自动进素材库，每个产物都带着完整配方。
>
> 状态：契约文档。**Studio 已经是面板的一页**（`/studio/<id>`），不再是独立应用。
> 本文定的是边界、接口与实现约束，不是原型图。

---

## 0. 定位与边界

**是**：面板里的一个功能页 + 一个纯 API 后端进程。
页面在面板 SPA（`HDSL-WEB/web/src/studio/`），进程只提供 REST/SSE
（`studio.jar`，由面板按品牌实例启停）。

**不是**：

- ❌ 不是独立部署的 Web 应用——没有自己的 SPA、登录页、主题、导航壳
- ❌ 不是节点图工作台——画布与编辑自己写，规模见 §13
- ❌ 不接第三方前端——只接 API

**目标用户**：需要一个 agent、顺手生成图片/视频的人——说一句想法，出图/出视频，
产物自动归档。**不追求重度音视频生产**：工作流、批量、精细控参留给面板里的
ComfyUI；Studio 只把它的 loopback 地址接成供应商（§4.6），重活落在 ComfyUI 上。

### 0.1 三条边界（写死）

1. **界面只有面板这一份**。Studio 自己的 React SPA 已删除；聊天、素材、队列、设置
   全部是面板 SPA 的页面，复用面板的 token、组件与聊天布局。
2. **进程只出接口**。`studio.jar` 不提供页面（根路径 404）。浏览器能到达的
   非 `/api` 路径，由面板 302 回 `/studio/<id>`。
3. **每个产物必须有完整 provenance**。没有"什么模型/什么参数/哪个种子"，
   素材库会退化成一堆无法复现的死图。

### 0.2 Agent 是一等公民（三层）

1. **Studio 自己就是 agent**：内置 AgentLoop，用面板账户里的语言模型
   （DeepSeek / 千问 / GLM / 任意 OpenAI 兼容服务）把"做一套咖啡店开业海报"
   拆成：提示词装配 → 生成 → 挑选 → 改图 → 归档。
   非 agent 的"快速生成"和 agent 走**同一套** JobEngine 与素材逻辑。
2. **面板上的 agent 实例能驱动它**：`/api/mcp` 暴露受控工具子集，
   Kimi Code、dsh 等实例在终端里直接出图、检索素材——产物照样带配方入库。
3. **Studio 的 agent 也能吃外部工具**：MCP client（联网搜索、读文件等），
   以及**面板里运行中的 ComfyUI**（工作流控制，见 §4.6）。CLI 代打已移除，
   不把其他 agent 实例注册成工具。

**约束**：agent 调用花钱工具必过**审批门**（§4.4）与**预算**（§8）。
自托管要证明"一句话到交付"，同时证明"失控刹得住"。

### 0.3 与面板的分工（重要）

| 维度 | 面板负责 | Studio 负责 |
|---|---|---|
| 身份 | 登录、会话、开发者守卫（`scope=all` 时连读都要提权） | 不再有自己的登录页；managed 下只认 loopback + 启动令牌 |
| 语言模型账户 | **单一事实来源**：账户列表、key、base_url、默认模型 | 启动时继承面板账户（内存态，不落盘），用它们编排 |
| 媒体供应商 key | **单一事实来源**：图片/视频供应商目录、key 池、base_url
（`/api/media/*`） | 启动时继承；只保留调用实现与 standalone 本地回退 |
| TLS | 面板终止 TLS（ACME / 上传证书） | managed 下不关心 TLS；独立后端调试时可自签 |
| 端口与入口 | 分配端口、反代 `/i/<id>/api/*`、给出打开地址 `/studio/<id>` | 只听 `127.0.0.1:<port>` |
| 实例生命周期 | 安装、启动、停止、升级、日志 | 进程内优雅退出（SIGTERM：取消队列、落盘、关库） |
| 数据目录 | 创建并挂载实例目录 | 只在 `<instance>/home/data` 里读写 |

> 一句话：**面板是宿主，Studio 是它的一件工具**。防这防那的独立体系（自有登录、
> 自有 origin、自有证书）已经全部拿掉。

---

## 1. 部署与实例形态

### 1.1 唯一的用户可见形态

```
面板 /studio/<id>  ──(同源)──►  /i/<id>/api/*  ──►  studio.jar（127.0.0.1:<port>）
       │                                              │
       └── 面板 SPA 渲染页面                            └── 纯 Java H2 + 内容寻址素材库
```

- 用户从实例列表点「打开」→ 面板给出 `/studio/<id>`（不再给 `/i/<id>/`）。
- 浏览器打开 `/i/<id>/` 的**非 API** 路径 → 302 回 `/studio/<id>`。
- `/i/<id>/api/*` 继续反代给页面用：剥前缀、`Host` 透传、注入 `X-Studio-Token`。
- **不做**任何 HTML/JS 改写——Studio 没有页面可改写。

### 1.2 进程契约（面板视角）

| 方向 | 内容 |
|---|---|
| 启动 | `java -jar studio.jar --port <p> --data <dir> --mode managed --launch-token <t>`；另注入 `HDSL_PANEL_URL` 与 `HDSL_STUDIO_INSTANCE` 供账户继承 |
| 就绪 | `GET /api/health` → `{status, version, uptimeMs}` |
| 自述 | `GET /api/manifest` → 版本、能力集、审批阈值、供应商是否已配置 |
| 请求 | 面板反代到 `127.0.0.1:<p>`，剥 `/i/<id>` 前缀，注入 `X-Studio-Token` |
| 停止 | `SIGTERM`；进程取消队列、落盘、关库后退出 |
| 日志 | stdout（面板收集），同时落 `<data>/logs/` |

managed 模式的两道校验（替换掉原来的本地登录）：

1. 请求必须来自 loopback（面板反代在同机）
2. 必须带面板启动时传入的 `--launch-token`（请求头 `X-Studio-Token`）

> 令牌只存在进程环境与内存里，不落盘、不进日志。端口万一被暴露，
> loopback 判断会失效，令牌是第二道。

### 1.3 数据布局

每个实例一份，完全隔离：

```
<data>/brands/studio/instances/<id>/
├── home/data/
│   ├── studio.mv.db         # 纯 Java H2：会话 / 消息 / job / asset / board / usage / audit
│   ├── studio.db            # 升级前的旧 SQLite 文件（首次启动自动迁移后原样保留作备份）
│   ├── assets/              # 内容寻址的产物与缩略图
│   ├── keys/master.key      # 媒体供应商 key 的主密钥（0600）
│   ├── catalog/             # models.dev 缓存
│   ├── appearance/          # 页面上传的背景图（面板页读取）
│   └── logs/
└── instance.json
```

备份 = 拷走这一个目录；迁移 = 移动目录。

### 1.4 独立后端（只用于调试）

```bash
java -jar studio.jar --port 3080 --data ~/.hdsl-studio
```

没有界面，只有接口；保留本地账号 + 自签 TLS 只为了用 curl/测试脚本。
**它不是产品形态**，界面永远在面板里。

---

## 2. 功能对标（保留结论，压缩）

对标的目的只有一个：确定**必须有的原语**，不是抄界面。

### 2.1 即梦 / 通义万相

文/图生图、局部重绘、扩图、消除、抠图；智能画布；首尾帧、对口型、运镜；
批量队列；**中文文字渲染**；**灵感扩写**；音频是一条完整链路（TTS/音效/配乐/驱动）。

→ 护城河在**画布与编辑原语**，不在模型。P0 只做"上传图 + 最小 mask"的局部重绘与扩图；
文字渲染进 `ModelSpec` 能力标签；灵感扩写 = `prompt.enhance`。

### 2.2 可灵

单次 30 秒；参考图/视频/主体带**角色**（图 ≤10、视频 ≤5、主体 ≤7、音色）；
多关键帧、口型、白模/深度输入。

→ 参考必须有 `reference(role, weight, sort)`；只存一个 `parent_asset_id`
做不出角色一致性。

### 2.3 Midjourney

Moodboard（风格代码）、Personalization、omni-reference、**Draft Mode**、
统一编辑器（reframe/repaint/vary/pan/zoom）。

→ 风格档案与角色卡是一等实体；草稿/正式两档是省钱的关键 UX。

### 2.4 Recraft

风格锁定 + 品牌色板；一整套一致素材；长文本渲染；API + MCP 双接入。

→ 项目级"品牌包"（色板 + 风格 + 参考图组）是商用交付的入场券。

### 2.5 LiblibAI / 星流 Agent

一句话需求 → 拆解 → 生成 → 局部修改 → 排版 → 视频 → 配音配乐字幕 → 导出。

→ 对应物 = AgentLoop + 审批门 + 场景模板；社区不做（§13）。

### 2.6 ComfyUI（开源工作台的生产接口）

`POST /prompt` → `{prompt_id, number}`；`GET /history/{id}`；`GET /queue`；`WS /ws`；
**PNG 内嵌 workflow：图片即配方**。

→ 提交即回队列位置；校验错误带定位；结果与队列查询分离；
导入外部图必须尝试解析内嵌参数回填配方。

### 2.7 fal.ai Queue

`POST queue.fal.run/<endpoint>` → `request_id`；status/result 分离；cancel；webhook。

→ 回调必然重复，必须有去重表，否则重复出图、重复扣费。

### 2.8 Replicate

异步默认；model 与 version 分离；input/output schema 可查；svix 签名（300 秒容差）。

→ 表单从 schema 生成。

### 2.9 InvokeAI

`queue_enqueue_batch / list / status / cancel / clear / resume`；boards；
gallery 搜索/收藏/过滤；分层非破坏画布。

→ 必须：board（一张图可进多个板）、批量入队原子、队列可 resume。
→ 警示：被 Adobe 收编后托管版关停——**不依赖任何单一供应商**。

### 2.10 Cherry Studio / LobeChat

多供应商对话、提示词模板、MCP 工具是桌面客户端标配。

→ agent 必须能吃 MCP；提示词库进 P1。

### 2.11 Eagle（素材管理及格线）

剪贴板/拖拽采集；标签 + 文件夹 + 智能文件夹；颜色搜索；以图搜图；评分；批量。

→ 入库对标：粘贴/拖拽/批量导入、主色筛选、评分、智能板、批量操作、回收站、pHash。

### 2.12 生产安全链路

```
Client → 认证/风控 → 输入审核 → 提示词装配 → 模型/工具调用
       → 输出审核 → 拦截/复核 → 审计 → 样本回流
```

→ 审核是流水线的**两个固定阶段**，不是一个接口；每次落审计。
上传的外部图同样过输入审核。

### 2.13 合规标识

《人工智能生成合成内容标识办法》：显式标识（水印/文字）+ 隐式标识（元数据）。

→ 导出默认写元数据标识；`asset.marked_ai` 记录状态，审计可查。

---

## 3. 架构

```
面板 SPA  /studio/<id>            （web/src/studio/：创作 / 素材 / 风格 / 队列 / 设置）
  │  /i/<id>/api/*（面板反代，注入 X-Studio-Token）
Studio jar（Java 21 + Jetty 12，单进程，虚拟线程）
  ChatService ─► AgentLoop ─► ToolRegistry ─► JobEngine ─► Provider SPI
                     │            │              │
                     │            │              └─► ArtifactStore（内容寻址）
                     │            ├─► McpClient（外部工具进循环）
                     │            └─► ComfyUiWorkflowTool（ComfyUI 节点图，§4.6）
                     └─► LlmProvider（OpenAI 兼容编排层）
  McpServer ◄── 面板里的 agent 实例经反代驱动
纯 Java H2（元数据）+ 内容寻址文件库（产物/缩略图）
```

`JobEngine` 独立于 Agent：快速生成与 agent 走同一套任务与素材逻辑。
`LlmProvider` 不只是聊天后端，更是生成的**编排层**。

---

## 4. SPI

### 4.1 媒体供应商

```java
public interface MediaProvider {
    String id();
    Set<Capability> capabilities();
        // 图像: T2I I2I INPAINT OUTPAINT MATTING ERASE RELIGHT UPSCALE
        // 视频: T2V I2V FLF2V V2V
        // 音频: TTS MUSIC SFX A2V
    List<ModelSpec> models();
    Price estimate(GenerateRequest r);      // 生成前必须能报价
    JobHandle submit(GenerateRequest r);    // 同步供应商也包成异步
}

public record ModelSpec(String id, String version,
                        JsonObject inputSchema,   // 用它渲染表单
                        JsonObject outputSchema,
                        Pricing pricing, Limits limits,
                        boolean supportsChinesePrompt,
                        boolean chineseTextRender,   // 「能写字」
                        @Nullable Instant deprecatedAt) {}

public interface JobHandle {
    String externalId();
    JobState poll();
    List<Artifact> collect();
}
```

已接入：`placeholder`（无 key 演示）、`siliconflow`（Kolors/FLUX）、`fal`
（kling T2V/I2V、flux）、`qianwen`（千问订阅媒体）、`qianwen-paid`（千问按量媒体）、
`wan`（万相 `wan-sk.` 独立 AccessKey）、`bailian`（DashScope 图片）、
`minimax-image` / `minimax`、`comfyui`（面板里跑的节点工作台）。

> **按来源管理**：设置 → 模型服务按「厂商 → 独立来源」展开，语言账户（订阅 / 按量）
> 与每个媒体供应商各自独立。媒体源可保存独立 key，或通过
> `PUT /api/media/providers/{id}/binding`（持久化在 `mediaProviderBindings`）显式绑定
> 一个面板账户；未绑定时按厂商前缀取第一个匹配账户（确定性，不再后写覆盖）。
> `wan-sk.` 开头的万相 AccessKey 只流向 `wan`，不会误继承给百炼/千问；MiniMax 视频
> 只从非 Coding Plan 账户继承。模型列表提供「全部 / 大语言模型 / 生图·视频」主切换
> 及「语言 / 图片 / 视频 / 语音」细分筛选。素材网格缩略图固定 1:1 裁剪（长截图不撑高行）。

> `qianwen` 直接用千问 AI 平台 / Token Plan 的 API Key：
> **视频**走 `POST /services/aigc/video-generation/video-synthesis`（`X-DashScope-Async: enable`）
> 建任务、`GET /tasks/{id}` 轮询，`wan3.0-video` / wan2.7 / 2.6 / 2.5 都可选；
> **图片**走同步接口 `POST /services/aigc/multimodal-generation/generation`
> （`qwen-image-3.0-pro` / `wan2.7-image`），**不能带异步头**——Token Plan 网关会以
> `current user api does not support asynchronous calls` 拒绝。
> 首帧/尾帧以 base64 data URL 内联，素材不必公开可访问；**不再安装 npm 的 wan-cli**。
> 面板里的 Token Plan 账户会被自动接成该供应商的媒体 key（视频/图片都走订阅额度）。

#### 密钥池与路由

- 每供应商**多 key**：轮询 + 单 key 限速 + 余额缓存；`base_url` 可覆盖
- 同 capability **多供应商路由**：主失败自动切次
- 供应商健康：成功率 / 延迟 / 队列长度，后台定时探

**媒体 key 由面板统一持有**（`launcher-settings.json` 的 `mediaProviderKeys`，
只回显尾号；设置页 `/api/media/*` 增删）。Studio 在 managed 模式下通过启动交接
拿到 key，`provider_key` 只在 standalone / 老面板时作为本地回退与迁移来源——见 §0.3。

### 4.2 语言模型

支持两种线协议：**OpenAI 兼容** `/chat/completions` 与 **Anthropic Messages**
`/messages`。Profile 是 base_url + model id + 协议/鉴权/路径的组合；面板交接里
带 `protocol`、`authStyle`、`chatPath`、`modelsPath`，Studio 不再用 OpenAI 的路径
去猜 Anthropic 账户。

**账户来源**：managed 启动时继承面板账户。

1. 面板启动 Studio 时，把账户与运行中的 ComfyUI 实例（含 loopback 端口）序列化成一段 JSON，
   **写进子进程的 stdin 后立即关闭**（`HDSL_STUDIO_HANDOFF=1`）；
2. Studio 启动时读一次 stdin，把账户注册成 `panel:<id>` 的内存 profile，
   `LlmService` 优先解析它们；**不走网络、不落盘、不进环境变量、不进日志**；
3. 媒体供应商 key 也在这段 JSON 的 `mediaProviders` 里下发（面板按服务组解析：
   Token Plan → 视频，百炼 → 图片，MiniMax 同一 key 接图片与视频）；Studio
   生成时先问面板，面板没有该供应商才回退本地 `provider_key`；
4. 只有老面板（没有交接）才回退到 loopback 请求
   `/internal/studio/accounts`；该兜底用 `HttpsURLConnection` 并只对这一次请求
   关闭主机名校验（面板证书签给域名，而连接地址是 127.0.0.1）。

> 威胁模型：能读到 Studio 进程环境/参数的同一 uid 进程可以拿到启动令牌，从而取到
> 账户；这与"把 key 交给 Studio 进程"是同一级别的信任。单用户自托管接受这一点；
> 多租户部署应改为面板侧代理 LLM 请求，key 不出面板。

聊天路径与生成路径共用同一份模型思考配置（`reasoning_effort` / 厂商方言与能力标签
`vision` / `reasoning` / `tool_call`，Anthropic 协议按 `ReasoningParams` 转 `thinking` 参数，
限流 429 按 `Retry-After` 退避，HTTP 错误原样呈现不被吞成「没回复」）。能力来自面板交接；当 `source=unknown` 时，Studio
不会默认「没有视觉」，而是在使用该模型前调用 `/internal/studio/vision-probe`，
复用聊天里的「发图读数字」探针实测一次。面板已经给出 true/false（包括聊天里测过的
`source=probe`）时直接采用，不重复花钱。

Anthropic 适配只在 `LlmService` 边界转换：AgentLoop 内部始终是 OpenAI 的工具形状，
发请求时转成 `tool_use` / `tool_result`，流式响应里的 `content_block_delta` /
`tool_use` 再转回来；鉴权支持 `x-api-key`（Claude，带 `anthropic-version`）与
`Bearer`（兼容网关）。

工具轮次（assistant 的 `tool_calls` + 对应 tool 结果）会随最终正文一起落库
（`message.tool_history_json`，v12），`loadHistory` 按时间顺序回放：跨轮不再
「模型不记得调用过什么」，严格网关也不会因为只有 tool 结果没有调用而 400。
配对先按 id，id 对不上（有的网关把 `tool_call.id` 流成空串）就按顺序配，实在
没有才补 `tool result missing`——只按 id 配会把每一次调用都报成没结果。

流式期间这条 assistant 行每 ~800ms（以及每个工具结果到达时）更新一次，详情接口
回 `streaming:true`：刷新页面能看到已经流出的部分并继续跟着长，而不是等整轮
结束才出现。工具轮次不设上限：模型不再下发工具就自然结束，重复同一个调用由
工具层的 `duplicate_call` 拒掉。

### 4.3 Agent 工具

| 工具 | 作用 | 花钱 |
|---|---|---|
| `prompt_enhance` | 中文口语 → 结构化提示词 | 否 |
| `image_generate` | 生成 / 改图；`provider`/`model` 可显式指定，缺省用会话选中的媒体模型 | ✅ |
| `video_generate` | 单条视频（T2V / 首帧 / 尾帧）；`duration`/`size`/`quality`/`references`/`seed` | ✅✅ |
| `storyboard_plan` | 需求 → 分镜 → 逐镜生成；支持显式逐镜脚本与逐镜/整批时长 | ✅✅ |
| `media_model` | 读/写会话默认媒体模型（`action=get\|set`），切换后输入条同步 | 否 |
| `job_status` | 按 `jobId`/`batchId` 查状态、进度、估价/实付、错误与产物 | 否 |
| `estimate` | 提交前 dry-run 估价，不建任务、不扣费 | 否 |
| `web_search` | 联网搜索：`query` + 可选 `count`/`recency`，走面板同一搜索服务与 key | 按搜索服务计费 |
| `style_apply` / `character_apply` | 按名称/id/别名取风格档案或角色卡，合并片段并返回 references（style/subject） | 否 |
| `style_create` | 创建风格档案：positive/negative 片段 + 可选参考图 + 默认尺寸/档位 | 否 |
| `character_create` | 创建角色卡：素材图作 subject 参考（可选，无图也可先建文字卡） | 否 |
| `asset_search` / `asset_view` | 检索；看图（有视觉能力时附缩略图，否则声明看不到） | 否 |
| `shell_exec` | 在实例 workspace 执行命令（默认关闭；off / 首词白名单 / 全部放行；离开 workspace 默认要授权） | 否 |
| MCP 外部工具 | 联网搜索、读文件…… | 视工具声明 |
| `comfyui_workflow`（§4.6） | 查 ComfyUI 节点/模型，提交 API/UI 工作流并轮询产物 | 否（本地） |

#### 工作区沙箱

`shell_exec` 默认受工作区边界约束（设置 → Agent 权限 → 工作区沙箱）：

- `workspace`（默认）：命令在工作目录内直接执行；出现绝对路径、`..` 穿越、
  `~其他用户`、`--flag=/abs`、引号里动态代码的绝对路径时，执行前弹授权。
  `/dev/null`、`/dev/stdout`、`/dev/stderr` 这类无害设备不拦。
- `all`（完全权限，不再管理）：不再检查工作区边界，但 shell 模式、白名单和
  命令审批仍然生效。

授权卡对越界命令给两种放行：**仅本次允许**，或 **全部允许**（把
`agent.shell.sandbox` 持久化成 `all`，以后不再管理）。拒绝理由会作为工具结果
回给模型。

这是**策略边界**而不是内核级隔离：拼接出来的路径仍可能绕过，真正不可信的环境
应把 workspace 放在权限受限的账号/容器里。

**输出与超时**：结果只回传前 **20,000** 字节（超出时 `truncated=true`），但读取线程持续排空管道到
EOF——若在 20 KB 处提前关流，正常的大输出命令（如目录项很多的 `ls`）会被管道写死成 `SIGPIPE`
（exit 141）并被误报失败。超时触发时连同命令的子进程树一起强杀。

**内置风格预设**（`builtin=true`，随 v10 迁移播种；可停用、可改内容，不可删除）：
「二次元设定板」（三视图 + 8 表情 + 4 服装 + 7 道具的横版设定板，1:1 像素、
补全推定）、「官方立绘」（全身、赛璐璐、纯色背景）、「Q 版」（二头身、厚涂
高光）、「角色卡锚定」（以参考图主体为锚，只换姿势/场景）。每条都带中文
positive/negative 与建议尺寸。用户可直接用「预设名/角色名」点名，agent 先
`style_apply`/`character_apply` 取回片段与参考图，再交给生成工具。没有现成
档案时，agent 可用 `style_create` 沉淀画风、`character_create` 建角色卡
（无参考图也能先建文字卡，之后补 subject 图）。

工具名用下划线（OpenAI 工具名禁点号）。

生成工具共用参数（写进每个 job 的 `request_json`，并随 `GenerateRequest`
传给供应商）：

| 参数 | 说明 |
|---|---|
| `provider` / `model` | 必须成对出现；都不填才沿用会话 `media_provider`/`media_model` |
| `duration` / `durationSeconds` | 视频秒数；storyboard 是单镜秒数 |
| `totalDuration` | storyboard 整批总秒数，按镜头均分，返回实际求和值 |
| `size` / `quality` | `size` 如 `1024x1024`/`1280x720`；`quality=draft\|final` |
| `negativePrompt` | 负面词，透传供应商 `negative_prompt`（兼容 `negative`） |
| `references` | `[{assetId, role: first\|subject}]`；同时写 `reference` 表与 `request_json` |
| `seed` | 种子；不填/`-1` 随机 |

模型类型必须与任务一致：`image_generate` 只收图片模型，`video_generate` 只收视频模型，
`storyboard_plan` 按模型类型逐镜出图/出视频；不匹配返回 `invalid_params` 且不建任务。
工具返回 `resolvedProvider`/`resolvedModel` 表示实际采用的模型。

### 4.4 审批门（agent 花钱的刹车）

- 单次估价 > `agentApproveAboveCents`（默认 ¥1）**或**当日累计 > `agentDailyCapCents`
  → job 进 `AWAITING_APPROVAL`，页面出**审批卡**（做什么 / 几张 / 多少钱 / 配方摘要）
- 卡片四选项：批准一次 / 本会话批准 / 拒绝 / 拒绝并说明
- 人手点的"快速生成"只过预算检查，不过审批门——**门拦的是自动化，不是人**
- 每次判断落 `audit`

审批卡在**面板页**的对话流里渲染（`approval` 事件），不在旧 SPA 里。

### 4.5 MCP 双向

- **出**：`/api/mcp`（JSON-RPC 2.0）——把受控工具子集暴露给面板里的 agent 实例；
  走同一 managed 门禁、审批门与预算
- **进**：MCP client——外部工具进 `ToolRegistry`；声明"是否花钱"决定过不过审批门

### 4.6 ComfyUI 工作流（面板生态独有）

面板里运行的 ComfyUI 是 Studio 的重活后端，也是 agent 能亲自编排的节点图：

- **自动绑定供应商**：Studio 启动时从面板 stdin 交接里取运行中的 ComfyUI 实例，
  把它的 `127.0.0.1:<port>` 写成 `comfyui` 供应商的 base_url（只维护 label 为
  「面板实例」的那一条，用户自己配过的地址不动）。"重度出图/工作流"由 ComfyUI
  承担，Studio 只负责发起与归档。
- **agent 工具 `comfyui_workflow`**：
  - `action=object_info`：读 `/object_info`，按节点名过滤，返回精简的必填/可选
    输入、输出槽位和 COMBO 枚举（checkpoint / lora / vae 等模型文件名）；
  - `action=submit`：接受 API 格式 `{"节点id":{"class_type","inputs"}}`，也接受
    ComfyUI 导出的 UI 格式 `{"nodes","links"}`（按 object_info 补 widget 名并转
    成 API 格式）。提交前校验节点类型、必填输入、连线目标与输出槽位、循环依赖；
    通过后 POST `/prompt` 拿 `prompt_id`，轮询 `/history/{prompt_id}` 解析产物；
  - `action=history`：轮询超时后用同一个 `prompt_id` 继续查，避免重复提交。
- 工具说明内置文生图与图生视频两套工作流示例，要求 agent 先查 object_info，
  不凭空猜节点类型和模型文件名。

同伴发现**只走面板启动时的 stdin 交接**（`/internal/studio/peers` 也只回
ComfyUI）；浏览器不再有 `/api/studio/peers`。CLI 代打（Kimi Code / OpenCode /
Claude Web）已移除：旧实例数据保留，但不再展示、不再下发给 Studio。

---

## 5. 数据模型

```sql
project(id, name, created_at, cover_asset_id)
board(id, project_id, name, kind,            -- normal | smart
      rule_json,                              -- smart：保存的搜索规则
      created_at)
board_asset(board_id, asset_id)               -- 多对多（smart 板不落此表）

conversation(id, project_id, title, created_at, updated_at,
             llm_service, llm_model, media_provider, media_model, reasoning_effort)
message(id, conversation_id, role, content, reasoning, tool_calls_json, created_at,
        attachments_json, tool_history_json, row_seq)

job(id, project_id, owner_id, kind, provider, model, request_json,
    state, progress, queue_position,
    cost_estimate, cost_actual, error_code, error_message,
    client_request_id,                        -- 幂等键
    approved_by, approved_at,
    created_at, started_at, finished_at)

reference(id, job_id, asset_id, role, weight, sort)
    -- role: subject | style | motion | camera | audio | first | last

asset(id, project_id, job_id, owner_id,
      kind, sha256, phash, path, thumb_path, mime,
      width, height, duration_ms, dominant_color,
      prompt, negative_prompt, model, provider, seed, params_json,
      parent_asset_id, source, rating, nsfw, marked_ai,
      tags_json, favorite,
      created_at, deleted_at)                 -- deleted_at 即回收站

style_profile(id, project_id, name, description,
              prompt_fragment, negative_fragment,
              refs_json,                -- [{assetId, role: style|subject}]
              params_override_json, aliases_json, appearance,
              default_size, default_quality, enabled, builtin, created_at)
character(id, project_id, name, description,
          prompt_fragment, negative_fragment,
          refs_json,                   -- 角色卡 references 固定 role=subject
          params_override_json, aliases_json, appearance,
          default_size, default_quality, enabled, builtin, created_at)
prompt_template(id, scene, name, body, builtin, created_at)

provider_key(id, provider, label, key_enc, key_tail, base_url,
             priority, balance_cache, status, created_at)   -- 本地回退/迁移（§4.1）
llm_key / llm_service(...)                     -- 过渡期：§4.2 目标后只剩 base_url+model
usage(id, owner_id, provider, model, kind, units, unit_price, amount, created_at)
audit(id, owner_id, action, subject, detail_json, ip, created_at)
webhook_event(request_id, kind, attempt, received_at)
```

**存储引擎与迁移（v0.7.30 起）**：Studio 元数据只使用纯 Java H2 文件
`home/data/studio.mv.db`（连接参数 `MODE=LEGACY;DATABASE_TO_UPPER=FALSE;NON_KEYWORDS=KEY,VALUE,USER,USAGE`），
运行时不再加载 `sqlite-jdbc` 或任何数据库 native 库（无 `noexec` tmpdir、musl 或未知架构限制）。
schema 版本号记录在内置表 `studio_meta` 的 `user_version` 行（替代原 SQLite `PRAGMA user_version`，
当前目标版本 **13**）；时间戳与计数列一律用 **`BIGINT`**（H2 `INTEGER` 仅 32 位装不下毫秒时间戳）；
`asset`/`message`/`job` 有自增列 `row_seq`（v13 加入）替代 SQLite `rowid` 维持插入顺序；upsert 在
`writeLock` 内用「先 `UPDATE` 再 `INSERT`」实现，`INSERT OR IGNORE` 改为逐行插入并捕获唯一约束冲突跳过，
`COLLATE NOCASE` 改为 `LOWER(...) = LOWER(...)`；`Db.backupTo` 用 H2 `SCRIPT TO` 生成一致备份快照。
首次启动若 `studio.mv.db` 不存在而旧 `studio.db`（可带未 checkpoint 的 `studio.db-wal`）存在，会用纯 Java
`SqliteLegacyReader` 读取（含 B-Tree/溢出页与 WAL 校验和已提交帧回放）导入临时 H2 再原子改名为 `studio.mv.db`，
原 `studio.db` 保持字节不变作备份。

五个关键点：

1. **`sha256` 内容寻址**：同图只存一份；`phash` 支撑相似检索
2. **`parent_asset_id`**：血缘可回溯
3. **`params_json` 原样保存**：同配方重跑 / 只改 seed 重抽；导入图解析回填
4. **`usage` 独立记账**：知道钱花在哪家、哪个模型
5. **board 分 normal/smart**：智能文件夹 = 保存的搜索规则

---

## 6. 接口契约

Studio 的接口都挂在实例挂载点下（面板反代）：

```http
/i/<instanceId>/api/…
```

面板页通过 `apiUrl()` 拼这个前缀；面板再剥掉 `/i/<id>` 转发给进程。

| 方法 | 路径（`/api` 之后） | 说明 |
|---|---|---|
| `GET` | `chat/conversations` | 会话列表 |
| `POST` | `chat/conversations` | 新建空会话 |
| `GET` | `chat/conversations/{id}` | 会话详情 + 消息（含 `reasoning`、`toolCalls`、`pendingApprovals`） |
| `POST` | `chat/conversations/{id}/media` | 更新会话默认媒体模型（`provider`+`model`），输入条回读 |
| `POST` | `chat/conversations/{id}/search` | 会话级联网搜索开关：`{enabled:boolean}`，落库并随会话恢复 |
| `POST` | `chat/conversations/{id}/rename` | 重命名会话（`title`） |
| `POST` | `chat/conversations/{id}/truncate` | 截断消息：`{keepMessages:n}` 或 `{messageId}`，删消息并更新会话 `updated_at` |
| `POST` | `chat/conversations/{id}/fork` | 从 `{messageId}` 分叉：复制该消息及之前所有消息到新会话，标题加「· 分叉」 |
| `DELETE` | `chat/conversations/{id}` | 删除会话（素材不动） |
| `POST` | `chat` | SSE：`meta` / `reasoning` / `tool_start` / `tool` / `approval` / `delta` / `done` / `error`；`regenerate:true` 复用最后一条 user，不重复落库 |
| `POST` | `jobs` | 直接建任务（须带 `clientRequestId`） |
| `GET` | `jobs`、`jobs/{id}` | 队列与状态（含 `queuePosition`） |
| `POST` | `jobs/{id}/cancel` | 取消 |
| `DELETE` | `jobs/{id}` | 删除终态任务（运行中返回 400 `job_not_terminal`，先取消）；素材保留 |
| `POST` | `jobs/purge` | 批量清理终态任务：`{states:[…]}` 或 `{ids:[…]}`，返回 `{deleted:n}` |
| `POST` | `jobs/{id}/approve`、`reject` | 审批门 |
| `GET` | `job-events/…` | SSE 进度 |
| `POST` | `webhooks/{provider}` | 回调：验签 + 去重 + 幂等 |
| `GET` | `assets` | 搜索：`q`、`tags`、`kind`、`board`、`favorite`、`rating`、`color`、`model` |
| `GET` | `assets/{id}/file`、`thumb` | 原图 / 缩略图 |
| `GET` | `assets/{id}/similar` | 相似图（phash） |
| `POST` | `assets/{id}/favorite` | 收藏 |
| `POST` | `assets-batch` | 批量打标 / 入板 / 删除 / 导出 |
| `POST` | `import` | 批量导入；解析内嵌配方 |
| `GET/POST` | `styles`、`characters` | 风格档案 / 角色卡列表与新建 |
| `GET/PUT/DELETE` | `styles/{id}`、`characters/{id}` | 详情 / 局部更新 / 删除（内置预设删除返回 409） |
| `GET/POST` | `prompts` | 模板库 |
| `GET` | `export` | zip：命名模板 + 标识选项 |
| `GET` | `providers`、`POST providers/{id}/test` | 供应商、模型、价格、连通性 |
| `GET/POST` | `providers/{id}/keys` | 本地回退密钥池（managed 用面板 `/api/media/*`） |
| `GET` | `llm/services` | 语言模型服务（内置 + 自定义） |
| `POST` | `llm/services/models` | 拉取/读缓存模型列表 |
| `GET` | `llm/models/caps?service=` | 能力标签（models.dev） |
| `POST` | `estimate` | 生成前预估价 |
| `GET` | `usage` | 花销汇总 |
| `POST` | `mcp` | MCP server（面板 agent 驱动入口） |
| `GET` | `health`、`manifest` | 就绪 / 自述 |

**面板侧**（不属于 Studio 进程）：

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/studio/accounts` | 面板账户列表（只回尾号） |
| `POST` | `/internal/studio/search` | 只给 Studio 进程：带启动令牌代搜（沿用聊天设置的 provider/key） |
| `POST` | `/internal/studio/vision-probe` | 只给 Studio 进程：复用聊天识图探针实测模型的读图能力，确定结果写进能力库 |

错误码必须分类，前端据此决定是否重试：

```
rate_limited | provider_unavailable | moderation_blocked
invalid_params | insufficient_balance | content_policy | internal
```

每个错误码配一条**中文人话文案**，映射表是契约的一部分。

---

## 7. 状态机

```
                    ┌── approve ──► QUEUED ──► RUNNING ──► DONE（终态）
AWAITING_APPROVAL ──┤                  │           ├─► FAILED / BLOCKED（终态）
                    └── reject ──► REJECTED          └─► 可重试供应商错：退避后重入 QUEUED（仅非终态）

QUEUED / RUNNING ── cancel ──► CANCELLED（终态）
```

- `AWAITING_APPROVAL` 只产生于 agent/自动流；人工快速生成直接 `QUEUED`
- 重启后 `RUNNING` 转 `UNKNOWN`，对账向供应商查询真实状态（**不可直接判失败**）
- `queue_position` 来自供应商，拿不到给 `null`，不瞎算
- **终态不可逆**：`DONE` / `FAILED` / `BLOCKED` / `CANCELLED` / `REJECTED` 一旦写入，worker 的完成/重试/错误
  分支与迟到的 webhook 回调都不会把它覆盖或复活回 `QUEUED`（SQL 非终态条件更新，先落终态者胜）。
  重试是在非终态的 `QUEUED`/`RUNNING` 内回队，不经过终态 `FAILED`。

---

## 8. 生产级要求

| 类别 | 要求 | 不做会怎样 |
|---|---|---|
| 幂等 | `client_request_id` 唯一键 + webhook 去重表 | 重复出图、重复扣费 |
| 重试 | 429/5xx 退避；审核拒绝与参数错**不重试**；重试回队只允许从 `QUEUED`/`RUNNING` 原子转移 | 越重试越糟；终态绝不复活 |
| 限额 | 每用户/供应商/key/每日预算；超限给可读原因 | 视频按秒计费，误点几十块 |
| 审批 | agent 花钱过审批门，判断留 audit | agent 失控烧钱 |
| 审核 | 输入 + 输出双端；上传素材同过输入审核 | 平台静默拒绝，用户不知道 |
| 合规 | 元数据默认写标识；显式水印可选 | 违反标识办法 |
| 密钥 | 媒体 key 落盘加密 + 只回尾号 + 不进日志 | 卷被拷走 = key 全丢 |
| 可重现 | 每个产物存全参数；导入图解析配方 | 这张图永远无法复现 |
| 观测 | 每 job 一条 trace：供应商/耗时/重试/成本 | 变慢变贵时无从定位 |
| 性能 | 10 万素材：虚拟滚动 + 多级缩略图 + FTS5 | 素材一多就卡 |
| 测试 | 供应商契约测试（录播）+ 状态机 + 前端 e2e | 供应商半夜改接口，没有安全带 |
| 升级 | 数据库 migration 版本化；换 jar 即升级 | 老库打不开新版本 |
| 备份 | 一个数据目录可打包（`Db.backupTo` 用 H2 `SCRIPT TO` 生成一致 SQL 快照）；**定期演练恢复** | 备份其实是坏的 |
| 守卫 | 面板开发者守卫 `scope=all` 下，页面 API 403 会自动弹面板提权并重试 | 用户以为坏了 |

---

## 9. UI：面板设计语言（不再有"暗房"）

Studio 的界面**跟随面板**，不再维护第二套主题。旧的暗房 token、禁止清单、
独立导航壳全部作废；页面用面板的 `--monet-*`、组件类与聊天布局。

### 9.1 布局

```
┌──────────────┬──────────────────────────────────┐
│ 200px        │ 顶栏：当前页 + 今日花费/上限        │
│              │                                  │
│ HDSL Studio  │ 页面内容                          │
│ ✏️ 创作       │  （创作页 = 会话栏 + 消息流 + 输入条）│
│ 🖼️ 素材       │                                  │
│ 🏷️ 风格       │                                  │
│ 📋 队列       │                                  │
│ ──────────   │                                  │
│ ⚙️ 设置       │                                  │
└──────────────┴──────────────────────────────────┘
```

- 外层是面板的 `Shell`（壁纸、错误边界、路由动画）；Studio 只画自己的二级导航。
- 创作页 = 面板聊天布局：左侧会话栏（`.chat-sidebar`）、右侧消息流
  （`.chat-msg` / `.chat-bubble`）、底部固定输入条（`.chat-composer` + `.chat-input`）。
- 素材页 = 筛选条 + 缩略图网格 + 右侧检查器（320px）。
- 队列页 = 筛选（全部/进行中/已完成/失败）+ 任务卡（状态、进度、费用、取消/审批）。
- 长内容只滚内容区，导航与顶栏固定。

### 9.2 组件与 token

- 只用面板已有类：`.card`、`.btn`、`.btn-text`、`.chat-*`、`.spinner`、`.page-content`
- 颜色/间距/圆角/字体全部取 `--monet-*`；不新增主题变量
- 数字（seed / 价格 / 时长 / 分辨率）等宽：`font-variant-numeric: tabular-nums`
- 图标用面板 `components/icons`（1.5px 线性），不用 emoji 当功能图标

Studio 独有的两块样式放 `web/src/styles/studio.css`，类名带 `studio-` 前缀：
媒体网格（`.studio-media-grid`）、素材卡 / 检查器、队列卡、导航。

### 9.3 关键控件

**输入条**：多行文本 + 模型选择（语言模型服务、媒体模型）+ 发送/停止。
Enter 生成，Shift+Enter 换行；生成中显示停止方块。价格在顶栏（今日/上限）。

**审批卡**：agent 要花钱时在对话流里出现——做什么 / 几张 / 多少钱 / 配方摘要 /
[批准一次] [本会话批准] [拒绝] [拒绝并说明]。

**空态**：一句话 + 一个动作。

```
还没有创作会话。   [新建创作]
素材库还是空的。   [去创作]
```

### 9.4 响应式

- ≤900px：二级导航收成 64px 图标条；素材检查器 260px
- ≤640px：导航收成顶部横条；创作页隐藏会话栏（面板聊天的既有断点）

---

## 10. 分阶段

| 阶段 | 内容 | 状态 |
|---|---|---|
| **P0** | 面板页（创作/素材/队列/设置）+ 实例进程 + Provider SPI + JobEngine（审批门/取消/对账）+ 素材库（内容寻址/血缘/导入导出/批量）+ 审核 + 审计 + 用量 | ✅ 已落地 |
| **P1** | LLM 对话 + Agent 工具循环 + 提示词增强 + 风格/角色 + MCP 出/进 + models.dev 目录 + 草稿/正式 | ✅ 已落地（风格页仅入口） |
| **P1.5** | **面板账户继承**：managed 启动时把账户交给 `LlmService`，Studio 不再存语言模型 key | ✅ 已落地 |
| **P1.5** | **ComfyUI 集成**：自动接成供应商 + `comfyui_workflow` 查节点、提交工作流 | ✅ 已落地 |
| **P2** | 视频链路完善（FLF2V/I2V/音频驱动）、分镜导演、相似图、参数扫描、智能板 UI | 部分 |
| **P3** | 多关键帧/运镜/对口型、配额与团队、导出流水线、可撤销分享链接 | 未开始 |

**不再属于 Studio 的阶段**（已交给面板）：登录门、TLS/ACME、实例安装与升级、
端口分配、反向代理、开发者守卫。

---

## 11. 风险

| 风险 | 应对 |
|---|---|
| 供应商改接口/下架模型 | `deprecatedAt` + 降级；契约测试录播兜底 |
| 供应商/托管方倒闭 | 不依赖单一供应商；同 capability 多路由 |
| agent 失控烧钱 | 审批门 + 日预算双闸；判断落 audit |
| 媒体 key 随数据卷泄露 | 落盘加密 + 只回尾号 + 不进日志 |
| 异步成本失控 | JobEngine 并发上限 + 日预算 + 超预算拒绝并解释 |
| 素材库涨到几百 G | 缩略图强制、原图保留期、导出走打包 |
| 局部重绘坐标系 | mask 按原图坐标存，按输入尺寸重采样 |
| 中文提示词被忽略 | `prompt_enhance` 结构化拆分；结果可见可改 |
| 面板页与进程版本不一致 | 面板页与 `studio.jar` 同一个面板版本发布；`/api/manifest` 报版本 |
| 守卫把页面读接口拦掉 | 403 自动弹面板提权并重试（§8） |

---

## 12. 与面板的集成

Studio 是**一种品牌实例**，加一个**面板页**。没有新机制。

### 12.1 分发与安装状态

| 形态 | 内容 | 用途 |
|---|---|---|
| 面板自带 | `studio.jar` 作为资源打进面板 jar；安装 = 解出到 `releases/<version>/` | 默认，零下载 |
| 下载归档 | 从 Releases 拉 `studio-<version>.zip` | 在线换版本（可选，尚未开放） |

安装不是"把文件拷过去"就完：每份 release 在解出后写
`releases/<version>/release.json`：

```json
{"product":"studio","version":"0.2.1","sha256":"…","source":"embedded","installedAt":1760000000000}
```

**已安装 = 目录里的 manifest 与当前面板 jar 的 `studio-version.txt` + jar 的 SHA-256 都一致。**
只存在 `studio.jar` 的旧目录（正式版之前解出的）不算已安装，下一次安装会补写 manifest
并重新解出。启动永远用已安装 release 里的 `studio.jar`，不在启动时重解内嵌资源。

正式升级路径：

1. 面板升级后内嵌 jar 变化 → `GET /api/brands/studio/versions` 的
   `studio.embeddedVersion` / `studio.embeddedSha256` 与实例版本不一致；
2. 实例卡显示「有新版本 → 升级」，调用
   `POST /api/brands/studio/instances/<id>/upgrade`；
3. 面板解出新 release、把实例的 `version` 指向它（需要时先停、升完再启）；
4. 旧 release 目录保留，供审计/回滚；实例数据（`home/data`）不动。

开发期热重载不再是页面开关：面板带 `HDSL_STUDIO_DEV_RELOAD=1` 启动时，每次启动实例前
强制重解当前内嵌 jar（隐藏开关，默认关闭，不面向用户）。正式部署用版本化安装/升级。

### 12.2 实例契约（面板侧）

| 面板侧 | 内容 |
|---|---|
| 安装 | 内嵌资源解出到 `<data>/brands/studio/releases/<version>/`，写 `release.json`（版本 + SHA-256） |
| 安装状态 | manifest 与内嵌 jar 完全一致才算「已安装」；缺 manifest 的旧目录由下次安装修复 |
| 启动 | `java -jar <release>/studio.jar --port <p> --data <dir> --mode managed --launch-token <t>`；另注入 `HDSL_PANEL_URL` 与 `HDSL_STUDIO_INSTANCE` 供账户继承 |
| 就绪 | `GET /api/health` |
| **打开** | **`/studio/<instanceId>`**（面板 SPA 路由） |
| 旧挂载 | `/i/<id>/` 的非 `/api` 请求 → 302 `/studio/<id>`；`/api/*` 照常反代 |
| 代理 | 剥前缀 + `Host` 透传 + 注入 `X-Studio-Token`；不改写页面（没有页面） |
| 停止 | `SIGTERM`，等 `stopWaitSeconds` |
| 升级 | `POST /api/brands/studio/instances/<id>/upgrade`：解出新 release → 改实例 version → 运行中则重启；数据不迁移、不删除 |
| 单实例 | 默认开启；`POST /api/brands/studio/instances` 在已有实例时返回 409 `single_instance` |

### 12.3 页面契约（面板 SPA 侧）

| 事项 | 内容 |
|---|---|
| 路由 | `/studio/:instanceId`（空 → 创作；`assets` / `styles` / `queue` / `settings`） |
| API 前缀 | `/i/<instanceId>/api/*`；静态文件（缩略图/产物）同样走 `/i/<id>/api/assets/...` |
| 账户 | `/api/studio/accounts`（面板账户，只回尾号） |
| 守卫 | 403 `developer_elevation_required` → 弹面板提权 → 重试一次 |
| 主题 | 只用面板 token；不引入第二套主题 |

---

### 12.4 正式版的安装、升级与旧实例迁移

- **安装即记录版本**：`release.json` 绑定内嵌 jar 的版本 + SHA-256；面板重建但版本号没变时，
  哈希变化同样会被识别为需要重新解出。
- **升级保留数据**：升级只换 release 目录和实例 manifest 的 `version`，`home/data` 里的
  `studio.mv.db`（升级前的旧 `studio.db` 也保留）、`assets/`、`keys/master.key`（媒体供应商 key）原地不动；旧 release 保留，
  不自动删除。升级失败会重启旧 release，实例不会停在半升级状态。
- **旧实例迁移**：正式版之前创建的实例 pin 的是 `0.1.0-dev` 一类的开发版本。面板启动时
  若发现 Studio 实例的版本号带 `-dev`，会先确保内嵌正式 release 已安装，再把实例 manifest
  改到正式版本；`home/data` 一个字节都不动，旧 release 也保留。安装失败则实例保持原样
  （旧 release 仍可启动），日志里写明原因。

### 12.5 单实例模式（默认）与多实例模式

| 模式 | 行为 | 适用 |
|---|---|---|
| 单实例（默认） | 只允许一个 Studio 实例；再建返回 409，页面置灰并引导打开已有实例 | 正常的个人/团队工作台 |
| 多实例（显式关闭） | 可建多个实例，各自独立端口、独立数据目录 | 一个部署服务多个项目/租户 |

- 开关在「设置 → 品牌实例 → studio 策略」；显式保存的关闭状态会保留，不会被默认值覆盖。
  旧版 `policy.json` 里 Studio 的 `singleInstance:false` + 已删除的 `testMode` 字段是开发期
  写下的，读取时按正式默认（开启）处理；新页面写入后 `testMode` 字段消失。
- **已有多个实例时不自动删除、也不自动禁用**：页面显示「请选择保留哪个」。选定并保存后，
  其余实例只被禁用（数据保留），随时可以重新选为保留实例。
- 多实例模式下数据仍按实例隔离：`<data>/brands/studio/instances/<id>/home/data/`；
  备份和迁移都以单个实例目录为单位。单实例模式不改变数据位置，只是限制实例数量。

## 13. 待定

- ~~是否做分层画布~~ → **已定**：只做「参考板 + 重绘」轻画布，不做分层合成
- 媒体 key 与面板账户的边界：图片/视频 key 是否也允许"面板统一填、实例继承"（当前：实例自管）
- 多用户模型深度（P3 还是 P1）
- 是否内置社区/分享（社区不做；P3 只给可撤销链接）
