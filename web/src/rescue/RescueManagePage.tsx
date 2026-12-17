/*
 * 应急 Agent 的面板内嵌管理页（/rescue，套面板 Decorator，顶栏统一返回品牌实例）：
 *
 * 设置、监控、状态显示直接平铺在这一页上，不再拆独立整页或切 tab：
 * 1. 状态与启停卡片（启动 / 停止 / 首次权限过大确认 / 新标签页打开 Agent 网页）
 * 2. 设置卡片（开发者授权解锁实例管理、权限模式说明、工作区与独立 TUI 命令）
 * 3. 监控卡片（panel_status：工具链矩阵、实例数、磁盘/内存）
 * 4. 日志与检查点卡片（launch.log + 文件编辑备份一键回滚）
 */
import { useCallback, useEffect, useState } from "react";
import { withBase } from "../base";
import { requestDeveloperPassword } from "../elevation";
import {
  rescueApi,
  type RescueCheckpoint,
  type RescueOverview,
  type RescueStatus,
} from "./rescueApi";
import { RescueInstanceCard } from "./RescueInstanceCard";
import "./rescue.css";

export function RescueManagePage() {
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
      const bootstrap = await rescueApi.bootstrap();
      const sessionId = bootstrap.sessions[0]?.id;
      if (!sessionId) throw new Error("请先启动应急 Agent 并在「实例设置」中解锁实例管理权限");
      await rescueApi.restoreCheckpoint(sessionId, file);
      await refresh();
    } catch (e) {
      setError(e instanceof Error ? e.message : "回滚失败");
    } finally {
      setRestoring(null);
    }
  };

  return (
    <div className="page-content" style={{ overflowY: "auto", padding: 12 }}>
      <div style={{ maxWidth: 920, margin: "0 auto", display: "flex", flexDirection: "column", gap: 12 }}>
        {error && (
          <div className="form-error" style={{ display: "flex", alignItems: "center", gap: 10, flexWrap: "wrap" }}>
            <span style={{ flex: 1 }}>
              {error.includes("developer_elevation_required")
                ? "开发者守卫已开启：应急 Agent 的写操作需要开发者密码提权后才能执行。"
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

        {/* 1. 状态与启停卡片 */}
        {status ? (
          <RescueInstanceCard status={status} onStatusChange={setStatus} showOpenButton={false} />
        ) : (
          <div className="card" style={{ padding: 14 }}>正在读取应急 Agent 状态…</div>
        )}
        {status?.running && (
          <div className="card" style={{ padding: "10px 14px", display: "flex", alignItems: "center", gap: 10, flexWrap: "wrap" }}>
            <span style={{ fontSize: 13, flex: 1, minWidth: 200 }}>
              应急 Agent 正在运行。点右侧按钮在<b>新标签页</b>打开 Agent 网页开始对话与维修。
            </span>
            <button
              className="btn btn-raised ripple-host"
              onClick={() => window.open(withBase("/rescue/chat"), "_blank", "noopener")}
            >
              新标签页打开 Agent 网页
            </button>
          </div>
        )}

        {/* 2. 设置（直接平铺在页面上） */}
        <div className="card" style={{ padding: 14 }}>
          <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>实例设置</div>
          <ManageSettings onElevated={() => void refresh()} />
        </div>

        {/* 3. 监控：面板与工具链诊断 */}
        <div className="card" style={{ padding: 14 }}>
          <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>监控 · 面板与工具链诊断（panel_status）</div>
          <pre className="rescue-manage-pre">{overview?.statusText ?? "正在读取…"}</pre>
        </div>

        {/* 4. 日志与检查点 */}
        <div className="card" style={{ padding: 14 }}>
          <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 8 }}>启动 / 停止日志（launch.log）</div>
          <pre className="rescue-manage-pre" style={{ maxHeight: 220 }}>{overview?.launchLog ?? "正在读取…"}</pre>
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
        <span className="mono"> instances:manage</span> 与 <span className="mono">mc:admin</span>（15 分钟有效），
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
            在「新会话」或 Agent 网页顶栏按会话切换；生命线硬保护在任何模式下都不可关闭。
          </div>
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
