// ---------------------------------------------------------------------------
// Web Shell terminal. Flow (docs/web-shell.md, terminal-protocol.md):
//   developer/status → (set password) → (elevate) → (kernel pick, Claude Web)
//   → POST …/terminal → ticket → WSS /ws/terminal/<ticket> (binary PTY frames)
// Closing the window only detaches; the agent keeps running.
// ---------------------------------------------------------------------------

import { useCallback, useEffect, useRef, useState } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { api, wsUrl } from "../api";
import { Icon } from "../icons";
import { useStore, type InstanceRef } from "../store";
import { Dialog, useToast } from "../ui";
import type { DeveloperStatus, TerminalTicket } from "../types";

interface Kernel {
  id: string;
  label: string;
  available: boolean;
  detail?: string;
}

export function useTerminalFlow() {
  const store = useStore();
  const toast = useToast();
  const [ticket, setTicket] = useState<TerminalTicket | null>(null);
  const [target, setTarget] = useState<InstanceRef | null>(null);
  const [stage, setStage] = useState<
    | { kind: "idle" }
    | { kind: "set-password"; ref: InstanceRef; resume?: string }
    | { kind: "elevate"; ref: InstanceRef; resume?: string }
    | { kind: "kernel"; ref: InstanceRef; kernels: Kernel[]; resume?: string }
  >({ kind: "idle" });

  const endpoint = (ref: InstanceRef, suffix: string) =>
    ref.family === "dsh"
      ? `/api/instances/${encodeURIComponent(ref.id)}${suffix}`
      : ref.family === "zcode"
        ? `/api/zcode/instances/${encodeURIComponent(ref.id)}${suffix}`
        : `/api/brands/${encodeURIComponent(ref.brand ?? "")}/instances/${encodeURIComponent(ref.id)}${suffix}`;

  const begin = useCallback(
    async (ref: InstanceRef, resume?: string) => {
      let status: DeveloperStatus | null = null;
      try {
        status = await api<DeveloperStatus>("/api/developer/status");
      } catch {
        // old panels: fall through and let the terminal endpoint speak
      }
      if (status && !status.https) {
        toast("面板不在 HTTPS 下，终端不可用（insecure_transport）", true);
        return;
      }
      if (status && !status.webShellEnabled) {
        toast("Web Shell 总开关已关闭（web_shell_disabled）", true);
        return;
      }
      if (status && !status.devPasswordSet) {
        setStage({ kind: "set-password", ref, resume });
        return;
      }
      if (status && !status.elevated) {
        setStage({ kind: "elevate", ref, resume });
        return;
      }
      await open(ref, resume);
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [toast],
  );

  const open = useCallback(
    async (ref: InstanceRef, resume?: string, kernel?: string) => {
      if (kernel == null && ref.family === "brand" && ref.brand === "claude-web") {
        try {
          const body = await api<{ kernels: Kernel[]; default: string }>(endpoint(ref, "/terminals"));
          const usable = (body.kernels ?? []).filter((item) => item.available);
          if (usable.length > 1) {
            setStage({ kind: "kernel", ref, kernels: body.kernels ?? [], resume });
            return;
          }
          kernel = usable[0]?.id;
        } catch {
          // 404: only one TUI — proceed without a kernel
        }
      }
      try {
        const params = new URLSearchParams();
        if (resume) params.set("resume", resume);
        if (kernel) params.set("kernel", kernel);
        const suffix = `/terminal${params.size ? `?${params.toString()}` : ""}`;
        const result = await api<TerminalTicket>(endpoint(ref, suffix), { method: "POST", body: {} });
        setTarget(ref);
        setTicket(result);
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        toast(message, true);
      }
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [toast],
  );

  const close = useCallback(() => {
    setTicket(null);
    setTarget(null);
    void store.refreshInstances();
    void store.refreshExternal();
  }, [store]);

  const stopTerminal = useCallback(async () => {
    if (!target) return;
    try {
      await api(endpoint(target, "/terminal"), { method: "DELETE" });
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
    close();
  }, [target, close, toast]);

  const dialogs = (
    <>
      {stage.kind === "set-password" && (
        <SetDevPasswordDialog
          onDone={() => {
            const { ref, resume } = stage;
            setStage({ kind: "idle" });
            void store.refreshDevStatus().then(() => setStage({ kind: "elevate", ref, resume }));
          }}
          onClose={() => setStage({ kind: "idle" })}
        />
      )}
      {stage.kind === "elevate" && (
        <ElevateDialog
          onDone={() => {
            const { ref, resume } = stage;
            setStage({ kind: "idle" });
            void store.refreshDevStatus().then(() => void open(ref, resume));
          }}
          onClose={() => setStage({ kind: "idle" })}
        />
      )}
      {stage.kind === "kernel" && (
        <Dialog
          title="选择内核"
          onClose={() => setStage({ kind: "idle" })}
          actions={[{ label: "取消", onClick: () => setStage({ kind: "idle" }) }]}
        >
          {stage.kernels.map((kernel) => (
            <div className="comp-row" key={kernel.id}>
              <div className="comp-text">
                <div className="comp-label">{kernel.label}</div>
                {kernel.detail && <div className="comp-sub">{kernel.detail}</div>}
              </div>
              <button
                className="btn-border"
                disabled={!kernel.available}
                onClick={() => {
                  const { ref, resume } = stage;
                  setStage({ kind: "idle" });
                  void open(ref, resume, kernel.id);
                }}
              >
                选择
              </button>
            </div>
          ))}
        </Dialog>
      )}
    </>
  );

  const overlay =
    ticket && ticket.mode === "pty" && ticket.ws && target ? (
      <TerminalWindow
        ref_={target}
        ticket={ticket}
        onClose={close}
        onKill={stopTerminal}
      />
    ) : null;

  return { begin, dialogs, overlay, openTarget: target };
}

function SetDevPasswordDialog({ onDone, onClose }: { onDone: () => void; onClose: () => void }) {
  const [admin, setAdmin] = useState("");
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [error, setError] = useState<string | null>(null);
  return (
    <Dialog
      title="设置开发者密码"
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        {
          label: "设置",
          primary: true,
          onClick: async () => {
            setError(null);
            try {
              await api("/api/developer/password", {
                body: { adminPassword: admin, password, confirm },
              });
              onDone();
            } catch (err) {
              setError(err instanceof Error ? err.message : String(err));
              throw err;
            }
          },
        },
      ]}
    >
      <div className="hint info">还没有开发者密码。它是打开终端、配置 agent 访问的第二把钥匙。</div>
      <input className="input" type="password" placeholder="面板密码（确认身份）" value={admin} onChange={(e) => setAdmin(e.target.value)} style={{ marginBottom: 8 }} />
      <input className="input" type="password" placeholder="开发者密码" value={password} onChange={(e) => setPassword(e.target.value)} style={{ marginBottom: 8 }} />
      <input className="input" type="password" placeholder="确认开发者密码" value={confirm} onChange={(e) => setConfirm(e.target.value)} />
      {error && <div className="form-error">{error}</div>}
    </Dialog>
  );
}

export function ElevateDialog({ onDone, onClose }: { onDone: () => void; onClose: () => void }) {
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  return (
    <Dialog
      title="开发者提权"
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        {
          label: "验证",
          primary: true,
          onClick: async () => {
            setError(null);
            try {
              await api("/api/developer/elevate", { body: { password } });
              onDone();
            } catch (err) {
              setError(err instanceof Error ? err.message : String(err));
              throw err;
            }
          },
        },
      ]}
    >
      <div className="hint info">打开终端需要开发者提权（30 分钟滑动续期）。</div>
      <input
        className="input"
        type="password"
        placeholder="开发者密码"
        value={password}
        onChange={(e) => setPassword(e.target.value)}
        autoFocus
      />
      {error && <div className="form-error">{error}</div>}
    </Dialog>
  );
}

function TerminalWindow({
  ref_,
  ticket,
  onClose,
  onKill,
}: {
  ref_: InstanceRef;
  ticket: TerminalTicket;
  onClose: () => void;
  onKill: () => void;
}) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [status, setStatus] = useState<"connecting" | "live" | "exited">("connecting");
  const [exitInfo, setExitInfo] = useState<{ code: number; failedWithoutOutput?: boolean } | null>(null);
  const socketRef = useRef<WebSocket | null>(null);
  const store = useStore();

  useEffect(() => {
    const term = new Terminal({
      fontFamily: '"JetBrains Mono", "Sarasa Mono SC", "Noto Sans Mono CJK SC", Consolas, monospace',
      fontSize: 13,
      cursorBlink: true,
      convertEol: false,
    });
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(containerRef.current!);
    fit.fit();

    const ws = new WebSocket(wsUrl(ticket.ws!));
    ws.binaryType = "arraybuffer";
    socketRef.current = ws;
    ws.onopen = () => {
      setStatus("live");
      const resize = () => {
        fit.fit();
        ws.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
      };
      resize();
      window.addEventListener("resize", resize);
      ws.onclose = (event) => {
        window.removeEventListener("resize", resize);
        setStatus((prev) => (prev === "exited" ? prev : "exited"));
        if (event.code === 1008) term.writeln("\r\n[ticket 无效或已过期]");
        else if (event.code === 1011) term.writeln("\r\n[该实例没有运行中的终端]");
      };
    };
    ws.onmessage = (message) => {
      if (typeof message.data === "string") {
        try {
          const frame = JSON.parse(message.data) as { type: string; code?: number; failedWithoutOutput?: boolean };
          if (frame.type === "exit") {
            setStatus("exited");
            setExitInfo({ code: frame.code ?? -1, failedWithoutOutput: frame.failedWithoutOutput });
            term.writeln(`\r\n[会话已结束 (${frame.code ?? -1})]`);
            if (frame.failedWithoutOutput) {
              term.writeln("[插件可能未安装完成或参数被拒，请到「插件」页重新安装终端插件]");
            }
          }
        } catch {
          // not JSON: ignore
        }
      } else {
        term.write(new Uint8Array(message.data as ArrayBuffer));
      }
    };
    term.onData((data) => {
      if (ws.readyState === WebSocket.OPEN) {
        const bytes = new TextEncoder().encode(data);
        ws.send(bytes);
      }
    });
    return () => {
      ws.close();
      term.dispose();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ticket.ws]);

  return (
    <div className="terminal-overlay" onMouseDown={(event) => event.target === event.currentTarget && onClose()}>
      <div className="terminal-window">
        <div className="terminal-head">
          <Icon name="SCREENSHOT_MONITOR" size={18} />
          <div className="t">
            {ref_.name} 终端 {status === "connecting" ? "· 连接中…" : status === "exited" ? "· 已结束" : ""}
          </div>
          {store.devStatus?.expiresAt && (
            <span className="comp-sub">提权至 {new Date(store.devStatus.expiresAt).toLocaleTimeString()}</span>
          )}
          <button className="icon-btn" title="关闭（仅断开，agent 继续运行）" onClick={onClose}>
            <Icon name="CLOSE" size={18} />
          </button>
        </div>
        <div className="terminal-body" ref={containerRef} />
        <div className="terminal-foot">
          <span>{ref_.family === "dsh" ? "dsh" : ref_.brand} · {ref_.id}</span>
          {exitInfo && <span>退出码 {exitInfo.code}</span>}
          <span style={{ flex: 1 }} />
          <span>关窗只算 detach</span>
          <button className="btn-border" style={{ padding: "4px 10px" }} onClick={onKill}>
            停止终端
          </button>
        </div>
      </div>
    </div>
  );
}

/** A small 终端 button that kicks off the whole gate flow. */
export function TerminalButton({ ref_, compact, disabled }: { ref_: InstanceRef; compact?: boolean; disabled?: boolean }) {
  const flow = useTerminalFlow();
  return (
    <>
      <button
        className={compact ? "icon-btn primary" : "btn-tool"}
        title="终端"
        disabled={disabled}
        onClick={() => void flow.begin(ref_)}
      >
        <Icon name="SCREENSHOT_MONITOR" size={compact ? 20 : 18} />
        {!compact && "终端"}
      </button>
      {flow.dialogs}
      {flow.overlay}
    </>
  );
}
