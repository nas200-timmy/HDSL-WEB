# 开发指南

## 环境

- **JDK 21+**（后端与构建；虚拟线程是运行时特性，不是语法糖）
- **Node 20+** 只在构建前端时需要；`./gradlew jar` 会自动 `npm install && npm run build`
  并把产物打进 jar，目标机器不需要 Node
- Gradle 走 wrapper（Gradle Wrapper Neo，源码式 wrapper，首次自行编译下载）

## 常用命令

```bash
./gradlew jar          # 全量构建：前端 + 后端 + 测试 → build/libs/studio.jar
./gradlew test         # 只跑后端测试
./gradlew compileJava  # 最快的后端语法检查回路
```

前端热更新（代理 `/api` 到本地 3080，需要先 `java -jar ... --no-tls` 起着后端）：

```bash
cd web
npm install
npm run dev            # http://localhost:5180
```

前端只改不动后端时，jar 构建会复用 `web/dist`；加 `-PforceWeb` 强制重打前端。

## 目录结构

```
src/main/java/org/hdsl/studio/
├── Main.java                  # 入口：装配 DeploymentContext，起服务
├── DeploymentContext.java     # 部署形态契约（§1）
├── AuthGate.java              # 门禁契约（§1.2）
├── config/StudioConfig        # CLI + 环境变量
├── tls/SelfSigned             # 自签证书（Bouncy Castle）
├── auth/                      # PBKDF2 / 会话 / 限流 / 两种 Gate
├── db/Db                      # SQLite + 版本化 migration（PRAGMA user_version）
├── provider/                  # MediaProvider SPI、ModelSpec、JobHandle、注册表
│   └── placeholder/           # 内置演示供应商
├── job/                       # JobEngine（幂等/审批门/重试/对账）、JobEvents（SSE pub/sub）
├── asset/ArtifactStore        # 内容寻址文件库
├── server/                    # Jetty 装配、GateFilter、SPA 静态服务、Json
└── http/                      # /api/* servlets

web/                           # Vite + React + TS，暗房设计系统（§9）
├── src/theme.css              #   设计 token 唯一出处
├── src/api.ts                 #   相对路径 API 客户端
└── src/pages/                 #   创作 / 素材 / 队列 / 设置 / 登录 / 初始化

docs/studio.md                 # 设计契约——改行为前先改它
```

## 与面板的关系（项目中的项目）

**测试态**（高频重建看效果）：面板带 `HDSL_STUDIO_TEST=1` 跑时，`install()` 永不
「已安装」、启动自动重解最新内嵌 jar——重建容器/jar 后停→启实例即得新效果。
前端构建靠 inputs/outputs 增量检测，网页跟着源码走，没有「dist 还在就当最新」的坑。

## 与面板的关系（项目中的项目）

**源码已在面板仓库的 `studio/` 目录里**，跟随面板开发。面板的 `stageStudio` 任务
默认 `-PstudioDir=studio`（树内），构建面板 jar 时顺手跑本目录的 `./gradlew jar`
并打包产物。分离不是常驻第二仓库，而是**定期剥离 sync**（本目录自含
build.gradle.kts / gradlew / 测试 / Dockerfile，拷出去就是一个完整项目）。

## 分支与提交

- `main`：基座（许可、README、设计契约）
- `studio`：主开发分支，所有日常工作在这上面
- 提交说明用中文，格式 `type(scope): 主题`（`feat` / `fix` / `docs` / `chore` / `test`），
  正文记「为什么」；行为变更同步 CHANGELOG.md 的「未发布」节

## 写代码前

1. 读 [docs/studio.md](docs/studio.md)——它是契约与边界，不是参考文档
2. 行为与契约不一致时，先改契约（在 HDSL-WEB 仓库的 docs/studio.md 有母本，
   本仓库 docs/ 下是随行副本），再改代码，再记 CHANGELOG
3. 设计稿 §9.1 的禁止清单是硬性的：渐变光晕、玻璃拟态、大圆角、emoji 图标、
   shimmer、弹性动画、图片圆角投影——出现一个就算不合格

## 测试约定

- 供应商相关的测试走**契约测试**：placeholder 供应商就是为了「没 key 也能全链路测」
  存在的；真实供应商的测试用录播 fixture，不在测试里打真 API
- 涉及花钱路径（审批门、预算、幂等）的改动必须有对应测试
