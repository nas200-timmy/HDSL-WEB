// ---------------------------------------------------------------------------
// dsh instance detail: management, logs, terminal plugins, sessions.
// ---------------------------------------------------------------------------

import { useCallback, useEffect, useState } from "react";
import { useNavigate, useParams } from "react-router-dom";
import { api } from "../api";
import { Icon } from "../icons";
import { running, toRef, useStore } from "../store";
import type { Account, DshInstance, InstanceSession, TuiPluginEntry } from "../types";
import { ConfirmDialog, Hint, MoreButton, Spinner, Tag, useToast } from "../ui";
import { StateBadge, RenameDialog } from "./InstancesPage";
import { TerminalButton } from "../components/TerminalOverlay";

type Tab = "manage" | "logs" | "plugins" | "sessions";

export default function InstanceDetailPage() {
  const { id = "" } = useParams();
  const navigate = useNavigate();
  const store = useStore();
  const toast = useToast();
  const [tab, setTab] = useState<Tab>("manage");
  const [deleting, setDeleting] = useState(false);
  const [renaming, setRenaming] = useState(false);

  const instance = store.dshInstances.find((item) => item.id === id);
  const ref = instance ? toRef(instance) : null;
  const isRunning = instance ? running(instance.state) : false;

  const launch = async () => {
    if (!ref) return;
    const error = isRunning ? await store.stop(ref) : await store.launch(ref);
    if (error) toast(error, true);
    setTimeout(() => void store.refreshInstances(), 300);
  };

  return (
    <div className="page-with-sidebar">
      <nav className="sidebar-sub sidebar-stack">
        <div className="card" style={{ margin: "8px 12px", display: "flex", gap: 4 }}>
          {ref && (
            <button className="btn-tool" onClick={() => void launch()}>
              <Icon name={isRunning ? "CANCEL" : "ROCKET_LAUNCH"} size={18} /> {isRunning ? "停止" : "启动"}
            </button>
          )}
          {instance?.url && (
            <button className="btn-tool" onClick={() => window.open(instance.url, "_blank")}>
              <Icon name="OPEN_IN_NEW" size={18} /> 打开
            </button>
          )}
          {ref && <TerminalButton ref_={ref} />}
          <MoreButton
            items={[
              { label: "重命名", icon: "EDIT", onClick: () => setRenaming(true) },
              { label: "删除", icon: "DELETE_FOREVER", danger: true, onClick: () => setDeleting(true) },
            ]}
          />
        </div>
        <div>
          <div className="side-category">实例管理</div>
          <SubItem tab="manage" current={tab} icon="SETTINGS" title="实例管理" onSelect={setTab} />
          <SubItem tab="logs" current={tab} icon="SCRIPT" title="日志" onSelect={setTab} />
          <SubItem tab="plugins" current={tab} icon="EXTENSION" title="插件" onSelect={setTab} />
          <SubItem tab="sessions" current={tab} icon="PACKAGE2" title="会话" onSelect={setTab} />
        </div>
      </nav>
      <div className="sub-content">
        {instance == null ? (
          <div className="empty-state">实例不存在</div>
        ) : tab === "manage" ? (
          <ManageTab instance={instance} onRename={() => setRenaming(true)} />
        ) : tab === "logs" ? (
          <LogsTab id={id} />
        ) : tab === "plugins" ? (
          <PluginsTab id={id} />
        ) : (
          <SessionsTab id={id} />
        )}
      </div>
      {deleting && (
        <ConfirmDialog
          title="删除实例"
          message={`删除实例「${id}」？不可恢复。`}
          confirmLabel="删除"
          danger
          onClose={() => setDeleting(false)}
          onConfirm={async () => {
            await api(`/api/instances/${encodeURIComponent(id)}`, { method: "DELETE" });
            toast("已删除");
            void store.refreshInstances();
            navigate("/instances");
          }}
        />
      )}
      {renaming && (
        <RenameDialog
          current={id}
          onClose={() => setRenaming(false)}
          onRename={async (name) => {
            await api(`/api/instances/${encodeURIComponent(id)}`, { method: "PATCH", body: { name } });
            toast("已重命名");
            void store.refreshInstances();
            setRenaming(false);
            navigate(`/instances/${encodeURIComponent(name)}`);
          }}
        />
      )}
    </div>
  );
}

function SubItem({ tab, current, icon, title, onSelect }: { tab: Tab; current: Tab; icon: string; title: string; onSelect: (tab: Tab) => void }) {
  return (
    <button className={`side-item${current === tab ? " selected" : ""}`} onClick={() => onSelect(tab)}>
      <span className="side-icon"><Icon name={icon} size={20} /></span>
      <span className="side-text"><div className="side-title">{title}</div></span>
    </button>
  );
}

// ------------------------------------------------------------------ manage --

function ManageTab({ instance, onRename }: { instance: DshInstance; onRename: () => void }) {
  const store = useStore();
  const toast = useToast();
  const [accounts, setAccounts] = useState<Account[]>([]);

  useEffect(() => {
    api<{ accounts: Account[] }>("/api/accounts")
      .then((body) => setAccounts(body.accounts ?? []))
      .catch(() => {});
  }, []);

  const setAccount = async (value: string) => {
    try {
      await api(`/api/instances/${encodeURIComponent(instance.id)}`, {
        method: "PATCH",
        body: { account: value || null },
      });
      toast("已保存");
      void store.refreshInstances();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  return (
    <div>
      <div className="card">
        <div className="card-title">实例信息</div>
        <Row label="名称" value={instance.id} action={<button className="btn-border" onClick={onRename}>重命名</button>} />
        <Row label="版本" value={instance.version} />
        <Row label="home 模式" value={instance.homeMode} />
        <Row label="端口" value={`${instance.port}（${instance.portMode}）`} />
        <Row label="状态" value="" custom={<StateBadge state={instance.state} error={instance.error} />} />
        {instance.error && <div className="form-error" style={{ padding: "0 8px 8px" }}>{instance.error}</div>}
        {instance.nodeResolved && (
          <Row label="Node" value={`${instance.nodeResolved.version}（${instance.nodeResolved.source}）`} />
        )}
      </div>
      <div className="card">
        <div className="card-title">账户</div>
        <div className="comp-row">
          <div className="comp-text">
            <div className="comp-label">供应商账户</div>
            <div className="comp-sub">实例启动时注入的账户；留空则不带账户启动。</div>
          </div>
          <select
            className="input"
            value={instance.account ?? ""}
            onChange={(event) => void setAccount(event.target.value)}
            style={{ maxWidth: 280 }}
          >
            <option value="">（无账户）</option>
            {accounts.map((account) => (
              <option key={account.name} value={account.name}>
                {account.label ?? account.name}（{account.vendor}）
              </option>
            ))}
          </select>
        </div>
      </div>
    </div>
  );
}

function Row({ label, value, action, custom }: { label: string; value: string; action?: React.ReactNode; custom?: React.ReactNode }) {
  return (
    <div className="comp-row">
      <div className="comp-sub" style={{ width: 90, flex: "none" }}>{label}</div>
      <div className="comp-value">{custom ?? <span className="mono">{value}</span>}</div>
      {action}
    </div>
  );
}

// -------------------------------------------------------------------- logs --

function LogsTab({ id }: { id: string }) {
  const [lines, setLines] = useState<string[]>([]);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(() => {
    api<{ lines: string[] }>(`/api/instances/${encodeURIComponent(id)}/logs?tail=500`)
      .then((body) => {
        setLines(body.lines ?? []);
        setError(null);
      })
      .catch((err) => setError(err instanceof Error ? err.message : String(err)));
  }, [id]);

  useEffect(() => {
    load();
    const timer = setInterval(load, 3000);
    return () => clearInterval(timer);
  }, [load]);

  return (
    <div className="card" style={{ height: "100%", display: "flex", flexDirection: "column" }}>
      <div className="toolbar">
        <button className="btn-tool" onClick={load}><Icon name="REFRESH" size={18} /> 刷新</button>
        <div className="spacer" />
        {error && <span className="form-error">{error}</span>}
      </div>
      <pre className="mono list-body" style={{ flex: 1, overflowY: "auto", whiteSpace: "pre-wrap", margin: 0, padding: 8 }}>
        {lines.length > 0 ? lines.join("\n") : "（没有日志）"}
      </pre>
    </div>
  );
}

// ------------------------------------------------------------------ plugins --

function PluginsTab({ id }: { id: string }) {
  const toast = useToast();
  const [plugins, setPlugins] = useState<TuiPluginEntry[] | null>(null);
  const [busy, setBusy] = useState<string | null>(null);

  const load = useCallback(() => {
    api<{ plugins: TuiPluginEntry[] }>(`/api/instances/${encodeURIComponent(id)}/tui-plugins`)
      .then((body) => setPlugins(body.plugins ?? []))
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [id, toast]);

  useEffect(load, [load]);

  const change = async (entry: TuiPluginEntry, action: "install" | "remove") => {
    setBusy(entry.packageName);
    try {
      await api(`/api/instances/${encodeURIComponent(id)}/tui-plugins/${action}`, {
        body: { package: entry.packageName },
      });
      toast(action === "install" ? "安装已开始" : "已卸载");
      setTimeout(load, 800);
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    } finally {
      setBusy(null);
    }
  };

  if (plugins == null) return <div className="card"><Spinner /></div>;
  return (
    <div className="card">
      <div className="card-title">终端界面插件</div>
      <div className="card-sub">dsh 终端由插件提供，跑在它自己的 profile 上。装好后用「终端」按钮进入。</div>
      <div className="list-body">
        {plugins.length === 0 && <div className="empty-state">没有可用插件</div>}
        {plugins.map((entry) => (
          <div className="list-row" key={entry.packageName}>
            <span className="side-icon"><Icon name="EXTENSION" size={24} /></span>
            <div className="row-text">
              <div className="row-title">
                {entry.label ?? entry.packageName}{" "}
                {entry.active && <Tag>当前生效</Tag>}
                {entry.installed && !entry.filesPresent && <Tag warn>安装未完成</Tag>}
                {entry.outdated && <Tag warn>可更新</Tag>}
              </div>
              <div className="row-sub">
                {entry.packageName}
                {entry.installedVersion ? ` · ${entry.installedVersion}` : ""}
                {entry.requiresDsh ? ` · 需要 dsh ${entry.requiresDsh}` : ""}
              </div>
            </div>
            {entry.installed ? (
              <>
                {(!entry.filesPresent || entry.outdated) && (
                  <button className="btn-border" disabled={busy != null} onClick={() => void change(entry, "install")}>
                    重新安装
                  </button>
                )}
                <button className="btn-border" disabled={busy != null} onClick={() => void change(entry, "remove")}>
                  卸载
                </button>
              </>
            ) : (
              <button
                className="btn-raised"
                disabled={busy != null || entry.fitsHost === false}
                title={entry.fitsHost === false ? "实例版本不满足 requiresDsh" : undefined}
                onClick={() => void change(entry, "install")}
              >
                安装
              </button>
            )}
          </div>
        ))}
      </div>
      <Hint kind="info">TUI 插件绝不能装进 web profile——两个 app 插件解析同一份 argv 会让实例起不来。</Hint>
    </div>
  );
}

// ------------------------------------------------------------------ sessions --

function SessionsTab({ id }: { id: string }) {
  const [sessions, setSessions] = useState<InstanceSession[] | null>(null);
  const toast = useToast();

  useEffect(() => {
    api<{ sessions: InstanceSession[] }>(`/api/instances/${encodeURIComponent(id)}/sessions`)
      .then((body) => setSessions(body.sessions ?? []))
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [id, toast]);

  if (sessions == null) return <div className="card"><Spinner /></div>;
  return (
    <div className="card">
      <div className="card-title">会话记录</div>
      <div className="list-body">
        {sessions.length === 0 && <div className="empty-state">没有会话</div>}
        {sessions.map((session) => (
          <div className="list-row" key={session.id}>
            <div className="row-text">
              <div className="row-title">{session.title ?? session.id}</div>
              <div className="row-sub">
                {session.id}
                {session.updatedAt ? ` · ${new Date(session.updatedAt).toLocaleString()}` : ""}
                {session.sizeBytes ? ` · ${(session.sizeBytes / 1024).toFixed(1)} KB` : ""}
              </div>
            </div>
            {session.locked && <Tag warn>锁定</Tag>}
          </div>
        ))}
      </div>
    </div>
  );
}
