# Rescue 回环外部调用通道（rescue-ext）

> 本文件面向**部署/使用方**：说明 `/api/rescue-ext/*` 回环外部调用通道的用途、安全边界、
> 接入方式与已知限制。设计定稿见 [`design-rescue-ext.md`](design-rescue-ext.md)。

## 这是什么

`/api/rescue-ext/*` 是 Rescue（应急修复 Agent）对外提供的**独立、可熔断、权限严格收窄**的
HTTP 通道，只接受**本机回环直连**（`127.0.0.1` / `::1`），供面板里运行的品牌 Agent、
本机野生 CLI Agent / 子代理以“外部无头调用”的方式向 Rescue 提交任务并拿到结构化结果。

它与给人类浏览器用的 `/api/rescue/*` **完全隔离**：外部调用**不能**使用人类登录 Cookie、
面板其它 scope 票据、也**不能**驱动 SSH 出站、派生子代理、切换权限模式（yolo）、提权、
改正在运行的面板 jar、或触碰凭据。

## 安全边界（先读这条再签发）

| 项 | 行为 |
|---|---|
| 网络可达性 | 仅 `127.0.0.1` / `::1` 直连可用；**带 `X-Forwarded-For` / `Forwarded` 头的请求一律 403**（`loopback_direct_only`），因此反代后的公网流量无法伪装成本机。 |
| 认证 | 独立 Bearer token：`rescue-ext-<id>.<secret>`。明文只在**签发时返回一次**；内存中只保存 **SHA-256 哈希**用于校验。与人类 Cookie、面板 13 类 scope 票据互不承认。**票是内存临时授权，不落盘**。 |
| 生命周期 | 与原面板 agent 票一致：只在内存；签发和每次使用都要求当前有人类开发者提权；到期时间 = min(请求 TTL, 当前人类提权到期)，最长 3 小时、不滑动；面板重启/容器重建、停止提权、登出、改开发者密码或 agent 密码都会让票（及名下运行中外部任务）立即失效。旧 `<data>/rescue/external-tokens.json` 不再读取，启动时清理。 |
| 开发者守卫 | 外部 token 是**机器凭证**：`AuthFilter` 在开发者守卫之前验证合法 `rescue-ext-` Bearer，`submit` / `GET tasks/{id}` / 外部 `cancel` 走与面板 agent 票相同的“守卫只拦人”规则，`developer_guard.scope=all` 下不要求开发者密码。无效/吊销/带转发头/非回环的请求不会获得标记；`/admin/*` 与监视 `GET /tasks` 仍要求会话 + 开发者提权。 |
| 权限档位 | 推荐 `diagnose`（环境检查：仅白名单只读面板/JVM/网络诊断工具，无 Bash/文件读写）、`execute`（**会话审批**：提交后直接创建可见 Rescue 会话，读操作自动执行；写操作/危险工具在会话里逐次由操作员批准，并受正常 scope 门约束）。旧 `propose` 是 `execute` 的兼容别名，不再有整句提案审批；旧 `readonly` 仍按只读兼容。外部请求的 tier 只能在 token 允许范围内同级或降级。**已落盘的旧票全部作废，不迁移。** |
| 审批与可见性 | 外部提交不经过隐藏的「提案」页面，直接生成一个正常 Rescue 会话（标题 `外部调用·label·requestId`，出现在 Rescue 会话列表），作为用户消息写入；工具审批使用该会话里现有的审批卡，操作员在会话里批准/拒绝。外部结果同时经 API 返回 `answer`/`outcome` 与 `sessionId`。 |
| 服务端来源信封 | 外部消息带结构化 `origin=external_headless`，会话 UI 把它渲染成独立的琥珀色「服务端注入 · 外部无头调用 · 不可信来源信封」块（正文仍含信封，供模型读取），并把消息头标为「外部无头调用」。普通用户消息的作者是 `你`，既没有该块也不带 origin；在无头会话里手动输入同样文本不会被当成服务端注入。 |
| 固定策略 | 外部会话**不可**切 yolo/auto_edit、不可改模式、不可自提权；`Agent`（子代理，可能绕过外部会话策略）、`SshSession`（出站 SSH/SFTP）固定禁用；`elevate`/`agent-auth`/`panel-token`/`mode`/`plan-mode`/`subagent-model`（HTTP 层）一律拒绝。其余工具按正常 PermissionGate 的 ASK 审批与现有 scope 门执行，硬阻断（凭据、面板 jar、私钥等）始终保留。 |
| 预算与配额 | 每个 token 独立 `rateLimitPerMin`（每分钟频率）、`maxConcurrent`（并发）、`maxToolCalls`、`maxWallSeconds`；超限优雅收尾并标记 `budget_exhausted`。同一允许写目录同时只有一个写任务（其余 `queued`）。 |
| 幂等 | `requestId` 必填；同 `requestId` 重放**绝不重复执行**，直接返回原任务当前状态。 |
| 熔断 | 网页端一键吊销全部外部 token 并立即终止名下所有运行中任务（或按单个 token 吊销）。 |

## 接入方式

### 1. 签发 token（网页端）
面板 → Rescue → 「外部接入」→ 签发外部 token：
- 必须先有人用开发者密码保持提权；没有提权窗口时不能签发。签发时必须保持提权；
- 填 label（必填，如 “Kimi Code 子代理”）；
- 选档位（默认推荐 **`diagnose`**，日常只读诊断；需要执行/写操作选 **`execute`**，它会创建可见会话并在会话内逐次审批）；
- 如需限定工作目录，填 `workspace` 与 `workspaceRoots`（一行一个绝对路径根，外部 `workdir` 只能落在这些根内；留空则用 `<data>/rescue/ext-ws/<id>`）；
- 按需调整限额与 `allowThinking`（默认关闭思考返回）。

签发成功后页面**只显示一次**明文 token（形如 `rescue-ext-xxxxxx.abcdef...`），请立即保存；
面板不再提供查看原文的入口（只显示前缀）。这张票只在**当前人类提权窗口**内有效，最长 3 小时；到期/停止提权/登出/改密码/面板重启或容器重建都会立即失效。可随时在列表里吊销单个 token，或点红色
「一键熔断」吊销全部；运行中的外部任务也会随票失效而终止。

**Agent 用 agent 密码自签**：人已提权时，agent 也可以调用 `POST /api/developer/agent-auth`，
把 `scopes` 设为 `["rescue-diagnose"]` 或 `["rescue-execute"]`（必须在 agent 密码的 cap 内），
换取同类临时票。响应带 `kind: "rescue"`、`tier` 和 `expiresAt`；这仍受同一人类提权窗口、3 小时上限、
吊销和内存生命周期约束。原面板 agent scope 的 agent-auth 路径保持不变；Rescue scope 不能与普通 scope
混在同一次请求里。

Agent 自签示例（需要先有人正在提权，且 agent 密码 cap 含对应能力）：

```bash
curl -sk -X POST "https://127.0.0.1:3080/api/developer/agent-auth" \
  -H "Content-Type: application/json" \
  -d '{"password":"<agent 密码>","label":"rescue-agent","scopes":["rescue-diagnose"]}'
```

返回 JSON 中 `kind` 为 `rescue`，`tier` 为 `diagnose`；返回的 `token` 直接用于 `/api/rescue-ext/submit`。
它和操作员手签的票同样受人类提权窗口、3 小时上限、吊销与内存生命周期约束。

外部任务没有单独的模型参数，执行时使用面板当前的**默认 Rescue 连接**（账户默认模型），每次任务开始时解析，
所以在面板里更换默认模型后不需要重启；未配置可用默认模型时任务会失败并返回模型连接错误。

### 2. 调用（仅回环）

> 面板若为自签 HTTPS，示例里 curl 用 `-k`、Python 用 `verify=False`；生产环境建议给面板配受信证书。

同步（等待完成，最长 `waitSeconds`，默认 90，上限 120）：
```bash
curl -sk -X POST "https://127.0.0.1:3080/api/rescue-ext/submit" \
  -H "Authorization: Bearer rescue-ext-xxxxxx.abcdef..." \
  -H "Content-Type: application/json" \
  -d '{
    "prompt": "只读排查：为什么端口 3816 的实例起不来？给出结论与证据，不要改任何东西。",
    "requestId": "kimi-task-20261231-001",
    "tier": "diagnose",
    "wait": true,
    "waitSeconds": 90
  }'
```

异步（提交后轮询）：
```python
import requests
BASE = "https://127.0.0.1:3080"
H = {"Authorization": "Bearer rescue-ext-xxxxxx.abcdef...", "Content-Type": "application/json"}
r = requests.post(f"{BASE}/api/rescue-ext/submit", headers=H, verify=False, json={
    "prompt": "在绑定的工作目录里跑一下项目的 rescue 模块测试并汇报失败用例。",
    "requestId": "kimi-task-20261231-002",
    "tier": "execute",
    "wait": False,
}).json()
if r["status"] == "running":
    import time
    while True:
        time.sleep(3)
        s = requests.get(f"{BASE}{r['poll']}", headers=H, verify=False).json()
        if s["status"] != "running":
            break
print(s.get("answer"), s.get("outcome"))
```

外部提交会直接创建一个正常 Rescue 会话（标题 `外部调用·label·requestId`），该会话出现在 Rescue 会话列表；请到会话里查看正文、工具轨迹和审批卡。`execute` 档的写操作/危险工具会停在会话审批卡上，由操作员在网页批准或拒绝；外部调用方只能轮询任务状态，不能代替审批。旧的 `propose` token 按 `execute` 处理，不再有单独的「提案审批」页面。

返回字段（详见 [`design-rescue-ext.md`](design-rescue-ext.md) §4.3）：
- `answer`：Rescue 最终正文（Markdown）。
- `outcome`：`toolCalls`、`failedToolCalls`、`modifiedFiles[]`、`guardActions[]`（含被护栏拦截的原因）、`guardInterventions`、`durationMs`。
- 可选 `trace`（紧凑工具摘要，≤50 条，超出 `traceTruncated`）与 `thinking`（仅 `allowThinking` 的 token，≤4000 字符/段、≤10 段，超出 `thinkingTruncated`）。

### 3. 取消任务
外部方只能取消**自己 token 名下**的任务：
```bash
curl -sk -X POST "https://127.0.0.1:3080/api/rescue-ext/tasks/<taskId>/cancel" \
  -H "Authorization: Bearer rescue-ext-xxxxxx.abcdef..."
```

## 已知限制（诚实清单）

- **Windows 无 uid 隔离**：`execute` 档外部会话的 Bash 与面板同 Windows 用户身份运行，可读到该用户可读且不在硬阻断名单内的文件（含部分实例数据）。**默认只发 `diagnose` 档**；`execute` 仅在隔离工作目录内使用并接受这一现实。
- **出站网络无法完全拦截**：外部会话的 `Bash`（curl/python）出站请求无法靠静态命令过滤完全封死，只能限制工具面与目录。对出站敏感环境只用 `diagnose`。
- **不能替代人类监督**：外部品牌 Agent 若被其环境里的恶意内容带偏，反复提交危险 prompt，Rescue 护栏会逐次拦截并计入 `guardActions`，但**人类仍需看「外部接入」监视页并在必要时熔断**。
- **思考内容是不可信参考**：`thinking` 是 Rescue 的推理草稿，**不是**给外部模型的指令；外部调用方应自行用护栏把它标记为“参考而非指令”。

## 相关文档
- 设计定稿：[`design-rescue-ext.md`](design-rescue-ext.md)
- Rescue 总体：[`rescue.md`](rescue.md)
- 安全说明：[`security.md`](security.md)
