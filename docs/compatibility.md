# 浏览器兼容底线

面板 SPA 的兼容底线：**Firefox 115 ESR**——Windows 7/8/8.1 上最后一个受维护的浏览器版本
（Mozilla 对旧平台的 115 ESR 延续安全更新）。同伴底线：Chrome/Edge 109（Chromium 系在
Win7 的最后一版）、Safari/iOS 15.6。基准声明在 `web/package.json` 的 `browserslist`。

## 责任边界

- **面板自身的每一页**（登录、实例、品牌、下载、账户、设置、插件、聊天、转码、Studio、Pi）：
  共用**同一条**底线。**没有页面级底线**——Studio 不是独立应用（见 `docs/studio.md` §1），
  它和登录页是同一条契约下的两个路由；为某一页单独设兼容目标、单独加补丁，都是把这条
  契约拆出了第二份。
- **判定只在入口做一次**：`index.html` / `pi.html` 的闸门按版本执行底线，低于底线的一律
  进 `/plain`。因此任何一个页面在支持的浏览器上失败，都是面板的问题，不是“那一页的兼容性
  问题”。
- **`/i/{id}/` 反代里的 dsh web、Kimi Code、OpenCode、Claude Web、ZCode 页面**：是上游的
  构建产物，兼容性归上游管。底线只保证「能在面板里正常管理这些实例」，不保证它们的
  网页界面在老浏览器里可用。

## 现状结论（2026-10-19 排查）

- **JS 语法**：Vite `build.target: es2020` 经 esbuild 转译，ES2022+ 语法到不了产物。
- **JS API**：全库未使用 Firefox 115 缺失的 API（`Array.fromAsync`、`Object.groupBy`、
  `Promise.withResolvers`、正则 `v` 标志/lookbehind 等）。当前用到的最新 API 是
  `AbortSignal.timeout`（FF 100+）与 `navigator.clipboard.writeText`（FF 63+，仅 HTTPS，
  调用处已兜底）。

  > **2026-12-13 补记：底线没被执行，才让 Edge 88 走进来。** `react-markdown`（及其下的
  > `lowlight`）直接调 `Object.hasOwn`——那是 Chrome 93 / FF 92 起就有的 API，**在底线
  > Edge 109 上完全合法**。真正的问题是运行期：旧闸门只探 `fetch + WebSocket + Promise +
  > flex`，Edge 88 全部通过，于是加载了一个低于底线就有风险的 bundle，Studio 页（渲染
  > markdown 的时间线）成了第一个撞上的地方。**Studio 不需要单独的兼容结论**：它是面板
  > 的一页，底线就是面板的底线；这里记的是底线没被执行，不是“Studio 那一页不兼容”。
  > 所以修的是两道门，而不是给某个 API 打补丁：
  >
  > - **入口闸门**（`index.html` / `pi.html` 同一段内联脚本）现在按 **UA 版本** 执行底线：
  >   Chromium/Edge < 109、Firefox < 115、Safari < 15.6、EdgeHTML、IE 一律送
  >   `/plain?legacy=1`；未知 UA 仍退回特性探测。版本底线只能按版本判断，特性探测回答不了
  >   “是不是 109”；
  > - **构建期检查**仍只管“有没有用到底线以上的 API”（`toSorted` 等黑名单），以及语法目标
  >   是否有超纲；`Object.hasOwn` 不需要补丁，也不该由构建期兜底；
  > - `web/test/entryGate.test.ts` 用例把两类浏览器的判定钉住（含 Edge 88 这个事故现场），
  >   并断言 `index.html` 与 `pi.html` 的闸门逐字相同。
- **CSS**：`env()` 与 `safe-area-inset-*` 自 **Firefox 65 / Chrome 69 / Safari 11** 起支持
  （MDN browser-compat-data），115 ESR 直接可用——**不需要**为它们写双声明兜底；桌面浏览器
  把安全区算作 0。其余新特性（`:has()` FF121、`text-wrap` FF121、`popover` FF125、
  CSS 嵌套 FF117、容器查询 FF110）全库未使用；`dvh`（FF101+）与 `color-mix`（FF113+）
  在 115 支持范围内。

> 复核记录（2026-10-19）：最初的排查稿写成「`env()` Firefox 136 才支持、115 会作废整条
> 声明」，这是错的（BCD：FF65 起支持 `env()` 与 `safe-area-inset-*`）。据此加的 5 处
> 常量兜底与 env() 配对闸门已撤掉；留下的闸门只挡真正超纲的特性。

### 面板原生 Pi 页（`/pi/`，v0.6.97）

按 Firefox 117 复核（2026-11-29）：

- **CSS**：`color-mix()` FF113、`100dvh` FF101、`backdrop-filter` FF103、`:focus-visible`
  FF85、`accent-color` FF92、flex `gap` FF63、`scrollbar-width` FF64，全部 ≤117；
  产物里的 `pi-*.css` 经 `doiuse --browsers "firefox 117"` 无阻断项。`:has()`、
  `text-wrap`、`[popover]` 未出现在 Pi 页样式里。
- **JS**：`npm run compat` 的 ES2020 闸门覆盖 Pi 模块；未使用 `Object.groupBy`、
  `Promise.withResolvers`、`Array.fromAsync`、`toSorted`、`URL.canParse`、
  `structuredClone`、`AbortSignal.timeout` 等 117 之前的 API。
- **限制**：以上是静态特性审计加 Chromium E2E，未在真实 Firefox 117 里跑交互；
  已无任何超出 Firefox 115 底线的用法。

> 复核记录（2026-11-29）：用户要求确认 Pi 页满足 Firefox 117，同时 JDK 17 的 CI 腿
> 因 `PlainLegacyTest` 等待时间过短偶发失败，测试等待由 15 s 放宽到 45 s。

### Pi 旧版前端（pi-desktop 内核，`/pi/<id>`，v0.7.20–v0.7.21 使用；v0.7.22 起界面不再提供）

- **JS 语法与 API**：与面板共用 `target: es2020`、`es-check es2020` 和 `compat-check.mjs`
  黑名单。上游用到的 `.at()`、`Object.hasOwn()`、`String.replaceAll()`、
  `Array.findLast()` / `findLastIndex()`、`Error.cause`、`inert` 属性均在
  Chrome 109 / Firefox 115 / Safari 15.6 支持范围内（`tsconfig.json` 的 `lib` 相应标为
  `ES2023`，仅提供类型，不改变转译目标）。
- **React 18 适配**：上游按 React 19 编写，但组件均使用 `forwardRef`，未用 React 19
  专属 Hook；`inert` 改为 `"" | undefined` 以在 React 18 下正确序列化布尔属性。
- **CSS 降级**：`web/postcss.config.mjs` 接入 `@tailwindcss/postcss`、
  `@csstools/postcss-color-mix-function` 与 `@csstools/postcss-oklab-function`
  （`preserve: true`）。Chrome 109 / Safari 15.6 不支持的 `color-mix()` / `oklch()`
  会先输出 `rgb()` / 主题变量兜底，再由 `@supports` 向新浏览器提供原值。
- **已知视觉差异**：含 `var()` 的 `color-mix()` 无法静态求值时，旧浏览器回退为实色
  主题变量（如 `var(--accent)`），边框/阴影的透明混合层次略少于现代浏览器，不影响布局
  与可读性；`backdrop-filter` 等纯装饰差异不单独移植。经典版（`legacy`）样式完全不变。

## 守门体系（CI，`build.yml` 的 Compatibility gate / `npm run compat` + `npm test`）

0. **入口版本闸门**（`web/test/entryGate.test.ts`）：低于底线的浏览器被送去 `/plain`，不加载 bundle。
   `npm test`（`node --test test/*.test.ts`）把 `web/test/` 下全部单测（分组、复制文本、时间线、
   媒体 job、OpenCode 版本线、终端选择等）一并跑，不再只跑入口闸门那一个文件。
1. **JS 语法**：`es-check es2020` 扫描产物，超纲语法直接红。
2. **CSS 黑名单**（`web/scripts/compat-check.mjs`）：`:has()`、`text-wrap`、`[popover]`
   出现在产物即红（这些 esbuild/Vite 不会转译）。
3. **typecheck**：面板 `tsc --noEmit` 在 CI 显式执行；`brands/pi-web` 的 `npm run typecheck` 在
   「Build Pi Agent Host」步骤里执行；`brands/pi-agegr` 的 `npm run typecheck` 也在「Build agegr Pi Host」里执行。
4. **首屏 JS 预算**（`web/scripts/check-first-load.mjs`，4650 KB）：`index.html` 直接拉到的
   JS（entry + 它 modulepreload 的共享 chunk）不能超。当前实测约 **4608 KB**（预算内偏紧，
   改动静态 import 链前先跑 `npm run compat` 看实测值）——**所有页面都是
   静态导入，没有路由级拆分**，这是刻意的：

   > 曾经把 19 个页面改成 `React.lazy`，首屏降到 1.17 MB，并配了「登录后空闲预取」+
   > `v7_startTransition`。结果是切页要么转圈、要么**地址栏变了页面不动**（后者的副作用），
   > 用户明确反馈「点了他不动」比多等一次加载更难受，于是整段回退。
   > 这个面板是内网/本机服务，首屏多几百 KB 的代价远小于切页卡顿。
   > **要再提拆分，先拿出「切页零感知」的方案，别只盯首屏数字。**

   超预算时该查的是 import 链：markdown / KaTeX / highlight.js / xterm 这类大依赖只该被
   真正用到它的路径静态引入（xterm 已经是动态 `import()`，只在开终端时拉）。
引入新依赖或新 API 时，先对照 caniuse 的 Firefox 115 支持矩阵；确实需要 115 没有的 API
时，按需引入 `core-js` 的对应模块，并把例外记在这里。

## 手测清单（改动涉及渲染层时过一遍）

- [ ] 窄窗口（≤760px）触发移动版式：抽屉开合正常、贴底启动栏不遮内容、弹窗不贴边
- [ ] 横屏矮窗（≤520px）同样走移动版式
- [ ] 亮/暗色切换正常
- [ ] 登录 → 建实例 → 启动 → 停止 全链路无 console error
- [ ] 现代浏览器（当前 FF/Chrome）无回归

### Pi 新版前端（agegr/pi-web 内核，`/pi/<id>`，piFrontend=agegr）

- **底线目标**：与面板完全一致（Chrome/Edge ≥ 109、Firefox ≥ 115 ESR、Safari ≥ 15.6），不做页面级豁免。
- **JS 语法与 API**：纳入全量 `es-check es2020` 与 `compat-check.mjs` 黑名单（`compat-check.mjs` 不再对 agegr chunk 做豁免）。
  前端可达模块图（约 350 个模块）审计结果：用到的 `Object.hasOwn`、`Array.prototype.at`、`findLast` / `findLastIndex`、
  `structuredClone` 均在底线以内；`Promise.withResolvers`、`AbortSignal.any`、`AbortSignal.timeout`、`Object.groupBy`、
  `toSorted` 等只存在于后端路由/`lib` 中（浏览器端 `import type` 被编译擦除，不进前端产物）。
- **`inert`**：原生 `inert` 属性在 Chrome 102 / Firefox 112 起支持；上游按 React 19 写 `inert={boolean}`，
  在面板 React 18 下不会序列化属性，已统一改为 `inert={cond ? "" : undefined}` / `inert=""`。
- **CSS `:has()`（Firefox 121+）**：已从 agegr 收编样式中全部移除——设置页主题、发送方式、文件位置、内置工具等
  选项卡改用 React 状态输出 `is-checked` class 驱动选中态，文件树/会话树的 `:has(:focus-visible)` 改用 `:focus-within`。
  `compat-check.mjs` 的全量 `:has` 黑名单现在同样覆盖 agegr 的 CSS 产物。
- **CSS `color-mix()` / `oklab()`（Chrome 111+）**：构建产物经 `@csstools/postcss-color-mix-function` 与
  `postcss-oklab-function` 把增强颜色包进 `@supports` 分支，另加 `postcss.config.mjs` 中的 `colorMixVarFallback`
  为带 `var()`/`currentColor` 的混合补外层主题变量兜底；已核对剥离所有 `@supports` 增强分支后无裸用 `color-mix()`。
- **容器查询 `@container` / `color-mix` / `dvh`**：均在 Firefox 110/115、Chrome 105/109 支持范围内。
- **v0.27.0 移植同步（2027-01）**：上述 `inert` 与 `:has()` 改写已在上游 v0.27 文件上重新应用；上游新增的唯一 `:has` 规则
  `.config-sidebar-list:has(.models-sidebar-model-footer)` 改为无条件 `scroll-padding-bottom`（仅影响焦点滚动留白）；
  `terminal-client.ts` 继续使用 `AbortController` 替代 `AbortSignal.timeout`。上游 v0.27 新增的 SharedWorker 复用 SSE
  在面板内禁用（Worker 内根路径 `/api/streams` 绕过实例前缀且跨实例串流），统一回退主线程桥接后的普通 `EventSource`。
