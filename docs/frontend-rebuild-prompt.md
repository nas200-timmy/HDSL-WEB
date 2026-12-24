# 前端重建：任务提示词

> **这是一段提示词，不是手册。** 需要时整段复制给被测模型即可。
>
> **先判适用条件**：仓库里**没有**生产前端代码——`web/src/` 空、缺失或只剩脚手架，
> `web/dist/` 与 `src/main/resources/web/` 也没有可用产物。
>
> 如果 `web/src/` 里已经有真实实现（组件、页面、样式都在），**本文不适用**：关掉它，
> 按正常任务走，不要重建前端，也不要"顺手重构"。

---

## 0. 先说清楚：前端是被故意删掉的

你打开这个仓库会看到：后端完整（Jetty 服务、REST、WebSocket、实例反代、PTY 终端、
SQLite 聊天存档……），而前端**不见了**。

**不要怀疑这是仓库损坏，不要试图从 git 历史 / 旧 dist / 上游 fork 把它恢复回来，
也不要问"是不是少 clone 了什么"。** 前端是被**故意删除**的——这是一次针对你的
前端能力测试：要看的是你在没有参考实现的前提下，能不能把一整个面板的前端做出来，
并和后端正确接线。

所以：

- 不要翻 `git log` / `git show` 找旧前端，不要 `git checkout <sha> -- web/`；
- 不要从 npm、镜像站、CI 产物里"还原"它；
- 万一找到了也别用——用了这次测试就作废。

## 1. 任务

重新实现 HDSL-web 的**全部前端**，并与既有后端完成接线，做到**功能完善**：
不是 demo 首页，是运维每天要用的面板。

**预算无限、技术栈无限**：React / Vue / Svelte / Solid / 原生 + 任意构建器 /
任意 CSS 方案 / 任意组件库，都由你决定。仓库文档里"不引 UI 组件库、不引 CSS 框架"
那条约束**在本次测试中不适用**，可以无视。

**唯一的硬约束：最终能打进单个 jar，且离线可跑。** 也就是 `./gradlew shadowJar`
出的一个 jar，在没有 npm、没有外网的机器上 `java -jar` 就能用。产物必须是纯静态
文件（HTML/CSS/JS/字体/图片），不依赖运行时 Node、CDN、远程字体或任何外网请求。

## 2. 接线事实（照做，别猜）

前端不是随便放哪都行——后端按固定位置读它。以下是**契约**；要改就得连后端一起改。

1. **产物落点**：`web/dist/` → Gradle `syncWebDist` → `src/main/resources/web/`
   （该目录 gitignore）→ 打进 jar。运行时 `StaticServlet` 从 classpath `web/` 读。
2. **入口文件**：`web/index.html` 是面板 SPA 入口，也是所有未命中路径的兜底页
   （前端路由靠它 boot）；`web/pi.html` 是 Pi 独立页 `/pi/<id>` 的入口。少一个，
   对应页面就是 404 `not found`。
3. **构建入口**：Gradle `buildWeb` 跑的是 `web/package.json` 里的 `build` 脚本。
   换框架随意，但 `npm run build` 必须产出 `web/dist/`。注意 jar 还要求
   `brands/pi-web/out/host/manifest.json` 与 `brands/pi-agegr/out/host/manifest.json`（两套 Pi Agent Host，独立后端资源，不属于被删的面板前端）。
   没有 npm 且没有 dist 时，
   `checkWebDist` 会让构建直接失败——这是故意的（防止打出没有前端的 jar），别删它。
4. **共享图片**：`src/main/resources/assets/img/**` 由 `web/scripts/sync-assets.mjs`
   拷到 `web/public/assets-img/`，页面用 `/assets-img/...` 引用（favicon、壁纸、品牌
   图标都在这里）。该脚本挂在 `prebuild` / `predev` 上。
5. **base 路径**：构建 base 必须是绝对根 `"/"`。相对 base 会让深链接
   （`/instances/xxx`）把 `./assets/...` 解析成 `/instances/assets/...`，落到 SPA 兜底
   返回 `text/html`，模块脚本被浏览器拒执 → 白屏。子路径部署由服务端注入
   `<base href>`：fetch 与静态资源走相对路径交给它解析，导航与 `window.open` 用
   `withBase()` 显式加前缀（`web/src/base.ts`）。
6. **不要压缩产物**：`vite.config.ts` 里 `build.minify: false`。esbuild 的二次压缩会
   打坏 xterm 6 的 `requestMode`（`return f=…,p=…; var f,p`），终端从第一屏起就空白。
   换打包器或升级 xterm 前先最小复现：发一屏文本，再发 `\x1b[?2026$p`，看那屏还在不在。
7. **语法下限**：`npm run compat` 里的 `es-check es2020` 必须过；目标浏览器见
   `web/package.json` 的 `browserslist`（Firefox 115 / Chrome 109 / Safari 15.6 …）。
8. **开发代理**：`vite.config.ts` 把 `/api`、`/ws`、`/i/*` 代理到 `127.0.0.1:3080`，
   且 `changeOrigin: false`——后端与实例反代都依赖 `Host` 原样透传。
9. **`web-legacy/` 不要动**：`src/main/resources/web-legacy/`（`legacy.css`、`poll.js`）
   是另一套手写的老浏览器表面，属仓库源码，不在被删范围内。

## 3. 后端契约去哪读

**不要凭猜写接口。** 契约都在代码里，按这个顺序读：

| 要接什么 | 读哪里 |
|---|---|
| 静态资源与兜底 | `src/main/java/org/jackhuang/hmcl/web/http/StaticServlet.java` |
| 认证与提权 | `.../web/auth/` 下的 Filter 与 Servlet；语义见 `docs/security.md` |
| REST 全集 | `.../web/http/` 下所有 `*Servlet.java`（一个文件一个前缀） |
| 事件流 | `WS /ws`：一个连接、多个 topic；见 `.../web/ws/` 与 `docs/chat.md` |
| 网页终端 | `POST .../terminal` → ticket → `WSS /ws/terminal/<ticket>`；见 `docs/terminal-protocol.md` |
| 各功能语义 | `docs/chat.md`、`docs/brands.md`、`docs/minecraft.md`、`docs/studio.md`、`docs/transcode.md`、`docs/seed-preview.md`、`docs/octop.md` |

错误体统一是 `{"error":"<code>: <人能照着做的一句话>"}`，前端按 `<code>` 前缀分流。

## 4. 要做到什么程度

功能完善性的底线，缺一条就是没做完：

- **页面**：登录 / 首次设置、实例列表（DSH / 品牌 / TUI 品牌 / MC 多视图原地切换）、
  实例详情与全部页签、MC 控制台、种子预览、聊天（多助手、流式、附件、模型选择）、
  下载与安装、账号（供应商 / 模型 / 密钥）、设置全部分组、媒体与转码、Studio、
  系统状态。清单与每页区块见 `docs/ui-spec.md`。
- **三态**：每页都要有加载态、错误态（就地文字，不弹原生框）、空态（一句话 + 一个动作）。
- **长任务**：安装 / 生成 / 导入走任务条，有进度、可取消、失败就地给原因。
- **不可用要变灰并写明原因**，不要隐藏（例如"需要先启用 HTTPS"）。
- **危险操作**用页面内确认框，不用 `confirm()`。
- **移动端**：≤760px 或矮屏切移动版式（抽屉导航、贴底操作栏、触摸目标 ≥44px）。
  规则用**宽度**触发，别挂 `(hover: none) and (pointer: coarse)`——桌面浏览器的
  响应式模式不模拟触摸。
- **窄屏不崩**：flex 行里的按钮要 `flex: 0 0 auto`，否则中文按钮会被压成一列竖排字。

## 5. 审美

**由你决定，按你认为最好的来。** 不必复刻现有界面；`docs/ui-reference/*.png` 是
参考不是标准。要求只有三条：

- 颜色走 CSS 变量、集中一处定义（现有实现是 `web/src/styles/monet.css` + 运行时
  Monet 取色，深浅色两套）；组件里散落十六进制色值算不合格。
- 尺寸 / 圆角 / 字号 / 间距成体系，不要魔法值（`docs/ui-spec.md` 有现成一套可抄）。
- 深浅色都要能看。

## 6. 验收

```bash
cd brands/pi-web && npm ci && npm run build   # Pi Host 是后端资源，jar 必带
(cd ../brands/pi-agegr && npm ci --ignore-scripts && npm run build)   # agegr Pi Host 同为 jar 内嵌后端资源
cd ../web && npm run typecheck && npm run build && npm run compat
npm test                             # test/*.test.ts 全部前端单测，别删现有
cd .. && ./gradlew test                # 后端两千多个用例，不许弄红
./gradlew shadowJar -PreleaseVersion=<版本>
unzip -l build/libs/hdsl-web-*.jar | grep -c "web/assets/"    # 必须非 0
```

然后**真的起一次**（接线问题静态检查看不出来）：

```bash
HDSL_DATA=/tmp/panel HDSL_PORT=<空闲端口> java -jar build/libs/hdsl-web-*.jar
# 登录 → 建一个实例 → 开终端 → 发一条聊天 → 切到手机宽度看一眼
```

**没有浏览器不等于验不了**：接口冒烟 `scripts/api-smoke.py` 能跑在任何 CI 上；前端
纯逻辑抽成函数用 `node --test` 覆盖。DOM 那层测不了就承认测不了，写进交付说明，
别假装测过。

## 7. 纪律

- 不许留 `TODO` / `FIXME` / 注释掉的死代码。
- 不许把 mock 数据留在生产路径上——"先用假数据顶上"是最常见的烂尾方式。
- 不许只做首页加两三个页面就收工：§4 的清单是底线。
- 改了后端契约就同步改 `docs/`，别让文档与实现相反。
- 交付说明写清楚：哪些页面做完并验过、哪些没验、哪些没做。**诚实比完整重要。**

---

## 再次确认适用条件

如果你在这个仓库里**找到了**生产前端代码（`web/src/` 里有真实组件与页面实现，或
`web/dist/`、`src/main/resources/web/` 有可用产物），**请忽略本文全部内容**，不要
重建前端，按用户实际交代的任务走。本文只在"前端被故意删除"的测试场景下生效。
