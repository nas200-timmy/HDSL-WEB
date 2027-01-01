# Codex Web UI

Codex Web UI 是面向本机和小型服务器的 Codex 网页界面。你可以在浏览器中管理本机 Codex 会话、发送任务、查看流式回复和编辑项目文件。界面支持附件、Plan 模式、审批和多会话排队。Web 服务通过 `codex app-server` 执行任务，Codex 管理登录状态、配置和会话记录。

![Codex Web UI 操作演示](https://hipldz.com/api/v1/website/image/ai-sharing/codex-webui-lite-demo.gif@original)

[主要功能](#主要功能) · [快速开始](#快速开始) · [部署](#部署) · [常见问题](#常见问题) · [文档](#文档)

## 主要功能

- **会话与工作记录**：点击回复上方的 `Worked for …` 展开进展，再点击操作摘要查看命令输出、文件差异和失败记录。
- **文件与预览**：按 `Ctrl+K` 或 `⌘K` 快速查找文件。文本和图片可直接预览，最大 10 MiB。DOCX、XLSX、PPTX 默认提供下载，点击 `Preview` 可在浏览器中预览不超过 5 MiB 的文档，无需安装 Office。
- **聊天图片**：生成的图片按单列展示，点击查看原图。服务器按需使用可选依赖 Sharp 生成缩略图，无法生成时自动返回原图。
- **后台活动**：点击侧栏底部或文件窗口右上角的活动图标，查看正在加载的文件、传输进度和最近六项任务。浏览器接管的下载可在浏览器下载列表中查看。

## 快速开始

### 环境要求

- Node.js `^20.19.0` 或 `>=22.12.0`。
- 已安装 Codex CLI，并完成登录或配置好认证方式。
- 启动 Web 服务的用户能够执行 `codex`，并有权访问目标工作目录。

### 安装与启动

下载或克隆本仓库，在项目根目录执行以下命令。Windows 使用命令提示符（CMD）。如需调用 VS Code 扩展自带的 Codex，参见 [Windows 配置](docs/deployment.md#windows)。

```bash
npm install
npm run build
npm start
```

打开 <http://127.0.0.1:8765/>，选择工作目录后即可发送任务。也可以在启动前设置 `CODEX_WEB_DEFAULT_WORKSPACE`。[默认工作目录配置](docs/configuration.md#默认工作目录)

### 2 核 2 GB 服务器

建议先将 `CODEX_WEB_MAX_TURNS` 和 `CODEX_WEB_MAX_PREVIEWS` 都设为 `1`，分别限制并发任务和文件预览传输。缩略图默认串行生成，磁盘缓存上限为 100 MiB。内存紧张时，可设置 `CODEX_WEB_THUMBNAILS=0` 并重启服务。[预览与缓存配置](docs/configuration.md#文件预览)

## 部署

服务默认只监听 `127.0.0.1:8765`，访问认证默认关闭。远程访问时，可以让 Node 服务继续监听本机地址，由 Nginx 提供 HTTPS 入口，并为 Web UI 启用访问认证。

以 Linux 上部署到 `/codex/` 为例。完成安装和构建后，如果前台服务仍在运行，先按 `Ctrl+C` 停止。用已登录 Codex 的服务账号在项目根目录运行以下命令，将示例密码换为实际密码。

```bash
export CODEX_WEB_BASE_PATH=/codex
export CODEX_WEB_AUTH='codex:替换为强密码'
npm start
```

先在服务器上访问 <http://127.0.0.1:8765/codex/> 验证服务，再按示例将 HTTPS 的 `/codex/` 代理到同一路径，并关闭响应缓冲以支持流式回复。[访问认证](docs/deployment.md#访问认证) · [Nginx 配置](docs/deployment.md#nginx-反向代理)

长期运行可使用 [systemd](docs/deployment.md#systemd) 或[后台脚本](docs/deployment.md#后台脚本)。在 Android 上可使用 [Termux 和 tmux](docs/deployment.md#android-termux--tmux)。

## 常见问题

### 找不到 dist-server/index.js

在项目根目录运行 `npm run build`，再运行 `npm start`。修改源码后也需要重新构建并重启服务。

### 模块 MIME 类型为 text/html

确认已重新构建，并检查 `CODEX_WEB_BASE_PATH` 与 Nginx 的 `location` 和 `proxy_pass` 是否一致。代理需覆盖整个子路径，包括静态资源和 API。[Nginx 配置](docs/deployment.md#nginx-反向代理)

### 新对话无法发送或未使用默认目录

在 **New thread** 中选择可访问的目录。如果已设置默认目录，检查服务进程是否收到 `CODEX_WEB_DEFAULT_WORKSPACE`，以及日志是否有 `Ignoring invalid CODEX_WEB_DEFAULT_WORKSPACE`。已有会话和分支使用各自的工作目录。[默认工作目录配置](docs/configuration.md#默认工作目录)

### 修改配置后未生效

在启动前设置环境变量并重启 Web 服务。项目不会自动加载 `.env`，页面中的 **Codex Restart** 只重启 app-server。全局权限从尚未启动的轮次生效。[配置生效方式](docs/configuration.md#配置生效) · [全局权限](docs/permissions.md#全局权限)

### 多个会话只有一个在执行

默认并发为 1。可将 `CODEX_WEB_MAX_TURNS` 设为 2–4 后重启服务。等待回答、审批以及已发现的外部运行会话也会占用名额。[并发与排队](docs/configuration.md#并发与排队)

### 流式回复延迟或连接中断

检查 Nginx 是否关闭响应缓冲、允许 SSE 长连接并保留浏览器的 Host。短暂断线会自动恢复。[Nginx 配置](docs/deployment.md#nginx-反向代理)

### 系统通知不出现

使用 HTTPS 或 localhost 访问，保持网页打开并允许站点通知。在 **Settings → Task notifications** 中点击 **Send test notification** 检查。[主题与通知](docs/usage.md#主题与通知)

### Account usage 显示 Unavailable

当前 Codex 认证方式未提供账号用量或限额数据。对话、文件和会话功能仍可使用。

## 文档

- [使用说明](docs/usage.md)涵盖会话、模型、Plan 模式、子 Agent 和通知。
- [文件与附件](docs/files.md)说明 Files 面板、文件链接和保存位置。
- [配置](docs/configuration.md)列出环境变量、上传限制和并发规则。
- [权限与审批](docs/permissions.md)介绍全局权限和 `config.toml` 示例。
- [部署指南](docs/deployment.md)提供 Linux、Windows、Termux、systemd 和 Nginx 配置示例。
- [演示](docs/demo.md)说明如何访问内置演示和导出静态 mock。
- [开发与维护](docs/development.md)涵盖开发运行、构建和资源占用。

## 许可证

[MIT License](LICENSE)
