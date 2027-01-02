import { useEffect, useState } from "react";
import { api } from "../api";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import type { CreateAccountBody, ModelProvider } from "../types";
import { errMsg } from "../utils";
import { toast } from "../store";
import { Dialog } from "./Dialog";
import { SearchIcon } from "./icons";

type PickedProvider = ModelProvider | "custom";

/**
 * 面板统一的「新增 API 账户」弹窗：聊天设置「添加模型服务」与账户管理页「添加账户」共用同一套两步流程。
 * 第 1 步选供应商（目录快照/刷新 + 内置/models.dev 分组卡片 + 自定义服务）；
 * 第 2 步填密钥与模型信息（底部固定按钮，可一键更换供应商）。
 */
export function AddProviderAccountDialog({
  open,
  onClose,
  onCreated,
}: {
  open: boolean;
  onClose: () => void;
  /** 保存成功后回调（可刷新账户列表并选中新账户）；验证未通过但已保存时也会回调以刷新列表，弹窗保留显示警告。 */
  onCreated?: (name: string) => void | Promise<void>;
}) {
  const [providers, setProviders] = useState<ModelProvider[]>([]);
  const [query, setQuery] = useState("");
  const [picked, setPicked] = useState<PickedProvider | null>(null);
  const [form, setForm] = useState({ vendor: "", endpoint: "", apiKey: "", label: "", model: "" });
  const [busy, setBusy] = useState(false);
  const [warn, setWarn] = useState<string | null>(null);
  const [directory, setDirectory] = useState<{ fetchedAt: number | null; source: string } | null>(null);
  const [refreshing, setRefreshing] = useState(false);

  const run = async <T,>(action: () => Promise<T>): Promise<T> => {
    try {
      return await action();
    } catch (error) {
      if (isElevationRequired(error) && (await requestDeveloperPassword())) return action();
      throw error;
    }
  };

  const loadProviders = async (refresh: boolean) => {
    if (refresh) setRefreshing(true);
    try {
      const result = await run(() => api.modelProviders(refresh));
      setProviders(result.providers);
      setDirectory({ fetchedAt: result.fetchedAt, source: result.source });
    } catch (error) {
      if (!refresh) {
        setProviders([]);
        setDirectory(null);
      } else {
        toast("error", `刷新模型目录失败：${errMsg(error)}`);
      }
    } finally {
      if (refresh) setRefreshing(false);
    }
  };

  useEffect(() => {
    if (!open) return;
    setPicked(null);
    setQuery("");
    setWarn(null);
    setForm({ vendor: "", endpoint: "", apiKey: "", label: "", model: "" });
    void loadProviders(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  const visible = providers.filter((provider) => {
    const text = `${provider.name} ${provider.id} ${provider.endpoint ?? ""}`.toLowerCase();
    return !query.trim() || text.includes(query.trim().toLowerCase());
  });

  const pick = (provider: PickedProvider) => {
    setPicked(provider);
    setWarn(null);
    if (provider === "custom") {
      setForm((current) => ({ ...current, vendor: "", endpoint: "" }));
    } else {
      setForm((current) => ({
        ...current,
        vendor: provider.id,
        endpoint: provider.endpoint ?? "",
        label: current.label || provider.name,
      }));
    }
  };

  const create = async () => {
    if (!picked || busy) return;
    if (!form.apiKey.trim()) {
      toast("error", "请填写 API Key");
      return;
    }
    const body: CreateAccountBody = { apiKey: form.apiKey.trim() };
    if (picked === "custom") {
      if (!form.vendor.trim() && !form.endpoint.trim()) {
        toast("error", "自定义服务需要名称或 API 地址");
        return;
      }
      if (form.vendor.trim()) body.vendor = form.vendor.trim();
      if (form.endpoint.trim()) body.endpoint = form.endpoint.trim();
    } else {
      body.vendor = picked.id;
      if (!picked.known) {
        if (!form.endpoint.trim()) {
          toast("error", "这个供应商需要 API 地址");
          return;
        }
        body.endpoint = form.endpoint.trim();
        if (picked.protocol) body.protocol = picked.protocol;
      }
    }
    if (form.label.trim()) body.label = form.label.trim();
    if (form.model.trim()) body.model = form.model.trim();

    setBusy(true);
    setWarn(null);
    try {
      const result = await run(() => api.createAccount(body));
      if (result.verified === false) {
        const message = result.verifyError || "现场验证失败（账户已保存）";
        setWarn(message);
        toast("info", `已保存，但现场验证失败：${message}`);
        await onCreated?.(result.account.name);
      } else {
        toast("success", `已添加「${result.account.label || result.account.name}」`);
        await onCreated?.(result.account.name);
        onClose();
      }
    } catch (error) {
      toast("error", `添加失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Dialog
      open={open}
      title={picked ? "添加账户" : "选择供应商"}
      onClose={busy ? undefined : onClose}
      closeOnBackdrop={!busy}
      wide
      footer={
        picked ? (
          <>
            <button className="btn btn-text dim" disabled={busy} onClick={onClose}>取消</button>
            <button className="btn btn-text" disabled={busy || !form.apiKey.trim()} onClick={() => void create()}>
              {busy ? "验证并保存中…" : "添加"}
            </button>
          </>
        ) : undefined
      }
    >
      {!picked ? (
        <>
          <label className="chat-search">
            <SearchIcon size={14} />
            <input autoFocus value={query} placeholder="搜索供应商（名称 / id / 端点）" onChange={(event) => setQuery(event.target.value)} />
          </label>
          <div className="chat-directory-note">
            {directory?.fetchedAt
              ? `模型目录：${new Date(directory.fetchedAt).toLocaleDateString()} 的快照（${directory.source}），卡片上的模型数只是参考，实际以「拉取模型」为准`
              : "模型目录暂时没有拉到，正在用内置供应商表（卡片上的模型数为空）"}
            <button className="btn btn-text" disabled={refreshing} onClick={() => void loadProviders(true)}>
              {refreshing ? "刷新中…" : "刷新目录"}
            </button>
          </div>
          <div className="chat-provider-grid">
            {([
              // 内置表在前：端点与协议是面板写死并验过的；models.dev 那批是目录快照。
              { title: "内置供应商（端点已验证）", items: visible.filter((item) => item.known) },
              { title: "models.dev 目录", items: visible.filter((item) => !item.known) },
            ]).map((group) => group.items.length === 0 ? null : (
              <div className="chat-provider-group" key={group.title}>
                <div className="chat-provider-group-head">{group.title}</div>
                {group.items.map((provider) => (
                  <button
                    type="button"
                    key={provider.id}
                    className="chat-provider-choice"
                    disabled={provider.protocol === null}
                    onClick={() => pick(provider)}
                  >
                    <span className="chat-provider-avatar">{provider.name.slice(0, 1).toUpperCase()}</span>
                    <span className="chat-provider-choice-text">
                      <span>{provider.name}</span>
                      <span>
                        {provider.protocol === null ? "协议不支持"
                          : `${provider.modelCount > 0 ? `${provider.modelCount} 个模型 · ` : ""}${provider.endpoint ?? "需填写端点"}`}
                      </span>
                    </span>
                    {/* 订阅与按量的 key 不通用，选错就是 401 或不抵扣额度——必须一眼看得见 */}
                    {provider.kind === "plan" && <span className="tag">订阅</span>}
                    {provider.kind === "payg" && <span className="tag plain">按量</span>}
                  </button>
                ))}
              </div>
            ))}
            {visible.length === 0 && (
              <div className="hint" style={{ margin: "6px 2px" }}>没有匹配的供应商，可清空搜索或选下方「自定义服务」。</div>
            )}
            <button type="button" className="chat-provider-choice" onClick={() => pick("custom")}>
              <span className="chat-provider-avatar">+</span>
              <span className="chat-provider-choice-text">
                <span>自定义服务</span>
                <span>任意 OpenAI / Anthropic 兼容接口</span>
              </span>
            </button>
          </div>
        </>
      ) : (
        <>
          <div className="chat-provider-picked">
            <span className="chat-provider-avatar">{picked === "custom" ? "+" : picked.name.slice(0, 1).toUpperCase()}</span>
            <span>{picked === "custom" ? "自定义服务" : picked.name}</span>
            <button type="button" className="btn btn-text" disabled={busy} onClick={() => { setPicked(null); setWarn(null); }}>更换</button>
          </div>
          <div className="chat-settings-form-grid">
            {picked === "custom" ? (
              <label className="form-row">
                <span className="form-label">名称</span>
                <input className="input" value={form.vendor} placeholder="my-ollama" onChange={(event) => setForm((current) => ({ ...current, vendor: event.target.value }))} />
              </label>
            ) : null}
            <label className="form-row">
              <span className="form-label">显示名称</span>
              <input className="input" value={form.label} placeholder="例如 阿里云百炼" onChange={(event) => setForm((current) => ({ ...current, label: event.target.value }))} />
            </label>
            <label className="form-row">
              <span className="form-label">API 地址</span>
              <input className="input" value={form.endpoint} placeholder="https://api.example.com/v1" onChange={(event) => setForm((current) => ({ ...current, endpoint: event.target.value }))} />
            </label>
            <label className="form-row">
              <span className="form-label">API Key</span>
              <input className="input" type="password" value={form.apiKey} placeholder="sk-…" onChange={(event) => setForm((current) => ({ ...current, apiKey: event.target.value }))} autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" />
            </label>
            <label className="form-row">
              <span className="form-label">默认模型（可选）</span>
              <input className="input" value={form.model} placeholder="可留空，之后在模型列表里选" onChange={(event) => setForm((current) => ({ ...current, model: event.target.value }))} />
            </label>
          </div>
          <div className="hint">保存时面板会现场验证一次 Key；品牌实例注入需要账户设有默认模型，可稍后拉取模型列表再设。</div>
          {warn && <div className="hint warn" style={{ marginTop: 6 }}>{warn}</div>}
        </>
      )}
    </Dialog>
  );
}

