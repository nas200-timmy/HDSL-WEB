/*
 * 应急 Agent 的独立管理页（/rescue，独立整页，不套面板 Decorator）：
 *
 * 面板侧负责实例的设置、监控与状态显示：
 * - 概览：实例运行状态 + panel_status（工具链矩阵、实例数、磁盘/内存）
 * - 日志与检查点：launch.log 启动日志 + 文件编辑备份列表 + 一键回滚
 * - 设置：开发者授权（解锁实例管理）、权限模式说明、工作区与独立 TUI 命令
 *
 * 启动后可通过顶栏或卡片「新标签页打开」进入 /rescue/chat（实例 Agent 网页），
 * 那个页面专心干 Agent 的对话活。
 */
import { useCallback, useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import {
  ArrowBackIcon,
  FormatListBulletedIcon,
  RefreshIcon,
  SettingsIcon,
  TerminalIcon,
} from "../components/icons";
import { withBase } from "../base";
import {
  rescueApi,
  type RescueCheckpoint,
  type RescueOverview,
  type RescueStatus,
} from "./rescueApi";
import { RescueInstanceCard } from "./RescueInstanceCard";
import "./rescue.css";

type ManageTab = "overview" | "logs" | "settings";

export function RescueManagePage() {
  const nav = useNavigate();
  const [tab, setTab] = useState<ManageTab>("overview");
  const [status, setStatus] = useState<RescueStatus | null>(null);
  const [overview, setOverview] = useState<RescueOverview | null>(null);
  const [checkpoints, setCheckpoints] = useState<RescueCheckpoint[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [restoring, setRestoring] = useState<string | null>(null);

  const refresh = useCallback(async () => {
    try {
      const [st, ov, cp] = await Promise.all([
        rescueApi.status(),
        rescueApi.overview(),
        rescueApi.checkpoints(),
      ]);
      setStatus(st);
      setOverview(ov);
      setCheckpoints(cp.checkpoints);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取失败");
    }
  }, []);

  useEffect(() => {
    void refresh();
    const timer = window.setInterval(() => void refresh(), 15000);
    return () => window.clearInterval(timer);
  }, [refresh]);

  const restore = async (file: string) => {
    setRestoring(file);
    setError(null);
    try {
      await rescueApi.restoreCheckpoint(file);
      await refresh();
    } catch (e) {
      setError(e instanceof Error ? e.message : "回滚失败");
    } finally {
      setRestoring(null);
    }
  };

  return (
    <div className="rescue-manage-root">
      <header className="titlebar">
        <div className="titlebar-nav">
          <button
            className="titlebar-btn ripple-host"
            title="返回品牌实例"
            onClick={() => nav("/instances?view=brands&brand=rescue")}
          >
            <ArrowBackIcon size={16} />
          </button>
        </div>
        <span className="titlebar-title">应急 Agent · 管理</span>
        <span className={`tag ${status?.running ? "running" : "plain"}`} style={{ marginLeft: 8 }}>
          {status?.running ? "运行中" : "已停止"}
        </span>
        <span className="spacer" />
        <button
          className="btn btn-outline ripple-host"
          onClick={() => void refresh()}
          title="刷新状态"
        >
          <RefreshIcon size={15} /> 刷新
        </button>
        <button
          className="btn btn-raised ripple-host"
          disabled={!status?.running}
          title={status?.running ? "在新标签页打开 Agent 网页" : "请先在下方启动应急 Agent"}
          onClick={() => window.open(withBase("/rescue/chat"), "_blank", "noopener")}
        >
          打开 Agent 网页（新标签页）
        </button>
      </header>

      <div className="rescue-manage-body">
        <aside className="rescue-manage-nav">
          <button
            className={`side-item ripple-host${tab === "overview" ? " selected" : ""}`}
            onClick={() => setTab("overview")}
          >
            <span className="side-graphic"><FormatListBulletedIcon size={18} /></span>
            <span className="side-text"><span className="side-title">概览 / 状态</span></span>
          </button>
          <button
            className={`side-item ripple-host${tab === "logs" ? " selected" : ""}`}
            onClick={() => setTab("logs")}
          >
            <span className="side-graphic"><TerminalIcon size={18} /></span>
            <span className="side-text"><span className="side-title">日志与检查点</span></span>
          </button>
          <button
            className={`side-item ripple-host${tab === "settings" ? " selected" : ""}`}
            onClick={() => setTab("settings")}
          >
            <span className="side-graphic"><SettingsIcon size={18} /></span>
            <span className="side-text"><span className="side-title">设置 / 授权</span></span>
          </button>
        </aside>

        <main className="rescue-manage-content">
          {error && <div className="form-error" style={{ marginBottom: 10 }}>{error}</div>}

          {status && !status.running && (
            <div style={{ marginBottom: 14 }}>
              <RescueInstanceCard status={status} onStatusChange={setStatus} showOpenButton={false} />
            </div>
          )}

          {tab === "overview" && (
            <>
              <div className="card" style={{ padding: 14, marginBottom: 12 }}>
                <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>实例运行状态</div>
                <div className="comp-row">
                  <span className="comp-label">状态</span>
                  <span className="comp-value">{status?.running ? "运行中" : "已停止"}</span>
                </div>
                <div className="comp-row">
                  <span className="comp-label">工作区</span>
                  <span className="comp-value mono" style={{ fontSize: 12 }}>{status?.workspace ?? "…"}</span>
                </div>
                <div className="comp-row">
                  <span className="comp-label">活跃会话</span>
                  <span className="comp-value">{status?.activeSessions ?? 0}</span>
                </div>
                <div className="comp-row">
                  <span className="comp-label">首次确认时间</span>
                  <span className="comp-value" style={{ fontSize: 12 }}>
                    {status && status.acknowledgedAt > 0 ? new Date(status.acknowledgedAt).toLocaleString() : "尚未确认"}
                  </span>
                </div>
                <div className="comp-row">
                  <span className="comp-label">最近启动时间</span>
                  <span className="comp-value" style={{ fontSize: 12 }}>
                    {status && status.lastStartedAt > 0 ? new Date(status.lastStartedAt).toLocaleString() : "—"}
                  </span>
                </div>
              </div>
              <div className="card" style={{ padding: 14 }}>
                <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>面板与工具链诊断（panel_status）</div>
                <pre className="rescue-manage-pre">{overview?.statusText ?? "正在读取…"}</pre>
              </div>
            </>
          )}

          {tab === "logs" && (
            <>
              <div className="card" style={{ padding: 14, marginBottom: 12 }}>
                <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>启动 / 停止日志（launch.log）</div>
                <pre className="rescue-manage-pre">{overview?.launchLog ?? "正在读取…"}</pre>
              </div>
              <div className="card" style={{ padding: 14 }}>
                <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>
                  文件编辑检查点（{checkpoints.length}）
                </div>
                <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", margin: "0 0 10px" }}>
                  Agent 每次覆盖或编辑文件前都会自动备份。恢复前会再次备份当前内容，因此回滚本身也可撤销。
                </p>
                {checkpoints.length === 0 ? (
                  <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>暂无备份。</div>
                ) : (
                  <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                    {checkpoints.map((cp) => (
                      <div
                        key={cp.backupName}
                        style={{
                          display: "flex", alignItems: "center", gap: 10, padding: "8px 10px",
                          border: "1px solid var(--monet-surface-container-highest)", borderRadius: 8, fontSize: 12,
                        }}
                      >
                        <span className="mono" style={{ flex: 1, minWidth: 0, wordBreak: "break-all" }}>
                          {cp.originalPath ?? cp.backupName}
                          <span style={{ color: "var(--monet-on-surface-variant)", marginLeft: 8 }}>
                            {cp.size} B · {new Date(cp.modifiedAt).toLocaleString()}
                          </span>
                        </span>
                        <button
                          className="btn btn-outline"
                          disabled={!status?.running || restoring !== null || !cp.originalPath}
                          title={cp.originalPath ? "恢复此备份" : "旧格式备份缺少原始路径，无法自动定位"}
                          onClick={() => void restore(cp.backupName)}
                        >
                          {restoring === cp.backupName ? "恢复中…" : "恢复"}
                        </button>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </>
          )}

          {tab === "settings" && <ManageSettings onElevated={() => void refresh()} />}
        </main>
      </div>
    </div>
  );
}

function ManageSettings({ onElevated }: { onElevated: () => void }) {
  const [password, setPassword] = useState("");
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const elevate = async () => {
    if (!password || busy) return;
    setBusy(true);
    setMessage(null);
    try {
      // 开发者授权绑定到当前会话：先取/建一个会话用于提权，或直接对最近会话提权。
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
        setMessage("已解锁实例管理权限（15 分钟有效）");
        onElevated();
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
      <div className="card" style={{ padding: 14, marginBottom: 12 }}>
        <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>开发者授权（解锁实例管理）</div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6, margin: "0 0 10px" }}>
          默认仅开放通用文件/搜索/命令工具与只读诊断。输入开发者密码可解锁
          <span className="mono"> instances:manage</span> 与 <span className="mono">mc:admin</span>，
          15 分钟有效。密码仅提交给面板验证，不进入模型上下文。
        </p>
        <div style={{ display: "flex", gap: 8 }}>
          <input
            type="password"
            className="input"
            placeholder="开发者密码"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            onKeyDown={(e) => e.key === "Enter" && void elevate()}
          />
          <button className="btn btn-raised" disabled={!password || busy} onClick={() => void elevate()}>
            {busy ? "验证中…" : "授权"}
          </button>
        </div>
        {message && <div style={{ fontSize: 12, marginTop: 8, color: "var(--monet-on-surface-variant)" }}>{message}</div>}
      </div>

      <div className="card" style={{ padding: 14, marginBottom: 12 }}>
        <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>权限模式说明</div>
        <ul style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.8, paddingLeft: 18, margin: 0 }}>
          <li><b>Ask（默认）</b>：只读工具自动放行；写文件、执行命令、面板写操作逐个审批。</li>
          <li><b>Auto Edit</b>：工作区内文件编辑自动放行；命令与面板写操作仍需审批。</li>
          <li><b>YOLO</b>：常规操作自动放行；敏感文件、面板进程/运行中 jar、自毁命令仍硬阻断。</li>
        </ul>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6, marginTop: 8 }}>
          每个会话的权限模式在「新会话」或 Agent 网页顶部按会话选择；生命线硬保护在任何模式下都不可关闭。
        </p>
      </div>

      <div className="card" style={{ padding: 14 }}>
        <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>独立 TUI（面板 Web 层故障时）</div>
        <pre className="rescue-manage-pre">java -jar hdsl-web.jar rescue --data &lt;数据目录&gt;</pre>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6, marginTop: 6 }}>
          无需启动面板 Web 服务，直接读取面板账户（launcher-settings.json）或 HDSL_RESCUE_* 环境变量，
          在终端中完成对话与维修。
        </p>
      </div>
    </>
  );
}
