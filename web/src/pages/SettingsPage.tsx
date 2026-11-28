// Settings, one route per tab: /settings/{general,tls,certificates,acme,
// developer,brands,wallpapers,account}. Every mutation here is the same REST
// call the desktop-style panel makes; the sensitive ones want elevation and
// the credential ones additionally ask for the panel password server-side.

import React, { useEffect, useRef, useState } from "react";
import { useNavigate, useParams } from "react-router-dom";
import {
  authApi, registryApi, tlsApi, certificatesApi, acmeApi, brandSettingsApi,
  logRetentionApi, plainSettingsApi, networkApi, wallpapersApi, developerApi,
} from "../api";
import type { RegistrySettings, TlsState } from "../api/settings";
import { CopyButton, ErrorNote, Field, Spinner } from "../components/ui";
import { useDeveloper } from "../state/developer";
import { useSession } from "../state/session";
import { useToast } from "../state/toast";
import { httpUrl } from "../lib/base";

type Tab = "general" | "tls" | "certificates" | "acme" | "developer"
  | "brands" | "wallpapers" | "account";

const TABS: { id: Tab; label: string }[] = [
  { id: "general", label: "通用" },
  { id: "tls", label: "HTTPS / 证书" },
  { id: "certificates", label: "证书库" },
  { id: "acme", label: "ACME" },
  { id: "developer", label: "开发者" },
  { id: "brands", label: "品牌与下载源" },
  { id: "wallpapers", label: "壁纸" },
  { id: "account", label: "账户" },
];

export function SettingsPage() {
  const { tab } = useParams();
  const navigate = useNavigate();
  const active = (TABS.find((entry) => entry.id === tab)?.id ?? "general") as Tab;

  return (
    <div className="page">
      <h1>设置</h1>
      <div className="tabs">
        {TABS.map((entry) => (
          <button
            key={entry.id}
            className={`tab${active === entry.id ? " tab-active" : ""}`}
            onClick={() => navigate(`/settings/${entry.id}`)}
          >
            {entry.label}
          </button>
        ))}
      </div>
      {active === "general" && <GeneralTab />}
      {active === "tls" && <TlsTab />}
      {active === "certificates" && <CertificatesTab />}
      {active === "acme" && <AcmeTab />}
      {active === "developer" && <DeveloperTab />}
      {active === "brands" && <BrandsTab />}
      {active === "wallpapers" && <WallpapersTab />}
      {active === "account" && <AccountTab />}
    </div>
  );
}

// --------------------------------------------------------------- general ----

function GeneralTab() {
  const toast = useToast();
  const [registry, setRegistry] = useState<RegistrySettings | null>(null);
  const [preset, setPreset] = useState("");
  const [custom, setCustom] = useState("");
  const [retention, setRetention] = useState<{ auditDays: number; panelDays: number } | null>(null);
  const [plain, setPlain] = useState<{ enhanced: boolean } | null>(null);
  const [trust, setTrust] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [testing, setTesting] = useState(false);
  const [testResult, setTestResult] = useState<string | null>(null);

  useEffect(() => {
    registryApi.get()
      .then((answer) => {
        setRegistry(answer);
        setPreset(answer.preset);
        setCustom(answer.registry);
      })
      .catch(setError);
    logRetentionApi.get().then((answer) =>
      setRetention({ auditDays: answer.auditDays, panelDays: answer.panelDays })).catch(() => undefined);
    plainSettingsApi.get().then(setPlain).catch(() => undefined);
    networkApi.trust().then((answer) => setTrust(answer as Record<string, unknown>)).catch(() => undefined);
  }, []);

  if (error) return <ErrorNote error={error} />;
  if (!registry) return <Spinner label="加载设置…" />;

  return (
    <div>
      <div className="card" style={{ marginBottom: 14 }}>
        <h2>下载源（npm registry）</h2>
        <Field label="预设镜像">
          <select
            className="input"
            value={preset}
            onChange={(e) => {
              setPreset(e.target.value);
              const found = registry.presets.find((entry) => String(entry.id ?? entry.name ?? "") === e.target.value);
              const url = found?.url ?? found?.registry;
              if (typeof url === "string" && url) setCustom(url);
            }}
          >
            {registry.presets.map((entry) => {
              const id = String(entry.id ?? entry.name);
              return <option key={id} value={id}>{String(entry.label ?? entry.name ?? id)}</option>;
            })}
          </select>
        </Field>
        <Field label="当前生效" hint={`来源：${registry.source}；生效地址：${registry.effective}`}>
          <input
            className="input"
            value={custom}
            onChange={(e) => { setCustom(e.target.value); setPreset("custom"); }}
          />
        </Field>
        <div className="row">
          <button
            className="btn btn-primary btn-sm"
            onClick={async () => {
              try {
                setRegistry(await registryApi.save(
                  preset === "custom" ? { preset: "custom", registry: custom } : { preset }));
                toast.success("下载源已保存，立即生效");
              } catch (e) { toast.error(e); }
            }}
          >
            保存
          </button>
          <button
            className="btn btn-sm"
            disabled={testing}
            onClick={async () => {
              setTesting(true);
              setTestResult(null);
              try {
                const answer = await registryApi.test(custom);
                setTestResult(answer.ok ? `可达，${answer.millis} ms` : `失败（HTTP ${answer.status ?? "?"}）`);
              } catch (e) {
                setTestResult(e instanceof Error ? e.message : String(e));
              } finally {
                setTesting(false);
              }
            }}
          >
            {testing ? "测速中…" : "测速"}
          </button>
          {testResult && <span className="hint">{testResult}</span>}
        </div>
      </div>

      <div className="card" style={{ marginBottom: 14 }}>
        <h2>日志保留</h2>
        {!retention ? <Spinner /> : (
          <>
            <div className="row">
              <Field label="审计日志（天）">
                <input
                  className="input" style={{ maxWidth: 140 }} type="number" min={180} max={1460}
                  value={retention.auditDays}
                  onChange={(e) => setRetention({ ...retention, auditDays: Number(e.target.value) })}
                />
              </Field>
              <Field label="面板日志（天）">
                <input
                  className="input" style={{ maxWidth: 140 }} type="number" min={180} max={1460}
                  value={retention.panelDays}
                  onChange={(e) => setRetention({ ...retention, panelDays: Number(e.target.value) })}
                />
              </Field>
            </div>
            <button
              className="btn btn-sm"
              onClick={async () => {
                try {
                  await logRetentionApi.save(retention);
                  toast.success("已保存（需要开发者提权）");
                } catch (e) { toast.error(e); }
              }}
            >
              保存保留窗口
            </button>
          </>
        )}
      </div>

      <div className="card" style={{ marginBottom: 14 }}>
        <h2>纯文本版增强</h2>
        {plain ? (
          <>
            <label className="row-tight">
              <input
                type="checkbox"
                checked={plain.enhanced}
                onChange={async (e) => {
                  const next = e.target.checked;
                  try {
                    await plainSettingsApi.save(next);
                    setPlain({ enhanced: next });
                    toast.success("已保存");
                  } catch (err) { toast.error(err); }
                }}
              />
              /plain 增强模式（长轮询、ES5 poller、服务端 markdown）
            </label>
          </>
        ) : <Spinner />}
      </div>

      <div className="card">
        <h2>出站 TLS 信任</h2>
        {trust ? (
          <dl className="kv">
            <dt>模式</dt><dd>{String(trust.mode ?? "—")}</dd>
            <dt>接受至</dt><dd>{String(trust.acceptedUntil ?? "—")}</dd>
            {trust.explanation ? <><dt>说明</dt><dd>{String(trust.explanation)}</dd></> : null}
          </dl>
        ) : <Spinner />}
        <p className="hint">
          仅当这台机器前面有你能信任的中间代理（杀毒软件 / 网关 / 加速器）时才打开这个窗口。
        </p>
        <div className="row">
          <button
            className="btn btn-sm btn-danger"
            onClick={async () => {
              const sentence = window.prompt(
                "打开信任窗口需要原样输入确认句：\n我了解风险", "我了解风险");
              if (sentence !== "我了解风险") return;
              try {
                setTrust(await networkApi.openTrust(60, sentence) as Record<string, unknown>);
                toast.success("信任窗口已打开 60 分钟");
              } catch (e) { toast.error(e); }
            }}
          >
            打开 60 分钟信任窗口
          </button>
          <button
            className="btn btn-sm"
            onClick={async () => {
              try {
                await networkApi.closeTrust();
                setTrust(await networkApi.trust() as Record<string, unknown>);
                toast.success("信任窗口已关闭");
              } catch (e) { toast.error(e); }
            }}
          >
            关闭
          </button>
        </div>
      </div>
    </div>
  );
}

// ------------------------------------------------------------------- tls ----

function TlsTab() {
  const toast = useToast();
  const [state, setState] = useState<TlsState | null>(null);
  const [error, setError] = useState<unknown>(null);
  const certRef = useRef<HTMLInputElement | null>(null);
  const keyRef = useRef<HTMLInputElement | null>(null);
  const p12Ref = useRef<HTMLInputElement | null>(null);
  const [p12Password, setP12Password] = useState("");

  const reload = () => tlsApi.get().then(setState).catch(setError);
  useEffect(() => { reload(); }, []);

  if (error) return <ErrorNote error={error} onRetry={reload} />;
  if (!state) return <Spinner label="读取证书状态…" />;

  const uploadPem = async () => {
    const cert = certRef.current?.files?.[0];
    const key = keyRef.current?.files?.[0];
    if (!cert || !key) {
      toast.error(new Error("同时选择证书文件和私钥文件"));
      return;
    }
    const form = new FormData();
    form.append("certFile", cert);
    form.append("keyFile", key);
    try {
      await tlsApi.upload(form);
      toast.success("证书已应用（热重载）");
      reload();
    } catch (e) { toast.error(e); }
  };

  const uploadP12 = async () => {
    const p12 = p12Ref.current?.files?.[0];
    if (!p12) {
      toast.error(new Error("选择 PKCS#12 / JKS 文件"));
      return;
    }
    const form = new FormData();
    form.append("p12File", p12);
    if (p12Password) form.append("password", p12Password);
    try {
      await tlsApi.upload(form);
      toast.success("密钥库已应用（热重载）");
      reload();
    } catch (e) { toast.error(e); }
  };

  return (
    <div>
      <div className="card" style={{ marginBottom: 14 }}>
        <h2>当前状态</h2>
        <dl className="kv">
          <dt>HTTPS</dt>
          <dd>{state.https
            ? <span className="badge badge-ok">已启用</span>
            : <span className="badge badge-warn">明文 HTTP</span>}</dd>
          <dt>来源</dt><dd>{String(state.source ?? "—")}</dd>
          {state.subject && <><dt>主体</dt><dd>{state.subject}</dd></>}
          {state.issuer && <><dt>签发者</dt><dd>{state.issuer}</dd></>}
          {state.expires && <><dt>到期</dt><dd>{state.expires}</dd></>}
          {state.fingerprintSha256 && (
            <>
              <dt>SHA-256</dt>
              <dd><code>{state.fingerprintSha256}</code> <CopyButton text={state.fingerprintSha256} /></dd>
            </>
          )}
          {state.sans && <><dt>SAN</dt><dd>{(state.sans as string[]).join("、")}</dd></>}
        </dl>
        <div className="card-actions">
          <button
            className="btn btn-sm"
            onClick={async () => {
              try {
                await tlsApi.selfSigned();
                toast.success("自签证书已生成并应用");
                reload();
              } catch (e) { toast.error(e); }
            }}
          >
            生成自签证书
          </button>
        </div>
      </div>

      <div className="card" style={{ marginBottom: 14 }}>
        <h2>上传 PEM 证书对</h2>
        <Field label="证书文件（.pem/.crt）">
          <input className="input" type="file" ref={certRef} accept=".pem,.crt,.cer" />
        </Field>
        <Field label="私钥文件（.key/.pem）">
          <input className="input" type="file" ref={keyRef} accept=".key,.pem" />
        </Field>
        <button className="btn btn-primary btn-sm" onClick={() => void uploadPem()}>上传并热应用</button>
      </div>

      <div className="card">
        <h2>上传 PKCS#12 / JKS / JCEKS</h2>
        <Field label="密钥库文件">
          <input className="input" type="file" ref={p12Ref} accept=".p12,.pfx,.jks,.jceks" />
        </Field>
        <Field label="口令（可留空）">
          <input className="input" type="password" value={p12Password}
            onChange={(e) => setP12Password(e.target.value)} />
        </Field>
        <button className="btn btn-primary btn-sm" onClick={() => void uploadP12()}>上传并热应用</button>
      </div>
    </div>
  );
}

// ---------------------------------------------------------- certificates ----

function CertificatesTab() {
  const toast = useToast();
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = () => certificatesApi.list()
    .then((answer) => setData(answer as Record<string, unknown>))
    .catch(setError);
  useEffect(() => { reload(); }, []);

  if (error) return <ErrorNote error={error} onRetry={reload} />;
  if (!data) return <Spinner label="读取证书注册表…" />;

  const groups = Array.isArray(data.groups) ? data.groups as Record<string, unknown>[] : [];
  const items = Array.isArray(data.certificates) ? data.certificates as Record<string, unknown>[] : [];
  const rows = groups.length > 0 ? groups : items;

  return (
    <div className="card">
      <h2>证书库（按主域名分组，SNI）</h2>
      {rows.length === 0 && <p className="hint">注册表是空的。上传或用 ACME 签发一张。</p>}
      <div className="table-wrap">
        <table className="table">
          <thead><tr><th>条目</th><th>状态</th><th /></tr></thead>
          <tbody>
            {rows.map((row, index) => {
              const id = String(row.id ?? row.apex ?? index);
              return (
                <tr key={id}>
                  <td>
                    <strong>{id}</strong>
                    <pre className="hint" style={{ margin: "4px 0 0", whiteSpace: "pre-wrap" }}>
                      {JSON.stringify(row, null, 1)}
                    </pre>
                  </td>
                  <td>{row.active ? <span className="badge badge-ok">生效中</span> : <span className="badge badge-idle">备用</span>}</td>
                  <td>
                    <div className="row-tight">
                      {!row.active && (
                        <button className="btn btn-sm" onClick={async () => {
                          try { await certificatesApi.activate(id); toast.success("已切换"); reload(); }
                          catch (e) { toast.error(e); }
                        }}>启用</button>
                      )}
                      <button className="btn btn-sm" onClick={async () => {
                        try { await certificatesApi.issue(id); toast.success("签发任务已启动"); reload(); }
                        catch (e) { toast.error(e); }
                      }}>签发</button>
                      <button className="btn btn-sm btn-danger" onClick={async () => {
                        if (!window.confirm(`删除证书 ${id}？`)) return;
                        try { await certificatesApi.remove(id); toast.success("已删除"); reload(); }
                        catch (e) { toast.error(e); }
                      }}>删除</button>
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
}

// ------------------------------------------------------------------ acme ----

function AcmeTab() {
  const toast = useToast();
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = () => acmeApi.describe()
    .then((answer) => setData(answer as Record<string, unknown>))
    .catch(setError);
  useEffect(() => { reload(); }, []);

  if (error) return <ErrorNote error={error} onRetry={reload} />;
  if (!data) return <Spinner label="读取 ACME 设置…" />;

  return (
    <div className="card">
      <h2>ACME DNS-01 自动签发</h2>
      <p className="hint">
        支持 Cloudflare、阿里云、腾讯云 DNSPod API 3.0、GoDaddy、DigitalOcean、Vultr。
        凭据写操作需要开发者提权 + 面板密码；凭据存 <code>auth/acme.json</code>（0600）。
      </p>
      <pre className="log-view" style={{ height: 300 }}>{JSON.stringify(data, null, 2)}</pre>
      <div className="card-actions">
        <button className="btn btn-sm" onClick={async () => {
          try { await acmeApi.issueNow(); toast.success("签发已触发"); reload(); }
          catch (e) { toast.error(e); }
        }}>立即签发 / 续期</button>
        <button className="btn btn-sm" onClick={async () => {
          try { await acmeApi.testCredentials(); toast.success("凭据测试完成"); reload(); }
          catch (e) { toast.error(e); }
        }}>测试凭据</button>
        <button className="btn btn-sm btn-danger" onClick={async () => {
          try { await acmeApi.disable(); toast.success("ACME 已停用"); reload(); }
          catch (e) { toast.error(e); }
        }}>停用 ACME</button>
      </div>
      <p className="hint">
        完整的 provider / 域名 / 凭据编辑请走 REST：<code>PUT api/settings/acme</code> 与
        <code>PUT api/settings/acme/credentials</code>（本页展示当前生效值）。
      </p>
    </div>
  );
}

// ------------------------------------------------------------- developer ----

function DeveloperTab() {
  const toast = useToast();
  const { status, refresh, requestElevation } = useDeveloper();
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [adminPassword, setAdminPassword] = useState("");
  const [currentDev, setCurrentDev] = useState("");

  if (!status) return <Spinner label="读取开发者状态…" />;

  return (
    <div>
      <div className="card" style={{ marginBottom: 14 }}>
        <h2>提权状态</h2>
        <dl className="kv">
          <dt>提权</dt>
          <dd>{status.elevated
            ? <span className="badge badge-ok">已提权{status.expiresAt ? `（至 ${status.expiresAt}）` : ""}</span>
            : <span className="badge badge-idle">未提权</span>}</dd>
          <dt>开发者密码</dt>
          <dd>{status.devPasswordSet ? "已设置" : "未设置"}</dd>
          <dt>Web Shell / 终端</dt>
          <dd>{status.webShellEnabled
            ? <span className="badge badge-ok">开启</span>
            : <span className="badge badge-bad">关闭</span>}</dd>
          <dt>HTTPS</dt>
          <dd>{status.https ? "是" : "否（明文下终端不可用）"}</dd>
          {status.guardScope && <><dt>guard 范围</dt><dd>{String(status.guardScope)}</dd></>}
        </dl>
        <div className="card-actions">
          {!status.elevated && (
            <button className="btn btn-primary btn-sm" onClick={() => void requestElevation()}>
              提权（30 分钟滑动）
            </button>
          )}
          {status.elevated && (
            <>
              <button className="btn btn-sm" onClick={async () => {
                try { await developerApi.extend(); toast.success("已延长"); await refresh(); }
                catch (e) { toast.error(e); }
              }}>延长</button>
              <button className="btn btn-sm" onClick={async () => {
                try { await developerApi.revoke(); toast.success("已撤销提权"); await refresh(); }
                catch (e) { toast.error(e); }
              }}>撤销</button>
            </>
          )}
          <button className="btn btn-sm" onClick={async () => {
            try {
              await developerApi.setWebShell(!status.webShellEnabled);
              toast.success(status.webShellEnabled ? "终端已关闭" : "终端已开启");
              await refresh();
            } catch (e) { toast.error(e); }
          }}>
            {status.webShellEnabled ? "关闭 Web Shell" : "开启 Web Shell"}
          </button>
        </div>
      </div>

      <div className="card">
        <h2>{status.devPasswordSet ? "修改开发者密码" : "设置开发者密码"}</h2>
        <Field label="面板密码（确认身份）">
          <input className="input" type="password" value={adminPassword}
            onChange={(e) => setAdminPassword(e.target.value)} autoComplete="off" />
        </Field>
        {status.devPasswordSet && (
          <Field label="当前开发者密码">
            <input className="input" type="password" value={currentDev}
              onChange={(e) => setCurrentDev(e.target.value)} autoComplete="off" />
          </Field>
        )}
        <Field label="新开发者密码">
          <input className="input" type="password" value={password}
            onChange={(e) => setPassword(e.target.value)} autoComplete="new-password" />
        </Field>
        <Field label="确认新密码">
          <input className="input" type="password" value={confirm}
            onChange={(e) => setConfirm(e.target.value)} autoComplete="new-password" />
        </Field>
        <div className="row">
          <button
            className="btn btn-primary btn-sm"
            disabled={!adminPassword || !password || password !== confirm
              || (status.devPasswordSet && !currentDev)}
            onClick={async () => {
              try {
                await developerApi.setPassword(adminPassword, password, confirm,
                  status.devPasswordSet ? currentDev : undefined);
                toast.success("开发者密码已保存");
                setPassword(""); setConfirm(""); setCurrentDev(""); setAdminPassword("");
                await refresh();
              } catch (e) { toast.error(e); }
            }}
          >
            保存密码
          </button>
          {status.devPasswordSet && (
            <button className="btn btn-sm btn-danger" onClick={async () => {
              if (!window.confirm("移除开发者密码？终端与敏感设置将失去第二因子。")) return;
              try {
                await developerApi.clearPassword(adminPassword, currentDev);
                toast.success("开发者密码已移除");
                await refresh();
              } catch (e) { toast.error(e); }
            }}>移除密码</button>
          )}
        </div>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- brands ----

function BrandsTab() {
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);

  useEffect(() => {
    brandSettingsApi.page()
      .then((answer) => setData(answer as Record<string, unknown>))
      .catch(setError);
  }, []);

  if (error) return <ErrorNote error={error} />;
  if (!data) return <Spinner label="加载品牌设置…" />;

  return (
    <div className="card">
      <h2>品牌策略与下载源</h2>
      <p className="hint">
        只读视图：单实例 / 固定挂载 / 本地源码构建等策略开关走
        <code>PUT api/settings/brands/policy/&lt;brand&gt;</code>（需提权），
        PyPI / CPython / release 源走 <code>POST api/settings/brands/sources</code>。
      </p>
      <pre className="log-view" style={{ height: 420 }}>{JSON.stringify(data, null, 2)}</pre>
    </div>
  );
}

// ------------------------------------------------------------ wallpapers ----

interface Wallpaper {
  id: string; name: string; url: string; builtin: boolean;
  width?: number; height?: number; bytes?: number;
}

function WallpapersTab() {
  const toast = useToast();
  const [items, setItems] = useState<Wallpaper[] | null>(null);
  const [error, setError] = useState<unknown>(null);
  const fileRef = useRef<HTMLInputElement | null>(null);

  const reload = () => wallpapersApi.list()
    .then((answer) => setItems(answer.wallpapers ?? []))
    .catch(setError);
  useEffect(() => { reload(); }, []);

  if (error) return <ErrorNote error={error} onRetry={reload} />;
  if (!items) return <Spinner label="加载壁纸…" />;

  return (
    <div className="card">
      <h2>壁纸</h2>
      <div className="row" style={{ marginBottom: 12 }}>
        <button className="btn btn-sm" onClick={() => fileRef.current?.click()}>上传壁纸</button>
        <span className="hint">只收静态位图（SVG 与动图会被拒）。</span>
        <input
          ref={fileRef} type="file" accept="image/*" style={{ display: "none" }}
          onChange={async (event) => {
            const file = event.target.files?.[0];
            event.target.value = "";
            if (!file) return;
            try {
              await wallpapersApi.upload(file);
              toast.success("已上传");
              reload();
            } catch (e) { toast.error(e); }
          }}
        />
      </div>
      <div className="cards">
        {items.map((item) => (
          <div className="card" key={item.id}>
            <h2>{item.name}</h2>
            <img
              src={httpUrl(item.url)}
              alt={item.name}
              loading="lazy"
              style={{ width: "100%", height: 110, objectFit: "cover", borderRadius: 6, marginBottom: 6 }}
            />
            <div className="hint">
              {item.width && item.height ? `${item.width}×${item.height} · ` : ""}
              {item.builtin ? "内置" : "用户上传"}
            </div>
            {!item.builtin && (
              <div className="card-actions">
                <button className="btn btn-sm btn-danger" onClick={async () => {
                  try { await wallpapersApi.remove(item.id); toast.success("已删除"); reload(); }
                  catch (e) { toast.error(e); }
                }}>删除</button>
              </div>
            )}
          </div>
        ))}
      </div>
    </div>
  );
}

// --------------------------------------------------------------- account ----

function AccountTab() {
  const toast = useToast();
  const { username, logout } = useSession();
  const navigate = useNavigate();
  const [currentPassword, setCurrentPassword] = useState("");
  const [newPassword, setNewPassword] = useState("");
  const [newUsername, setNewUsername] = useState(username ?? "");

  return (
    <div>
      <div className="card" style={{ marginBottom: 14 }}>
        <h2>修改密码</h2>
        <Field label="当前密码">
          <input className="input" type="password" value={currentPassword}
            onChange={(e) => setCurrentPassword(e.target.value)} autoComplete="current-password" />
        </Field>
        <Field label="新密码" hint="修改后其他设备的会话会被登出。">
          <input className="input" type="password" value={newPassword}
            onChange={(e) => setNewPassword(e.target.value)} autoComplete="new-password" />
        </Field>
        <button
          className="btn btn-primary btn-sm"
          disabled={!currentPassword || newPassword.length < 8}
          onClick={async () => {
            try {
              await authApi.changePassword(currentPassword, newPassword);
              toast.success("密码已修改");
              setCurrentPassword(""); setNewPassword("");
            } catch (e) { toast.error(e); }
          }}
        >
          修改密码
        </button>
      </div>

      <div className="card" style={{ marginBottom: 14 }}>
        <h2>修改用户名</h2>
        <Field label="新用户名" hint="当前会话保留，其他会话被登出。">
          <input className="input" value={newUsername}
            onChange={(e) => setNewUsername(e.target.value)} maxLength={32} />
        </Field>
        <button
          className="btn btn-sm"
          disabled={!newUsername.trim() || newUsername === username}
          onClick={async () => {
            try {
              await authApi.changeUsername(newUsername.trim());
              toast.success("用户名已修改");
            } catch (e) { toast.error(e); }
          }}
        >
          修改用户名
        </button>
      </div>

      <div className="card">
        <h2>会话</h2>
        <button
          className="btn btn-danger btn-sm"
          onClick={async () => {
            await logout();
            navigate("/login");
          }}
        >
          退出登录
        </button>
      </div>
    </div>
  );
}
