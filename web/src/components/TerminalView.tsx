// The in-place terminal: xterm.js bound to `/ws/terminal/<ticket>`.
//
// Wire protocol (TerminalWebSocket, protocol 1): client→server binary frames
// are input, the text frame {"type":"resize","cols","rows"} resizes the PTY;
// server→client binary frames are output, text frames are {"type":"ready",…}
// and {"type":"exit","code":N}. Closing the tab is a detach — the agent keeps
// running and re-opening issues a fresh ticket that replays the last output.

import React, { useCallback, useEffect, useRef, useState } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { wsUrl } from "../lib/base";
import type { TerminalOpenResult } from "../api/types";

type ConnState = "idle" | "connecting" | "open" | "exited" | "error";

export function TerminalView({ openTicket, onDetach }: {
  /// Issues (or re-issues) the one-shot ticket; called for connect/reconnect.
  openTicket: () => Promise<TerminalOpenResult>;
  onDetach?: () => void;
}) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const termRef = useRef<Terminal | null>(null);
  const fitRef = useRef<FitAddon | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const [state, setState] = useState<ConnState>("idle");
  const [statusLine, setStatusLine] = useState<string>("");
  const stateRef = useRef(state);
  stateRef.current = state;

  const disconnect = useCallback(() => {
    const ws = wsRef.current;
    wsRef.current = null;
    if (ws && ws.readyState <= WebSocket.OPEN) ws.close();
  }, []);

  const connect = useCallback(async () => {
    disconnect();
    setState("connecting");
    setStatusLine("");
    let result: TerminalOpenResult;
    try {
      result = await openTicket();
    } catch (error) {
      setState("error");
      setStatusLine(error instanceof Error ? error.message : String(error));
      return;
    }
    const ws = new WebSocket(wsUrl(result.ws));
    ws.binaryType = "arraybuffer";
    wsRef.current = ws;

    ws.onopen = () => {
      setState("open");
      const fit = fitRef.current;
      if (fit) {
        try {
          fit.fit();
          const term = termRef.current;
          if (term) {
            ws.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
          }
        } catch {
          /* fitting before first paint; the server default applies */
        }
      }
      termRef.current?.focus();
    };
    ws.onmessage = (event) => {
      const term = termRef.current;
      if (!term) return;
      if (typeof event.data === "string") {
        try {
          const message = JSON.parse(event.data) as Record<string, unknown>;
          if (message.type === "ready") {
            setStatusLine("");
          } else if (message.type === "exit") {
            const code = message.code;
            term.write(`\r\n\x1b[90m[进程已退出，代码 ${code ?? "?"}]\x1b[0m\r\n`);
            if (message.failedWithoutOutput) {
              term.write("\x1b[31m[启动失败且没有输出——查看实例日志了解原因]\x1b[0m\r\n");
            }
            setState("exited");
          }
        } catch {
          /* a non-JSON text frame is not part of protocol 1 */
        }
        return;
      }
      if (event.data instanceof ArrayBuffer) {
        term.write(new Uint8Array(event.data));
      }
    };
    ws.onclose = (event) => {
      if (wsRef.current === ws) wsRef.current = null;
      setState((current) => (current === "exited" ? current : "error"));
      setStatusLine((current) =>
        current || (event.code === 1008 ? "票据无效或已过期，重新连接即可" : "连接已断开"));
    };
    ws.onerror = () => {
      setStatusLine("WebSocket 连接失败");
    };
  }, [disconnect, openTicket]);

  // Create the xterm instance once; wire data → socket.
  useEffect(() => {
    if (!hostRef.current) return;
    const term = new Terminal({
      convertEol: false,
      cursorBlink: true,
      fontSize: 13.5,
      fontFamily: '"JetBrains Mono", "Cascadia Code", Menlo, Consolas, "Noto Sans Mono CJK SC", monospace',
      theme: {
        background: "#101418",
        foreground: "#d7dde3",
        cursor: "#7fd1c1",
        selectionBackground: "#2f4858",
      },
      scrollback: 5000,
    });
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(hostRef.current);
    fit.fit();
    term.onData((data) => {
      const ws = wsRef.current;
      if (ws && ws.readyState === WebSocket.OPEN) {
        const bytes = new TextEncoder().encode(data);
        ws.send(bytes);
      }
    });
    term.onResize(({ cols, rows }) => {
      const ws = wsRef.current;
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: "resize", cols, rows }));
      }
    });
    const observer = new ResizeObserver(() => {
      try {
        fit.fit();
      } catch {
        /* hidden or detached */
      }
    });
    observer.observe(hostRef.current);
    termRef.current = term;
    fitRef.current = fit;
    void connect();
    return () => {
      observer.disconnect();
      disconnect();
      term.dispose();
      termRef.current = null;
      fitRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const busy = state === "connecting";
  const linkDead = state === "error" || state === "exited";

  return (
    <div className="terminal-wrap">
      <div className="terminal-bar">
        <span className={`terminal-dot terminal-dot-${state}`} aria-hidden="true" />
        <span className="terminal-state">
          {state === "open" ? "已连接" :
           state === "connecting" ? "连接中…" :
           state === "exited" ? "进程已退出" :
           state === "error" ? "未连接" : "待机"}
        </span>
        {statusLine && <span className="terminal-status">{statusLine}</span>}
        <span className="spacer" />
        {linkDead && (
          <button className="btn btn-sm" onClick={() => void connect()} disabled={busy}>
            重新连接
          </button>
        )}
        <button
          className="btn btn-sm"
          onClick={() => {
            disconnect();
            setState("idle");
            onDetach?.();
          }}
        >
          分离
        </button>
      </div>
      <div className="terminal-host" ref={hostRef} />
      <p className="hint terminal-hint">
        关窗或刷新只是分离（detach），agent 继续运行；重新连接会回放最近的输出。
      </p>
    </div>
  );
}
