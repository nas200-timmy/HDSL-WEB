/*
 * 品牌实例视图内的「应急 Agent」固定实例卡片：
 * 与其它品牌实例同款行内控制（启动/停止、打开、设置、更多），全局锁死单实例。
 * 因为是单实例、卡片下方天然有空间，直接把「实例设置」和「状态监控」平铺在卡片下面，
 * 不再把常用控制藏进独立管理页；「打开」仍在新标签页进入 /rescue 对话页。
 */
import { useCallback, useEffect, useState } from "react";
import { CloseIcon, MoreVertIcon, PublicIcon, RocketLaunchIcon, SettingsIcon, TerminalIcon } from "../components/icons";
import { PopupItem, PopupMenu } from "../components/PopupMenu";
import { TerminalWindow, type TerminalTargetInfo } from "../components/TerminalWindow";
import { withBase } from "../base";
import { rescueApi, type RescueOverview, type RescueStatus } from "./rescueApi";
import { RescueSettings, RescueStatusMonitor } from "./RescuePanels";
import "./rescue.css";

export function RescueBrandPanel({
  status,
  onStatusChange,
}: {
  status: RescueStatus;
  onStatusChange: (next: RescueStatus) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [checked, setChecked] = useState(false);
  const [menuAnchor, setMenuAnchor] = useState<HTMLElement | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [overview, setOverview] = useState<RescueOverview | null>(null);
  const [terminalTarget, setTerminalTarget] = useState<TerminalTargetInfo | null>(null);

  const refreshOverview = useCallback(async () => {
    try {
      setOverview(await rescueApi.overview());
    } catch {
      // 诊断信息读取失败不阻塞卡片本身；按需重试即可。
    }
  }, []);

  useEffect(() => {
    let alive = true;
    const load = () => {
      void refreshOverview();
      rescueApi
        .status()
        .then((st) => {
          if (alive) onStatusChange(st);
        })
        .catch(() => {});
    };
    void load();
    const timer = window.setInterval(load, 15000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [onStatusChange, refreshOverview]);

  useEffect(() => {
    void refreshOverview();
  }, [status.running, refreshOverview]);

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
    else {
      setChecked(false);
      setConfirmOpen(true);
    }
  };

  const openPage = (tab?: "chat" | "overview" | "logs") => {
    const query = !tab || tab === "chat" ? "" : `?tab=${tab}`;
    window.open(withBase(`/rescue${query}`), "_blank", "noopener");
  };

  const scrollToSettings = () => {
    document.getElementById("rescue-inline-settings")?.scrollIntoView({ behavior: "smooth", block: "start" });
  };

  return (
    <div className="card" style={{ flex: 1, minHeight: 200, display: "flex", flexDirection: "column", padding: 0 }}>
      <div className="toolbar-row brand-instance-toolbar" style={{ padding: "6px 12px", flexShrink: 0 }}>
        <span style={{ fontSize: 13, fontWeight: 600, flex: "none" }}>应急 Agent 实例</span>
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          {status.running ? "1 个运行中" : "1 个实例（已停止）"}
        </span>
        <span className="spacer" />
        <span className="tag plain" title="全局锁死单实例，不可新建或删除">单实例锁定</span>
      </div>

      <div className="list-body scroll-hover brand-instance-list">
        {confirmOpen && (
          <div className="hint warning" style={{ margin: "8px 12px", padding: "10px 12px", lineHeight: 1.7 }}>
            <div style={{ fontWeight: 600, marginBottom: 4 }}>首次启动确认：我明白应急 Agent 权限过大</div>
            <div style={{ fontSize: 12 }}>
              应急 Agent 是面板最后手段，不可以经常日常使用。权限过大，请确认你明白自己在做什么。
              它可以直接读写面板数据目录、执行命令、修复实例与目录属主；面板进程与运行中的 jar 受硬保护不可杀，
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

        <div className="tlli" style={{ padding: "6px 12px" }} onClick={scrollToSettings}>
          <span
            className="side-graphic lg"
            style={{ width: 32, height: 32, borderRadius: 8, flexShrink: 0 }}
          >
            <RocketLaunchIcon size={18} />
          </span>
          <span className="tlli-text">
            <span className="tlli-title">
              应急 Agent
              <span className={`tag ${status.running ? "running" : "plain"}`}>
                {busy ? (status.running ? "正在停止…" : "正在启动…") : status.running ? "运行中" : "已停止"}
              </span>
              <span className="tag plain" title="面板原生服务，不需要启动外部 Node/Python 进程">原生</span>
              <span className="tag plain">权限过大</span>
            </span>
            <span className="tlli-subtitle" style={{ whiteSpace: "normal", lineHeight: 1.5 }}>
              rescue · 单实例 · 面板最后手段，不可以经常日常使用，请确认你明白自己在做什么
            </span>
          </span>
          <span className="row-actions" onClick={(e) => e.stopPropagation()}>
            <button
              className="icon-btn on-variant ripple-host action-btn"
              title={status.running ? "停止应急 Agent" : "启动应急 Agent"}
              disabled={busy}
              onClick={() => (status.running ? void stop() : clickStart())}
            >
              {status.running ? <CloseIcon size={18} /> : <RocketLaunchIcon size={18} />}
              <span className="action-label">{busy ? (status.running ? "停止中…" : "启动中…") : status.running ? "停止" : "启动"}</span>
            </button>
            <button
              className="icon-btn on-variant ripple-host action-btn"
              title="在面板 Web Shell 终端里打开应急 TUI（需开发者提权与 HTTPS）"
              onClick={() => setTerminalTarget({ kind: "rescue", id: "rescue", name: "应急 Agent" })}
            >
              <TerminalIcon size={18} />
              <span className="action-label">终端</span>
            </button>
            <button
              className="icon-btn on-variant ripple-host action-btn"
              title={status.running ? "新标签页打开应急 Agent" : "请先启动应急 Agent"}
              disabled={!status.running || busy}
              onClick={() => openPage("chat")}
            >
              <PublicIcon size={18} />
              <span className="action-label">打开</span>
            </button>
            <button
              className="icon-btn on-variant ripple-host action-btn"
              title="跳到下方实例设置"
              onClick={scrollToSettings}
            >
              <SettingsIcon size={18} />
              <span className="action-label">设置</span>
            </button>
            <button
              className="icon-btn on-variant ripple-host action-btn"
              title="更多操作"
              onClick={(e) => setMenuAnchor(e.currentTarget)}
            >
              <MoreVertIcon size={18} />
              <span className="action-label">更多</span>
            </button>
          </span>
        </div>

        <div className="divider" style={{ margin: "4px 12px" }} />

        <div className="rescue-inline-grid">
          <section className="rescue-inline-card" id="rescue-inline-settings">
            <div className="rescue-card-title">实例设置</div>
            <RescueSettings status={status} onElevated={() => void refreshOverview()} />
          </section>
          <section className="rescue-inline-card" id="rescue-inline-monitor">
            <div className="rescue-card-title">状态监控</div>
            <RescueStatusMonitor status={status} overview={overview} />
          </section>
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
            setTerminalTarget({ kind: "rescue", id: "rescue", name: "应急 Agent" });
          }}
        >
          在 Web Shell 终端打开 TUI
        </PopupItem>
        <PopupItem
          onClick={() => {
            setMenuAnchor(null);
            if (status.running) openPage("chat");
            else setError("请先启动应急 Agent，再打开实例页");
          }}
        >
          打开应急 Agent（新标签页）
        </PopupItem>
        <PopupItem
          onClick={() => {
            setMenuAnchor(null);
            openPage("overview");
          }}
        >
          概览与诊断（新标签页）
        </PopupItem>
        <PopupItem
          onClick={() => {
            setMenuAnchor(null);
            openPage("logs");
          }}
        >
          日志与检查点（新标签页）
        </PopupItem>
      </PopupMenu>

      <TerminalWindow
        target={terminalTarget}
        onClose={() => {
          setTerminalTarget(null);
          void refreshOverview();
        }}
      />
    </div>
  );
}
