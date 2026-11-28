// Developer-mode state: whether the session is elevated, whether a developer
// password exists, and the global "elevation required" prompt that any 403
// `developer_elevation_required` triggers (see lib/http).

import React, { createContext, useCallback, useContext, useEffect, useState } from "react";
import { developerApi } from "../api";
import { onElevationRequired } from "../lib/http";
import { useSession } from "./session";
import type { DeveloperStatus } from "../api/types";

interface DeveloperState {
  status: DeveloperStatus | null;
  refresh: () => Promise<void>;
  /// Opens the elevation dialog; resolves true when elevated afterwards.
  requestElevation: () => Promise<boolean>;
  promptOpen: boolean;
  closePrompt: () => void;
}

const DeveloperContext = createContext<DeveloperState | null>(null);

export function DeveloperProvider({ children }: { children: React.ReactNode }) {
  const { username } = useSession();
  const [status, setStatus] = useState<DeveloperStatus | null>(null);
  const [promptOpen, setPromptOpen] = useState(false);
  const [promptResolvers, setPromptResolvers] = useState<((ok: boolean) => void)[]>([]);

  const refresh = useCallback(async () => {
    if (!username) {
      setStatus(null);
      return;
    }
    try {
      setStatus(await developerApi.status());
    } catch {
      setStatus(null);
    }
  }, [username]);

  useEffect(() => {
    void refresh();
    // The elevation has a 30-minute sliding TTL; a light poll keeps the
    // badge honest without hammering the endpoint.
    const timer = window.setInterval(() => void refresh(), 60000);
    return () => window.clearInterval(timer);
  }, [refresh]);

  useEffect(() => {
    return onElevationRequired(() => {
      setPromptOpen((open) => {
        if (!open) return true;
        return open;
      });
    });
  }, []);

  const closePrompt = useCallback(() => {
    setPromptOpen(false);
    setPromptResolvers((resolvers) => {
      resolvers.forEach((resolve) => resolve(false));
      return [];
    });
  }, []);

  const requestElevation = useCallback(async (): Promise<boolean> => {
    if (status?.elevated) return true;
    return new Promise<boolean>((resolve) => {
      setPromptResolvers((resolvers) => [...resolvers, resolve]);
      setPromptOpen(true);
    });
  }, [status]);

  /// Called by the prompt itself after a successful elevate.
  const finishPrompt = useCallback(async () => {
    await refresh();
    setPromptOpen(false);
    setPromptResolvers((resolvers) => {
      resolvers.forEach((resolve) => resolve(true));
      return [];
    });
  }, [refresh]);

  return (
    <DeveloperContext.Provider value={{ status, refresh, requestElevation, promptOpen, closePrompt }}>
      {children}
      {promptOpen && (
        <ElevationPrompt
          needSetup={status ? !status.devPasswordSet : false}
          onClose={closePrompt}
          onElevated={finishPrompt}
        />
      )}
    </DeveloperContext.Provider>
  );
}

function ElevationPrompt({ needSetup, onClose, onElevated }: {
  needSetup: boolean;
  onClose: () => void;
  onElevated: () => void;
}) {
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await developerApi.elevate(password);
      onElevated();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal modal-sm" onClick={(e) => e.stopPropagation()}>
        <h2>开发者验证</h2>
        {needSetup ? (
          <p className="hint">
            还没有设置开发者密码。请到「设置 → 开发者」先设置一个，再执行这个操作。
          </p>
        ) : (
          <form onSubmit={submit}>
            <p className="hint">这个操作需要开发者密码（第二因子）。</p>
            <input
              type="password"
              className="input"
              value={password}
              autoFocus
              placeholder="开发者密码"
              onChange={(e) => setPassword(e.target.value)}
            />
            {error && <p className="error-note">{error}</p>}
            <div className="modal-actions">
              <button type="button" className="btn" onClick={onClose}>取消</button>
              <button type="submit" className="btn btn-primary" disabled={busy || !password}>
                {busy ? "验证中…" : "验证"}
              </button>
            </div>
          </form>
        )}
        {needSetup && (
          <div className="modal-actions">
            <button className="btn" onClick={onClose}>知道了</button>
          </div>
        )}
      </div>
    </div>
  );
}

export function useDeveloper(): DeveloperState {
  const state = useContext(DeveloperContext);
  if (!state) throw new Error("useDeveloper outside DeveloperProvider");
  return state;
}
