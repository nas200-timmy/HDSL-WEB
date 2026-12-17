/*
 * 品牌实例视图内的「应急 Agent」固定实例卡片：
 * 观感、状态徽章、启动/停止与更多操作与品牌实例列表一致，但全局锁死单实例，
 * 不提供新建或删除；点击「打开」进入独立整页管理页 /rescue。
 */
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { MoreVertIcon, RocketLaunchIcon } from "../components/icons";
import { PopupItem, PopupMenu } from "../components/PopupMenu";
import { withBase } from "../base";
import { rescueApi, type RescueStatus } from "./rescueApi";

export function RescueBrandPanel({
  status,
  onStatusChange,
}: {
  status: RescueStatus;
  onStatusChange: (next: RescueStatus) => void;
}) {
  const nav = useNavigate();
  const [busy, setBusy] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [checked, setChecked] = useState(false);
  const [menuAnchor, setMenuAnchor] = useState<HTMLElement | null>(null);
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
      const msg = e instanceof Error ? e.message : "启动失败";
      if (msg.includes("acknowledgement_required")) setConfirmOpen(true);
      else setError(msg);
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
    if (status.acknowledgedAt > 0) void start(false);
    else setConfirmOpen(true);
  };

  return (
    <div className="card" style={{ flex: 1, minHeight: 200, display: "flex", flexDirection: "column", padding: 0 }}>
      <div className="toolbar-row brand-instance-toolbar" style={{ padding: "6px 12px", flexShrink: 0 }}>
        <span style={{ fontSize: 13, fontWeight: 600, flex: "none" }}>应急 Agent 实例</span>
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          {status.running ? "1 个运行中" : "1 个实例（已停止）"}
        </span>
        <span className="spacer" />
        <button
          className="btn btn-outline ripple-host"
          disabled={busy || !status.running}
          title={status.running ? "停止应急 Agent 实例" : "应急 Agent 当前未运行"}
          onClick={() => void stop()}
        >
          {busy && status.running ? "停止中…" : "停止"}
        </button>
        <button
          className="btn btn-raised ripple-host"
          disabled={busy}
          onClick={() => (status.running ? window.open(withBase("/rescue/chat"), "_blank", "noopener") : clickStart())}
        >
          {status.running ? "打开（新标签页）" : busy ? "启动中…" : "启动"}
        </button>
      </div>

      <div className="list-body scroll-hover brand-instance-list">
        {confirmOpen && (
          <div className="hint warning" style={{ margin: "8px 12px", padding: "10px 12px", lineHeight: 1.7 }}>
            <div style={{ fontWeight: 600, marginBottom: 4 }}>首次启动确认：我明白应急 Agent 权限过大</div>
            <div style={{ fontSize: 12 }}>
              应急 Agent 是面板最后手段，不可以经常日常使用。权限过大，请确认你明白自己在做什么。
              它可以直接读写面板工作区、执行命令、修复实例与目录属主；面板进程与运行中的 jar 受硬保护不可杀，
              但你仍需对每一次批准与命令负责。
            </div>
            <label style={{ display: "flex", alignItems: "center", gap: 8, fontSize: 12, margin: "8px 0" }}>
              <input type="checkbox" checked={checked} onChange={(e) => setChecked(e.target.checked)} />
              我明白应急 Agent 拥有过高权限，仅用于救急，不用于日常开发
            </label>
            <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
              <button className="btn btn-text" onClick={() => setConfirmOpen(false)}>取消</button>
              <button className="btn btn-raised" disabled={!checked || busy} onClick={() => void start(true)}>
                {busy ? "启动中…" : "确认并启动"}
              </button>
            </div>
          </div>
        )}

        {error && <div className="form-error" style={{ margin: "6px 12px" }}>{error}</div>}

        <div className="tlli" style={{ padding: "8px 12px", cursor: status.running ? "pointer" : "default" }}
             onClick={() => status.running && nav("/rescue")}>
          <span
            style={{
              width: 32, height: 32, borderRadius: 8, background: "#fef3c7", color: "#b45309",
              display: "inline-flex", alignItems: "center", justifyContent: "center",
              fontSize: 17, flexShrink: 0, marginRight: 4,
            }}
          >
            ⚕
          </span>
          <span className="tlli-text">
            <span className="tlli-title">
              应急 Agent
              <span className={`tag ${status.running ? "running" : "plain"}`}>
                {busy ? (status.running ? "正在停止…" : "正在启动…") : status.running ? "运行中" : "已停止"}
              </span>
              <span className="tag plain" title="面板原生服务，不需要启动外部 Node/Python 进程">原生</span>
              <span className="tag plain" style={{ background: "#fef3c7", color: "#92400e" }}>权限过大</span>
            </span>
            <span className="tlli-subtitle" style={{ whiteSpace: "normal", lineHeight: 1.5 }}>
              rescue · 单实例 · 面板最后手段，不可以经常日常使用，请确认你明白自己在做什么
            </span>
          </span>
          <span className="row-actions" onClick={(e) => e.stopPropagation()}>
            <button
              className="icon-btn on-variant ripple-host"
              title={status.running ? "停止" : "启动"}
              disabled={busy}
              onClick={() => (status.running ? void stop() : clickStart())}
            >
              <RocketLaunchIcon size={18} />
            </button>
            <button
              className="btn btn-raised ripple-host"
              disabled={!status.running || busy}
              title={status.running ? "新标签页打开 Agent 网页" : "请先启动应急 Agent"}
              onClick={() => window.open(withBase("/rescue/chat"), "_blank", "noopener")}
            >
              打开
            </button>
            <button
              className="btn btn-outline ripple-host"
              title="进入实例管理页（状态、日志、检查点、设置）"
              onClick={() => nav("/rescue")}
            >
              管理
            </button>
            <button
              className="icon-btn on-variant ripple-host"
              title="更多操作"
              onClick={(e) => setMenuAnchor(e.currentTarget)}
            >
              <MoreVertIcon size={18} />
            </button>
          </span>
        </div>
      </div>

      <div style={{ padding: "8px 12px", borderTop: "1px solid var(--monet-surface-container-highest)", fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
        说明：面板原生单实例，随面板生命周期存在，不可新建或删除；必须手动启动才能使用，面板重启后默认回到「已停止」。
      </div>

      <PopupMenu open={menuAnchor !== null} anchor={menuAnchor} onClose={() => setMenuAnchor(null)}>
        <PopupItem
          icon={<RocketLaunchIcon size={16} />}
          onClick={() => {
            setMenuAnchor(null);
            if (status.running) void stop();
            else clickStart();
          }}
        >
          {status.running ? "停止实例" : "启动实例"}
        </PopupItem>
        <PopupItem
          onClick={() => {
            setMenuAnchor(null);
            if (status.running) window.open(withBase("/rescue/chat"), "_blank", "noopener");
            else setError("请先启动应急 Agent，再打开 Agent 网页");
          }}
        >
          打开 Agent 网页（新标签页）
        </PopupItem>
        <PopupItem
          onClick={() => {
            setMenuAnchor(null);
            nav("/rescue");
          }}
        >
          管理（状态 / 日志 / 检查点 / 设置）
        </PopupItem>
      </PopupMenu>
    </div>
  );
}
