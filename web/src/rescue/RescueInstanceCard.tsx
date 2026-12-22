/*
 * 「应急 Agent」实例卡片：面板原生、半独立的单实例。
 *
 * 有明确的启动 / 停止状态与操作；首次启动必须勾选「我明白应急 Agent 权限过大，
 * 仅用于救急」。停止后实例不可发起新回合，对话页也回到未启动引导。
 */
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { BoltIcon, TerminalIcon } from "../components/icons";
import { rescueApi, type RescueStatus } from "./rescueApi";

export function RescueInstanceCard({
  status,
  onStatusChange,
  showOpenButton = true,
  onOpenTerminal,
}: {
  status: RescueStatus;
  onStatusChange: (next: RescueStatus) => void;
  showOpenButton?: boolean;
  onOpenTerminal?: () => void;
}) {
  const nav = useNavigate();
  const [busy, setBusy] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [checked, setChecked] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const start = async (acknowledge: boolean) => {
    setBusy(true);
    setError(null);
    try {
      const next = await rescueApi.start(acknowledge);
      onStatusChange(next);
      setConfirmOpen(false);
      setChecked(false);
    } catch (e) {
      const message = e instanceof Error ? e.message : "启动失败";
      if (message.includes("acknowledgement_required")) {
        setConfirmOpen(true);
      } else {
        setError(message);
      }
    } finally {
      setBusy(false);
    }
  };

  const stop = async () => {
    setBusy(true);
    setError(null);
    try {
      const next = await rescueApi.stop();
      onStatusChange(next);
    } catch (e) {
      setError(e instanceof Error ? e.message : "停止失败");
    } finally {
      setBusy(false);
    }
  };

  const clickStart = () => {
    if (status.acknowledgedAt > 0) {
      void start(false);
    } else {
      setChecked(false);
      setConfirmOpen(true);
    }
  };

  return (
    <div className="card rescue-status-card">
      <div className="tlli" style={{ padding: "10px 12px", alignItems: "flex-start" }}>
        <span className="rescue-avatar" aria-hidden="true"><BoltIcon size={18} /></span>
        <span className="tlli-text" style={{ flex: 1, minWidth: 0 }}>
          <span className="tlli-title" style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
            应急 Agent
            <span className={`tag ${status.running ? "running" : "plain"}`}>
              {busy ? (status.running ? "正在停止…" : "正在启动…") : status.running ? "运行中" : "已停止"}
            </span>
            <span className="tag plain">面板最后手段 · 权限过大</span>
          </span>
          <span
            className="tlli-subtitle"
            style={{ whiteSpace: "normal", lineHeight: 1.6, marginTop: 4, display: "block" }}
          >
            不可以经常日常使用，请确认你明白自己在做什么。它可以直接读写面板数据、执行命令、修复实例与目录属主。
            {status.running
              ? ` · 工作区 ${status.workspace}`
              : " · 启动后才能发起对话与维修操作。"}
          </span>
          {error && (
            <span style={{ display: "block", color: "#dc2626", fontSize: 12, marginTop: 4 }}>{error}</span>
          )}
        </span>
        <span className="row-actions" style={{ display: "flex", gap: 8, alignItems: "center", flexShrink: 0 }}>
          {onOpenTerminal && (
            <button
              className="icon-btn on-variant ripple-host action-btn"
              title="在面板 Web Shell 终端里打开应急 TUI（需开发者提权与 HTTPS）"
              onClick={onOpenTerminal}
            >
              <TerminalIcon size={18} />
              <span className="action-label">终端</span>
            </button>
          )}
          {status.running ? (
            <>
              {showOpenButton && (
                <button className="btn btn-raised ripple-host" disabled={busy} onClick={() => nav("/rescue")}>
                  打开
                </button>
              )}
              <button className="btn btn-outline ripple-host" disabled={busy} onClick={() => void stop()}>
                {busy ? "停止中…" : "停止"}
              </button>
            </>
          ) : (
            <button className="btn btn-raised ripple-host" disabled={busy} onClick={clickStart}>
              {busy ? "启动中…" : "启动"}
            </button>
          )}
        </span>
      </div>

      {confirmOpen && (
        <div className="rescue-confirm">
          <div className="rescue-confirm-title">
            首次启动确认：我明白应急 Agent 权限过大
          </div>
          <p className="rescue-confirm-text">
            应急 Agent 是面板的最后手段，不适合日常开发使用。它拥有读写面板数据目录、执行命令、
            诊断与修复实例的权限；错误操作可能改动实例配置或数据。面板自身进程与运行中的 jar
            受硬保护不会被杀，但你仍需对每一次批准与命令负责。
          </p>
          <label style={{ display: "flex", alignItems: "center", gap: 8, fontSize: 12, marginBottom: 10 }}>
            <input type="checkbox" checked={checked} onChange={(e) => setChecked(e.target.checked)} />
            我明白应急 Agent 拥有过高权限，仅用于救急，不用于日常开发
          </label>
          <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
            <button className="btn btn-text" onClick={() => setConfirmOpen(false)}>
              取消
            </button>
            <button
              className="btn btn-raised"
              disabled={!checked || busy}
              onClick={() => void start(true)}
            >
              {busy ? "启动中…" : "确认并启动"}
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
