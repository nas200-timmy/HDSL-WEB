# 图文实例：施工稿

> **2026-11-30 更新：laohu 已从面板移除。** 上游一个 tag 都没打过、`engines.node ~24` 与
> 面板托管运行时冲突、静态资源 1324 处根绝对引用需要源码级补丁 —— 三件叠加，接入成本远高于
> 收益，决定不集成。下面第 6 章保留为过程记录，不再执行。

> **状态：面板侧已实现（T0–T5 代码与单测就位）。** T1 ComfyUI 可直接安装；
> T3 open-design
> 的 0.27.2 补丁产物已随 jar 发布，版本选择器只列出本面板带产物的版本。
> 新增 open-design 版本时仍需跑 `integrations/open-design/build-open-design.sh <version>`。

## 1. 范围

**做：** 三个 `Brand`（均 `Kind.WEB`），能在面板里安装、启动、停止，从 `/i/<id>/` 打开，
复用现有会话与开发者守卫。**`InstanceProxyServlet` 一行不改** —— 三个里有两个需要改的是
**上游产物**，不是面板的代理。

**不做：**

- 模型 / 素材下载管理（另开一期）
- GPU 加速（`--cpu` 起步）
- `comfyui-workflow-templates` 的依赖问题（允许装不上）
- 多实例共享模型目录

## 2. 三个实例的差异

这张表决定了施工顺序 —— 三者的**安装成本**差了一个量级，不能按同一个模板套。

| | ComfyUI | laohu | open-design |
| --- | --- | --- | --- |
| 上游产物 | 源码 tar.gz | 源码 tar.gz，**无 release** | 只有 macOS/Windows 桌面安装包，**Linux 必须源码构建** |
| 运行时 | Python venv **3.12** | Python venv **3.14.5**（`.python-version` 钉死） | Node **24** + pnpm |
| 安装成本 | 中（torch 176 MB + 依赖） | 中 | **重**（`pnpm install` + Next 构建） |
| 默认监听 | `0.0.0.0`（必须覆盖） | `0.0.0.0:3000`（**硬编码**） | `127.0.0.1:7456`（`OD_PORT` 可覆盖） |
| 挂载档位 | **0–1（零改写）** | 3（补丁） | 3（补丁 + 存储 shim） |
| 面板要改的 | 只有安装与启动参数 | 补丁产物 + 启动引导 | 补丁产物 + 存储 shim + origin 配置 |
| 自身鉴权 | 无 | 无 | 无（但有 `OD_API_TOKEN` 机制） |

## 3. 施工顺序

```text
T0 共享基础设施  ──┬── T1 ComfyUI（最简单，先跑通整条链路）
                   ├── T2 laohu（补丁 + 引导脚本）
                   └── T3 open-design（补丁 + 存储 + 构建）
T4 前端（三个品牌一次加） → T5 总验收
```

**T0 必须先做**：三个品牌都要回答「用哪个运行时」，而现有 `Brand` 只有 npm / GitHub 产物两种。
**T1 先做**：它不需要补丁，跑通就能证明「安装 → 启动 → 挂载 → 鉴权 → 启停」这条链是对的。
**T2、T3 放后面**：它们要建补丁分发机制，机械但量大。

---

## 4. T0 · 共享基础设施

### T0.1 · 给 `Brand` 加一个运行时维度

**文件：** `src/main/java/org/jackhuang/hmcl/web/brand/Brand.java`

现有 `Source` 是 `NPM` / `GITHUB` / `GITHUB_RELEASE`，只说明**产物从哪来**，没说**用什么跑**。
三个新品牌里两个是 Python，一个依赖 Node 24 + pnpm，所以要补一个维度：

```java
/// 跑这个品牌需要哪种运行时。`Brand` 原来是「npm 包或 GitHub 产物」，
/// 图文实例把 Python 和 Node-major 也带进来了。
public enum Runtime {
    NODE,     // 现有品牌都是这个（npm 或打包好的 node 产物）
    PYTHON    // ComfyUI / laohu：uv 建 venv，自己带解释器
}
```

`runtime()` 的默认返回 `NODE`，ComfyUI 与 laohu 覆写为 `PYTHON`。

**验收：**

- [ ] 现有品牌 `runtime()` 全部返回 `NODE`（不改变任何现有行为）
- [ ] 单测覆盖 `COMFY` / `LAOHU` 返回 `PYTHON`

### T0.2 · 安装器助手

**文件：** `src/main/java/org/jackhuang/hmcl/web/brand/BrandInstaller.java`

三个品牌共用的三段，抽成私有助手（现有代码里是各品牌手写的）：

| 助手 | 职责 |
| --- | --- |
| `fetchTarball(slug, tag, dest)` | `https://codeload.github.com/<slug>/tar.gz/refs/tags/<tag>` → 解包，**失败重试 3 次**，保留 HTTP 状态码 |
| `uvVenv(venvDir, pythonVersion)` | 用面板自举的 uv 建 venv；`uv` 的路径来自 `Toolchain`，不要假设 PATH |
| `runUv(venvDir, args…)` | 统一加 `--index-url`（可配置镜像）与超时 |

**为什么不用 `git clone`：** [brands.md](brands.md#为什么下载源码而不用-git-clone) 里实测过
`github.com:443` 的 git 传输成功率约三成，而 codeload 的 zip 一两秒下完。**三个品牌都照这条走。**

**验收：**

- [ ] `fetchTarball` 在断网时重试 3 次后抛出带状态码的异常
- [ ] `uvVenv` 能找到 `/data/toolchains/uv/<ver>/uv`，找不到时给出明确报错

### T0.3 · 补丁产物的分发机制（沿用 Octop）

T2、T3 都要发布**打过补丁的上游产物**。沿用 Octop 已经验证过的那套三件套：

| 位置 | 作用 |
| --- | --- |
| `integrations/<brand>/patches/` | 补丁源码与说明 |
| `integrations/<brand>/build-<brand>.sh` | 打出 `src/main/resources/<brand>/<brand>-<version>.zip` |
| `integrations/<brand>/check-mount-escapes.sh` | **构建期闸门**：命中 `src="/…"`、`fetch("/api…")`、`window.open("/…"` 就让打包失败 |

版本选择器只列出**本面板带补丁产物**的版本 —— 这条照 [octop.md](octop.md) 的先例。

**验收：**

- [ ] 闸门脚本在故意留一处 `fetch("/api/x")` 时返回非零
- [ ] 产物 zip 里含 `SKILL.md` 之外的必要清单（版本、补丁说明）

### T0.4 · 实例数据目录

统一约定：ComfyUI 的 `--base-directory`、laohu 的输出目录、open-design 的 `OD_DATA_DIR`
一律落在 `<instanceHome>/data`，与 `releases/` 分开 —— 重装程序不能丢数据。

**验收：**

- [ ] 三个品牌重装后 `<instanceHome>/data` 里的文件还在

---

## 5. T1 · ComfyUI（档位 0–1，零改写）

它是三个里唯一**不需要补丁**的：前端从 `location.pathname` 自推基址。

### T1.1 品牌枚举

**文件：** `Brand.java`

```java
COMFY("comfy", Source.GITHUB, "comfyanonymous/ComfyUI", "main.py", false),
```

补齐 `installMarker()` → `"main.py"`、`stopWaitSeconds()` → 先 10（实测后调）、
`githubSlug()` / `tagPrefix()`、`runtime()` → `PYTHON`。

### T1.2 安装

**文件：** `BrandInstaller.java`，加 `if (brand == Brand.COMFY) { installComfy(...); return; }`

顺序不能换：

1. `fetchTarball("comfyanonymous/ComfyUI", tag, target/app)`
2. `uvVenv(target/venv, "3.12")` —— cp312 的 torch wheel 才齐全。
   **必须显式传解释器路径**（`/data/toolchains/python/<ver>/bin/python3`）并禁止 uv 自己下载：
   `uv` 会先试 `python-build-standalone` 的镜像，那个版本常不在镜像里（实测
   `mirror.nju.edu.cn/.../cpython-3.12.11+20250612/...tar.gz` 直接 **404**），
   白等一轮才回落到本地 toolchain。
3. **先装 torch 栈**：阿里云镜像 `pytorch-wheels/cpu/`，`torch 2.9.1+cpu` ↔ `torchvision 0.24.1+cpu`
   **必须配对**（0.29.1 要 torch≥2.14）。先装这两个，再装 requirements —— 否则后者会从 PyPI
   拉 2.5 GB 的 CUDA 版
4. **`uv pip install -r requirements.txt`，但主动排除可选包**（见 [T1.6](#t16-安装体积与要排除的可选包)）。
   不是"允许失败"—— 是**不要让它们被解析**，否则会多下 ~550 MB、多占约 2 GB
5. 写 `install.json`（torch / torchvision / 前端包版本，以及**实测安装体积**）

### T1.3 运行时

**文件：** `BrandRuntime.java`，`plan()` 加 `case COMFY ->`

```text
<venv>/bin/python app/main.py --cpu --listen 127.0.0.1 --port <面板预分配>
                            --base-directory <instanceHome>/data --disable-auto-launch
```

**不加 `--allowed-host`**（Kimi 加的那个）：ComfyUI 的 Origin 栅栏只在 `Host` 是回环时比对。

### T1.4 反代（不改代码，守住两条）

1. **不进 `brandClient` 集合** —— 否则触发 `patchBrandScript`，可能把它的懒加载 chunk 改坏
2. **`Host` 原样透传不能动** —— 见 [附录 A](#附录-a2026-11-29-的实测依据) 那个 403 的成因

### T1.5 验收

- [ ] `GET /i/<id>/` → 200 `text/html`
- [ ] `canvas` 元素 ≥ 1
- [ ] WebSocket 连到 `ws://<host>/i/<id>/ws`（101）
- [ ] `/api/*` 全部带 `/i/<id>/` 前缀，无 403
- [ ] 刷新页面仍正常

---

### T1.6 · 安装体积与要排除的可选包

完整装一遍是 **5 GB 以上**，其中约一半是可选的。实测（装完 `du -sh site-packages/*`）：

| 包 | 占用 | 下载 | 可排除 | 依据 |
| --- | --- | --- | --- | --- |
| `torch` | 1.4 GB | 176 MB | ❌ | 推理内核 |
| `comfyui_embedded_docs` | **1.1 GB** | 24 MB | ✅ | `app/frontend_management.py` 里那句 `import comfyui_embedded_docs` 包在 `try/except ImportError` 中，缺了只打一行日志 |
| `transformers` | 234 MB | 12.9 MB | ❌ | 文本编码器 |
| `comfyui_frontend_package` | 231 MB | 28.7 MB | ❌ | 它就是这个界面 |
| `comfy_kitchen` | 222 MB | 66 MB | ❌ | 被 `comfy/ldm/modules/attention.py` 直接 import |
| `OpenGL`（PyOpenGL） | 204 MB | 3 MB | ✅ | 只有 `comfy_extras/nodes_glsl.py` 用它；requirements 里归在 non essential |
| `scipy` + `sympy` | 333 MB | 40 MB | ❌ | 采样器与 torch 依赖 |
| `kornia` + `spandrel` | 70 MB+ | 2.1 MB | ✅ | requirements 明确列在 non essential |
| `comfyui-workflow-templates*` | ~600 MB | **~550 MB** | ✅ | 示例工作流的媒体资源 |

**排除这四类，安装从 ~5.1 GB 降到 ~3 GB，下载少约 580 MB。**

排除方式是用过滤后的 requirements，而不是「装完允许失败」：

```sh
grep -vE "comfyui-workflow-templates|comfyui-embedded-docs|PyOpenGL|kornia|spandrel" \
  requirements.txt > requirements.brand.txt
uv pip install -r requirements.brand.txt
```

> 注意：`comfyui-workflow-templates` 的媒体包**是能装上的**（`media-other` 85 MB、
> `media-image` 85 MB、`media-video` 99 MB、`assets-01/02` 177 MB、`media-api` 95 MB）。
> 早先那次失败是**镜像索引不全**，不是包不存在 —— 所以「允许失败」这个写法会让一半的机器
> 白下 550 MB 再报错。

**验收：**

- [ ] 排除后 `du -sh venv` 在 3 GB 量级
- [ ] 启动日志里 `comfyui-embedded-docs package not found` 只有一行 `INFO`，不影响服务
- [ ] 界面能正常出来（GLSL 节点缺失属于预期）

## 6. T2 · laohu-creative-studio（档位 3，补丁）

### T2.1 安装

**文件：** `BrandInstaller.java`，加 `installLaohu(...)`

1. `fetchTarball("LaohuAD/laohu-creative-studio", tag, target/app)` —— **它没有 release**，只能源码
2. 读 `app/.python-version` 拿到要求的解释器版本（当前 **3.14.5**），`uvVenv(target/venv, 那个版本)`
   —— **不能用系统 Python**，`main.py` 启动时会逐位比对，不符直接 `SystemExit`
3. `uv pip install -r requirements.txt`（直接依赖已钉版本：`fastapi==0.141.1`、`uvicorn==0.52.1` 等）
4. **套用补丁产物**（T0.3）：把 `laohu-<version>.zip` 覆盖到 `target/app/`

### T2.2 启动 —— 用引导脚本绕过硬编码

`main.py` 的 `local_server_uvicorn_options()` 把 `host` 写死 `"0.0.0.0"`、`port` 写死 `3000`，
**只有 `reload` 读环境变量**。所以不要改上游，安装时写一个 `serve.py`：

```python
import os, sys, uvicorn
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from main import app                      # main.py 有 __main__ 保护，import 安全
uvicorn.run(app, host="127.0.0.1", port=int(os.environ["HDSL_BRAND_PORT"]), log_level="info")
```

`BrandRuntime.plan` 的 `case LAOHU ->` 跑 `venv/bin/python serve.py`，
环境里带 `HDSL_BRAND_PORT=<LaunchPlan.port>`、`INFINITE_CANVAS_AUTO_RELOAD=0`。

### T2.3 挂载补丁 —— 两条机械规则覆盖大头

它的引用模式高度统一，这是它比 open-design 便宜的原因：

| 现状 | 改法 | 规模 |
| --- | --- | --- |
| `src="/static/…"` / `href="/static/…"` | **去掉前导斜杠** → `static/…`，交给面板注入的 `<base>` 解析 | 1324 |
| `fetch('/api/…')` / `fetch(\`/api/…\`)` | 同样去掉前导斜杠 | 118 |
| `new WebSocket(…)` | **手工处理**（2 处）：改成基于 `location` 拼，或读 `<base>` | 2 |

去斜杠而不是加挂载前缀，是因为**挂载点含实例 id，构建期不知道** —— 让 `<base>` 在运行期决定。
页面都在一层目录下（`/i/lh/xxx.html`），所以 `api/…` 相对解析的结果就是 `/i/lh/api/…`。

**闸门：** `check-mount-escapes.sh` 扫 `src="/`、`href="/`、`fetch("/`、`fetch(\`/`、`new WebSocket("ws`，
命中即打包失败，防止上游更新时又漏回去。

### T2.4 验收

- [ ] 安装后 `venv/bin/python -V` 等于 `.python-version` 里的值
- [ ] 启动后监听在 `127.0.0.1:<分配端口>`，**不是 `0.0.0.0:3000`**
- [ ] `/i/<id>/` 打开后页面能出内容，静态资源无 404
- [ ] DevTools 里 `/static/`、`/api/` 全部带挂载前缀
- [ ] 闸门脚本对故意回退的补丁返回非零

---

## 7. T3 · open-design（档位 3 + 存储 shim）

三个里最重的一个。

### T3.1 安装 —— 没有 Linux 产物，只能构建

它的 GitHub release **只有 `.dmg` 和 `.exe`**（mac/win 桌面安装包），没有 Linux / headless 包。
所以 Linux 上必须：

1. `fetchTarball("nexu-io/open-design", tag, target/app)`
2. `corepack enable && pnpm install`（monorepo，磁盘与时间都要预留）
3. `pnpm tools-dev run web` 之外的生产构建（下一步再确认具体脚本）
4. **套用补丁产物**

> **这一步要实测记录耗时与磁盘占用**，写进 `install.json`。它是三个里唯一可能"装到一半磁盘满"的。

### T3.2 启动与 origin

| 项 | 值 |
| --- | --- |
| 命令 | 生产的 `od` / `tools-serve` 入口（构建后确认） |
| `OD_PORT` | `LaunchPlan.port` |
| `OD_BIND_HOST` | `127.0.0.1` —— **保持回环**，否则它会强制要求 `OD_API_TOKEN` |
| `OD_ALLOWED_ORIGINS` | **`https://<面板公网域名>`** —— 浏览器发来的是面板 origin，不配就被它自己的同源校验拒掉 |
| `OD_DATA_DIR` | `<instanceHome>/data` |

**这是三个品牌里唯一需要按部署环境注入配置的一处**：面板得知道自己的公网地址
（`publicHost`，`plan()` 已经拿到这个参数了）。

### T3.3 挂载补丁

它的 web 是 **静态导出**（`next.config.ts` 的 `output: 'export'`，且 daemon 有静态兜底），
所以补丁方式和 laohu 同构，只是要处理 Next 的资源前缀：

| 现状 | 改法 | 规模 |
| --- | --- | --- |
| `fetch('/api/…')` | 去前导斜杠 | 168 |
| `/_next/static/…`（HTML 与 JS 里的绝对引用） | 去前导斜杠 → `_next/static/…` | 需实测统计 |
| 其他 `src="/…"` | 去前导斜杠 | 44 |

### T3.4 存储 shim

1413 处 `localStorage` / `sessionStorage` 访问。只要允许两个实例并存就必须处理，否则
A 的登录态顶掉 B、A 的草稿在 B 里被发出去。

**沿用 Octop 的做法**：在 `index.html` 里注入一小段脚本，在 `Storage.prototype` 的
`getItem` / `setItem` / `removeItem` / `clear` / `key` / `length` 上统一加
`<brand>:<mount>:` 前缀。一次覆盖所有键（含以后新增的），不逐键补。

**已知覆盖不到：** `Object.keys(localStorage)` 这类自有键枚举，以及 IndexedDB / CacheStorage。
README 里要写明这个边界。

### T3.5 验收

- [ ] 构建产物能在 `127.0.0.1:<port>` 起来
- [ ] `/i/<id>/` 打开后界面能出内容，`_next/` 资源无 404
- [ ] `OD_ALLOWED_ORIGINS` 未配时能复现被拒；配上后通过（证明这条配置是必需的）
- [ ] 建两个实例：各自登录态独立，互不顶掉

---

## 8. T4 · 前端（三个品牌一次加）

**文件与改动（每个品牌都要走一遍，缺一个就会「建出来不显示」）：**

| 文件 | 改什么 |
| --- | --- |
| `web/src/types.ts` | `BrandId` 联合类型加 `"comfy"` / `"laohu"` / `"open-design"` |
| `web/src/components/BrandsView.tsx` | `BRAND_KEYS` 加三项；`BRAND_TITLE` / `BRAND_SHORT` 各加三条 |
| `web/src/store.tsx` | `refreshExternal()` 补三项 —— **漏了的表现是实例建出来不显示、按钮一直转** |
| `web/src/i18n.ts` | 品牌名、副标题、第三方免责声明文案 |
| `web/src/actions.ts` + `web/src/components/LaunchPane.tsx` | 品牌联合类型（`tsc` 会拦） |

**验收：**

- [ ] 品牌页出现三栏，能选版本、能建实例
- [ ] 新建实例立刻出现在列表（不刷新）
- [ ] 三个实例的「启动 / 停止 / 打开」都可用
- [ ] `npm run typecheck` 无新增报错

---

## 9. T5 · 总验收

### 9.1 单测（随 Java 一起跑）

| 用例 | 断言 |
| --- | --- |
| `Brand.fromId` × 3 | 各自返回对应枚举 |
| `runtime()` | COMFY / LAOHU = `PYTHON`，其余 `NODE` |
| `plan(COMFY, …)` | 含 `--cpu` / `--listen 127.0.0.1` / 分配端口 |
| `plan(LAOHU, …)` | 跑 `serve.py`，env 里有 `HDSL_BRAND_PORT` 与 `AUTO_RELOAD=0` |
| `plan(OPEN_DESIGN, …)` | `OD_BIND_HOST=127.0.0.1`、`OD_ALLOWED_ORIGINS=<publicHost>` |
| `installMarker()` × 3 | 各自返回预期文件名 |

### 9.2 端到端（三个都要走一遍）

1. 建实例 → 安装（看日志）
2. 启动 → 打开 `/i/<id>/` → 界面出来
3. 刷新 → 仍正常
4. DevTools：所有 `/api`、静态资源带挂载前缀
5. 停止 → 进程消失
6. 重装 → `<instanceHome>/data` 还在

### 9.3 已知会出现的"正常异常"

- ComfyUI：启动日志里 `comfyui-workflow-templates is not installed` 的 `ERROR` 段；
  界面 "2 issues found"；`/api/userdata?dir=workflows` 等 404
- laohu：首启时 `custom_nodes` 之类的空目录告警（如上游有）
- open-design：未装 coding agent 时它会提示检测不到（面板已装了 kimi / opencode / claude / zcode，
  这条大概率不会出现）

---

## 10. 风险与回滚

| 风险 | 处置 |
| --- | --- |
| open-design 源码构建吃满磁盘/时间 | 安装前检查剩余空间；`install.json` 记录实测耗时 |
| 依赖随时间漂移（torch、前端包、pnpm） | 安装时写死版本清单；必要时出 lock |
| 上游更新导致挂载补丁失效 | `check-mount-escapes.sh` 构建期闸门 + 升级时重跑 T2/T3 验收 |
| laohu 的 Python 版本被上游改 | 安装时读 `.python-version`，不硬编码；不符就在安装阶段失败并说明 |
| 三个实例抢 CPU（核显机器） | 一次只跑一个重任务；后续再谈并发限制 |
| 回滚 | 删掉 `Brand.java` 的三个枚举项与对应分支；补丁产物随 jar 发布，无数据迁移 |

---

## 附录 A：2026-11-29 的实测（依据）

环境：uv 0.7.13 + CPython 3.12.11 + `torch 2.9.1+cpu` / `torchvision 0.24.1+cpu`，
`main.py --cpu --listen 127.0.0.1 --port 20001`。反代用一个只做两件事的最小代理
（剥前缀、`Host` 透传），**没有**注入 `<base>`、没有打补丁。

| 项 | 结果 |
| --- | --- |
| UI | 完整渲染（侧栏、LiteGraph 画布、小地图、默认工作流） |
| `canvas` | 2 |
| WebSocket | `ws://<host>/i/test/ws` ✅ |
| API 请求 | **435 个，全部在 `/i/test/…` 下** |
| 改写 | **零** |

**撞到的坑：第一次 JS 资源全 403、API 正常。** 原因是 `server.py` 的
`create_origin_only_middleware()` 只在 `Host` 是**回环**时才比对 `Origin`：

```python
loopback = is_loopback(host_domain_parsed.hostname)
if loopback and host_domain != origin_domain: return 403
```

测试代理把 `Host` 改成了 `127.0.0.1:20001`（回环）→ 栅栏生效 → 模块脚本带 `Origin` → 403。
面板透传公网 `Host`，栅栏跳过，所以没有这个问题。

**dsh 与 ComfyUI 是同一道栅栏、同一个解法** —— 这正是「`Host` 原样透传」必须保留的原因。

其它实测数字：laohu 静态 16 MB（27 个 HTML / 45 个 JS）；open-design 浅克隆 1.4 GB、
laohu 438 MB、ComfyUI 144 MB。

## 附录 B：客户端三分类与四档待遇（判断依据）

### 三分类

| 类 | 特征 | 判定 | 本稿里的 |
| --- | --- | --- | --- |
| **A** | 从 `location.pathname` 自推基址 | `grep -rn "location.pathname" src` | ComfyUI |
| **B** | 根绝对，但只有资源与路由 | 运行时改写能覆盖 | Kimi Code、OpenCode |
| **C** | 根绝对 **+ fetch / 跳转 / 手拼 ws / 存储** | 三条 grep 命中 | laohu、open-design、Octop |

```sh
grep -rhoE "fetch\(\`?[\"']/" frontend --include=*.ts --include=*.js | wc -l   # 根绝对 fetch
grep -rhoE "new WebSocket\(" frontend --include=*.ts --include=*.js | wc -l    # 手拼 socket
grep -rhoE "localStorage\.|sessionStorage\." frontend --include=*.ts | wc -l   # 存储键
```

### 四档待遇（`InstanceProxyServlet` 的实际分支）

| 档 | 客户端 | 面板做什么 |
| --- | --- | --- |
| 0 | 原生按 `/i/<id>/` 路由 | 只放宽挂载检测正则（ZCode） |
| 1 | 全相对路径 | 注入 `<base>` 即可 |
| 2 | 根绝对但只涉及资源/路由 | 运行时改写：assets base、Vite 懒加载 helper、router pathname 失明 |
| 3 | 根绝对 + fetch/跳转/ws/存储 | 改源码重构建 + `Storage.prototype` shim + 构建期闸门（Octop） |
| 4 | 以上全不行 | 固定挂载 `/i/<brand>/` + 强制单实例 |

### 一条硬规则

**`<base>` 只对相对路径生效。** 根绝对的 `fetch('/api')`、`src="/assets/x.js"`、手拼
`new WebSocket()` 都会落到面板根 —— 静态资源会被 SPA 兜底成 `index.html`（200 + `text/html`），
浏览器当模块拒收，表现为白屏。

**所以 T2、T3 的补丁方向统一是「去掉前导斜杠」，而不是「加挂载前缀」** —— 挂载点含实例 id，
构建期不知道，必须留给运行期的 `<base>`。
