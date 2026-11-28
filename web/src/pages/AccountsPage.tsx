// ---------------------------------------------------------------------------
// Accounts page: dsh account cards plus the two-step "add account" dialog
// (provider catalogue → credentials form). docs/ui-spec.md §账户.
// ---------------------------------------------------------------------------

import { useCallback, useEffect, useMemo, useState } from "react";
import { api } from "../api";
import { Icon } from "../icons";
import type { Account, ProviderEntry, ProviderList, ProviderModels } from "../types";
import { ConfirmDialog, Dialog, Hint, Spinner, Tag, useToast } from "../ui";

export default function AccountsPage() {
  const toast = useToast();
  const [accounts, setAccounts] = useState<Account[] | null>(null);
  const [adding, setAdding] = useState(false);
  const [editing, setEditing] = useState<Account | null>(null);
  const [deleting, setDeleting] = useState<Account | null>(null);
  const [verifying, setVerifying] = useState<string | null>(null);

  const load = useCallback(() => {
    api<{ accounts: Account[] }>("/api/accounts")
      .then((body) => setAccounts(body.accounts ?? []))
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [toast]);

  useEffect(load, [load]);

  const verify = async (account: Account) => {
    setVerifying(account.name);
    try {
      const result = await api<{ ok: boolean; note?: string; error?: string }>(
        `/api/accounts/${encodeURIComponent(account.name)}/verify`,
      );
      toast(result.ok ? "账户可用" : (result.error ?? result.note ?? "验证失败"), !result.ok);
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    } finally {
      setVerifying(null);
    }
  };

  return (
    <div className="page-body overlay">
      {accounts == null ? (
        <div className="card"><Spinner /></div>
      ) : (
        <>
          {accounts.length === 0 && <div className="empty-state">尚无账户</div>}
          <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fill, minmax(300px, 1fr))", gap: 10 }}>
            {accounts.map((account) => (
              <div className="card" key={account.name}>
                <div className="comp-row">
                  <div className="msg-avatar" style={{ borderRadius: 4 }}>
                    {(account.label ?? account.name).slice(0, 1).toUpperCase()}
                  </div>
                  <div className="comp-text">
                    <div className="comp-label">{account.label ?? account.name}</div>
                    <div className="comp-sub">
                      {account.vendor} · {account.model ?? "（默认模型）"}
                    </div>
                    <div className="comp-sub mono">{account.maskedKey ?? "无密钥"}</div>
                  </div>
                </div>
                <div className="comp-row">
                  <Tag>{account.kind}</Tag>
                  {account.verified && <Tag>已验证</Tag>}
                  <div className="spacer" style={{ flex: 1 }} />
                  <button
                    className="btn-border"
                    disabled={verifying != null}
                    onClick={() => void verify(account)}
                  >
                    {verifying === account.name ? "验证中…" : "验证"}
                  </button>
                  <button className="btn-border" onClick={() => setEditing(account)}>编辑</button>
                  <button className="btn-border" style={{ color: "var(--monet-error)" }} onClick={() => setDeleting(account)}>
                    删除
                  </button>
                </div>
              </div>
            ))}
            <button className="card" style={{ textAlign: "left", minHeight: 96, display: "flex", alignItems: "center", justifyContent: "center", gap: 8, color: "var(--monet-primary)" }} onClick={() => setAdding(true)}>
              <Icon name="ADD" size={24} /> 添加账户
            </button>
          </div>
        </>
      )}
      {adding && (
        <AddAccountDialog
          onClose={() => setAdding(false)}
          onCreated={() => {
            setAdding(false);
            load();
          }}
        />
      )}
      {editing && (
        <EditAccountDialog
          account={editing}
          onClose={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            load();
          }}
        />
      )}
      {deleting && (
        <ConfirmDialog
          title="删除账户"
          message={`删除账户「${deleting.label ?? deleting.name}」？绑定的实例将以无账户启动。`}
          confirmLabel="删除"
          danger
          onClose={() => setDeleting(null)}
          onConfirm={async () => {
            await api(`/api/accounts/${encodeURIComponent(deleting.name)}`, { method: "DELETE" });
            load();
          }}
        />
      )}
    </div>
  );
}

// --------------------------------------------------------------- providers --

interface Provider extends ProviderEntry {
  modelCount?: number;
  known?: boolean;
  custom?: boolean;
  envVar?: string | null;
}

function AddAccountDialog({ onClose, onCreated }: { onClose: () => void; onCreated: () => void }) {
  const toast = useToast();
  const [providers, setProviders] = useState<Provider[] | null>(null);
  const [fetchedAt, setFetchedAt] = useState<string | null>(null);
  const [search, setSearch] = useState("");
  const [refreshing, setRefreshing] = useState(false);
  const [selected, setSelected] = useState<Provider | null>(null);

  const load = useCallback(
    (refresh = false) => {
      api<ProviderList>(`/api/models/providers${refresh ? "?refresh=1" : ""}`)
        .then((body) => {
          setProviders((body.providers ?? []) as Provider[]);
          setFetchedAt(body.fetchedAt ?? null);
        })
        .catch((error) => {
          toast(error instanceof Error ? error.message : String(error), true);
          setProviders([]);
        });
    },
    [toast],
  );

  useEffect(() => load(), [load]);

  const filtered = useMemo(() => {
    if (!providers) return [];
    const query = search.trim().toLowerCase();
    if (!query) return providers;
    return providers.filter(
      (provider) =>
        provider.name.toLowerCase().includes(query) ||
        provider.id.toLowerCase().includes(query) ||
        (provider.endpoint ?? "").toLowerCase().includes(query),
    );
  }, [providers, search]);

  if (selected) {
    return (
      <ProviderForm provider={selected} onBack={() => setSelected(null)} onClose={onClose} onCreated={onCreated} />
    );
  }

  return (
    <Dialog title="添加账户" onClose={onClose} width={640} actions={[{ label: "取消", onClick: onClose }]}>
      <div className="comp-row" style={{ gap: 8 }}>
        <input className="input" placeholder="搜索名称 / id / 端点…" value={search} onChange={(event) => setSearch(event.target.value)} style={{ flex: 1 }} />
        <button
          className="btn-border"
          disabled={refreshing}
          onClick={() => {
            setRefreshing(true);
            load(true);
            setTimeout(() => setRefreshing(false), 1500);
          }}
        >
          {refreshing ? "刷新中…" : "刷新"}
        </button>
      </div>
      <div className="comp-sub" style={{ padding: "4px 0" }}>
        共 {filtered.length} 家供应商{fetchedAt && ` · ${new Date(fetchedAt).toLocaleString()} 更新`}
      </div>
      {providers == null ? (
        <Spinner />
      ) : (
        <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fill, minmax(180px, 1fr))", gap: 8, maxHeight: "50vh", overflowY: "auto" }}>
          {filtered.map((provider) => {
            const usable = provider.protocol != null;
            return (
              <button
                key={provider.id}
                className="card"
                style={{ textAlign: "left", opacity: usable ? 1 : 0.55 }}
                disabled={!usable}
                onClick={() => setSelected(provider)}
              >
                <div className="comp-label">{provider.name}</div>
                <div className="comp-sub mono" style={{ overflowWrap: "anywhere" }}>
                  {provider.endpoint ?? "需自行填写端点"}
                </div>
                <div style={{ display: "flex", gap: 4, marginTop: 4, flexWrap: "wrap" }}>
                  <Tag>{provider.modelCount ?? provider.models ?? 0} 个模型</Tag>
                  {provider.protocol && <Tag>{provider.protocol}</Tag>}
                  {!provider.known && <Tag>目录</Tag>}
                  {!usable && <Tag warn>协议不支持</Tag>}
                </div>
              </button>
            );
          })}
          <button className="card" style={{ textAlign: "left" }} onClick={() => setSelected({ id: "custom", name: "自定义", endpoint: null })}>
            <div className="comp-label">自定义 Endpoint</div>
            <div className="comp-sub">手填供应商与端点</div>
          </button>
          {filtered.length === 0 && <div className="comp-sub" style={{ gridColumn: "1 / -1" }}>没有匹配的供应商</div>}
        </div>
      )}
    </Dialog>
  );
}

function ProviderForm({ provider, onBack, onClose, onCreated }: { provider: Provider; onBack: () => void; onClose: () => void; onCreated: () => void }) {
  const toast = useToast();
  const custom = provider.id === "custom";
  const [label, setLabel] = useState(provider.name);
  const [vendor, setVendor] = useState(custom ? "" : provider.id);
  const [endpoint, setEndpoint] = useState(provider.endpoint ?? "");
  const [apiKey, setApiKey] = useState("");
  const [model, setModel] = useState("");
  const [models, setModels] = useState<ProviderModels | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!custom) {
      api<ProviderModels>(`/api/models/providers/${encodeURIComponent(provider.id)}`)
        .then(setModels)
        .catch(() => setModels({ models: [] }));
    }
  }, [custom, provider.id]);

  const create = async () => {
    setBusy(true);
    try {
      await api("/api/accounts", {
        body: {
          vendor: custom ? vendor : provider.id,
          apiKey,
          label: label.trim() || undefined,
          endpoint: endpoint.trim() || undefined,
          model: model.trim() || undefined,
          protocol: provider.protocol ?? undefined,
        },
      });
      toast("账户已添加");
      onCreated();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Dialog title={`添加账户 · ${provider.name}`} onClose={onClose} actions={[
      { label: "上一步", onClick: onBack },
      { label: "取消", onClick: onClose },
      { label: "添加", primary: true, disabled: busy || !apiKey.trim() || (custom && !vendor.trim()), onClick: create },
    ]}>
      <Field label="显示名称" value={label} onChange={setLabel} />
      {custom && <Field label="供应商 id" value={vendor} onChange={setVendor} placeholder="例如 openrouter" />}
      <Field label="API Key" value={apiKey} onChange={setApiKey} password placeholder={provider.envVar ? `环境变量 ${provider.envVar}` : "sk-…"} />
      <Field label="端点" value={endpoint} onChange={setEndpoint} placeholder="https://api.example.com" />
      <div className="comp-label" style={{ margin: "8px 0 4px" }}>默认模型</div>
      <input className="input" list="model-options" value={model} onChange={(event) => setModel(event.target.value)} placeholder="留空（由 harness 决定）" />
      <datalist id="model-options">
        {(models?.models ?? []).map((entry) => (
          <option key={entry.id} value={entry.id}>{entry.name ?? entry.id}</option>
        ))}
      </datalist>
      {provider.protocol && (
        <Hint kind="info">协议：{provider.protocol}{provider.protocolSource ? `（来源 ${provider.protocolSource}）` : ""}</Hint>
      )}
    </Dialog>
  );
}

function Field({ label, value, onChange, placeholder, password }: { label: string; value: string; onChange: (value: string) => void; placeholder?: string; password?: boolean }) {
  return (
    <>
      <div className="comp-label" style={{ margin: "8px 0 4px" }}>{label}</div>
      <input className="input" type={password ? "password" : "text"} value={value} onChange={(event) => onChange(event.target.value)} placeholder={placeholder} />
    </>
  );
}

function EditAccountDialog({ account, onClose, onSaved }: { account: Account; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [label, setLabel] = useState(account.label ?? "");
  const [model, setModel] = useState(account.model ?? "");
  const [apiKey, setApiKey] = useState("");
  const [busy, setBusy] = useState(false);
  return (
    <Dialog
      title={`编辑 · ${account.name}`}
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        {
          label: "保存",
          primary: true,
          disabled: busy,
          onClick: async () => {
            setBusy(true);
            try {
              await api(`/api/accounts/${encodeURIComponent(account.name)}`, {
                method: "PATCH",
                body: {
                  label: label.trim() || null,
                  model: model.trim() || null,
                  ...(apiKey.trim() ? { apiKey: apiKey.trim() } : {}),
                },
              });
              toast("已保存");
              onSaved();
            } catch (error) {
              toast(error instanceof Error ? error.message : String(error), true);
            } finally {
              setBusy(false);
            }
          },
        },
      ]}
    >
      <Field label="显示名称" value={label} onChange={setLabel} />
      <Field label="默认模型" value={model} onChange={setModel} placeholder="留空（由 harness 决定）" />
      <Field label="API Key" value={apiKey} onChange={setApiKey} password placeholder="留空保持不变" />
    </Dialog>
  );
}
