import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import {
  authApi, developerApi, logRetentionApi, registryApi, systemApi, tlsApi, wallpaperApi, doctorApi,
} from "../api";
import type { DoctorCheck } from "../api/catalog";
import type { RegistrySettings, TlsState } from "../api/settings";
import type { SystemInfo } from "../api/system";
import { useAsync } from "../lib/hooks";
import { useDeveloper } from "../state/developer";
import { useSession } from "../state/session";
import { useTheme, type ThemeMode } from "../state/theme";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { formatDateTime, formatUptime } from "../lib/format";
import { httpUrl } from "../lib/base";
import {
  Badge, Button, Card, EmptyState, Field, Modal, PageHeader, Spinner, Tabs, Toggle,
} from "../components/ui";
import { Icon } from "../components/Icon";

type Section = "appearance" | "registry" | "security" | "tls" | "runtime" | "about";

export function SettingsPage() {
  const [section, setSection] = useState<Section>("appearance");
  return (
    <>
      <PageHeader title="设置" description="外观、下载源、安全门禁、HTTPS 与运行环境。" />
      <div className="settings-layout">
        <nav className="settings-nav">
          {([
            ["appearance", "外观", "sun"],
            ["registry", "下载源", "download"],
            ["security", "安全", "shield"],
            ["tls", "HTTPS 证书", "lock"],
            ["runtime", "运行环境", "cpu"],
            ["about", "关于", "info"],
          ] as [Section, string, string][]).map(([id, label, icon]) => (
            <button key={id} type="button" className={`settings-nav-item ${section === id ? "active" : ""}`} onClick={() => setSection(id)}>
              <Icon name={icon} size={17} />{label}
            </button>
          ))}
        </nav>
        <div className="settings-content">
          {section === "appearance" && <AppearanceSection />}
          {section === "registry" && <RegistrySection />}
          {section === "security" && <SecuritySection />}
          {section === "tls" && <TlsSection />}
          {section === "runtime" && <RuntimeSection />}
          {section === "about" && <AboutSection />}
        </div>
      </div>
    </>
  );
}

function AppearanceSection() {
  const [theme, setTheme] = useTheme();
  const toast = useToast();
  const wallpapers = useAsync(() => wallpaperApi.list().then((r) => r.wallpapers), []);
  const [active, setActive] = useState<string>(() => localStorage.getItem("hdsl.wallpaper") ?? "");

  const applyWallpaper = (raw: string) => {
    const url = raw ? httpUrl(raw) : "";
    setActive(raw);
    if (url) {
      localStorage.setItem("hdsl.wallpaper", raw);
      document.documentElement.style.setProperty("--wallpaper", `url("${url}")`);
    } else {
      localStorage.removeItem("hdsl.wallpaper");
      document.documentElement.style.removeProperty("--wallpaper");
    }
  };

  useEffect(() => {
    if (active) document.documentElement.style.setProperty("--wallpaper", `url("${httpUrl(active)}")`);
  }, [active]);

  const upload = async (file: File) => {
    try {
      await wallpaperApi.upload(file);
      toast.push("壁纸已上传", "success");
      await wallpapers.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    }
  };

  return (
    <>
      <Card title="主题" subtitle="深色为默认；跟随系统会随 prefers-color-scheme 切换">
        <div className="theme-grid">
          {(["dark", "light", "system"] as ThemeMode[]).map((mode) => (
            <button key={mode} type="button" className={`theme-card ${theme === mode ? "selected" : ""}`} onClick={() => setTheme(mode)}>
              <span className={`theme-preview theme-${mode}`} />
              <strong>{mode === "dark" ? "深色" : mode === "light" ? "浅色" : "跟随系统"}</strong>
            </button>
          ))}
        </div>
      </Card>

      <Card
        title="壁纸"
        subtitle="面板会把它作为外壳背景；登录页保持默认渐变"
        actions={
          <label className="btn btn-ghost btn-sm">
            <Icon name="upload" size={16} /><span>上传</span>
            <input type="file" accept="image/*" hidden onChange={(event) => { const file = event.target.files?.[0]; if (file) void upload(file); event.target.value = ""; }} />
          </label>
        }
      >
        {wallpapers.loading ? <Spinner /> : wallpapers.error ? <p className="field-error">{wallpapers.error}</p> : (
          <div className="wallpaper-grid">
            <button type="button" className={`wallpaper-tile none ${!active ? "selected" : ""}`} onClick={() => applyWallpaper("")}>
              <Icon name="close" size={18} /> 无壁纸
            </button>
            {(wallpapers.data ?? []).map((item) => (
              <button key={item.id} type="button" className={`wallpaper-tile ${active === item.url ? "selected" : ""}`} onClick={() => applyWallpaper(item.url)}>
                <img src={item.url} alt={item.name} loading="lazy" />
                <span>{item.name}{item.builtin ? " · 内置" : ""}</span>
              </button>
            ))}
          </div>
        )}
      </Card>
    </>
  );
}

function RegistrySection() {
  const toast = useToast();
  const registry = useAsync(() => registryApi.get(), []);
  const [preset, setPreset] = useState("");
  const [custom, setCustom] = useState("");
  const [busy, setBusy] = useState(false);
  const [test, setTest] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!registry.data) return;
    setPreset(registry.data.preset);
    setCustom(registry.data.preset === "custom" ? registry.data.registry : "");
  }, [registry.data]);

  const isCustom = preset === "custom";
  const validateCustom = (value: string): string | null => {
    if (!value) return "请填写地址";
    if (value.length > 200) return "地址不能超过 200 个字符";
    let url: URL;
    try {
      url = new URL(value);
    } catch {
      return "不是合法 URL";
    }
    if (!["http:", "https:"].includes(url.protocol)) return "只允许 http/https";
    if (url.username || url.password) return "不允许包含用户名或密码";
    if (url.search || url.hash) return "不允许查询串或片段";
    if (/[\s"'`\\#$;|&@]/.test(value)) return "包含不允许的字符";
    return null;
  };
  const customError = isCustom ? validateCustom(custom) : null;

  const save = async () => {
    setError(null);
    if (customError) {
      setError(customError);
      return;
    }
    setBusy(true);
    try {
      const answer = await registryApi.save(isCustom ? { preset, registry: custom } : { preset });
      registry.setData(answer);
      toast.push("下载源已保存", "success");
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  const probe = async () => {
    setBusy(true);
    setTest(null);
    try {
      const answer = await registryApi.test(isCustom ? custom : undefined);
      setTest(`${answer.ok ? "可用" : "不可用"} · ${answer.millis} ms${answer.status ? ` · HTTP ${answer.status}` : ""}`);
    } catch (e) {
      setTest(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  const data: RegistrySettings | null = registry.data ?? null;

  return (
    <Card title="下载源" subtitle="保存后立即影响新的安装与构建；选择“跟随部署环境”即清空面板设置">
      {registry.loading && !data ? <Spinner label="读取设置…" /> : registry.error ? <EmptyState icon="error" title="读取失败" description={registry.error} /> : data ? (
        <>
          <div className="form-grid">
            <Field label="预设" hint="预设列表由服务端下发，界面不硬编码">
              <select className="input" value={preset} onChange={(event) => setPreset(event.target.value)}>
                <option value="environment">跟随部署环境（默认）</option>
                {data.presets.map((item) => (
                  <option key={String(item.id)} value={String(item.id)}>
                    {String(item.name ?? item.id)}
                  </option>
                ))}
                <option value="custom">自定义…</option>
              </select>
            </Field>
            {isCustom && (
              <Field label="自定义地址" error={customError ?? undefined} hint="只允许 http/https，不要带查询串或用户口令">
                <input className="input mono" value={custom} onChange={(event) => setCustom(event.target.value)} placeholder="https://registry.example.com" />
              </Field>
            )}
          </div>
          {isCustom && customError ? null : (
            <p className="muted small registry-note">
              {data.presets.find((item) => String(item.id) === preset)?.note ?? "保存后对新安装的实例与构建生效。"}
            </p>
          )}
          <div className="registry-current">
            <span>当前生效</span>
            <Badge tone="accent">{data.source}</Badge>
            <span className="mono">{data.effective}</span>
          </div>
          {test && <div className="note note-info"><Icon name="info" size={16} /><span>{test}</span></div>}
          {error && <div className="field-error">{error}</div>}
          <div className="settings-actions">
            <Button variant="ghost" icon="activity" loading={busy} onClick={() => void probe()}>测速</Button>
            <Button variant="primary" icon="check" loading={busy} disabled={Boolean(customError)} onClick={() => void save()}>保存</Button>
          </div>
          <p className="muted small">优先级：面板设置 → NPM_CONFIG_REGISTRY → 官方默认。pnpm 11 还会重写全局 config.yaml 的 registry 行。</p>
        </>
      ) : null}
    </Card>
  );
}

function SecuritySection() {
  const dev = useDeveloper();
  const toast = useToast();
  const { username } = useSession();
  const [adminPassword, setAdminPassword] = useState("");
  const [devPassword, setDevPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [currentDev, setCurrentDev] = useState("");
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [panelPassword, setPanelPassword] = useState({ current: "", next: "", confirm: "" });
  const status = dev.status;
  const [guardScope, setGuardScope] = useState(status?.guardScope ?? "off");

  useEffect(() => {
    if (status?.guardScope) setGuardScope(status.guardScope);
  }, [status?.guardScope]);

  const setDev = async () => {
    setError(null);
    if (devPassword !== confirm) {
      setError("两次输入的开发者密码不一致");
      return;
    }
    setBusy("dev-password");
    try {
      await developerApi.setPassword(adminPassword, devPassword, confirm, status?.devPasswordSet ? currentDev : undefined);
      toast.push("开发者密码已更新", "success");
      setAdminPassword(""); setDevPassword(""); setConfirm(""); setCurrentDev("");
      await dev.refresh();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(null);
    }
  };

  const clearDev = async () => {
    if (!window.confirm("清除开发者密码会同时清掉所有提权与 agent 票据。继续？")) return;
    setBusy("dev-clear");
    try {
      await developerApi.clearPassword(adminPassword, currentDev);
      toast.push("开发者密码已清除", "success");
      await dev.refresh();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(null);
    }
  };

  const toggleShell = async (enabled: boolean) => {
    setBusy("shell");
    try {
      await developerApi.setWebShell(enabled);
      toast.push(enabled ? "Web Shell 已开启" : "Web Shell 已关闭", "success");
      await dev.refresh();
    } catch (e) {
      toast.push(errorMessage(e), "error");
    } finally {
      setBusy(null);
    }
  };

  const applyGuard = async () => {
    setBusy("guard");
    try {
      await developerApi.setGuardScope(guardScope);
      toast.push("守卫范围已更新", "success");
      await dev.refresh();
    } catch (e) {
      toast.push(errorMessage(e), "error");
    } finally {
      setBusy(null);
    }
  };

  const changePanelPassword = async () => {
    if (panelPassword.next !== panelPassword.confirm) {
      toast.push("两次输入的新密码不一致", "error");
      return;
    }
    setBusy("panel-password");
    try {
      await authApi.changePassword(panelPassword.current, panelPassword.next);
      setPanelPassword({ current: "", next: "", confirm: "" });
      toast.push("面板密码已更新，其它会话已注销", "success");
    } catch (e) {
      toast.push(errorMessage(e), "error");
    } finally {
      setBusy(null);
    }
  };

  return (
    <>
      <Card title="开发者模式" subtitle="第二因子：30 分钟滑动，可延长一次到 3 小时">
        <div className="security-status">
          <div>
            <span className="muted">当前</span>
            <strong>{status?.elevated ? "已提权" : status?.devPasswordSet ? "未提权" : "未设置密码"}</strong>
          </div>
          <div>
            <span className="muted">HTTPS</span>
            <Badge tone={status?.https ? "success" : "warning"}>{status?.https ? "是" : "否"}</Badge>
          </div>
          <div>
            <span className="muted">Web Shell</span>
            <Badge tone={status?.webShellEnabled ? "success" : "muted"}>{status?.webShellEnabled ? "开启" : "关闭"}</Badge>
          </div>
          <div>
            <span className="muted">守卫范围</span>
            <Badge tone="muted">{status?.guardScope ?? "off"}</Badge>
          </div>
          {status?.expiresAt && <div><span className="muted">到期</span><span>{formatDateTime(status.expiresAt)}</span></div>}
        </div>
        <div className="settings-actions">
          {status?.elevated ? (
            <>
              <Button variant="ghost" icon="clock" onClick={() => void dev.extend()}>延长</Button>
              <Button variant="ghost" icon="lock" onClick={() => void dev.revoke()}>退出开发者模式</Button>
            </>
          ) : (
            <Button variant="tonal" icon="shield" onClick={() => dev.askElevation()}>输入开发者密码</Button>
          )}
          {!status?.https && <span className="field-error">终端与提权只在 HTTPS 下可用</span>}
        </div>
        <Toggle
          checked={Boolean(status?.webShellEnabled)}
          onChange={(value) => void toggleShell(value)}
          disabled={busy === "shell"}
          label="实例终端（Web Shell）"
          hint="关闭后终端接口一律 403；已打开的终端不受影响"
        />
        <div className="guard-row">
          <div>
            <div className="toggle-label">开发者守卫范围</div>
            <div className="toggle-hint">把提权扩到反代、实例写操作或全部 API；只挡新进门，不动已经在跑的活</div>
          </div>
          <select className="input input-sm guard-select" value={guardScope} onChange={(event) => setGuardScope(event.target.value)}>
            <option value="off">关闭（off）</option>
            <option value="proxy">反代（proxy）</option>
            <option value="instance">实例写操作（instance）</option>
            <option value="all">全部 API（all）</option>
          </select>
          <Button size="sm" variant="tonal" loading={busy === "guard"} onClick={() => void applyGuard()}>应用</Button>
        </div>
      </Card>

      <Card title={status?.devPasswordSet ? "修改开发者密码" : "设置开发者密码"} subtitle="设置/修改需要面板密码证明身份">
        <div className="form-grid">
          <Field label="面板密码"><input className="input" type="password" value={adminPassword} onChange={(event) => setAdminPassword(event.target.value)} /></Field>
          {status?.devPasswordSet && (
            <Field label="当前开发者密码"><input className="input" type="password" value={currentDev} onChange={(event) => setCurrentDev(event.target.value)} /></Field>
          )}
          <Field label="新的开发者密码"><input className="input" type="password" value={devPassword} onChange={(event) => setDevPassword(event.target.value)} /></Field>
          <Field label="确认新密码"><input className="input" type="password" value={confirm} onChange={(event) => setConfirm(event.target.value)} /></Field>
        </div>
        {error && <div className="field-error">{error}</div>}
        <div className="settings-actions">
          {status?.devPasswordSet && <Button variant="danger" loading={busy === "dev-clear"} onClick={() => void clearDev()}>清除开发者密码</Button>}
          <Button variant="primary" loading={busy === "dev-password"} onClick={() => void setDev()}>保存开发者密码</Button>
        </div>
      </Card>

      <Card title="面板账户" subtitle={username ? `当前登录：${username}` : undefined}>
        <div className="form-grid">
          <Field label="当前面板密码"><input className="input" type="password" value={panelPassword.current} onChange={(event) => setPanelPassword((s) => ({ ...s, current: event.target.value }))} /></Field>
          <Field label="新密码"><input className="input" type="password" value={panelPassword.next} onChange={(event) => setPanelPassword((s) => ({ ...s, next: event.target.value }))} /></Field>
          <Field label="确认新密码"><input className="input" type="password" value={panelPassword.confirm} onChange={(event) => setPanelPassword((s) => ({ ...s, confirm: event.target.value }))} /></Field>
        </div>
        <div className="settings-actions">
          <Button variant="primary" loading={busy === "panel-password"} onClick={() => void changePanelPassword()}>修改面板密码</Button>
        </div>
        <p className="muted small">修改后，同用户的其它浏览器会话会立即失效；当前会话保留。</p>
      </Card>
    </>
  );
}

function TlsSection() {
  const toast = useToast();
  const dev = useDeveloper();
  const tls = useAsync(() => tlsApi.get(), []);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [p12, setP12] = useState("");
  const [certFile, setCertFile] = useState<File | null>(null);
  const [keyFile, setKeyFile] = useState<File | null>(null);

  const state: TlsState | null = tls.data ?? null;

  const selfSign = async () => {
    setBusy("self");
    setError(null);
    try {
      const answer = await tlsApi.selfSigned({});
      toast.push(answer.restartRequired ? "已写入配置，重启后生效" : "自签证书已生效", "success");
      await tls.refresh();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(null);
    }
  };

  const upload = async () => {
    setError(null);
    if (!certFile || !keyFile) {
      setError("请选择证书与私钥（PEM）");
      return;
    }
    const form = new FormData();
    form.append("certFile", certFile);
    form.append("keyFile", keyFile);
    if (p12) form.append("password", p12);
    setBusy("upload");
    try {
      const answer = await tlsApi.upload(form);
      toast.push(answer.restartRequired ? "证书已保存，重启后生效" : "证书已热切换", "success");
      await tls.refresh();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(null);
    }
  };

  return (
    <Card
      title="HTTPS 证书"
      subtitle="证书上传是热切换；失败会回滚并提示重启"
      actions={<Button variant="ghost" icon="refresh" onClick={() => void tls.refresh()}>刷新</Button>}
    >
      {tls.loading && !state ? <Spinner /> : tls.error ? <EmptyState icon="error" title="读取失败" description={tls.error} /> : state ? (
        <>
          <div className="security-status">
            <div><span className="muted">状态</span><Badge tone={state.https ? "success" : "warning"}>{state.https ? "HTTPS" : "HTTP"}</Badge></div>
            <div><span className="muted">来源</span><span>{state.source ?? "—"}</span></div>
            {state.subject && <div><span className="muted">主题</span><span className="mono">{state.subject}</span></div>}
            {state.issuer && <div><span className="muted">签发者</span><span className="mono">{state.issuer}</span></div>}
            {state.expires && <div><span className="muted">到期</span><span>{formatDateTime(state.expires)}</span></div>}
            {state.fingerprintSha256 && <div><span className="muted">指纹</span><span className="mono truncate">{state.fingerprintSha256}</span></div>}
          </div>
          {!state.https && <div className="note note-warning"><Icon name="warning" size={16} /><span>当前是明文 HTTP。远程访问时开发者守卫会被强制提升；终端能力不可用。</span></div>}
          <div className="settings-actions">
            <Button variant="tonal" icon="lock" loading={busy === "self"} onClick={() => void selfSign()}>生成自签证书</Button>
            {!dev.status?.elevated && <span className="muted small">上传证书需要开发者提权</span>}
          </div>

          <div className="divider" />
          <div className="form-grid">
            <Field label="证书文件（PEM）">
              <input className="input" type="file" accept=".pem,.crt,.cer" onChange={(event) => setCertFile(event.target.files?.[0] ?? null)} />
            </Field>
            <Field label="私钥文件（PEM）">
              <input className="input" type="file" accept=".pem,.key" onChange={(event) => setKeyFile(event.target.files?.[0] ?? null)} />
            </Field>
            <Field label="PKCS#12 密码（可选）">
              <input className="input" type="password" value={p12} onChange={(event) => setP12(event.target.value)} />
            </Field>
          </div>
          {error && <div className="field-error">{error}</div>}
          <div className="settings-actions">
            <Button variant="primary" icon="upload" loading={busy === "upload"} onClick={() => void upload()}>上传并应用</Button>
          </div>
        </>
      ) : null}
    </Card>
  );
}

function RuntimeSection() {
  const toast = useToast();
  const info = useAsync(() => systemApi.info(), []);
  const retention = useAsync(() => logRetentionApi.get(), []);
  const doctor = useAsync(() => doctorApi.run(), []);
  const [auditDays, setAuditDays] = useState(0);
  const [panelDays, setPanelDays] = useState(0);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!retention.data) return;
    setAuditDays(retention.data.auditDays);
    setPanelDays(retention.data.panelDays);
  }, [retention.data]);

  const saveRetention = async () => {
    setBusy(true);
    try {
      await logRetentionApi.save({ auditDays, panelDays });
      toast.push("日志保留已保存", "success");
      await retention.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <Card title="面板进程" subtitle="运行时与数据目录">
        {info.loading && !info.data ? <Spinner /> : info.error ? <EmptyState icon="error" title="读取失败" description={info.error} /> : info.data ? (
          <dl className="kv">
            <dt>版本</dt><dd className="mono">{info.data.version}</dd>
            <dt>Java</dt><dd>{info.data.java}</dd>
            <dt>监听</dt><dd className="mono">{info.data.bindHost}:{info.data.port}</dd>
            <dt>HTTPS</dt><dd>{info.data.https ? "是" : "否"}</dd>
            <dt>挂载点</dt><dd className="mono">{info.data.basePath || "/"}</dd>
            <dt>数据目录</dt><dd className="mono">{info.data.dataDir}</dd>
            <dt>启动时长</dt><dd>{formatUptime(info.data.startedAt ? (Date.now() - info.data.startedAt) / 1000 : undefined)}</dd>
          </dl>
        ) : null}
      </Card>

      <Card title="运行环境体检" subtitle="面板启动依赖、托管运行时与宿主能力" actions={<Link className="link" to="/doctor">完整报告 <Icon name="chevronRight" size={14} /></Link>}>
        {doctor.loading && !doctor.data ? <Spinner /> : doctor.error ? <p className="field-error">{doctor.error}</p> : (
          <div className="check-row">
            {(doctor.data?.checks ?? []).slice(0, 6).map((check: DoctorCheck) => (
              <span key={check.id} className={`check-chip status-${check.status}`}>
                <Icon name={check.status === "ok" ? "check" : check.status === "warn" ? "warning" : "error"} size={14} />
                {check.name}
              </span>
            ))}
          </div>
        )}
      </Card>

      <Card title="日志保留" subtitle="审计与面板日志的保留窗口；只能调大，不能低于下限">
        {retention.loading && !retention.data ? <Spinner /> : retention.error ? <p className="field-error">{retention.error}</p> : retention.data ? (
          <>
            <div className="form-grid">
              <Field label={`审计日志（${retention.data.floorDays}–${retention.data.ceilingDays} 天）`}>
                <input className="input" type="number" min={retention.data.floorDays} max={retention.data.ceilingDays} value={auditDays} onChange={(event) => setAuditDays(Number(event.target.value))} />
              </Field>
              <Field label={`面板日志（${retention.data.floorDays}–${retention.data.ceilingDays} 天）`}>
                <input className="input" type="number" min={retention.data.floorDays} max={retention.data.ceilingDays} value={panelDays} onChange={(event) => setPanelDays(Number(event.target.value))} />
              </Field>
            </div>
            <div className="settings-actions">
              <Button variant="primary" loading={busy} onClick={() => void saveRetention()}>保存</Button>
            </div>
          </>
        ) : null}
      </Card>
    </>
  );
}

function AboutSection() {
  const { healthVersion } = useSession();
  const info = useAsync(() => systemApi.info(), []);
  const [licenseOpen, setLicenseOpen] = useState(false);
  return (
    <>
      <Card title="HDSL Console">
        <div className="about-hero">
          <span className="brand-mark lg">H</span>
          <div>
            <h2>HDSL Console</h2>
            <p>HDSL-web 面板的前端重写版本：实例、品牌、终端、聊天与运行环境。</p>
          </div>
        </div>
        <dl className="kv">
          <dt>面板版本</dt><dd className="mono">{healthVersion ?? "—"}</dd>
          <dt>运行时</dt><dd>Java {info.data?.java ?? "—"}</dd>
          <dt>前端</dt><dd>React 18 · TypeScript · Vite</dd>
          <dt>协议</dt><dd>GPL-3.0（与 HDSL-web 一致）</dd>
        </dl>
        <div className="settings-actions">
          <Button variant="ghost" icon="info" onClick={() => setLicenseOpen(true)}>第三方与商标声明</Button>
          <a className="btn btn-ghost btn-md" href="https://github.com/nas200-timmy/HDSL-WEB" target="_blank" rel="noreferrer">
            <Icon name="external" size={18} /><span>上游项目</span>
          </a>
        </div>
      </Card>
      <Modal open={licenseOpen} title="声明" onClose={() => setLicenseOpen(false)} wide>
        <p>本前端是 HDSL-web 的独立界面实现，不包含上游前端代码。HDSL、dsh、Kimi Code、OpenCode、Claude Web、ZCode 等名称与标志归各自权利人所有。</p>
        <p>后端以 GPL-3.0 发布；本前端同样以 GPL-3.0 使用与分发。完整声明见仓库根目录的 LICENSE 与 NOTICE。</p>
      </Modal>
    </>
  );
}
