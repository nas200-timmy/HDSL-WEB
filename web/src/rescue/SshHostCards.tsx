/*
 * Rescue SSH 连接管理：直接使用主面板原生 .section-caption + .card + .comp-row 结构与面板按钮类。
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
  const [statusMsg, setStatusMsg] = useState<{ kind: "connecting" | "ok" | "fail"; target: string; detail?: string; at: number } | null>(null);
  const [rowFail, setRowFail] = useState<Record<string, string>>({});
  const passInputRef = useRef<HTMLInputElement>(null);
  const [sftpOpenId, setSftpOpenId] = useState<string | null>(null);

  const liveCards = cards.filter((c) => c.connected && c.state === "ready");
  const offlineCards = cards.filter((c) => !(c.connected && c.state === "ready"));

  const submit = async () => {
    if (!host.trim() || !username.trim() || busy) return;
    if (authType === "password" && !password) {
      setStatusMsg({ kind: "fail", target: `${username.trim()}@${host.trim()}:${Number(port) || 22}`, detail: "请填写登录口令后再点击连接", at: Date.now() });
      return;
    }
    const target = `${username.trim()}@${host.trim()}:${Number(port) || 22}`;
    setBusy(true);
    setStatusMsg({ kind: "connecting", target, at: Date.now() });
    try {
      const card = await rescueApi.sshConnect({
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
      setStatusMsg({ kind: "ok", target: card.target || target, detail: `已建立 SSH 会话（当前远端目录：${card.cwd || "~"}），下方「在线」行可直接使用`, at: Date.now() });
      setRowFail({});
    } catch (e) {
      const msg = e instanceof Error ? e.message : "连接失败（未收到具体原因）";
      setPassword("");
      setPassphrase("");
      setStatusMsg({ kind: "fail", target, detail: msg + (authType === "password" ? "；出于安全已清空口令输入框，请核对后重新输入" : ""), at: Date.now() });
      setRowFail((prev) => ({ ...prev, [target]: msg }));
      await onChanged();
    } finally {
      setBusy(false);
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
    setStatusMsg(null);
    window.setTimeout(() => passInputRef.current?.focus(), 50);
  };

  const offlineFor = (h: SshHistoryItem) =>
    offlineCards.find((c) => c.host === h.host && c.username === h.username && c.port === (h.port || 22));
  const orphanOffline = offlineCards.filter((c) => !history.some((h) =>
    h.host === c.host && h.username === c.username && h.port === (c.port || 22)));

  return (
    <div className="rw-native-settings ssh-native-page">
      <div className="section-caption">
        新建连接
        <button type="button" className="btn btn-text" style={{ marginLeft: "auto", height: 26, fontSize: 12 }}
          onClick={() => setShowForm((v) => !v)}>
          {showForm ? "收起" : "展开"}
        </button>
      </div>
      {showForm && (
        <div className="card">
          <form autoComplete="off" className="ssh-native-form" onSubmit={(e) => { e.preventDefault(); void submit(); }}>
            <div className="comp-row">
              <span className="comp-label">主机与端口</span>
              <div className="comp-value">
                <input className="input" value={host} onChange={(e) => setHost(e.target.value)}
                  placeholder="例如 192.0.2.10" inputMode="url" autoComplete="off"
                  data-1p-ignore="true" data-lpignore="true" data-form-type="other" spellCheck={false}
                  style={{ flex: "1 1 180px", minWidth: 0 }} />
                <input className="input" value={port} onChange={(e) => setPort(e.target.value)}
                  placeholder="22" inputMode="numeric" autoComplete="off"
                  data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                  style={{ width: 80, flex: "none" }} />
              </div>
            </div>
            <div className="comp-row">
              <span className="comp-label">用户名 / 备注</span>
              <div className="comp-value">
                <input className="input" value={username} onChange={(e) => setUsername(e.target.value)}
                  placeholder="ecs-usr / admin" autoComplete="off"
                  data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                  style={{ flex: "1 1 130px", minWidth: 0 }} />
                <input className="input" value={label} onChange={(e) => setLabel(e.target.value)}
                  placeholder="备注（可选）" autoComplete="off"
                  data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                  style={{ flex: "1 1 120px", minWidth: 0 }} />
              </div>
            </div>
            <div className="comp-row">
              <span className="comp-label">登录方式</span>
              <div className="comp-value">
                <button type="button" className={`btn ${authType === "password" ? "btn-raised" : "btn-outline"}`} style={{ height: 30, fontSize: 12 }} onClick={() => setAuthType("password")}>口令登录</button>
                <button type="button" className={`btn ${authType === "publickey" ? "btn-raised" : "btn-outline"}`} style={{ height: 30, fontSize: 12 }} onClick={() => setAuthType("publickey")}>私钥登录</button>
              </div>
            </div>
            {authType === "password" ? (
              <div className="comp-row">
                <span className="comp-label">登录口令</span>
                <div className="comp-value">
                  <input ref={passInputRef} type="password" className="input" value={password} onChange={(e) => setPassword(e.target.value)}
                    placeholder="输入口令（不保存）" autoComplete="new-password"
                    data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                    style={{ flex: "1 1 200px", minWidth: 0 }} />
                </div>
              </div>
            ) : (
              <>
                <div className="comp-row">
                  <span className="comp-label">私钥路径</span>
                  <div className="comp-value">
                    <input className="input" value={keyPath} onChange={(e) => setKeyPath(e.target.value)}
                      placeholder="/path/to/id_ed25519" autoComplete="off"
                      data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                      style={{ flex: "1 1 160px", minWidth: 0 }} />
                    <FolderPickerButton currentPath={keyPath} onPick={setKeyPath} />
                  </div>
                </div>
                <div className="comp-row">
                  <span className="comp-label">私钥口令</span>
                  <div className="comp-value">
                    <input type="password" className="input" value={passphrase} onChange={(e) => setPassphrase(e.target.value)}
                      placeholder="未加密可留空（不保存）" autoComplete="new-password"
                      data-1p-ignore="true" data-lpignore="true" data-form-type="other"
                      style={{ flex: "1 1 180px", minWidth: 0 }} />
                  </div>
                </div>
                <div className="comp-row">
                  <span className="comp-label">私钥托管</span>
                  <div className="comp-value">
                    <label style={{ display: "flex", alignItems: "center", gap: 6, fontSize: 12, cursor: "pointer" }}>
                      <input type="checkbox" checked={keyManaged} onChange={(e) => setKeyManaged(e.target.checked)} />
                      复制私钥副本到面板凭据目录（默认关闭）
                    </label>
                  </div>
                </div>
              </>
            )}
            <div className="comp-row" style={{ borderTop: "1px solid var(--monet-outline-variant)", paddingTop: 10, justifyContent: "space-between" }}>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                {busy ? "正在握手认证，请稍候…" : "点击「连接」立即测试并建立会话"}
              </span>
              <button type="submit" className="btn btn-raised" style={{ minWidth: 96 }} disabled={busy || !host.trim() || !username.trim()}>
                {busy ? "连接中…" : "连接"}
              </button>
            </div>
            {statusMsg && (
              <div className={`ssh-inline-status ${statusMsg.kind}`} role="status">
                <div className="ssh-inline-status-head">
                  <span className="ssh-inline-status-title">
                    {statusMsg.kind === "connecting" ? "⏳ 正在连接…" : statusMsg.kind === "ok" ? "✔ 连接成功" : "✖ 连接失败"}
                  </span>
                  <span className="mono ssh-inline-target">{statusMsg.target}</span>
                  {statusMsg.kind !== "connecting" && (
                    <button type="button" className="btn btn-text ssh-status-close" onClick={() => setStatusMsg(null)}>关闭</button>
                  )}
                </div>
                {statusMsg.detail && (
                  <div className="ssh-inline-status-detail">{statusMsg.detail}</div>
                )}
              </div>
            )}
          </form>
        </div>
      )}

      <div className="section-caption">
        连接与记录
        <span style={{ marginLeft: 8, fontSize: 12, fontWeight: 400, color: "var(--monet-on-surface-variant)" }}>{liveCards.length} 台在线 · 口令不保存</span>
        {statusMsg?.kind === "ok" && <span className="ssh-mini-tag ok">最近连接：成功</span>}
        {statusMsg?.kind === "fail" && <span className="ssh-mini-tag fail" title={statusMsg.detail}>最近连接：失败（{statusMsg.target}）</span>}
        <button type="button" className="btn btn-text" style={{ marginLeft: "auto", height: 26, fontSize: 12 }} onClick={() => void onChanged()}>刷新</button>
      </div>
      <div className="card">
        {liveCards.map((c) => (
          <div key={c.id}>
            <div className="comp-row ssh-conn-comp-row">
              <span className="comp-label"><span className="ssh-plain-dot on" /> 在线</span>
              <div className="comp-value" style={{ justifyContent: "space-between" }}>
                <div style={{ minWidth: 0, flex: 1 }}>
                  <div className="mono" style={{ fontWeight: 500 }}>{c.target}{c.label ? ` · ${c.label}` : ""}</div>
                  <div style={{ fontSize: 11.5, color: "var(--monet-on-surface-variant)" }} className="mono">
                    {c.currentCommand ? `执行中：${c.currentCommand}` : `${c.cwd || "~"} · 空闲`}
                  </div>
                </div>
                <button type="button" className="btn btn-outline" style={{ height: 28, fontSize: 12 }} onClick={() => setSftpOpenId(sftpOpenId === c.id ? null : c.id)}>
                  {sftpOpenId === c.id ? "收起文件" : "SFTP 文件"}
                </button>
                <button type="button" className="btn btn-outline" style={{ height: 28, fontSize: 12, color: "var(--monet-error)" }}
                  onClick={() => void (async () => { await rescueApi.sshStopCard(c.id); await onChanged(); })()}>
                  断开
                </button>
              </div>
            </div>
            {sftpOpenId === c.id && (
              <div style={{ padding: "8px 8px 12px", borderBottom: "1px solid var(--monet-outline-variant)" }}>
                <SshSftpPanel cardId={c.id} initialDir={c.cwd && c.cwd !== "~" ? c.cwd : "."} />
              </div>
            )}
          </div>
        ))}

        {history.slice().reverse().map((h) => {
          const isLive = liveCards.some((c) => c.host === h.host && c.username === h.username && c.port === (h.port || 22));
          if (isLive) return null;
          const off = offlineFor(h);
          return (
            <div key={h.id} className="comp-row ssh-conn-comp-row">
              <span className="comp-label"><span className="ssh-plain-dot" /> {off ? "已断开" : "历史"}</span>
              <div className="comp-value" style={{ justifyContent: "space-between" }}>
                <div style={{ minWidth: 0, flex: 1 }}>
                  <span className="mono">{h.username}@{h.host}:{h.port}</span>
                  <span style={{ fontSize: 11.5, color: "var(--monet-on-surface-variant)", marginLeft: 8 }}>
                    {h.authType === "publickey" ? "私钥" : "口令"}{h.lastConnectedAt ? ` · ${new Date(h.lastConnectedAt).toLocaleString()}` : ""}
                  </span>
                  {rowFail[`${h.username}@${h.host}:${h.port}`] && (
                    <div style={{ fontSize: 11.5, color: "var(--monet-error)", marginTop: 3 }}>
                      上次连接失败：{rowFail[`${h.username}@${h.host}:${h.port}`]}
                    </div>
                  )}
                </div>
                <button type="button" className="btn btn-outline" style={{ height: 28, fontSize: 12 }}
                  onClick={() => fillReconnect(h.host, h.port, h.username, h.authType, h.keyPath, h.keyManaged)}>连接</button>
                <button type="button" className="btn btn-text" style={{ height: 28, fontSize: 12 }}
                  onClick={() => void (async () => {
                    try { await rescueApi.sshDeleteHistory(h.id); await onChanged(); } catch { /* ignore */ }
                  })()}>删除记录</button>
              </div>
            </div>
          );
        })}

        {orphanOffline.map((c) => (
          <div key={c.id} className="comp-row ssh-conn-comp-row">
            <span className="comp-label"><span className="ssh-plain-dot" /> 已断开</span>
            <div className="comp-value" style={{ justifyContent: "space-between" }}>
              <span className="mono">{c.target}</span>
              <button type="button" className="btn btn-outline" style={{ height: 28, fontSize: 12 }}
                onClick={() => fillReconnect(c.host, c.port, c.username, c.authType, c.keyPath)}>连接</button>
              <button type="button" className="btn btn-text" style={{ height: 28, fontSize: 12 }}
                onClick={() => void (async () => { await rescueApi.sshDismissCard(c.id); await onChanged(); })()}>移除</button>
            </div>
          </div>
        ))}

        {liveCards.length === 0 && history.length === 0 && orphanOffline.length === 0 && (
          <div className="comp-row"><span style={{ color: "var(--monet-on-surface-variant)", fontSize: 12 }}>暂无连接记录</span></div>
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
    <div style={{ display: "flex", flexDirection: "column", gap: 6, fontSize: 12 }}>
      <div className="ssh-browse-bar">
        <input className="input mono" value={remoteDir} onChange={(e) => setRemoteDir(e.target.value)}
          onKeyDown={(e) => e.key === "Enter" && void load(remoteDir)} style={{ height: 30 }} />
        <button type="button" className="btn btn-outline" style={{ height: 30, fontSize: 12 }} disabled={loading} onClick={() => void load(remoteDir)}>刷新</button>
      </div>
      <div style={{ display: "flex", gap: 6, alignItems: "center", flexWrap: "wrap" }}>
        <input type="file" ref={fileRef} style={{ fontSize: 12, maxWidth: "100%" }} />
        <button type="button" className="btn btn-raised" style={{ height: 30, fontSize: 12 }} disabled={loading} onClick={() => void upload()}>上传</button>
      </div>
      {msg && <div style={{ color: "var(--monet-primary)" }}>{msg}</div>}
      {err && <div className="ssh-error-banner">{err}</div>}
      <div className="card" style={{ maxHeight: 200, overflowY: "auto", boxShadow: "none" }}>
        {entries.map((it) => (
          <div key={it.name} className="comp-row" style={{ padding: "5px 8px" }}>
            {it.isDirectory ? (
              <button type="button" className="btn btn-text" style={{ fontSize: 12 }} onClick={() => {
                const next = (remoteDir.endsWith("/") || remoteDir.endsWith("\\") ? remoteDir : remoteDir + "/") + it.name;
                void load(next);
              }}>{it.name}/</button>
            ) : (
              <>
                <span className="mono" style={{ flex: 1, minWidth: 0 }}>{it.name} <small style={{ color: "var(--monet-on-surface-variant)" }}>({it.size} B)</small></span>
                <a className="btn btn-outline" style={{ height: 26, fontSize: 12 }} href={rescueApi.sshSftpDownloadUrl(cardId, (remoteDir.endsWith("/") || remoteDir.endsWith("\\") ? remoteDir : remoteDir + "/") + it.name)} download>下载</a>
              </>
            )}
          </div>
        ))}
        {!entries.length && !loading && <div className="comp-row" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>该目录为空</div>}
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
