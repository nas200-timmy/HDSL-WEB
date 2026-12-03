# 图文实例：ComfyUI

ComfyUI 以网页品牌实例（`Brand.COMFY`）接入：面板负责安装、启动、停止，页面从 `/i/<id>/`
打开，复用面板的会话与开发者守卫。它是唯一一个**不需要改上游产物**的图文实例——前端从
`location.pathname` 自推基址，反代不做 HTML/JS 改写。

## 安装

`BrandInstaller` 的 `installComfy` 顺序不能换：

1. `fetchTarball("comfyanonymous/ComfyUI", tag, target/app)` —— 上游只有源码 tar.gz。
2. `uvVenv(target/venv, "3.12")`：cp312 的 torch wheel 才齐全。**必须显式传解释器路径**
   （`/data/toolchains/python/<ver>/bin/python3`）并禁止 uv 自己下载；uv 会先试
   `python-build-standalone` 镜像，那个版本常不在镜像里，白等一轮才回落。
3. **先装 torch 栈**：阿里云镜像 `pytorch-wheels/cpu/`，`torch 2.9.1+cpu` ↔
   `torchvision 0.24.1+cpu` **必须配对**。先装这两个再装 requirements，否则后者会从
   PyPI 拉 2.5 GB 的 CUDA 版。
4. `uv pip install -r requirements.txt`，但用过滤后的 requirements **主动排除可选包**
   （见下节）——不是「允许失败」，而是不要让它们被解析。
5. 写 `install.json`（torch / torchvision / 前端包版本与实测安装体积）。

## 运行时

```text
<venv>/bin/python app/main.py --cpu --listen 127.0.0.1 --port <面板预分配>
                            --base-directory <instanceHome>/data --disable-auto-launch
```

不加 `--allowed-host`（Kimi 加的那个）：ComfyUI 的 Origin 栅栏只在 `Host` 是回环时比对。

## 反代

`InstanceProxyServlet` 不改代码，但守住两条：

1. **不进 `brandClient` 集合**——否则触发 `patchBrandScript`，可能把它的懒加载 chunk 改坏。
2. **`Host` 原样透传不能动**——改写会让 ComfyUI 的 Origin 校验返回 403。

## 安装体积与要排除的可选包

完整装一遍 5 GB 以上，其中约一半可选。实测（装完 `du -sh site-packages/*`）：

| 包 | 占用 | 下载 | 可排除 | 依据 |
| --- | --- | --- | --- | --- |
| `torch` | 1.4 GB | 176 MB | ❌ | 推理内核 |
| `comfyui_embedded_docs` | 1.1 GB | 24 MB | ✅ | `frontend_management.py` 的 import 包在 `try/except ImportError` 里 |
| `transformers` | 234 MB | 12.9 MB | ❌ | 文本编码器 |
| `comfyui_frontend_package` | 231 MB | 28.7 MB | ❌ | 界面本体 |
| `comfy_kitchen` | 222 MB | 66 MB | ❌ | 被 `attention.py` 直接 import |
| `OpenGL`（PyOpenGL） | 204 MB | 3 MB | ✅ | 只有 `nodes_glsl.py` 用，requirements 列为 non essential |
| `scipy` + `sympy` | 333 MB | 40 MB | ❌ | 采样器与 torch 依赖 |
| `kornia` + `spandrel` | 70 MB+ | 2.1 MB | ✅ | requirements 列为 non essential |
| `comfyui-workflow-templates*` | ~600 MB | ~550 MB | ✅ | 示例工作流的媒体资源 |

排除这四类，安装从 ~5.1 GB 降到 ~3 GB，下载少约 580 MB：

```sh
grep -vE "comfyui-workflow-templates|comfyui-embedded-docs|PyOpenGL|kornia|spandrel" \
  requirements.txt > requirements.brand.txt
uv pip install -r requirements.brand.txt
```

> `comfyui-workflow-templates` 的媒体包**是能装上的**；早先失败是镜像索引不全。
> 「允许失败」会让一半的机器白下 550 MB 再报错。

## 验收

- `GET /i/<id>/` → 200 `text/html`，页面 `canvas` 元素 ≥ 1
- WebSocket `ws://<host>/i/<id>/ws` 返回 101
- `/api/*` 带 `/i/<id>/` 前缀时无 403
- 刷新页面仍正常
- 排除可选包后 `du -sh venv` 在 3 GB 量级；启动日志只有一行
  `comfyui-embedded-docs package not found`，不影响服务
- 界面正常出现；GLSL 节点缺失属于预期

## 树形组件清单（安装时勾选）

ComfyUI 的安装不再是「一个版本装完算数」：新建实例时要先勾选运行时、框架、节点和模型。
清单的唯一数据源是 `src/main/resources/comfy/components.json`——放在后端 resources，而不是
`web/public`：清单要由后端校验（id 唯一、`requires` / `conflicts` 指向已知项），
`GET /api/comfy/manifest` 只是把同一份字节交给前端。若前端另存一份，选择器可能给出一个
plan 端点随后拒绝的 id。

### 结构

四层，层的顺序就是安装顺序：

- `runtime`：`cuda126` / `cuda124` / `rocm6` / `apple-mps` / `xpu` / `cpu`，单选。
- `framework`：`torch`、`xformers`、`sageattention`、`triton`；torch 的具体 wheel
  由所选运行时决定。
- `nodes`：ComfyUI-Manager、IPAdapter Plus、ControlNet Aux、Impact Pack、WAS Node Suite。
- `models`：SDXL 1.0、FLUX.1 dev、Illustrious XL、两个常用 LoRA、SDXL VAE、4x-UltraSharp。

每个条目的字段：`id`、`label`、`group`、`hardware`、`requires`、`conflicts`、`sizeMb`、
`optional`、`description`、`install`。`hardware` 只使用 `nvidia` / `amd` / `apple` /
`intel` / `cpu` 五个标签；`install` 是真实安装器会执行的命令或上游引用，当前
`/api/comfy/install` **不执行**它。

### 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/comfy/manifest` | 清单 + 本机 GPU（型号/驱动/显存）、可用后端、默认勾选 |
| POST | `/api/comfy/plan` | `{selected:[id]}`：依赖闭包、冲突、不兼容、总大小、安装顺序；不执行 |
| POST | `/api/comfy/install` | `{instanceId, selected}`：重新解析后写 `<home>/components.json`，`status=pending` |

`plan` 和 `install` 在冲突、缺依赖、未知 id、没有运行时或硬件不兼容时回 **400**，
响应体仍是完整的 plan（`error` 字段给人看，其余字段给页面定位）；不会静默丢掉一项。

### 硬件映射

`ComfyHardware.fromSamples` 是唯一的映射点，测试不需要真显卡：

- `nvidia-smi` 有输出 → `nvidia`，驱动主版本 ≥ 560 推荐 `cuda126`，否则 `cuda124`。
- DRM sysfs 的 vendor `0x1002` → `amd`（推荐 `rocm6`）；`0x8086` → `intel`（推荐 `xpu`）。
- macOS → `apple` + `apple-mps`；其余无 GPU → `cpu`。`cpu` 始终可用作兜底。
- 运行时不提供某项框架时（例如 CPU torch + xFormers）plan 也判 400。

### 写回实例

`<instance home>/components.json` 包含：manifest schema/日期、`status=pending`、实例 id、
ComfyUI 版本、写入时间（epoch + ISO）、用户勾选的 `selected`、依赖展开后的 `resolved`、
总大小、硬件剖面（GPU / 驱动 / 显存 / 可用后端 / 推荐运行时）、按安装顺序排列的组件与
`order`。真实下载仍归 `BrandInstaller.installComfy`（torch / uv / venv 那套）；后续安装器
可以直接接管这份 pending 清单。

前端复用 `web/src/pages/chat/ModelPicker` 的树样式（`.chat-model-popup-tree`、
`.chat-model-tree-row`、`.chat-model-tree-toggle`），不另造一套视觉；新建 ComfyUI 实例时
弹出 `ComfyComponentPicker`，不兼容项置灰并给出原因，确认后创建实例并写清单。
