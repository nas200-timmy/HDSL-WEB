import { useEffect, useState } from "react";
import { api } from "../../api";
import { Button, Card, Dialog, Empty, Field, Input, Select, Table, Td, useToast } from "../../components/ui";

interface LlmProfileItem {
  id: string;
  label: string;
  defaultModel: string;
  configured: boolean;
  baseUrl?: string;
  model?: string;
  keyTail?: string;
}

interface MediaModel {
  id: string;
  version: string;
  unitCents: number;
  unit: string;
  supportsChinesePrompt: boolean;
  chineseTextRender: boolean;
  deprecatedAt?: string;
}

interface MediaProviderItem {
  id: string;
  configured: boolean;
  capabilities: string[];
  models: MediaModel[];
}

interface ModelsInfo {
  llm: { defaultProfile: string; profiles: LlmProfileItem[] };
  media: {
    defaults: Record<string, { provider: string; model: string }>;
    providers: MediaProviderItem[];
  };
}

const CAP_LABEL: Record<string, string> = {
  T2I: "文生图",
  I2I: "图生图",
  INPAINT: "局部重绘",
  OUTPAINT: "扩图",
  MATTING: "抠图",
  ERASE: "消除",
  RELIGHT: "重打光",
  UPSCALE: "放大",
  T2V: "文生视频",
  I2V: "图生视频",
  FLF2V: "首尾帧",
  V2V: "视频改视频",
  TTS: "配音",
  MUSIC: "配乐",
  SFX: "音效",
  A2V: "音频驱动",
};

const fmtCents = (cents: number) => `¥${(cents / 100).toFixed(2)}`;

/** 供应商中文名（面板/文档里的叫法）。 */
export const PROVIDER_LABEL: Record<string, string> = {
  placeholder: "内置演示",
  siliconflow: "硅基流动",
  fal: "fal.ai",
  "wan-cli": "万相 CLI",
  bailian: "阿里云百炼",
  comfyui: "ComfyUI",
};

export const providerLabel = (id: string) => PROVIDER_LABEL[id] ?? id;

/** ModelSpec 没有逐模型能力：按 id 名称推断，避免「文生图」里混进视频模型。 */
export function modelSupports(capability: string, modelId: string): boolean {
  const id = modelId.toLowerCase();
  const video = /t2v|i2v|flf|frame|video|kling|hailuo|seedance/.test(id);
  const audio = /tts|music|sfx|audio/.test(id);
  const inpaint = /inpaint/.test(id);
  switch (capability) {
    case "T2I":
      return !video && !audio && !inpaint;
    case "T2V":
    case "I2V":
    case "V2V":
      return video;
    case "FLF2V":
      return /flf|frame/.test(id);
    case "TTS":
    case "MUSIC":
    case "SFX":
    case "A2V":
      return audio;
    case "INPAINT":
      return inpaint;
    default:
      return true;
  }
}

const UNIT_LABEL: Record<string, string> = {
  image: "张",
  second: "秒",
  call: "次",
  video: "段",
  megapixel: "百万像素",
};

// 模型管理：语言模型 + 媒体模型一张目录，默认模型持久化（docs/studio.md §4.1）。
export default function Models() {
  const toast = useToast();
  const [info, setInfo] = useState<ModelsInfo | null>(null);
  const [tab, setTab] = useState<"llm" | "media">("llm");

  const load = () =>
    api
      .get<ModelsInfo>("models")
      .then(setInfo)
      .catch(() => setInfo(null));
  useEffect(() => {
    void load();
  }, []);

  const setLlmDefault = async (profile: string) => {
    try {
      await api.post("models/defaults", { llm: profile });
      toast("ok", "默认语言模型已切换");
      load();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "保存失败");
    }
  };

  const setMediaDefault = async (cap: string, provider: string, model: string) => {
    try {
      await api.post("models/defaults", { media: { [cap]: { provider, model } } });
      toast("ok", `默认${CAP_LABEL[cap] ?? cap}模型已切换`);
      load();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "保存失败");
    }
  };

  if (!info) return <div className="loading-block fill" />;

  const llmConfigured = info.llm.profiles.filter((p) => p.configured).length;
  const mediaConfigured = info.media.providers.filter((p) => p.configured).length;
  const mediaModels = info.media.providers.reduce((n, p) => n + p.models.length, 0);
  const CAP_ORDER = ["T2I", "T2V", "I2V", "FLF2V", "INPAINT", "OUTPAINT", "I2I", "UPSCALE", "TTS", "MUSIC", "SFX", "A2V"];
  const caps = [...new Set(info.media.providers.flatMap((p) => p.capabilities))]
    .filter((c) => info.media.providers.some((p) => p.capabilities.includes(c) && p.models.length > 0))
    .sort((a, b) => {
      const ia = CAP_ORDER.indexOf(a);
      const ib = CAP_ORDER.indexOf(b);
      return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib);
    });

  return (
    <div className="stack-lg">
      <Card title="模型概览">
        <div className="row-wrap">
          <span className="mono text-sm">
            语言模型 <span className="price">{llmConfigured}</span>/{info.llm.profiles.length}
          </span>
          <span className="dim">·</span>
          <span className="mono text-sm">
            媒体供应商 <span className="price">{mediaConfigured}</span>/{info.media.providers.length}
          </span>
          <span className="dim">·</span>
          <span className="mono text-sm">
            媒体模型 <span className="price">{mediaModels}</span> 个
          </span>
          <span className="spacer" />
          <span className="dim text-xs">
            默认：
            {info.llm.defaultProfile
              ? info.llm.profiles.find((p) => p.id === info.llm.defaultProfile)?.label ??
                info.llm.defaultProfile
              : "未设"}
            {info.media.defaults.T2I ? ` · 图 ${info.media.defaults.T2I.model}` : ""}
            {info.media.defaults.T2V ? ` · 视频 ${info.media.defaults.T2V.model}` : ""}
          </span>
        </div>
        <div className="row">
          <Button
            size="sm"
            variant={tab === "llm" ? "primary" : "ghost"}
            onClick={() => setTab("llm")}
          >
            语言模型
          </Button>
          <Button
            size="sm"
            variant={tab === "media" ? "primary" : "ghost"}
            onClick={() => setTab("media")}
          >
            图像与视频
          </Button>
        </div>
      </Card>

      {tab === "llm" ? (
        <LlmTab info={info} onDefault={setLlmDefault} onChanged={load} />
      ) : (
        <MediaTab info={info} caps={caps} onDefault={setMediaDefault} onChanged={load} />
      )}
    </div>
  );
}

interface LlmServiceInfo {
  id: string;
  label: string;
  builtin: boolean;
  baseUrl: string;
  protocol: string;
  modelsPath: string;
  chatPath: string;
  configured: boolean;
  model: string;
  keyTail: string;
}



// 语言模型 = 模型服务列表 + 详情（对标面板「模型服务」：协议/地址/paths/
// 测试连接/拉取模型/默认模型）。内置三家是预设，自定义走 llm_service 表。
function LlmTab({
  info,
  onDefault,
  onChanged,
}: {
  info: ModelsInfo;
  onDefault: (profile: string) => void;
  onChanged: () => void;
}) {
  const toast = useToast();
  const [services, setServices] = useState<LlmServiceInfo[]>([]);
  const [selected, setSelected] = useState<string | null>(null);
  const [addOpen, setAddOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [pulled, setPulled] = useState<string[]>([]);
  const [form, setForm] = useState({
    label: "",
    baseUrl: "",
    key: "",
    model: "",
    modelsPath: "/models",
    chatPath: "/chat/completions",
  });

  const load = () =>
    api
      .get<LlmServiceInfo[]>("llm/services")
      .then((ss) => {
        setServices(ss);
        setSelected((cur) => cur ?? ss[0]?.id ?? null);
      })
      .catch(() => {});

  useEffect(() => {
    void load();
  }, []);

  const svc = services.find((s) => s.id === selected) ?? null;
  const defaultId = info.llm.defaultProfile || services.find((s) => s.configured)?.id || "";

  useEffect(() => {
    if (!svc) return;
    setForm({
      label: svc.label,
      baseUrl: svc.baseUrl,
      key: "",
      model: svc.model,
      modelsPath: svc.modelsPath,
      chatPath: svc.chatPath,
    });
    setPulled([]);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [svc?.id]);

  const save = async () => {
    if (!svc) return;
    setBusy(true);
    try {
      if (svc.builtin) {
        // 内置服务仍存在 provider_key：填了 key 就存 key，没填就只改模型/地址。
        if (form.key.trim()) {
          await api.post("llm/keys", {
            profile: svc.id,
            key: form.key,
            baseUrl: form.baseUrl || undefined,
            model: form.model || undefined,
          });
        } else {
          await api.post("llm/model", {
            profile: svc.id,
            model: form.model,
            baseUrl: form.baseUrl || undefined,
          });
        }
      } else {
        await api.post("llm/services", { id: svc.id, ...form });
      }
      setForm((f) => ({ ...f, key: "" }));
      toast("ok", "已保存");
      load();
      onChanged();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "保存失败");
    } finally {
      setBusy(false);
    }
  };

  const test = async () => {
    if (!svc) return;
    setBusy(true);
    try {
      const r = await api.post<{ latencyMs: number; reply: string }>("llm/services/test", {
        id: svc.id,
      });
      toast("ok", `连接正常 · ${r.latencyMs}ms · 「${r.reply}」`);
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "测试失败");
    } finally {
      setBusy(false);
    }
  };

  const pull = async () => {
    if (!svc) return;
    setBusy(true);
    try {
      const r = await api.post<{ models: string[] }>("llm/services/models", { id: svc.id });
      setPulled(r.models);
      toast("ok", `拉到 ${r.models.length} 个模型`);
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "拉取失败");
    } finally {
      setBusy(false);
    }
  };

  const remove = async () => {
    if (!svc || svc.builtin) return;
    setBusy(true);
    try {
      await api.post("llm/services/delete", { id: svc.id });
      setSelected(null);
      toast("info", "服务已删除");
      load();
      onChanged();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "删除失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="stack-lg">
      <Card
        title="模型服务（agent 的编排层）"
        desc="内置三家是预设；也可以添加任意 OpenAI 兼容服务。key 落盘加密，接口只回显尾号。"
        actions={
          <Button size="sm" variant="primary" onClick={() => setAddOpen(true)}>
            添加模型服务
          </Button>
        }
      >
        <div className="llm-services">
          <div className="llm-service-list">
            {services.map((s) => (
              <button
                key={s.id}
                type="button"
                className={`llm-service-item${s.id === selected ? " is-active" : ""}`}
                onClick={() => setSelected(s.id)}
              >
                <span className="llm-service-avatar">{(s.label || s.id).slice(0, 1).toUpperCase()}</span>
                <span className="stack" style={{ gap: 0 }}>
                  <span>{s.label}</span>
                  <span className="mono text-xs dim">{s.configured ? s.model : "未配置"}</span>
                </span>
                <span className={`llm-service-dot${s.configured ? "" : " off"}`} />
              </button>
            ))}
          </div>

          <div className="stack">
            {!svc ? (
              <Empty>选择或添加一个模型服务。</Empty>
            ) : (
              <>
                <div className="row">
                  <span className="weight-500">{svc.label}</span>
                  <span className="mono dim text-xs">
                    {svc.builtin ? "内置" : "自定义"} · {svc.protocol}
                  </span>
                  <span className="spacer" />
                  {svc.id === defaultId && svc.configured && (
                    <span className="text-ok text-xs">默认</span>
                  )}
                  {svc.configured && svc.id !== defaultId && (
                    <Button size="sm" variant="ghost" onClick={() => onDefault(svc.id)}>
                      设为默认
                    </Button>
                  )}
                </div>
                <div className="stack">
                  <div className="row">
                    <Field label="显示名称">
                      <Input value={form.label} onChange={(e) => setForm({ ...form, label: e.target.value })} />
                    </Field>
                    <Field label="API 密钥" hint={svc.configured ? `已存 …${svc.keyTail}` : "未配置"}>
                      <Input
                        type="password"
                        autoComplete="new-password"
                        placeholder={svc.configured ? "留空保持" : "sk-…"}
                        value={form.key}
                        onChange={(e) => setForm({ ...form, key: e.target.value })}
                      />
                    </Field>
                  </div>
                  <div className="row">
                    <Field label="API 地址">
                      <Input
                        value={form.baseUrl}
                        onChange={(e) => setForm({ ...form, baseUrl: e.target.value })}
                      />
                    </Field>
                    <Field label="默认模型">
                      <Input
                        value={form.model}
                        onChange={(e) => setForm({ ...form, model: e.target.value })}
                      />
                    </Field>
                  </div>
                  <div className="row">
                    <Field label="models path">
                      <Input
                        value={form.modelsPath}
                        onChange={(e) => setForm({ ...form, modelsPath: e.target.value })}
                      />
                    </Field>
                    <Field label="chat path">
                      <Input
                        value={form.chatPath}
                        onChange={(e) => setForm({ ...form, chatPath: e.target.value })}
                      />
                    </Field>
                  </div>
                  <div className="row-wrap">
                    <Button variant="primary" size="sm" busy={busy} onClick={save}>
                      保存
                    </Button>
                    <Button size="sm" busy={busy} onClick={test} disabled={!svc.configured}>
                      测试连接
                    </Button>
                    <Button size="sm" busy={busy} onClick={pull} disabled={!svc.configured}>
                      拉取模型
                    </Button>
                    {!svc.builtin && (
                      <Button variant="danger" size="sm" busy={busy} onClick={remove}>
                        删除服务
                      </Button>
                    )}
                  </div>
                </div>
                <div>
                  <div className="row-between">
                    <span className="dim text-xs">模型{pulled.length > 0 ? `（${pulled.length}）` : ""}</span>
                    {pulled.length === 0 && svc.configured && (
                      <span className="dim text-xs">点「拉取模型」从服务端取列表</span>
                    )}
                  </div>
                  <div className="llm-models">
                    {pulled.map((m) => (
                      <div
                        key={m}
                        className={`llm-model-row${m === form.model ? " is-default" : ""}`}
                        onClick={() => setForm({ ...form, model: m })}
                        title="点击设为默认模型"
                      >
                        <span>{m === form.model ? "★" : "☆"}</span>
                        <span>{m}</span>
                      </div>
                    ))}
                  </div>
                </div>
              </>
            )}
          </div>
        </div>
      </Card>

      {addOpen && (
        <AddServiceDialog
          onClose={() => setAddOpen(false)}
          onCreated={() => {
            setAddOpen(false);
            load();
            onChanged();
          }}
        />
      )}
    </div>
  );
}

interface CatalogProvider {
  id: string;
  name: string;
  api: string;
  doc?: string;
  modelCount: number;
}

interface CatalogModel {
  id: string;
  name: string;
  reasoning?: boolean;
  toolCall?: boolean;
  attachment?: boolean;
  context?: number;
}

// 添加模型服务：models.dev 供应商目录（搜索 + 内置模型数），选中即带出
// 地址与默认模型；也可以完全自定义端点。
function AddServiceDialog({ onClose, onCreated }: { onClose: () => void; onCreated: () => void }) {
  const toast = useToast();
  const [catalog, setCatalog] = useState<CatalogProvider[] | null>(null);
  const [query, setQuery] = useState("");
  const [picked, setPicked] = useState<CatalogProvider | null>(null);
  const [models, setModels] = useState<CatalogModel[]>([]);
  const [form, setForm] = useState({ label: "", baseUrl: "", key: "", model: "" });
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    api
      .get<{ providers: CatalogProvider[] }>("llm/catalog")
      .then((r) => setCatalog(r.providers))
      .catch(() => setCatalog([]));
  }, []);

  const pick = async (p: CatalogProvider) => {
    setPicked(p);
    setForm({ label: p.name, baseUrl: p.api || "", key: form.key, model: "" });
    setModels([]);
    try {
      const detail = await api.get<{ models: CatalogModel[] }>(
        `llm/catalog/${encodeURIComponent(p.id)}`
      );
      const list = detail.models ?? [];
      setModels(list);
      if (list.length > 0) setForm((f) => ({ ...f, model: list[0].id }));
    } catch {
      setModels([]);
    }
  };

  const useCustom = () => {
    setPicked(null);
    setModels([]);
    setForm({ label: "", baseUrl: "", key: form.key, model: "" });
  };

  const create = async () => {
    setBusy(true);
    try {
      await api.post("llm/services", { ...form });
      toast("ok", "模型服务已添加");
      onCreated();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "添加失败");
    } finally {
      setBusy(false);
    }
  };

  const visible = (catalog ?? []).filter((p) => {
    const q = query.trim().toLowerCase();
    return !q || p.name.toLowerCase().includes(q) || p.id.toLowerCase().includes(q);
  });

  const selectedModel = models.find((m) => m.id === form.model);

  return (
    <Dialog
      title="添加模型服务"
      onClose={onClose}
      actions={
        <>
          <Button variant="ghost" onClick={onClose}>
            取消
          </Button>
          <Button
            variant="primary"
            busy={busy}
            onClick={create}
            disabled={!form.label.trim() || !form.baseUrl.trim() || !form.key.trim() || !form.model.trim()}
          >
            添加
          </Button>
        </>
      }
    >
      <div className="stack">
        <div className="row">
          <Input
            placeholder="搜索供应商（models.dev）"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            className="flex-1"
          />
          <Button size="sm" variant="ghost" onClick={useCustom}>
            自定义端点
          </Button>
        </div>
        <div className="catalog-list">
          {catalog === null ? (
            <div className="dim text-xs" style={{ padding: 8 }}>正在拉取供应商目录…</div>
          ) : visible.length === 0 ? (
            <div className="dim text-xs" style={{ padding: 8 }}>没有匹配的供应商，可直接自定义端点。</div>
          ) : (
            visible.map((p) => (
              <button
                key={p.id}
                type="button"
                className={`catalog-row${picked?.id === p.id ? " is-active" : ""}`}
                onClick={() => void pick(p)}
              >
                <span className="catalog-name">{p.name}</span>
                <span className="mono dim text-xs">{p.id}</span>
                <span className="spacer" />
                <span className="dim text-xs">
                  {p.modelCount > 0 ? `${p.modelCount} 模型` : "目录无模型"}
                </span>
              </button>
            ))
          )}
        </div>
        <div className="row">
          <Field label="显示名称">
            <Input value={form.label} onChange={(e) => setForm({ ...form, label: e.target.value })} />
          </Field>
          <Field label="API 密钥" hint="只进不出">
            <Input
              type="password"
              value={form.key}
              onChange={(e) => setForm({ ...form, key: e.target.value })}
            />
          </Field>
        </div>
        <div className="row">
          <Field label="API 地址">
            <Input
              value={form.baseUrl}
              placeholder="https://gateway.example.com/v1"
              onChange={(e) => setForm({ ...form, baseUrl: e.target.value })}
            />
          </Field>
          <Field label="默认模型">
            {models.length > 0 ? (
              <Select value={form.model} onChange={(e) => setForm({ ...form, model: e.target.value })}>
                {models.map((m) => (
                  <option key={m.id} value={m.id}>
                    {m.id}
                  </option>
                ))}
              </Select>
            ) : (
              <Input value={form.model} onChange={(e) => setForm({ ...form, model: e.target.value })} />
            )}
          </Field>
        </div>
        {selectedModel && (
          <span className="dim text-xs">
            {[
              selectedModel.reasoning ? "思考" : null,
              selectedModel.toolCall ? "工具" : null,
              selectedModel.attachment ? "视觉" : null,
              selectedModel.context ? `${Math.round(selectedModel.context / 1000)}K 上下文` : null,
            ]
              .filter(Boolean)
              .join(" · ") || "该模型未声明额外能力"}
          </span>
        )}
        <span className="dim text-xs">
          目录来自 models.dev，可添加任意 OpenAI 兼容供应商；地址与模型都可改。
        </span>
      </div>
    </Dialog>
  );
}

function MediaTab({
  info,
  caps,
  onDefault,
  onChanged,
}: {
  info: ModelsInfo;
  caps: string[];
  onDefault: (cap: string, provider: string, model: string) => void;
  onChanged: () => void;
}) {
  return (
    <div className="stack-lg">
      {caps.length > 0 && (
        <Card title="默认模型" desc="快速生成与 agent 没指定模型时，按能力取这里的默认。">
          <div className="stack">
            {caps.map((cap) => {
              const current = info.media.defaults[cap];
              const options = info.media.providers
                .filter((p) => p.capabilities.includes(cap))
                .flatMap((p) =>
                  p.models
                    .filter((m) => modelSupports(cap, m.id))
                    .map((m) => ({ provider: p.id, model: m.id }))
                );
              const value = current ? `${current.provider}|${current.model}` : "";
              return (
                <div className="row" key={cap}>
                  <span className="dim text-sm" style={{ width: 96 }}>
                    {CAP_LABEL[cap] ?? cap}
                  </span>
                  <Select
                    value={value}
                    onChange={(e) => {
                      const [provider, model] = e.target.value.split("|");
                      if (provider && model) onDefault(cap, provider, model);
                    }}
                  >
                    <option value="" disabled>
                      未设置
                    </option>
                    {options.map((o) => (
                      <option key={`${o.provider}|${o.model}`} value={`${o.provider}|${o.model}`}>
                        {o.provider} / {o.model}
                      </option>
                    ))}
                  </Select>
                </div>
              );
            })}
          </div>
        </Card>
      )}

      {info.media.providers.map((p) => (
        <ProviderCard key={p.id} provider={p} onChanged={onChanged} />
      ))}
    </div>
  );
}

function ProviderCard({ provider, onChanged }: { provider: MediaProviderItem; onChanged: () => void }) {
  const toast = useToast();
  const [open, setOpen] = useState(false);
  const [key, setKey] = useState("");
  const [baseUrl, setBaseUrl] = useState("");
  const [testResult, setTestResult] = useState("");
  const [pulled, setPulled] = useState<
    { source: string; fetchedAt: number; models: { id: string }[] } | null
  >(null);

  const save = async () => {
    try {
      // ComfyUI 本地部署没有 key：约定填 "local"，真正生效的是 base_url。
      await api.post("providers/keys", {
        provider: provider.id,
        key: provider.id === "comfyui" ? "local" : key,
        baseUrl: baseUrl || undefined,
      });
      setOpen(false);
      setKey("");
      onChanged();
      toast("ok", provider.id === "comfyui" ? "ComfyUI 地址已保存" : "key 已保存");
    } catch (e) {
      setTestResult(e instanceof Error ? e.message : "保存失败");
    }
  };

  const pull = async () => {
    try {
      const r = await api.get<{
        source: string;
        fetchedAt: number;
        models: { id: string }[];
      }>(`providers/${provider.id}/models`);
      setPulled(r);
      toast("ok", `拉到 ${r.models.length} 个模型（${
        r.source === "cloud" ? "供应商实时目录" : r.source === "local" ? "本机读取" : "内置清单"
      }）`);
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "拉取失败");
    }
  };

  const test = async () => {
    setTestResult("测试中…");
    try {
      const r = await api.post<any>("providers/test", { provider: provider.id });
      if (provider.id === "wan-cli") {
        const probe = r.probe ?? {};
        const auth = r.auth ?? {};
        setTestResult(
          `${probe.available ? `CLI ${probe.version ?? ""}` : "CLI 缺失"} · ${
            auth.ok ? "AccessKey 有效" : "AccessKey 未验证"
          }${r.hint ? ` · ${r.hint}` : ""}`
        );
      } else {
        setTestResult(`连通正常 · ${r.latencyMs}ms`);
      }
    } catch (e) {
      setTestResult(e instanceof Error ? e.message : "测试失败");
    }
  };

  const installCli = async () => {
    setTestResult("安装中…");
    try {
      const r = await api.post<{ ok: boolean; output?: string; error?: string }>(
        "providers/install-cli",
        {}
      );
      setTestResult(
        r.ok
          ? `CLI 安装完成：${(r.output ?? "").split("\n").slice(-3).join(" ")}`
          : `安装失败：${r.error ?? r.output ?? ""}`
      );
    } catch (e) {
      setTestResult(e instanceof Error ? e.message : "安装失败");
    }
  };

  return (
    <Card
      title={
        <span className="row" style={{ gap: 8 }}>
          <span>{providerLabel(provider.id)}</span>
          <span className="mono dim text-xs">{provider.id}</span>
          {provider.configured ? (
            <span className="text-ok text-xs">已配置</span>
          ) : (
            <span className="text-warn text-xs">未配置</span>
          )}
        </span>
      }
      desc={provider.capabilities.map((c) => CAP_LABEL[c] ?? c).join(" · ")}
      actions={
        <div className="row">
          {provider.id !== "placeholder" && provider.configured && (
            <Button size="sm" onClick={test}>
              测试
            </Button>
          )}
          {provider.id === "wan-cli" && (
            <Button size="sm" variant="ghost" onClick={installCli}>
              安装 CLI
            </Button>
          )}
          {provider.id !== "placeholder" && (
            <Button size="sm" onClick={() => setOpen(!open)}>
              {provider.id === "comfyui" ? "配置地址" : "加 key"}
            </Button>
          )}
          <Button size="sm" variant="ghost" onClick={() => void pull()}>
            拉取模型
          </Button>
        </div>
      }
    >
      <Table>
        <thead>
          <tr>
            <Td>模型</Td>
            <Td>价格</Td>
            <Td>中文提示词</Td>
            <Td>能写字</Td>
            <Td>状态</Td>
          </tr>
        </thead>
        <tbody>
          {provider.models.map((m) => (
            <tr key={m.id}>
              <Td className="mono text-xs">
                {m.id}
                <span className="dim"> · {m.version}</span>
              </Td>
              <Td className="price mono text-xs">
                {fmtCents(m.unitCents)}/{UNIT_LABEL[m.unit] ?? m.unit}
              </Td>
              <Td className="text-xs">{m.supportsChinesePrompt ? "支持" : "—"}</Td>
              <Td className="text-xs">{m.chineseTextRender ? "支持" : "—"}</Td>
              <Td className="text-xs">{m.deprecatedAt ? "已下架" : "可用"}</Td>
            </tr>
          ))}
        </tbody>
      </Table>
      {testResult && <div className="dim text-xs">{testResult}</div>}
      {pulled && (
        <div className="stack">
          <span className="dim text-xs">
            模型目录 ·{" "}
            {pulled.source === "cloud"
              ? "供应商实时"
              : pulled.source === "local"
                ? "本机读取"
                : "内置清单"}{" "}
            · {new Date(pulled.fetchedAt).toLocaleString("zh-CN", { hour12: false })}
          </span>
          <div className="row-wrap">
            {pulled.models.map((m) => (
              <span key={m.id} className="mono text-xs" style={{ color: "var(--st-text-dim)" }}>
                {m.id}
              </span>
            ))}
          </div>
        </div>
      )}
      {open && (
        <div className="stack">
          {provider.id === "comfyui" ? (
            <>
              <Field label="ComfyUI 地址" hint="面板里那个实例的地址，如 http://127.0.0.1:8188">
                <Input
                  value={baseUrl}
                  onChange={(e) => setBaseUrl(e.target.value)}
                  placeholder="http://127.0.0.1:8188"
                />
              </Field>
              <div>
                <Button variant="primary" size="sm" onClick={save} disabled={!baseUrl.trim()}>
                  保存地址
                </Button>
              </div>
              <span className="dim text-xs">
                默认工作流是 SD txt2img；agent 可在 params.workflow 里传自己的 API 格式工作流，
                用 {'{{prompt}}'} 等占位符。
              </span>
            </>
          ) : (
            <>
              <Field
                label={provider.id === "wan-cli" ? "Wan AccessKey" : "API key"}
                hint={
                  provider.id === "bailian"
                    ? "百炼 DashScope key（sk-…）；与 wan-cli 的 AccessKey 不通用"
                    : provider.id === "wan-cli"
                      ? "Wan AccessKey（wan-sk.…）；仅 CLI 用，与百炼 key 不通用"
                      : "只进不出"
                }
              >
                <Input
                  type="password"
                  autoComplete="new-password"
                  value={key}
                  onChange={(e) => setKey(e.target.value)}
                />
              </Field>
              {provider.id !== "wan-cli" && (
                <Field label="base_url" hint="可选；留空用官方地址">
                  <Input
                    value={baseUrl}
                    onChange={(e) => setBaseUrl(e.target.value)}
                    placeholder="留空即官方"
                  />
                </Field>
              )}
              <div>
                <Button variant="primary" size="sm" onClick={save} disabled={!key.trim()}>
                  保存
                </Button>
              </div>
              {provider.id === "wan-cli" && (
                <span className="dim text-xs">
                  wan-cli 不需要地址：调用本机 `wan` CLI，AccessKey 通过环境变量传入。
                </span>
              )}
              {provider.id === "bailian" && (
                <span className="dim text-xs">
                  百炼用 DashScope key 走 OpenAI 兼容图片接口；视频异步接口预留。
                </span>
              )}
            </>
          )}
        </div>
      )}
    </Card>
  );
}
