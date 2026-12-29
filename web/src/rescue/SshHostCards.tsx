/*
 * Rescue SSH 主机常驻卡片：连接成功高亮、实时当前命令、随时一键硬断开（停止）、
 * 新建连接表单（口令/文件夹视图选私钥）、历史记录表（不存口令）与私钥托管开关。
 */
import { useCallback, useEffect, useRef, useState } from "react";
import { rescueApi } from "./rescueApi";

export interface SshCardInfo {
  id: string;
  host: string;
  port: number;
  username: string;
  target: string;
  authType: "password" | "publickey";
  backend: string;
  keyPath?: string;
  label?: string;
  state: string;
  connected: boolean;
  busy: boolean;
  currentCommand: string;
  cwd: string;
  statusNote?: string;
  addedAt: number;
}

export interface SshHistoryItem {
  id: string;
  host: string;
  port: number;
  username: string;
  authType: "password" | "publickey";
  keyPath?: string;
  keyManaged?: boolean;
  lastConnectedAt: number;
}

interface BrowseEntry {
  name: string;
  path: string;
  isDirectory: boolean;
  size: number;
  looksLikeKey: boolean;
}

export interface SshSnapshot {
  cards: SshCardInfo[];
  history: SshHistoryItem[];
}

export function SshHostCards({
  cards,
  history,
  onChanged,
  showFormInitially = false,
}: {
  cards: SshCardInfo[];
  history: SshHistoryItem[];
  onChanged: () => Promise<SshSnapshot | void>;
  showFormInitially?: boolean;
  onCardsUpdated?: (cards: SshCardInfo[]) => void;
}) {
  const [showForm, setShowForm] = useState(showFormInitially);
  const [host, setHost] = useState("");
  const [port, setPort] = useState("22");
  const [username, setUsername] = useState("root");
  const [authType, setAuthType] = useState<"password" | "publickey">("password");
  const [password, setPassword] = useState("");
  const [keyPath, setKeyPath] = useState("");
  const [passphrase, setPassphrase] = useState("");
  const [keyManaged, setKeyManaged] = useState(false);
  const [label, setLabel] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [glowIds, setGlowIds] = useState<Set<string>>(new Set());
  const prevIdsRef = useRef<Set<string>>(new Set());

  // Highlight newly added / newly connected cards (Agent connect or manual connect).
  useEffect(() => {
    const fresh = new Set<string>();
    for (const c of cards) {
      if (!prevIdsRef.current.has(c.id) && c.connected) fresh.add(c.id);
    }
    prevIdsRef.current = new Set(cards.map((c) => c.id));
    if (fresh.size > 0) {
      setGlowIds((old) => new Set([...old, ...fresh]));
      const t = window.setTimeout(() => {
        setGlowIds((old) => {
          const next = new Set(old);
          fresh.forEach((id) => next.delete(id));
          return next;
        });
      }, 2400);
      return () => window.clearTimeout(t);
    }
  }, [cards]);

  const submit = async () => {
    if (!host.trim() || !username.trim() || busy) return;
    setBusy(true);
    setError(null);
    try {
      await rescueApi.sshConnect({
        host: host.trim(),
        port: Number(port) || 22,
        username: username.trim(),
        authType,
        password: authType === "password" ? password : undefined,
        keyPath: authType === "publickey" ? keyPath.trim() : undefined,
        passphrase: authType === "publickey" ? passphrase : undefined,
        keyManaged: authType === "publickey" ? keyManaged : false,
        label: label.trim() || undefined,
      });
      // Clear secrets immediately from component state after submission.
      setPassword("");
      setPassphrase("");
      await onChanged();
      setShowForm(false);
    } catch (e) {
      setPassword("");
      setPassphrase("");
      setError(e instanceof Error ? e.message : "连接失败");
      await onChanged();
    } finally {
      setBusy(false);
    }
  };

  const stopCard = async (id: string) => {
    try {
      await rescueApi.sshStopCard(id);
      await onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : "断开失败");
    }
  };

  return (
    <div className="ssh-cards-panel">
      <div className="ssh-cards-toolbar">
        <span className="ssh-cards-count">
          {cards.filter((c) => c.connected).length} 个在线 · 共 {cards.length} 张卡片
        </span>
        <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => setShowForm((v) => !v)}>
          {showForm ? "收起新建表单" : "+ 连接 SSH 主机"}
        </button>
      </div>

      {error && <div className="ssh-error-banner">{error}</div>}

      {showForm && (
        <form
          className="ssh-connect-form"
          autoComplete="off"
          onSubmit={(e) => { e.preventDefault(); void submit(); }}
        >
          {/* Absorb browser username/password heuristics into hidden decoys, never the remark field */}
          <input type="text" name="username" autoComplete="username" style={{ position: "absolute", width: 1, height: 1, opacity: 0, pointerEvents: "none" }} tabIndex={-1} aria-hidden="true" />
          <input type="password" name="password" autoComplete="current-password" style={{ position: "absolute", width: 1, height: 1, opacity: 0, pointerEvents: "none" }} tabIndex={-1} aria-hidden="true" />

          <div className="ssh-form-row">
            <label>IP 地址 / 域名
              <input className="input" value={host} onChange={(e) => setHost(e.target.value)}
                name="ssh-host-field" placeholder="例如 192.0.2.10" inputMode="url"
                autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" spellCheck={false} />
            </label>
            <label className="ssh-port-label">端口
              <input className="input" value={port} onChange={(e) => setPort(e.target.value)}
                name="ssh-port-field" placeholder="22" inputMode="numeric"
                autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
            </label>
          </div>
          <div className="ssh-form-row ssh-form-row-equal">
            <label>用户名
              <input className="input" value={username} onChange={(e) => setUsername(e.target.value)}
                name="ssh-login-name" placeholder="root"
                autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
            </label>
            <label>备注（可选）
              <input className="input" value={label} onChange={(e) => setLabel(e.target.value)}
                name="ssh-remark-note" placeholder="如：测试机"
                autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
            </label>
          </div>
          <div className="ssh-auth-tabs">
            <button type="button" className={authType === "password" ? "active" : ""} onClick={() => setAuthType("password")}>口令登录</button>
            <button type="button" className={authType === "publickey" ? "active" : ""} onClick={() => setAuthType("publickey")}>私钥登录</button>
          </div>
          {authType === "password" ? (
            <label className="ssh-full-label">登录口令（每次连接输入，不记录）
              <input type="password" className="input" value={password} onChange={(e) => setPassword(e.target.value)}
                name="ssh-session-secret" placeholder="输入登录口令"
                autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                onKeyDown={(e) => e.key === "Enter" && void submit()} />
            </label>
          ) : (
            <>
              <label className="ssh-full-label">私钥文件（可从文件夹视图选择或粘贴绝对路径）
                <div className="ssh-keypath-row">
                  <input className="input" value={keyPath} onChange={(e) => setKeyPath(e.target.value)}
                    name="ssh-key-file-path" placeholder="/path/to/id_ed25519"
                    autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
                  <FolderPickerButton currentPath={keyPath} onPick={(p) => setKeyPath(p)} />
                </div>
              </label>
              <label className="ssh-full-label">私钥口令（如私钥已加密则每次输入）
                <input type="password" className="input" value={passphrase} onChange={(e) => setPassphrase(e.target.value)}
                  name="ssh-key-passphrase" placeholder="未加密可留空，口令不会被记录"
                  autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
              </label>
              <label className="ssh-check-row" title="建议关闭：开启后私钥副本会长期保存在面板托管目录；关闭仅记录原文件路径">
                <input type="checkbox" checked={keyManaged} onChange={(e) => setKeyManaged(e.target.checked)} />
                <span>永久保存私钥到面板托管目录（建议关闭，仅保存绝对路径）</span>
              </label>
            </>
          )}
          <div className="ssh-submit-row">
            <button type="submit" className="btn btn-primary"
              disabled={busy || !host.trim() || !username.trim() || (authType === "password" && !password)}>
              {busy ? "连接中…" : "建立 SSH 连接"}
            </button>
          </div>
        </form>
      )}

      {cards.length === 0 && !showForm && (
        <div className="ssh-empty-hint">
          还没有 SSH 主机卡片。点击「+ 连接 SSH 主机」提前连接服务器后，Agent 就能通过 SshSession 工具在这张卡片上持续执行命令。
        </div>
      )}

      <div className="ssh-card-list">
        {cards.map((c) => (
          <SshSingleCard key={c.id} card={c} glowing={glowIds.has(c.id)}
            onStop={() => void stopCard(c.id)} />
        ))}
      </div>

      {history.length > 0 && (
        <div className="ssh-history-section">
          <div className="ssh-section-title">已登录历史记录（不记录口令）</div>
          <div className="ssh-history-list">
            {history.slice().reverse().slice(0, 12).map((h) => (
              <button
                key={h.id}
                type="button"
                className="ssh-history-item"
                title={`${h.authType === "publickey" ? h.keyPath : "口令登录"}（点击填入表单，需重新输入口令）`}
                onClick={() => {
                  setHost(h.host);
                  setPort(String(h.port || 22));
                  setUsername(h.username);
                  setAuthType(h.authType);
                  setKeyPath(h.keyPath ?? "");
                  setKeyManaged(!!h.keyManaged);
                  setPassword("");
                  setPassphrase("");
                  setShowForm(true);
                  setError(null);
                }}
              >
                <span className="ssh-history-target">{h.username}@{h.host}:{h.port}</span>
                <span className="ssh-history-auth">{h.authType === "publickey" ? "私钥" : "口令"}</span>
              </button>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}

function SshSingleCard({ card, glowing, onStop }: { card: SshCardInfo; glowing: boolean; onStop: () => void }) {
  const isLive = card.connected && card.state === "ready";
  const [showSftp, setShowSftp] = useState(false);
  return (
    <div className={`ssh-host-card${glowing ? " ssh-card-glow" : ""}${isLive ? " online" : " offline"}`}>
      <div className="ssh-card-head">
        <span className={`ssh-status-dot ${isLive ? "dot-green" : "dot-gray"}`} aria-hidden="true" />
        <span className="ssh-card-target" title={card.keyPath || card.target}>{card.target}</span>
        <span className="ssh-auth-badge">{card.authType === "publickey" ? "私钥" : "口令"}</span>
      </div>
      <div className="ssh-card-body">
        <div className="ssh-card-cwd mono" title="远端当前工作目录">cwd: {card.cwd}</div>
        <div className="ssh-card-cmd">
          {isLive ? (
            card.currentCommand ? (
              <><span className="ssh-running-tag">正在执行</span><code className="mono">{card.currentCommand}</code></>
            ) : <span className="ssh-idle-text">空闲 · 等待指令</span>
          ) : (
            <span className="ssh-offline-text">{card.statusNote || "连接已断开（需人工重新连接）"}</span>
          )}
        </div>
      </div>
      <div className="ssh-card-actions">
        <span className="ssh-card-id mono">{card.id}</span>
        {isLive && (
          <>
            <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => setShowSftp((v) => !v)}>
              {showSftp ? "收起文件" : "SFTP 文件"}
            </button>
            <button type="button" className="ssh-stop-btn" title="立即断开 SSH 连接并终止远端前台命令（无需确认，Agent 不会自动重连）"
              onClick={onStop}>
              ■ 停止断开
            </button>
          </>
        )}
      </div>
      {showSftp && isLive && <SshSftpPanel cardId={card.id} initialDir={card.cwd && card.cwd !== "~" ? card.cwd : "."} />}
    </div>
  );
}

function SshSftpPanel({ cardId, initialDir }: { cardId: string; initialDir: string }) {
  const [remoteDir, setRemoteDir] = useState(initialDir);
  const [entries, setEntries] = useState<{ name: string; isDirectory: boolean; size: number }[]>([]);
  const [loading, setLoading] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const fileRef = useRef<HTMLInputElement>(null);

  const load = useCallback(async (p: string) => {
    setLoading(true); setErr(null);
    try {
      const r = await rescueApi.sshSftpList(cardId, p);
      setRemoteDir(r.remotePath === "." ? initialDir : r.remotePath);
      setEntries(r.entries.sort((a, b) => (a.isDirectory === b.isDirectory ? a.name.localeCompare(b.name) : a.isDirectory ? -1 : 1)));
    } catch (e) {
      setErr(e instanceof Error ? e.message : "SFTP 读取失败");
    } finally { setLoading(false); }
  }, [cardId, initialDir]);

  useEffect(() => { void load(initialDir); }, [load, initialDir]);

  const upload = async () => {
    const f = fileRef.current?.files?.[0];
    if (!f) { setErr("请先选择要上传的文件"); return; }
    setErr(null); setMsg(null); setLoading(true);
    try {
      const r = await rescueApi.sshSftpUpload(cardId, f, remoteDir);
      setMsg(`已上传 ${f.name} -> ${r.remotePath}（${r.size} 字节）`);
      if (fileRef.current) fileRef.current.value = "";
      await load(remoteDir);
    } catch (e) { setErr(e instanceof Error ? e.message : "上传失败"); }
    finally { setLoading(false); }
  };

  return (
    <div className="ssh-sftp-panel" style={{ padding: "8px 12px", borderTop: "1px solid var(--border, #333)", fontSize: 12 }}>
      <div className="ssh-browse-bar" style={{ display: "flex", gap: 6, marginBottom: 6 }}>
        <input className="input mono" style={{ flex: 1, minWidth: 0 }} value={remoteDir}
          onChange={(e) => setRemoteDir(e.target.value)} onKeyDown={(e) => e.key === "Enter" && void load(remoteDir)} />
        <button type="button" className="btn btn-outline ssh-small-btn" disabled={loading} onClick={() => void load(remoteDir)}>刷新目录</button>
      </div>
      <div style={{ display: "flex", gap: 6, alignItems: "center", flexWrap: "wrap", marginBottom: 6 }}>
        <input type="file" ref={fileRef} style={{ fontSize: 11, maxWidth: "100%" }} />
        <button type="button" className="btn btn-primary ssh-small-btn" disabled={loading} onClick={() => void upload()}>上传到当前远端目录</button>
      </div>
      {msg && <div style={{ color: "#2e7d32", marginBottom: 4 }}>{msg}</div>}
      {err && <div className="ssh-error-banner" style={{ marginBottom: 4 }}>{err}</div>}
      <div style={{ maxHeight: 200, overflowY: "auto", border: "1px solid var(--border, #333)", borderRadius: 4 }}>
        {entries.map((it) => (
          <div key={it.name} style={{ display: "flex", justifyContent: "space-between", padding: "4px 6px", borderBottom: "1px solid var(--border, #222)" }}>
            {it.isDirectory ? (
              <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => {
                const next = (remoteDir.endsWith("/") || remoteDir.endsWith("\\") ? remoteDir : remoteDir + "/") + it.name;
                void load(next);
              }}>📁 {it.name}</button>
            ) : (
              <>
                <span className="mono" style={{ wordBreak: "break-all" }}>{it.name} <small>({it.size} B)</small></span>
                <a className="btn btn-outline ssh-small-btn" href={rescueApi.sshSftpDownloadUrl(cardId, (remoteDir.endsWith("/") || remoteDir.endsWith("\\") ? remoteDir : remoteDir + "/") + it.name)} download>下载</a>
              </>
            )}
          </div>
        ))}
        {!entries.length && !loading && <div style={{ padding: 8, opacity: 0.7 }}>该目录为空</div>}
      </div>
    </div>
  );
}

function FolderPickerButton({ currentPath, onPick }: { currentPath: string; onPick: (p: string) => void }) {
  const [open, setOpen] = useState(false);
  const [dirPath, setDirPath] = useState("");
  const [parent, setParent] = useState("");
  const [entries, setEntries] = useState<BrowseEntry[]>([]);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const load = useCallback(async (p: string) => {
    setLoading(true);
    setErr(null);
    try {
      const res = await rescueApi.sshBrowse(p);
      setDirPath(res.path);
      setParent(res.parent);
      setEntries(res.entries);
    } catch (e) {
      setErr(e instanceof Error ? e.message : "读取目录失败");
    } finally {
      setLoading(false);
    }
  }, []);

  return (
    <>
      <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => {
        setOpen(true);
        const initial = currentPath ? (currentPath.split("/").slice(0, -1).join("/") || "/") : "";
        void load(initial);
      }}>
        浏览文件夹
      </button>
      {open && (
        <div className="ssh-modal-backdrop" onClick={() => setOpen(false)}>
          <div className="ssh-modal" onClick={(e) => e.stopPropagation()}>
            <div className="ssh-modal-title">选择私钥文件（只显示文件名，不读取文件内容）</div>
            <div className="ssh-browse-bar">
              <button type="button" className="btn btn-outline ssh-small-btn" disabled={!parent} onClick={() => void load(parent)}>上一级</button>
              <input className="input mono" value={dirPath} onChange={(e) => setDirPath(e.target.value)} autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                onKeyDown={(e) => e.key === "Enter" && void load(dirPath)} />
              <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => void load(dirPath)}>跳转</button>
            </div>
            {err && <div className="ssh-error-banner">{err}</div>}
            <div className="ssh-file-list">
              {loading ? <div className="ssh-empty-hint">加载中…</div> : entries.map((it) => (
                <button
                  key={it.path}
                  type="button"
                  className={`ssh-file-row${it.looksLikeKey ? " looks-key" : ""}`}
                  onClick={() => {
                    if (it.isDirectory) void load(it.path);
                    else { onPick(it.path); setOpen(false); }
                  }}
                >
                  <span>{it.isDirectory ? "📁" : "🔑"}</span>
                  <span className="mono">{it.name}</span>
                  {!it.isDirectory && <span className="ssh-file-size">{Math.max(1, Math.round(it.size / 1024))} KB</span>}
                </button>
              ))}
            </div>
            <div style={{ display: "flex", justifyContent: "flex-end", marginTop: 10 }}>
              <button type="button" className="btn btn-outline" onClick={() => setOpen(false)}>关闭</button>
            </div>
          </div>
        </div>
      )}
    </>
  );
}
