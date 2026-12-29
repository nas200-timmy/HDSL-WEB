/*
 * Rescue SSH 连接管理页：顶部为新建/重连管理区，中部为当前在线连接管理，底部为曾连接的历史记录。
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
  lastCommandAt?: number;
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
  showFormInitially = true,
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
  const [username, setUsername] = useState("");
  const [authType, setAuthType] = useState<"password" | "publickey">("password");
  const [password, setPassword] = useState("");
  const [keyPath, setKeyPath] = useState("");
  const [passphrase, setPassphrase] = useState("");
  const [keyManaged, setKeyManaged] = useState(false);
  const [label, setLabel] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [glowIds, setGlowIds] = useState<Set<string>>(new Set());
  const prevIdsRef = useRef<Set<string>>(new Set());
  const passInputRef = useRef<HTMLInputElement>(null);

  const liveCards = cards.filter((c) => c.connected && c.state === "ready");
  const offlineCards = cards.filter((c) => !(c.connected && c.state === "ready"));

  useEffect(() => {
    const fresh = new Set<string>();
    for (const c of liveCards) {
      if (!prevIdsRef.current.has(c.id)) fresh.add(c.id);
    }
    prevIdsRef.current = new Set(liveCards.map((c) => c.id));
    if (fresh.size > 0) {
      setGlowIds((old) => new Set([...old, ...fresh]));
      const t = window.setTimeout(() => {
        setGlowIds((old) => {
          const next = new Set(old);
          fresh.forEach((id) => next.delete(id));
          return next;
        });
      }, 800);
      return () => window.clearTimeout(t);
    }
  }, [cards]);

  const submit = async () => {
    if (!host.trim() || !username.trim() || busy) return;
    if (authType === "password" && !password) { setError("请输入登录口令"); return; }
    setBusy(true);
    setError(null);
    setNotice(null);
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
      setPassword("");
      setPassphrase("");
      for (const off of offlineCards) {
        if (off.host === host.trim() && off.username === username.trim() && off.port === (Number(port) || 22)) {
          try { await rescueApi.sshDismissCard(off.id); } catch { /* ignore */ }
        }
      }
      await onChanged();
      setNotice(`已连接 ${username.trim()}@${host.trim()}:${Number(port) || 22}`);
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
    try { await rescueApi.sshStopCard(id); await onChanged(); }
    catch (e) { setError(e instanceof Error ? e.message : "断开失败"); }
  };

  const fillReconnect = (hostV: string, portV: number, userV: string, aType: "password" | "publickey", keyP?: string, keyM?: boolean) => {
    setHost(hostV);
    setPort(String(portV || 22));
    setUsername(userV);
    setAuthType(aType);
    setKeyPath(keyP ?? "");
    setKeyManaged(!!keyM);
    setPassword("");
    setPassphrase("");
    setShowForm(true);
    setError(null);
    setNotice(null);
    window.setTimeout(() => passInputRef.current?.focus(), 50);
  };

  const findOfflineFor = (h: SshHistoryItem) =>
    offlineCards.find((c) => c.host === h.host && c.username === h.username && c.port === (h.port || 22));

  // 孤儿离线卡片（历史里没对应记录的，比如模型代连后断开的卡）
  const orphanOffline = offlineCards.filter((c) => !history.some((h) =>
    h.host === c.host && h.username === c.username && h.port === (c.port || 22)));

  const removeHistory = async (id: string) => {
    try { await rescueApi.sshDeleteHistory(id); await onChanged(); }
    catch (e) { setError(e instanceof Error ? e.message : "删除记录失败"); }
  };

  const dismissOffline = async (id: string) => {
    try { await rescueApi.sshDismissCard(id); await onChanged(); }
    catch (e) { setError(e instanceof Error ? e.message : "移除失败"); }
  };

  const [expandedSftp, setExpandedSftp] = useState<string | null>(null);

  return (
    <div className="ssh-cards-panel ssh-mgmt-page">
      {error && <div className="ssh-error-banner">{error}</div>}
      {notice && <div className="ssh-notice-banner">{notice}</div>}

      <div className="rw-set-group">
        <div className="rw-set-group-title rw-set-group-bar">
          <span>新建连接</span>
          <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => setShowForm((v) => !v)}>
            {showForm ? "收起" : "展开新建"}
          </button>
        </div>
        {showForm && (
          <form className="ssh-connect-form" autoComplete="off" onSubmit={(e) => { e.preventDefault(); void submit(); }}>
            <div className="ssh-form-row">
              <label>主机地址（IP / 域名）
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
                  name="ssh-login-name" placeholder="ecs-usr / admin"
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
              <label className="ssh-full-label">登录口令（仅本次连接使用，不保存）
                <input ref={passInputRef} type="password" className="input" value={password} onChange={(e) => setPassword(e.target.value)}
                  name="ssh-session-secret" placeholder="输入登录口令"
                  autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                  onKeyDown={(e) => e.key === "Enter" && void submit()} />
              </label>
            ) : (
              <>
                <label className="ssh-full-label">私钥文件路径
                  <div className="ssh-keypath-row">
                    <input className="input" value={keyPath} onChange={(e) => setKeyPath(e.target.value)}
                      name="ssh-key-file-path" placeholder="/path/to/id_ed25519"
                      autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
                    <FolderPickerButton currentPath={keyPath} onPick={(p) => setKeyPath(p)} />
                  </div>
                </label>
                <label className="ssh-full-label">私钥口令（未加密可留空）
                  <input type="password" className="input" value={passphrase} onChange={(e) => setPassphrase(e.target.value)}
                    name="ssh-key-passphrase" placeholder="私钥口令，不会被记录"
                    autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
                </label>
                <label className="ssh-check-row">
                  <input type="checkbox" checked={keyManaged} onChange={(e) => setKeyManaged(e.target.checked)} />
                  <span>托管私钥副本到面板凭据目录（默认关闭，仅记录路径）</span>
                </label>
              </>
            )}
            <div className="ssh-submit-row">
              <button type="submit" className="btn btn-raised"
                disabled={busy || !host.trim() || !username.trim() || (authType === "password" && !password)}>
                {busy ? "连接中…" : "连接"}
              </button>
            </div>
          </form>
        )}
      </div>

      <div className="rw-set-group">
        <div className="rw-set-group-title rw-set-group-bar">
          <span>连接管理（{liveCards.length} 台在线 · {history.length} 条记录）</span>
          <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => void onChanged()}>刷新</button>
        </div>

        {liveCards.map((c) => (
          <div key={c.id} className={`ssh-conn-row-wrap${glowIds.has(c.id) ? " highlight" : ""}`}>
            <div className="ssh-conn-row">
              <div className="ssh-conn-main">
                <div className="ssh-conn-line1">
                  <span className="ssh-plain-dot on" aria-hidden="true" />
                  <strong className="mono">{c.target}</strong>
                  {c.label && <span className="ssh-muted-text">{c.label}</span>}
                </div>
                <div className="ssh-conn-line2 mono">
                  {c.currentCommand ? `正在执行：${c.currentCommand}` : `${c.cwd || "~"} · 空闲`} · {c.authType === "publickey" ? "私钥" : "口令"}
                </div>
              </div>
              <div className="ssh-conn-actions">
                <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => setExpandedSftp(expandedSftp === c.id ? null : c.id)}>
                  {expandedSftp === c.id ? "收起文件" : "SFTP 文件"}
                </button>
                <button type="button" className="btn btn-outline ssh-small-btn danger-btn" onClick={() => void stopCard(c.id)}>
                  断开
                </button>
              </div>
            </div>
            {expandedSftp === c.id && (
              <div className="ssh-conn-sftp"><SshSftpPanel cardId={c.id} initialDir={c.cwd && c.cwd !== "~" ? c.cwd : "."} /></div>
            )}
          </div>
        ))}

        {history.slice().reverse().map((h) => {
          const onlineHere = liveCards.find((c) => c.host === h.host && c.username === h.username && c.port === (h.port || 22));
          if (onlineHere) return null; // 在线的已在上方连接行展示，历史不重复占位
          const off = findOfflineFor(h);
          return (
            <div key={h.id} className="ssh-conn-row">
              <div className="ssh-conn-main">
                <div className="ssh-conn-line1">
                  <span className="ssh-plain-dot" aria-hidden="true" />
                  <span className="mono">{h.username}@{h.host}:{h.port}</span>
                  <span className="ssh-muted-text">{off ? "已断开" : "历史记录"} · {h.authType === "publickey" ? "私钥" : "口令"}</span>
                </div>
                {h.lastConnectedAt > 0 && (
                  <div className="ssh-conn-line2">最近连接：{new Date(h.lastConnectedAt).toLocaleString()}</div>
                )}
              </div>
              <div className="ssh-conn-actions">
                <button type="button" className="btn btn-outline ssh-small-btn"
                  onClick={() => fillReconnect(h.host, h.port, h.username, h.authType, h.keyPath, h.keyManaged)}>
                  连接
                </button>
                <button type="button" className="ssh-plain-link" onClick={() => void removeHistory(h.id)}>删除记录</button>
              </div>
            </div>
          );
        })}

        {orphanOffline.map((c) => (
          <div key={c.id} className="ssh-conn-row">
            <div className="ssh-conn-main">
              <div className="ssh-conn-line1">
                <span className="ssh-plain-dot" aria-hidden="true" />
                <span className="mono">{c.target}</span>
                <span className="ssh-muted-text">已断开</span>
              </div>
            </div>
            <div className="ssh-conn-actions">
              <button type="button" className="btn btn-outline ssh-small-btn"
                onClick={() => fillReconnect(c.host, c.port, c.username, c.authType, c.keyPath)}>连接</button>
              <button type="button" className="ssh-plain-link" onClick={() => void dismissOffline(c.id)}>移除</button>
            </div>
          </div>
        ))}

        {liveCards.length === 0 && history.length === 0 && (
          <div className="ssh-plain-empty">暂无连接记录，可在上方填写信息建立连接。</div>
        )}
      </div>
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
    <div className="ssh-sftp-panel-clean">
      <div className="ssh-browse-bar" style={{ marginBottom: 6 }}>
        <input className="input mono" value={remoteDir}
          onChange={(e) => setRemoteDir(e.target.value)} onKeyDown={(e) => e.key === "Enter" && void load(remoteDir)} />
        <button type="button" className="btn btn-outline ssh-small-btn" disabled={loading} onClick={() => void load(remoteDir)}>刷新</button>
      </div>
      <div style={{ display: "flex", gap: 6, alignItems: "center", flexWrap: "wrap", marginBottom: 6 }}>
        <input type="file" ref={fileRef} style={{ fontSize: 12, maxWidth: "100%" }} />
        <button type="button" className="btn btn-raised ssh-small-btn" disabled={loading} onClick={() => void upload()}>上传</button>
      </div>
      {msg && <div style={{ color: "var(--monet-primary)", marginBottom: 4, fontSize: 12 }}>{msg}</div>}
      {err && <div className="ssh-error-banner" style={{ marginBottom: 4 }}>{err}</div>}
      <div className="rw-plain-table">
        {entries.map((it) => (
          <div key={it.name} className="rw-plain-row">
            {it.isDirectory ? (
              <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => {
                const next = (remoteDir.endsWith("/") || remoteDir.endsWith("\\") ? remoteDir : remoteDir + "/") + it.name;
                void load(next);
              }}>{it.name}/</button>
            ) : (
              <>
                <span className="mono">{it.name} <small className="ssh-muted-text">({it.size} B)</small></span>
                <a className="btn btn-outline ssh-small-btn" href={rescueApi.sshSftpDownloadUrl(cardId, (remoteDir.endsWith("/") || remoteDir.endsWith("\\") ? remoteDir : remoteDir + "/") + it.name)} download>下载</a>
              </>
            )}
          </div>
        ))}
        {!entries.length && !loading && <div className="ssh-plain-empty">该目录为空</div>}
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
