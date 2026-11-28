// Minimal toast stack: success / error / info, auto-dismiss.

import React, { createContext, useCallback, useContext, useState } from "react";

export interface Toast {
  id: number;
  kind: "success" | "error" | "info";
  message: string;
}

interface ToastApi {
  show: (kind: Toast["kind"], message: string) => void;
  success: (message: string) => void;
  error: (message: unknown) => void;
}

const ToastContext = createContext<ToastApi | null>(null);

let nextId = 1;

export function ToastProvider({ children }: { children: React.ReactNode }) {
  const [toasts, setToasts] = useState<Toast[]>([]);

  const dismiss = useCallback((id: number) => {
    setToasts((current) => current.filter((toast) => toast.id !== id));
  }, []);

  const show = useCallback((kind: Toast["kind"], message: string) => {
    const id = nextId++;
    setToasts((current) => [...current.slice(-4), { id, kind, message }]);
    window.setTimeout(() => dismiss(id), kind === "error" ? 8000 : 4000);
  }, [dismiss]);

  const api = useContext(ToastContext);
  const value: ToastApi = {
    show,
    success: (message: string) => show("success", message),
    error: (error: unknown) =>
      show("error", error instanceof Error && error.message ? error.message : String(error)),
  };
  void api;

  return (
    <ToastContext.Provider value={value}>
      {children}
      <div className="toast-stack" role="status" aria-live="polite">
        {toasts.map((toast) => (
          <button key={toast.id} className={`toast toast-${toast.kind}`} onClick={() => dismiss(toast.id)}>
            {toast.message}
          </button>
        ))}
      </div>
    </ToastContext.Provider>
  );
}

export function useToast(): ToastApi {
  const api = useContext(ToastContext);
  if (!api) throw new Error("useToast outside ToastProvider");
  return api;
}

/// Unwraps an unknown error into a displayable message.
export function errorMessage(error: unknown): string {
  if (error instanceof Error && error.message) return error.message;
  return String(error);
}
