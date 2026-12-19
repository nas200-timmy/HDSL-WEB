/*
 * 应急 Agent 可复用的两块内容面板：
 * - RescueSettings：实例设置（开发者授权、权限模式、工作区、账户、独立 TUI）
 * - RescueStatusMonitor：状态监控（实例状态摘要 + panel_status + launch.log）
 * 同时用于品牌实例页卡片下方（内联）和 /rescue 统一实例页的对应分区。
 */
import { useState } from "react";
import { rescueApi, type RescueOverview, type RescueStatus } from "./rescueApi";

export function RescueSettings({
  status,
  onElevated,
}: {
  status: RescueStatus | null;
  onElevated?: () => void;
}) {
  const [password, setPassword] = useState("");
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const elevate = async () => {
    if (!password || busy) return;
    setBusy(true);
    setMessage(null);
    try {
      const bootstrap = await rescueApi.bootstrap();
      let sessionId = bootstrap.sessions[0]?.id;
      if (!sessionId) {
        if (!bootstrap.status.running) {
          setMessage("请先启动应急 Agent，再执行开发者授权");
          return;
        }
        const created = await rescueApi.createSession("授权会话", bootstrap.defaultConnectionId ?? "", null, "ask");
        sessionId = created.id;
      }
      const res = await rescueApi.elevate(sessionId, password);
      if (res.elevated) {
        setPassword("");
        setMessage("已解锁全权限授权（30 分钟有效，含全功能面板 API token）");
        onElevated?.();
      } else {
        setMessage(res.error ?? "授权失败");
      }
    } catch (e) {
      setMessage(e instanceof Error ? e.message : "授权失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div className="comp-row">
        <span className="comp-label">开发者授权</span>
        <span className="comp-value" style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
          <input
            type="password"
            className="input"
            style={{ maxWidth: 220 }}
            placeholder="开发者密码"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            onKeyDown={(e) => e.key === "Enter" && void elevate()}
          />
          <button className="btn btn-raised" disabled={!password || busy} onClick={() => void elevate()}>
            {busy ? "验证中…" : "解锁实例管理"}
          </button>
        </span>
      </div>
      <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6, padding: "2px 8px 8px" }}>
        默认仅开放通用文件/搜索/命令工具与只读诊断。输入开发者密码解锁
        <span className="mono"> instances:manage</span>、<span className="mono"> mc:admin</span> 与
        <span className="mono"> root:system</span>（面板以 root 运行时用于 pkg / root_file 的变更动作，30 分钟有效），
        并自动附带全功能面板 API token（C：http_request 调用 /api/*），密码与 token 均不进入模型上下文。
        {message && <span style={{ display: "block", color: "var(--monet-primary)", marginTop: 4 }}>{message}</span>}
      </p>

      <div className="divider" style={{ margin: "4px 0" }} />
      <div className="comp-row">
        <span className="comp-label">权限模式</span>
        <span className="comp-value" style={{ fontSize: 12, lineHeight: 1.7 }}>
          <div><b>始终询问（默认）</b>：只读自动放行；工作区是 git 工作树时，工作区内的文件编辑也自动放行（git 可回退），其余操作逐一向你确认。</div>
          <div><b>必要时询问</b>：自动完成常规修改和命令；只有危险命令（shutdown/reboot/mkfs/dd 写设备/systemctl poweroff 等，以及 rm -rf 目标不全在 /tmp、/temp 下）与 .git 控制路径访问仍会问你。</div>
          <div><b>完全自动</b>：所有操作和判断自动完成；只有计划模式下的计划仍会等你审阅。敏感文件、面板进程/运行中 jar 仍硬阻断。</div>
          <div style={{ color: "var(--monet-on-surface-variant)", marginTop: 2 }}>
            在新建会话或对话顶栏按会话切换；生命线硬保护在任何模式下都不可关闭。
          </div>
        </span>
      </div>

      <div className="divider" style={{ margin: "4px 0" }} />
      <div className="comp-row">
        <span className="comp-label">工作区</span>
        <span className="comp-value" style={{ fontSize: 12, lineHeight: 1.7 }}>
          <span className="mono">{status?.workspace ?? "—"}</span>
          <div style={{ color: "var(--monet-on-surface-variant)", marginTop: 2 }}>
            文件工具限制在数据目录内；<span className="mono">launcher-settings.json</span>、
            <span className="mono"> auth/</span>、<span className="mono">certs/</span>、
            <span className="mono">server.yaml</span>、<span className="mono">.env</span>
            与 SSH 私钥始终硬阻断。
          </div>
        </span>
      </div>

      <div className="divider" style={{ margin: "4px 0" }} />
      <div className="comp-row">
        <span className="comp-label">账户与模型</span>
        <span className="comp-value" style={{ fontSize: 12, lineHeight: 1.7 }}>
          直接复用面板「账户」里的模型账户，无需在应急 Agent 里重填 key；没有可用账户时，
          可在面板「账户」添加，或配置 HDSL_RESCUE_* / OPENAI_* / ANTHROPIC_* 环境变量。
        </span>
      </div>

      <div className="divider" style={{ margin: "4px 0" }} />
      <div className="comp-row">
        <span className="comp-label">独立 TUI</span>
        <span className="comp-value" style={{ fontSize: 12, lineHeight: 1.7 }}>
          <div>面板 Web 层故障时，可在终端直接运行（无需面板 Web 服务）：</div>
          <pre className="rescue-manage-pre" style={{ marginTop: 4, padding: "6px 10px" }}>
            java -jar hdsl-web.jar rescue --data &lt;数据目录&gt;
          </pre>
          <div style={{ color: "var(--monet-on-surface-variant)", marginTop: 2 }}>
            直接读取面板账户（launcher-settings.json）或 HDSL_RESCUE_* 环境变量。
            也可以点击实例卡片或顶部控制区的「终端」，通过面板 Web Shell 在浏览器里直接打开同一个 TUI
            （需启用 Web Shell、HTTPS 与开发者提权）。
          </div>
        </span>
      </div>
    </>
  );
}

export function RescueStatusMonitor({
  status,
  overview,
}: {
  status: RescueStatus | null;
  overview: RescueOverview | null;
}) {
  return (
    <>
      <div className="comp-row">
        <span className="comp-label">启用 / 运行</span>
        <span className="comp-value" style={{ display: "flex", gap: 6, flexWrap: "wrap" }}>
          <span className={`tag ${status?.enabled ? "running" : "plain"}`}>
            {status?.enabled ? "开关已启用" : "开关已关闭"}
          </span>
          <span className={`tag ${status?.running ? "running" : "plain"}`}>
            {status?.running ? "运行中" : "已停止"}
          </span>
        </span>
      </div>
      <div className="comp-row">
        <span className="comp-label">工作区（数据目录）</span>
        <span className="comp-value mono" style={{ fontSize: 12, wordBreak: "break-all" }}>
          {status?.workspace ?? "—"}
        </span>
      </div>
      <div className="comp-row">
        <span className="comp-label">内存中会话</span>
        <span className="comp-value">{status?.activeSessions ?? 0}</span>
      </div>
      <div className="comp-row">
        <span className="comp-label">最近启动</span>
        <span className="comp-value">
          {status?.lastStartedAt ? new Date(status.lastStartedAt).toLocaleString() : "—"}
        </span>
      </div>
      <div className="comp-row">
        <span className="comp-label">最近启动日志</span>
        <span className="comp-value">
          <pre className="rescue-manage-pre" style={{ maxHeight: 110, marginTop: 2 }}>
            {overview?.launchLog ?? "正在读取…"}
          </pre>
        </span>
      </div>
      <div className="divider" style={{ margin: "4px 0" }} />
      <div className="rescue-monitor-sub">面板与工具链诊断（panel_status）</div>
      <pre className="rescue-manage-pre" style={{ maxHeight: 220 }}>
        {overview?.statusText ?? "正在读取…"}
      </pre>
    </>
  );
}
