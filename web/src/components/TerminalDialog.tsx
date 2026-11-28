import { lazy, Suspense, useCallback, useEffect, useState } from "react";
import { createPortal } from "react-dom";
import { Button, IconButton, StateBadge } from "./ui";
import { Icon } from "./Icon";
import { errorMessage } from "../lib/http";
import { useDeveloper } from "../state/developer";
import type { TerminalOpenResult } from "../api/types";

interface TerminalDialogProps {
  open: boolean;
  title: string;
  subtitle?: string;
  onClose: () => void;
  openTerminal: () => Promise<TerminalOpenResult>;
}

const TerminalView = lazy(() =>
  import("./TerminalView").then((module) => ({ default: module.TerminalView })),
);

const friendly: Record<string, string> = {
  insecure_transport: "面板不在 HTTPS 下，终端被拒绝。请给面板配置证书后再试。",
  web_shell_disabled: "Web Shell 总开关已关闭。请到「设置 → 安全」里打开。",
  developer_elevation_required: "需要开发者权限。请先输入开发者密码。",
  developer_password_not_set: "还没有设置开发者密码。请到「设置 → 安全」里设置。",
  terminal_already_open: "这个实例已经有一个终端在运行，正在尝试重新接入。",
  terminal_unsupported_platform: "这台机器没有可用的伪终端（Windows 需要 10 1809 及以上）。",
};

function explain(message: string): string {
  const match = /^([a-z0-9_]+):\s*(.*)$/.exec(message);
  if (match) {
    const base = friendly[match[1]];
    if (base) return match[2] ? `${base}（${match[2]}）` : base;
  }
  return message;
}

export function TerminalDialog({ open, title, subtitle, onClose, openTerminal }: TerminalDialogProps) {
  const dev = useDeveloper();
  const [ticket, setTicket] = useState<TerminalOpenResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState("disconnected");
  const [reconnectKey, setReconnectKey] = useState(0);

  const connect = useCallback(async () => {
    setBusy(true);
    setError(null);
    setTicket(null);
    try {
      setTicket(await openTerminal());
    } catch (e) {
      setError(explain(errorMessage(e)));
    } finally {
      setBusy(false);
    }
  }, [openTerminal]);

  useEffect(() => {
    if (!open) {
      setTicket(null);
      setError(null);
      setStatus("disconnected");
      return;
    }
    void connect();
  }, [open, reconnectKey, connect]);

  if (!open) return null;

  return createPortal(
    <div className="terminal-overlay" role="dialog" aria-modal="true">
      <div className="terminal-window">
        <header className="terminal-bar">
          <div className="terminal-title">
            <Icon name="terminal" size={17} />
            <div>
              <strong>{title}</strong>
              {subtitle && <span>{subtitle}</span>}
            </div>
          </div>
          <div className="terminal-tools">
            <span className={`terminal-status status-${status}`}>
              {status === "ready" || status === "connected"
                ? "已连接"
                : status === "exited"
                  ? "已退出"
                  : status === "closed"
                    ? "已断开"
                    : status === "error"
                      ? "连接错误"
                      : "连接中"}
            </span>
            <Button variant="ghost" size="sm" icon="refresh" onClick={() => setReconnectKey((n) => n + 1)}>
              重连
            </Button>
            <IconButton icon="close" label="关闭终端" onClick={onClose} />
          </div>
        </header>

        {ticket ? (
          <Suspense fallback={<div className="terminal-placeholder"><span className="spinner" /><p>载入终端…</p></div>}>
            <TerminalView
              key={ticket.ticket}
              wsPath={ticket.ws}
              onStatus={setStatus}
              onExit={(code) => setStatus(code === 0 ? "exited" : "error")}
            />
          </Suspense>
        ) : (
          <div className="terminal-placeholder">
            {busy ? (
              <>
                <span className="spinner" />
                <p>正在申请终端票据…</p>
              </>
            ) : error ? (
              <>
                <Icon name="error" size={26} />
                <p>{error}</p>
                <div className="terminal-placeholder-actions">
                  {error.includes("开发者") && (
                    <Button variant="tonal" icon="shield" onClick={() => dev.askElevation()}>
                      输入开发者密码
                    </Button>
                  )}
                  <Button variant="primary" icon="refresh" onClick={() => setReconnectKey((n) => n + 1)}>
                    重试
                  </Button>
                </div>
              </>
            ) : (
              <StateBadge state="stopped" />
            )}
          </div>
        )}
      </div>
    </div>,
    document.body,
  );
}
