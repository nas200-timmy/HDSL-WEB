# web/ — 面板前端（Vue 3 + Vite + TypeScript）

本目录是 HDSL-web 面板的 Web 前端，独立实现（不依赖、不复用其他前端的代码）。

## 技术栈

- **Vue 3**（组合式 API）+ **vue-router** + **TypeScript**，构建用 **Vite**。
- **@xterm/xterm** + addon-fit：实例 Web 终端（一次性 ticket → `/ws/terminal/{ticket}`，
  PTY 字节走二进制帧，`resize` 走 JSON 文本帧）。
- **@noble/curves / hashes / ciphers**：登录/改密字段的一次性加密信封
  （X25519 → HKDF-SHA256 → ChaCha20-Poly1305），与服务端 `PasswordCrypto` 同一协议，
  实现于 `src/api/crypto.ts`。
- 无 UI 框架、无状态库：样式是 `src/styles/main.css` 一套手写设计系统；
  状态用 Vue 的 `reactive()` 手写轻量 store（`src/store/`）。

## 结构

```
src/
  api/        client.ts（fetch 封装 + __HDSL_BASE__ 基路径）、crypto.ts、types.ts
  store/      auth / instances / system / events（/ws 事件网关）/ terminal
  components/ 实例卡片、状态徽章、迷你走势图、终端覆盖层
  views/      登录/初始化、概览、dsh 实例、品牌列表与详情、任务、系统
```

## 页面与能力

- 登录与首跑初始化（加密信封提交密码）；
- 概览：CPU/内存走势、运行实例聚合、活跃任务；
- dsh 实例：列表、新建（版本来自 `/api/versions`）、启动/停止/删除、日志、打开网页、终端；
- 品牌实例（kimi/opencode/claude-web/octop/hermes/pi-web/qwen/mimo/minimax）与 ZCode：
  同款操作，Claude Web 终端先选内核；
- Web 终端：按 `/api/developer/status` 排好「密码 → 内核 → 终端」的顺序，
  开发者提权后申请 ticket、xterm 附着，断开即 detach（不杀进程）；
- 任务中心：进度、取消；系统页：面板信息、Node 运行时、改名/改密、开发者提权状态。

## 构建

```bash
npm install
npm run build      # 产物在 dist/，Gradle 的 syncWebDist 任务会拷进 jar
npm run typecheck  # vue-tsc
```

契约要点：构建产物的资源引用保持根相对（`/assets/…`），服务端的
`StaticServlet` 在子路径挂载（`HDSL_BASE_PATH`）时会重写 `<base href>` 与资源前缀；
运行时 API/WS 路径一律读注入的 `window.__HDSL_BASE__`（见 `src/api/client.ts`）。
