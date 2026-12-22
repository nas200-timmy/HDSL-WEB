import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { App } from "../App";
import { ensureRpc } from "../lib/api-client";
import "../globals.css";

export function mountDesktop(root: HTMLElement): void {
  void ensureRpc().catch((err) => {
    console.error("[pi-desktop] failed to connect to agent host:", err);
  });
  createRoot(root).render(
    <StrictMode>
      <App />
    </StrictMode>,
  );
}
