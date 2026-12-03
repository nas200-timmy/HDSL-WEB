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
