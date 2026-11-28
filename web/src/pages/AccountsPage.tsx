import { useEffect, useMemo, useState } from "react";
import { accountsApi, vendorsApi } from "../api";
import type { Account } from "../api/types";
import { useAsync } from "../lib/hooks";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { Badge, Button, Card, EmptyState, Field, IconButton, Modal, PageHeader, Spinner } from "../components/ui";
import { Icon } from "../components/Icon";

interface Vendor {
  id: string;
  name: string;
  endpoint: string | null;
  envVar?: string;
  kinds?: string[];
  preferred?: boolean;
}

export function AccountsPage() {
  const toast = useToast();
  const accounts = useAsync(() => accountsApi.list().then((r) => r.accounts), []);
  const vendors = useAsync(() => vendorsApi.list().then((r) => r.vendors as Vendor[]), []);
  const [addOpen, setAddOpen] = useState(false);
  const [editFor, setEditFor] = useState<Account | null>(null);
  const [deleteFor, setDeleteFor] = useState<Account | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [verify, setVerify] = useState<{ name: string; ok: boolean; message: string; models?: number } | null>(null);

  const verifyAccount = async (account: Account) => {
    setBusy(`${account.name}:verify`);
    try {
      const answer = await accountsApi.verify(account.name);
      setVerify({
        name: account.name,
        ok: answer.ok,
        message: answer.ok ? "密钥可用" : answer.error ?? "供应商拒绝了这个地址或密钥",
        models: answer.models?.length,
      });
    } catch (error) {
      setVerify({ name: account.name, ok: false, message: errorMessage(error) });
    } finally {
      setBusy(null);
    }
  };

  const remove = async () => {
    if (!deleteFor) return;
    setBusy(`${deleteFor.name}:delete`);
    try {
      await accountsApi.remove(deleteFor.name);
      toast.push("账户已删除", "success");
      setDeleteFor(null);
      await accounts.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  return (
    <>
      <PageHeader
        title="账户与密钥"
        description="面板把供应商密钥写进 dsh 的账户记录；接口只返回打码后的值。"
        actions={
          <>
            <Button variant="ghost" icon="refresh" onClick={() => void accounts.refresh()} loading={accounts.loading}>刷新</Button>
            <Button variant="primary" icon="plus" onClick={() => setAddOpen(true)}>添加账户</Button>
          </>
        }
      />

      <Card bodyClassName="flush">
        {accounts.loading && !accounts.data ? (
          <Spinner label="读取账户…" />
        ) : accounts.error ? (
          <EmptyState icon="error" title="账户读取失败" description={accounts.error} action={<Button onClick={() => void accounts.refresh()}>重试</Button>} />
        ) : (accounts.data ?? []).length === 0 ? (
          <EmptyState
            icon="key"
            title="还没有账户"
            description="添加一个供应商账户后，dsh 实例就能在启动时拿到密钥。"
            action={<Button variant="primary" icon="plus" onClick={() => setAddOpen(true)}>添加账户</Button>}
          />
        ) : (
          <div className="account-grid">
            {(accounts.data ?? []).map((account) => (
              <article key={account.name} className="account-card">
                <div className="account-card-head">
                  <span className="account-avatar">{(account.label || account.name).slice(0, 1).toUpperCase()}</span>
                  <div>
                    <h3>{account.label || account.name}</h3>
                    <p className="mono">{account.name}</p>
                  </div>
                  <Badge tone={account.verified ? "success" : "muted"}>{account.verified ? "已验证" : "未验证"}</Badge>
                </div>
                <dl className="kv compact">
                  <dt>供应商</dt><dd>{account.vendor ?? "—"}</dd>
                  <dt>端点</dt><dd className="mono truncate" title={account.endpoint ?? ""}>{account.endpoint ?? "默认"}</dd>
                  <dt>模型</dt><dd className="mono">{account.model ?? "由 harness 决定"}</dd>
                  <dt>密钥</dt><dd className="mono">{account.maskedKey ?? "未保存"}</dd>
                  {account.verifyError && <><dt>校验</dt><dd className="error-text">{account.verifyError}</dd></>}
                </dl>
                <div className="account-actions">
                  <Button variant="ghost" size="sm" icon="check" loading={busy === `${account.name}:verify`} onClick={() => void verifyAccount(account)}>校验密钥</Button>
                  <Button variant="ghost" size="sm" icon="edit" onClick={() => setEditFor(account)}>编辑</Button>
                  <IconButton icon="trash" label="删除账户" onClick={() => setDeleteFor(account)} />
                </div>
              </article>
            ))}
          </div>
        )}
      </Card>

      <div className="note note-warning">
        <Icon name="warning" size={16} />
        <span>密钥最终落在实例用户的 dsh 配置里，agent 以同一 uid 运行时读得到。按“这台机器值多少”分配额度，并保持可撤销。</span>
      </div>

      <AddAccountModal
        open={addOpen}
        vendors={vendors.data ?? []}
        vendorsLoading={vendors.loading}
        onClose={() => setAddOpen(false)}
        onCreated={async (verified, verifyError) => {
          setAddOpen(false);
          if (verifyError) toast.push(`账户已保存，但校验失败：${verifyError}`, "warning");
          else toast.push(verified ? "账户已保存并通过校验" : "账户已保存", "success");
          await accounts.refresh();
        }}
      />

      <EditAccountModal
        account={editFor}
        onClose={() => setEditFor(null)}
        onSaved={async () => {
          setEditFor(null);
          await accounts.refresh();
        }}
      />

      <Modal
        open={deleteFor != null}
        title="删除账户"
        subtitle="使用这个账户的实例下次启动时将拿不到密钥。"
        onClose={() => setDeleteFor(null)}
        footer={
          <>
            <Button variant="ghost" onClick={() => setDeleteFor(null)}>取消</Button>
            <Button variant="danger" loading={busy === `${deleteFor?.name}:delete`} onClick={() => void remove()}>删除</Button>
          </>
        }
      >
        <p>确定删除账户 <strong>{deleteFor?.label || deleteFor?.name}</strong> 吗？</p>
      </Modal>

      <Modal open={verify != null} title="密钥校验" onClose={() => setVerify(null)}>
        <div className={`note ${verify?.ok ? "note-info" : "note-error"}`}>
          <Icon name={verify?.ok ? "check" : "error"} size={16} />
          <span>{verify?.message}{verify?.ok && verify.models != null ? `（${verify.models} 个模型）` : ""}</span>
        </div>
        {!verify?.ok && (
          <p className="muted">401/403 只说明这个地址不接受这把钥匙；失败时账户仍然保存，可能只是网络或该地址不提供模型列表。</p>
        )}
      </Modal>
    </>
  );
}

function AddAccountModal({
  open,
  vendors,
  vendorsLoading,
  onClose,
  onCreated,
}: {
  open: boolean;
  vendors: Vendor[];
  vendorsLoading: boolean;
  onClose: () => void;
  onCreated: (verified: boolean, verifyError?: string) => Promise<void>;
}) {
  const [search, setSearch] = useState("");
  const [vendorId, setVendorId] = useState("");
  const [endpoint, setEndpoint] = useState("");
  const [apiKey, setApiKey] = useState("");
  const [label, setLabel] = useState("");
  const [model, setModel] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const selected = vendors.find((vendor) => vendor.id === vendorId);
  const filtered = useMemo(() => {
    const needle = search.trim().toLowerCase();
    if (!needle) return vendors;
    return vendors.filter((vendor) => vendor.name.toLowerCase().includes(needle) || vendor.id.toLowerCase().includes(needle));
  }, [vendors, search]);

  useEffect(() => {
    if (!vendorId) return;
    setEndpoint(selected?.endpoint ?? "");
    if (!label) setLabel(selected?.name ?? vendorId);
  }, [vendorId, selected, label]);

  const submit = async () => {
    setError(null);
    if (!vendorId && !endpoint.trim()) {
      setError("选择供应商，或填写自定义端点");
      return;
    }
    if (!apiKey.trim()) {
      setError("填写 API 密钥");
      return;
    }
    setBusy(true);
    try {
      const answer = await accountsApi.create({
        vendor: vendorId || undefined,
        endpoint: endpoint.trim() || undefined,
        apiKey: apiKey.trim(),
        label: label.trim() || undefined,
        model: model.trim() || undefined,
      });
      await onCreated(Boolean(answer.verified), answer.verifyError);
      setApiKey("");
      setVendorId("");
      setSearch("");
      setModel("");
      setLabel("");
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      open={open}
      title="添加账户"
      subtitle="选供应商或自定义端点；密钥在传输前用密码信封加密。"
      onClose={onClose}
      wide
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>取消</Button>
          <Button variant="primary" loading={busy} onClick={() => void submit()}>保存并校验</Button>
        </>
      }
    >
      <div className="vendor-picker">
        <div className="search-box">
          <Icon name="search" size={16} />
          <input className="input search-input" placeholder="搜索供应商名称、id 或端点" value={search} onChange={(event) => setSearch(event.target.value)} />
        </div>
        {vendorsLoading ? (
          <Spinner label="读取供应商目录…" />
        ) : (
          <div className="vendor-grid">
            {filtered.map((vendor) => (
              <button
                key={vendor.id}
                type="button"
                className={`vendor-card ${vendorId === vendor.id ? "selected" : ""}`}
                onClick={() => setVendorId(vendor.id)}
              >
                <strong>{vendor.name}</strong>
                <span className="mono truncate">{vendor.endpoint ?? "需自行填写端点"}</span>
                <span className="vendor-kinds">{(vendor.kinds ?? []).join(" · ") || "—"}</span>
              </button>
            ))}
            {filtered.length === 0 && <p className="muted">没有匹配的供应商；可以只填写下面的自定义端点。</p>}
          </div>
        )}
      </div>

      <div className="form-grid">
        <Field label="端点" hint="留空使用供应商默认地址">
          <input className="input mono" value={endpoint} onChange={(event) => setEndpoint(event.target.value)} placeholder="https://api.example.com/v1" />
        </Field>
        <Field label="API 密钥">
          <input className="input mono" type="password" value={apiKey} onChange={(event) => setApiKey(event.target.value)} placeholder="sk-…" />
        </Field>
        <Field label="显示名称" hint="不能包含 /；账户名由后端生成">
          <input className="input" value={label} onChange={(event) => setLabel(event.target.value)} placeholder="例如 团队主账户" />
        </Field>
        <Field label="默认模型（可选）">
          <input className="input mono" value={model} onChange={(event) => setModel(event.target.value)} placeholder="留空由 harness 决定" />
        </Field>
      </div>

      {selected && (
        <div className="note note-info">
          <Icon name="info" size={16} />
          <span>协议：{selected.kinds?.join(" / ") ?? "由后端推断"}{selected.envVar ? ` · 环境变量 ${selected.envVar}` : ""}</span>
        </div>
      )}
      {error && <div className="field-error">{error}</div>}
    </Modal>
  );
}

function EditAccountModal({
  account,
  onClose,
  onSaved,
}: {
  account: Account | null;
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const [label, setLabel] = useState("");
  const [model, setModel] = useState("");
  const [apiKey, setApiKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!account) return;
    setLabel(account.label ?? "");
    setModel(account.model ?? "");
    setApiKey("");
    setError(null);
  }, [account]);

  const save = async () => {
    if (!account) return;
    setBusy(true);
    setError(null);
    try {
      await accountsApi.update(account.name, {
        label: label.trim() || undefined,
        model: model.trim() || undefined,
        ...(apiKey.trim() ? { apiKey: apiKey.trim() } : {}),
      });
      toast.push("账户已更新", "success");
      await onSaved();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      open={account != null}
      title="编辑账户"
      subtitle={account ? `${account.name} · 密钥留空表示不修改` : undefined}
      onClose={onClose}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>取消</Button>
          <Button variant="primary" loading={busy} onClick={() => void save()}>保存</Button>
        </>
      }
    >
      <div className="form-grid">
        <Field label="显示名称"><input className="input" value={label} onChange={(event) => setLabel(event.target.value)} /></Field>
        <Field label="默认模型"><input className="input mono" value={model} onChange={(event) => setModel(event.target.value)} /></Field>
        <Field label="新密钥" hint="只有填写才会替换现有密钥"><input className="input mono" type="password" value={apiKey} onChange={(event) => setApiKey(event.target.value)} /></Field>
      </div>
      {error && <div className="field-error">{error}</div>}
    </Modal>
  );
}
