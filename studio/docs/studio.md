# HDSL Studio 设计稿

> 一个自托管的、中文优先的 AI 美术生产台：**Agent 驱动**——通用大模型编排
> 图像/视频/音频生成，所有产物自动进素材库，每个产物都带着它的完整配方。
>
> 状态：设计阶段。本文定的是**契约与边界**，不是原型图。

---

## 0. 定位与边界

**是**：一个带 Agent 的 API 客户端。它不跑模型，只调别人的 API（图像/视频/语言/音频）。
**不是**：别人写的工作台。不嵌入第三方 UI，不托管节点图——画布与编辑自己写，
写多大见 §13 的定论。

三条边界，写死：

1. **不接第三方前端**。open-design 的教训：它自己的 router 手拼绝对路径，
   与"挂在子路径下"根本冲突，补丁永远打不完。这里只接 API。
2. **自己拥有 origin 根**。前端全部相对路径 + `<base>`，天然的路径无关。
3. **每个产物必须有完整 provenance**。没有"什么模型/什么参数/哪个种子"，
   素材库会退化成一堆无法复现的死图。

### 0.1 Agent 是一等公民（三层）

Studio 不是"素材库 + 生成表单"。生成是被**语言模型编排**的：

1. **Studio 自己就是 agent**：内置 AgentLoop，用 DeepSeek / 千问 / GLM
   （OpenAI 兼容）把"给我做一套咖啡店开业海报"拆成
   提示词装配 → 生成 → 挑选 → 改图 → 归档。
   非 agent 的"快速生成"和 agent 走**同一套** JobEngine 与素材逻辑。
2. **面板上的 agent 实例能驱动它**：Studio 暴露 MCP server 与 REST，
   Kimi Code、dsh 等实例在终端里直接调用出图、检索素材——产物照样带配方入库。
   面板里跑着那么多 agent，Studio 是它们的"手"。自托管生态里这是独有优势。
3. **Studio 的 agent 也能吃外部工具**：MCP client（对标 Cherry Studio/LobeChat），
   联网搜索、读文件、查数据都能进工具循环。

**约束**：agent 调用花钱工具必过**审批门**（§4.4）与**预算**（§8）。
星流证明了"一句话到交付"的形态（§2.6），自托管必须同时证明"失控刹得住"。

---

## 1. 两种部署形态（不是"嵌入"）

**这是本设计最容易搞错的一点**：

> Studio **不是**面板的一部分。它和 ComfyUI、Kimi Code 一样，**只是面板管理的一个实例**。
> 面板能做的只有：装、启、停、给它一个端口、给它一个数据目录、把浏览器反代过去。
> 面板不共享会话、不注入票据、不知道它的内部。

所以是两种**部署形态**，同一份 jar：

```java
public interface DeploymentContext {
    Mode mode();                 // STANDALONE | MANAGED
    AuthGate auth();             // MANAGED: TrustPanelGate（loopback + 启动令牌）
    Path dataRoot();             // STANDALONE: --data；MANAGED: 面板给的实例目录
    String publicBasePath();     // 由 <base> 决定，代码不感知
    @Nullable TlsConfig tls();   // STANDALONE 有；MANAGED 没有（面板在前）
    String instanceId();         // 审计与日志用
}
```

| 维度 | 独立部署 | 被面板托管 |
|---|---|---|
| 谁启动它 | systemd / docker / 手动 | 面板（和别的实例一样） |
| TLS | 自签（首启生成，控制台打指纹）或 PEM | 无，面板在前 |
| 登录门 | 本地账号 + 会话 + 限流 | 放行面板来的请求（见 1.2） |
| 数据根 | `--data`，默认 `~/.hdsl-studio` | 面板传入的实例目录 |
| 监听 | 配置的地址:端口 | `127.0.0.1:<面板分配的端口>` |
| 打开方式 | `https://自己的域名/` | `https://面板/i/<实例id>/` |
| 升级 | 换 jar 重启 | 面板里换版本（和品牌实例一样） |

**关键**：`/i/<id>/` 是子路径 —— 这正是 open-design 死掉的地方。
Studio 因为**自己写前端、全相对路径 + `<base>`**，在任何挂载点下都天然可用，
不需要面板做任何 HTML/JS 改写。

### 1.1 实例契约（面板视角）

面板把 Studio 当成一个"网页型实例"，需要的最小约定：

| 方向 | 内容 |
|---|---|
| 面板 → Studio（启动） | 命令行：`--port <p> --data <dir> --mode managed`；环境变量兜底 `HDSL_STUDIO_PORT/DATA/MODE` |
| 面板 → Studio（请求） | 反代到 `127.0.0.1:<p>`，**剥掉 `/i/<id>` 前缀**，`Host` 原样透传 |
| Studio → 面板 | `GET /api/health` 供就绪探测（返回 `{status, version, uptimeMs}`） |
| Studio → 面板 | `GET /api/manifest` 自述能力（版本、支持的能力集、是否已配置供应商） |
| 面板 → Studio（停止） | `SIGTERM`，Studio 在 `stopWaitSeconds` 内优雅退出（取消队列、落盘、关库） |
| 日志 | 写 stdout（面板收集），同时落 `<data>/logs/` |

**不需要**：共享密钥、票据、面板账号映射。这些是"真嵌入"才需要的，
而这里面板只是一个反向代理。

### 1.2 认证

```java
public interface AuthGate { @Nullable Identity authenticate(HttpServletRequest req); }
```

**MANAGED 模式**：`TrustPanelGate` —— 两道校验，不是"什么都不验"：

1. 请求必须来自 loopback（面板反代在同机）
2. 必须带面板启动时传入的 `--launch-token <随机串>`（请求头 `X-Studio-Token`，
   由面板反代注入；缺省则拒绝）

> 为什么还要 token：万一有人把端口暴露出去，loopback 判断会失效。
> token 只存在进程环境与内存里，不落盘、不进日志。

**STANDALONE 模式**：`LocalAuthGate` —— 首启建号 + 会话 cookie（HttpOnly + SameSite=Strict）。

三条铁律（两模式共用）：

- **所有 `/api/*` 都要过 gate**，包括 `/ws`、SSE 与 `/api/mcp`
- **登录限流**：15 次失败 / 5 分钟 → 锁 10 分钟，按来源地址，在 PBKDF2 之前拒绝
- **密钥只进不出**：接口只回显尾号（`sk-…abcd`），日志一律脱敏，落盘加密（§8）

---

## 2. 功能对标

### 2.1 即梦（Dreamina）

文/图生图、局部重绘、一键扩图、智能消除、抠图换背景；**智能画布**（多图融合、本地素材、
分图层 AI 生成）；故事创作；首尾帧、对口型、运镜控制、动作模仿模板；多任务队列批量。
两个细节容易漏：

- **中文文字渲染**（Seedream）："动态海报"一句话生成带精准文字的图——
  模型选择器要把"能写字"暴露成能力标签，提示词约定「引号内即画面文字」
- **智能参考**（姿态/构图/主体控制）：参考不只是图，是带控制语义的输入

→ 护城河在**画布与编辑原语**，不在模型。P0 只做"上传图 + 最小 mask"的局部重绘与扩图；
文字渲染标签进 `ModelSpec`。

### 2.2 通义万相 2.5

10 秒 1080P/24fps；**音画同步**（人声、音效、BGM 与画面内容、口型匹配）；
支持**自定义音频驱动**视频；文生图"能写字"；**灵感扩写**（一键补全提示词）。

→ **音频是一条完整链路，不是一个参数**：TTS / 音效 / 配乐 / 音频驱动都要进
`Capability` 与 `reference.role`（`audio` 已留位）。灵感扩写即 `prompt.enhance` 的供应商侧对照。

### 2.3 可灵 4.0

单次 30 秒；单次最多 15 项参考（图 ≤10、视频 ≤5 段 ≤30s、主体 ≤7、另支持音色）；
参考视频可传递表演/动作/运镜/节奏；支持白模与深度图输入、多关键帧、口型匹配。

→ **参考是带角色的**。数据模型必须有 `reference(role, weight, sort)`，
只存一个 `parent_asset_id` 做不出角色一致性。

### 2.4 Midjourney

**Moodboard**：一组参考图炼成可复用的**风格代码**；Personalization 偏好档案；
omni-reference 角色一致性；**Draft Mode**：10 倍速低价探索，选中再 enhance；
统一编辑器把 reframe/repaint/vary region/pan/zoom 收进一个界面。

→ **风格档案**与**角色卡**必须是一等实体（可复用、可 @引用），不是每次重填的参数。
→ **草稿/正式两档**是省钱的关键 UX：低价批量探索 → 选中精修。

### 2.5 Recraft

**风格锁定 + 品牌色板**：一套风格出**一整套**一致素材（icon set、品牌物料）；
长文本渲染；API + MCP 双接入。

→ 项目级"品牌包"（色板 + 风格档案 + 参考图组）是商用交付的入场券。

### 2.6 LiblibAI / 星流 Agent

10 万+ LoRA/Checkpoint 社区 + 一键同款；星流 Agent：一句话需求 →
任务拆解 → 生成 → 局部修改 → 排版 → 视频 → 配音配乐字幕 → 导出。

→ "一句话到完整交付"的形态已被验证。自托管版对应物 = AgentLoop + 审批门 + 场景模板；
社区不做（§13），但提示词模板与风格档案要内置一批中文场景。

### 2.7 ComfyUI（开源工作台的生产接口）

`POST /prompt` → `{prompt_id, number}` 或 `{error, node_errors}`；
`GET /history/{prompt_id}`；`GET /queue`；`WS /ws`。
**PNG 内嵌 workflow：图片即配方，拖入即复现。**

→ 值得抄：提交即回**队列位置**；校验错误**带定位**；结果与队列查询分离。
→ 导入外部图必须尝试解析内嵌参数（ComfyUI / A1111 / MJ 各家格式）回填配方，
解析不出才留空——"图片即配方"对迁移成本是决定性的。

### 2.8 fal.ai Queue

`POST queue.fal.run/<endpoint>` → `request_id`；status；result；cancel；webhook。

→ 官方原文：*"Design your webhook handler to be idempotent and tolerate repeat deliveries"*。
**回调必然重复**，必须有去重表，否则重复出图、重复扣费。

### 2.9 Replicate

异步为默认；同步/流式/webhook 三种取结果；model 与 version 分离；**input/output schema 可查**；
文件先上传再当输入；webhook 用 svix 风格签名（300 秒容差）。

→ 值得抄：**表单从 schema 生成**。用户选模型，界面自动出现它需要的参数。

### 2.10 InvokeAI（最像生产素材库的开源项目）

`queue_enqueue_batch / list / status / cancel / clear / resume`；`boards` + `board_images`；
gallery 支持搜索、收藏、按风格/画师/系列/板过滤；分层非破坏画布。

→ 必须有：**board（一张图可进多个板）**、**批量入队是一个原子操作**、**队列可 resume**。
→ 警示：2025-10 团队被 Adobe 收编、托管版关停，只剩社区版——
**不依赖任何单一供应商/托管方**，同 capability 多供应商路由 + 契约测试（§8）。

### 2.11 Cherry Studio / LobeChat（LLM 客户端及格线）

多供应商对话、知识库、**提示词模板库**、**MCP 工具**已是桌面客户端标配。

→ Studio 的 agent 必须能吃 MCP 工具（§4.5）；提示词库（模板/历史/收藏/一键同款）进 P1。

### 2.12 Eagle（素材管理及格线）

浏览器扩展/剪贴板采集；标签 + 文件夹 + **智能文件夹（规则自动归类）**；
**颜色搜索**；以图搜图；评分；批量管理。

→ 对标入库：剪贴板粘贴/拖拽/批量导入、主色筛选、评分、智能文件夹（保存的搜索）、
批量打标/入板/导出/删除、回收站。以图搜图（pHash）进 P2。

### 2.13 生产安全链路（阿里云清单）

```
Client → 认证/账号风控 → 输入审核 → 提示词装配 → 模型/工具调用
       → 输出审核 → 安全响应/拦截/人工复核 → 审计日志 → 样本回流
```

→ 审核是流水线里的**两个固定阶段**，不是一个接口；每次都要落审计。
上传进素材库的外部图同样过输入审核。

### 2.14 合规标识（不是功能，是底线）

《人工智能生成合成内容标识办法》2025-09-01 施行：**显式标识**（水印/文字说明）
+ **隐式标识**（文件元数据）。即梦、万相均已落地。

→ 导出的 AI 产物**默认写入元数据隐式标识**，显式水印可选可关；
`asset` 记录标识状态，审计可查。

---

## 3. 架构

```
React SPA（相对路径 + <base>）
  │  HTTPS 同源 /api/*
Java 21 + Jetty 12 · 单 jar · 虚拟线程
  ChatService ─► AgentLoop ─► ToolRegistry ─► JobEngine ─► Provider SPI
                     │            │              │
                     │            │              └─► ArtifactStore（内容寻址）
                     │            └─► McpClient（外部工具进循环）
                     └─► LlmProvider SPI（OpenAI 兼容，编排层）
  McpServer ◄── 面板里的 agent 实例（Kimi Code / dsh …）经面板反代驱动
SQLite（元数据 + FTS5 全文）+ 内容寻址文件库（产物/缩略图）
```

`JobEngine` 独立于 Agent：非 agent 的"快速生成"和 agent 走**同一套**任务与素材逻辑。
`LlmProvider` 不只是聊天后端，更是生成的**编排层**（§0.1）。

---

## 4. SPI

### 4.1 媒体供应商

```java
public interface MediaProvider {
    String id();
    Set<Capability> capabilities();
        // 图像: T2I I2I INPAINT OUTPAINT MATTING ERASE RELIGHT UPSCALE
        // 视频: T2V I2V FLF2V V2V
        // 音频: TTS MUSIC SFX A2V（音频驱动视频，万相 2.5 / 可灵音色）
    List<ModelSpec> models();
    Price estimate(GenerateRequest r);      // 生成前必须能报价
    JobHandle submit(GenerateRequest r);    // 同步供应商也包成异步
}

public record ModelSpec(String id, String version,
                        JsonObject inputSchema,   // 用它渲染表单
                        JsonObject outputSchema,
                        Pricing pricing, Limits limits,
                        boolean supportsChinesePrompt,
                        boolean chineseTextRender,   // 「能写字」：即梦动态海报/万相
                        @Nullable Instant deprecatedAt) {}

public interface JobHandle {
    String externalId();
    JobState poll();
    List<Artifact> collect();
}
```

首批三家：`siliconflow`（最便宜、国内直连）、`fal`（全家桶兜底）、`kling` 或 `volc-jimeng`（国内视频头部）。
阿里云百炼：`bailian` 走 DashScope OpenAI 兼容的 `/images/generations`（图），
**百炼 key（`sk-…`）与 Wan AccessKey（`wan-sk.…`）是两套凭据，必须分别配置、
不能混用**——前者给 `bailian`，后者给 `wan-cli`。
模型清单不写死——`GET /api/providers/bailian/models` 由实例直接访问阿里云拉取；
视频异步接口预留。
商业化 CLI 形态：`wan-cli` 把万相官方 CLI（`@wan-ai/cli`）当生成后端——提交打印
`{taskId}`，`wan result get <id> --output json` 查询，产物 URL 下载入内容寻址库；
AccessKey 走环境变量、不进命令行（进程列表可见）。
节点工作台形态：`comfyui` 把面板里跑的 ComfyUI 当供应商——`POST /prompt` 提工作流，
`/history/<id>` 轮询，`/view` 拉产物；默认标准 SD txt2img，`params.workflow` 可传
自定义 API 工作流。地址在「模型管理 → comfyui → 配置地址」。
**agent 先行**：`POST /api/prompts/enhance` 用语言模型把中文口语改写成结构化提示词；
首页「直接生成」默认开启自动优化（结果回填、可改），agent 模式的系统提示也要求
出图前先 `prompt_enhance`。

#### 密钥池与路由（对标 one-api/new-api 的基本面）

- 每供应商**多 key**：轮询 + 单 key 限速 + 余额缓存；`base_url` 可覆盖（镜像/中转）
- 同 capability **多供应商路由**：主失败自动切次；失败任务可"一键换供应商重试"
- 供应商健康看板：成功率 / 延迟 / 当前队列长度，后台定时探

### 4.2 语言模型

统一 **OpenAI 兼容**协议，只保留三份 profile：DeepSeek、通义千问、GLM
（差异只是 base_url + model id）。它是聊天后端，更是生成的编排层（§0.1）。

### 4.3 Agent 工具

| 工具 | 作用 | 花钱 |
|---|---|---|
| `prompt.enhance` | 中文口语 → 结构化提示词（灵感扩写） | 否 |
| `image.generate` / `image.edit` | 生成 / 改图；`image_generate` 接受 `provider`/`model` 显式指定，缺省用会话选中的媒体模型 | ✅ |
| `video.generate` | T2V / I2V / 首尾帧 / 音频驱动 | ✅✅ |
| `audio.tts` / `audio.music` | 配音 / 配乐 | ✅ |
| `style.apply` / `character.keep` | 风格档案 / 角色卡引用 | 否 |
| `asset.search` / `asset.tag` / `asset.import` / `project.*` | 素材与归档 | 否 |
| `asset_view` | 看图：返回元数据；当前模型在 models.dev 声明了图片输入（`attachment=true`）时，AgentLoop 把缩略图作为多模态消息附上；否则结果里 `visionAttached=false`，模型必须直说看不到 | 否 |
| `storyboard.plan` | 需求 → 分镜 → 逐镜生成 | ✅✅ |
| MCP 外部工具 | 联网搜索、读文件…… | 视工具声明 |
| `shell_exec` | 在实例 workspace 执行命令（默认关闭；off / 首词白名单 / 全部放行；白名单模式拒绝管道与命令拼接，每次落 audit） | 否 |

会话内 **@引用**：@素材 / @角色 / @风格 / @项目，自动注入为参考输入与上下文。

### 4.4 审批门（agent 花钱的刹车）

agent（或任何自动流）调用花钱工具时：

- 单次估价 > `agent.approveAbove`（默认 ¥1）**或**当日 agent 累计 > `agent.dailyCap`
  → job 进 `AWAITING_APPROVAL`，前端出**审批卡**
  （做什么 / 几张 / 多少钱 / 配方摘要），人工确认才入队
- 阈值按用户可配；每次判断落 `audit`
- 人手点的"快速生成"只过预算检查，不过审批门——**门拦的是自动化，不是人**

### 4.5 MCP 双向

- **出**：`/api/mcp`（MCP over HTTP/SSE）——把 `image.generate`、`asset.search`
  等工具的受控子集暴露给面板里的 agent 实例；走同一 AuthGate、审批门与预算
- **进**：MCP client（stdio / SSE 配置）——外部工具进 `ToolRegistry`；
  工具声明"是否花钱"，决定过不过审批门

---

## 5. 数据模型

```sql
project(id, name, created_at, cover_asset_id)
board(id, project_id, name, kind,            -- normal | smart
      rule_json,                              -- smart：保存的搜索规则（颜色/标签/日期/尺寸…）
      created_at)
board_asset(board_id, asset_id)               -- 多对多（normal 板手工维护，smart 板不落此表）

conversation(id, project_id, title, created_at, updated_at,
             llm_service, llm_model, media_provider, media_model, reasoning_effort)
message(id, conversation_id, role, content, reasoning, tool_calls_json, created_at)

job(id, project_id, owner_id, kind, provider, model, request_json,
    state,                                    -- 含 AWAITING_APPROVAL，见 §7
    progress, queue_position,
    cost_estimate, cost_actual, error_code, error_message,
    client_request_id,                        -- 幂等键
    approved_by, approved_at,                 -- 审批门留痕
    created_at, started_at, finished_at)

reference(id, job_id, asset_id, role, weight, sort)
    -- role: subject | style | motion | camera | audio | first | last

asset(id, project_id, job_id, owner_id,
      kind,                      -- image | video | audio
      sha256, phash,             -- sha256 精确去重；phash 相似检索（P2）
      path, thumb_path, mime,
      width, height, duration_ms,
      dominant_color,            -- 主色，Eagle 式颜色筛选
      prompt, negative_prompt, model, provider, seed, params_json,
      parent_asset_id,           -- 血缘
      source,                    -- generated | uploaded | derived
      rating,                    -- 0–5 星
      nsfw, marked_ai,           -- 审核结果 / 生成标识状态（§2.14）
      tags_json, favorite,
      created_at, deleted_at)    -- deleted_at 即回收站

style_profile(id, project_id, name,          -- 风格档案：MJ moodboard / Recraft 风格锁定的对应物
              prompt_fragment, negative_fragment,
              refs_json,                      -- 参考图组
              params_override_json, created_at)

character(id, project_id, name,              -- 角色卡：主体一致性的可复用实体
          refs_json,                          -- 多角度参考图组
          description, created_at)

prompt_template(id, scene, name, body, builtin, created_at)
    -- 中文场景模板：小红书 3:4 / 抖音 9:16 / 公众号封面 / 电商主图 / 海报…

provider_key(id, provider, label, key_enc, key_tail, base_url,
             priority, balance_cache, status, created_at)   -- 密钥池（§4.1）

usage(id, owner_id, provider, model, kind, units, unit_price, amount, created_at)
audit(id, owner_id, action, subject, detail_json, ip, created_at)
webhook_event(request_id, kind, attempt, received_at)       -- 去重
```

五个关键点：

1. **`sha256` 内容寻址**：同一张图只存一份，去重免费；`phash` 支撑相似图检索
2. **`parent_asset_id`**：血缘图，"这张海报 → 换背景 → 加标题"整条链可回溯
3. **`params_json` 原样保存**：能"用同一配方重跑"，也能"只改 seed 重抽"；
   导入外部图解析内嵌参数回填（§2.7），解析不出留空并标记
4. **`usage` 独立记账**：知道钱花在哪家、哪个模型
5. **board 分 normal/smart**：智能文件夹 = 保存的搜索规则，Eagle 的及格线，
   一条 SQL 视图的事，但必须从第一天就有 `kind` 列

---

## 6. 接口契约

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/chat/conversations` | 会话列表（按 `updatedAt` 倒序，含标题/预览/消息数/模型选择） |
| `POST` | `/api/chat/conversations` | 新建空会话（标题默认「新会话」，首条消息自动改名） |
| `GET` | `/api/chat/conversations/{id}` | 会话详情 + 全部消息（含 `reasoning`、`toolCalls`） |
| `POST` | `/api/chat/conversations/{id}/rename` | 重命名 |
| `DELETE` | `/api/chat/conversations/{id}` | 删除会话及其消息（素材不动） |
| `POST` | `/api/chat` | SSE 流式，agent 或纯对话；带 `llm`（服务）、`model`（模型 id）、`mediaProvider`/`mediaModel`、`reasoningEffort`，缺省沿用会话上次选择。事件：`meta` / `reasoning` / `tool_start` / `tool` / `approval` / `delta` / `done` / `error` |
| `POST` | `/api/jobs` | 直接建任务；须带 `clientRequestId`（幂等） |
| `GET` | `/api/jobs` `/{id}` | 队列与状态（含 `queuePosition`） |
| `POST` | `/api/jobs/{id}/cancel` | 取消 |
| `POST` | `/api/jobs/{id}/approve` `/reject` | **审批门**（§4.4） |
| `GET` | `/api/jobs/{id}/events` | SSE 进度 |
| `POST` | `/api/webhooks/{provider}` | 回调：**验签 + 去重 + 幂等** |
| `GET` | `/api/assets` | 搜索：`q`（FTS5 全文）、`tags`、`kind`、`board`、`favorite`、`rating`、`color`、`model` |
| `GET` | `/api/assets/{id}/file` `/thumb` | 原图 / 缩略图（多级尺寸） |
| `GET` | `/api/assets/{id}/similar` | 相似图（phash，P2） |
| `POST` | `/api/assets/{id}/derive` | 以它为输入再生成（带血缘） |
| `POST` | `/api/assets/batch` | 批量打标 / 入板 / 删除 / 导出 |
| `POST` | `/api/import` | 批量导入；解析内嵌配方回填（§2.7） |
| `GET/POST` | `/api/styles` `/api/characters` | 风格档案 / 角色卡 |
| `GET/POST` | `/api/prompts` | 提示词库（模板 / 历史 / 收藏） |
| `GET` | `/api/export` | zip 打包：命名模板 + 生成标识选项 |
| `GET` | `/api/providers` `POST /{id}/test` | 供应商、模型、价格、连通性 |
| `GET/POST` | `/api/providers/{id}/keys` | 密钥池管理（只回显尾号） |
| `GET` | `/api/llm/models?service=` | 语言模型列表（含 `fetchedAt`；只读缓存） |
| `GET` | `/api/llm/models/caps?service=` | 模型能力标签 `{vision, reasoning, tools}`（models.dev 查得到的才返回） |
| `POST` | `/api/llm/services/models` | 读缓存；缓存为空或 `refresh=true` 时才走网络，结果落盘 |
| `POST` | `/api/estimate` | **生成前预估价** |
| `GET` | `/api/usage?from=&to=` | 花销汇总（按项目/会话/供应商聚合） |
| `POST` | `/api/mcp` | MCP server：面板 agent 驱动入口（§4.5） |

错误码必须**分类**，前端据此决定是否允许重试：

```
rate_limited | provider_unavailable | moderation_blocked
invalid_params | insufficient_balance | content_policy | internal
```

每个错误码配一条**中文人话文案**（`insufficient_balance` →「余额不足，去充值」；
`moderation_blocked` →「被平台审核拦截，未扣费」），映射表是契约的一部分。

---

## 7. 状态机

```
                    ┌── approve ──► QUEUED ─┬─► RUNNING ─┬─► DONE
AWAITING_APPROVAL ──┤                       │            ├─► FAILED ──► (retryable?) ──► QUEUED
                    └── reject ──► REJECTED │            └─► BLOCKED（审核拒绝，不可重试，需人工）
                                            └─► cancelled ◄── cancel
```

- `AWAITING_APPROVAL` 只产生于 agent/自动流（§4.4）；人工快速生成直接 `QUEUED`
- 进程重启后 `RUNNING` 的 job 转为 `UNKNOWN`，由对账任务向供应商查询真实状态（**不可直接判失败**）
- `queue_position` 来自供应商（ComfyUI 的 `number`、fal 的队列），拿不到就给 `null` 而不是瞎算

---

## 8. 生产级要求（P0 就要有）

| 类别 | 要求 | 不做会怎样 |
|---|---|---|
| 幂等 | `client_request_id` 唯一键 + webhook 去重表 | 重复出图、重复扣费 |
| 重试 | 429/5xx 退避重试；审核拒绝与参数错**不重试** | 越重试越糟糕 |
| 限额 | 每用户/每供应商/每 key/每日预算；超限给可读原因 | 视频按秒计费，一次误点几十块 |
| 审批 | agent 花钱过审批门（§4.4），判断留 audit | agent 失控烧钱 |
| 审核 | 输入 + 输出双端；上传素材同过输入审核；结果落 `audit` | 国内平台静默拒绝，用户不知道发生了什么 |
| 合规 | 生成标识：元数据默认写、显式水印可选（§2.14） | 违反标识办法 |
| 密钥 | 落盘加密（主密钥派生）+ 只回显尾号 + 不进日志 | 数据卷被拷走 = key 全丢 |
| 可重现 | 每个产物存全参数；导入图解析内嵌配方 | 这张图永远无法复现 |
| 观测 | 每 job 一条 trace：供应商/耗时/重试/成本 | 变慢变贵时无从定位 |
| 性能 | 10 万素材：虚拟滚动 + 多级缩略图 + FTS5 全文 | 素材库一多就卡死 |
| 测试 | 供应商契约测试（录播回放）+ 状态机测试 + 前端 e2e + 构建三连 | 供应商半夜改接口，没有安全带 |
| 升级 | 数据库 migration 版本化；换 jar 即升级 | 老库打不开新版本 |
| 备份 | 一个数据目录可打包恢复（SQLite `VACUUM INTO` 快照）；**定期真做恢复演练** | 备份到一半不一致；备份其实是坏的 |
| 能力探测 | `deprecatedAt` + 降级方案；同 capability 多供应商路由 | 供应商半夜下架模型，页面直接报错 |

---

## 9. UI 设计语言：暗房（Darkroom）

> **为什么单独写一节**：默认的"AI 味"前端会毁掉一个专业工具的可信度。
> 下面先列**禁止项**，再定系统。

### 9.1 禁止清单（出现任一即为不合格）

- ❌ 紫/蓝渐变光晕、`bg-gradient-to-r from-indigo-500 to-purple-500`
- ❌ 玻璃拟态（`backdrop-blur` + 半透明白卡）
- ❌ 大圆角（≥12px）+ 重投影 + Inter 的"三件套"卡片
- ❌ emoji 当图标（✨🚀🎨），或"释放你的创造力"这类营销句
- ❌ shimmer 骨架屏；用**纯灰块**表示加载
- ❌ 弹性动画（spring/bounce）；只允许 120ms ease-out
- ❌ 图片加圆角和投影；作品要**满出血**

### 9.2 系统

**气质**：暗房 / 灯箱 / 接触印样（contact sheet）。工具感的克制冷调，图片是唯一的主角。

| Token | 暗（默认） | 亮（纸） |
|---|---|---|
| `--st-bg` | `#0E0E0F` | `#F4F1EA` |
| `--st-surface` | `#17181A` | `#EBE7DF` |
| `--st-raised` | `#1E2022` | `#FFFFFF` |
| `--st-hairline` | `#2A2C2F` | `#D8D3C8` |
| `--st-text` | `#E8E6E1`（暖白，不用纯白） | `#141414` |
| `--st-text-dim` | `#9A9791` | `#6B675F` |
| `--st-accent` | `#C8452C`（朱红） | `#B03A22` |
| `--st-ok` / `--st-warn` | `#4F7A5B` / `#C99A3E` | 同色降饱和 |

- **主色只有一个**，只用于：主操作按钮、当前选中、以及**花钱提示**
- 圆角 `3px`；分隔一律 `1px` hairline，不用阴影
- 浮层（popover/模态）允许一层 `0 1px 0 var(--st-hairline)` + `0 8px 24px rgba(0,0,0,.35)`
- 图标 `1.5px` 线性，不填色
- 数字（seed / 步数 / 价格 / 时长 / 分辨率）**一律等宽**：`--st-mono`

**中文排版**

- 正文行宽 ≤ 32 汉字；行高 1.7；左对齐，禁止两端对齐
- 中英文/数字之间加 1px 细空格（`元 0.16` 而不是 `元0.16`）
- 标点避头尾；省略号用 `…`；破折号用 `——`

### 9.3 布局

```
┌──────────────┬──────────────────────────────────┐
│ 252px        │ 对话区                            │
│              │                                  │
│ 美术 agent    │ 会话标题 / 当前模型                │
│ [ + 新会话 ]  │  ┌────────────────────────────┐   │
│ [ 搜索会话 ]  │  │ 用户消息（右对齐气泡）       │   │
│ 今天          │  │ 助手：头像+思考过程+工具卡    │   │
│ ├ 画一只猫    │  │       + Markdown 正文       │   │
│ 7 天内        │  └────────────────────────────┘   │
│ ├ 出图测试    │                                  │
│ ──────────   │ [参考图][Agent|直出][模型][发送]   │
│ 创作/素材/风格│                                  │
│ 队列          │                                  │
│ 设置          │                                  │
└──────────────┴──────────────────────────────────┘
```

- 对话区 = 面板聊天（chat）原样搬入：左侧会话栏 + 消息流 + 底部固定输入条；
  长对话只滚消息区，输入条永远在视口底。
- **创作页不另起全局导航栏**：会话栏就是左栏，`创作/素材/风格/队列` 放在
  会话列表之后、`设置` 之上；其他页面仍用全局面板导航。
- 输入条第二行就是模型选择：`Agent 模式 / 直接生成`、语言模型树（服务→家族→模型，
  带能力标签与搜索）、思考挡位、生成模型树（供应商→图片/视频→模型）；**用户选什么
  就用什么**，会话记住选择。直出时画幅/张数/档位是 chips，选到视频模型自动换时长。
- 工具卡显示任务状态，完成后再把产物图拉进对话（点开原图）。
- 左栏固定不折叠（不需要动画，也就没有动画的错）
- 顶栏只有两样：当前位置、预算余额（等宽）

### 9.4 关键控件的具体长相

**提示词输入**

```
┌──────────────────────────────────────────┐
│ 一个女孩在海边看日落，胶片质感              │
└──────────────────────────────────────────┘
 [16:9 ▾] [×4 ▾] [胶片 ▾] [FLUX.2 ▾]   ≈ ¥0.16  [生成 ↵]
```

价格永远是**等宽 + 朱红**；超出当日预算时变 `--st-warn` 并在按钮旁写明"剩余 ¥2.40"。

**Agent 对话**：不用聊天气泡。左对齐段落 + 右侧窄操作轨，工具调用折成一行等宽小字：

```
image.generate ×4 · 8.2s · ¥0.16        [全部加入素材库]
```

agent 对话区多出两样别处没有的控件：

- **审批卡**：agent 要花钱时——做什么 / 几张 / 多少钱 / 配方摘要 / [批准] [拒绝]
- **@引用**：@素材 / @角色 / @风格 / @项目，chip 形式进输入条

**空态**：一句话 + 一个动作，不画插画。

```
素材库还是空的。     [做第一张图]
```

### 9.5 UI 始终独立，不跟随面板

Studio 是**被面板托管的实例**，不是面板的一部分 —— 打开它的时候，用户期待的是
"换了一个应用"，而不是"面板里多了一个页面"。

所以：

- **不做"跟随面板外观"**。面板是 Material You 的浅色卡片风，Studio 是暗房，
  两者混在一起只会两头不像
- 面板的导航栏不在 Studio 里出现（它是实例页，面板自己的框架在外面）
- 只有两套主题：**暗房（默认）** / **纸（亮）**，都由 Studio 自己控制
- 唯一的例外：返回面板的入口（如果面板注入了返回链接，放在左上角，样式仍由 Studio 决定）

### 9.6 首次向导与场景模板

- **首启三步**：配 key → 测连通 → 跑第一张图；每步可跳过，但默认在
- **中文场景模板**（`prompt_template.builtin`）：小红书 3:4 / 抖音 9:16 /
  公众号封面 / 电商主图 / 海报——预设尺寸 + 风格包 + 文案提示。
  即梦、万相靠这个拉新；自托管版至少内置一打

### 9.7 交互通则

- **快捷键是专业工具的底线**：`F` 收藏、`1–5` 评分、`Del` 回收站、`←/→` 浏览、
  `Enter` 重抽、`/` 搜索、`A/B` 进对比视图；全表列在设置里，可改
- **对比视图**：同配方不同 seed / 模型并排，差异参数高亮——抽卡是核心工作流
- **审片模式**：全屏 + 评分 + 淘汰，从一百张里挑五张不靠鼠标点卡片
- **粘贴即采集**：剪贴板图片 Ctrl-V 直接进素材库（走导入管线，§2.7/§2.13）
- **移动端**：桌面优先；素材库做只读浏览适配，创作不做

---

## 10. 分阶段

| 阶段 | 内容 |
|---|---|
| **P0** | `DeploymentContext` + `LocalAuthGate` + 自签 TLS + Provider SPI（**含密钥池与路由**）+ JobEngine（取消/resume/**审批门**）+ 素材库（board/搜索/血缘/**导入解析**/批量/对比视图）+ 表单生成 + 最小 mask 重绘 + 审核双端 + 审计 + 用量 + **生成标识** + **契约测试基座** |
| **P1** | LLM 对话（DeepSeek/千问/GLM）+ Agent 工具循环 + `prompt.enhance` + **风格档案/角色卡** + 提示词库 + **MCP（进）** + `TrustPanelGate` + `/api/health` `/api/manifest` + 首次向导 + 场景模板 + **草稿/正式两档** |
| **P2** | 视频（T2V/I2V/FLF2V）+ `reference` 表 + 分镜导演模式 + **音频链路（TTS/配乐/音频驱动）** + **MCP（出，给面板 agent）** + 相似图（phash）+ 参数扫描 + 智能文件夹 |
| **P3** | 多关键帧/运镜/对口型、配额与团队、ACME、导出流水线、浏览器采集扩展、可撤销分享链接 |

**P0 就要有登录门和 TLS** —— 不要等被别人托管时才想起「我们没有认证」。
**审批门也在 P0** —— agent 能花钱之前，先能刹住。

---

## 11. 风险

| 风险 | 应对 |
|---|---|
| 供应商改接口/下架模型 | `ModelSpec.deprecatedAt` + 降级；能力探测放后台定时跑；契约测试录播兜底 |
| 供应商/托管方倒闭（InvokeAI 教训） | 不依赖单一供应商；同 capability 多路由；模型与供应商解耦 |
| agent 失控烧钱 | 审批门 + 日预算双闸；每次判断落 audit |
| 密钥随数据卷泄露 | 落盘加密（主密钥派生）+ 只回显尾号 + 不进日志 |
| 异步成本失控 | JobEngine 强制并发上限 + 日预算 + 超预算拒绝并解释 |
| 素材库涨到几百 G | 缩略图强制生成、原图可设保留期、导出走打包 |
| 局部重绘坐标系 | mask 按**原图坐标**存，按模型输入尺寸重采样 |
| 中文提示词被模型忽略 | `prompt.enhance` 做结构化拆分；隐式中→英可关，结果可见可改 |
| 合规（标识办法） | 元数据默认写 + 显式水印可选；`asset.marked_ai` 可查 |

---

## 12. 与面板的集成

集成没有新机制：Studio 就是**一种品牌实例**（参考 `Brand` 的既有机制），一个特例都不加。

### 12.1 三种分发形态（同一份 jar）

| 形态 | 内容 | 什么时候用 |
|---|---|---|
| 面板自带 | `studio.jar` 作为资源打进面板 jar；安装 = 从资源解出写入 `releases/<version>/`，零下载、零网络 | 离线环境、开箱即用 |
| 下载归档 | 面板从 GitHub Releases 拉 `studio-<version>.zip`（内含 jar + `install.json` 元数据），走 `BrandInstaller` 现成的"预构建归档"通道（Octop 走的就是这条） | 在线安装、换版本 |
| 独立 jar | 用户自己下载 `java -jar` 跑（STANDALONE 形态，§1） | 不用面板的场合 |

为什么三种都轻：**jar 不需要真编译，解出来即跑**；面板自己就跑在 JVM 上，
Java 运行时必然在场——不像品牌实例还要管 Node/pnpm 那一套。

版本管理沿用品牌机制：每个版本落 `releases/<version>/`，`current` 软链指向当前版，
升级 = 解新版 + 挪软链 + 重启实例。

### 12.2 实例契约（面板侧）

| 面板侧 | 内容 |
|---|---|
| 安装 | 三种形态之一（§12.1），殊途同归到 `<brands>/studio/releases/<version>/`，写 `install.json` |
| 启动 | `java -jar studio.jar --port <p> --data <instance>/home/data --mode managed --launch-token <t>` |
| 就绪 | `GET /api/health`，超时即判失败 |
| 打开 | `/i/<instanceId>/`（token 挂载点即可，**不需要固定门**） |
| 代理 | 剥前缀 + `Host` 透传 + 注入 `X-Studio-Token`；**不做任何 HTML/JS 改写** |
| 停止 | `SIGTERM`，等 `stopWaitSeconds` |
| 升级 | 换 release 目录 + 挪 `current` 软链 + 重启实例 |

> 对比 open-design：**同样的代理，不同的结局**。
> 差别只在于 Studio 的 SPA 是相对路径 + `<base>` 写的，
> 它的 router 不会把地址栏写到 `/projects/...` 去。

面板侧的另一层集成是 §0.1 的第二层：面板里的 agent 实例经反代访问
`/api/mcp`，把 Studio 当工具用——这条路不需要面板为 Studio 写任何特例。

---

## 13. 待定

- ~~是否做分层画布（智能画布级）~~ → **已定**：做「参考板 + 重绘」**轻画布**；
  分层合成画布不做（与"API 客户端"定位冲突，工期翻倍，InvokeAI 的坑不踩第二遍）
- 多用户模型的深度（P3 还是 P1）
- 是否内置社区/分享（社区不做；P3 只给可撤销的分享链接）
