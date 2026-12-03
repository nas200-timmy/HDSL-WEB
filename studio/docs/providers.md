# 图像 / 视频 API 对接

Studio 的所有媒体供应商都是**原生 HTTP**，不依赖任何外部 CLI。市面上的 API
形态基本是三类：

1. **OpenAI 兼容同步**：`POST /v1/images/generations`，一次返回图片（百炼、
   SiliconFlow、OpenAI、多数聚合网关）。
2. **异步任务**：`POST` 建任务拿 id → `GET` 轮询 → 下载 URL（阿里万相、
   火山方舟、Runway、Luma、Vidu、MiniMax、PixVerse）。
3. **队列 / 特殊鉴权**：fal 的 `queue.fal.run`、可灵的 AK/SK + JWT 签名。

## 已原生接入

| 供应商 | 能力 | 建任务 | 轮询 | 鉴权 |
|---|---|---|---|---|
| 千问 MaaS（订阅 `qianwen` / 按量 `qianwen-paid`） | T2I/T2V/I2V/FLF2V | `/api/v1/services/aigc/video-generation/video-synthesis`；图片 `/api/v1/services/aigc/multimodal-generation/generation` | `GET /api/v1/tasks/{id}` | `Bearer` |
| 阿里云百炼 | T2I | `/compatible-mode/v1/images/generations` | 同步 | `Bearer` |
| 火山方舟（Seedance） | T2V | `/api/v3/contents/generations/tasks` | `GET .../tasks/{id}` | `Bearer` |
| Runway | T2V/T2I | `/v1/text_to_video`、`/v1/text_to_image` | `GET /v1/tasks/{id}` | `Bearer` + `X-Runway-Version` |
| Luma（Ray） | T2V | `/dream-machine/v1/generations` | `GET .../generations/{id}` | `Bearer` |
| Vidu | T2V | `/ent/v2/text2video` | `GET /ent/v2/tasks/{id}/creations` | `Token` |
| 可灵 Kling | T2V | `/text-to-video/{model}`（新版，模型在路径） | `GET /tasks?task_ids={id}` | `Bearer` |
| MiniMax（海螺） | T2V | `/v1/video_generation` | `GET /v1/query/video_generation` + `/v1/files/retrieve` | `Bearer` |
| MiniMax H3 Image（`minimax-image`） | T2I | `/v1/images/generations` | 同步 | `Bearer` |
| fal | T2I/T2V | `queue.fal.run/{model}` | 队列状态 / 结果 | `Key` |
| SiliconFlow | T2I | OpenAI 兼容图片接口 | 同步 | `Bearer` |
| ComfyUI | 工作流 | 面板实例的 `/prompt` | `/history` | 无（loopback） |

对应实现：`studio/src/main/java/org/hdsl/studio/provider/`（`qianwen`、`bailian`、
`preset`、`minimax`、`fal`、`siliconflow`、`comfyui`）。

## MiniMax H3 Image（面板账户自动继承）

- 接口：`POST https://api.minimax.cn/v1/images/generations`（OpenAI 风格，同步）。
- 请求体：`{model: "MiniMax-H3-Image" | "MiniMax-H3-Image-Highspeed", prompt,
  size: "宽x高" | "auto", n: 1..10, response_format: "url", output_format:
  "png"|"jpeg"|"webp"}`；`size=auto` 时用 `aspect_ratio` + `area`。
- 返回：`{data:[{url, size, revised_prompt} | {error:{code,message}}], usage:
  {generated_images,...}}`；部分失败仍返回 200，要逐项看 `data[].error`。
- key：MiniMax Go 套餐含 H3 Image、不含 H3 视频。供应商 id 为
  `minimax-image`（视频预设仍是独立的 `minimax`）。Studio 启动时若发现面板账户
  vendor 以 `minimax` 开头或 base 指向 `api.minimax.cn`，自动把同一个 key 播种到
  `media:minimax-image`，不要求用户再配一次。
- 套餐限制：Go / 入门 Token Plan 选 `MiniMax-H3-Image-Highspeed` 会返回
  HTTP 402 + `insufficient_balance_error` + 2068（「当前 Token Plan 套餐等级不支持
  该模型」）。所以模型选择器默认只列标准 `MiniMax-H3-Image`；确认套餐支持后在设置里
  打开 `media.minimax.highspeed`，才会列出 Highspeed。
- 错误归一：HTTP 402 里的 2068 / `insufficient_balance_error`、200 响应里的
  `base_resp.status_code=2068`、以及 `data[].error` 的 2068 都映射成
  `plan_unsupported`（不可重试），文案明确说「套餐等级不支持」，不再显示成通用
  provider 错误。
- 视频预设 `minimax` 在用户显式配置视频 key 之前不列模型（面板继承的 Go 账户只播种
  图片 key）；提交遇到 2068 同样落 `plan_unsupported`，不会按
  `provider_unavailable` 重试。`MiniMax-Hailuo-02` 只支持 6/10 秒、H3 走 `/v2`
  端点仍是 TODO，等有视频权益的账号再校准。

## 待接

| 供应商 | 形态 | 备注 |
|---|---|---|
| PixVerse | 异步 | `app-api.pixverse.ai/openapi/v2/video/text/generate`，`API-KEY` 头 |
| Google Veo | 长任务 | `:predictLongRunning` + `operations/{id}` |
| OpenAI 图像 | 同步 | `gpt-image-1` 返回 b64，已有 OpenAI 兼容供应商可覆盖 |
| Replicate | 异步 | `/v1/predictions` + `output` 数组 |
| Stability / Ideogram / Recraft | 同步 | OpenAI 风格或自定义 JSON |

## 新增一家要多少代码

`PresetVideoProvider` 把差异收在一个 `Style` 分支里（建任务路径、请求体、
轮询路径、状态字段、结果字段），新增一家 ≈ 40 行；不需要装 SDK 或 CLI。

## 参考文档

- 火山方舟创建任务：https://docs.volcengine.com/docs/ark/create-video-generation-task-api?lang=zh
- Runway API：https://docs.dev.runwayml.com/guides/using-the-api
- Luma：https://docs.lumalabs.ai/docs/video-generation
- MiniMax 视频：https://platform.minimaxi.com/docs/guides/video-generation
- fal 队列：https://fal.ai/docs/documentation/model-apis/inference/queue
