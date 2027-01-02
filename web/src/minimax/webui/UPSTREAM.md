# webui — 移植自 mcode-webui/minimax-code（MIT）

本目录是上游 MiniMax Code WebUI 模型选择器的移植版本，来源：

- 仓库：https://github.com/mcode-webui/minimax-code（MIT，副本见 `../LICENSE.mcode-webui`，NOTICE 已登记）
- 提交：`940b39322e863f9d22433410a97dd24adbe1d5e1`
- 上游路径：`packages/webui/src/client/features/models/**`、`packages/webui/src/client/ui/{button,Dropdown}.tsx`、
  `packages/webui/src/client/projection/common/{dropdown-placement,overlay-geometry}.ts`、
  `packages/webui/src/client/styles/{button,dropdown,motion}.css`

## 现在保留的范围

模型目录（`ModelCatalogue` + `ModelPicker`）已在 2027-01-02 移除：工作台的模型选择器改用面板那套树
（`pages/chat/ModelPicker`），上游目录不再被任何代码引用。保留下来的是思考程度控件这一半，
由 `../MinimaxEffortControl.tsx` 负责接线。

| 路径 | 上游 | 说明 |
| --- | --- | --- |
| `contracts/model-view.ts` | 同名 | 只留 `WebuiModelPickerEntry` / `WebuiModelPickerDraft`；目录用的分组、选择请求与账号显示函数已删 |
| `projection/effort-scale.ts` / `thinking-control.ts` | 同名 | 原样；`thinking-control` 里上游从 `token-plan-model` 引入的常量就地内联 |
| `projection/model-draft.ts` | 同名 | 只留 `resolveModelDraftSelection`；跨来源保留草稿的 `preserveWebuiModelDraftForSourceSwitch` 已删 |
| `projection/dropdown-placement.ts` / `overlay-geometry.ts` | 同名 | 原样 |
| `ui/ModelEffortPanel.tsx` / `ModelEffortSlider.tsx` | 同名 | 原样 |
| `ui/button.tsx` | `ui/button.tsx` | 精简版，见下 |
| `ui/Dropdown.tsx` | `ui/Dropdown.tsx` | 精简版，见下 |
| `styles/*.css` | `client/styles/*` + `features/models/ui/models.css` | 见下；`models.css` 只剩思考程度控件的规则 |

### 已移除、以后需要时按上面的提交取回

- `contracts/{models,model-source,model-selection}.ts`
- `projection/model-picker-rows.ts`
- `ui/{ModelPicker,ModelCatalogue,icons}.tsx`
- `styles/models.css` 里模型目录、来源切换、模型胶囊触发器与上下文档位条的规则

## 移植原则

- **类名、DOM 结构、行为与文案保持上游原样**（`webui-*`），便于以后和上游做 diff。
- 样式选择器统一加 `.mm-root ` 前缀（工作台的 token 与样式都作用域在 `.mm-root` 下），
  并去掉上游的 `@layer components` 包裹，避免被本仓库未分层的规则压过。
- 相对导入改成显式扩展名（`.ts` / `.tsx`），与本仓库 `allowImportingTsExtensions` 一致。

## 相对上游的改动（刻意为之）

1. **button.tsx**：去掉页面加载骨架投影、共享 loading 浮层与 `contentGap` 布局类型——思考程度控件用不到。
   变体 / 尺寸的类名契约原样保留，所以 `button.css` 不用改。
2. **Dropdown.tsx**：去掉 overlay 协调器依赖栈（`overlay-coordinator`、`overlay-listeners`、`page`、
   `browser-capabilities`）。本仓库没有应用级图层注册表，而弹层同一时刻只有一个，
   因此每个打开的弹层自己挂一组 document 监听。保留：调用方自持 open 状态、portal + 视口坐标定位、
   退出动画、外部按下与 Escape 关闭、`onManagedRoute`（控件靠它响应关闭请求）。
   portal 目标改为触发器所在的 `.mm-root`（上游是 `document.body`），否则作用域化的样式与 token 不生效。
3. **动效**：`WebuiMotionSlot` / `WebuiMotion` / `FeedbackLiveRegion` 换成普通元素，类名与 `data-*` 不变；
   `motion.css` 只保留变量块、`.webui-motion-feedback` 过渡与 reduced-motion 兜底。
4. **样式**：
   - 上游注释在移植时剥掉（原文件里读）；
   - 删掉未移植组件的规则（`webui-provider-*`、`webui-model-select*`、`.webui-rail`）与 `@container` 块
     （本仓库没有 `webui-composer` 容器，且 Safari 15.6 不支持容器查询）；
   - 兼容底线（Chrome 109 / Firefox 115 / Safari 15.6）：`:has()` 改成等价的 `:focus-within`；
     两处 `color-mix()` 前面各补一条静态 rgba 兜底。
5. **图标**：上游用 `@tabler/icons-react`，本仓库已按上游要求加为依赖（精确版本 3.65.0）。
6. **`resolveEffortOptions`（`projection/thinking-control.ts`）**：在 `custom_provider` 前缀兜底成开/关开关之前，
   先看 `thinkingConfig.mode === "forced_off"` 或条目上的 `reasoning === false`（本仓库 `modelPickerAdapter` 透传），
   直接返回 `[]`——运行时明确声明不支持思考的自定义模型不显示假的开关。

## 与上游同步

上游文件按上表一一对应。更新时取上游新版本，按同样的规则改导入路径、作用域前缀与上述精简项；
`contracts/` 与 `projection/` 基本可以整文件覆盖（再按上表删掉目录专用的部分）。
