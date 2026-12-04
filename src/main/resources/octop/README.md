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

## 已知边界

- v1.0.3b4–b8 没有适配包：b4 有 1 处冲突，b5 起 11–13 处。要支持得逐个移植
- 上游每发一版，都要重跑一次上面的流程
- b9 的移植比预想省事：上游把 6 个 WS 调用点收敛进了 `utils/desktopWsUrl.ts` 的
  `resolveWsUrl()`，所以只要让那一个函数认挂载前缀，6 处调用点全部生效（b1 那版
  是逐个调用点改 `getWsUrl`）。13 处冲突里 6 处因此直接丢弃
- 移植时要留意「reject 里有 import、正文 hunk 却应用了」的情况：b9 的
  `ErrorBoundary/index.tsx` 就是这样，`publicUrl` 用了但 import 在被拒的那个 hunk 里，
  `tsc -b` 会报 `Cannot find name`，补上即可
