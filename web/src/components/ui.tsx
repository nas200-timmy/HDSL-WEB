// Small shared primitives: modal, fields, badges, progress, empty/error
// states. Plain CSS classes from index.css — no component library.

import React, { useEffect, useState } from "react";

export function Modal({ title, onClose, children, wide }: {
  title: React.ReactNode;
  onClose: () => void;
  children: React.ReactNode;
  wide?: boolean;
}) {
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);
  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className={`modal${wide ? " modal-wide" : ""}`} onClick={(e) => e.stopPropagation()}>
        <div className="modal-head">
          <h2>{title}</h2>
          <button className="icon-btn" onClick={onClose} aria-label="关闭">✕</button>
        </div>
        <div className="modal-body">{children}</div>
      </div>
    </div>
  );
}

export function Field({ label, hint, children }: {
  label: string;
  hint?: React.ReactNode;
  children: React.ReactNode;
}) {
  return (
    <label className="field">
      <span className="field-label">{label}</span>
      {children}
      {hint && <span className="field-hint">{hint}</span>}
    </label>
  );
}

export function Spinner({ label }: { label?: string }) {
  return (
    <span className="spinner-line">
      <span className="spinner" aria-hidden="true" />
      {label && <span>{label}</span>}
    </span>
  );
}

export function ErrorNote({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const message = error instanceof Error ? error.message : String(error);
  return (
    <p className="error-note">
      {message}
      {onRetry && (
        <button className="btn btn-sm" onClick={onRetry}>重试</button>
      )}
    </p>
  );
}

export function Empty({ children }: { children: React.ReactNode }) {
  return <div className="empty">{children}</div>;
}

export function Progress({ fraction, label }: { fraction: number; label?: string }) {
  const percent = Math.max(0, Math.min(1, Number.isFinite(fraction) ? fraction : 0)) * 100;
  return (
    <div className="progress" role="progressbar" aria-valuenow={percent}>
      <div className="progress-bar" style={{ width: `${percent}%` }} />
      {label && <span className="progress-label">{label}</span>}
    </div>
  );
}

const STATE_CLASS: Record<string, string> = {
  RUNNING: "ok",
  READY: "ok",
  STARTING: "warn",
  INSTALLING: "warn",
  STOPPING: "warn",
  STOPPED: "idle",
  FAILED: "bad",
};

export function StateBadge({ state }: { state: string }) {
  const key = String(state || "").toUpperCase();
  return <span className={`badge badge-${STATE_CLASS[key] ?? "idle"}`}>{state || "未知"}</span>;
}

/// Copy-to-clipboard button for tokens, URLs, fingerprints.
export function CopyButton({ text, label = "复制" }: { text: string; label?: string }) {
  const [done, setDone] = useState(false);
  return (
    <button
      className="btn btn-sm"
      onClick={async () => {
        try {
          await navigator.clipboard.writeText(text);
          setDone(true);
          window.setTimeout(() => setDone(false), 1500);
        } catch {
          /* clipboard unavailable (plain HTTP in some browsers) */
        }
      }}
    >
      {done ? "已复制" : label}
    </button>
  );
}
