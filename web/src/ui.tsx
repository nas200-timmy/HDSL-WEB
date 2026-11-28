// ---------------------------------------------------------------------------
// Shared HMCL-style building blocks: buttons, dialogs, snackbar, popup menu,
// spinner, tags, toggles, progress. Styling lives in styles.css.
// ---------------------------------------------------------------------------

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { Icon } from "./icons";

// ------------------------------------------------------------------ toast --

export interface Toast {
  id: number;
  text: string;
  error?: boolean;
}

const ToastContext = createContext<(text: string, error?: boolean) => void>(() => {});
export const useToast = () => useContext(ToastContext);

let nextToastId = 1;

export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<Toast[]>([]);
  const push = useCallback((text: string, error = false) => {
    const id = nextToastId++;
    setToasts((list) => [...list, { id, text, error }]);
    setTimeout(() => setToasts((list) => list.filter((toast) => toast.id !== id)), 4000);
  }, []);
  return (
    <ToastContext.Provider value={push}>
      {children}
      <div className="snackbar-stack">
        {toasts.map((toast) => (
          <div key={toast.id} className={`snackbar${toast.error ? " error" : ""}`}>
            {toast.text}
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
}

// ------------------------------------------------------------------ dialog --

export interface DialogAction {
  label: string;
  onClick?: () => void | Promise<void>;
  primary?: boolean;
  disabled?: boolean;
}

export function Dialog({
  title,
  children,
  actions,
  onClose,
  width,
}: {
  title: string;
  children: ReactNode;
  actions?: DialogAction[];
  onClose: () => void;
  width?: number;
}) {
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    const handler = (event: KeyboardEvent) => {
      if (event.key === "Escape") onClose();
    };
    window.addEventListener("keydown", handler);
    return () => window.removeEventListener("keydown", handler);
  }, [onClose]);
  return (
    <div className="dialog-overlay" onMouseDown={(event) => event.target === event.currentTarget && onClose()}>
      <div className="dialog" style={width ? { width } : undefined} role="dialog" aria-label={title}>
        <div className="dialog-title">{title}</div>
        <div className="dialog-body">{children}</div>
        {actions && actions.length > 0 && (
          <div className="dialog-actions">
            {actions.map((action) => (
              <button
                key={action.label}
                className={`btn-text${action.primary ? " primary" : ""}`}
                disabled={busy || action.disabled}
                onClick={async () => {
                  if (!action.onClick) {
                    onClose();
                    return;
                  }
                  setBusy(true);
                  try {
                    await action.onClick();
                  } finally {
                    setBusy(false);
                  }
                }}
              >
                {action.label}
              </button>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}

export function ConfirmDialog({
  title,
  message,
  confirmLabel = "确认",
  danger,
  onConfirm,
  onClose,
}: {
  title: string;
  message: ReactNode;
  confirmLabel?: string;
  danger?: boolean;
  onConfirm: () => void | Promise<void>;
  onClose: () => void;
}) {
  return (
    <Dialog
      title={title}
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        {
          label: confirmLabel,
          primary: true,
          onClick: async () => {
            await onConfirm();
            onClose();
          },
        },
      ]}
    >
      <div className={danger ? "form-error" : undefined}>{message}</div>
    </Dialog>
  );
}

// ----------------------------------------------------------------- inputs --

export function Spinner({ size = 20 }: { size?: number }) {
  return <span className="spinner" style={{ width: size, height: size }} />;
}

export function Tag({ children, warn }: { children: ReactNode; warn?: boolean }) {
  return <span className={`tag${warn ? " warn" : ""}`}>{children}</span>;
}

export function Hint({ kind, children }: { kind: "info" | "warning" | "error"; children: ReactNode }) {
  return <div className={`hint ${kind}`}>{children}</div>;
}

export function Toggle({ checked, onChange, disabled }: { checked: boolean; onChange: (value: boolean) => void; disabled?: boolean }) {
  return (
    <button
      type="button"
      className={`toggle${checked ? " on" : ""}`}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      role="switch"
      aria-checked={checked}
    >
      <span className="toggle-thumb" />
    </button>
  );
}

export function ProgressBar({ fraction }: { fraction?: number }) {
  return (
    <div className="progress-track">
      <div
        className="progress-bar"
        style={{ width: `${Math.round(Math.max(0, Math.min(1, fraction ?? 0)) * 100)}%` }}
      />
    </div>
  );
}

// -------------------------------------------------------------- popup menu --

export interface MenuItem {
  label: string;
  icon?: string;
  danger?: boolean;
  disabled?: boolean;
  onClick: () => void;
}

export function PopupMenu({ items, onClose, anchor }: { items: MenuItem[]; onClose: () => void; anchor: { x: number; y: number } }) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const handler = (event: MouseEvent) => {
      if (ref.current && !ref.current.contains(event.target as Node)) onClose();
    };
    window.addEventListener("mousedown", handler);
    return () => window.removeEventListener("mousedown", handler);
  }, [onClose]);
  const style = useMemo(() => {
    const menu = ref.current;
    if (!menu) return { left: anchor.x, top: anchor.y, visibility: "hidden" as const };
    const rect = menu.getBoundingClientRect();
    const left = Math.min(anchor.x, window.innerWidth - rect.width - 8);
    const top = Math.min(anchor.y, window.innerHeight - rect.height - 8);
    return { left, top, visibility: "visible" as const };
  }, [anchor]);
  return (
    <div ref={ref} className="popup-menu" style={style}>
      {items.map((item) => (
        <button
          key={item.label}
          className={`popup-item${item.danger ? " danger" : ""}`}
          disabled={item.disabled}
          onClick={() => {
            onClose();
            item.onClick();
          }}
        >
          {item.icon && <Icon name={item.icon} size={18} />}
          {item.label}
        </button>
      ))}
    </div>
  );
}

export function MoreButton({ items, title = "更多" }: { items: MenuItem[]; title?: string }) {
  const [anchor, setAnchor] = useState<{ x: number; y: number } | null>(null);
  return (
    <>
      <button
        className="icon-btn"
        title={title}
        onClick={(event) => {
          event.stopPropagation();
          const rect = (event.currentTarget as HTMLElement).getBoundingClientRect();
          setAnchor({ x: rect.left, y: rect.bottom + 4 });
        }}
      >
        <Icon name="MORE_VERT" size={20} />
      </button>
      {anchor && <PopupMenu items={items} anchor={anchor} onClose={() => setAnchor(null)} />}
    </>
  );
}
