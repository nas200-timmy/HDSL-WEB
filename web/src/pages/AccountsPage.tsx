// Supplier accounts: create once per vendor, keys are masked everywhere and
// never returned by the API. The vendor list comes from /api/vendors plus the
// models.dev-backed provider directory.

import React, { useEffect, useState } from "react";
import { accountsApi, modelsApi } from "../api";
import type { Account } from "../api/types";
import { Empty, ErrorNote, Field, Modal, Spinner } from "../components/ui";
import { useToast } from "../state/toast";
import { useBusEvents } from "../state/gateway";

interface ProviderEntry {
  id: string;
  name?: string;
  apiKeyEnv?: string | null;
  [key: string]: unknown;
}

export function AccountsPage() {
  const toast = useToast();
  const [accounts, setAccounts] = useState<Account[] | null>(null);
  const [providers, setProviders] = useState<ProviderEntry[]>([]);
  const [error, setError] = useState<unknown>(null);
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<Account | null>(null);

  const reload = async () => {
    try {
      const answer = await accountsApi.list();
      setAccounts(Array.isArray(answer) ? answer : answer.accounts ?? []);
      setError(null);
    } catch (e) {
      setError(e);
    }
  };

  useEffect(() => {
    void reload();
    modelsApi.providers()
      .then((answer) => {
        const body = answer as Record<string, unknown>;
        const list = body.providers ?? body.vendors ?? [];
        if (Array.isArray(list)) setProviders(list as ProviderEntry[]);
      })
      .catch(() => undefined);
  }, []);

  useBusEvents((event) => {
    if (event.type === "accounts-changed") void reload();
  });

  return (
    <div className="page">
      <div className="page-head">
        <h1>账户</h1>
        <span className="spacer" />
        <button className="btn" onClick={() => void reload()}>刷新</button>
        <button className="btn btn-primary" onClick={() => setCreating(true)}>添加账户</button>
      </div>
      {error != null && <ErrorNote error={error} onRetry={() => void reload()} />}
      {!accounts && !error && <Spinner label="加载账户…" />}
      {accounts && accounts.length === 0 && (
        <Empty>还没有账户。为供应商填一次 API Key，所有实例与聊天页共用。</Empty>
      )}

      {accounts && accounts.length > 0 && (
        <div className="table-wrap">
          <table className="table">
            <thead>
              <tr><th>名称</th><th>供应商</th><th>Key</th><th>默认模型</th><th>验证</th><th /></tr>
            </thead>
            <tbody>
              {accounts.map((account) => (
                <tr key={account.name}>
                  <td>{account.label || account.name}</td>
                  <td>{String(account.vendorId ?? "—")}</td>
                  <td><code>{account.maskedKey ?? "（空）"}</code></td>
                  <td>{account.model ?? "—"}</td>
                  <td>
                    {account.verified === false
                      ? <span className="badge badge-bad" title={account.verifyError ?? ""}>未通过</span>
                      : <span className="badge badge-ok">已验证</span>}
                  </td>
                  <td>
                    <div className="row-tight">
                      <button
                        className="btn btn-sm"
                        onClick={async () => {
                          try {
                            const answer = await accountsApi.verify(account.name);
                            if (answer.ok) toast.success("供应商验证通过");
                            else toast.error(new Error(answer.error ?? "验证失败"));
                          } catch (e) { toast.error(e); }
                        }}
                      >
                        验证
                      </button>
                      <button className="btn btn-sm" onClick={() => setEditing(account)}>编辑</button>
                      <button
                        className="btn btn-sm btn-danger"
                        onClick={async () => {
                          if (!window.confirm(`删除账户 ${account.name}？引用它的实例设置会被清空。`)) return;
                          try {
                            await accountsApi.remove(account.name);
                            toast.success("已删除");
                            await reload();
                          } catch (e) { toast.error(e); }
                        }}
                      >
                        删除
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {creating && (
        <AccountModal
          providers={providers}
          onClose={() => setCreating(false)}
          onSaved={async () => { setCreating(false); await reload(); }}
        />
      )}
      {editing && (
        <AccountModal
          providers={providers}
          account={editing}
          onClose={() => setEditing(null)}
          onSaved={async () => { setEditing(null); await reload(); }}
        />
      )}
    </div>
  );
}

function AccountModal({ providers, account, onClose, onSaved }: {
  providers: ProviderEntry[];
  account?: Account;
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const editing = account !== undefined;
  const [vendor, setVendor] = useState(account?.vendorId ?? providers[0]?.id ?? "");
  const [apiKey, setApiKey] = useState("");
  const [label, setLabel] = useState(account?.label ?? "");
  const [model, setModel] = useState(account?.model ?? "");
  const [busy, setBusy] = useState(false);

  return (
    <Modal title={editing ? `编辑账户 ${account.name}` : "添加账户"} onClose={onClose}>
      <form onSubmit={async (event) => {
        event.preventDefault();
        setBusy(true);
        try {
          if (editing) {
            await accountsApi.update(account.name, {
              ...(label !== (account.label ?? "") ? { label } : {}),
              ...(model !== (account.model ?? "") ? { model } : {}),
              ...(apiKey ? { apiKey } : {}),
            });
          } else {
            await accountsApi.create({
              vendor,
              apiKey,
              ...(label ? { label } : {}),
              ...(model ? { model } : {}),
            });
          }
          toast.success(editing ? "已保存" : "账户已创建（key 已当场向供应商验证）");
          await onSaved();
        } catch (e) {
          toast.error(e);
          setBusy(false);
        }
      }}>
        {!editing && (
          <Field label="供应商" hint="目录来自 models.dev 与内置供应商；也可以直接选一个再手输端点。">
            {providers.length === 0 ? (
              <input className="input" value={vendor} onChange={(e) => setVendor(e.target.value)}
                placeholder="供应商 id" required />
            ) : (
              <select className="input" value={vendor} onChange={(e) => setVendor(e.target.value)}>
                {providers.map((provider) => (
                  <option key={provider.id} value={provider.id}>
                    {provider.name ?? provider.id}（{provider.id}）
                  </option>
                ))}
              </select>
            )}
          </Field>
        )}
        <Field
          label={editing ? "API Key（留空则不修改）" : "API Key"}
          hint="key 只写不读：保存后面板只展示掩码。"
        >
          <input
            className="input"
            type="password"
            value={apiKey}
            onChange={(e) => setApiKey(e.target.value)}
            required={!editing}
            autoComplete="off"
          />
        </Field>
        <Field label="标签（可选）" hint="同一供应商多个 key 时用于区分。">
          <input className="input" value={label} onChange={(e) => setLabel(e.target.value)} />
        </Field>
        <Field label="默认模型（可选）">
          <input className="input" value={model} onChange={(e) => setModel(e.target.value)} />
        </Field>
        <div className="modal-actions">
          <button type="button" className="btn" onClick={onClose}>取消</button>
          <button className="btn btn-primary" disabled={busy || (!editing && !apiKey)}>
            {busy ? "保存中…" : "保存"}
          </button>
        </div>
      </form>
    </Modal>
  );
}
