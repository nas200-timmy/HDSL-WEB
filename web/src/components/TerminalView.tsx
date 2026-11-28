import { useEffect, useRef } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { wsUrl } from "../lib/base";

interface TerminalViewProps {
  /// Panel-internal WS path from the terminal ticket (`/ws/terminal/<ticket>`).
  wsPath: string;
  onExit?: (code: number) => void;
  onStatus?: (status: string) => void;
}

/// A thin xterm wrapper for the PTY bridge: binary frames are raw bytes, text
/// frames are JSON control messages. Detach/close never kills the agent.
export function TerminalView({ wsPath, onExit, onStatus }: TerminalViewProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const socketRef = useRef<WebSocket | null>(null);

  useEffect(() => {
    const host = hostRef.current;
    if (!host) return;
    const term = new Terminal({
      convertEol: false,
      cursorBlink: true,
      fontFamily: '"JetBrains Mono", "SFMono-Regular", Menlo, Consolas, monospace',
      fontSize: 13,
      lineHeight: 1.35,
      scrollback: 8000,
      theme: {
        background: "#0b0f18",
        foreground: "#d8def0",
        cursor: "#8b9cff",
        selectionBackground: "#3a4780",
        black: "#161b2b",
        red: "#ff7b86",
        green: "#7ee2a8",
        yellow: "#f3cf72",
        blue: "#8aa2ff",
        magenta: "#d99cff",
        cyan: "#79dce8",
        white: "#e8ecf8",
      },
    });
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(host);
    fit.fit();

    const socket = new WebSocket(wsUrl(wsPath));
    socket.binaryType = "arraybuffer";
    socketRef.current = socket;

    const resize = () => {
      try {
        fit.fit();
      } catch {
        /* host may be hidden */
      }
      if (socket.readyState === WebSocket.OPEN) {
        socket.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
      }
    };

    socket.onopen = () => {
      onStatus?.("connected");
      resize();
    };
    socket.onmessage = (event) => {
      if (typeof event.data === "string") {
        try {
          const message = JSON.parse(event.data) as { type?: string; code?: number; failedWithoutOutput?: boolean };
          if (message.type === "ready") onStatus?.("ready");
          if (message.type === "exit") {
            onStatus?.("exited");
            onExit?.(typeof message.code === "number" ? message.code : -1);
          }
        } catch {
          term.write(event.data);
        }
      } else if (event.data instanceof ArrayBuffer) {
        term.write(new Uint8Array(event.data));
      }
    };
    socket.onclose = () => onStatus?.("closed");
    socket.onerror = () => onStatus?.("error");

    const dataListener = term.onData((data) => {
      if (socket.readyState === WebSocket.OPEN) {
        socket.send(new TextEncoder().encode(data));
      }
    });
    const observer = new ResizeObserver(() => resize());
    observer.observe(host);
    window.setTimeout(resize, 60);

    return () => {
      observer.disconnect();
      dataListener.dispose();
      socket.close();
      socketRef.current = null;
      term.dispose();
    };
  }, [wsPath, onExit, onStatus]);

  return <div className="terminal-host" ref={hostRef} />;
}
