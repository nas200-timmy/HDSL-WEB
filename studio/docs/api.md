# REST 接口契约

> **路径说明**：面板里的页面永远通过实例挂载点访问——把下表的 `/api/…`
> 读作 `/i/<instanceId>/api/…`（面板剥掉 `/i/<id>` 再转发给进程）。
> 直接跑 `studio.jar` 调试时才是裸 `/api/…`。

> 已实现子集。完整契约（含未实现部分）以 [docs/studio.md](studio.md) §6 为准；
> 本文是「现在就能调」的清单。所有错误返回 `{error, message}`，`error` 是分类码
> （决定能否重试）：`rate_limited` `provider_unavailable` `moderation_blocked`
> `invalid_params` `insufficient_balance` `budget_exceeded` `content_policy`
> `unauthorized` `setup_required` `internal`。

## 认证

除 `/api/health`、`/api/auth/login`、`/api/auth/setup` 外，所有 `/api/*` 过门禁
（§1.2）。standalone 用会话 cookie（`st_session`），managed 用 `X-Studio-Token`。

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/health` | 就绪探测：`{status, version, uptimeMs}`，**免认证** |
| `GET` | `/api/manifest` | 自述能力：`{id, version, mode, capabilities[], providersConfigured}` |
| `GET` | `/api/auth/me` | `{authenticated, name, setupRequired}` |
| `POST` | `/api/auth/setup` | 首启建管理员；有账号后永久关闭；managed 模式整体 403 |
| `POST` | `/api/auth/login` | `{username, password}`；限流 15 次/5 分钟 → 锁 10 分钟 |
| `POST` | `/api/auth/logout` | 销毁会话 |

## 对话与语言模型（Agent）

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/api/chat` | SSE 流式对话（agent 工具循环）。事件：`meta`（会话 id）、`delta`（文本增量）、`tool`（工具调用一行，含审批态）、`done`、`error`。会话与消息落库 |
| `GET` | `/api/chat/conversations` | 会话列表 |
| `GET` | `/api/chat/conversations/{id}` | 会话消息 |
| `GET` | `/api/llm` | 三份内置 profile（DeepSeek/千问/GLM）+ 配置状态；key 只回显尾号 |
| `POST` | `/api/llm/keys` | 加/换 key：`{profile, key, baseUrl?, model?}`；落盘 AES-GCM 加密 |
| `POST` | `/api/llm/keys/delete` | 删除 key |
| `POST` | `/api/llm/test` | 连通性测试，回延迟与回声 |

Agent 工具（§4.3）：`prompt_enhance`（中文口语→结构化提示词）、`image_generate`
（花钱，过审批门）、`asset_search`。工具名用下划线（OpenAI 工具名禁点号）。

## 供应商

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/providers` | 目录：id、capabilities、models（含 inputSchema、pricing、中文能力标签） |
| `POST` | `/api/providers/estimate` | 生成前预估价：`{kind, provider, model, params}` → `{cents}` |

## 任务

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/api/jobs` | 建任务。**必须带 `clientRequestId`**（幂等键，重复提交回同一个任务）。`actor=user` 直接入队；`actor=agent` 超审批阈值挂 `AWAITING_APPROVAL`，超日预算拒绝 |
| `GET` | `/api/jobs?state=&limit=` | 列表，按创建时间倒序 |
| `GET` | `/api/jobs/{id}` | 单个（含 `queuePosition`、`progress`、成本） |
| `POST` | `/api/jobs/{id}/cancel` | 取消（QUEUED/RUNNING） |
| `POST` | `/api/jobs/{id}/approve` `/reject` | 审批门（§4.4） |
| `GET` | `/api/job-events/{id}` | SSE 进度流；`?topic=jobs` 订阅整个队列 |

状态机（§7）：`AWAITING_APPROVAL → QUEUED → RUNNING → DONE / FAILED / BLOCKED`，
另有 `CANCELLED` `REJECTED` `UNKNOWN`（重启对账中）。

## 素材

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/assets` | 搜索：`q`（提示词/标签）、`kind`、`board`、`favorite=1`、`rating`、`color`、`trash=1`、`limit`、`offset` |
| `GET` | `/api/assets/{id}` | 单个（含完整配方：prompt/model/seed/paramsJson/血缘） |
| `GET` | `/api/assets/{id}/file` `/thumb` | 原图 / 缩略图（内容寻址，immutable 缓存） |
| `GET` | `/api/assets/{id}/lineage` | 血缘：父链一跳 + 直接子代 |
| `POST` | `/api/assets/{id}/meta` | 更新 `{favorite?, rating?, tags?}` |
| `POST` | `/api/assets/{id}/delete` `/restore` | 回收站（软删除）与恢复 |
| `POST` | `/api/assets-batch` | 批量：`{assetIds, action: favorite|unfavorite|delete|restore|tag, tags?}` |
| `GET` | `/api/boards` / `POST /api/boards` | 板列表 / 新建（`kind: normal|smart`，smart 带 rule） |
| `POST` | `/api/boards/{id}/assets` | 成员增删 `{assetIds, remove?}`（normal 板） |
| `POST` | `/api/boards/{id}/delete` | 删板 |
| `POST` | `/api/import` | 批量导入（multipart，字段 `files`）；自动解析 PNG 内嵌配方（A1111 `parameters` / ComfyUI `prompt`，tEXt/iTXt/zTXt）回填 |
| `GET` | `/api/export?ids=a,b,c` | zip 打包：命名模板 + `manifest.json`（完整配方随包走） |

## 用量与模板

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/usage?from=&to=` | 花销汇总：总额 / 按供应商×模型×类型 / 按天，默认近 30 天 |
| `GET` | `/api/prompts` | 提示词模板库（内置场景模板在前） |
| `POST` | `/api/prompts` | 用户自建模板 `{scene, name, body}` |
| `POST` | `/api/prompts/{id}/delete` | 删用户模板（builtin 不可删） |

| `POST` | `/api/jobs/sweep` | 参数扫描：seed 连扫 2–16 张原子入队，`sweepId` 幂等 |
| `GET` | `/api/assets/{id}/similar` | phash 相似图（汉明距离升序，`threshold` 可调） |
| `GET/POST` | `/api/styles` `/api/characters` | 风格档案 / 角色卡（`/{id}/delete` 删除） |
| `POST` | `/api/mcp` | MCP server（JSON-RPC 2.0：initialize/ping/tools/list/tools/call） |
| `GET/POST` | `/api/mcp-servers`（`/refresh`、`/{id}/delete`） | MCP 进向：外部 server 登记与工具刷新 |
| `POST` | `/api/webhooks/{provider}` | 供应商回调：验签 + 去重 + 幂等（**免会话门禁**，走签名） |

`/api/boards` 的 smart 板：`rule_json` 支持 `q` `kind` `favorite` `minRating` `color`，
现查现算不落成员表；`?board=<smart-id>` 在 `/api/assets` 直接生效。

## 尚未实现（按分阶段）

P3：多关键帧/运镜/对口型（随真实视频供应商打磨）、配额与团队、ACME、
导出流水线、浏览器采集扩展。kling 直连（volc-jimeng）按需在 fal 之后补。
