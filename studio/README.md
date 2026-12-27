# HDSL Studio

自托管、中文优先的 AI 美术生产台：**Agent 驱动**——通用大模型编排图像/视频/音频生成，
所有产物自动进素材库，每个产物都带着它的完整配方。

[![license](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)

## 定位

**是**：**面板里的一页 + 一个纯 API 后端进程**。界面在 HDSL-WEB 的
`web/src/studio/`（路由 `/studio/<id>`）；本仓库的 `studio.jar` 只提供 REST/SSE，
由面板按品牌实例启停。它不跑模型，只调别人的 API（图像/视频/语言/音频）。

**不是**：独立 Web 应用。没有自己的 SPA、登录页、主题或导航壳，也不是重度音视频
工作台——工作流与批量交给面板里的 ComfyUI（Studio 启动时自动把它的地址接成供应商）。

三条边界（写死，[docs/studio.md](docs/studio.md) §0）：

1. **界面只有面板这一份**——Studio 自己的 React SPA 已删除
2. **进程只出接口**——根路径 404；非 `/api` 的旧挂载由面板 302 回 `/studio/<id>`
3. **每个产物必须有完整 provenance**——什么模型/什么参数/哪个种子，全部落库

Agent 是一等公民（三层）：Studio 自己就是 agent（用面板账户的语言模型编排生成）；
面板上的 agent 实例（Kimi Code、dsh 等）能经 MCP/REST 驱动它；它的 agent 也能吃外部
MCP 工具，并通过 `comfyui_workflow` 直接查节点、拼工作流、提交面板里运行中的 ComfyUI。
CLI 代打（把其他 agent 实例当工具自动执行）已移除。

## 特性现状

| 已落地 | 在路上 |
|---|---|
| **面板页**：`/studio/<id>`（创作/素材/队列/设置），复用面板聊天布局 | |
| **实例进程**：managed + 启动令牌，面板启停/升级 | |
| **ComfyUI 工作流**：`comfyui_workflow` 查 object_info、校验并提交 API/UI 工作流、轮询产物 | |
| **账户继承**：启动时从面板取账户（内存态），语言模型不再单独配 key | |
| **LLM 对话 + Agent 工具循环**（SSE） | 风格页：列表与编辑 |
| **审批门**：agent 花钱挂起等批准，对话流内出审批卡 | 视频链路完善（FLF2V/I2V/音频驱动） |
| Provider SPI + placeholder + siliconflow / fal / qianwen / bailian / comfyui | 分镜导演、音频链路（P2） |
| JobEngine：幂等、审批门、取消、重试、重启对账、**seed 扫描** | 多关键帧/运镜/对口型（P3） |
| 素材库：内容寻址、缩略图、主色、phash 相似图、回收站 | |
| 板（normal/**smart 规则**）+ 批量 + 检查器 | |
| **导入**（PNG 内嵌配方解析回填）/ **导出**（zip + manifest） | |
| **最小 mask 重绘**（涂抹画布，血缘成树） | |
| **风格档案 / 角色卡**（后端与工具已通） | |
| **审核双端**（本地关键词兜底 + 供应商映射，全程 audit） | |
| **MCP server**：面板 agent 实例的驱动入口 | |
| 媒体密钥保险库（AES-GCM 落盘、只回显尾号）+ 用量汇总页 | |

完整分阶段定义见 [docs/studio.md](docs/studio.md) §10。

## 快速开始

**界面在面板里。** Studio 现在是 HDSL-WEB 的一页（`/studio/<实例id>`），本仓库只出
API 后端进程：面板安装内嵌的 `studio.jar`、按品牌实例启停它，页面通过
`/i/<id>/api/*` 与它通信。

从源码构建（只需要 JDK 21，没有 npm 步骤）：

```bash
./gradlew jar      # -> build/libs/studio.jar
```

想单独跑后端调试（没有界面，只有接口）：

```bash
java -jar build/libs/studio.jar --port 3080 --data ~/.hdsl-studio
```

内置 `placeholder` 演示供应商（确定性渐变图），不配任何 API key 就能把
生成 → 队列 → 素材库全链路跑通。

## 部署形态

Studio 只有一种用户可见形态：**面板里的品牌实例**。进程层面有两种跑法
（[docs/studio.md](docs/studio.md) §1）：

| 形态 | 启动 | 认证 |
|---|---|---|
| 面板托管（唯一界面形态） | 面板传入 `--port --data --mode managed --launch-token <t>` | loopback + 启动令牌 |
| 独立后端（调试用，无界面） | `java -jar studio.jar --port 3080 --data <目录>` | 本地账号 + 会话 + 限流 |

被托管时面板反代到 `127.0.0.1:<port>`、剥掉 `/i/<id>` 前缀、注入 `X-Studio-Token`；
就绪探测走 `GET /api/health`，自述能力走 `GET /api/manifest`。面板把
`/i/<id>/` 的非 API 请求 302 到 `/studio/<id>`，旧 SPA 已经删除。

## 环境变量 / 命令行

| 命令行 | 环境变量 | 默认 | 说明 |
|---|---|---|---|
| `--port` | `HDSL_STUDIO_PORT` | `3080` | 监听端口 |
| `--data` | `HDSL_STUDIO_DATA` | `~/.hdsl-studio` | 数据根（库、素材、证书全在里面） |
| `--mode` | `HDSL_STUDIO_MODE` | `standalone` | `standalone` / `managed` |
| `--launch-token` | `HDSL_STUDIO_LAUNCH_TOKEN` | — | managed 必填 |
| `--host` | — | standalone `0.0.0.0` / managed `127.0.0.1` | 监听地址 |
| `--no-tls` | — | 关 | 仅 standalone：开发模式纯 HTTP |
| `--job-concurrency` | — | `2` | 生成任务并发上限 |
| `--agent-approve-above` | — | `100`（¥1.00） | agent 单次审批阈值（分） |
| `--agent-daily-cap` | — | `5000`（¥50.00） | agent 当日预算上限（分） |

## 架构

```
面板 SPA 的 /studio/<id> 页面（HDSL-WEB/web/src/studio/）
  │  /i/<id>/api/*（面板反代）
Java 21 + Jetty 12 · 单 jar（纯 API 后端）· 虚拟线程
  ChatService ─► AgentLoop ─► ToolRegistry ─► JobEngine ─► Provider SPI
                     │            │              │
                     │            │              └─► ArtifactStore（内容寻址）
                     │            └─► McpClient（外部工具，P1）
                     └─► LlmProvider SPI（OpenAI 兼容，P1）
  McpServer ◄── 面板里的 agent 实例经反代驱动（P2）
纯 Java H2（元数据）+ 内容寻址文件库（产物/缩略图）
```

## 开发

```bash
./gradlew test                 # 后端测试
# 界面在面板仓库的 web/src/studio/：改那边，跑面板的 npm run dev
# 前端类型检查在面板仓库：cd HDSL-WEB/web && npx tsc --noEmit
```

详见 [docs/development.md](docs/development.md)；REST 接口见
[docs/api.md](docs/api.md)；设计契约与功能对标见 [docs/studio.md](docs/studio.md)。
版本历史见 [CHANGELOG.md](CHANGELOG.md)。

## 许可

[GPL-3.0-or-later](LICENSE)
