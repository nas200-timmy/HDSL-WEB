# Octop 适配包

面板把 Octop 实例挂在 `/i/<token>/` 下，而上游 dashboard 是按域名根 `/` 构建的：
直接用上游产物会出现资源 404、WS 打到面板自己的 API、多个实例共用一份
`localStorage` 互相顶掉登录。所以每个可用的上游版本都要配一个**打过补丁的
dashboard**，`BrandCatalog.snapshotOf` 只把有适配包的版本放进安装下拉。

## 文件

| 文件 | 适用上游版本 |
|---|---|
| `octop-dashboard-1.0.3b1.zip` | v1.0.3b1 |
| `octop-dashboard-1.0.3b3.zip` | v1.0.3b3 |
| `octop-dashboard-1.0.3b9.zip` | v1.0.3b9 |
| `octop-runtime-base.patch` | v1.0.3b1 – v1.0.3b3（`git apply` 干净应用） |
| `octop-runtime-base-1.0.3b9.patch` | v1.0.3b9（从上一行移植；v1.0.3b4–b8 未适配） |

体积：b1 10.8MB / b3 16.7MB / b9 38.8MB（上游在 b1→b3 之间引入 monaco，b9 的
`experts/avatars` 又涨到 30MB）。三个包让面板 jar 从 98MB 涨到 154MB。

zip 里是**构建产物**（`dashboard/index.html` + assets），安装时 `extractZip`
会剥掉第一层目录，落到实例的 `dashboard/` 下。

## 补丁做了什么

- `utils/publicUrl.ts`：运行时读挂载点（`<base href>` 或 `window.__OCTOP_BASE__`），
  提供 `publicUrl()` / `routerBasename()`；写死进 bundle 会让一次构建只能用于一个挂载
- `utils/desktopWsUrl.ts`（b9）／各 WS 调用点（b1–b3）：WS 地址带上挂载前缀，
  否则 upgrade 打到面板自己的 API
- `api/request.ts`：storage key 按挂载点隔离（`octop:<mount>:auth_token`），
  `/login`、`/setup` 跳转走 `publicUrl()`
- 各处静态资源（头像、logo、吉祥物）从绝对路径改成 `publicUrl()`
- `<a href="/admin/models">` 改成 router 的 `<Link>`，避免整页跳转逃出挂载

## 两条安装路径

| 路径 | 何时走 | 用什么 |
|---|---|---|
| portable | 默认 | 下载 `Octop-portable-<plat>-<version>.zip`（自带 CPython 3.12 与全部 Python 依赖），再用本目录的 `octop-dashboard-<version>.zip` 覆盖 `packages/octop/dashboard` |
| 源码构建 | 品牌策略 `sourceBuild` 打开时 | 下载源码 tarball，`git apply` 本目录的补丁，然后 `npm ci` + `npm run build` 自己出 dashboard |

源码构建按版本选补丁：有 `octop-runtime-base-<version>.patch` 就用它，否则用通用的
`octop-runtime-base.patch`。**通用补丁只对 b1–b3 干净应用**，所以 b9 这类版本必须有
专属补丁，否则构建会在「应用 dashboard 补丁」这步失败。

准入规则（`BrandInstaller.canInstallOctop`）：有内置 zip **或** 有版本专属补丁，
两者满足其一就放进安装下拉。

## 重新构建一个版本

```bash
curl -sL https://codeload.github.com/TencentCloud/Octop/tar.gz/refs/tags/v<版本> | tar xz
cd Octop-<版本>
git init -q . && git add -A && git commit -qm base   # 为了能用 git apply / diff
git apply <本目录>/octop-runtime-base.patch           # 冲突就 --reject 后手工解
cd dashboard && npm ci && npm run build               # tsc -b && vite build
cd .. && (cd dashboard/dist && zip -qr - .) > /dev/null   # 见下
```

打包时注意顶层目录名要是 `dashboard/`（与现有 zip 一致）：

```bash
cd dashboard/dist && zip -qr /tmp/octop-dashboard-<版本>.zip . && cd -
# 或者直接把 dist 的内容放进名为 dashboard 的目录再压
```

放进本目录后，`BrandInstaller.hasBundledOctopDashboard("<版本>")` 就会返回 true，
安装下拉里自动出现这个版本——不需要改任何 Java 代码。

## 面板给实例的环境

| 变量 | 值 | 为什么 |
|---|---|---|
| `OCTOP_PORT` | 分配到的端口 | 与 `octop run --port` 一致，双保险 |
| `PLAYWRIGHT_BROWSERS_PATH` | `<brandRoot>/cache/ms-playwright` | 实例的 HOME 是各自的实例目录，不设这个变量每个实例都会往自己的 `~/.cache/ms-playwright` 下一份 Chromium。共享后一次下载全品牌通用。Octop 控制台的「安装浏览器」（`POST /browser/install`）认这个变量，而且**系统里已有 Chrome/Chromium 时它会先用系统的、根本不下**——Windows 裸部署就是这种情况 |
| `PYTHONDONTWRITEBYTECODE` | `1` | 不往 release 树里写 `__pycache__` |

## 自更新（`octop update`）

**没有禁用，改为启动时检测漂移并告警。** 上游唯一的相关开关是
`OCTOP_DESKTOP_SHELL`，但它同时会让 `POST /setup/begin` 在已有用户的情况下仍然签发
wizard token——那个端点**免认证**、只校验调用方是不是 loopback，而面板反代的来源
正是 loopback。开了它，任何能访问该实例的 panel 用户都能凭这张 token 调
`/setup/initial-admin` 建一个 `local` 管理员账号，绕过 Octop 自己的登录密码。
所以这个开关不能用。

现在做的是：启动前比对 `octop-install.json` 记录的版本与 site-packages 里
`octop-<版本>.dist-info` 的实际版本，不一致就写 WARN，提示重装该版本。两种布局都看
（源码构建的 `.venv/lib/python*/site-packages`，portable 的 `packages/`）。

## 已知边界

- v1.0.3b4–b8 没有适配包：b4 有 1 处冲突，b5 起 11–13 处。要支持得逐个移植
- dashboard 构建（`npm run build`）的 V8 堆上限按机器内存取一半、夹在 2–8 GB
  （`BrandInstaller.dashboardHeapMb`）。b9 的 dashboard 有 9600+ 模块，写死 2 GB
  时会在 ~2 GB 处 OOM（exit 134）；≤4 GB 的机器仍然构建不了这个版本，错误信息
  里会带上这次用的上限
- Windows 不走源码构建（`installOctopSourceInto` 直接拒绝），只能用内置包。当初的理由是
  「编译 Python 依赖树需要面板不管的工具链」，但按 v1.0.3b9 的 `uv.lock` 复核过：258 个
  包里 14 个没有 Windows wheel，其中 7 个带 linux/darwin marker 不会装，另外 7 个
  （pynput、cos-python-sdk-v5、uvloop、oss2、tos 等）都不是 octop 的核心依赖、
  `--no-dev` 不装——真正会装的 sdist 只有 antlr4-python3-runtime 和 octop 自身，都是纯
  Python。也就是说**编译器并不是障碍**，真正挡住的是 `.venv/bin/octop` 这处 POSIX 硬编码
  （3 处，Windows 应为 `.venv/Scripts/octop.exe`）和 `git apply` 对 git 的依赖。
  要放开的话改这两处即可，但没法在非 Windows 机器上端到端验证，所以暂时保持拒绝。
- 上游每发一版，都要重跑一次上面的流程
- b9 的移植比预想省事：上游把 6 个 WS 调用点收敛进了 `utils/desktopWsUrl.ts` 的
  `resolveWsUrl()`，所以只要让那一个函数认挂载前缀，6 处调用点全部生效（b1 那版
  是逐个调用点改 `getWsUrl`）。13 处冲突里 6 处因此直接丢弃
- 移植时要留意「reject 里有 import、正文 hunk 却应用了」的情况：b9 的
  `ErrorBoundary/index.tsx` 就是这样，`publicUrl` 用了但 import 在被拒的那个 hunk 里，
  `tsc -b` 会报 `Cannot find name`，补上即可
