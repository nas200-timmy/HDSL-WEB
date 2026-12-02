# HDSL Studio

自托管、中文优先的 AI 美术生产台：**Agent 驱动**——通用大模型编排图像/视频/音频生成，
所有产物自动进素材库，每个产物都带着它的完整配方。

[![license](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)

## 定位

**是**：一个带 Agent 的 API 客户端。它不跑模型，只调别人的 API（图像/视频/语言/音频）。
**不是**：别人写的工作台。不嵌入第三方 UI，不托管节点图——画布与编辑自己写。

三条边界（写死，[docs/studio.md](docs/studio.md) §0）：

1. **不接第三方前端**——只接 API
2. **自己拥有 origin 根**——前端全部相对路径 + hash 路由，任何挂载点天然可用
3. **每个产物必须有完整 provenance**——什么模型/什么参数/哪个种子，全部落库

Agent 是一等公民（三层）：Studio 自己就是 agent（DeepSeek/千问/GLM 编排生成）；
面板上的 agent 实例（Kimi Code、dsh 等）能经 MCP/REST 驱动它；它的 agent 也能吃外部 MCP 工具。

## 特性现状

| 已落地 | 在路上 |
|---|---|
| 双部署形态（独立 / 面板托管） | fal / kling 供应商与视频链路（P2） |
| 自签 TLS + 本地账号 + 登录限流 | 分镜导演、音频链路（P2） |
| **LLM 对话 + Agent 工具循环**（DeepSeek/千问/GLM，SSE） | MCP 进向（agent 吃外部工具，P2） |
| **审批门**：agent 花钱挂起等批准，对话流内出审批卡 | 多关键帧/运镜/对口型（P3） |
| Provider SPI + placeholder + **siliconflow**（Kolors/FLUX.1） | |
| JobEngine：幂等、审批门、取消、重试、重启对账、**seed 扫描** | |
| 素材库：内容寻址、缩略图、主色、phash 相似图、回收站 | |
| 板（normal/**smart 规则**）+ 批量 + 检查器 + **对比视图** | |
| **导入**（PNG 内嵌配方解析回填）/ **导出**（zip + manifest） | |
| **最小 mask 重绘**（涂抹画布，血缘成树） | |
| **风格档案 / 角色卡**（agent 点名即用的风格与角色一致性） | |
| **审核双端**（本地关键词兜底 + 供应商映射，全程 audit） | |
| **MCP server**：面板 agent 实例的驱动入口 | |
| 密钥保险库（AES-GCM 落盘、只回显尾号）+ 用量汇总页 | |
| 草稿/正式两档 + 首次向导 + 中文场景模板 | |

完整分阶段定义见 [docs/studio.md](docs/studio.md) §10。

## 快速开始

容器（推荐，一条命令）：

```bash
docker compose up -d --build      # 或：docker build -t hdsl-studio . && docker run -d -p 3080:3080 -v studio-data:/data hdsl-studio
```

打开 `https://localhost:3080/`（自签证书需确认例外），首启走初始化向导。开发试跑可在
compose 里打开 `command: ["--port", "3080", "--no-tls"]` 用纯 HTTP。

裸机需要 JDK 21+。构建（前端会自动装好打进 jar，目标机不需要 Node）：

```bash
./gradlew jar
```

运行（独立部署）：

```bash
java -jar build/libs/studio.jar --port 3080 --data ~/.hdsl-studio
```

首启生成自签证书并在控制台打印 SHA-256 指纹；浏览器打开 `https://localhost:3080/`，
确认证书例外后走初始化向导建管理员账号。开发模式可加 `--no-tls` 免证书确认。

内置 `placeholder` 演示供应商（确定性渐变图），不配任何 API key 就能把
生成 → 队列 → 素材库全链路跑通。

## 部署形态

同一份 jar，三种跑法（[docs/studio.md](docs/studio.md) §1、§12）：

| 形态 | 启动 | 认证 |
|---|---|---|
| 独立部署 | `java -jar studio.jar --port 3080 --data <目录>` | 本地账号 + 会话 + 限流 |
| 面板托管 | 面板传入 `--port --data --mode managed --launch-token <t>` | loopback + 启动令牌 |
| 面板自带 | studio.jar 打进面板 jar，解出即装（未来） | 同上 |

被托管时面板反代到 `127.0.0.1:<port>`、剥掉 `/i/<id>` 前缀、注入 `X-Studio-Token`；
就绪探测走 `GET /api/health`，自述能力走 `GET /api/manifest`。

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
SQLite（元数据）+ 内容寻址文件库（产物/缩略图）
```

## 开发

```bash
./gradlew test                 # 后端测试
# 界面在面板仓库的 web/src/studio/：改那边，跑面板的 npm run dev
cd web && npm run typecheck    # 前端类型检查
```

详见 [docs/development.md](docs/development.md)；REST 接口见
[docs/api.md](docs/api.md)；设计契约与功能对标见 [docs/studio.md](docs/studio.md)。
版本历史见 [CHANGELOG.md](CHANGELOG.md)。

## 许可

[GPL-3.0-or-later](LICENSE)
