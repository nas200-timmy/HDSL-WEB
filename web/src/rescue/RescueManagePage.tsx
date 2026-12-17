/*
 * 应急 Agent 统一实例页（/rescue，套面板 Decorator，顶栏返回品牌实例）：
 *
 * 一个页面内用左侧分区导航切换：对话 / 概览 / 日志与检查点 / 设置。
 * 不再拆「对话页」和「管理页」两个独立页面——输入框、启停状态、设置与诊断
 * 都在同一个实例页里，风格与面板其它实例页一致。
 */
import { useCallback, useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { requestDeveloperPassword } from "../elevation";
import {
  rescueApi,
  type RescueCheckpoint,
  type RescueOverview,
  type RescueStatus,
} from "./rescueApi";
import { RescueInstanceCard } from "./RescueInstanceCard";
import { RescueChatPanel } from "./RescueChatPage";
import "./rescue.css";

type RescueTab = "chat" | "overview" | "logs" | "settings";

const TABS: { key: RescueTab; label: string; hint: string }[] = [
  { key: "chat", label: "对话", hint: "与 Agent 对话、处理审批" },
  { key: "overview", label: "概览", hint: "面板与工具链诊断" },
  { key: "logs", label: "日志与检查点", hint: "启动日志、文件回滚" },
  { key: "settings", label: "设置", hint: "开发者授权、权限模式、TUI" },
];

function parseTab(value: string | null): RescueTab {
  return value === "overview" || value === "logs" || value === "settings" ? value : "chat";
}

export function RescueManagePage() {
  const [searchParams, setSearchParams] = useSearchParams();
  const tab = parseTab(searchParams.get("tab"));
  const [status, setStatus] = useState<RescueStatus | null>(null);
  const [overview, setOverview] = useState<RescueOverview | null>(null);
  const [checkpoints, setCheckpoints] = useState<RescueCheckpoint[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [restoring, setRestoring] = useState<string | null>(null);

  const setTab = useCallback(
    (next: RescueTab) => {
      setSearchParams(next === "chat" ? {} : { tab: next }, { replace: true });
    },
    [setSearchParams],
  );

  const refreshStatus = useCallback(async () => {
    try {
      setStatus(await rescueApi.status());
      setError(null);
    } catch (e) {
      const msg = e instanceof Error ? e.message : "读取状态失败";
      setStatus(null);
      setError(msg);
    }
  }, []);

  const refreshDetail = useCallback(async () => {
    try {
      const [ov, cp] = await Promise.all([rescueApi.overview(), rescueApi.checkpoints()]);
      setOverview(ov);
      setCheckpoints(cp.checkpoints);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取诊断信息失败");
    }
  }, []);

  useEffect(() => {
    void refreshStatus();
    const timer = window.setInterval(() => void refreshStatus(), 10000);
    return () => window.clearInterval(timer);
  }, [refreshStatus]);

  useEffect(() => {
    if (tab === "overview" || tab === "logs" || tab === "settings") {
      void refreshDetail();
    }
  }, [tab, refreshDetail, status?.running]);

  const restore = async (file: string) => {
    setRestoring(file);
    setError(null);
    try {
      await rescueApi.restoreCheckpoint(undefined, file);
      await refreshDetail();
    } catch (e) {
      const msg = e instanceof Error ? e.message : "回滚失败";
      setError(msg);
    } finally {
      setRestoring(null);
    }
  };

  const tabs = useMemo(() => TABS, []);

  return (
    <div className="page-content rescue-shell">
      <div className="rescue-workspace">
        <aside className="rescue-subnav">
          <div className="rescue-subnav-title">应急 Agent</div>
          {tabs.map((item) => (
            <button
              key={item.key}
              className={`rescue-nav-item${tab === item.key ? " active" : ""}`}
              onClick={() => setTab(item.key)}
              title={item.hint}
            >
              {item.label}
            </button>
          ))}
          <div className="rescue-subnav-note">
            面板最后手段
            <br />
            权限过大，不可以经常日常使用。
          </div>
        </aside>

        <div className="rescue-workspace-main">
          {error && (
            <div className="form-error" style={{ display: "flex", alignItems: "center", gap: 10, flexWrap: "wrap" }}>
              <span style={{ flex: 1, minWidth: 180 }}>
                {error.includes("developer_elevation_required")
                  ? "开发者守卫已开启：应急 Agent 需要开发者密码提权后才能使用。"
                  : error}
              </span>
              {error.includes("developer_elevation_required") && (
                <button
                  className="btn btn-raised"
                  onClick={() => void requestDeveloperPassword().then((ok) => ok && window.location.reload())}
                >
                  输入开发者密码提权
                </button>
              )}
            </div>
          )}

          {status ? (
            <RescueInstanceCard status={status} onStatusChange={setStatus} showOpenButton={false} />
          ) : (
            <div className="card" style={{ padding: 14 }}>正在读取应急 Agent 状态…</div>
          )}

          {status && tab === "chat" && (
            <RescueChatPanel status={status} onOpenSettings={() => setTab("settings")} />
          )}

          {tab === "overview" && (
            <div className="rescue-tab-scroll">
              <div className="card" style={{ padding: 14 }}>
                <div className="rescue-card-title">面板与工具链诊断（panel_status）</div>
                <pre className="rescue-manage-pre">{overview?.statusText ?? "正在读取…"}</pre>
              </div>
              <div className="card" style={{ padding: 14 }}>
                <div className="rescue-card-title">实例摘要</div>
                <div className="comp-row">
                  <span className="comp-label">状态</span>
                  <span className="comp-value">
                    <span className={`tag ${status?.running ? "running" : "plain"}`}>
                      {status?.running ? "运行中" : "已停止"}
                    </span>
                  </span>
                </div>
                <div className="comp-row">
                  <span className="comp-label">工作区（数据目录）</span>
                  <span className="comp-value mono">{status?.workspace ?? "—"}</span>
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
              </div>
            </div>
          )}

          {tab === "logs" && (
            <div className="rescue-tab-scroll">
              <div className="card" style={{ padding: 14 }}>
                <div className="rescue-card-title">启动 / 停止日志（launch.log）</div>
                <pre className="rescue-manage-pre" style={{ maxHeight: 220 }}>
                  {overview?.launchLog ?? "正在读取…"}
                </pre>
              </div>
              <div className="card" style={{ padding: 14 }}>
                <div className="rescue-card-title">文件编辑检查点（{checkpoints.length}）</div>
                <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", margin: "0 0 10px", lineHeight: 1.6 }}>
                  Agent 每次覆盖或编辑文件前都会自动备份到工作区的
                  <span className="mono"> .rescue/checkpoints/</span>。恢复前会再次备份当前内容，因此回滚本身也可撤销；
                  恢复需要先在「设置」里用开发者密码解锁实例管理权限。
                </p>
                {checkpoints.length === 0 ? (
                  <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>暂无备份。</div>
                ) : (
                  <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                    {checkpoints.map((cp) => (
                      <div
                        key={cp.backupName}
                        style={{
                          display: "flex",
                          alignItems: "center",
                          gap: 10,
                          padding: "8px 10px",
                          border: "1px solid var(--monet-surface-container-highest)",
                          borderRadius: 8,
                          fontSize: 12,
                          flexWrap: "wrap",
                        }}
                      >
                        <span className="mono" style={{ flex: 1, minWidth: 160, wordBreak: "break-all" }}>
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
            </div>
          )}

          {tab === "settings" && (
            <div className="rescue-tab-scroll">
              <div className="card" style={{ padding: 14 }}>
                <div className="rescue-card-title">实例设置</div>
                <ManageSettings onElevated={() => void refreshDetail()} status={status} />
              </div>
            </div>
          )}
        </div>
      </div>
    </div>
  );
}

function ManageSettings({
  onElevated,
  status,
}: {
  onElevated: () => void;
  status: RescueStatus | null;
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
        <span className="mono"> instances:manage</span> 与 <span className="mono"> mc:admin</span>（15 分钟有效），
        密码仅提交给面板验证，不进入模型上下文。
        {message && <span style={{ display: "block", color: "var(--monet-primary)", marginTop: 4 }}>{message}</span>}
      </p>

      <div className="divider" style={{ margin: "4px 0" }} />
      <div className="comp-row">
        <span className="comp-label">权限模式</span>
        <span className="comp-value" style={{ fontSize: 12, lineHeight: 1.7 }}>
          <div><b>Ask（默认）</b>：只读自动放行；写文件、执行命令、面板写操作逐个审批。</div>
          <div><b>Auto Edit</b>：工作区内文件编辑自动放行；命令与面板写操作仍需审批。</div>
          <div><b>YOLO</b>：常规操作自动放行；敏感文件、面板进程/运行中 jar、自毁命令仍硬阻断。</div>
          <div style={{ color: "var(--monet-on-surface-variant)", marginTop: 2 }}>
            在「对话」分区的新建会话或顶栏按会话切换；生命线硬保护在任何模式下都不可关闭。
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
          </div>
        </span>
      </div>
    </>
  );
}
