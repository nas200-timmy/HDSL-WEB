import { useCallback, useEffect, useState } from "react";
import { call } from "@/lib/api-client";
import { useI18n } from "@/i18n";

interface DirectoryEntry {
  name: string;
  path: string;
}

interface BrowseResult {
  ok: true;
  path: string;
  root: string;
  parent: string | null;
  directories: DirectoryEntry[];
}

export function WebDirectoryPicker({
  open,
  title,
  onClose,
  onSelect,
}: {
  open: boolean;
  title?: string;
  onClose: () => void;
  onSelect: (path: string) => void;
}) {
  const { t } = useI18n();
  const [currentPath, setCurrentPath] = useState("");
  const [rootPath, setRootPath] = useState("");
  const [parentPath, setParentPath] = useState<string | null>(null);
  const [directories, setDirectories] = useState<DirectoryEntry[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [newName, setNewName] = useState("");
  const [creating, setCreating] = useState(false);

  const load = useCallback(async (target?: string) => {
    setLoading(true);
    setError(null);
    try {
      const result = (await call("system.browseDirectories", target ? { path: target } : {})) as BrowseResult;
      setCurrentPath(result.path);
      setRootPath(result.root);
      setParentPath(result.parent);
      setDirectories(result.directories);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!open) return;
    setNewName("");
    void load();
  }, [open, load]);

  useEffect(() => {
    if (!open) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onClose]);

  if (!open) return null;

  const createFolder = async () => {
    const name = newName.trim();
    if (!name || !currentPath || creating) return;
    setCreating(true);
    setError(null);
    try {
      const created = await call("system.createDirectory", { path: currentPath, name });
      setNewName("");
      await load(created.path);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setCreating(false);
    }
  };

  return (
    <div
      role="presentation"
      onClick={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
      style={{
        position: "fixed",
        inset: 0,
        zIndex: 1200,
        background: "rgba(0,0,0,0.35)",
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        padding: 16,
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label={title ?? t("browseFolder", "Browse folder")}
        style={{
          width: "min(540px, 100%)",
          maxHeight: "min(600px, calc(100dvh - 32px))",
          display: "flex",
          flexDirection: "column",
          background: "var(--bg-panel)",
          border: "1px solid var(--border)",
          borderRadius: 10,
          boxShadow: "0 12px 40px rgba(0,0,0,0.22)",
          overflow: "hidden",
        }}
      >
        <div style={{ padding: "12px 14px", borderBottom: "1px solid var(--border)" }}>
          <div style={{ fontSize: 14, fontWeight: 650, color: "var(--text)" }}>
            {title ?? t("browseInstanceFolder", "浏览实例目录")}
          </div>
          <div
            title={currentPath}
            style={{
              marginTop: 4,
              fontSize: 11,
              fontFamily: "var(--font-mono)",
              color: "var(--text-muted)",
              overflowWrap: "anywhere",
            }}
          >
            {currentPath || "…"}
          </div>
        </div>

        <div style={{ display: "flex", gap: 6, padding: "8px 12px", borderBottom: "1px solid var(--border)" }}>
          <button
            type="button"
            disabled={!parentPath || loading}
            onClick={() => parentPath && void load(parentPath)}
            style={toolbarButtonStyle(!parentPath || loading)}
          >
            ← {t("parentFolder", "上级目录")}
          </button>
          <button
            type="button"
            disabled={loading || !rootPath || currentPath === rootPath}
            onClick={() => void load(rootPath)}
            style={toolbarButtonStyle(loading || !rootPath || currentPath === rootPath)}
          >
            ⌂ {t("instanceHome", "实例 home")}
          </button>
          <span style={{ flex: 1 }} />
          {loading && <span style={{ fontSize: 11, color: "var(--text-dim)", alignSelf: "center" }}>加载中…</span>}
        </div>

        <div style={{ flex: 1, minHeight: 160, overflowY: "auto", padding: 6 }}>
          {directories.map((dir) => (
            <button
              key={dir.path}
              type="button"
              onClick={() => void load(dir.path)}
              title={dir.path}
              style={{
                display: "flex",
                alignItems: "center",
                gap: 8,
                width: "100%",
                padding: "8px 10px",
                background: "none",
                border: "none",
                borderRadius: 6,
                color: "var(--text)",
                fontSize: 12,
                textAlign: "left",
                cursor: "pointer",
              }}
              onMouseEnter={(e) => {
                e.currentTarget.style.background = "var(--bg-hover)";
              }}
              onMouseLeave={(e) => {
                e.currentTarget.style.background = "none";
              }}
            >
              <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true" style={{ flexShrink: 0, color: "var(--text-muted)" }}>
                <path d="M3 7a2 2 0 0 1 2-2h4l2 2.5h8a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2Z" />
              </svg>
              <span style={{ flex: 1, minWidth: 0, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                {dir.name}
              </span>
              <span style={{ fontSize: 11, color: "var(--text-dim)" }}>›</span>
            </button>
          ))}
          {!loading && directories.length === 0 && (
            <div style={{ padding: "20px 12px", textAlign: "center", fontSize: 12, color: "var(--text-dim)" }}>
              {t("noSubfolders", "没有子文件夹，可直接选择当前目录，或在下方新建文件夹。")}
            </div>
          )}
        </div>

        <div style={{ padding: "8px 12px", borderTop: "1px solid var(--border)", display: "flex", gap: 6 }}>
          <input
            value={newName}
            onChange={(event) => setNewName(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter") {
                event.preventDefault();
                void createFolder();
              }
            }}
            placeholder={t("newFolderPlaceholder", "新建文件夹名称…")}
            style={{
              flex: 1,
              minWidth: 0,
              height: 30,
              padding: "0 8px",
              fontSize: 12,
              background: "var(--bg)",
              color: "var(--text)",
              border: "1px solid var(--border)",
              borderRadius: 6,
              outline: "none",
            }}
          />
          <button
            type="button"
            disabled={!newName.trim() || creating || loading}
            onClick={() => void createFolder()}
            style={toolbarButtonStyle(!newName.trim() || creating || loading)}
          >
            {creating ? "创建中…" : t("createFolder", "新建")}
          </button>
        </div>

        {error && (
          <div role="alert" style={{ padding: "0 12px 8px", fontSize: 12, color: "var(--danger, #dc2626)", overflowWrap: "anywhere" }}>
            {error}
          </div>
        )}

        <div style={{ display: "flex", justifyContent: "flex-end", gap: 8, padding: "10px 12px", borderTop: "1px solid var(--border)" }}>
          <button type="button" onClick={onClose} style={toolbarButtonStyle(false)}>
            {t("cancel", "取消")}
          </button>
          <button
            type="button"
            disabled={!currentPath || loading}
            onClick={() => onSelect(currentPath)}
            style={{
              ...toolbarButtonStyle(!currentPath || loading),
              background: "var(--accent)",
              borderColor: "var(--accent)",
              color: "#fff",
              fontWeight: 600,
            }}
          >
            {t("selectThisFolder", "选择此目录")}
          </button>
        </div>
      </div>
    </div>
  );
}

function toolbarButtonStyle(disabled: boolean): React.CSSProperties {
  return {
    height: 30,
    padding: "0 10px",
    display: "inline-flex",
    alignItems: "center",
    gap: 4,
    fontSize: 12,
    background: "var(--bg)",
    color: "var(--text)",
    border: "1px solid var(--border)",
    borderRadius: 6,
    cursor: disabled ? "not-allowed" : "pointer",
    opacity: disabled ? 0.55 : 1,
  };
}
