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
  const [showOffline, setShowOffline] = useState(false);
  const [glowIds, setGlowIds] = useState<Set<string>>(new Set());
  const prevIdsRef = useRef<Set<string>>(new Set());
  const passInputRef = useRef<HTMLInputElement>(null);

  const liveCards = cards.filter((c) => c.connected && c.state === "ready");
  const offlineCards = cards.filter((c) => !(c.connected && c.state === "ready"));

  // Highlight newly connected cards (Agent connect or manual connect).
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
      }, 2400);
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
      await onChanged();
      setNotice(`已连接 ${username.trim()}@${host.trim()}:${Number(port) || 22}，可在下方管理或让 Agent 使用`);
      setShowForm(true); // keep form available as part of the management page
      // 若与某个断开的旧卡重复，把已断开的旧卡清掉，列表保持干净
      for (const off of offlineCards) {
        if (off.host === host.trim() && off.username === username.trim() && off.port === (Number(port) || 22)) {
          try { await rescueApi.sshDismissCard(off.id); } catch { /* ignore */ }
        }
      }
      await onChanged();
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

  const isOnlineInHistory = (h: SshHistoryItem) =>
    liveCards.some((c) => c.host === h.host && c.username === h.username && c.port === (h.port || 22));

  const removeHistory = async (id: string) => {
    try { await rescueApi.sshDeleteHistory(id); await onChanged(); }
    catch (e) { setError(e instanceof Error ? e.message : "删除记录失败"); }
  };

  const dismissOffline = async (id: string) => {
    try { await rescueApi.sshDismissCard(id); await onChanged(); }
    catch (e) { setError(e instanceof Error ? e.message : "移除卡片失败"); }
  };

  return (
    <div className="ssh-cards-panel ssh-mgmt-page">
      {/* 顶部概览与操作条 */}
      <div className="ssh-mgmt-summary">
        <div className="ssh-mgmt-stats">
          <span className="ssh-stat-pill online"><b>{liveCards.length}</b> 台在线</span>
          {offlineCards.length > 0 && <span className="ssh-stat-pill muted"><b>{offlineCards.length}</b> 个已断开待清理</span>}
          <span className="ssh-stat-pill muted"><b>{history.length}</b> 条历史记录</span>
        </div>
        <div className="ssh-mgmt-summary-actions">
          <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => void onChanged()}>刷新</button>
          <button type="button" className={`btn ${showForm ? "btn-text" : "btn-primary"} ssh-small-btn`} onClick={() => setShowForm((v) => !v)}>
            {showForm ? "收起新建表单" : "+ 新建连接"}
          </button>
        </div>
      </div>

      {error && <div className="ssh-error-banner">{error}</div>}
      {notice && <div className="ssh-notice-banner">{notice}</div>}

      {/* 第一块：新建连接表单（进入页面默认展开） */}
      {showForm && (
        <form
          className="ssh-connect-form"
          autoComplete="off"
          onSubmit={(e) => { e.preventDefault(); void submit(); }}
        >
          <div className="ssh-section-head">
            <span className="ssh-section-title-inline">新建 SSH 连接</span>
            <span className="ssh-section-sub">口令仅本次连接使用，不写入历史或模型上下文</span>
          </div>
          <input type="text" name="username" autoComplete="username" style={{ position: "absolute", width: 1, height: 1, opacity: 0, pointerEvents: "none" }} tabIndex={-1} aria-hidden="true" />
          <input type="password" name="password" autoComplete="current-password" style={{ position: "absolute", width: 1, height: 1, opacity: 0, pointerEvents: "none" }} tabIndex={-1} aria-hidden="true" />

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
                name="ssh-login-name" placeholder="root / Administrator / timmy"
                autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
            </label>
            <label>备注（可选）
              <input className="input" value={label} onChange={(e) => setLabel(e.target.value)}
                name="ssh-remark-note" placeholder="如：测试机 / 生产机"
                autoComplete="off" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
            </label>
          </div>
          <div className="ssh-auth-tabs">
            <button type="button" className={authType === "password" ? "active" : ""} onClick={() => setAuthType("password")}>口令登录</button>
            <button type="button" className={authType === "publickey" ? "active" : ""} onClick={() => setAuthType("publickey")}>私钥登录</button>
          </div>
          {authType === "password" ? (
            <label className="ssh-full-label">登录口令
              <input ref={passInputRef} type="password" className="input" value={password} onChange={(e) => setPassword(e.target.value)}
                name="ssh-session-secret" placeholder="输入登录口令后连接（不会保存）"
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
              <label className="ssh-full-label">私钥口令（私钥已加密时填写）
                <input type="password" className="input" value={passphrase} onChange={(e) => setPassphrase(e.target.value)}
                  name="ssh-key-passphrase" placeholder="未加密可留空，口令不会被记录"
                  autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" data-form-type="other" />
              </label>
              <label className="ssh-check-row" title="建议关闭：开启后私钥副本会长期保存在面板托管目录；关闭仅记录原文件路径">
                <input type="checkbox" checked={keyManaged} onChange={(e) => setKeyManaged(e.target.checked)} />
                <span>托管私钥副本到面板凭据目录（默认关闭，仅保存路径）</span>
              </label>
            </>
          )}
          <div className="ssh-submit-row">
            <button type="submit" className="btn btn-primary"
              disabled={busy || !host.trim() || !username.trim() || (authType === "password" && !password)}>
              {busy ? "连接中…" : "连接主机"}
            </button>
          </div>
        </form>
      )}

      {/* 第二块：当前在线连接 */}
      <div className="ssh-mgmt-section">
        <div className="ssh-section-head">
          <span className="ssh-section-title-inline">当前连接（{liveCards.length}）</span>
          <span className="ssh-section-sub">在线卡片支持远程执行、SFTP 文件传输与随时断开</span>
        </div>
        {liveCards.length > 0 ? (
          <div className="ssh-card-list">
            {liveCards.map((c) => (
              <SshSingleCard key={c.id} card={c} glowing={glowIds.has(c.id)} onStop={() => void stopCard(c.id)} />
            ))}
          </div>
        ) : (
          <div className="ssh-empty-hint">当前没有在线的 SSH 连接。可直接在上方填写信息连接，或从下方历史记录点「重新连接」。</div>
        )}

        {offlineCards.length > 0 && (
          <div className="ssh-offline-collapse">
            <div className="ssh-offline-toggle">
              <button type="button" className="ssh-offline-toggle-label" onClick={() => setShowOffline((v) => !v)}>
                {showOffline ? "▾" : "▸"} 已断开连接（{offlineCards.length} 个）
              </button>
              <button type="button" className="ssh-text-btn" onClick={async () => {
                for (const c of offlineCards) { try { await rescueApi.sshDismissCard(c.id); } catch { /* ignore */ } }
                await onChanged();
              }}>全部清理</button>
            </div>
            {showOffline && (
              <div className="ssh-offline-list">
                {offlineCards.map((c) => (
                  <div key={c.id} className="ssh-offline-item">
                    <div className="ssh-offline-info">
                      <span className="mono">{c.target}</span>
                      <span className="ssh-offline-note">{c.statusNote || "连接已断开"}</span>
                    </div>
                    <div className="ssh-offline-btns">
                      <button type="button" className="btn btn-outline ssh-small-btn"
                        onClick={() => fillReconnect(c.host, c.port, c.username, c.authType, c.keyPath)}>
                        重新连接
                      </button>
                      <button type="button" className="ssh-text-btn danger" onClick={() => void dismissOffline(c.id)}>移除卡片</button>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        )}
      </div>

      {/* 第三块：历史连接记录 */}
      {history.length > 0 && (
        <div className="ssh-mgmt-section ssh-history-section">
          <div className="ssh-section-head">
            <span className="ssh-section-title-inline">历史连接记录（{history.length}）</span>
            <span className="ssh-section-sub">仅保存地址/用户名/登录方式，不记录口令</span>
          </div>
          <div className="ssh-history-table">
            {history.slice().reverse().map((h) => {
              const online = isOnlineInHistory(h);
              return (
                <div key={h.id} className="ssh-history-row">
                  <div className="ssh-history-main">
                    <span className="ssh-history-target mono">{h.username}@{h.host}:{h.port}</span>
                    <div className="ssh-history-meta">
                      <span>{h.authType === "publickey" ? `私钥${h.keyManaged ? "（托管）" : ""}` : "口令"}</span>
                      {h.lastConnectedAt > 0 && <span>{new Date(h.lastConnectedAt).toLocaleString()}</span>}
                      {online && <span className="ssh-online-mini">当前在线</span>}
                    </div>
                  </div>
                  <div className="ssh-history-actions">
                    {online ? (
                      <span className="ssh-history-online-tag">已连接</span>
                    ) : (
                      <button type="button" className="btn btn-outline ssh-small-btn"
                        onClick={() => fillReconnect(h.host, h.port, h.username, h.authType, h.keyPath, h.keyManaged)}>
                        重新连接
                      </button>
                    )}
                    <button type="button" className="ssh-icon-btn" title="删除该历史记录" aria-label="删除历史记录"
                      onClick={() => void removeHistory(h.id)}>✕</button>
                  </div>
                </div>
              );
            })}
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
        <span className="ssh-card-target" title={card.keyPath || card.target}>
          {card.target}{card.label ? <small style={{ fontWeight: 400, marginLeft: 8, opacity: 0.75 }}>{card.label}</small> : null}
        </span>
        <span className="ssh-auth-badge">{card.authType === "publickey" ? "私钥" : "口令"}</span>
      </div>
      <div className="ssh-card-body">
        <div className="ssh-card-cwd mono" title="远端当前工作目录">cwd: {card.cwd}</div>
        <div className="ssh-card-cmd">
          {isLive ? (
            card.currentCommand ? (
              <><span className="ssh-running-tag">正在执行</span><code className="mono">{card.currentCommand}</code></>
            ) : <span className="ssh-idle-text">空闲 · 可被当前或共享对话的 Agent 使用</span>
          ) : (
            <span className="ssh-offline-text">{card.statusNote || "连接已断开（需人工重新连接）"}</span>
          )}
        </div>
      </div>
      <div className="ssh-card-actions">
        <span className="ssh-card-id mono">{card.id}</span>
        {isLive && (
          <div style={{ display: "flex", gap: 6, alignItems: "center" }}>
            <button type="button" className="btn btn-outline ssh-small-btn" onClick={() => setShowSftp((v) => !v)}>
              {showSftp ? "收起文件" : "SFTP 文件"}
            </button>
            <button type="button" className="ssh-stop-btn" title="立即断开 SSH 连接并终止远端前台命令（无需确认，Agent 不会自动重连）"
              onClick={onStop}>
              ■ 停止断开
            </button>
          </div>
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
