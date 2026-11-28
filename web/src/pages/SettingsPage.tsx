// ---------------------------------------------------------------------------
// Settings page: appearance, download source (registry), HTTPS certificate,
// developer mode (elevation, guard, web shell, agent tokens), about.
// ---------------------------------------------------------------------------

import { useCallback, useEffect, useState } from "react";
import { api, ApiError } from "../api";
import { Icon } from "../icons";
import { currentMode, setMode, type ThemeMode } from "../theme";
import { useStore } from "../store";
import type { AgentGrant, HealthInfo, RegistrySettings, TlsSettings } from "../types";
import { Hint, Spinner, Tag, Toggle, useToast } from "../ui";
import { ElevateDialog } from "../components/TerminalOverlay";

type Section = "appearance" | "registry" | "tls" | "developer" | "about";

const SECTIONS: { id: Section; icon: string; title: string; subtitle?: string }[] = [
  { id: "appearance", icon: "STYLE", title: "外观", subtitle: "主题亮暗" },
  { id: "registry", icon: "DOWNLOAD", title: "下载源", subtitle: "npm / pnpm registry" },
  { id: "tls", icon: "KEEP", title: "HTTPS 证书", subtitle: "TLS 身份" },
  { id: "developer", icon: "TUNE", title: "开发者模式", subtitle: "提权与 agent 访问" },
  { id: "about", icon: "INFO", title: "关于", subtitle: "版本与运行时" },
];

export default function SettingsPage() {
  const [section, setSection] = useState<Section>("appearance");
  return (
    <div className="page-with-sidebar">
      <nav className="sidebar-sub">
        <div>
          <div className="side-category">启动器</div>
          {SECTIONS.slice(0, 3).map((item) => (
            <SectionItem key={item.id} item={item} current={section} onSelect={setSection} />
          ))}
        </div>
        <div>
          <div className="side-category">帮助</div>
          {SECTIONS.slice(3).map((item) => (
            <SectionItem key={item.id} item={item} current={section} onSelect={setSection} />
          ))}
        </div>
      </nav>
      <div className="sub-content">
        {section === "appearance" && <AppearanceSection />}
        {section === "registry" && <RegistrySection />}
        {section === "tls" && <TlsSection />}
        {section === "developer" && <DeveloperSection />}
        {section === "about" && <AboutSection />}
      </div>
    </div>
  );
}

function SectionItem({ item, current, onSelect }: { item: (typeof SECTIONS)[number]; current: Section; onSelect: (id: Section) => void }) {
  return (
    <button className={`side-item${current === item.id ? " selected" : ""}`} onClick={() => onSelect(item.id)}>
      <span className="side-icon"><Icon name={item.icon} size={20} /></span>
      <span className="side-text">
        <div className="side-title">{item.title}</div>
        {item.subtitle && <div className="side-subtitle">{item.subtitle}</div>}
      </span>
    </button>
  );
}

// -------------------------------------------------------------- appearance --

function AppearanceSection() {
  const [mode, setModeState] = useState<ThemeMode>(currentMode());
  const change = (next: ThemeMode) => {
    setMode(next);
    setModeState(next);
  };
  return (
    <div className="card">
      <div className="card-title">外观</div>
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">主题</div>
          <div className="comp-sub">种子 #5C6BC0 · ColorStyle FIDELITY，亮暗双套变量。</div>
        </div>
        <select className="input" value={mode} onChange={(event) => change(event.target.value as ThemeMode)}>
          <option value="auto">跟随系统</option>
          <option value="light">浅色</option>
          <option value="dark">深色</option>
        </select>
      </div>
    </div>
  );
}

// --------------------------------------------------------------- registry --

const CUSTOM = "__custom__";

function validateRegistry(value: string): string | null {
  const trimmed = value.trim();
  if (!trimmed) return "请输入地址";
  if (trimmed.length > 200) return "地址过长（>200）";
  if (/[\s"'`\\#$;|&@]/.test(trimmed)) return "地址含有不允许的字符";
  let url: URL;
  try {
    url = new URL(trimmed);
  } catch {
    return "地址无法解析";
  }
  if (url.protocol !== "http:" && url.protocol !== "https:") return "只允许 http/https";
  if (!url.hostname) return "缺少主机名";
  if (url.username || url.password) return "不允许用户口令";
  if (url.search || url.hash) return "不允许查询串或片段";
  return null;
}

function RegistrySection() {
  const toast = useToast();
  const [settings, setSettings] = useState<RegistrySettings | null>(null);
  const [preset, setPreset] = useState<string>("");
  const [custom, setCustom] = useState("");
  const [busy, setBusy] = useState(false);

  const load = useCallback(() => {
    api<RegistrySettings>("/api/settings/registry")
      .then((body) => {
        setSettings(body);
        const current = body.registry ?? "";
        const match = body.presets.find((entry) => (entry.url ?? "") === current);
        if (match) {
          setPreset(match.id);
          setCustom("");
        } else {
          setPreset(CUSTOM);
          setCustom(current);
        }
      })
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [toast]);

  useEffect(load, [load]);

  const customError = preset === CUSTOM ? validateRegistry(custom) : null;
  const valueOf = (id: string) =>
    id === CUSTOM
      ? custom.trim().replace(/\/+$/, "")
      : settings?.presets.find((entry) => entry.id === id)?.url ?? "";
  const dirty = settings != null && valueOf(preset) !== (settings.registry ?? "");

  const save = async () => {
    setBusy(true);
    try {
      const value = valueOf(preset);
      await api("/api/settings/registry", { body: { registry: value || null } });
      toast("已保存，对新安装的实例与构建生效");
      load();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    } finally {
      setBusy(false);
    }
  };

  if (!settings) return <div className="card"><Spinner /></div>;
  return (
    <div className="card">
      <div className="card-title">下载源</div>
      <div className="card-sub">服务端的 npm / pnpm 下载源。保存后对新安装的实例与构建生效；选「跟随部署环境」即清空面板设置。</div>
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">registry</div>
        </div>
        <select className="input" value={preset} onChange={(event) => setPreset(event.target.value)} style={{ width: 260, maxWidth: "100%" }}>
          {settings.presets.map((entry) => (
            <option key={entry.id} value={entry.id}>
              {entry.label}{entry.note ? `（${entry.note}）` : ""}
            </option>
          ))}
          <option value={CUSTOM}>自定义…</option>
        </select>
      </div>
      {preset === CUSTOM && (
        <div className="comp-row">
          <div className="comp-text">
            <input
              className="input"
              value={custom}
              onChange={(event) => setCustom(event.target.value)}
              placeholder="https://registry.example.com"
            />
            {customError && <div className="form-error">{customError}</div>}
          </div>
        </div>
      )}
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">当前生效</div>
          <div className="comp-sub mono">{settings.effective}</div>
        </div>
        <Tag>{settings.source}</Tag>
      </div>
      <div className="comp-row">
        <div className="comp-sub">优先级：面板设置 &gt; 部署环境变量 &gt; 默认。</div>
        <button className="btn-raised" disabled={busy || !dirty || Boolean(customError)} onClick={() => void save()}>
          保存
        </button>
      </div>
    </div>
  );
}

// -------------------------------------------------------------------- tls --

function TlsSection() {
  const toast = useToast();
  const [tls, setTls] = useState<TlsSettings | null>(null);
  const [busy, setBusy] = useState(false);

  const load = useCallback(() => {
    api<TlsSettings>("/api/settings/tls")
      .then(setTls)
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [toast]);

  useEffect(load, [load]);

  if (!tls) return <div className="card"><Spinner /></div>;
  return (
    <div className="card">
      <div className="card-title">HTTPS 证书</div>
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">HTTPS</div>
          <div className="comp-sub">{tls.https ? "已启用" : "未启用（终端等开发者功能不可用）"}</div>
        </div>
        <Tag>{tls.https ? "on" : "off"}</Tag>
      </div>
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">证书来源</div>
          <div className="comp-sub">{(tls as unknown as Record<string, unknown>).source as string ?? "none"}</div>
        </div>
      </div>
      {!tls.https && (
        <Hint kind="warning">
          面板此刻不在讲 TLS。没有证书时可以生成自签名证书（适合内网或临时使用，浏览器会提示不受信任）；
          反代终结 TLS 的部署请打开 https.trust_forwarded_proto 而不是生成面板证书。
        </Hint>
      )}
      <div className="comp-row">
        <div className="comp-sub">在同一端口热切换连接器，不需要重启。</div>
        <button
          className="btn-border"
          disabled={busy}
          onClick={async () => {
            setBusy(true);
            try {
              await api("/api/settings/tls/self-signed", { body: {} });
              toast("已生成并启用自签名证书，请用 https:// 重新打开面板");
              load();
            } catch (error) {
              const message = error instanceof ApiError && error.code === "tls_terminated_upstream"
                ? "反代已终结 TLS，不需要面板自签名证书"
                : error instanceof Error ? error.message : String(error);
              toast(message, true);
            } finally {
              setBusy(false);
            }
          }}
        >
          生成自签名证书
        </button>
      </div>
    </div>
  );
}

// --------------------------------------------------------------- developer --

const ALL_SCOPES = ["read", "mc", "mc-console", "system", "instances", "config", "plugins", "transcode", "transcode-raw", "chat-read", "chat-write", "chat-search"];

function DeveloperSection() {
  const store = useStore();
  const toast = useToast();
  const status = store.devStatus;
  const [elevating, setElevating] = useState(false);
  const [grants, setGrants] = useState<AgentGrant[]>([]);
  const [mintLabel, setMintLabel] = useState("");
  const [mintScopes, setMintScopes] = useState<string[]>(["read"]);
  const [minted, setMinted] = useState<{ token: string; expiresAt?: string } | null>(null);

  const refresh = useCallback(() => {
    void store.refreshDevStatus();
    if (status?.elevated) {
      api<{ grants: AgentGrant[] }>("/api/developer/agent-grants")
        .then((body) => setGrants(body.grants ?? []))
        .catch(() => setGrants([]));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [status?.elevated]);

  useEffect(refresh, [refresh]);

  const post = async (path: string, body: unknown, ok: string) => {
    try {
      await api(path, { method: "POST", body });
      toast(ok);
      refresh();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  return (
    <div>
      <div className="card">
        <div className="card-title">开发者提权</div>
        {!status && <div className="card-sub">读取状态失败</div>}
        {status && !status.devPasswordSet && (
          <Hint kind="warning">尚未设置开发者密码。打开任意实例的「终端」会引导设置。</Hint>
        )}
        <div className="comp-row">
          <div className="comp-text">
            <div className="comp-label">状态</div>
            <div className="comp-sub">
              {status?.elevated
                ? `已提权${status.expiresAt ? `，至 ${new Date(status.expiresAt).toLocaleTimeString()}` : ""}`
                : "未提权"}
            </div>
          </div>
          {status?.elevated && <Tag>已提权</Tag>}
          <div className="comp-value">
            {!status?.elevated && (
              <button className="btn-border" onClick={() => setElevating(true)}>输入开发者密码</button>
            )}
            {status?.elevated && (
              <>
                <button className="btn-border" onClick={() => void post("/api/developer/extend", {}, "已延长至 3 小时")}>
                  延长到 3 小时
                </button>
                <button className="btn-border" onClick={() => void post("/api/developer/revoke", {}, "已停止提权")}>
                  停止提权
                </button>
              </>
            )}
          </div>
        </div>
        <div className="comp-row">
          <div className="comp-text">
            <div className="comp-label">Web Shell 总开关</div>
            <div className="comp-sub">关掉后实例列表不再显示终端按钮；HTTPS + 提权才能修改。</div>
          </div>
          <Toggle
            checked={status?.webShellEnabled ?? false}
            disabled={!status?.elevated || !status.https}
            onChange={(value) => void post("/api/developer/web-shell", { enabled: value }, value ? "已开启 Web Shell" : "已关闭 Web Shell")}
          />
        </div>
        <div className="comp-row">
          <div className="comp-text">
            <div className="comp-label">开发者守卫</div>
            <div className="comp-sub">off / proxy / instance / all，逐级收紧。</div>
          </div>
          <select
            className="input"
            value={((status as unknown as Record<string, unknown> | null)?.guardScope as string) ?? "off"}
            disabled={!status?.elevated}
            onChange={(event) => void post("/api/developer/guard", { scope: event.target.value }, "守卫档位已更新")}
          >
            {["off", "proxy", "instance", "all"].map((scope) => (
              <option key={scope} value={scope}>{scope}</option>
            ))}
          </select>
        </div>
      </div>

      <div className="card">
        <div className="card-title">agent 访问</div>
        <div className="card-sub">操作员直接签一张 bearer 票（scope 当场勾选）；票随提权结束失效，可随时掐掉。</div>
        <div className="comp-row">
          <input className="input" placeholder="标签，例如 ci-bot" value={mintLabel} onChange={(event) => setMintLabel(event.target.value)} style={{ maxWidth: 220 }} />
          <button
            className="btn-raised"
            disabled={!status?.elevated || !mintLabel.trim()}
            onClick={async () => {
              try {
                const result = await api<{ token: string; expiresAt?: string }>("/api/developer/agent-token", {
                  body: { label: mintLabel.trim(), scopes: mintScopes },
                });
                setMinted(result);
                refresh();
              } catch (error) {
                toast(error instanceof Error ? error.message : String(error), true);
              }
            }}
          >
            生成票
          </button>
        </div>
        <div className="comp-row" style={{ flexWrap: "wrap" }}>
          {ALL_SCOPES.map((scope) => (
            <button
              key={scope}
              className={`tag${mintScopes.includes(scope) ? "" : " warn"}`}
              style={{ cursor: "pointer", border: mintScopes.includes(scope) ? "1px solid var(--monet-primary)" : "none" }}
              onClick={() =>
                setMintScopes((list) => (list.includes(scope) ? list.filter((item) => item !== scope) : [...list, scope]))
              }
            >
              {scope}
            </button>
          ))}
        </div>
        {minted && (
          <div className="comp-row">
            <div className="comp-text">
              <div className="comp-label">token（只显示这一次）</div>
              <div className="comp-sub mono">{minted.token}</div>
            </div>
            <button
              className="icon-btn"
              title="复制"
              onClick={() => {
                void navigator.clipboard.writeText(minted.token);
                toast("已复制");
              }}
            >
              <Icon name="CONTENT_COPY" size={18} />
            </button>
          </div>
        )}
        {grants.length > 0 && (
          <div className="list-body">
            {grants.map((grant) => (
              <div className="list-row" key={grant.id}>
                <div className="row-text">
                  <div className="row-title">{grant.label}</div>
                  <div className="row-sub">
                    {grant.id} · 到期 {new Date(grant.expiresAt).toLocaleTimeString()}
                    {grant.instanceId ? ` · 绑定 ${grant.instanceId}` : ""}
                  </div>
                </div>
                <button
                  className="icon-btn danger"
                  title="掐掉这张票"
                  onClick={() => void api(`/api/developer/agent-grants/${grant.id}`, { method: "DELETE" }).then(refresh)}
                >
                  <Icon name="DELETE" size={18} />
                </button>
              </div>
            ))}
          </div>
        )}
        {!status?.elevated && <Hint kind="info">提权后可以签票、列票、掐票。</Hint>}
      </div>
      {elevating && (
        <ElevateDialog
          onDone={() => {
            setElevating(false);
            toast("已提权");
            refresh();
          }}
          onClose={() => setElevating(false)}
        />
      )}
    </div>
  );
}

// ------------------------------------------------------------------- about --

function AboutSection() {
  const [health, setHealth] = useState<HealthInfo | null>(null);
  useEffect(() => {
    api<HealthInfo>("/api/health").then(setHealth).catch(() => {});
  }, []);
  return (
    <div className="card">
      <div className="card-title">关于</div>
      <div className="comp-row">
        <div className="comp-sub" style={{ width: 100, flex: "none" }}>版本</div>
        <div className="comp-value mono">{health?.version ?? "…"}</div>
      </div>
      <div className="comp-row">
        <div className="comp-sub" style={{ width: 100, flex: "none" }}>JDK</div>
        <div className="comp-value mono">{health?.java ?? "…"}</div>
      </div>
      <div className="comp-row">
        <div className="comp-sub" style={{ width: 100, flex: "none" }}>运行时长</div>
        <div className="comp-value mono">{health ? `${Math.floor(health.uptimeSec / 60)} 分钟` : "…"}</div>
      </div>
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">HDSL-web</div>
          <div className="comp-sub">GPL-3.0 · 把 HDSL（Hello DeepSeek! Launcher）搬进浏览器的单容器版本。</div>
        </div>
      </div>
    </div>
  );
}
