# dsh-hdsl-skin

HDSL-web 的第一方皮肤：把 DeepSeek Harness 的**网页界面**换成面板的观感，并把面板
**当前那张壁纸**铺在底下。

它不是终端插件，也不碰 agent：没有工具、没有审批、不写任何配置。整个插件只有两件事——
一层 `--dsw-*` token 覆盖，和一张从面板取来的背景图。

## 它改了什么

| 层面 | 换成 |
|---|---|
| 明暗 | 跟随面板的 `hdsl.theme.mode`（light / dark / system）：只在面板侧的值变化时写一次，不覆盖你在 dsh 里的临时切换 |
| 配色 | 面板把解析好的亮/暗两套 Monet 调色板导出到 `localStorage["hdsl.theme.palette"]`（同源），皮肤**原样取用**：顶栏 = `primaryContainer`、主按钮 = `primary`、用户气泡 = `primaryContainer` + `onPrimaryContainer`，与面板逐色一致；导出缺失时回落到种子色（`hdsl.theme.seed`）+ `color-mix` 近似。0.1.17 及之前直接用种子色近似，顶栏/按钮比面板亮一个色调（种子 `#E1540C`：面板顶栏 `#CC4900`，近似出来是 `#E1540C`），肉眼能看出偏色 |
| 材质 | 画布透明、层 1/2/3 与侧栏改成半透明（浅色 0.86–0.94，暗色 0.82–0.90），让壁纸透出来 |
| 圆角 | HMCL 的紧凑尺度：`sm/md/lg/xl/panel` = 4/6/8/10/8 px，取代 harness 默认的 12 px |
| 字体 | 面板的 CJK 字体栈（Noto Sans CJK SC → 思源 → 微软雅黑 → system-ui） |
| 背景 | 面板当前壁纸；取不到时回落面板默认壁纸，再取不到就是一套静态渐变（浅/深各一套） |
| 顶栏 | 面板的 40px **全宽**条：颜色 = 面板 `primaryContainer`（调色板接力，见上）；左侧是 dsh 的鲸鱼标志（按顶栏文字色决定反白还是保持深色）+ 皮肤自己写的「deepseek」字样，**不带 HARNESS 徽章**、无白底板；侧栏原来的 logo 行与折叠控件隐藏，避免压住「新会话」 |
| 侧栏 | 保持 dsh 自己的布局（可拖拽、原填充）——配色与圆角跟 token 走 |
| 按钮 | 主操作（新建会话）= 面板 `primary` 实心 + `onPrimary` 字 + 4px 圆角，悬停只加深阴影（同面板 `.btn-raised`） |
| 会话 | 保持 dsh 自己的行（卡片方案已按反馈撤掉） |
| 用户气泡 | 面板的 `primaryContainer` 气泡 + `onPrimaryContainer` 文字 + `14px 4px 14px 14px` 圆角 |

输入框**刻意不改**：harness 自己的卡片比面板的 12px 框更贴这套布局。

亮/暗两套是**同时**给的：`ctx.theme.overrideTokens` 要求每个 token 都带 `{ light, dark }`，
所以用户原来选的是 `light`、`dark` 还是 `system` 都不会被这个插件改掉。

## 壁纸是怎么共享的

面板把「选了哪张」存在 `localStorage["hdsl.wallpaper"]`（设备级偏好，不是服务端状态），
候选列表在 `GET /api/wallpapers`。插件在**同源**页面上读这两样：

1. 读 `localStorage["hdsl.wallpaper"]` 拿到 id；
2. `GET /api/wallpapers` 找到对应 url（找不到就用面板默认的 `builtin-2021-08-26`）；
3. `new Image()` 预加载成功后才把它写进 `--hdsl-skin-wallpaper`，失败就回落到固定渐变——
   绝不会为了壁纸把界面弄白；
4. 面板在**另一个标签页**换壁纸时，`storage` 事件会立刻跟上；同标签页的情况由 3 分钟一次的
   轮询兜底。

所以它只在「DSH 由面板反代、与面板同源」时才有壁纸——这也正是面板里的实际形态
（`/i/<id>/`）。直接开 `dsh --profile web` 的端口时读不到面板接口，界面会退化成渐变底。

## 安装

第一方插件随面板 jar 一起发：`build/first-party-plugins/` 下有一个
`nas200-timmy-dsh-hdsl-skin-<版本>.tgz`，装进**实例的 `web` profile**即可：

```sh
dsh plugin --profile web add file:<路径>/nas200-timmy-dsh-hdsl-skin-0.1.16.tgz
```

它的 `cordis.patch.yml` 会往 web 组合里插一行 `hdsl-skin`，组合包默认启用；重启
`dsh --profile web`（或让 HMR 重载）后生效。

## 兼容性（实测）

| 实例版本 | 安装 | 启动 | boot 图里出现 | client bundle | 静态接口 |
|---|---|---|---|---|---|
| `0.1.7-rc.2` | ✅ 依赖 + bundles | ✅ RUNNING | ✅ | ✅ 200 / 20 KB | token 与 `logoRow`/`brandMark`/`sidebarCol` 均在 |
| `0.2.1-rc.5` | ✅ | ✅ RUNNING | ✅ | ✅ 200 / 20 KB | 同 0.2 线 |
| `0.2.3-alpha.4` | ✅ | ✅ RUNNING | ✅ | ✅ 200 / 20 KB | 同 0.2 线 |
| `0.4.0-rc.2` | ✅ | ✅ RUNNING | ✅ | ✅ 组合 bundle 200 | 浏览器实测 `overrideTokens`、顶栏与主色生效 |

- 卸载（`dsh plugin remove`）会把依赖与 `dsh.profile.bundles` 一起摘干净，重装/重启无残留。
- **0.1.x 是实验性支持**：0.1.7-rc.2 实测能装、能启动、boot 图与 bundle 都正常，`ctx.theme`
  的 `overrideTokens`、皮肤用到的 `--dsw-*` token、以及 `logoRow`/`brandIdentity`/
  `brandMark`、`sidebarCol`/`centerCol` 这些类名在 0.1.7 里都存在。`engines.dsh` 从
  0.1.20 起放宽到 `>=0.1.7-rc.2 <0.5.0-0`；0.2.x / 0.3.x / 0.4.x 正式支持（0.4.0-rc.2
  已在真实浏览器里核过顶栏、主色与组合 bundle）。直连实例端口绕过面板打开时，皮肤请求的
  面板侧 `/api/wallpapers` 会 404 并退回内置渐变背景，走面板 `/i/<id>/` 入口则无此问题。

## 边界

- **网页半边接口**：`dsh.client` + `ctx.theme` 在 0.2–0.4 线一致，`engines.dsh`
  钉在 `>=0.1.7-rc.2 <0.5.0-0`。
- **不改功能**：没有服务、没有配置项、没有 host 侧逻辑（`lib/index.js` 是空实现，
  只为让 cordis 有一行可加载）。
- **不碰凭据与网络**：唯一一次网络请求是面板自己的 `/api/wallpapers`，带同源 cookie；
  其余全在 DOM 里。
- **token 是"覆盖"不是"替换"**：面板升级换了调色板时要改的是 `lib/client.js` 顶部的
  `TOKENS` 表，而不是去改 harness 的样式表。

## 检查

```sh
node plugins/dsh-hdsl-skin/scripts/check.mjs
```

离线、无依赖：校验清单与补丁、`node --check` 三个 JS，然后在一个桩 DOM 里真的执行
`lib/client.js` 的 factory 与 `apply()`——断言它注册成包名、向 `ctx.theme` 叠了双模式
token、注入了带 `data-hdsl-skin` 的样式表、按选中 id 应用壁纸、面板缺席时回落默认壁纸，
以及 dispose 后样式/变量/监听器全部收回。`gradle check` 只要有 Node 就会跑它。
