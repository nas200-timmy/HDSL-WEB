/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
import { useEffect, useMemo, useState } from "react";
import { api } from "../api";
import { ConfirmDialog, Dialog } from "../components/Dialog";
import { ModelCapabilityDialog } from "../components/ModelCapabilityDialog";
import { ReasoningBatchControl } from "../components/ReasoningBatchControl";
import {
  AddIcon,
  CheckCircleIcon,
  DeleteIcon,
  ErrorIcon,
  KeyIcon,
  RefreshIcon,
  SearchIcon,
  StarIcon,
} from "../components/icons";
import { loadAccounts, loadModelProviders, toast, useAppState } from "../store";
import type {
  Account,
  ChatModelCapabilities,
  CreateAccountBody,
  ModelProvider,
  PatchAccountBody,
} from "../types";
import { errMsg } from "../utils";

const CUSTOM_VENDOR = "__custom";

/// 上下文的紧凑显示：1000000 → 1M，262144 → 262K。手动改错时一眼能看出来。
function formatContext(tokens: number): string {
  if (!tokens || tokens <= 0) return "—";
  if (tokens >= 1_000_000) return `${(tokens / 1_000_000).toFixed(tokens % 1_000_000 === 0 ? 0 : 1)}M`;
  return `${Math.round(tokens / 1000)}K`;
}

/// 账户管理：聊天「模型服务」那套两栏布局，搬到面板账户上。
///
/// 左边是账户列表与搜索，右边是选中账户的连接、密钥、默认模型和模型列表。
/// 比旧的账户页多出来的两件事：模型列表可以按需拉取后点选，账户一列就能看出
/// 「有没有默认模型」——品牌实例注入正卡在这个前置条件上。
export function AccountsManager({ onClose }: { onClose?: () => void }) {
  const s = useAppState();
  const accounts = s.accounts ?? [];
  const providers = s.modelProviders ?? [];

  const [selected, setSelected] = useState(accounts[0]?.name ?? "");
  const [query, setQuery] = useState("");
  const [busy, setBusy] = useState(false);
  const [form, setForm] = useState({ label: "", model: "", apiKey: "" });
  const [models, setModels] = useState<string[]>([]);
  const [modelQuery, setModelQuery] = useState("");
  const [probe, setProbe] = useState<{ ok: boolean; text: string } | null>(null);
  const [capsMap, setCapsMap] = useState<Record<string, ChatModelCapabilities>>({});
  const [capTarget, setCapTarget] = useState<string | null>(null);
  const [capLoading, setCapLoading] = useState(false);

  const [addOpen, setAddOpen] = useState(false);
  const [providerQuery, setProviderQuery] = useState("");
  const [picked, setPicked] = useState<ModelProvider | typeof CUSTOM_VENDOR | null>(null);
  const [addForm, setAddForm] = useState({ vendor: "", endpoint: "", apiKey: "", label: "", model: "" });
  const [addBusy, setAddBusy] = useState(false);
  const [addWarn, setAddWarn] = useState<string | null>(null);

  const [deleteTarget, setDeleteTarget] = useState<Account | null>(null);
  const [deleteBusy, setDeleteBusy] = useState(false);

  useEffect(() => {
    void loadAccounts();
    void loadModelProviders();
  }, []);

  const account = accounts.find((item) => item.name === selected) ?? null;

  useEffect(() => {
    if (!account && accounts.length > 0) {
      setSelected(accounts[0].name);
    }
  }, [accounts, account]);

  useEffect(() => {
    if (!account) {
      setForm({ label: "", model: "", apiKey: "" });
      return;
    }
    setForm({ label: account.label ?? "", model: account.model ?? "", apiKey: "" });
    setModels(account.models?.length ? account.models : account.model ? [account.model] : []);
    setModelQuery("");
    setProbe(null);
  }, [account]);

  /// 能力（尤其上下文上限）跟着账户一起读出来：模型列表里每个模型显示自己的
  /// 上下文，点「能力」能手动改（手动覆盖压过内置模型表 / models.dev 的自动判断）。
  const refreshCaps = async (accountName: string) => {
    try {
      const result = await api.chat.models(accountName);
      const next: Record<string, ChatModelCapabilities> = {};
      for (const item of result.models) next[item.id] = item.capabilities;
      setCapsMap(next);
    } catch {
      // Keep the current capabilities.
    }
  };

  useEffect(() => {
    if (!account) {
      setCapsMap({});
      return;
    }
    let alive = true;
    void api.chat.models(account.name).then((result) => {
      if (!alive) return;
      const next: Record<string, ChatModelCapabilities> = {};
      for (const item of result.models) next[item.id] = item.capabilities;
      setCapsMap(next);
    }).catch(() => {
      if (alive) setCapsMap({});
    });
    return () => {
      alive = false;
    };
  }, [account?.name]);

  const openCapability = async (modelId: string) => {
    if (!account) return;
    setCapTarget(modelId);
    if (capsMap[modelId]) return;
    setCapLoading(true);
    try {
      const result = await api.chat.models(account.name, modelId);
      const found = result.models.find((item) => item.id === modelId);
      if (found) setCapsMap((prev) => ({ ...prev, [modelId]: found.capabilities }));
    } catch (error) {
      toast("error", `读取模型能力失败：${errMsg(error)}`);
    } finally {
      setCapLoading(false);
    }
  };

  const visibleAccounts = accounts.filter((item) => {
    const text = `${item.label ?? ""} ${item.name} ${item.vendor}`.toLowerCase();
    return !query.trim() || text.includes(query.trim().toLowerCase());
  });
  const visibleModels = models.filter(
    (id) => !modelQuery.trim() || id.toLowerCase().includes(modelQuery.trim().toLowerCase()),
  );
  const visibleProviders = useMemo(() => {
    const text = providerQuery.trim().toLowerCase();
    return providers.filter((item) => !text
      || `${item.id} ${item.name} ${item.endpoint ?? ""}`.toLowerCase().includes(text));
  }, [providers, providerQuery]);
  const preferredProviders = visibleProviders.filter((item) => item.preferred);
  const otherProviders = visibleProviders.filter((item) => !item.preferred);

  const save = async () => {
    if (!account) return;
    setBusy(true);
    try {
      const body: PatchAccountBody = { label: form.label.trim(), model: form.model.trim() };
      if (form.apiKey.trim()) body.apiKey = form.apiKey.trim();
      await api.patchAccount(account.name, body);
      await loadAccounts(true);
      setForm((current) => ({ ...current, apiKey: "" }));
      toast("success", "账户已保存");
    } catch (error) {
      toast("error", `保存失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  /// 只有用户点「拉取模型」时才请求：不做后台自动拉取，更不替用户挑模型。
  const fetchModels = async () => {
    if (!account) return;
    setBusy(true);
    try {
      const result = await api.verifyAccount(account.name);
      if (result.models) setModels(result.models);
      if (result.ok && (result.models?.length ?? 0) > 0) {
        // Pulling is the save: the catalogue is persisted server-side. Give the
        // account a default as well when it has none, so the injection can
        // start without a second trip to the form.
        await loadAccounts(true);
        if (!form.model.trim()) {
          await chooseModel(result.models![0]);
        }
      }
      if (!result.ok) {
        setProbe({ ok: false, text: result.error ?? "验证失败" });
        toast("error", `「${account.label || account.name}」验证失败：${result.error ?? "未知错误"}`);
      } else if ((result.models?.length ?? 0) === 0) {
        setProbe({ ok: false, text: `连接正常，但读不到模型列表${result.note ? `（${result.note}）` : ""}` });
      } else {
        setProbe({ ok: true, text: `连接正常 · ${result.models?.length ?? 0} 个模型` });
        toast("success", `拉到 ${result.models?.length ?? 0} 个模型`);
      }
    } catch (error) {
      setProbe({ ok: false, text: errMsg(error) });
      toast("error", `拉取模型失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const chooseModel = async (model: string) => {
    if (!account) return;
    try {
      await api.patchAccount(account.name, { model });
      setForm((current) => ({ ...current, model }));
      await loadAccounts(true);
      toast("success", `默认模型已设为 ${model}`);
    } catch (error) {
      toast("error", `设置默认模型失败：${errMsg(error)}`);
    }
  };

  const remove = async () => {
    if (!deleteTarget) return;
    setDeleteBusy(true);
    try {
      await api.deleteAccount(deleteTarget.name);
      toast("success", `账户「${deleteTarget.name}」已删除`);
      setDeleteTarget(null);
      await loadAccounts(true);
    } catch (error) {
      toast("error", `删除失败：${errMsg(error)}`);
    } finally {
      setDeleteBusy(false);
    }
  };

  const openAdd = () => {
    setPicked(null);
    setProviderQuery("");
    setAddForm({ vendor: "", endpoint: "", apiKey: "", label: "", model: "" });
    setAddWarn(null);
    setAddOpen(true);
  };

  const pickProvider = (provider: ModelProvider | typeof CUSTOM_VENDOR) => {
    setPicked(provider);
    if (provider === CUSTOM_VENDOR) {
      setAddForm((current) => ({ ...current, vendor: "", endpoint: "" }));
    } else {
      setAddForm((current) => ({ ...current, vendor: provider.id, endpoint: provider.endpoint ?? "" }));
    }
  };

  const create = async () => {
    const apiKey = addForm.apiKey.trim();
    if (!apiKey) {
      toast("error", "请输入 API Key");
      return;
    }
    const body: CreateAccountBody = { apiKey };
    if (picked === null || picked === CUSTOM_VENDOR) {
      if (addForm.vendor.trim()) body.vendor = addForm.vendor.trim();
      if (addForm.endpoint.trim()) body.endpoint = addForm.endpoint.trim();
      if (!body.vendor && !body.endpoint) {
        toast("error", "自定义供应商需填写名称或 Endpoint");
        return;
      }
    } else if (picked.known) {
      body.vendor = picked.id;
    } else {
      if (!addForm.endpoint.trim()) {
        toast("error", "该供应商没有固定端点，请填写 Endpoint");
        return;
      }
      body.vendor = picked.id;
      body.endpoint = addForm.endpoint.trim();
      if (picked.protocol) body.protocol = picked.protocol;
    }
    if (addForm.label.trim()) body.label = addForm.label.trim();
    if (addForm.model.trim()) body.model = addForm.model.trim();

    setAddBusy(true);
    setAddWarn(null);
    try {
      const result = await api.createAccount(body);
      await loadAccounts(true);
      setSelected(result.account.name);
      if (result.verified === false) {
        setAddWarn(result.verifyError || "验证失败，账户已保存，可稍后重试");
      } else {
        toast("success", `账户「${result.account.name}」已添加`);
        setAddOpen(false);
      }
    } catch (error) {
      toast("error", `添加失败：${errMsg(error)}`);
    } finally {
      setAddBusy(false);
    }
  };

  const initial = (name: string) => (name.trim()[0] ?? "?").toUpperCase();

  /// 一个供应商一行，搜索框只过滤不重排；再多的 models.dev 条目也只是滚动，
  /// 不会铺成一屏按钮。
  const providerRow = (provider: ModelProvider) => {
    const active = picked !== CUSTOM_VENDOR && picked?.id === provider.id;
    const unsupported = provider.protocol === null;
    return (
      <button
        type="button"
        key={provider.id}
        className={`account-provider-option${active ? " selected" : ""}`}
        disabled={unsupported}
        title={unsupported ? "dsh 不支持该供应商的协议" : provider.name}
        onClick={() => pickProvider(provider)}
      >
        <span className="account-provider-main">
          <span className="account-provider-name">{provider.name}</span>
          <span className="account-provider-id">{provider.id}</span>
        </span>
        <span className="account-provider-meta">
          {provider.known ? "内置" : "models.dev"}
          {provider.modelCount > 0 ? ` · ${provider.modelCount} 模型` : ""}
          {unsupported ? " · 协议不支持" : ""}
        </span>
      </button>
    );
  };

  return (
    <div className="chat-providers account-manager">
      <aside className="chat-provider-list">
        <div className="chat-provider-head" style={{ padding: 0 }}>
          <label className="chat-search">
            <SearchIcon size={14} />
            <input type="search" autoComplete="off" name="account-search" data-1p-ignore="true" data-lpignore="true" value={query} placeholder="搜索账户" onChange={(event) => setQuery(event.target.value)} />
          </label>
          <button className="btn btn-text" onClick={openAdd}>
            <AddIcon size={16} />
            添加账户
          </button>
        </div>
        <div className="chat-provider-items">
          {visibleAccounts.map((item) => (
            <button
              key={item.name}
              className={`chat-provider-item${item.name === selected ? " selected" : ""}`}
              onClick={() => setSelected(item.name)}
            >
              <span className="chat-provider-avatar">
                {item.skinSet ? (
                  <img src={`api/accounts/${encodeURIComponent(item.name)}/skin`} alt="" />
                ) : (
                  initial(item.label || item.name)
                )}
              </span>
              <span className="chat-provider-text">
                <span className="chat-provider-name">{item.label || item.name}</span>
                <span className="chat-provider-sub">
                  {item.vendor} · {item.model ?? item.models?.[0] ?? "未设模型"}
                </span>
              </span>
              <span
                className={`chat-provider-dot${item.model || item.models?.length ? " ok" : " warn"}`}
                title={item.model || item.models?.length ? "有可用模型" : "品牌注入前必须先拉取模型"}
              />
            </button>
          ))}
          {visibleAccounts.length === 0 && <div className="chat-provider-empty">没有匹配的账户。</div>}
        </div>
        {onClose && (
          <button className="btn btn-text dim" style={{ alignSelf: "flex-start" }} onClick={onClose}>
            关闭
          </button>
        )}
      </aside>

      <section className="chat-provider-detail">
        {!account ? (
          <div className="chat-provider-detail-empty">
            <span className="chat-provider-empty-icon"><KeyIcon size={30} /></span>
            <h2>还没有账户</h2>
            <p>添加一个供应商账户；品牌实例注入会用它生成对应工具的环境变量。</p>
            <button className="btn btn-raised ripple-host" onClick={openAdd}>添加账户</button>
          </div>
        ) : (
          <>
            <header className="chat-provider-head">
              <span className="chat-provider-avatar large">{initial(account.label || account.name)}</span>
              <div className="chat-provider-head-text">
                <h2>{account.label || account.name}</h2>
                <p>
                  {account.vendor}
                  {account.endpoint ? ` · ${account.endpoint}` : ""}
                  {account.maskedKey ? ` · ${account.maskedKey}` : ""}
                </p>
              </div>
              <span className="spacer" />
              <button className="btn btn-text danger" onClick={() => setDeleteTarget(account)}>
                <DeleteIcon size={14} />
                删除
              </button>
            </header>

            <div className="chat-settings-card">
              <div className="chat-settings-card-title">连接</div>
              <div className="chat-settings-form-grid account-connect-grid">
                <label className="form-row">
                  <span className="form-label">显示名称</span>
                  <input
                    className="input"
                    value={form.label}
                    onChange={(event) => setForm((current) => ({ ...current, label: event.target.value }))}
                  />
                </label>
                <label className="form-row">
                  <span className="form-label">API 密钥（留空保持不变）</span>
                  <input
                    className="input"
                    type="password"
                    autoComplete="new-password"
                    data-1p-ignore="true"
                    data-lpignore="true"
                    placeholder={account.maskedKey || "sk-…"}
                    value={form.apiKey}
                    onChange={(event) => setForm((current) => ({ ...current, apiKey: event.target.value }))}
                  />
                </label>
                <label className="form-row">
                  <span className="form-label">默认模型</span>
                  <input
                    className="input"
                    placeholder="品牌实例注入必填"
                    value={form.model}
                    onChange={(event) => setForm((current) => ({ ...current, model: event.target.value }))}
                  />
                </label>
              </div>
              <div className="chat-provider-actions">
                <button className="btn btn-raised" disabled={busy} onClick={() => void save()}>
                  {busy ? "保存中…" : "保存"}
                </button>
                <button className="btn btn-outline" disabled={busy} onClick={() => void fetchModels()}>
                  <RefreshIcon size={14} />
                  拉取模型
                </button>
              </div>
              {probe && (
                <div className={`chat-probe ${probe.ok ? "good" : "bad"}`}>
                  <div>
                    {probe.ok ? <CheckCircleIcon size={14} /> : <ErrorIcon size={14} />}
                    <span>{probe.text}</span>
                  </div>
                </div>
              )}
            </div>

            <div className="chat-settings-card chat-model-card">
              <div className="chat-settings-card-title">
                模型 <span className="chat-count">{models.length}</span>
              </div>
              <div className="hint" style={{ margin: 0 }}>
                上下文上限按内置模型表 → models.dev 自动判断；判断不对时点模型右侧的「能力」手动改（手动值覆盖自动判断，聊天与应急 Agent 共用）。
              </div>
              <ReasoningBatchControl
                accountName={account.name}
                onFinished={() => { void refreshCaps(account.name); }}
              />
              <label className="chat-search compact">
                <SearchIcon size={14} />
                <input
                  type="search"
                  autoComplete="off"
                  name="model-search"
                  data-1p-ignore="true"
                  data-lpignore="true"
                  value={modelQuery}
                  placeholder="搜索模型"
                  onChange={(event) => setModelQuery(event.target.value)}
                />
              </label>
              <div className="chat-model-list">
                {visibleModels.map((id) => {
                  const isDefault = id === form.model;
                  const caps = capsMap[id];
                  return (
                    <div className={`chat-model-row${isDefault ? " default" : ""}`} key={id}>
                      <button
                        className={`chat-model-star${isDefault ? " active" : ""}`}
                        title={isDefault ? "当前默认模型" : "设为默认模型"}
                        onClick={() => void chooseModel(id)}
                      >
                        <StarIcon size={15} />
                      </button>
                      <span className="chat-model-id" title={id} onClick={() => void chooseModel(id)}>
                        {id}
                      </span>
                      {caps?.reasoningHealth?.stale && (
                        <span
                          className="chat-reasoning-stale"
                          title={`最近 ${caps.reasoningHealth.misses} 次要求思考却收到 0 字思考——探测声明可能过期，建议重新探测`}
                        >
                          思考失效
                        </span>
                      )}
                      {caps && (
                        <span
                          className="chat-model-context"
                          title={`上下文 ${caps.maxContext} tokens · 输出 ${caps.maxOutput} · 来源 ${caps.source}`}
                        >
                          {formatContext(caps.maxContext)}
                        </span>
                      )}
                      <button
                        className="btn btn-text"
                        title="手动改上下文上限 / 模型能力"
                        onClick={(event) => {
                          event.stopPropagation();
                          void openCapability(id);
                        }}
                      >
                        能力
                      </button>
                    </div>
                  );
                })}
                {visibleModels.length === 0 && (
                  <div className="chat-provider-empty">
                    {models.length === 0 ? "点「拉取模型」读取该端点提供的模型。" : "没有匹配的模型。"}
                  </div>
                )}
              </div>
            </div>
          </>
        )}
      </section>

      <Dialog open={addOpen} title="添加账户" onClose={() => setAddOpen(false)} wide>
        <div style={{ display: "grid", gap: 10, maxHeight: "60vh", overflow: "auto" }}>
          <label className="chat-search compact">
            <SearchIcon size={14} />
            <input
              type="search"
              autoComplete="off"
              name="provider-search"
              data-1p-ignore="true"
              data-lpignore="true"
              value={providerQuery}
              placeholder="搜索供应商"
              onChange={(event) => setProviderQuery(event.target.value)}
            />
          </label>
          <div className="account-provider-picker">
            <button
              type="button"
              className={`account-provider-option${picked === CUSTOM_VENDOR ? " selected" : ""}`}
              onClick={() => pickProvider(CUSTOM_VENDOR)}
            >
              <span className="account-provider-main">
                <span className="account-provider-name">自定义端点</span>
                <span className="account-provider-id">手填厂商名或 Endpoint</span>
              </span>
              <span className="account-provider-meta">自定义</span>
            </button>
            {preferredProviders.length > 0 && (
              <div className="account-provider-group">推荐</div>
            )}
            {preferredProviders.map(providerRow)}
            {otherProviders.length > 0 && (
              <div className="account-provider-group">全部供应商</div>
            )}
            {otherProviders.map(providerRow)}
            {visibleProviders.length === 0 && (
              <div className="account-provider-empty">没有匹配的供应商。</div>
            )}
          </div>
          <div className="account-provider-selected">
            {picked === CUSTOM_VENDOR
              ? "已选：自定义端点"
              : picked
                ? `已选：${picked.name}（${picked.id}）${picked.endpoint ? ` · ${picked.endpoint}` : ""}`
                : "先选择一个供应商，或使用自定义端点。"}
          </div>
          <div className="chat-settings-form-grid">
            <label className="form-row">
              <span className="form-label">API Key</span>
              <input
                className="input"
                type="password"
                autoComplete="new-password"
                data-1p-ignore="true"
                data-lpignore="true"
                value={addForm.apiKey}
                onChange={(event) => setAddForm((current) => ({ ...current, apiKey: event.target.value }))}
              />
            </label>
            <label className="form-row">
              <span className="form-label">显示名称（可选）</span>
              <input
                className="input"
                value={addForm.label}
                onChange={(event) => setAddForm((current) => ({ ...current, label: event.target.value }))}
              />
            </label>
            <label className="form-row">
              <span className="form-label">默认模型（品牌注入必填）</span>
              <input
                className="input"
                value={addForm.model}
                onChange={(event) => setAddForm((current) => ({ ...current, model: event.target.value }))}
              />
            </label>
            {(picked === null || picked === CUSTOM_VENDOR || !picked.endpoint) && (
              <label className="form-row">
                <span className="form-label">Endpoint</span>
                <input
                  className="input"
                  placeholder="https://gateway.example.com/v1"
                  value={addForm.endpoint}
                  onChange={(event) => setAddForm((current) => ({ ...current, endpoint: event.target.value }))}
                />
              </label>
            )}
            {(picked === null || picked === CUSTOM_VENDOR) && (
              <label className="form-row">
                <span className="form-label">供应商名（可选）</span>
                <input
                  className="input"
                  placeholder="例如 my-gateway"
                  value={addForm.vendor}
                  onChange={(event) => setAddForm((current) => ({ ...current, vendor: event.target.value }))}
                />
              </label>
            )}
          </div>
          {addWarn && <div className="hint warn" style={{ margin: 0 }}>{addWarn}</div>}
          <div className="dialog-actions">
            <button className="btn btn-text dim" onClick={() => setAddOpen(false)}>取消</button>
            <button className="btn btn-raised" disabled={addBusy} onClick={() => void create()}>
              {addBusy ? "添加中…" : "添加并验证"}
            </button>
          </div>
        </div>
      </Dialog>

      <ModelCapabilityDialog
        open={capTarget !== null}
        accountName={account?.name ?? ""}
        modelId={capTarget ?? ""}
        caps={capTarget ? capsMap[capTarget] ?? null : null}
        loading={capLoading}
        onClose={() => setCapTarget(null)}
        onSaved={(modelId, caps) => setCapsMap((prev) => ({ ...prev, [modelId]: caps }))}
      />

      <ConfirmDialog
        open={deleteTarget !== null}
        title="删除账户"
        message={deleteTarget ? `删除「${deleteTarget.label || deleteTarget.name}」？绑定了它的实例会失去注入内容。` : ""}
        danger
        busy={deleteBusy}
        onConfirm={() => void remove()}
        onCancel={() => setDeleteTarget(null)}
      />
    </div>
  );
}
